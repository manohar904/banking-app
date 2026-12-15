package com.bank;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;

/** For a day after a customer first pays an account, they can only send it a little. */
@TestPropertySource(properties = {"bank.transfers.new-payee.hours=24", "bank.transfers.new-payee.limit=250.00",
        "bank.transfers.customer-daily-limit=5000.00"})
class NewPayeeCoolingOffIntegrationTest extends BankApiTest {

    @Test
    void aNewPayeeCanBeSentUpToTheLimitInTotalUntilTheDayIsOver() throws Exception {
        long customer = newCustomerId();
        long from = createAccount(customer, "CHECKING");
        String stranger = numberOf(createAccount(newCustomerId(), "CHECKING"));
        deposit(from, "3000.00");

        mockMvc.perform(transfer(customer, from, stranger, "250.01"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.detail").value(Matchers.startsWith(
                        "This is a new payee. For the first 24 hours you can send them up to 250.00 in total.")));
        mockMvc.perform(transfer(customer, from, stranger, "200.00")).andExpect(status().isOk());
        mockMvc.perform(transfer(customer, from, stranger, "50.01"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.detail").value(Matchers.containsString("and 50.00 is left")));
        mockMvc.perform(transfer(customer, from, stranger, "50.00")).andExpect(status().isOk());

        // A day after the first payment, they are not new any more.
        jdbc.update("update account_transactions set created_at = ? where account_id = ? and type = 'TRANSFER_OUT'",
                Timestamp.from(Instant.now().minus(Duration.ofHours(25))), from);
        mockMvc.perform(transfer(customer, from, stranger, "900.00")).andExpect(status().isOk());
    }

    @Test
    void savingAPayeeStartsTheClockAndOwnAccountsAndStaffAreNeverHeldBack() throws Exception {
        long customer = newCustomerId();
        long from = createAccount(customer, "CHECKING");
        long ownSavings = createAccount(customer, "SAVINGS");
        String landlord = numberOf(createAccount(newCustomerId(), "CHECKING"));
        String stranger = numberOf(createAccount(newCustomerId(), "CHECKING"));
        deposit(from, "3000.00");
        jdbc.update("insert into payees (customer_id, name, account_number, created_at) values (?, 'Landlord', ?, ?)",
                customer, landlord, Timestamp.from(Instant.now().minus(Duration.ofDays(2))));

        mockMvc.perform(transfer(customer, from, landlord, "900.00")).andExpect(status().isOk());
        mockMvc.perform(transfer(customer, from, numberOf(ownSavings), "900.00")).andExpect(status().isOk());
        mockMvc.perform(asStaff(post("/api/accounts/{id}/transfer", from)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"toAccountNumber\": \"" + stranger + "\", \"amount\": 900.00}")).andExpect(status().isOk());
    }
}
