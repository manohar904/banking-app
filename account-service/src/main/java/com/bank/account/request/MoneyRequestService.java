package com.bank.account.request;

import com.bank.account.currency.ExchangeRates;
import com.bank.account.Account;
import com.bank.account.AccountRepository;
import com.bank.account.CustomerServiceClient;
import com.bank.account.CustomerTransfers;
import com.bank.account.address.PaymentAddresses;
import com.bank.account.request.MoneyRequestDtos.NewRequest;
import com.bank.account.request.MoneyRequestDtos.NewSplit;
import com.bank.account.request.MoneyRequestDtos.SplitResult;
import com.bank.account.request.MoneyRequestDtos.RequestView;
import com.bank.account.request.MoneyRequestDtos.Requests;
import com.bank.common.ConflictException;
import com.bank.common.ResourceNotFoundException;
import com.bank.common.events.DomainEvents;
import com.bank.common.security.Callers;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Customers asking each other for money. The asker gives the other person's account number or payment name; the
 * request goes to whoever owns it, who can pay it from any of their accounts, as an ordinary
 * transfer that counts towards their daily limit, or decline it. The asker can cancel it until then,
 * and an unanswered one expires after 30 days.
 *
 * <p>Only the two customers see a request (staff can read them, not act on them); anyone else's
 * answers 404. The note stays out of events, like other free text.
 */
@Slf4j
@Service
@EnableScheduling
@Transactional
public class MoneyRequestService {

    /** Waiting requests one customer may have out at once, so nobody can be flooded with them. */
    static final int MAX_OPEN = 20;
    static final Duration EXPIRES_AFTER = Duration.ofDays(30);
    /** Answered requests stay in the lists this long. */
    static final Duration SHOWN_FOR = Duration.ofDays(60);
    private static final int SHOWN_AT_MOST = 50;

    private final JdbcTemplate jdbc;
    private final AccountRepository accounts;
    private final CustomerTransfers transfers;
    private final CustomerServiceClient customerService;
    private final DomainEvents events;
    private final PaymentAddresses addresses;
    private final Clock clock = Clock.systemUTC();

    MoneyRequestService(JdbcTemplate jdbc, AccountRepository accounts, CustomerTransfers transfers,
            CustomerServiceClient customerService, DomainEvents events, PaymentAddresses addresses) {
        this.jdbc = jdbc;
        this.accounts = accounts;
        this.transfers = transfers;
        this.customerService = customerService;
        this.events = events;
        this.addresses = addresses;
    }

    /** Customers only. */
    public RequestView create(Authentication caller, NewRequest request) {
        Long requester = Callers.customerIdOf(caller);
        Account to = ownAccount(requester, request.toAccountId());
        Asked asked = askable(requester, request.fromAccountNumber());
        requireRoomFor(requester, 1);
        Long id = insert(requester, to, asked, request.amount(), noteOf(request.note()), null);
        return sent(requester).stream().filter(view -> view.id().equals(id)).findFirst().orElseThrow();
    }

    /**
     * Splits a bill: one request to each person for an equal share, all or none. Shares are whole cents:
     * when the total does not divide evenly, the asker's own share takes the odd cents, or, when they
     * left themselves out, the first people named pay a cent more. Customers only.
     */
    public SplitResult split(Authentication caller, NewSplit split) {
        Long requester = Callers.customerIdOf(caller);
        Account to = ownAccount(requester, split.toAccountId());
        List<Asked> asked = split.accountNumbers().stream().map(number -> askable(requester, number)).toList();
        // After looking names up: a name and the account number it stands for are the same person.
        if (asked.stream().map(person -> person.account().getId()).distinct().count() < asked.size()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Someone is there twice.");
        }
        List<BigDecimal> shares = shares(split.total(), asked.size(), split.includeMe());
        requireRoomFor(requester, asked.size());
        UUID splitId = UUID.randomUUID();
        String note = noteOf(split.note());
        List<Long> ids = new ArrayList<>();
        for (int i = 0; i < asked.size(); i++) {
            ids.add(insert(requester, to, asked.get(i), shares.get(i), note, splitId));
        }
        events.record("BILL_SPLIT", "split-" + splitId, Map.of("customerId", requester, "total", split.total(),
                "people", asked.size(), "includesRequester", split.includeMe()));
        BigDecimal yourShare = shares.get(shares.size() - 1);
        List<RequestView> views = sent(requester).stream().filter(view -> ids.contains(view.id()))
                .sorted(Comparator.comparing(RequestView::id)).toList();
        return new SplitResult(splitId, yourShare, views);
    }

    /**
     * Each person's share, in the order they were named, then the asker's own (zero when left out).
     * Package-private so the sums can be tested on their own.
     */
    static List<BigDecimal> shares(BigDecimal total, int others, boolean includeMe) {
        int people = others + (includeMe ? 1 : 0);
        BigDecimal base = total.divide(BigDecimal.valueOf(people), 2, RoundingMode.DOWN);
        if (base.signum() == 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "The total is too small to split between " + people + " people.");
        }
        int oddCents = total.subtract(base.multiply(BigDecimal.valueOf(people))).movePointRight(2).intValueExact();
        List<BigDecimal> shares = new ArrayList<>();
        for (int i = 0; i < others; i++) {
            shares.add(!includeMe && i < oddCents ? base.add(new BigDecimal("0.01")) : base);
        }
        shares.add(includeMe ? base.add(BigDecimal.valueOf(oddCents, 2)) : BigDecimal.ZERO.setScale(2));
        return shares;
    }

    private Account ownAccount(Long requester, Long accountId) {
        Account account = accounts.findById(accountId)
                .filter(found -> found.getCustomerId().equals(requester))
                .orElseThrow(() -> new ResourceNotFoundException("Account " + accountId + " not found."));
        ExchangeRates.requireHome(account.getCurrency(), "money requests");
        return account;
    }

    /** Who is asked. address is the payment name they were asked by, or null. */
    private record Asked(Account account, String address) {
    }

    /** The account asked to pay, by its number or a payment name: anyone's but the asker's own. */
    private Asked askable(Long requester, String who) {
        String address = null;
        String accountNumber = who;
        if (who.contains("@")) {
            PaymentAddresses.Found found = addresses.lookUp(who);
            address = found.address();
            accountNumber = found.accountNumber();
        }
        String given = address == null ? accountNumber : address;
        Account asked = accounts.findByAccountNumber(accountNumber)
                .orElseThrow(() -> new ResourceNotFoundException("No account has the number "
                        + given + ". Check it and try again."));
        if (asked.getCustomerId().equals(requester)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "That is one of your own accounts ("
                    + given + "). Move money between your accounts with a transfer.");
        }
        return new Asked(asked, address);
    }

    private void requireRoomFor(Long requester, int more) {
        Integer open = jdbc.queryForObject("""
                select count(*) from money_requests
                where requester_customer_id = ? and status = 'REQUESTED' and expires_at > now()
                """, Integer.class, requester);
        if (open != null && open + more > MAX_OPEN) {
            throw new ConflictException("You can have at most " + MAX_OPEN + " requests waiting for an answer"
                    + (open < MAX_OPEN ? ", and you have " + open + " already" : "")
                    + ". Cancel one or wait for an answer first.");
        }
    }

    private static String noteOf(String note) {
        return note == null || note.isBlank() ? null : note.strip();
    }

    private Long insert(Long requester, Account to, Asked who, BigDecimal amount, String note, UUID splitId) {
        Instant now = clock.instant();
        Account asked = who.account();
        Long id = jdbc.queryForObject("""
                insert into money_requests (requester_customer_id, to_account_id, payer_customer_id,
                    payer_account_number, amount, note, created_at, expires_at, split_id,
                    payer_address)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) returning id
                """, Long.class, requester, to.getId(), asked.getCustomerId(), asked.getAccountNumber(),
                amount, note, Timestamp.from(now), Timestamp.from(now.plus(EXPIRES_AFTER)), splitId, who.address());
        // customerId is who is told: the person asked.
        events.record("MONEY_REQUESTED", auditId(id), Map.of("customerId", asked.getCustomerId(),
                "requesterCustomerId", requester, "amount", amount));
        return id;
    }

    /** A customer gets their own; staff say whose. */
    @Transactional(readOnly = true)
    public Requests list(Authentication caller, Long customerId) {
        Long owner = Callers.isStaff(caller) ? customerId : Callers.customerIdOf(caller);
        if (owner == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Say whose requests: customerId=.");
        }
        return new Requests(received(owner), sent(owner));
    }

    /** Pays a request sent to the caller, from one of their accounts. All or nothing, with the transfer. */
    public RequestView pay(Authentication caller, Long id, Long fromAccountId) {
        Long payer = Callers.customerIdOf(caller);
        Open request = openForPayer(id, payer);
        Account from = accounts.findById(fromAccountId)
                .filter(account -> account.getCustomerId().equals(payer))
                .orElseThrow(() -> new ResourceNotFoundException("Account " + fromAccountId + " not found."));
        ExchangeRates.requireHome(from.getCurrency(), "money requests");
        Account to = accounts.findById(request.toAccountId())
                .orElseThrow(() -> new ConflictException("The account this was to be paid into has been closed."));
        transfers.transfer(payer, from.getId(), to.getAccountNumber(), request.amount());
        jdbc.update("update money_requests set status = 'PAID', answered_at = now(), paid_from_account_id = ? "
                + "where id = ?", from.getId(), id);
        // The asker already hears about the money arriving, from the transfer itself.
        events.record("MONEY_REQUEST_PAID", auditId(id), Map.of("customerId", request.requester(),
                "amount", request.amount(), "accountId", from.getId()));
        return received(payer).stream().filter(view -> view.id().equals(id)).findFirst().orElseThrow();
    }

    public void decline(Authentication caller, Long id) {
        Long payer = Callers.customerIdOf(caller);
        Open request = openForPayer(id, payer);
        jdbc.update("update money_requests set status = 'DECLINED', answered_at = now() where id = ?", id);
        // customerId is who is told: the asker.
        events.record("MONEY_REQUEST_DECLINED", auditId(id), Map.of("customerId", request.requester(),
                "amount", request.amount()));
    }

    public void cancel(Authentication caller, Long id) {
        Long requester = Callers.customerIdOf(caller);
        Open request = lock(id).filter(found -> found.requester().equals(requester))
                .orElseThrow(() -> notFound(id));
        requireOpen(request);
        jdbc.update("update money_requests set status = 'CANCELLED', answered_at = now() where id = ?", id);
        events.record("MONEY_REQUEST_CANCELLED", auditId(id), Map.of("customerId", request.payer(),
                "amount", request.amount()));
    }

    /** Marks unanswered requests past their 30 days. The lists already show them as expired before this runs. */
    @Scheduled(cron = "0 50 * * * *")
    public void expireOld() {
        int expired = jdbc.update("""
                update money_requests set status = 'EXPIRED', answered_at = expires_at
                where status = 'REQUESTED' and expires_at <= now()
                """);
        if (expired > 0) {
            log.info("{} money requests expired unanswered", expired);
        }
    }

    private record Open(Long requester, Long payer, Long toAccountId, BigDecimal amount, String status,
            Instant expiresAt) {
    }

    private Open openForPayer(Long id, Long payer) {
        Open request = lock(id).filter(found -> found.payer().equals(payer)).orElseThrow(() -> notFound(id));
        requireOpen(request);
        return request;
    }

    /** Locked, so paying twice at once pays once: the second sees it already paid. */
    private java.util.Optional<Open> lock(Long id) {
        return jdbc.query("""
                select requester_customer_id, payer_customer_id, to_account_id, amount, status, expires_at
                from money_requests where id = ? for update
                """, (row, number) -> new Open(row.getLong(1), row.getLong(2), row.getLong(3),
                        row.getBigDecimal(4), row.getString(5), row.getTimestamp(6).toInstant()), id)
                .stream().findFirst();
    }

    private void requireOpen(Open request) {
        if (!request.status().equals("REQUESTED")) {
            throw new ConflictException("This request has already been " + switch (request.status()) {
                case "PAID" -> "paid";
                case "DECLINED" -> "declined";
                case "CANCELLED" -> "cancelled";
                default -> "closed";
            } + ".");
        }
        if (!request.expiresAt().isAfter(clock.instant())) {
            throw new ConflictException("This request has expired.");
        }
    }

    private static final String SHOWN = """
            (status = 'REQUESTED' or answered_at > now() - make_interval(days => %d))
            """.formatted(SHOWN_FOR.toDays());
    /** Expired is shown as soon as it is true, before the hourly job writes it down. */
    private static final String STATUS = """
            case when status = 'REQUESTED' and expires_at <= now() then 'EXPIRED' else status end
            """;

    private List<RequestView> sent(Long requester) {
        return jdbc.query("""
                select r.id, r.amount, r.note, %s, r.created_at, r.expires_at, r.answered_at,
                       a.account_number, r.payer_account_number, r.split_id, r.payer_address
                from money_requests r join accounts a on a.id = r.to_account_id
                where r.requester_customer_id = ? and %s
                order by (%s = 'REQUESTED') desc, r.id desc limit ?
                """.formatted(STATUS, SHOWN, STATUS), (row, number) -> new RequestView(row.getLong(1),
                        row.getBigDecimal(2), row.getString(3), row.getString(4).strip(), instant(row, 5),
                        instant(row, 6), instant(row, 7), row.getString(8), row.getString(9), null,
                        row.getObject(10, UUID.class), row.getString(11)),
                requester, SHOWN_AT_MOST);
    }

    private List<RequestView> received(Long payer) {
        Map<Long, String> names = new HashMap<>();
        return jdbc.query("""
                select id, amount, note, %s, created_at, expires_at, answered_at, requester_customer_id
                from money_requests
                where payer_customer_id = ? and %s
                order by (%s = 'REQUESTED') desc, id desc limit ?
                """.formatted(STATUS, SHOWN, STATUS), (row, number) -> {
                    long requester = row.getLong(8);
                    String name = names.computeIfAbsent(requester,
                            id -> customerService.nameOf(id).orElse(null));
                    return new RequestView(row.getLong(1), row.getBigDecimal(2), row.getString(3),
                            row.getString(4).strip(), instant(row, 5), instant(row, 6), instant(row, 7), null,
                            null, name, null, null);
                }, payer, SHOWN_AT_MOST);
    }

    private static Instant instant(java.sql.ResultSet row, int column) throws java.sql.SQLException {
        Timestamp value = row.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    /** Request and account ids can be the same number, so the audit log names these "request-<id>". */
    private static String auditId(Long id) {
        return "request-" + id;
    }

    private static ResourceNotFoundException notFound(Long id) {
        return new ResourceNotFoundException("Request " + id + " not found.");
    }
}
