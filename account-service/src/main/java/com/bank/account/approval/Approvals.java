package com.bank.account.approval;

import com.bank.account.AccountService;
import com.bank.account.TransferLimits;
import com.bank.account.card.CardService;
import com.bank.account.currency.ExchangeRates;
import com.bank.account.overdraft.Overdrafts;
import com.bank.common.ConflictException;
import com.bank.common.ResourceNotFoundException;
import com.bank.common.events.DomainEvents;
import com.bank.common.security.Callers;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Second approval. A staff action that needs it is not carried out: it is stored as a request, and the controller
 * answers 202 with it. A second member of staff, never the one who asked, approves it, and only then is it carried out,
 * by the same code as always and checked again then (a withdrawal still needs the money to be there). If it can't be
 * done at that moment, nothing changes and it keeps waiting. Requests lapse after bank.approvals.hours.
 *
 * <p>What needs it: a deposit, withdrawal or staff transfer of bank.approvals.amount or more (in rupees), any
 * overdraft increase, any raise of a customer's daily transfer limit, and a credit card limit of
 * bank.approvals.card-limit or more. Lowering things never does. bank.approvals.enabled=false turns it all off.
 */
@Service
@Transactional
public class Approvals {

    public enum Kind { DEPOSIT, WITHDRAWAL, TRANSFER, OVERDRAFT, TRANSFER_LIMIT, TRANSFER_LIMIT_RESET, CARD_ISSUE, CARD_LIMIT }

    /** status is PENDING, APPROVED, REJECTED, CANCELLED or EXPIRED (pending past expiresAt). */
    public record Approval(Long id, Kind kind, Long customerId, String summary, String status, Long requestedByUserId,
            Instant requestedAt, Instant expiresAt, Long decidedByUserId, Instant decidedAt, String note,
            boolean approvalRequired) {
    }

    private static final TypeReference<Map<String, String>> PAYLOAD = new TypeReference<>() {
    };

    private final JdbcTemplate jdbc;
    private final DomainEvents events;
    private final JsonMapper json;
    private final ExchangeRates rates;
    private final AccountService accounts;
    private final Overdrafts overdrafts;
    private final TransferLimits limits;
    private final CardService cards;
    private final boolean enabled;
    private final BigDecimal amount;
    private final BigDecimal cardLimit;
    private final Duration lasts;
    private final Clock clock = Clock.systemUTC();

    Approvals(JdbcTemplate jdbc, DomainEvents events, JsonMapper json, ExchangeRates rates, AccountService accounts,
            Overdrafts overdrafts, TransferLimits limits, CardService cards,
            @Value("${bank.approvals.enabled}") boolean enabled,
            @Value("${bank.approvals.amount}") BigDecimal amount,
            @Value("${bank.approvals.card-limit}") BigDecimal cardLimit,
            @Value("${bank.approvals.hours}") long hours) {
        this.jdbc = jdbc;
        this.events = events;
        this.json = json;
        this.rates = rates;
        this.accounts = accounts;
        this.overdrafts = overdrafts;
        this.limits = limits;
        this.cards = cards;
        this.enabled = enabled;
        this.amount = amount;
        this.cardLimit = cardLimit;
        this.lasts = Duration.ofHours(hours);
    }

    /** Money moved by staff on this account: from bank.approvals.amount in rupees. */
    @Transactional(readOnly = true)
    public boolean neededForMoney(Long accountId, BigDecimal money) {
        return enabled && rates.toInr(accounts.get(accountId).currency(), money).compareTo(amount) >= 0;
    }

    public boolean neededForCardLimit(BigDecimal limit) {
        return enabled && limit.compareTo(cardLimit) >= 0;
    }

    /** Raises: any, however small. */
    public boolean neededForRaise(BigDecimal now, BigDecimal asked) {
        return enabled && asked.compareTo(now) > 0;
    }

    /** Stores the request; nothing is carried out. The answer to give the member of staff who asked. */
    public ResponseEntity<Approval> ask(Authentication caller, Kind kind, Long customerId, Map<String, Object> payload,
            String summary) {
        Map<String, String> stored = new LinkedHashMap<>();
        payload.forEach((key, value) -> stored.put(key, value instanceof BigDecimal decimal ? decimal.toPlainString()
                : String.valueOf(value)));
        Instant now = clock.instant();
        Long id = jdbc.queryForObject("""
                insert into approvals (kind, customer_id, payload, summary, requested_by_user_id, requested_at, expires_at)
                values (?, ?, ?, ?, ?, ?, ?) returning id""", Long.class, kind.name(), customerId,
                json.writeValueAsString(stored), summary, userIdOf(caller), Timestamp.from(now),
                Timestamp.from(now.plus(lasts)));
        events.record("APPROVAL_REQUESTED", auditId(id), customerData(kind, customerId));
        return ResponseEntity.accepted().body(find(id));
    }

    /** Waiting ones (expired too, until decided) oldest first, or the latest 100 decided. */
    @Transactional(readOnly = true)
    public List<Approval> list(boolean waiting) {
        return waiting
                ? jdbc.query("select * from approvals where status = 'PENDING' order by requested_at", this::row)
                : jdbc.query("select * from approvals where status <> 'PENDING' order by decided_at desc limit 100",
                        this::row);
    }

    /** By a member of staff who didn't ask for it. Carries it out now, or changes nothing if it can't be done. */
    public Approval approve(Authentication caller, Long id) {
        Long me = userIdOf(caller);
        Approval approval = lockPending(id);
        if (me.equals(approval.requestedByUserId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "You asked for this, so another member of staff must approve it.");
        }
        if ("EXPIRED".equals(approval.status())) {
            throw new ConflictException("This request has lapsed. Ask for it again if it is still needed.");
        }
        carryOut(approval.kind(), payload(id));
        decide(id, "APPROVED", me, null);
        Map<String, Object> data = customerData(approval.kind(), approval.customerId());
        data.put("requestedByUserId", approval.requestedByUserId());
        events.record("APPROVAL_APPROVED", auditId(id), data);
        return find(id);
    }

    /** Turned down by another member of staff, or taken back by the one who asked. */
    public Approval reject(Authentication caller, Long id, String note) {
        Long me = userIdOf(caller);
        Approval approval = lockPending(id);
        boolean own = me.equals(approval.requestedByUserId());
        if (!own && !Callers.isManager(caller)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only a manager can turn down a colleague's request.");
        }
        decide(id, own ? "CANCELLED" : "REJECTED", me, note == null || note.isBlank() ? null : note.strip());
        events.record(own ? "APPROVAL_CANCELLED" : "APPROVAL_REJECTED", auditId(id),
                customerData(approval.kind(), approval.customerId()));
        return find(id);
    }

    private void carryOut(Kind kind, Map<String, String> p) {
        switch (kind) {
            case DEPOSIT -> accounts.deposit(id(p, "accountId"), money(p, "amount"));
            case WITHDRAWAL -> accounts.withdraw(id(p, "accountId"), money(p, "amount"));
            case TRANSFER -> accounts.transfer(id(p, "accountId"), p.get("toAccountNumber"), money(p, "amount"));
            case OVERDRAFT -> overdrafts.setLimit(id(p, "accountId"), money(p, "limit"));
            case TRANSFER_LIMIT -> limits.setByStaff(id(p, "customerId"), money(p, "limit"),
                    Boolean.parseBoolean(p.get("todayOnly")));
            case TRANSFER_LIMIT_RESET -> limits.resetByStaff(id(p, "customerId"));
            case CARD_ISSUE -> cards.issue(id(p, "customerId"), money(p, "creditLimit"));
            case CARD_LIMIT -> cards.changeLimit(id(p, "cardId"), money(p, "creditLimit"));
        }
    }

    private Approval lockPending(Long id) {
        List<String> status = jdbc.queryForList("select status from approvals where id = ? for update", String.class, id);
        if (status.isEmpty()) {
            throw new ResourceNotFoundException("Approval " + id + " not found.");
        }
        if (!"PENDING".equals(status.get(0))) {
            throw new ConflictException("This request was already " + status.get(0).toLowerCase() + ".");
        }
        return find(id);
    }

    private void decide(Long id, String status, Long by, String note) {
        jdbc.update("update approvals set status = ?, decided_by_user_id = ?, decided_at = ?, note = ? where id = ?",
                status, by, Timestamp.from(clock.instant()), note, id);
    }

    private Approval find(Long id) {
        return jdbc.queryForObject("select * from approvals where id = ?", this::row, id);
    }

    private Map<String, String> payload(Long id) {
        return json.readValue(jdbc.queryForObject("select payload from approvals where id = ?", String.class, id), PAYLOAD);
    }

    private Approval row(java.sql.ResultSet r, int n) throws java.sql.SQLException {
        Instant expires = r.getTimestamp("expires_at").toInstant();
        String status = r.getString("status");
        if ("PENDING".equals(status) && !clock.instant().isBefore(expires)) {
            status = "EXPIRED";
        }
        Timestamp decided = r.getTimestamp("decided_at");
        return new Approval(r.getLong("id"), Kind.valueOf(r.getString("kind")), (Long) r.getObject("customer_id"),
                r.getString("summary"), status, r.getLong("requested_by_user_id"),
                r.getTimestamp("requested_at").toInstant(), expires, (Long) r.getObject("decided_by_user_id"),
                decided == null ? null : decided.toInstant(), r.getString("note"), true);
    }

    private static Map<String, Object> customerData(Kind kind, Long customerId) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("kind", kind.name());
        if (customerId != null) {
            data.put("customerId", customerId);
        }
        return data;
    }

    private static Long id(Map<String, String> payload, String key) {
        return Long.valueOf(payload.get(key));
    }

    private static BigDecimal money(Map<String, String> payload, String key) {
        return new BigDecimal(payload.get(key));
    }

    static String auditId(Long id) {
        return "approval-" + id;
    }

    private static Long userIdOf(Authentication caller) {
        return Callers.userIdOf(((JwtAuthenticationToken) caller).getToken());
    }
}
