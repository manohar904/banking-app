package com.bank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bank.account.sweep.AutoSweeps;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** Auto-sweep: once a day, what a checking account holds over a chosen amount goes to savings. */
class AutoSweepIntegrationTest extends BankApiTest {

    @Autowired
    private AutoSweeps sweeps;

    @Test
    void whatIsOverTheAmountToKeepMovesOnceADay() throws Exception {
        long customer = newCustomerId();
        long savings = createAccount(customer, "SAVINGS"); // the lower id, so it is updated first
        long checking = createAccount(customer, "CHECKING");
        deposit(checking, "1500.50");
        mockMvc.perform(asCustomer(customer, get("/api/accounts/{id}/sweep", checking))).andExpect(status().isNoContent());
        mockMvc.perform(asCustomer(customer, set(checking, savings, "1000.00"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.movedInTotal").value(0.0));

        assertThat(sweeps.sweepIfDue(checking)).as("not before tomorrow").isFalse();
        makeDue(checking);
        assertThat(sweeps.dueIds()).contains(checking);
        assertThat(sweeps.sweepIfDue(checking)).isTrue();
        deposit(checking, "100.00");
        assertThat(sweeps.sweepIfDue(checking)).as("once a day").isFalse();

        assertThat(balance(checking)).isEqualByComparingTo("1100.00");
        assertThat(balance(savings)).isEqualByComparingTo("500.50");
        mockMvc.perform(asCustomer(customer, get("/api/accounts/{id}/sweep", checking)))
                .andExpect(jsonPath("$.movedThisMonth").value(500.5));
        mockMvc.perform(asCustomer(customer, get("/api/accounts/{id}/transactions", checking).param("type", "SWEEP_OUT")))
                .andExpect(jsonPath("$.content[0].category").value("SAVINGS"))
                .andExpect(jsonPath("$.content[0].counterpartyAccountNumber").value(numberOf(savings)));
        mockMvc.perform(asCustomer(customer, get("/api/accounts/{id}/transactions", savings).param("direction", "IN")))
                .andExpect(jsonPath("$.content[0].type").value("SWEEP_IN"));

        mockMvc.perform(asCustomer(customer, delete("/api/accounts/{id}/sweep", checking))).andExpect(status().isNoContent());
        assertThat(sweeps.dueIds()).doesNotContain(checking);
    }

    @Test
    void neverUsesTheOverdraftAndLeavesPenniesAlone() throws Exception {
        long customer = newCustomerId();
        long checking = createAccount(customer, "CHECKING");
        long savings = createAccount(customer, "SAVINGS");
        deposit(checking, "100.99");
        mockMvc.perform(asStaff(put("/api/accounts/{id}/overdraft", checking)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"limit\": 500}")).andExpect(status().isOk());
        mockMvc.perform(asCustomer(customer, set(checking, savings, "100.00"))).andExpect(status().isOk());

        makeDue(checking);
        assertThat(sweeps.sweepIfDue(checking)).isFalse();
        assertThat(sweeps.dueIds()).as("looked at, so done for today").doesNotContain(checking);
        assertThat(balance(checking)).isEqualByComparingTo("100.99");
    }

    @Test
    void onlyFromTheCustomersCheckingAccountToTheirOwnSavings() throws Exception {
        long customer = newCustomerId();
        long checking = createAccount(customer, "CHECKING");
        long other = createAccount(customer, "CHECKING");
        long savings = createAccount(customer, "SAVINGS");
        long stranger = newCustomerId();
        long strangersSavings = createAccount(stranger, "SAVINGS");

        mockMvc.perform(asCustomer(customer, set(checking, strangersSavings, "0"))).andExpect(status().isNotFound());
        mockMvc.perform(asCustomer(customer, set(checking, other, "0"))).andExpect(status().isBadRequest());
        mockMvc.perform(asCustomer(customer, set(savings, savings, "0"))).andExpect(status().isBadRequest());
        mockMvc.perform(asCustomer(customer, set(checking, savings, "-1"))).andExpect(status().isBadRequest());
        mockMvc.perform(asCustomer(stranger, set(checking, strangersSavings, "0"))).andExpect(status().isForbidden());
        mockMvc.perform(asCustomer(stranger, delete("/api/accounts/{id}/sweep", checking))).andExpect(status().isForbidden());
        mockMvc.perform(asCustomer(customer, set(checking, savings, "0"))).andExpect(status().isOk());
    }

    private void makeDue(long account) {
        jdbc.update("update auto_sweeps set next_on = next_on - 1 where account_id = ?", account);
    }

    private MockHttpServletRequestBuilder set(long account, long savings, String keep) {
        return put("/api/accounts/{id}/sweep", account).contentType(MediaType.APPLICATION_JSON)
                .content("{\"savingsAccountId\": " + savings + ", \"keepAmount\": \"" + keep + "\"}");
    }
}
