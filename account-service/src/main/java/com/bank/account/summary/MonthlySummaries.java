package com.bank.account.summary;

import com.bank.account.TransactionType;
import com.bank.common.events.DomainEvents;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Once a month, a summary of the month before for each customer: per account, the money in, the money out and
 * the balance at the end of the month. Recorded as a MONTHLY_SUMMARY event, which customer-service turns into an
 * email (for customers with transaction emails on) and a notification. monthly_summaries remembers who has had
 * which month, so each customer hears once per month even with two copies of the service.
 */
@Service
public class MonthlySummaries {

    /**
     * One account's month. accountEnding is the last four digits, as in other events. Amounts are in the account's
     * currency; moneyInInr and moneyOutInr are their value in rupees when each entry was made, for the totals.
     */
    public record AccountMonth(String accountEnding, String type, BigDecimal moneyIn, BigDecimal moneyOut,
            BigDecimal closingBalance, String currency, BigDecimal moneyInInr, BigDecimal moneyOutInr) {
    }

    private static final int BATCH = 200;

    private final JdbcTemplate jdbc;
    private final DomainEvents events;
    private final Clock clock;

    MonthlySummaries(JdbcTemplate jdbc, DomainEvents events, @Value("${bank.transfers.time-zone}") ZoneId timeZone) {
        this.jdbc = jdbc;
        this.events = events;
        this.clock = Clock.system(timeZone);
    }

    /** The month to summarise now: the one before this one. */
    public YearMonth dueMonth() {
        return YearMonth.now(clock).minusMonths(1);
    }

    /** Customers with an account open before the end of the month who have not had its summary yet. */
    @Transactional(readOnly = true)
    public List<Long> dueCustomers(YearMonth month) {
        return jdbc.queryForList("""
                select distinct a.customer_id from accounts a
                where a.created_at < ?
                  and not exists (select 1 from monthly_summaries s where s.customer_id = a.customer_id and s.month = ?)
                order by a.customer_id limit ?
                """, Long.class, start(month.plusMonths(1)), month.atDay(1), BATCH);
    }

    /** Sends one customer's summary, unless they have had it already. True when it was sent now. */
    @Transactional
    public boolean send(Long customerId, YearMonth month) {
        try {
            jdbc.update("insert into monthly_summaries (customer_id, month, sent_at) values (?, ?, ?)", customerId,
                    month.atDay(1), Timestamp.from(clock.instant()));
        } catch (DuplicateKeyException e) {
            return false; // Another copy of the service got there first.
        }
        List<AccountMonth> accounts = accountsOf(customerId, month);
        if (accounts.isEmpty()) {
            return false;
        }
        BigDecimal totalIn = accounts.stream().map(AccountMonth::moneyInInr).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal totalOut = accounts.stream().map(AccountMonth::moneyOutInr).reduce(BigDecimal.ZERO, BigDecimal::add);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("customerId", customerId);
        data.put("month", month.toString());
        data.put("moneyIn", totalIn);
        data.put("moneyOut", totalOut);
        data.put("accounts", accounts.stream().map(account -> Map.of("accountEnding", account.accountEnding(),
                "type", account.type(), "moneyIn", account.moneyIn(), "moneyOut", account.moneyOut(),
                "closingBalance", account.closingBalance(), "currency", account.currency())).toList());
        events.record("MONTHLY_SUMMARY", "customer-" + customerId, data);
        return true;
    }

    /** Each account the customer had at the end of the month, oldest first. */
    List<AccountMonth> accountsOf(Long customerId, YearMonth month) {
        Timestamp from = start(month);
        Timestamp to = start(month.plusMonths(1));
        String moneyOut = TransactionType.MONEY_OUT.stream().map(type -> "'" + type.name() + "'")
                .collect(Collectors.joining(", "));
        List<AccountMonth> found = new ArrayList<>();
        jdbc.query("""
                select a.account_number, a.type,
                       coalesce(sum(t.amount) filter (where t.type not in (%1$s)), 0),
                       coalesce(sum(t.amount) filter (where t.type in (%1$s)), 0),
                       coalesce((select l.balance_after from account_transactions l
                                 where l.account_id = a.id and l.created_at < ? order by l.id desc limit 1), 0),
                       a.currency,
                       coalesce(sum(t.amount_inr) filter (where t.type not in (%1$s)), 0),
                       coalesce(sum(t.amount_inr) filter (where t.type in (%1$s)), 0)
                from accounts a
                left join account_transactions t on t.account_id = a.id and t.created_at >= ? and t.created_at < ?
                where a.customer_id = ? and a.created_at < ?
                group by a.id, a.account_number, a.type, a.currency order by a.id
                """.formatted(moneyOut), (row) -> {
                    String number = row.getString(1);
                    found.add(new AccountMonth(number.substring(number.length() - 4), row.getString(2),
                            row.getBigDecimal(3), row.getBigDecimal(4), row.getBigDecimal(5), row.getString(6),
                            row.getBigDecimal(7), row.getBigDecimal(8)));
                }, to, from, to, customerId, to);
        return found;
    }

    private Timestamp start(YearMonth month) {
        Instant start = month.atDay(1).atStartOfDay(clock.getZone()).toInstant();
        return Timestamp.from(start);
    }
}
