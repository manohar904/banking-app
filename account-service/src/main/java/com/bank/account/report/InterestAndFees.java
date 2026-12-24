package com.bank.account.report;

import com.bank.account.statement.StatementCsv;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Interest and fees over a year, month by month, for staff: interest the bank paid on savings, and interest it
 * took on overdrafts, loans and credit cards. Worked out from the ledgers each time; months start at midnight in
 * the bank's time zone.
 */
@Service
@Transactional(readOnly = true)
public class InterestAndFees {

    /** One month. earned is what the bank took in; net is earned less what it paid out on savings. */
    public record Month(String month, BigDecimal savingsInterestPaid, BigDecimal overdraftInterest,
            BigDecimal loanInterest, BigDecimal cardInterest, BigDecimal earned, BigDecimal net) {
    }

    public record Report(int year, List<Month> months, Month total) {
    }

    private static final BigDecimal ZERO = BigDecimal.ZERO.setScale(2);

    private final JdbcTemplate jdbc;
    private final Clock clock;

    InterestAndFees(JdbcTemplate jdbc, @Value("${bank.transfers.time-zone}") ZoneId timeZone) {
        this.jdbc = jdbc;
        this.clock = Clock.system(timeZone);
    }

    /** Every month of the year, up to this one when it is this year. */
    public Report forYear(int year) {
        LocalDate today = LocalDate.now(clock);
        if (year > today.getYear() || year < 2000) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Pick a year from 2000 to this one.");
        }
        String zone = clock.getZone().getId();
        Timestamp from = start(LocalDate.of(year, 1, 1));
        Timestamp until = start(LocalDate.of(year + 1, 1, 1));
        Map<String, BigDecimal> savings = byMonth("""
                select to_char(created_at at time zone ?, 'YYYY-MM'), sum(amount_inr) from account_transactions
                where type = 'INTEREST' and created_at >= ? and created_at < ? group by 1
                """, zone, from, until);
        Map<String, BigDecimal> overdraft = byMonth("""
                select to_char(created_at at time zone ?, 'YYYY-MM'), sum(amount_inr) from account_transactions
                where type = 'OVERDRAFT_INTEREST' and created_at >= ? and created_at < ? group by 1
                """, zone, from, until);
        Map<String, BigDecimal> loans = byMonth("""
                select to_char(created_at at time zone ?, 'YYYY-MM'), sum(interest) from loan_repayments
                where created_at >= ? and created_at < ? group by 1
                """, zone, from, until);
        Map<String, BigDecimal> cards = byMonth("""
                select to_char(created_at at time zone ?, 'YYYY-MM'), sum(amount) from card_transactions
                where type = 'INTEREST' and created_at >= ? and created_at < ? group by 1
                """, zone, from, until);
        List<Month> months = new ArrayList<>();
        YearMonth last = year == today.getYear() ? YearMonth.from(today) : YearMonth.of(year, 12);
        for (YearMonth month = YearMonth.of(year, 1); !month.isAfter(last); month = month.plusMonths(1)) {
            String key = month.toString();
            months.add(month(key, savings.getOrDefault(key, ZERO), overdraft.getOrDefault(key, ZERO),
                    loans.getOrDefault(key, ZERO), cards.getOrDefault(key, ZERO)));
        }
        Month total = month(String.valueOf(year), sum(months, Month::savingsInterestPaid),
                sum(months, Month::overdraftInterest), sum(months, Month::loanInterest), sum(months, Month::cardInterest));
        return new Report(year, months, total);
    }

    /** The same report as a CSV, for a spreadsheet. */
    public byte[] csv(int year) {
        Report report = forYear(year);
        StatementCsv csv = new StatementCsv("Month", "Savings interest paid", "Overdraft interest", "Loan interest",
                "Card interest", "Taken in", "Net");
        for (Month month : report.months()) {
            csv.row(month.month(), month.savingsInterestPaid(), month.overdraftInterest(), month.loanInterest(),
                    month.cardInterest(), month.earned(), month.net());
        }
        Month total = report.total();
        csv.row("Total " + year, total.savingsInterestPaid(), total.overdraftInterest(), total.loanInterest(),
                total.cardInterest(), total.earned(), total.net());
        return csv.toBytes();
    }

    private static Month month(String name, BigDecimal savings, BigDecimal overdraft, BigDecimal loans,
            BigDecimal cards) {
        BigDecimal earned = overdraft.add(loans).add(cards);
        return new Month(name, savings, overdraft, loans, cards, earned, earned.subtract(savings));
    }

    private static BigDecimal sum(List<Month> months, java.util.function.Function<Month, BigDecimal> part) {
        return months.stream().map(part).reduce(ZERO, BigDecimal::add);
    }

    private Map<String, BigDecimal> byMonth(String sql, Object... args) {
        Map<String, BigDecimal> found = new HashMap<>();
        jdbc.query(sql, (row) -> {
            found.put(row.getString(1), row.getBigDecimal(2).setScale(2));
        }, args);
        return found;
    }

    private Timestamp start(LocalDate day) {
        return Timestamp.from(day.atStartOfDay(clock.getZone()).toInstant());
    }
}
