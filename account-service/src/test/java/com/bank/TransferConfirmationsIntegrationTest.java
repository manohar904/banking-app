package com.bank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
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
    void aForeignAmountNeedsACodeAtItsValueInRupees() throws Exception {
        mockMvc.perform(asStaff(put("/api/exchange-rates/GBP")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"inrPerUnit\": 100.00}")).andExpect(status().isOk());
        long customer = newCustomerId();
        String json = mockMvc.perform(asStaff(post("/api/accounts")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"customerId\": " + customer + ", \"type\": \"CHECKING\", \"currency\": \"GBP\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        long pounds = ((Number) JsonPath.read(json, "$.id")).longValue();
        deposit(pounds, "20.00");
        String to = numberOf(createAccount(newCustomerId(), "CHECKING"));
        when(customerService.sendTransferCode(eq(customer), anyString(), any(BigDecimal.class), eq(to), anyInt()))
                .thenReturn("a***@example.com");

        // 4 GBP is 400 INR: no code. 6 GBP is 600 INR, over the 500 INR that needs one, although 6 is not.
        mockMvc.perform(transfer(customer, pounds, to, "4.00")).andExpect(status().isOk());
        mockMvc.perform(transfer(customer, pounds, to, "6.00")).andExpect(status().isPreconditionRequired());
        assertThat(balance(pounds)).isEqualByComparingTo("16.00");
    }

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

    /**
     * The web page sends every write with an Idempotency-Key, whose filter undoes the changes behind a failure answer.
     * The code behind the 428 and a wrong try behind a 422 still have to be kept.
     */
    @Test
    void withIdempotencyKeysTheEmailedCodeAndWrongTriesAreKept() throws Exception {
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

        String asked = mockMvc.perform(transfer(customer, from, to, "800.00").header("Idempotency-Key", "ask-1"))
                .andExpect(status().isPreconditionRequired())
                .andReturn().getResponse().getContentAsString();
        String id = JsonPath.read(asked, "$.confirmationId");
        assertThat(jdbc.queryForObject("select count(*) from idempotency_keys where idem_key = 'ask-1'", Integer.class))
                .as("a failure answer is not stored for replay").isZero();

        String wrong = emailed.get().equals("000000") ? "111111" : "000000";
        mockMvc.perform(confirmed(customer, from, to, "800.00", id, wrong).header("Idempotency-Key", "try-1"))
                .andExpect(status().isUnprocessableContent());
        assertThat(jdbc.queryForObject("select attempts from transfer_confirmations where id = ?::uuid", Integer.class,
                id)).as("the wrong try counts").isEqualTo(1);

        mockMvc.perform(confirmed(customer, from, to, "800.00", id, emailed.get()).header("Idempotency-Key", "try-2"))
                .andExpect(status().isOk());
        assertThat(balance(from)).isEqualByComparingTo("2200.00");
    }

    @Test
    void withAnIdempotencyKeyAFailedTransferStillChangesNothing() throws Exception {
        long customer = newCustomerId();
        long from = createAccount(customer, "CHECKING");
        String to = numberOf(createAccount(newCustomerId(), "CHECKING"));
        deposit(from, "3000.00");
        mockMvc.perform(transfer(customer, from, to, "800.00").header("Idempotency-Key", "ask-2"))
                .andExpect(status().isPreconditionRequired());

        // A code that doesn't exist: nothing is kept, as before.
        mockMvc.perform(confirmed(customer, from, to, "800.00", java.util.UUID.randomUUID().toString(), "123456")
                        .header("Idempotency-Key", "try-3"))
                .andExpect(status().isUnprocessableContent());
        assertThat(balance(from)).isEqualByComparingTo("3000.00");
    }

    private MockHttpServletRequestBuilder confirmed(long customer, long from, String to, String amount, String id,
            String code) {
        return asCustomer(customer, org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .post("/api/accounts/{id}/transfer", from)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"toAccountNumber\": \"" + to + "\", \"amount\": " + amount + ", \"confirmationId\": \"" + id
                        + "\", \"code\": \"" + code + "\"}");
    }
}
