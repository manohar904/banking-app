package com.bank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** Bills: staff keep the billers, customers pay them, within the daily limit they share with transfers. */
@TestPropertySource(properties = "bank.transfers.customer-daily-limit=1000.00") // as JointAccountsIntegrationTest
class BillPaymentsIntegrationTest extends BankApiTest {

    @Test
    void aBillIsTakenFromTheAccountAndNamesTheBiller() throws Exception {
        long customer = newCustomerId();
        long account = createAccount(customer, "CHECKING");
        deposit(account, "500.00");
        String name = "City Power " + UUID.randomUUID();
        long biller = addBiller(name);

        mockMvc.perform(asCustomer(customer, pay(account, biller, "AB-12345", "120.50"))).andExpect(status().isCreated())
                .andExpect(jsonPath("$.biller").value(name))
                .andExpect(jsonPath("$.reference").value("AB-12345"));

        assertThat(balance(account)).isEqualByComparingTo("379.50");
        mockMvc.perform(asCustomer(customer, get("/api/accounts/{id}/transactions", account)))
                .andExpect(jsonPath("$.content[0].type").value("BILL_PAYMENT"))
                .andExpect(jsonPath("$.content[0].billerName").value(name))
                .andExpect(jsonPath("$.content[0].category").value("BILLS"));
        String event = jdbc.queryForObject("select payload from outbox_events where aggregate_id = ? "
                + "order by id desc limit 1", String.class, String.valueOf(account));
        assertThat(event).contains("BILL_PAID").contains(name).doesNotContain("AB-12345");

        // Renaming the biller doesn't rewrite what was paid.
        mockMvc.perform(asStaff(put("/api/billers/{id}", biller)).contentType(MediaType.APPLICATION_JSON)
                .content(biller(name + " new", false))).andExpect(status().isOk());
        mockMvc.perform(asCustomer(customer, get("/api/bill-payments")))
                .andExpect(jsonPath("$[0].biller").value(name))
                .andExpect(jsonPath("$[0].billerActive").value(false));
        mockMvc.perform(asCustomer(customer, pay(account, biller, "AB-12345", "1.00"))).andExpect(status().isConflict());
        mockMvc.perform(asStaff(get("/api/bill-payments")).param("customerId", String.valueOf(customer)))
                .andExpect(jsonPath("$.length()").value(1));
    }

    @Test
    void billsAndTransfersShareTheDailyLimit() throws Exception {
        long customer = newCustomerId();
        long account = createAccount(customer, "CHECKING");
        deposit(account, "5000.00");
        long other = createAccount(newCustomerId(), "CHECKING");
        long biller = addBiller("Phone Co " + UUID.randomUUID());

        mockMvc.perform(asCustomer(customer, pay(account, biller, "9876543210", "700.00"))).andExpect(status().isCreated());
        mockMvc.perform(transfer(customer, account, numberOf(other), "300.01")).andExpect(status().is(422));
        mockMvc.perform(transfer(customer, account, numberOf(other), "200.00")).andExpect(status().isOk());
        mockMvc.perform(asCustomer(customer, pay(account, biller, "9876543210", "100.01"))).andExpect(status().is(422));
        mockMvc.perform(asCustomer(customer, pay(account, biller, "9876543210", "100.00"))).andExpect(status().isCreated());
        assertThat(balance(account)).isEqualByComparingTo("4000.00");
    }

    @Test
    void onlyStaffKeepBillersAndCustomersPayFromTheirOwnAccounts() throws Exception {
        long customer = newCustomerId();
        long account = createAccount(customer, "CHECKING");
        deposit(account, "50.00");
        String name = "Water Board " + UUID.randomUUID();
        long biller = addBiller(name);

        mockMvc.perform(asCustomer(customer, post("/api/billers")).contentType(MediaType.APPLICATION_JSON)
                .content(biller("Mine", true))).andExpect(status().isForbidden());
        mockMvc.perform(asStaff(post("/api/billers")).contentType(MediaType.APPLICATION_JSON)
                .content(biller(name.toUpperCase(), true))).andExpect(status().isConflict());
        mockMvc.perform(asCustomer(newCustomerId(), pay(account, biller, "12345", "5.00"))).andExpect(status().isForbidden());
        mockMvc.perform(asStaff(pay(account, biller, "12345", "5.00"))).andExpect(status().isForbidden());
        mockMvc.perform(asCustomer(customer, pay(account, biller, "1 2", "5.00"))).andExpect(status().isBadRequest());
        mockMvc.perform(asCustomer(customer, pay(account, biller, "12345", "50.01"))).andExpect(status().is(422));
        mockMvc.perform(asCustomer(newCustomerId(), get("/api/bill-payments"))).andExpect(jsonPath("$.length()").value(0));
        assertThat(balance(account)).isEqualByComparingTo("50.00");
    }

    private long addBiller(String name) throws Exception {
        String json = mockMvc.perform(asStaff(post("/api/billers")).contentType(MediaType.APPLICATION_JSON)
                .content(biller(name, true))).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return ((Number) JsonPath.read(json, "$.id")).longValue();
    }

    private static String biller(String name, boolean active) {
        return "{\"name\": \"" + name + "\", \"category\": \"ELECTRICITY\", \"referenceLabel\": \"Consumer number\", "
                + "\"active\": " + active + "}";
    }

    private MockHttpServletRequestBuilder pay(long account, long biller, String reference, String amount) {
        return post("/api/bill-payments").contentType(MediaType.APPLICATION_JSON).content("{\"accountId\": " + account
                + ", \"billerId\": " + biller + ", \"reference\": \"" + reference + "\", \"amount\": \"" + amount + "\"}");
    }
}
