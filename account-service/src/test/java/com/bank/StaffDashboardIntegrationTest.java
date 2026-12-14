package com.bank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The staff dashboard: the bank at a glance. */
class StaffDashboardIntegrationTest extends BankApiTest {

    @Test
    void staffSeeTheTotalsAndTheLastTwoWeeksAndCustomersDoNot() throws Exception {
        String before = mockMvc.perform(asStaff(get("/api/dashboard"))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        long customer = newCustomerId();
        long checking = createAccount(customer, "CHECKING");
        long savings = createAccount(customer, "SAVINGS");
        deposit(checking, "300.00");
        deposit(savings, "1000.00");
        mockMvc.perform(transfer(customer, checking, numberOf(savings), "100.00")).andExpect(status().isOk());

        String after = mockMvc.perform(asStaff(get("/api/dashboard")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lastDays.length()").value(14))
                .andExpect(jsonPath("$.lastDays[13].day").value(LocalDate.now(ZoneOffset.UTC).toString()))
                .andReturn().getResponse().getContentAsString();
        assertThat(delta(before, after, "$.accounts")).isEqualTo(2);
        assertThat(delta(before, after, "$.customersWithAccounts")).isEqualTo(1);
        assertThat(delta(before, after, "$.heldInChecking")).isEqualTo(200.0);
        assertThat(delta(before, after, "$.heldInSavings")).isEqualTo(1100.0);
        assertThat(delta(before, after, "$.lastDays[13].moneyIn")).isEqualTo(1400.0);
        assertThat(delta(before, after, "$.lastDays[13].moneyOut")).isEqualTo(100.0);
        assertThat(delta(before, after, "$.lastDays[13].customerTransfers")).isEqualTo(1);
        assertThat(JsonPath.<List<?>>read(after, "$.lastDays")).hasSize(14);

        mockMvc.perform(asCustomer(customer, get("/api/dashboard"))).andExpect(status().isForbidden());
        mockMvc.perform(get("/api/dashboard")).andExpect(status().isUnauthorized());
    }

    private static double delta(String before, String after, String path) {
        return JsonPath.<Number>read(after, path).doubleValue() - JsonPath.<Number>read(before, path).doubleValue();
    }
}
