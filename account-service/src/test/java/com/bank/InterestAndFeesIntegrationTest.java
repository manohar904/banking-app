package com.bank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

/** The interest and fee report, for staff. Uses a year long ago, so other tests' entries don't count. */
class InterestAndFeesIntegrationTest extends BankApiTest {

    @Test
    void interestPaidAndTakenIsAddedUpMonthByMonth() throws Exception {
        long customer = newCustomerId();
        long savings = createAccount(customer, "SAVINGS");
        long checking = createAccount(customer, "CHECKING");
        entry(savings, "INTEREST", "2.50", 2003, 2);
        entry(savings, "INTEREST", "3.00", 2003, 3);
        entry(checking, "OVERDRAFT_INTEREST", "4.20", 2003, 3);

        mockMvc.perform(asStaff(get("/api/reports/interest-and-fees").param("year", "2003")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.months.length()").value(12))
                .andExpect(jsonPath("$.months[1].month").value("2003-02"))
                .andExpect(jsonPath("$.months[1].savingsInterestPaid").value(2.50))
                .andExpect(jsonPath("$.months[2].overdraftInterest").value(4.20))
                .andExpect(jsonPath("$.months[2].earned").value(4.20))
                .andExpect(jsonPath("$.months[2].net").value(1.20))
                .andExpect(jsonPath("$.total.savingsInterestPaid").value(5.50))
                .andExpect(jsonPath("$.total.net").value(-1.30));

        byte[] csv = mockMvc.perform(asStaff(get("/api/reports/interest-and-fees.csv").param("year", "2003")))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray();
        assertThat(new String(csv, StandardCharsets.UTF_8)).contains("2003-03,3.00,4.20,0.00,0.00,4.20,1.20")
                .contains("Total 2003,5.50,4.20,0.00,0.00,4.20,-1.30");

        mockMvc.perform(asStaff(get("/api/reports/interest-and-fees").param("year", "3000")))
                .andExpect(status().isBadRequest());
        mockMvc.perform(asCustomer(customer, get("/api/reports/interest-and-fees").param("year", "2003")))
                .andExpect(status().isForbidden());
    }

    private void entry(long account, String type, String amount, int year, int month) {
        jdbc.update("""
                insert into account_transactions (account_id, type, amount, balance_after, created_at)
                values (?, ?, ?::numeric, 0, ?)
                """, account, type, amount,
                Timestamp.from(LocalDate.of(year, month, 10).atTime(12, 0).toInstant(ZoneOffset.UTC)));
    }
}
