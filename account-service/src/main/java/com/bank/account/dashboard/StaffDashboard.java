package com.bank.account.dashboard;

import com.bank.account.TransactionType;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The bank at a glance, for staff: what is held, lent and owed, what needs looking at, and money moving over the
 * last two weeks. Worked out from the database each time it is asked for. Customers and help requests live in
 * customer-service; the page asks it for those.
 */
@Service
@Transactional(readOnly = true)
public class StaffDashboard {

    static final int DAYS = 14;

    /** One day's money in and out over all accounts, and how many transfers customers sent. */
    public record Day(LocalDate day, BigDecimal moneyIn, BigDecimal moneyOut, long customerTransfers) {
    }

    public record Figures(long accounts, long customersWithAccounts, long jointAccounts, BigDecimal heldInChecking,
            BigDecimal heldInSavings, BigDecimal setAsideInPots, long overdrawnAccounts, BigDecimal overdrawnBy,
            long activeLoans, BigDecimal loansOutstanding, long loanRequestsWaiting, long activeCards,
            BigDecimal owedOnCards, long openFlags, long newAccountsThisMonth, BigDecimal heldInFixedDeposits,
            BigDecimal heldInRecurringDeposits,
            long openDisputes, List<Day> lastDays) {
    }

    private final JdbcTemplate jdbc;
    private final Clock clock;

    StaffDashboard(JdbcTemplate jdbc, @Value("${bank.transfers.time-zone}") ZoneId timeZone) {
        this.jdbc = jdbc;
        this.clock = Clock.system(timeZone);
    }

    public Figures figures() {
        Map<String, Object> accounts = jdbc.queryForMap("""
                select count(*) as accounts, count(distinct customer_id) as customers,
                       coalesce(round(sum(greatest(balance, 0) * rate) filter (where type = 'CHECKING'), 2), 0) as checking,
                       coalesce(round(sum(balance * rate) filter (where type = 'SAVINGS'), 2), 0) as savings,
                       coalesce(round(sum(set_aside * rate), 2), 0) as pots,
                       count(*) filter (where balance < 0) as overdrawn,
                       coalesce(round(-sum(balance * rate) filter (where balance < 0), 2), 0) as overdrawn_by
                -- In rupees: accounts in other currencies at today's rates.
                from (select a.*, coalesce(r.inr_per_unit, 1) as rate
                      from accounts a left join exchange_rates r on r.currency = a.currency) a
                """);
        Map<String, Object> loans = jdbc.queryForMap("""
                select count(*) filter (where status = 'ACTIVE') as active,
                       coalesce(sum(remaining_principal) filter (where status = 'ACTIVE'), 0) as outstanding,
                       count(*) filter (where status = 'REQUESTED') as waiting
                from loans
                """);
        Map<String, Object> cards = jdbc.queryForMap("""
                select count(*) filter (where status <> 'CLOSED') as active, coalesce(sum(owed), 0) as owed from cards
                """);
        LocalDate today = LocalDate.now(clock);
        Long joint = jdbc.queryForObject("select count(distinct account_id) from account_holders", Long.class);
        Long openFlags = jdbc.queryForObject("select count(*) from payment_flags where status = 'OPEN'", Long.class);
        BigDecimal fixedDeposits = jdbc.queryForObject(
                "select coalesce(sum(principal), 0) from fixed_deposits where status = 'ACTIVE'", BigDecimal.class);
        BigDecimal recurringDeposits = jdbc.queryForObject("""
                select coalesce(sum(p.amount), 0) from recurring_deposit_payments p
                join recurring_deposits d on d.id = p.deposit_id where d.status = 'ACTIVE'""", BigDecimal.class);
        Long openDisputes = jdbc.queryForObject("select count(*) from disputes where status = 'OPEN'", Long.class);
        Long newAccounts = jdbc.queryForObject("select count(*) from accounts where created_at >= ?", Long.class,
                start(today.withDayOfMonth(1)));
        return new Figures(number(accounts, "accounts"), number(accounts, "customers"), joint,
                (BigDecimal) accounts.get("checking"), (BigDecimal) accounts.get("savings"),
                (BigDecimal) accounts.get("pots"), number(accounts, "overdrawn"), (BigDecimal) accounts.get("overdrawn_by"),
                number(loans, "active"), (BigDecimal) loans.get("outstanding"), number(loans, "waiting"),
                number(cards, "active"), (BigDecimal) cards.get("owed"), openFlags, newAccounts, fixedDeposits,
                recurringDeposits, openDisputes, lastDays(today));
    }

    /** Oldest first, ending today. Money moved between two of the bank's accounts counts on both sides. */
    private List<Day> lastDays(LocalDate today) {
        LocalDate first = today.minusDays(DAYS - 1L);
        String moneyOut = TransactionType.MONEY_OUT.stream().map(type -> "'" + type.name() + "'")
                .collect(Collectors.joining(", "));
        Map<LocalDate, Day> found = new java.util.HashMap<>();
        jdbc.query("""
                select (created_at at time zone ?)::date as day,
                       coalesce(sum(amount_inr) filter (where type not in (%1$s)), 0),
                       coalesce(sum(amount_inr) filter (where type in (%1$s)), 0),
                       count(*) filter (where type = 'TRANSFER_OUT' and by_customer)
                from account_transactions where created_at >= ?
                group by 1
                """.formatted(moneyOut), (row) -> {
                    LocalDate day = row.getDate(1).toLocalDate();
                    found.put(day, new Day(day, row.getBigDecimal(2), row.getBigDecimal(3), row.getLong(4)));
                }, clock.getZone().getId(), start(first));
        List<Day> days = new ArrayList<>();
        for (LocalDate day = first; !day.isAfter(today); day = day.plusDays(1)) {
            days.add(found.getOrDefault(day, new Day(day, BigDecimal.ZERO, BigDecimal.ZERO, 0)));
        }
        return days;
    }

    private Timestamp start(LocalDate day) {
        return Timestamp.from(day.atStartOfDay(clock.getZone()).toInstant());
    }

    private static long number(Map<String, Object> row, String column) {
        return ((Number) row.get(column)).longValue();
    }
}
