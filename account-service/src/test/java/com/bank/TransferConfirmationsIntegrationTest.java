package com.bank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.math.BigDecimal;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** Large transfers need a code emailed to the customer. */
@TestPropertySource(properties = {"bank.transfers.confirm-above=500.00", "bank.transfers.customer-daily-limit=5000.00"})
class TransferConfirmationsIntegrationTest extends BankApiTest {

    @Test
    void aLargeTransferIsSentOnlyWithTheRightCodeAndTheCodeWorksOnce() throws Exception {
        long customer = newCustomerId();
        long from = createAccount(customer, "CHECKING");
        String to = numberOf(createAccount(newCustomerId(), "CHECKING"));
        deposit(from, "3000.00");
        AtomicReference<String> emailed = new AtomicReference<>();
        when(customerService.sendTransferCode(eq(customer), anyString(), any(BigDecimal.class), eq(to), anyInt()))
                .thenAnswer(call -> {
                    emailed.set(call.getArgument(1));
                    return "a***@example.com";
                });

        String asked = mockMvc.perform(transfer(customer, from, to, "800.00"))
                .andExpect(status().isPreconditionRequired())
                .andExpect(jsonPath("$.codeRequired").value(true))
                .andExpect(jsonPath("$.sentTo").value("a***@example.com"))
                .andReturn().getResponse().getContentAsString();
        String id = JsonPath.read(asked, "$.confirmationId");
        assertThat(balance(from)).isEqualByComparingTo("3000.00");
        assertThat(emailed.get()).matches("\\d{6}");
        assertThat(jdbc.queryForObject("select count(*) from outbox_events where payload like ?", Integer.class,
                "%" + emailed.get() + "%")).as("the code is never in an event").isZero();

        String wrong = emailed.get().equals("000000") ? "111111" : "000000";
        mockMvc.perform(confirmed(customer, from, to, "800.00", id, wrong))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.detail").value("That code isn't right. You can try 4 more times."));
        // A code is for one transfer: a different amount doesn't take it.
        mockMvc.perform(confirmed(customer, from, to, "800.01", id, emailed.get()))
                .andExpect(status().isUnprocessableContent());
        mockMvc.perform(confirmed(customer, from, to, "800.00", id, emailed.get())).andExpect(status().isOk());
        assertThat(balance(from)).isEqualByComparingTo("2200.00");
        mockMvc.perform(confirmed(customer, from, to, "800.00", id, emailed.get()))
                .andExpect(status().isUnprocessableContent());
        assertThat(balance(from)).isEqualByComparingTo("2200.00");
    }

    @Test
    void smallTransfersOwnAccountsAndStaffNeedNoCode() throws Exception {
        long customer = newCustomerId();
        long from = createAccount(customer, "CHECKING");
        long ownSavings = createAccount(customer, "SAVINGS");
        String elsewhere = numberOf(createAccount(newCustomerId(), "CHECKING"));
        deposit(from, "3000.00");

        mockMvc.perform(transfer(customer, from, elsewhere, "499.99")).andExpect(status().isOk());
        mockMvc.perform(transfer(customer, from, numberOf(ownSavings), "900.00")).andExpect(status().isOk());
        mockMvc.perform(asStaff(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .post("/api/accounts/{id}/transfer", from)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"toAccountNumber\": \"" + elsewhere + "\", \"amount\": 900.00}")).andExpect(status().isOk());
        verify(customerService, never()).sendTransferCode(any(), any(), any(), any(), anyInt());
    }

    @Test
    void noCodeIsSentForATransferThatCouldNotGoThrough() throws Exception {
        long customer = newCustomerId();
        long from = createAccount(customer, "CHECKING");
        String elsewhere = numberOf(createAccount(newCustomerId(), "CHECKING"));
        deposit(from, "600.00");

        mockMvc.perform(transfer(customer, from, elsewhere, "700.00")).andExpect(status().isUnprocessableContent());
        mockMvc.perform(transfer(customer, from, "000000000000", "550.00")).andExpect(status().isNotFound());
        verify(customerService, never()).sendTransferCode(any(), any(), any(), any(), anyInt());
    }

    private MockHttpServletRequestBuilder confirmed(long customer, long from, String to, String amount, String id,
            String code) {
        return asCustomer(customer, org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .post("/api/accounts/{id}/transfer", from)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"toAccountNumber\": \"" + to + "\", \"amount\": " + amount + ", \"confirmationId\": \"" + id
                        + "\", \"code\": \"" + code + "\"}");
    }
}
