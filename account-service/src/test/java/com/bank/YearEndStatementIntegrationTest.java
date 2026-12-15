package com.bank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.lowagie.text.pdf.PdfReader;
import com.lowagie.text.pdf.parser.PdfTextExtractor;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

/** The year-end statement: a whole year in one PDF. */
class YearEndStatementIntegrationTest extends BankApiTest {

    @Test
    void lastYearIsSummedWithInterestAndMonthByMonth() throws Exception {
        int lastYear = LocalDate.now(ZoneOffset.UTC).getYear() - 1;
        long customer = newCustomerId();
        long savings = createAccount(customer, "SAVINGS");
        String number = numberOf(savings);
        Mockito.when(customerService.nameOf(customer)).thenReturn(Optional.of("Ada Lovelace"));
        jdbc.update("update accounts set created_at = ? where id = ?", at(lastYear - 1, 12, 1), savings);
        entry(savings, "DEPOSIT", "100.00", "100.00", at(lastYear - 1, 12, 5));
        entry(savings, "DEPOSIT", "1000.00", "1100.00", at(lastYear, 3, 10));
        entry(savings, "INTEREST", "2.25", "1102.25", at(lastYear, 4, 1));
        entry(savings, "WITHDRAWAL", "200.00", "902.25", at(lastYear, 11, 20));
        entry(savings, "DEPOSIT", "50.00", "952.25", at(lastYear + 1, 1, 2)); // the year after

        byte[] pdf = mockMvc.perform(asCustomer(customer, get("/api/accounts/{id}/statement/year", savings)
                        .param("year", String.valueOf(lastYear))))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Disposition",
                        "attachment; filename=\"year-end-statement-" + number + "-" + lastYear + ".pdf\""))
                .andReturn().getResponse().getContentAsByteArray();

        String text = pdfText(pdf);
        assertThat(text).contains(squashed("Year-end statement " + lastYear))
                .contains(squashed("Ada Lovelace Account " + number, "(savings account) Period 1 Jan " + lastYear
                        + " to 31 Dec " + lastYear))
                .contains(squashed("Balance at the start 100.00", "Money in 1,002.25", "Money out 200.00",
                        "Interest earned 2.25", "Balance at the end 902.25"));
        assertThat(text).contains(squashed("March " + lastYear + " 1,000.00 0.00 0.00 1,100.00"));
        assertThat(text).contains(squashed("April " + lastYear + " 2.25 0.00 2.25 1,102.25"));
        assertThat(text).contains(squashed("December " + lastYear + " 0.00 0.00 0.00 902.25"));
    }

    @Test
    void yearsBeforeOpeningOrStillToComeAreRefusedAndOnlyTheOwnerMayDownload() throws Exception {
        long customer = newCustomerId();
        long account = createAccount(customer, "CHECKING");
        int thisYear = LocalDate.now(ZoneOffset.UTC).getYear();

        mockMvc.perform(asCustomer(customer, get("/api/accounts/{id}/statement/year", account)
                .param("year", String.valueOf(thisYear)))).andExpect(status().isOk());
        mockMvc.perform(asCustomer(customer, get("/api/accounts/{id}/statement/year", account)
                .param("year", String.valueOf(thisYear - 1)))).andExpect(status().isBadRequest());
        mockMvc.perform(asCustomer(customer, get("/api/accounts/{id}/statement/year", account)
                .param("year", String.valueOf(thisYear + 1)))).andExpect(status().isBadRequest());
        mockMvc.perform(asCustomer(newCustomerId(), get("/api/accounts/{id}/statement/year", account)
                .param("year", String.valueOf(thisYear)))).andExpect(status().isForbidden());
    }

    private void entry(long account, String type, String amount, String balanceAfter, Timestamp at) {
        jdbc.update("""
                insert into account_transactions (account_id, type, amount, balance_after, created_at)
                values (?, ?, ?::numeric, ?::numeric, ?)
                """, account, type, amount, balanceAfter, at);
    }

    private static Timestamp at(int year, int month, int day) {
        return Timestamp.from(LocalDate.of(year, month, day).atTime(12, 0).toInstant(ZoneOffset.UTC));
    }

    private static String squashed(String... parts) {
        return String.join("", parts).replaceAll("\\s+", "");
    }

    private static String pdfText(byte[] pdf) throws Exception {
        assertThat(new String(pdf, 0, 5)).isEqualTo("%PDF-");
        try (PdfReader reader = new PdfReader(pdf)) {
            PdfTextExtractor extractor = new PdfTextExtractor(reader);
            StringBuilder text = new StringBuilder();
            for (int page = 1; page <= reader.getNumberOfPages(); page++) {
                text.append(extractor.getTextFromPage(page)).append(' ');
            }
            return text.toString().replaceAll("\\s+", "");
        }
    }
}
