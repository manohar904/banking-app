package com.bank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bank.account.deposit.FixedDeposits;
import com.jayway.jsonpath.JsonPath;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** Fixed deposits: 4.00% for 3 months, 4.50% for 6, 5.00% for 12, and 1.00% when closed early. */
class FixedDepositsIntegrationTest extends BankApiTest {

    @Autowired
    private FixedDeposits deposits;

    @Test
    void moneyIsLockedAwayAndComesBackOnceWithItsInterest() throws Exception {
        long customer = newCustomerId();
        long account = createAccount(customer, "CHECKING");
        deposit(account, "5000.00");
        LocalDate today = LocalDate.now(ZoneOffset.UTC);

        String json = mockMvc.perform(asCustomer(customer, open(account, "3000.00", 6)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.terms.length()").value(3))
                .andExpect(jsonPath("$.deposits[0].status").value("ACTIVE"))
                .andExpect(jsonPath("$.deposits[0].annualRate").value(4.5))
                .andExpect(jsonPath("$.deposits[0].maturesOn").value(today.plusMonths(6).toString()))
                .andExpect(jsonPath("$.deposits[0].interestIfClosedNow").value(0.0))
                .andReturn().getResponse().getContentAsString();
        long id = ((Number) JsonPath.read(json, "$.deposits[0].id")).longValue();
        assertThat(balance(account)).isEqualByComparingTo("2000.00");
        assertThat(deposits.payIfMatured(id)).as("not yet").isFalse();

        // As if it had been opened 6 months ago.
        LocalDate opened = today.minusMonths(6);
        jdbc.update("update fixed_deposits set opened_on = ?, matures_on = ? where id = ?", opened, today, id);
        BigDecimal interest = new BigDecimal("3000").multiply(new BigDecimal("4.50"))
                .multiply(BigDecimal.valueOf(ChronoUnit.DAYS.between(opened, today)))
                .divide(new BigDecimal("36500"), 2, RoundingMode.DOWN);
        assertThat(deposits.dueIds()).contains(id);
        assertThat(deposits.payIfMatured(id)).isTrue();
        assertThat(deposits.payIfMatured(id)).as("paid once").isFalse();

        assertThat(balance(account)).isEqualByComparingTo(new BigDecimal("5000.00").add(interest));
        mockMvc.perform(asCustomer(customer, get("/api/accounts/{id}/transactions", account)))
                .andExpect(jsonPath("$.content[0].type").value("INTEREST"))
                .andExpect(jsonPath("$.content[1].type").value("FIXED_DEPOSIT_IN"))
                .andExpect(jsonPath("$.content[2].type").value("FIXED_DEPOSIT_OUT"))
                .andExpect(jsonPath("$.content[2].category").value("SAVINGS"));
        mockMvc.perform(asCustomer(customer, get("/api/accounts/{id}/fixed-deposits", account)))
                .andExpect(jsonPath("$.deposits[0].status").value("MATURED"))
                .andExpect(jsonPath("$.deposits[0].interest").value(interest.doubleValue()));
        mockMvc.perform(asCustomer(customer, close(account, id))).andExpect(status().isConflict());
    }

    @Test
    void closedEarlyItEarnsTheLowerRateForTheDaysHeld() throws Exception {
        long customer = newCustomerId();
        long account = createAccount(customer, "SAVINGS");
        deposit(account, "1000.00");
        mockMvc.perform(asCustomer(customer, open(account, "1000.00", 12))).andExpect(status().isOk());
        long id = jdbc.queryForObject("select id from fixed_deposits where account_id = ?", Long.class, account);
        jdbc.update("update fixed_deposits set opened_on = opened_on - 73, matures_on = matures_on - 73 where id = ?", id);

        mockMvc.perform(asCustomer(customer, close(account, id)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deposits[0].status").value("CLOSED_EARLY"))
                .andExpect(jsonPath("$.deposits[0].interest").value(2.0)); // 1000 x 1% x 73/365

        assertThat(balance(account)).isEqualByComparingTo("1002.00");
    }

    @Test
    void onlyTheAccountsOwnFreeMoneyWithinTheLimitsCanBeLockedAway() throws Exception {
        long customer = newCustomerId();
        long account = createAccount(customer, "CHECKING");
        deposit(account, "300.00");
        mockMvc.perform(asStaff(put("/api/accounts/{id}/overdraft", account)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"limit\": 1000}")).andExpect(status().isOk());

        mockMvc.perform(asCustomer(customer, open(account, "300.01", 3))).andExpect(status().is(422)); // not the overdraft
        mockMvc.perform(asCustomer(customer, open(account, "99.99", 3))).andExpect(status().is(422));
        mockMvc.perform(asCustomer(customer, open(account, "200.00", 5))).andExpect(status().isBadRequest());
        mockMvc.perform(asCustomer(newCustomerId(), open(account, "200.00", 3))).andExpect(status().isForbidden());
        mockMvc.perform(asCustomer(customer, open(account, "300.00", 3))).andExpect(status().isOk());
        assertThat(balance(account)).isEqualByComparingTo("0.00");

        // Closing it through another account doesn't work.
        long stranger = newCustomerId();
        long strangers = createAccount(stranger, "CHECKING");
        long id = jdbc.queryForObject("select id from fixed_deposits where account_id = ?", Long.class, account);
        mockMvc.perform(asCustomer(stranger, close(strangers, id))).andExpect(status().isNotFound());
        mockMvc.perform(asCustomer(stranger, close(account, id))).andExpect(status().isForbidden());
    }

    private MockHttpServletRequestBuilder open(long account, String amount, int months) {
        return post("/api/accounts/{id}/fixed-deposits", account).contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount\": \"" + amount + "\", \"months\": " + months + "}");
    }

    private MockHttpServletRequestBuilder close(long account, long deposit) {
        return post("/api/accounts/{id}/fixed-deposits/{deposit}/close", account, deposit);
    }
}
