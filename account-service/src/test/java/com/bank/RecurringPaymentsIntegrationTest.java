package com.bank;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Regular payments found from an account's transfers out. */
class RecurringPaymentsIntegrationTest extends BankApiTest {

    @Test
    void aMonthlyTransferIsFoundAndMarkedWhenItIsScheduled() throws Exception {
        long customer = newCustomerId();
        long account = createAccount(customer, "CHECKING");
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        for (int monthsAgo = 3; monthsAgo >= 1; monthsAgo--) {
            sentOn(account, "555555555555", "45.00", today.minusMonths(monthsAgo));
        }
        sentOn(account, "666666666666", "10.00", today.minusDays(3)); // only once

        mockMvc.perform(asCustomer(customer, get("/api/accounts/{id}/recurring", account)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].toAccountNumber").value("555555555555"))
                .andExpect(jsonPath("$[0].every").value("MONTH"))
                .andExpect(jsonPath("$[0].times").value(3))
                .andExpect(jsonPath("$[0].typicalAmount").value(45.00))
                .andExpect(jsonPath("$[0].nextExpectedOn").value(today.minusMonths(1).plusMonths(1).toString()))
                .andExpect(jsonPath("$[0].scheduled").value(false));

        jdbc.update("""
                insert into scheduled_payments (customer_id, from_account_id, to_account_number, amount, day_of_month,
                    next_payment_on, status, created_at)
                values (?, ?, '555555555555', 45.00, 1, ?, 'ACTIVE', now())
                """, customer, account, today.plusDays(1));
        mockMvc.perform(asStaff(get("/api/accounts/{id}/recurring", account)))
                .andExpect(jsonPath("$[0].scheduled").value(true));
    }

    @Test
    void onlyTheOwnerAndStaffMaySeeThem() throws Exception {
        long account = createAccount(newCustomerId(), "CHECKING");

        mockMvc.perform(asCustomer(newCustomerId(), get("/api/accounts/{id}/recurring", account)))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/accounts/{id}/recurring", account)).andExpect(status().isUnauthorized());
        mockMvc.perform(asStaff(get("/api/accounts/{id}/recurring", 987654321L))).andExpect(status().isNotFound());
    }

    private void sentOn(long account, String to, String amount, LocalDate day) {
        Instant at = day.atTime(12, 0).toInstant(ZoneOffset.UTC);
        jdbc.update("""
                insert into account_transactions (account_id, type, amount, balance_after, transfer_id,
                    counterparty_account_number, by_customer, created_at)
                values (?, 'TRANSFER_OUT', ?::numeric, 0, ?, ?, true, ?)
                """, account, amount, UUID.randomUUID(), to, Timestamp.from(at));
    }
}
