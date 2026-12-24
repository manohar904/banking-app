package com.bank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.math.BigDecimal;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

/**
 * Foreign currency accounts. Rates here: 1 USD = 80 INR, 1 GBP = 100 INR, with the default 1% margin. AED is never
 * given a rate, so it shows what happens without one.
 */
class CurrenciesIntegrationTest extends BankApiTest {

    @Test
    void staffSetRatesAndEveryoneReadsThem() throws Exception {
        long customer = newCustomerId();
        setRate("USD", "80.00").andExpect(status().isOk()).andExpect(jsonPath("$.inrPerUnit").value(80.00));
        mockMvc.perform(asCustomer(customer, put("/api/exchange-rates/USD")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"inrPerUnit\": 1}")).andExpect(status().isForbidden());
        setRate("INR", "1").andExpect(status().isBadRequest());
        setRate("JPY", "0.55").andExpect(status().isBadRequest());
        setRate("USD", "0").andExpect(status().isBadRequest());

        mockMvc.perform(asCustomer(customer, get("/api/exchange-rates")))
                .andExpect(jsonPath("$.homeCurrency").value("INR"))
                .andExpect(jsonPath("$.marginPercent").value(1.00))
                .andExpect(jsonPath("$.rates[?(@.currency == 'USD')].inrPerUnit").value(80.00))
                .andExpect(jsonPath("$.rates[3].currency").value("AED"))
                .andExpect(jsonPath("$.rates[3].inrPerUnit").value(Matchers.nullValue()));
    }

    @Test
    void anAccountInACurrencyNeedsItsRateFirst() throws Exception {
        long customer = newCustomerId();
        open(customer, "SAVINGS", "AED").andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(Matchers.containsString("No exchange rate for AED")));
        open(customer, "SAVINGS", "JPY").andExpect(status().isBadRequest());
        // Left out, it is rupees, as before.
        mockMvc.perform(asStaff(post("/api/accounts")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"customerId\": " + customer + ", \"type\": \"CHECKING\"}"))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.currency").value("INR"));
    }

    @Test
    void moneyMovedBetweenCurrenciesIsConvertedAtTheRateLessTheMargin() throws Exception {
        setRate("USD", "80.00").andExpect(status().isOk());
        long customer = newCustomerId();
        long rupees = createAccount(customer, "CHECKING");
        long dollars = idOf(open(newCustomerId(), "SAVINGS", "USD").andExpect(status().isCreated())
                .andExpect(jsonPath("$.currency").value("USD")));
        deposit(rupees, "1000.00");

        // 800 INR at 1/80, less 1%: 800 x 0.012375 = 9.90 USD. Shown before sending.
        mockMvc.perform(asCustomer(customer, get("/api/exchange-rates/quote")
                        .param("fromAccountId", String.valueOf(rupees)).param("toAccountNumber", numberOf(dollars))
                        .param("amount", "800.00")))
                .andExpect(jsonPath("$.fromCurrency").value("INR"))
                .andExpect(jsonPath("$.toCurrency").value("USD"))
                .andExpect(jsonPath("$.converted").value(9.90))
                .andExpect(jsonPath("$.rate").value(0.012375));
        // Only for an account the caller may use.
        mockMvc.perform(asCustomer(newCustomerId(), get("/api/exchange-rates/quote")
                        .param("fromAccountId", String.valueOf(rupees)).param("toAccountNumber", numberOf(dollars))
                        .param("amount", "800.00")))
                .andExpect(status().isForbidden());

        mockMvc.perform(asStaff(post("/api/accounts/{id}/transfer", rupees)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"toAccountNumber\": \"" + numberOf(dollars) + "\", \"amount\": 800.00}"))
                .andExpect(status().isOk());

        assertThat(balance(rupees)).isEqualByComparingTo("200.00");
        assertThat(balance(dollars)).isEqualByComparingTo("9.90");
        mockMvc.perform(asStaff(get("/api/accounts/{id}/transactions", dollars)))
                .andExpect(jsonPath("$.content[0].amount").value(9.90))
                .andExpect(jsonPath("$.content[0].originalAmount").value(800.00))
                .andExpect(jsonPath("$.content[0].originalCurrency").value("INR"))
                .andExpect(jsonPath("$.content[0].exchangeRate").value(0.012375));
        // Each entry's value in rupees, at the rate without the margin, for limits and reports.
        assertThat(jdbc.queryForObject("select amount_inr from account_transactions where account_id = ?",
                BigDecimal.class, dollars)).isEqualByComparingTo("792.00");
        assertThat(jdbc.queryForObject("select amount_inr from account_transactions where account_id = ? and type = 'TRANSFER_OUT'",
                BigDecimal.class, rupees)).isEqualByComparingTo("800.00");
    }

    @Test
    void limitsAndThresholdsCountAForeignAmountAtItsValueInRupees() throws Exception {
        setRate("GBP", "100.00").andExpect(status().isOk());
        long customer = newCustomerId();
        long pounds = idOf(open(customer, "CHECKING", "GBP").andExpect(status().isCreated()));
        long rupees = createAccount(customer, "CHECKING");
        deposit(pounds, "20.00");

        // 9 GBP is 900 INR of the 1,000 INR daily limit (codes are off in these tests;
        // TransferConfirmationsIntegrationTest has one in GBP).
        mockMvc.perform(transfer(customer, pounds, numberOf(rupees), "9.00")).andExpect(status().isOk());
        assertThat(balance(rupees)).isEqualByComparingTo("891.00"); // 9 x 100 x 0.99
        mockMvc.perform(transfer(customer, pounds, numberOf(rupees), "2.00"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.detail").value(Matchers.containsString("100.00 INR")));
    }

    @Test
    void foreignAccountsHaveNoLoansOverdraftsFixedDepositsOrScheduledPayments() throws Exception {
        setRate("GBP", "100.00").andExpect(status().isOk());
        long customer = newCustomerId();
        long pounds = idOf(open(customer, "CHECKING", "GBP").andExpect(status().isCreated()));
        deposit(pounds, "500.00");

        mockMvc.perform(asStaff(put("/api/accounts/{id}/overdraft", pounds)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"limit\": 100}")).andExpect(status().isBadRequest());
        mockMvc.perform(asCustomer(customer, post("/api/loans")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"accountId\": %d, \"amount\": 1000.00, \"months\": 12, \"purpose\": \"A car\"}"
                                .formatted(pounds)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value(Matchers.containsString("only use accounts in INR")));
        mockMvc.perform(asCustomer(customer, post("/api/accounts/{id}/fixed-deposits", pounds))
                .contentType(MediaType.APPLICATION_JSON).content("{\"amount\": 200.00, \"months\": 3}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(asCustomer(customer, post("/api/scheduled-payments")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fromAccountId\": %d, \"toAccountNumber\": \"%s\", \"amount\": 10.00, \"dayOfMonth\": 5}"
                                .formatted(pounds, numberOf(createAccount(newCustomerId(), "CHECKING")))))
                .andExpect(status().isBadRequest());
    }

    private ResultActions setRate(String currency, String inrPerUnit) throws Exception {
        return mockMvc.perform(asStaff(put("/api/exchange-rates/{currency}", currency))
                .contentType(MediaType.APPLICATION_JSON).content("{\"inrPerUnit\": " + inrPerUnit + "}"));
    }

    private ResultActions open(long customer, String type, String currency) throws Exception {
        return mockMvc.perform(asStaff(post("/api/accounts")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"customerId\": %d, \"type\": \"%s\", \"currency\": \"%s\"}".formatted(customer, type, currency)));
    }

    private static long idOf(ResultActions created) throws Exception {
        return ((Number) JsonPath.read(created.andReturn().getResponse().getContentAsString(), "$.id")).longValue();
    }
}
