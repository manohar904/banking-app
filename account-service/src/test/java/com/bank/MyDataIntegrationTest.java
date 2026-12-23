package com.bank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

/** Download my data: account-service's part. */
class MyDataIntegrationTest extends BankApiTest {

    @Test
    void aCustomerGetsTheirAccountsIncludingJointOnesAndNobodyElses() throws Exception {
        long customer = newCustomerId();
        long partner = newCustomerId();
        long own = createAccount(customer, "CHECKING");
        long joint = createAccount(partner, "SAVINGS");
        long strangers = createAccount(newCustomerId(), "CHECKING");
        mockMvc.perform(asStaff(post("/api/accounts/{id}/holders", joint))
                .contentType(MediaType.APPLICATION_JSON).content("{\"customerId\": " + customer + "}"))
                .andExpect(status().isOk());
        deposit(own, "250.00");
        deposit(joint, "40.00");
        deposit(strangers, "999.99");
        mockMvc.perform(asCustomer(customer, post("/api/payees")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\": \"Landlord\", \"accountNumber\": \"" + numberOf(strangers) + "\"}"))
                .andExpect(status().isCreated());

        String json = mockMvc.perform(asCustomer(customer, get("/api/my-data")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accounts.length()").value(2))
                .andExpect(jsonPath("$.accounts[0].id").value(own))
                .andExpect(jsonPath("$.accounts[0].you_are").value("owner"))
                .andExpect(jsonPath("$.accounts[1].id").value(joint))
                .andExpect(jsonPath("$.accounts[1].you_are").value("joint holder"))
                .andExpect(jsonPath("$['account-transactions'].length()").value(2))
                .andExpect(jsonPath("$['account-transactions'][0].amount").value(250.00))
                .andExpect(jsonPath("$.payees[0].name").value("Landlord"))
                .andExpect(jsonPath("$.cards").isEmpty())
                .andExpect(jsonPath("$.loans").isEmpty())
                .andExpect(jsonPath("$['money-requests']").isEmpty())
                .andExpect(jsonPath("$['transfer-limit']").isArray())
                .andReturn().getResponse().getContentAsString();

        // Nothing of the stranger's account, and not who else holds the joint account.
        assertThat(json).doesNotContain("999.99").doesNotContain("customer_id").doesNotContain(String.valueOf(partner));
    }

    @Test
    void onlyCustomersDownloadTheirData() throws Exception {
        mockMvc.perform(asStaff(get("/api/my-data"))).andExpect(status().isForbidden());
        mockMvc.perform(get("/api/my-data")).andExpect(status().isUnauthorized());
    }
}
