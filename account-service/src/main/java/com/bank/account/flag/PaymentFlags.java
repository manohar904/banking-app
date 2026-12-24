package com.bank.account.flag;

import com.bank.account.Account;
import com.bank.account.AccountRepository;
import com.bank.account.CustomerServiceClient;
import com.bank.common.ConflictException;
import com.bank.common.ResourceNotFoundException;
import com.bank.common.events.DomainEvents;
import com.bank.common.security.Callers;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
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
 * Flags transfers a customer sent that look unusual, so staff can look at them, and tells the customer
 * (PAYMENT_FLAGGED) in case it was not them. Nothing is ever stopped. Transfers between the customer's
 * own accounts and transfers staff send are never flagged. The rules, all in bank.payment-flags:
 * <ul>
 * <li>LARGE_AMOUNT: at least large-amount, or times-usual times their average transfer over 90 days
 * (from at least 3) when that is at least relative-minimum;</li>
 * <li>NEW_PAYEE: at least new-payee-amount to an account they have never paid from any account;</li>
 * <li>RAPID: rapid-count transfers within rapid-minutes (flagged once per burst).</li>
 * </ul>
 */
@Service
@Transactional
public class PaymentFlags {

    public enum Reason { LARGE_AMOUNT, NEW_PAYEE, RAPID }

    public enum Outcome { LOOKS_FINE, FRAUD }

    public record Review(@NotNull Outcome outcome, @Size(max = 500) String note) {
    }

    /** One flag, as staff see it. customerName is null when it could not be looked up. */
    public record FlagView(Long id, Long transactionId, Long accountId, String accountNumber, Long customerId,
            String customerName, String toAccountNumber, BigDecimal amount, List<Reason> reasons, String status,
            Instant createdAt, Instant reviewedAt, Long reviewedByUserId, String reviewNote) {
    }

    private static final Duration USUAL_OVER = Duration.ofDays(90);
    private static final int USUAL_FROM_AT_LEAST = 3;

    private final JdbcTemplate jdbc;
    private final AccountRepository accounts;
    private final CustomerServiceClient customerService;
    private final DomainEvents events;
    private final BigDecimal largeAmount;
    private final BigDecimal timesUsual;
    private final BigDecimal relativeMinimum;
    private final BigDecimal newPayeeAmount;
    private final int rapidCount;
    private final Duration rapidWithin;
    private final Clock clock = Clock.systemUTC();

    PaymentFlags(JdbcTemplate jdbc, AccountRepository accounts, CustomerServiceClient customerService,
            DomainEvents events,
            @Value("${bank.payment-flags.large-amount}") BigDecimal largeAmount,
            @Value("${bank.payment-flags.times-usual}") BigDecimal timesUsual,
            @Value("${bank.payment-flags.relative-minimum}") BigDecimal relativeMinimum,
            @Value("${bank.payment-flags.new-payee-amount}") BigDecimal newPayeeAmount,
            @Value("${bank.payment-flags.rapid-count}") int rapidCount,
            @Value("${bank.payment-flags.rapid-minutes}") int rapidMinutes) {
        this.jdbc = jdbc;
        this.accounts = accounts;
        this.customerService = customerService;
        this.events = events;
        this.largeAmount = largeAmount;
        this.timesUsual = timesUsual;
        this.relativeMinimum = relativeMinimum;
        this.newPayeeAmount = newPayeeAmount;
        this.rapidCount = rapidCount;
        this.rapidWithin = Duration.ofMinutes(rapidMinutes);
    }

    /**
     * Call after a transfer the customer sent has been written, in the same database transaction. The
     * customer's lock (taken for the daily limit) is held, so their transfers are checked one at a time.
     */
    public void transferSent(Long customerId, Account from, String toAccountNumber, BigDecimal amount) {
        boolean ownAccount = accounts.findByAccountNumber(toAccountNumber)
                .map(to -> to.getCustomerId().equals(customerId)).orElse(false);
        if (ownAccount) {
            return;
        }
        Long transactionId = jdbc.queryForObject("""
                select max(id) from account_transactions
                where account_id = ? and type = 'TRANSFER_OUT' and by_customer and counterparty_account_number = ?
                """, Long.class, from.getId(), toAccountNumber);
        if (transactionId == null) {
            return;
        }
        List<Reason> reasons = reasons(customerId, transactionId, toAccountNumber, amount);
        if (reasons.isEmpty()) {
            return;
        }
        Instant now = clock.instant();
        Long id = jdbc.queryForObject("""
                insert into payment_flags (transaction_id, account_id, customer_id, to_account_number, amount,
                    reasons, created_at)
                values (?, ?, ?, ?, ?, ?, ?) returning id
                """, Long.class, transactionId, from.getId(), customerId, toAccountNumber, amount,
                String.join(",", reasons.stream().map(Reason::name).toList()), Timestamp.from(now));
        String number = from.getAccountNumber();
        // customerId is who is told: the customer, in case it was not them.
        events.record("PAYMENT_FLAGGED", auditId(id), Map.of("customerId", customerId, "amount", amount,
                "accountEnding", number.substring(number.length() - 4), "accountId", from.getId(),
                "reasons", reasons.stream().map(Reason::name).toList()));
    }

    private List<Reason> reasons(Long customerId, Long transactionId, String toAccountNumber, BigDecimal amount) {
        List<Reason> reasons = new ArrayList<>();
        Timestamp since = Timestamp.from(clock.instant().minus(USUAL_OVER));
        Map<String, Object> usual = jdbc.queryForMap("""
                select count(*) as n, avg(t.amount_inr) as average from account_transactions t
                join accounts a on a.id = t.account_id
                where a.customer_id = ? and t.type = 'TRANSFER_OUT' and t.by_customer and t.id <> ?
                  and t.created_at >= ?
                """, customerId, transactionId, since);
        long earlier = ((Number) usual.get("n")).longValue();
        BigDecimal average = (BigDecimal) usual.get("average");
        if (isLarge(amount, earlier, average, largeAmount, timesUsual, relativeMinimum)) {
            reasons.add(Reason.LARGE_AMOUNT);
        }
        if (amount.compareTo(newPayeeAmount) >= 0) {
            Integer paidBefore = jdbc.queryForObject("""
                    select count(*) from account_transactions t join accounts a on a.id = t.account_id
                    where a.customer_id = ? and t.type = 'TRANSFER_OUT' and t.counterparty_account_number = ?
                      and t.id <> ?
                    """, Integer.class, customerId, toAccountNumber, transactionId);
            if (paidBefore != null && paidBefore == 0) {
                reasons.add(Reason.NEW_PAYEE);
            }
        }
        Timestamp burstStart = Timestamp.from(clock.instant().minus(rapidWithin));
        Integer recent = jdbc.queryForObject("""
                select count(*) from account_transactions t join accounts a on a.id = t.account_id
                where a.customer_id = ? and t.type = 'TRANSFER_OUT' and t.by_customer and t.created_at >= ?
                """, Integer.class, customerId, burstStart);
        if (recent != null && recent >= rapidCount) {
            Integer flaggedInBurst = jdbc.queryForObject("""
                    select count(*) from payment_flags
                    where customer_id = ? and created_at >= ? and reasons like '%RAPID%'
                    """, Integer.class, customerId, burstStart);
            if (flaggedInBurst != null && flaggedInBurst == 0) {
                reasons.add(Reason.RAPID);
            }
        }
        return reasons;
    }

    /** The large-amount rule, apart so it can be tested on its own. */
    static boolean isLarge(BigDecimal amount, long earlierTransfers, BigDecimal average, BigDecimal largeAmount,
            BigDecimal timesUsual, BigDecimal relativeMinimum) {
        if (amount.compareTo(largeAmount) >= 0) {
            return true;
        }
        if (earlierTransfers < USUAL_FROM_AT_LEAST || average == null || amount.compareTo(relativeMinimum) < 0) {
            return false;
        }
        return amount.compareTo(average.multiply(timesUsual).setScale(2, RoundingMode.HALF_UP)) >= 0;
    }

    /** Staff only. status is OPEN, LOOKS_FINE, FRAUD or null for all; customerId narrows to one customer. */
    @Transactional(readOnly = true)
    public Page<FlagView> list(String status, Long customerId, Pageable pageable) {
        if (status != null && !List.of("OPEN", "LOOKS_FINE", "FRAUD").contains(status)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "status is OPEN, LOOKS_FINE or FRAUD.");
        }
        String where = " where (?::varchar is null or f.status = ?) and (?::bigint is null or f.customer_id = ?)";
        Object[] args = {status, status, customerId, customerId};
        Long total = jdbc.queryForObject("select count(*) from payment_flags f" + where, Long.class, args);
        Map<Long, String> names = new HashMap<>();
        List<Object> pageArgs = new ArrayList<>(java.util.Arrays.asList(args)); // the filters may be null
        pageArgs.add(pageable.getPageSize());
        pageArgs.add(pageable.getOffset());
        List<FlagView> content = jdbc.query("""
                select f.id, f.transaction_id, f.account_id, a.account_number, f.customer_id, f.to_account_number,
                       f.amount, f.reasons, f.status, f.created_at, f.reviewed_at, f.reviewed_by_user_id, f.review_note
                from payment_flags f join accounts a on a.id = f.account_id
                """ + where + " order by (f.status = 'OPEN') desc, f.id desc limit ? offset ?",
                (row, number) -> {
                    long customer = row.getLong(5);
                    String name = names.computeIfAbsent(customer, id -> customerService.nameOf(id).orElse(null));
                    Timestamp reviewed = row.getTimestamp(11);
                    long reviewer = row.getLong(12);
                    return new FlagView(row.getLong(1), row.getLong(2), row.getLong(3), row.getString(4), customer,
                            name, row.getString(6), row.getBigDecimal(7),
                            java.util.Arrays.stream(row.getString(8).split(",")).map(Reason::valueOf).toList(),
                            row.getString(9), row.getTimestamp(10).toInstant(),
                            reviewed == null ? null : reviewed.toInstant(), row.wasNull() ? null : reviewer,
                            row.getString(13));
                }, pageArgs.toArray());
        return new PageImpl<>(content, pageable, total == null ? 0 : total);
    }

    /** Staff record what they found. A flag is reviewed once. */
    public FlagView review(Authentication caller, Long id, Review review) {
        Map<String, Object> flag = jdbc.query("select status, customer_id from payment_flags where id = ? for update",
                (rows) -> rows.next() ? Map.<String, Object>of("status", rows.getString(1), "customerId",
                        rows.getLong(2)) : null, id);
        if (flag == null) {
            throw new ResourceNotFoundException("Flag " + id + " not found.");
        }
        if (!"OPEN".equals(flag.get("status"))) {
            throw new ConflictException("This flag has already been reviewed.");
        }
        String note = review.note() == null || review.note().isBlank() ? null : review.note().strip();
        jdbc.update("""
                update payment_flags set status = ?, reviewed_at = ?, reviewed_by_user_id = ?, review_note = ?
                where id = ?
                """, review.outcome().name(), Timestamp.from(clock.instant()),
                caller instanceof JwtAuthenticationToken token ? Callers.userIdOf(token.getToken()) : null, note, id);
        // Audit only; the note stays out, like other free text.
        events.record("PAYMENT_FLAG_REVIEWED", auditId(id), Map.of("customerId", flag.get("customerId"),
                "outcome", review.outcome().name()));
        return list(null, (Long) flag.get("customerId"), Pageable.ofSize(200)).getContent().stream()
                .filter(view -> view.id().equals(id)).findFirst().orElseThrow();
    }

    /** Flag and account ids can be the same number, so the audit log names these "flag-<id>". */
    private static String auditId(Long id) {
        return "flag-" + id;
    }
}
