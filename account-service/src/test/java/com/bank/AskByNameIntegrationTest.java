package com.bank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** Asking for money, and splitting a bill, with a payment name such as ramu@bank instead of an account number. */
class AskByNameIntegrationTest extends BankApiTest {

    @Test
    void aNameReachesItsOwnerEvenIfTheyGiveItUpLater() throws Exception {
        long asha = newCustomerId();
        long ashas = createAccount(asha, "CHECKING");
        long ramu = newCustomerId();
        long ramus = createAccount(ramu, "CHECKING");
        deposit(ramus, "100.00");
        String name = named(ramu, ramus);

        mockMvc.perform(asCustomer(asha, ask(ashas, name.toUpperCase() + "@Bank", "40.00")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.askedAddress").value(name + "@bank"));
        mockMvc.perform(asCustomer(ramu, delete("/api/payment-address"))).andExpect(status().isNoContent());

        mockMvc.perform(asCustomer(ramu, get("/api/money-requests")))
                .andExpect(jsonPath("$.received.length()").value(1))
                .andExpect(jsonPath("$.received[0].askedAddress").doesNotExist());
        long id = jdbc.queryForObject("select id from money_requests where payer_customer_id = ?", Long.class, ramu);
        mockMvc.perform(asCustomer(ramu, post("/api/money-requests/{id}/pay", id)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"fromAccountId\": " + ramus + "}")).andExpect(status().isOk());
        assertThat(balance(ashas)).isEqualByComparingTo("40.00");
    }

    @Test
    void unknownNamesAndOnesOwnAreRefused() throws Exception {
        long asha = newCustomerId();
        long ashas = createAccount(asha, "CHECKING");
        String own = named(asha, ashas);

        mockMvc.perform(asCustomer(asha, ask(ashas, "nobody.here@bank", "5.00"))).andExpect(status().isNotFound());
        mockMvc.perform(asCustomer(asha, ask(ashas, own + "@bank", "5.00"))).andExpect(status().isBadRequest());
        mockMvc.perform(asCustomer(asha, ask(ashas, "ramu@elsewhere", "5.00"))).andExpect(status().isBadRequest());
        mockMvc.perform(asCustomer(asha, ask(ashas, "ramu", "5.00"))).andExpect(status().isBadRequest());
    }

    @Test
    void aBillIsSplitBetweenNamesAndNumbersButNobodyTwice() throws Exception {
        long asha = newCustomerId();
        long ashas = createAccount(asha, "CHECKING");
        long ramu = newCustomerId();
        long ramus = createAccount(ramu, "CHECKING");
        long sita = newCustomerId();
        long sitas = createAccount(sita, "CHECKING");
        String name = named(ramu, ramus) + "@bank";

        mockMvc.perform(asCustomer(asha, split(ashas, name, numberOf(ramus)))).andExpect(status().isBadRequest());
        mockMvc.perform(asCustomer(asha, split(ashas, name, numberOf(sitas)))).andExpect(status().isCreated())
                .andExpect(jsonPath("$.requests.length()").value(2))
                .andExpect(jsonPath("$.requests[0].askedAddress").value(name))
                .andExpect(jsonPath("$.requests[1].askedAddress").doesNotExist());
    }

    private String named(long customer, long account) throws Exception {
        String name = "n" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        mockMvc.perform(asCustomer(customer, put("/api/payment-address")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"handle\": \"" + name + "\", \"accountId\": " + account + "}")).andExpect(status().isOk());
        return name;
    }

    private MockHttpServletRequestBuilder ask(long to, String who, String amount) {
        return post("/api/money-requests").contentType(MediaType.APPLICATION_JSON).content("{\"toAccountId\": " + to
                + ", \"fromAccountNumber\": \"" + who + "\", \"amount\": \"" + amount + "\"}");
    }

    private MockHttpServletRequestBuilder split(long to, String first, String second) {
        return post("/api/money-requests/split").contentType(MediaType.APPLICATION_JSON).content("{\"toAccountId\": " + to
                + ", \"total\": \"30.00\", \"includeMe\": true, \"accountNumbers\": [\"" + first + "\", \"" + second + "\"]}");
    }
}
