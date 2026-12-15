package com.bank;

import static org.assertj.core.api.Assertions.assertThat;

import com.bank.account.summary.MonthlySummaries;
import com.bank.account.summary.MonthlySummaryRunner;
import com.jayway.jsonpath.JsonPath;
import java.sql.Timestamp;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** Last month's summary, sent once to each customer. */
class MonthlySummariesIntegrationTest extends BankApiTest {

    @Autowired
    private MonthlySummaryRunner runner;

    @Autowired
    private MonthlySummaries summaries;

    @Test
    void eachCustomerGetsLastMonthsMoneyInOutAndClosingBalanceOnce() throws Exception {
        YearMonth last = summaries.dueMonth();
        long customer = newCustomerId();
        long checking = createAccount(customer, "CHECKING");
        long savings = createAccount(customer, "SAVINGS");
        long newCustomer = newCustomerId();
        createAccount(newCustomer, "CHECKING"); // opened this month: nothing to summarise yet
        openedIn(checking, last.minusMonths(1));
        openedIn(savings, last);
        entry(checking, "DEPOSIT", "1000.00", "1000.00", last.minusMonths(1), 5); // before the month
        entry(checking, "DEPOSIT", "250.00", "1250.00", last, 3);
        entry(checking, "WITHDRAWAL", "100.25", "1149.75", last, 20);
        entry(savings, "INTEREST", "1.50", "1.50", last, 28);
        entry(checking, "WITHDRAWAL", "49.75", "1100.00", last.plusMonths(1), 1); // this month

        runner.run();
        runner.run();

        List<String> sent = jdbc.queryForList("select payload from outbox_events where aggregate_id = ?",
                String.class, "customer-" + customer);
        assertThat(sent).hasSize(1);
        Map<String, Object> data = JsonPath.read(sent.getFirst(), "$.data");
        assertThat(data).containsEntry("month", last.toString());
        assertThat(JsonPath.<Double>read(sent.getFirst(), "$.data.moneyIn")).isEqualTo(251.50);
        assertThat(JsonPath.<Double>read(sent.getFirst(), "$.data.moneyOut")).isEqualTo(100.25);
        assertThat(JsonPath.<List<Object>>read(sent.getFirst(), "$.data.accounts")).hasSize(2);
        assertThat(JsonPath.<Double>read(sent.getFirst(), "$.data.accounts[0].closingBalance")).isEqualTo(1149.75);
        assertThat(JsonPath.<String>read(sent.getFirst(), "$.data.accounts[0].accountEnding"))
                .isEqualTo(numberOf(checking).substring(8));
        assertThat(JsonPath.<Double>read(sent.getFirst(), "$.data.accounts[1].moneyIn")).isEqualTo(1.50);
        assertThat(jdbc.queryForObject("select count(*) from outbox_events where aggregate_id = ?", Integer.class,
                "customer-" + newCustomer)).isZero();
    }

    private void openedIn(long account, YearMonth month) {
        jdbc.update("update accounts set created_at = ? where id = ?",
                Timestamp.from(month.atDay(1).atStartOfDay().toInstant(ZoneOffset.UTC)), account);
    }

    private void entry(long account, String type, String amount, String balanceAfter, YearMonth month, int day) {
        jdbc.update("""
                insert into account_transactions (account_id, type, amount, balance_after, created_at)
                values (?, ?, ?::numeric, ?::numeric, ?)
                """, account, type, amount, balanceAfter,
                Timestamp.from(month.atDay(day).atTime(12, 0).toInstant(ZoneOffset.UTC)));
    }
}
