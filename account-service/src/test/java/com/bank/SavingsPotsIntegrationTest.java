package com.bank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** Savings pots: money put aside inside a savings account. */
class SavingsPotsIntegrationTest extends BankApiTest {

    @Test
    void moneyInAPotStaysInTheBalanceButCannotBeTakenOut() throws Exception {
        long customer = newCustomerId();
        long savings = createAccount(customer, "SAVINGS");
        long checking = createAccount(customer, "CHECKING");
        deposit(savings, "500.00");

        String json = mockMvc.perform(asCustomer(customer, post("/api/accounts/{id}/pots", savings))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\": \" Holiday \", \"targetAmount\": 800}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pots[0].name").value("Holiday"))
                .andExpect(jsonPath("$.pots[0].amount").value(0.00))
                .andExpect(jsonPath("$.pots[0].percent").value(0))
                .andReturn().getResponse().getContentAsString();
        long pot = ((Number) JsonPath.read(json, "$.pots[0].id")).longValue();

        mockMvc.perform(move(customer, savings, pot, "add", "400.00"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.balance").value(500.00))
                .andExpect(jsonPath("$.setAside").value(400.00))
                .andExpect(jsonPath("$.available").value(100.00))
                .andExpect(jsonPath("$.pots[0].percent").value(50));
        mockMvc.perform(move(customer, savings, pot, "add", "100.01")).andExpect(status().isUnprocessableContent());

        // Withdrawals and transfers can only use what is not in a pot.
        mockMvc.perform(transfer(customer, savings, numberOf(checking), "150.00"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("in pots")));
        mockMvc.perform(transfer(customer, savings, numberOf(checking), "100.00")).andExpect(status().isOk());
        assertThat(balance(savings)).isEqualByComparingTo("400.00");
        mockMvc.perform(asCustomer(customer, get("/api/accounts/{id}", savings)))
                .andExpect(jsonPath("$.available").value(0.00))
                .andExpect(jsonPath("$.setAside").value(400.00));

        mockMvc.perform(move(customer, savings, pot, "take", "400.01")).andExpect(status().isUnprocessableContent());
        mockMvc.perform(move(customer, savings, pot, "take", "50.00"))
                .andExpect(jsonPath("$.available").value(50.00))
                .andExpect(jsonPath("$.pots[0].amount").value(350.00));

        // Removing a pot frees what was in it; nothing leaves the account.
        mockMvc.perform(asCustomer(customer, delete("/api/accounts/{id}/pots/{pot}", savings, pot)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pots.length()").value(0))
                .andExpect(jsonPath("$.available").value(400.00));
        assertThat(balance(savings)).isEqualByComparingTo("400.00");
    }

    @Test
    void namesAreUniqueOnlySavingsAccountsHavePotsAndOnlyTheOwnerMayUseThem() throws Exception {
        long customer = newCustomerId();
        long savings = createAccount(customer, "SAVINGS");
        long checking = createAccount(customer, "CHECKING");

        mockMvc.perform(newPot(customer, savings, "Car")).andExpect(status().isOk());
        mockMvc.perform(newPot(customer, savings, "car")).andExpect(status().isConflict());
        mockMvc.perform(newPot(customer, savings, " ")).andExpect(status().isBadRequest());
        mockMvc.perform(newPot(customer, checking, "Car")).andExpect(status().isBadRequest());

        long stranger = newCustomerId();
        mockMvc.perform(newPot(stranger, savings, "Mine")).andExpect(status().isForbidden());
        mockMvc.perform(asCustomer(stranger, get("/api/accounts/{id}/pots", savings))).andExpect(status().isForbidden());
        mockMvc.perform(asStaff(get("/api/accounts/{id}/pots", savings)))
                .andExpect(jsonPath("$.pots[0].name").value("Car"));
        mockMvc.perform(move(customer, savings, 987654321L, "add", "1.00")).andExpect(status().isNotFound());
    }

    private MockHttpServletRequestBuilder newPot(long customer, long account, String name) {
        return asCustomer(customer, post("/api/accounts/{id}/pots", account))
                .contentType(MediaType.APPLICATION_JSON).content("{\"name\": \"" + name + "\"}");
    }

    private MockHttpServletRequestBuilder move(long customer, long account, long pot, String way, String amount) {
        return asCustomer(customer, post("/api/accounts/{id}/pots/{pot}/" + way, account, pot))
                .contentType(MediaType.APPLICATION_JSON).content("{\"amount\": " + amount + "}");
    }
}
