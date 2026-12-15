package com.bank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.lowagie.text.pdf.PdfReader;
import com.lowagie.text.pdf.parser.PdfTextExtractor;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

/** A PDF receipt for one transfer. */
class TransferReceiptsIntegrationTest extends BankApiTest {

    @Test
    void bothSidesGetAReceiptWithTheSameReferenceAndNoBalanceOrOtherName() throws Exception {
        long sender = newCustomerId();
        long receiver = newCustomerId();
        long from = createAccount(sender, "CHECKING");
        long to = createAccount(receiver, "CHECKING");
        Mockito.when(customerService.nameOf(sender)).thenReturn(Optional.of("Ada Lovelace"));
        Mockito.when(customerService.nameOf(receiver)).thenReturn(Optional.of("Grace Hopper"));
        deposit(from, "987.65");
        mockMvc.perform(transfer(sender, from, numberOf(to), "45.50")).andExpect(status().isOk());
        String reference = jdbc.queryForObject(
                "select transfer_id::text from account_transactions where account_id = ? and type = 'TRANSFER_OUT'",
                String.class, from);

        String sent = receipt(sender, from, entry(from, "TRANSFER_OUT"));
        String received = receipt(receiver, to, entry(to, "TRANSFER_IN"));

        assertThat(sent).contains("Transferreceipt", "Reference" + reference, "SentbyAdaLovelace",
                "Fromaccount" + numberOf(from), "Toaccount" + numberOf(to), "Amount45.50")
                .doesNotContain("Grace", "942.15");
        assertThat(received).contains("Reference" + reference, "ReceivedbyGraceHopper",
                "Fromaccount" + numberOf(from), "Toaccount" + numberOf(to), "Amount45.50")
                .doesNotContain("Ada");
    }

    @Test
    void onlyTransfersOnAnAccountTheCallerMayUseHaveOne() throws Exception {
        long customer = newCustomerId();
        long stranger = newCustomerId();
        long account = createAccount(customer, "CHECKING");
        long other = createAccount(stranger, "CHECKING");
        deposit(account, "100.00");
        mockMvc.perform(transfer(customer, account, numberOf(other), "10.00")).andExpect(status().isOk());
        long sent = entry(account, "TRANSFER_OUT");
        String path = "/api/accounts/{id}/transactions/{entry}/receipt";

        mockMvc.perform(asStaff(get(path, account, sent))).andExpect(status().isOk());
        mockMvc.perform(asCustomer(customer, get(path, account, entry(account, "DEPOSIT"))))
                .andExpect(status().isBadRequest());
        mockMvc.perform(asCustomer(stranger, get(path, account, sent))).andExpect(status().isForbidden());
        // Someone else's entry asked for through the caller's own account.
        mockMvc.perform(asCustomer(stranger, get(path, other, sent))).andExpect(status().isNotFound());
        mockMvc.perform(get(path, account, sent)).andExpect(status().isUnauthorized());
    }

    private long entry(long account, String type) {
        return jdbc.queryForObject("select id from account_transactions where account_id = ? and type = ?", Long.class,
                account, type);
    }

    /** The receipt's text with all spaces taken out. */
    private String receipt(long customer, long account, long entry) throws Exception {
        byte[] pdf = mockMvc.perform(asCustomer(customer,
                        get("/api/accounts/{id}/transactions/{entry}/receipt", account, entry)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        try (PdfReader reader = new PdfReader(pdf)) {
            assertThat(reader.getNumberOfPages()).isEqualTo(1);
            return new PdfTextExtractor(reader).getTextFromPage(1).replaceAll("\\s+", "");
        }
    }
}
