package com.bank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bank.account.overdraft.OverdraftInterestRunner;
import com.bank.account.overdraft.Overdrafts;
import java.sql.Timestamp;
import java.time.YearMonth;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** Overdrafts on checking accounts, and the interest they cost. */
@TestPropertySource(properties = "bank.overdraft.annual-interest-rate=36.50")
class OverdraftsIntegrationTest extends BankApiTest {

    @Autowired
    private OverdraftInterestRunner runner;

    @Autowired
    private Overdrafts overdrafts;

    @Test
    void theBalanceMayGoDownToMinusTheLimitButNoFurther() throws Exception {
        long customer = newCustomerId();
        long checking = createAccount(customer, "CHECKING");
        String elsewhere = numberOf(createAccount(newCustomerId(), "CHECKING"));
        deposit(checking, "100.00");

        mockMvc.perform(transfer(customer, checking, elsewhere, "150.00")).andExpect(status().isUnprocessableContent());
        mockMvc.perform(setLimit(checking, "200.00"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.overdraftLimit").value(200.00))
                .andExpect(jsonPath("$.available").value(300.00));
        mockMvc.perform(asCustomer(customer, get("/api/accounts/{id}", checking)))
                .andExpect(jsonPath("$.annualInterestRate").value(36.50))
                .andExpect(jsonPath("$.overdraftLimit").value(200.00));

        mockMvc.perform(transfer(customer, checking, elsewhere, "250.00")).andExpect(status().isOk());
        assertThat(balance(checking)).isEqualByComparingTo("-150.00");
        mockMvc.perform(transfer(customer, checking, elsewhere, "50.01"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("even with its overdraft")));

        // The limit can't be cut below what is owed, and can't be removed until it is paid back.
        mockMvc.perform(setLimit(checking, "100.00")).andExpect(status().isConflict());
        mockMvc.perform(setLimit(checking, "0")).andExpect(status().isConflict());
        deposit(checking, "150.00");
        mockMvc.perform(setLimit(checking, "0")).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("select count(*) from outbox_events where aggregate_id = ? and payload like ?",
                Integer.class, String.valueOf(checking), "%\"OVERDRAFT_LIMIT_SET\"%")).isEqualTo(2);
    }

    @Test
    void onlyStaffSetALimitOnlyOnCheckingAndOnlyUpToTheMaximum() throws Exception {
        long customer = newCustomerId();
        long checking = createAccount(customer, "CHECKING");
        long savings = createAccount(customer, "SAVINGS");

        mockMvc.perform(asCustomer(customer, put("/api/accounts/{id}/overdraft", checking))
                .contentType(MediaType.APPLICATION_JSON).content("{\"limit\": 100}")).andExpect(status().isForbidden());
        mockMvc.perform(setLimit(savings, "100.00")).andExpect(status().isBadRequest());
        mockMvc.perform(setLimit(checking, "5000.01")).andExpect(status().isBadRequest());
        mockMvc.perform(setLimit(checking, "-1")).andExpect(status().isBadRequest());
    }

    @Test
    void interestIsChargedOnceOnEachDaysOverdrawnBalanceLastMonth() throws Exception {
        YearMonth last = overdrafts.dueMonth();
        long customer = newCustomerId();
        long checking = createAccount(customer, "CHECKING");
        mockMvc.perform(setLimit(checking, "1000.00")).andExpect(status().isOk());
        jdbc.update("update accounts set created_at = ?, balance = -100.00 where id = ?", at(last.minusMonths(1), 1),
                checking);
        // Overdrawn by 100 from the start of the month until the 11th, then by 50 for the rest of it.
        entry(checking, "WITHDRAWAL", "100.00", "-100.00", at(last.minusMonths(1), 20));
        entry(checking, "DEPOSIT", "50.00", "-50.00", at(last, 11));
        int days = last.lengthOfMonth();

        runner.run();
        runner.run();

        // 36.5% a year is 0.1% a day: 10 days at 100 and the rest at 50.
        String expected = new java.math.BigDecimal(10 * 100 + (days - 10) * 50)
                .multiply(new java.math.BigDecimal("0.001")).setScale(2, java.math.RoundingMode.DOWN).toPlainString();
        assertThat(balance(checking)).isEqualByComparingTo(new java.math.BigDecimal("-100.00").subtract(
                new java.math.BigDecimal(expected)));
        assertThat(jdbc.queryForObject("""
                select count(*) from account_transactions where account_id = ? and type = 'OVERDRAFT_INTEREST'
                """, Integer.class, checking)).isEqualTo(1);
        mockMvc.perform(asCustomer(customer, get("/api/accounts/{id}/transactions", checking)))
                .andExpect(jsonPath("$.content[0].type").value("OVERDRAFT_INTEREST"))
                .andExpect(jsonPath("$.content[0].amount").value(Double.parseDouble(expected)))
                .andExpect(jsonPath("$.content[0].category").value("LOANS_AND_CARDS"));
    }

    private MockHttpServletRequestBuilder setLimit(long account, String limit) {
        return asStaff(put("/api/accounts/{id}/overdraft", account))
                .contentType(MediaType.APPLICATION_JSON).content("{\"limit\": " + limit + "}");
    }

    private void entry(long account, String type, String amount, String balanceAfter, Timestamp at) {
        jdbc.update("""
                insert into account_transactions (account_id, type, amount, balance_after, created_at)
                values (?, ?, ?::numeric, ?::numeric, ?)
                """, account, type, amount, balanceAfter, at);
    }

    private static Timestamp at(YearMonth month, int day) {
        return Timestamp.from(month.atDay(day).atTime(12, 0).toInstant(ZoneOffset.UTC));
    }
}
