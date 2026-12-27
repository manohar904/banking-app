package com.bank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** The people an account's owner names to receive its money. */
class NomineesIntegrationTest extends BankApiTest {

    @Test
    void theOwnerNamesThemAndStaffOnlySeeThem() throws Exception {
        long customer = newCustomerId();
        long account = createAccount(customer, "SAVINGS");
        mockMvc.perform(asCustomer(customer, get("/api/accounts/{id}/nominees", account)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));

        mockMvc.perform(asCustomer(customer, set(account, person("  Asha Rao ", 60) + "," + person("Ravi Rao", 40))))
                .andExpect(status().isOk());
        mockMvc.perform(asStaff(get("/api/accounts/{id}/nominees", account)))
                .andExpect(jsonPath("$[0].name").value("Asha Rao"))
                .andExpect(jsonPath("$[0].relationship").value("CHILD"))
                .andExpect(jsonPath("$[1].sharePercent").value(40));
        mockMvc.perform(asStaff(set(account, person("Someone Else", 100)))).andExpect(status().isForbidden());

        mockMvc.perform(asCustomer(customer, set(account, person("Asha Rao", 100)))).andExpect(jsonPath("$.length()").value(1));
        mockMvc.perform(asCustomer(customer, set(account, ""))).andExpect(jsonPath("$.length()").value(0));
        assertThat(jdbc.queryForList("select payload from outbox_events where aggregate_id = ? and payload like ?",
                String.class, String.valueOf(account), "%NOMINEES_CHANGED%"))
                .hasSize(3).allSatisfy(payload -> assertThat(payload).doesNotContain("Rao"));
    }

    @Test
    void sharesAddUpAndOnlyTheOwnerSeesThem() throws Exception {
        long customer = newCustomerId();
        long holder = newCustomerId();
        long account = createAccount(customer, "SAVINGS");
        mockMvc.perform(asStaff(post("/api/accounts/{id}/holders", account)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"customerId\": " + holder + "}")).andExpect(status().isOk());

        mockMvc.perform(asCustomer(customer, set(account, person("Asha", 60)))).andExpect(status().isBadRequest());
        mockMvc.perform(asCustomer(customer, set(account, person(" ", 100)))).andExpect(status().isBadRequest());
        mockMvc.perform(asCustomer(customer, set(account, person("A", 20) + "," + person("B", 20) + "," + person("C", 20)
                + "," + person("D", 20) + "," + person("E", 20)))).andExpect(status().isBadRequest());
        mockMvc.perform(asCustomer(holder, get("/api/accounts/{id}/nominees", account))).andExpect(status().isNotFound());
        mockMvc.perform(asCustomer(holder, set(account, person("Asha", 100)))).andExpect(status().isNotFound());
        mockMvc.perform(asCustomer(newCustomerId(), get("/api/accounts/{id}/nominees", account)))
                .andExpect(status().isNotFound());
        assertThat(jdbc.queryForObject("select count(*) from account_nominees where account_id = ?", Integer.class, account))
                .isZero();
    }

    private static MockHttpServletRequestBuilder set(long account, String nominees) {
        return put("/api/accounts/{id}/nominees", account).contentType(MediaType.APPLICATION_JSON)
                .content("{\"nominees\": [" + nominees + "]}");
    }

    private static String person(String name, int share) {
        return "{\"name\": \"" + name + "\", \"relationship\": \"CHILD\", \"sharePercent\": " + share + "}";
    }
}
