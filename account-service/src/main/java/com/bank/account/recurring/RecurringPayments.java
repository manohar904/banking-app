package com.bank.account.recurring;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Finds payments an account makes again and again to the same account, such as rent or a phone bill, from
 * its transfers out over the last year. Nothing is stored: the list is worked out each time it is asked for.
 * A payment counts as regular when it was sent at least {@value #AT_LEAST} times, about a week or about a
 * month apart each time, and the last one was not long ago. Amounts may change a little, as bills do.
 */
@Service
@Transactional(readOnly = true)
public class RecurringPayments {

    /** How often a regular payment is sent. */
    public enum Every { WEEK, MONTH }

    /** One transfer out, as the finder needs it. */
    record Payment(String toAccountNumber, LocalDate on, BigDecimal amount) {
    }

    /**
     * A payment that looks regular. typicalAmount is the middle of the amounts sent; lowest and highest show
     * how much they varied. nextExpectedOn is a guess from the usual gap. scheduled is true when the account
     * already has an active scheduled payment to the same account.
     */
    public record Found(String toAccountNumber, Every every, int times, BigDecimal typicalAmount,
            BigDecimal lowestAmount, BigDecimal highestAmount, LocalDate firstPaidOn, LocalDate lastPaidOn,
            LocalDate nextExpectedOn, boolean scheduled) {

        Found withScheduled(boolean isScheduled) {
            return new Found(toAccountNumber, every, times, typicalAmount, lowestAmount, highestAmount, firstPaidOn,
                    lastPaidOn, nextExpectedOn, isScheduled);
        }
    }

    static final int AT_LEAST = 3;
    private static final int LOOK_BACK_MONTHS = 13;
    /** Amounts this far either side of the middle one still count as the same bill. */
    private static final BigDecimal AMOUNT_SPREAD = new BigDecimal("0.25");

    private final JdbcTemplate jdbc;
    private final Clock clock;

    RecurringPayments(JdbcTemplate jdbc, @Value("${bank.transfers.time-zone}") ZoneId timeZone) {
        this.jdbc = jdbc;
        this.clock = Clock.system(timeZone);
    }

    /** The account's regular payments, the most recent first. */
    public List<Found> forAccount(Long accountId) {
        LocalDate today = LocalDate.now(clock);
        Timestamp since = Timestamp.from(today.minusMonths(LOOK_BACK_MONTHS).atStartOfDay(clock.getZone()).toInstant());
        List<Payment> payments = jdbc.query("""
                select counterparty_account_number, created_at, amount from account_transactions
                where account_id = ? and type = 'TRANSFER_OUT' and created_at >= ?
                order by created_at
                """, (row, number) -> new Payment(row.getString(1),
                        row.getTimestamp(2).toInstant().atZone(clock.getZone()).toLocalDate(), row.getBigDecimal(3)),
                accountId, since);
        Set<String> scheduled = new TreeSet<>(jdbc.queryForList("""
                select to_account_number from scheduled_payments where from_account_id = ? and status = 'ACTIVE'
                """, String.class, accountId));
        return find(payments, today).stream()
                .map(found -> found.withScheduled(scheduled.contains(found.toAccountNumber())))
                .toList();
    }

    /** The rules, apart from the database so they can be tested on their own. */
    static List<Found> find(List<Payment> payments, LocalDate today) {
        Map<String, List<Payment>> byAccount = new LinkedHashMap<>();
        payments.stream().sorted(Comparator.comparing(Payment::on))
                .forEach(payment -> byAccount.computeIfAbsent(payment.toAccountNumber(), key -> new ArrayList<>())
                        .add(payment));
        List<Found> found = new ArrayList<>();
        byAccount.forEach((account, sent) -> regular(account, sent, today).ifPresent(found::add));
        found.sort(Comparator.comparing(Found::lastPaidOn).reversed().thenComparing(Found::toAccountNumber));
        return found;
    }

    private static java.util.Optional<Found> regular(String account, List<Payment> sent, LocalDate today) {
        // Several payments on one day (a payment split in two, say) count as one, with their total.
        Map<LocalDate, BigDecimal> byDay = new LinkedHashMap<>();
        sent.forEach(payment -> byDay.merge(payment.on(), payment.amount(), BigDecimal::add));
        if (byDay.size() < AT_LEAST) {
            return java.util.Optional.empty();
        }
        List<LocalDate> days = new ArrayList<>(byDay.keySet());
        Every every = null;
        for (int i = 1; i < days.size(); i++) {
            Every gap = gapKind(ChronoUnit.DAYS.between(days.get(i - 1), days.get(i)));
            if (gap == null || (every != null && gap != every)) {
                return java.util.Optional.empty();
            }
            every = gap;
        }
        LocalDate last = days.getLast();
        long usualGap = every == Every.WEEK ? 7 : 31;
        // Stopped: the next one is well overdue.
        if (ChronoUnit.DAYS.between(last, today) > usualGap * 2) {
            return java.util.Optional.empty();
        }
        List<BigDecimal> amounts = byDay.values().stream().sorted().toList();
        BigDecimal middle = amounts.get(amounts.size() / 2);
        BigDecimal spread = middle.multiply(AMOUNT_SPREAD);
        boolean similar = amounts.stream()
                .allMatch(amount -> amount.subtract(middle).abs().compareTo(spread) <= 0);
        if (!similar) {
            return java.util.Optional.empty();
        }
        LocalDate next = every == Every.WEEK ? last.plusWeeks(1) : last.plusMonths(1);
        return java.util.Optional.of(new Found(account, every, byDay.size(), middle.setScale(2, RoundingMode.UNNECESSARY),
                amounts.getFirst(), amounts.getLast(), days.getFirst(), last, next, false));
    }

    /** About a week (6 to 8 days) or about a month (25 to 35 days, as months and paydays vary); else null. */
    static Every gapKind(long days) {
        if (days >= 6 && days <= 8) {
            return Every.WEEK;
        }
        if (days >= 25 && days <= 35) {
            return Every.MONTH;
        }
        return null;
    }
}
