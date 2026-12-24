package com.bank;

import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

/** Pay by name: a customer picks name@bank, and anyone signed in can look it up to pay them. */
class PaymentAddressesIntegrationTest extends BankApiTest {

    @Test
    void aCustomerPicksANameAndOthersFindTheirAccountAndAShortName() throws Exception {
        long ramu = newCustomerId();
        long account = createAccount(ramu, "SAVINGS");
        when(customerService.nameOf(ramu)).thenReturn(Optional.of("Ramu Kumar Rao"));
        String name = unique("ramu.");

        set(ramu, "  " + name.toUpperCase() + " ", account).andExpect(status().isOk())
                .andExpect(jsonPath("$.address").value(name + "@bank"))
                .andExpect(jsonPath("$.accountId").value(account));
        mockMvc.perform(asCustomer(ramu, get("/api/payment-address")))
                .andExpect(jsonPath("$.handle").value(name))
                .andExpect(jsonPath("$.accountNumber").value(numberOf(account)));

        mockMvc.perform(asCustomer(newCustomerId(), get("/api/payment-address/lookup")
                        .param("address", name.toUpperCase() + "@BANK")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.address").value(name + "@bank"))
                .andExpect(jsonPath("$.name").value("Ramu R."))
                .andExpect(jsonPath("$.accountNumber").value(numberOf(account)))
                .andExpect(jsonPath("$.currency").value("INR"));
        mockMvc.perform(asCustomer(newCustomerId(), get("/api/payment-address/lookup").param("address", "nobody.here@bank")))
                .andExpect(status().isNotFound());

        // Changing it frees the old name.
        String other = unique("rk.");
        set(ramu, other, account).andExpect(jsonPath("$.address").value(other + "@bank"));
        mockMvc.perform(asCustomer(ramu, get("/api/payment-address/lookup").param("address", name + "@bank")))
                .andExpect(status().isNotFound());
    }

    @Test
    void namesAreUniqueSensibleAndPayIntoOnesOwnAccount() throws Exception {
        long first = newCustomerId();
        long second = newCustomerId();
        long firstAccount = createAccount(first, "CHECKING");
        long secondAccount = createAccount(second, "CHECKING");
        String name = unique("asha.");
        set(first, name, firstAccount).andExpect(status().isOk());

        set(second, name, secondAccount).andExpect(status().isConflict());
        set(second, "ab", secondAccount).andExpect(status().isBadRequest());
        set(second, "9lives", secondAccount).andExpect(status().isBadRequest());
        set(second, "two..dots", secondAccount).andExpect(status().isBadRequest());
        set(second, "support", secondAccount).andExpect(status().isBadRequest());
        set(second, unique("b."), firstAccount).andExpect(status().isNotFound());
        mockMvc.perform(asStaff(put("/api/payment-address")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"handle\": \"staff.name\", \"accountId\": " + secondAccount + "}")).andExpect(status().isForbidden());
    }

    @Test
    void staffSeeAndRemoveAMisleadingName() throws Exception {
        long customer = newCustomerId();
        long account = createAccount(customer, "CHECKING");
        String name = unique("x.");
        set(customer, name, account).andExpect(status().isOk());

        mockMvc.perform(asStaff(get("/api/payment-address")).param("customerId", String.valueOf(customer)))
                .andExpect(jsonPath("$.address").value(name + "@bank"));
        mockMvc.perform(asStaff(delete("/api/payment-address")).param("customerId", String.valueOf(customer)))
                .andExpect(status().isNoContent());
        mockMvc.perform(asCustomer(customer, get("/api/payment-address")))
                .andExpect(jsonPath("$.address").doesNotExist());
        mockMvc.perform(asCustomer(customer, get("/api/payment-address/lookup").param("address", name)))
                .andExpect(status().isNotFound());
    }

    private ResultActions set(long customer, String handle, long account) throws Exception {
        return mockMvc.perform(asCustomer(customer, put("/api/payment-address")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"handle\": \"" + handle + "\", \"accountId\": " + account + "}"));
    }

    /** Tests share a database, so each name is new. */
    private static String unique(String start) {
        return start + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    }
}
