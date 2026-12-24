package com.bank.account;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * A cooling-off period for new payees. For the first hours after a customer first pays an account, or saves it as a
 * payee, they can send it at most limit in total. Someone who took over their sign-in, or talked them into paying a
 * stranger, can't empty the account in one go, and the customer has time to notice the emails. The customer's own
 * accounts and joint accounts they hold are never new. Hours of 0 turn this off.
 */
@Service
@Transactional(readOnly = true)
public class NewPayeeCoolingOff {

    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("d MMM 'at' HH:mm", Locale.ENGLISH);

    private final JdbcTemplate jdbc;
    private final AccountRepository accounts;
    private final Duration period;
    private final BigDecimal limit;
    private final Clock clock;

    NewPayeeCoolingOff(JdbcTemplate jdbc, AccountRepository accounts,
            @Value("${bank.transfers.new-payee.hours}") int hours,
            @Value("${bank.transfers.new-payee.limit}") BigDecimal limit,
            @Value("${bank.transfers.time-zone}") ZoneId timeZone) {
        this.jdbc = jdbc;
        this.accounts = accounts;
        this.period = Duration.ofHours(hours);
        this.limit = limit;
        this.clock = Clock.system(timeZone);
    }

    /** Refuses the transfer when it would take what was sent to a new payee over the limit. */
    public void check(Long customerId, String toAccountNumber, BigDecimal amount) {
        if (period.isZero()) {
            return;
        }
        boolean own = accounts.findByAccountNumber(toAccountNumber)
                .map(to -> accounts.isHeldBy(to.getId(), customerId)).orElse(false);
        if (own) {
            return;
        }
        Instant now = clock.instant();
        // When this account became known to the customer: their first transfer to it, or saving it as a payee.
        Timestamp firstPaid = jdbc.queryForObject("""
                select min(t.created_at) from account_transactions t join accounts a on a.id = t.account_id
                where t.type = 'TRANSFER_OUT' and t.counterparty_account_number = ?
                  and coalesce(t.sent_by_customer_id, a.customer_id) = ?
                """, Timestamp.class, toAccountNumber, customerId);
        Timestamp saved = jdbc.queryForObject(
                "select min(created_at) from payees where customer_id = ? and account_number = ?", Timestamp.class,
                customerId, toAccountNumber);
        Instant knownSince = earliest(firstPaid, saved, now);
        Instant coolingOffEnds = knownSince.plus(period);
        if (!now.isBefore(coolingOffEnds)) {
            return;
        }
        BigDecimal sent = jdbc.queryForObject("""
                select coalesce(sum(t.amount_inr), 0) from account_transactions t join accounts a on a.id = t.account_id
                where t.type = 'TRANSFER_OUT' and t.counterparty_account_number = ?
                  and coalesce(t.sent_by_customer_id, a.customer_id) = ? and t.created_at >= ?
                """, BigDecimal.class, toAccountNumber, customerId, Timestamp.from(knownSince));
        BigDecimal left = limit.subtract(sent).max(BigDecimal.ZERO);
        if (amount.compareTo(left) > 0) {
            String when = WHEN.format(coolingOffEnds.atZone(clock.getZone())) + " " + clock.getZone().getId();
            throw new TransferLimitExceededException("This is a new payee. For the first " + period.toHours()
                    + " hours you can send them up to " + limit.toPlainString() + " in total"
                    + (sent.signum() > 0 ? ", and " + left.toPlainString() + " is left" : "")
                    + ". You can send more after " + when + ".");
        }
    }

    private static Instant earliest(Timestamp first, Timestamp second, Instant otherwise) {
        Instant earliest = otherwise;
        if (first != null && first.toInstant().isBefore(earliest)) {
            earliest = first.toInstant();
        }
        if (second != null && second.toInstant().isBefore(earliest)) {
            earliest = second.toInstant();
        }
        return earliest;
    }
}
