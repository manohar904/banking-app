package com.bank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.lowagie.text.pdf.PdfReader;
import com.lowagie.text.pdf.parser.PdfTextExtractor;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.MediaType;

/** The interest certificate: interest earned in one Indian financial year (April to March), for a tax return. */
class InterestCertificateIntegrationTest extends BankApiTest {

    /** The last whole financial year, by the year it starts in. */
    private static final int YEAR = lastWholeYear();

    @Test
    void savingsAndFixedDepositInterestInTheYearAreAddedUpInRupees() throws Exception {
        long customer = newCustomerId();
        Mockito.when(customerService.nameOf(customer)).thenReturn(Optional.of("Ada Lovelace"));
        long savings = createAccount(customer, "SAVINGS");
        long checking = createAccount(customer, "CHECKING");
        mockMvc.perform(asStaff(put("/api/exchange-rates/USD")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"inrPerUnit\": 80.00}")).andExpect(status().isOk());
        String json = mockMvc.perform(asStaff(post("/api/accounts")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"customerId\": " + customer + ", \"type\": \"SAVINGS\", \"currency\": \"USD\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        long dollars = ((Number) JsonPath.read(json, "$.id")).longValue();
        jdbc.update("update accounts set created_at = ? where customer_id = ?", at(YEAR - 1, 1, 1), customer);

        interest(savings, "7.77", at(YEAR, 3, 31));      // the year before
        interest(savings, "2.25", at(YEAR, 4, 1));       // first day
        interest(savings, "3.00", at(YEAR + 1, 3, 31));  // last day
        interest(savings, "9.99", at(YEAR + 1, 4, 1));   // the year after
        interest(dollars, "1.00", at(YEAR, 9, 1));       // 80.00 in rupees
        interest(checking, "120.50", at(YEAR + 1, 1, 15)); // of the fixed deposit below
        jdbc.update("""
                insert into fixed_deposits (account_id, principal, term_months, annual_rate, early_annual_rate, opened_on,
                    matures_on, status, interest_paid, closed_on, created_at)
                values (?, 1000.00, 3, 5.00, 1.00, ?, ?, 'MATURED', 120.50, ?, ?)""", checking,
                Date.valueOf(LocalDate.of(YEAR, 10, 15)), Date.valueOf(LocalDate.of(YEAR + 1, 1, 15)),
                Date.valueOf(LocalDate.of(YEAR + 1, 1, 15)), at(YEAR, 10, 15));

        String label = YEAR + "-" + String.format("%02d", (YEAR + 1) % 100);
        byte[] pdf = mockMvc.perform(asCustomer(customer, get("/api/accounts/interest-certificate")
                        .param("year", String.valueOf(YEAR))))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Disposition",
                        "attachment; filename=\"interest-certificate-" + label + ".pdf\""))
                .andReturn().getResponse().getContentAsByteArray();

        String text = pdfText(pdf);
        assertThat(text).contains(squashed("Interest certificate " + label))
                .contains(squashed("Ada Lovelace"))
                .contains(squashed("1 Apr " + YEAR + " to 31 Mar " + (YEAR + 1)))
                .contains(squashed(numberOf(savings) + " (savings) 5.25 0.00 5.25"))
                .contains(squashed(numberOf(checking) + " (checking) 0.00 120.50 120.50"))
                .contains(squashed(numberOf(dollars) + " (savings) 1.00 USD 0.00 USD 1.00 USD"))
                .contains(squashed("Total interest earned 205.75 INR"))
                .contains(squashed("Tax deducted at source None"));
    }

    /** Paying out a deposit writes its interest to the account as an INTEREST entry too; it must count once. */
    @Test
    void interestOfADepositPaidOutByTheBankIsCountedOnce() throws Exception {
        long customer = newCustomerId();
        long savings = createAccount(customer, "SAVINGS");
        deposit(savings, "1000.00");
        mockMvc.perform(asCustomer(customer, post("/api/accounts/{id}/fixed-deposits", savings))
                .contentType(MediaType.APPLICATION_JSON).content("{\"amount\": \"1000.00\", \"months\": 12}"))
                .andExpect(status().isOk());
        long id = jdbc.queryForObject("select id from fixed_deposits where account_id = ?", Long.class, savings);
        jdbc.update("update fixed_deposits set opened_on = opened_on - 73, matures_on = matures_on - 73 where id = ?", id);
        mockMvc.perform(asCustomer(customer, post("/api/accounts/{id}/fixed-deposits/{deposit}/close", savings, id)))
                .andExpect(status().isOk()); // 1000 x 1% x 73/365 = 2.00
        interest(savings, "5.00", Timestamp.from(java.time.Instant.now())); // ordinary savings interest

        byte[] pdf = mockMvc.perform(asCustomer(customer, get("/api/accounts/interest-certificate")
                        .param("year", String.valueOf(YEAR + 1))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();

        assertThat(pdfText(pdf)).contains(squashed(numberOf(savings) + " (savings) 5.00 2.00 7.00"))
                .contains(squashed("Total interest earned 7.00 INR"));
    }

    @Test
    void eachCustomerGetsOnlyTheirOwnAndOnlyForAYearThatHasStarted() throws Exception {
        long customer = newCustomerId();
        createAccount(customer, "SAVINGS");
        // A customer's own, whatever customerId says; staff must say whose.
        mockMvc.perform(asCustomer(newCustomerId(), get("/api/accounts/interest-certificate")
                .param("year", String.valueOf(YEAR)).param("customerId", String.valueOf(customer))))
                .andExpect(status().isOk());
        mockMvc.perform(asStaff(get("/api/accounts/interest-certificate").param("year", String.valueOf(YEAR))))
                .andExpect(status().isBadRequest());
        mockMvc.perform(asStaff(get("/api/accounts/interest-certificate").param("year", String.valueOf(YEAR))
                .param("customerId", String.valueOf(customer)))).andExpect(status().isOk());
        mockMvc.perform(asCustomer(customer, get("/api/accounts/interest-certificate")
                .param("year", String.valueOf(YEAR + 2)))).andExpect(status().isBadRequest());
    }

    private void interest(long account, String amount, Timestamp at) {
        jdbc.update("insert into account_transactions (account_id, type, amount, balance_after, created_at) "
                + "values (?, 'INTEREST', ?::numeric, ?::numeric, ?)", account, amount, amount, at);
    }

    private static int lastWholeYear() {
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        return (today.getMonthValue() >= 4 ? today.getYear() : today.getYear() - 1) - 1;
    }

    private static Timestamp at(int year, int month, int day) {
        return Timestamp.from(LocalDate.of(year, month, day).atTime(12, 0).toInstant(ZoneOffset.UTC));
    }

    private static String squashed(String text) {
        return text.replaceAll("\\s+", "");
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
