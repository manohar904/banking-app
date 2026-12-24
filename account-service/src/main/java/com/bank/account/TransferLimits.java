package com.bank.account;

import com.bank.common.events.DomainEvents;
import java.math.BigDecimal;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Each customer's daily transfer limit. It is the bank's (bank.transfers.customer-daily-limit) unless staff set
 * another, for good or for today only. A customer may set their own lower one, but never raise it: someone who got
 * into their account can't either. A limit for today only replaces everything else that day, the customer's own
 * lower one too, as it is set when the customer asks for it. Every change is recorded as TRANSFER_LIMIT_CHANGED,
 * which goes in the audit log and is always emailed to the customer.
 */
@Service
@Transactional
public class TransferLimits {

    /**
     * Everything that makes up a customer's limit. dailyLimit is the one that counts today; usualLimit is what it is
     * on a day without a limit for today only. staffLimit, todayLimit and ownLimit are null when not set.
     */
    public record Limits(BigDecimal dailyLimit, BigDecimal usualLimit, BigDecimal bankLimit, BigDecimal staffLimit,
            BigDecimal todayLimit, BigDecimal ownLimit, BigDecimal parentLimit, BigDecimal maxLimit) {
    }

    private record Row(BigDecimal staffLimit, BigDecimal todayLimit, LocalDate todayOn, BigDecimal ownLimit,
            BigDecimal parentLimit) {
        static final Row NONE = new Row(null, null, null, null, null);
    }

    private final JdbcTemplate jdbc;
    private final DomainEvents events;
    private final BigDecimal bankLimit;
    private final BigDecimal maxLimit;
    private final Clock clock;

    TransferLimits(JdbcTemplate jdbc, DomainEvents events,
            @Value("${bank.transfers.customer-daily-limit}") BigDecimal bankLimit,
            @Value("${bank.transfers.customer-daily-limit-max}") BigDecimal maxLimit,
            @Value("${bank.transfers.time-zone}") ZoneId timeZone) {
        this.jdbc = jdbc;
        this.events = events;
        this.bankLimit = bankLimit;
        this.maxLimit = maxLimit;
        this.clock = Clock.system(timeZone);
    }

    /** The limit that counts today. */
    @Transactional(readOnly = true)
    public BigDecimal today(Long customerId) {
        return limits(customerId).dailyLimit();
    }

    @Transactional(readOnly = true)
    public Limits limits(Long customerId) {
        Row row = row(customerId);
        BigDecimal usual = row.staffLimit() != null ? row.staffLimit() : bankLimit;
        if (row.ownLimit() != null) {
            usual = usual.min(row.ownLimit());
        }
        if (row.parentLimit() != null) {
            usual = usual.min(row.parentLimit());
        }
        boolean forToday = row.todayOn() != null && row.todayOn().equals(LocalDate.now(clock));
        return new Limits(forToday ? row.todayLimit() : usual, usual, bankLimit, row.staffLimit(),
                forToday ? row.todayLimit() : null, row.ownLimit(), row.parentLimit(), maxLimit);
    }

    /** Staff only. todayOnly: just for today, after which the usual limit is back. */
    public Limits setByStaff(Long customerId, BigDecimal limit, boolean todayOnly) {
        if (limit.compareTo(maxLimit) > 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "The highest daily transfer limit is " + maxLimit.toPlainString() + ".");
        }
        if (todayOnly) {
            upsert(customerId, "today_limit = ?, today_on = ?", limit, Date.valueOf(LocalDate.now(clock)));
        } else {
            upsert(customerId, "staff_limit = ?", limit);
        }
        return changed(customerId, todayOnly ? "TODAY_ONLY" : "STAFF_LIMIT");
    }

    /** Staff only. Back to the bank's limit; a limit for today only ends too. The customer's own lower one stays. */
    public Limits resetByStaff(Long customerId) {
        upsert(customerId, "staff_limit = null, today_limit = null, today_on = null");
        return changed(customerId, "BANK_LIMIT");
    }

    /** The customer's own lower limit. It can't be above what the bank or staff allow. */
    public Limits setOwn(Long customerId, BigDecimal limit) {
        Row row = row(customerId);
        BigDecimal allowed = row.staffLimit() != null ? row.staffLimit() : bankLimit;
        if (row.parentLimit() != null) {
            allowed = allowed.min(row.parentLimit());
        }
        if (limit.compareTo(allowed) > 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "You can only lower your limit, to at most "
                    + allowed.toPlainString() + ". To raise it, ask the bank through Help.");
        }
        upsert(customerId, "own_limit = ?", limit);
        return changed(customerId, "OWN_LIMIT");
    }

    public Limits removeOwn(Long customerId) {
        upsert(customerId, "own_limit = null");
        return changed(customerId, "OWN_LIMIT_REMOVED");
    }

    /**
     * A child's parent sets a lower limit for them. Like the child's own, it can't be above what the bank or staff
     * allow; unlike it, the child can't remove it.
     */
    public Limits setByParent(Long childCustomerId, BigDecimal limit) {
        Row row = row(childCustomerId);
        BigDecimal allowed = row.staffLimit() != null ? row.staffLimit() : bankLimit;
        if (limit.compareTo(allowed) > 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "A child's limit can only be lower than the bank's, at most " + allowed.toPlainString() + ".");
        }
        upsert(childCustomerId, "parent_limit = ?", limit);
        return changed(childCustomerId, "PARENT_LIMIT");
    }

    /** Removes the parent's limit, if there is one: by the parent, or when the child is no longer linked to them. */
    public Limits removeByParent(Long childCustomerId) {
        if (row(childCustomerId).parentLimit() == null) {
            return limits(childCustomerId);
        }
        upsert(childCustomerId, "parent_limit = null");
        return changed(childCustomerId, "PARENT_LIMIT_REMOVED");
    }

    private Limits changed(Long customerId, String change) {
        Limits now = limits(customerId);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("customerId", customerId);
        data.put("change", change);
        data.put("dailyLimit", now.dailyLimit());
        data.put("usualLimit", now.usualLimit());
        events.record("TRANSFER_LIMIT_CHANGED", customerId, data);
        return now;
    }

    /** Inserts the customer's row if there is none, then makes the change. */
    private void upsert(Long customerId, String set, Object... values) {
        Timestamp now = Timestamp.from(clock.instant());
        jdbc.update("insert into customer_transfer_limits (customer_id, updated_at) values (?, ?)"
                + " on conflict (customer_id) do nothing", customerId, now);
        Object[] arguments = new Object[values.length + 2];
        System.arraycopy(values, 0, arguments, 0, values.length);
        arguments[values.length] = now;
        arguments[values.length + 1] = customerId;
        jdbc.update("update customer_transfer_limits set " + set + ", updated_at = ? where customer_id = ?",
                arguments);
    }

    private Row row(Long customerId) {
        List<Row> rows = jdbc.query("""
                select staff_limit, today_limit, today_on, own_limit, parent_limit from customer_transfer_limits
                where customer_id = ?
                """, (result, number) -> new Row(result.getBigDecimal(1), result.getBigDecimal(2),
                        result.getObject(3, LocalDate.class), result.getBigDecimal(4), result.getBigDecimal(5)), customerId);
        return rows.isEmpty() ? Row.NONE : rows.get(0);
    }
}
