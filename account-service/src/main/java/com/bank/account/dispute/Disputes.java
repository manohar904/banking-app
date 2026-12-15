package com.bank.account.dispute;

import com.bank.account.Account;
import com.bank.account.AccountRepository;
import com.bank.account.AccountTransaction;
import com.bank.account.AccountTransactionRepository;
import com.bank.account.CustomerServiceClient;
import com.bank.account.TransactionType;
import com.bank.account.card.CardCashback;
import com.bank.account.card.CardService;
import com.bank.common.ConflictException;
import com.bank.common.ResourceNotFoundException;
import com.bank.common.events.DomainEvents;
import com.bank.common.security.Callers;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Disputes: a customer reports a card purchase, or a transfer out of an account they hold, within 120 days.
 * Staff refund it or turn it down with an answer, once, and the customer is told. Each payment can be disputed
 * once, so it is never refunded twice.
 *
 * <p>The bank pays refunds: whoever received the money keeps it. A transfer's refund goes back to the account it
 * left. A purchase's first lowers what is owed on the card; anything more than is owed goes into the account the
 * card's cashback goes to.
 */
@Service
@Transactional
public class Disputes {

    static final Duration WITHIN = Duration.ofDays(120);

    public enum Kind { CARD, TRANSFER }

    public enum Reason { NOT_ME, WRONG_AMOUNT, NOT_RECEIVED, PAID_TWICE, OTHER }

    public enum Outcome { REFUNDED, REJECTED }

    /** transactionId is the purchase's id in the card's activity, or the transfer's on the account it left. */
    public record NewDispute(@NotNull Kind kind, @NotNull Long transactionId, @NotNull Reason reason,
            @Size(max = 500) String details) {
    }

    public record Resolve(@NotNull Outcome outcome, @Size(max = 500) String answer) {
    }

    /**
     * For a purchase, cardId, cardEnding and merchant are set; for a transfer accountId, accountNumber and
     * toAccountNumber. customerName and resolvedByUserId are only for staff.
     */
    public record View(Long id, Kind kind, Long transactionId, Long customerId, String customerName,
            BigDecimal amount, Instant paidAt, Long cardId, String cardEnding, String merchant, Long accountId,
            String accountNumber, String toAccountNumber, Reason reason, String details, String status, String answer,
            Instant createdAt, Instant resolvedAt, Long resolvedByUserId) {
    }

    private record Payment(BigDecimal amount, Instant paidAt) {
    }

    private record Open(Long customerId, BigDecimal amount, Long purchaseId, Long cardId, Long cardOwner,
            Long accountId, String status) {
    }

    private static final String FROM = """
            from disputes d
            left join card_transactions p on p.id = d.card_transaction_id
            left join cards c on c.id = p.card_id
            left join account_transactions t on t.id = d.account_transaction_id
            left join accounts a on a.id = t.account_id
            """;

    private final JdbcTemplate jdbc;
    private final AccountRepository accounts;
    private final AccountTransactionRepository ledger;
    private final CardService cards;
    private final CardCashback cashback;
    private final CustomerServiceClient customerService;
    private final DomainEvents events;
    private final Clock clock = Clock.systemUTC();

    Disputes(JdbcTemplate jdbc, AccountRepository accounts, AccountTransactionRepository ledger, CardService cards,
            CardCashback cashback, CustomerServiceClient customerService, DomainEvents events) {
        this.jdbc = jdbc;
        this.accounts = accounts;
        this.ledger = ledger;
        this.cards = cards;
        this.cashback = cashback;
        this.customerService = customerService;
        this.events = events;
    }

    /** Customers only. A payment that isn't theirs answers 404, as if it did not exist. */
    public View report(Authentication caller, NewDispute request) {
        Long customerId = Callers.customerIdOf(caller);
        Payment payment = request.kind() == Kind.CARD ? purchase(customerId, request.transactionId())
                : transfer(customerId, request.transactionId());
        Instant now = clock.instant();
        if (payment.paidAt().isBefore(now.minus(WITHIN))) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "Payments can be reported for "
                    + WITHIN.toDays() + " days. Please contact the bank through Help.");
        }
        String column = request.kind() == Kind.CARD ? "card_transaction_id" : "account_transaction_id";
        Long id;
        try {
            id = jdbc.queryForObject("insert into disputes (customer_id, " + column
                    + ", amount, reason, details, created_at) values (?, ?, ?, ?, ?, ?) returning id", Long.class,
                    customerId, request.transactionId(), payment.amount(), request.reason().name(),
                    textOrNull(request.details()), Timestamp.from(now));
        } catch (DuplicateKeyException e) {
            throw new ConflictException("This payment has already been reported.");
        }
        events.record("DISPUTE_OPENED", auditId(id), Map.of("customerId", customerId, "amount", payment.amount(),
                "kind", request.kind().name(), "reason", request.reason().name()));
        return find(id, false);
    }

    private Payment purchase(Long customerId, Long id) {
        return jdbc.query("""
                select p.amount, p.created_at from card_transactions p join cards c on c.id = p.card_id
                where p.id = ? and p.type = 'PURCHASE' and c.customer_id = ?
                """, (row, number) -> new Payment(row.getBigDecimal(1), row.getTimestamp(2).toInstant()), id, customerId)
                .stream().findFirst()
                .orElseThrow(() -> new ResourceNotFoundException("Purchase " + id + " not found."));
    }

    private Payment transfer(Long customerId, Long id) {
        record Found(Long accountId, BigDecimal amount, Instant at, String to) {
        }
        Found found = jdbc.query("""
                select account_id, amount, created_at, counterparty_account_number from account_transactions
                where id = ? and type = 'TRANSFER_OUT'
                """, (row, number) -> new Found(row.getLong(1), row.getBigDecimal(2), row.getTimestamp(3).toInstant(),
                        row.getString(4)), id).stream()
                .filter(transfer -> accounts.isHeldBy(transfer.accountId(), customerId)).findFirst()
                .orElseThrow(() -> new ResourceNotFoundException("Transfer " + id + " not found."));
        boolean ownAccount = accounts.findByAccountNumber(found.to())
                .map(to -> accounts.isHeldBy(to.getId(), customerId)).orElse(false);
        if (ownAccount) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "This transfer went to another of your own accounts. You can send it back yourself.");
        }
        return new Payment(found.amount(), found.at());
    }

    /** Open ones first, then newest first. A customer gets the ones they reported; staff may narrow by status and customer. */
    @Transactional(readOnly = true)
    public Page<View> list(Authentication caller, String status, Long customerId, Pageable pageable) {
        if (status != null && !List.of("OPEN", "REFUNDED", "REJECTED").contains(status)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "status is OPEN, REFUNDED or REJECTED.");
        }
        boolean staff = Callers.isStaff(caller);
        Long whose = staff ? customerId : Callers.customerIdOf(caller);
        if (!staff && whose == null) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        String where = " where (?::varchar is null or d.status = ?) and (?::bigint is null or d.customer_id = ?)";
        Long total = jdbc.queryForObject("select count(*) from disputes d" + where, Long.class, status, status, whose, whose);
        List<View> content = query(where + " order by (d.status = 'OPEN') desc, d.id desc limit ? offset ?", staff,
                status, status, whose, whose, pageable.getPageSize(), pageable.getOffset());
        return new PageImpl<>(content, pageable, total == null ? 0 : total);
    }

    /** Staff only. Refunds the whole payment, or turns it down, which needs an answer for the customer. */
    public View resolve(Authentication caller, Long id, Resolve request) {
        Open dispute = jdbc.query("""
                select d.customer_id, d.amount, d.card_transaction_id, p.card_id, c.customer_id, t.account_id, d.status
                """ + FROM + " where d.id = ? for update of d", (row, number) -> new Open(row.getLong(1),
                        row.getBigDecimal(2), longOrNull(row, 3), longOrNull(row, 4), longOrNull(row, 5),
                        longOrNull(row, 6), row.getString(7)), id).stream().findFirst()
                .orElseThrow(() -> new ResourceNotFoundException("Dispute " + id + " not found."));
        if (!"OPEN".equals(dispute.status())) {
            throw new ConflictException("This dispute has already been decided.");
        }
        String answer = textOrNull(request.answer());
        if (request.outcome() == Outcome.REJECTED && answer == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Tell the customer why it is not refunded.");
        }
        if (request.outcome() == Outcome.REFUNDED) {
            refund(id, dispute);
        }
        jdbc.update("update disputes set status = ?, answer = ?, resolved_at = ?, resolved_by_user_id = ? where id = ?",
                request.outcome().name(), answer, Timestamp.from(clock.instant()),
                caller instanceof JwtAuthenticationToken token ? Callers.userIdOf(token.getToken()) : null, id);
        events.record("DISPUTE_RESOLVED", auditId(id), Map.of("customerId", dispute.customerId(),
                "amount", dispute.amount(), "outcome", request.outcome().name()));
        return find(id, true);
    }

    private void refund(Long id, Open dispute) {
        if (dispute.purchaseId() == null) {
            payInto(accounts.findById(dispute.accountId()).orElseThrow(), dispute.amount(), id);
            return;
        }
        BigDecimal onCard = cards.refund(dispute.cardId(), dispute.purchaseId(), dispute.amount());
        BigDecimal rest = dispute.amount().subtract(onCard);
        if (rest.signum() > 0) {
            payInto(cashback.accountFor(dispute.cardId(), dispute.cardOwner()).orElseThrow(() -> new ConflictException(
                    rest.toPlainString() + " of this has already been paid off the card, and the customer has no"
                            + " account to refund it into. Open one first.")), rest, id);
        }
    }

    private void payInto(Account account, BigDecimal amount, Long id) {
        account.deposit(amount);
        Account saved = accounts.saveAndFlush(account);
        ledger.save(new AccountTransaction(saved, TransactionType.REFUND, amount));
        // For the audit log. The customer hears about the dispute as a whole.
        events.record("REFUND_PAID", saved.getId(), Map.of("customerId", saved.getCustomerId(), "amount", amount,
                "balanceAfter", saved.getBalance(), "disputeId", id));
    }

    private View find(Long id, boolean staff) {
        return query(" where d.id = ?", staff, id).getFirst();
    }

    private List<View> query(String rest, boolean staff, Object... args) {
        Map<Long, String> names = new HashMap<>();
        return jdbc.query("""
                select d.id, d.card_transaction_id, d.account_transaction_id, d.customer_id, d.amount,
                       coalesce(p.created_at, t.created_at), c.id, c.last_four, p.merchant, a.id, a.account_number,
                       t.counterparty_account_number, d.reason, d.details, d.status, d.answer, d.created_at,
                       d.resolved_at, d.resolved_by_user_id
                """ + FROM + rest, (row, number) -> {
                    Long purchase = longOrNull(row, 2);
                    long customer = row.getLong(4);
                    Timestamp resolved = row.getTimestamp(18);
                    String name = staff
                            ? names.computeIfAbsent(customer, key -> customerService.nameOf(key).orElse(null)) : null;
                    return new View(row.getLong(1), purchase == null ? Kind.TRANSFER : Kind.CARD,
                            purchase == null ? longOrNull(row, 3) : purchase, customer, name, row.getBigDecimal(5),
                            row.getTimestamp(6).toInstant(), longOrNull(row, 7), row.getString(8), row.getString(9),
                            longOrNull(row, 10), row.getString(11), row.getString(12), Reason.valueOf(row.getString(13)),
                            row.getString(14), row.getString(15), row.getString(16), row.getTimestamp(17).toInstant(),
                            resolved == null ? null : resolved.toInstant(), staff ? longOrNull(row, 19) : null);
                }, args);
    }

    private static Long longOrNull(ResultSet row, int column) throws SQLException {
        long value = row.getLong(column);
        return row.wasNull() ? null : value;
    }

    private static String textOrNull(String text) {
        return text == null || text.isBlank() ? null : text.strip();
    }

    /** Dispute and account ids can be the same number, so the audit log names these "dispute-<id>". */
    private static String auditId(Long id) {
        return "dispute-" + id;
    }
}
