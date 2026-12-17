package com.bank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** Each customer's daily transfer limit: staff change it, a customer can only lower their own. */
@TestPropertySource(properties = {"bank.transfers.customer-daily-limit=1000.00",
        "bank.transfers.customer-daily-limit-max=50000.00"})
class TransferLimitsIntegrationTest extends BankApiTest {

    @Test
    void staffRaiseOneCustomersLimitAndOthersKeepTheBanks() throws Exception {
        long customer = newCustomerId();
        long other = newCustomerId();
        long from = createAccount(customer, "CHECKING");
        long otherFrom = createAccount(other, "CHECKING");
        String to = numberOf(createAccount(newCustomerId(), "CHECKING"));
        deposit(from, "5000.00");
        deposit(otherFrom, "5000.00");

        mockMvc.perform(transfer(customer, from, to, "1500.00")).andExpect(status().isUnprocessableContent());
        mockMvc.perform(staffSets(customer, "3000.00", false)).andExpect(status().isOk())
                .andExpect(jsonPath("$.dailyLimit").value(3000.00))
                .andExpect(jsonPath("$.staffLimit").value(3000.00));

        mockMvc.perform(transfer(customer, from, to, "1500.00")).andExpect(status().isOk());
        mockMvc.perform(asCustomer(customer, get("/api/accounts/{id}/transfer-allowance", from)))
                .andExpect(jsonPath("$.dailyLimit").value(3000.00))
                .andExpect(jsonPath("$.remainingToday").value(1500.00));
        mockMvc.perform(transfer(other, otherFrom, to, "1500.00")).andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.detail").value(Matchers.containsString("1000.00")));

        mockMvc.perform(asStaff(delete("/api/transfer-limit").param("customerId", String.valueOf(customer))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.dailyLimit").value(1000.00));
        assertThat(jdbc.queryForObject("select count(*) from outbox_events where aggregate_id = ? and payload like ?",
                Integer.class, String.valueOf(customer), "%\"TRANSFER_LIMIT_CHANGED\"%")).isEqualTo(2);
    }

    @Test
    void aLimitForTodayOnlyReplacesTheUsualOneAndTheCustomersOwnLowerOne() throws Exception {
        long customer = newCustomerId();
        mockMvc.perform(asCustomer(customer, put("/api/transfer-limit/own")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"limit\": 200.00}")).andExpect(status().isOk())
                .andExpect(jsonPath("$.dailyLimit").value(200.00));

        mockMvc.perform(staffSets(customer, "5000.00", true)).andExpect(status().isOk())
                .andExpect(jsonPath("$.dailyLimit").value(5000.00))
                .andExpect(jsonPath("$.todayLimit").value(5000.00))
                .andExpect(jsonPath("$.usualLimit").value(200.00));

        // Tomorrow the usual limit is back.
        jdbc.update("update customer_transfer_limits set today_on = today_on - 1 where customer_id = ?", customer);
        mockMvc.perform(asCustomer(customer, get("/api/transfer-limit")))
                .andExpect(jsonPath("$.dailyLimit").value(200.00))
                .andExpect(jsonPath("$.todayLimit").doesNotExist());
    }

    @Test
    void aCustomerCanLowerTheirLimitButNeverRaiseIt() throws Exception {
        long customer = newCustomerId();

        mockMvc.perform(ownLimit(customer, "1000.01")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value(Matchers.containsString("only lower")));
        mockMvc.perform(ownLimit(customer, "300.00")).andExpect(status().isOk())
                .andExpect(jsonPath("$.dailyLimit").value(300.00));
        mockMvc.perform(asCustomer(customer, delete("/api/transfer-limit/own"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.dailyLimit").value(1000.00));

        mockMvc.perform(asCustomer(customer, put("/api/transfer-limit")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"customerId\": " + customer + ", \"limit\": 9000.00}")).andExpect(status().isForbidden());
        mockMvc.perform(asStaff(put("/api/transfer-limit/own")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"limit\": 10.00}")).andExpect(status().isForbidden());
    }

    @Test
    void staffCantGoAboveTheHighestLimitAndMustSayWhose() throws Exception {
        long customer = newCustomerId();
        mockMvc.perform(staffSets(customer, "50000.01", false)).andExpect(status().isBadRequest());
        mockMvc.perform(staffSets(customer, "-1", false)).andExpect(status().isBadRequest());
        mockMvc.perform(asStaff(get("/api/transfer-limit"))).andExpect(status().isBadRequest());
        mockMvc.perform(asStaff(get("/api/transfer-limit").param("customerId", String.valueOf(customer))))
                .andExpect(jsonPath("$.dailyLimit").value(1000.00))
                .andExpect(jsonPath("$.maxLimit").value(50000.00));
    }

    @Test
    void aScheduledPaymentCanBeUpToTheUsualLimitNotTodaysHigherOne() throws Exception {
        long customer = newCustomerId();
        long from = createAccount(customer, "CHECKING");
        String to = numberOf(createAccount(newCustomerId(), "CHECKING"));
        mockMvc.perform(staffSets(customer, "4000.00", true)).andExpect(status().isOk());

        mockMvc.perform(scheduled(customer, from, to, "2000.00")).andExpect(status().isUnprocessableContent());
        mockMvc.perform(staffSets(customer, "2500.00", false)).andExpect(status().isOk());
        mockMvc.perform(scheduled(customer, from, to, "2000.00")).andExpect(status().isCreated());
    }

    private MockHttpServletRequestBuilder staffSets(long customer, String limit, boolean todayOnly) {
        return asStaff(put("/api/transfer-limit")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"customerId\": " + customer + ", \"limit\": " + limit + ", \"todayOnly\": " + todayOnly + "}");
    }

    private MockHttpServletRequestBuilder ownLimit(long customer, String limit) {
        return asCustomer(customer, put("/api/transfer-limit/own")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"limit\": " + limit + "}");
    }

    private MockHttpServletRequestBuilder scheduled(long customer, long from, String to, String amount) {
        return asCustomer(customer, post("/api/scheduled-payments")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"fromAccountId\": " + from + ", \"toAccountNumber\": \"" + to + "\", \"amount\": " + amount
                        + ", \"dayOfMonth\": 5}");
    }
}
