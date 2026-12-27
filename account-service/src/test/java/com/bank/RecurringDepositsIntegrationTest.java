package com.bank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bank.account.deposit.RecurringDeposits;
import com.bank.account.deposit.RecurringDeposits.Outcome;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** Recurring deposits: 4.50% for 6 months, 5.00% for 12, 5.50% for 24, and 1.00% when closed early. */
class RecurringDepositsIntegrationTest extends BankApiTest {

    @Autowired
    private RecurringDeposits deposits;

    @Test
    void theFirstPaymentIsTakenAtOnceAndTheNextOnlyWhenItIsDue() throws Exception {
        long customer = newCustomerId();
        long account = createAccount(customer, "CHECKING");
        deposit(account, "1000.00");
        LocalDate today = LocalDate.now(ZoneOffset.UTC);

        mockMvc.perform(asCustomer(customer, open(account, "300.00", 6)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.terms.length()").value(3))
                .andExpect(jsonPath("$.deposits[0].saved").value(300.0))
                .andExpect(jsonPath("$.deposits[0].paymentsMade").value(1))
                .andExpect(jsonPath("$.deposits[0].nextPaymentOn").value(today.plusMonths(1).toString()))
                .andExpect(jsonPath("$.deposits[0].maturesOn").value(today.plusMonths(6).toString()));
        long id = idOf(account);
        assertThat(balance(account)).isEqualByComparingTo("700.00");
        assertThat(deposits.dueIds()).doesNotContain(id);
        assertThat(deposits.process(id)).isEqualTo(Outcome.NOTHING_DUE);

        openedOn(id, today.minusMonths(1));
        assertThat(deposits.dueIds()).contains(id);
        assertThat(deposits.process(id)).isEqualTo(Outcome.TAKEN);
        assertThat(deposits.process(id)).as("taken once").isEqualTo(Outcome.NOTHING_DUE);
        assertThat(balance(account)).isEqualByComparingTo("400.00");
        mockMvc.perform(asCustomer(customer, get("/api/accounts/{id}/transactions", account)))
                .andExpect(jsonPath("$.content[0].type").value("RECURRING_DEPOSIT_OUT"))
                .andExpect(jsonPath("$.content[0].category").value("SAVINGS"));
        mockMvc.perform(asStaff(get("/api/dashboard"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.heldInRecurringDeposits").isNumber());
    }

    @Test
    void aPaymentWithoutEnoughMoneyIsTriedForThreeDaysThenMissedAndToldOnce() throws Exception {
        long customer = newCustomerId();
        long account = createAccount(customer, "CHECKING");
        deposit(account, "300.00");
        mockMvc.perform(asStaff(put("/api/accounts/{id}/overdraft", account)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"limit\": 1000}")).andExpect(status().isOk()); // never used for saving
        mockMvc.perform(asCustomer(customer, open(account, "300.00", 12))).andExpect(status().isOk());
        long id = idOf(account);
        LocalDate today = LocalDate.now(ZoneOffset.UTC);

        openedOn(id, today.minusMonths(1));
        assertThat(deposits.process(id)).isEqualTo(Outcome.NOT_ENOUGH_MONEY);
        assertThat(deposits.process(id)).isEqualTo(Outcome.NOT_ENOUGH_MONEY);
        mockMvc.perform(asCustomer(customer, get("/api/accounts/{id}/recurring-deposits", account)))
                .andExpect(jsonPath("$.deposits[0].paymentLate").value(true));

        openedOn(id, today.minusMonths(1).minusDays(5));
        assertThat(deposits.process(id)).isEqualTo(Outcome.MISSED);
        assertThat(deposits.process(id)).isEqualTo(Outcome.NOTHING_DUE);
        mockMvc.perform(asCustomer(customer, get("/api/accounts/{id}/recurring-deposits", account)))
                .andExpect(jsonPath("$.deposits[0].paymentLate").value(false))
                .andExpect(jsonPath("$.deposits[0].paymentsMissed").value(1))
                .andExpect(jsonPath("$.deposits[0].saved").value(300.0));
        assertThat(balance(account)).isEqualByComparingTo("0.00");
        assertThat(jdbc.queryForObject("select count(*) from outbox_events where aggregate_id = ? "
                + "and payload like '%RECURRING_DEPOSIT_NOT_TAKEN%'", Integer.class, "recurring-deposit-" + id)).isOne();
    }

    @Test
    void atTheEndEverythingSavedComesBackOnceWithInterestOnEachPayment() throws Exception {
        long customer = newCustomerId();
        long account = createAccount(customer, "SAVINGS");
        deposit(account, "1000.00");
        mockMvc.perform(asCustomer(customer, open(account, "500.00", 6))).andExpect(status().isOk());
        long id = idOf(account);
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        LocalDate opened = today.minusMonths(6);
        // As if opened 6 months ago, with a second payment a month later and the other four missed.
        openedOn(id, opened);
        jdbc.update("update recurring_deposit_payments set paid_on = ? where deposit_id = ?", opened, id);
        jdbc.update("insert into recurring_deposit_payments values (?, 2, 500.00, ?)", id, opened.plusMonths(1));
        jdbc.update("update recurring_deposits set months_done = 6 where id = ?", id);
        BigDecimal interest = interest(opened, today).add(interest(opened.plusMonths(1), today));

        assertThat(deposits.dueIds()).contains(id);
        assertThat(deposits.process(id)).isEqualTo(Outcome.PAID_OUT);
        assertThat(deposits.process(id)).as("paid once").isEqualTo(Outcome.NOTHING_DUE);

        assertThat(balance(account)).isEqualByComparingTo(new BigDecimal("1500.00").add(interest));
        mockMvc.perform(asCustomer(customer, get("/api/accounts/{id}/transactions", account)))
                .andExpect(jsonPath("$.content[0].type").value("INTEREST"))
                .andExpect(jsonPath("$.content[1].type").value("RECURRING_DEPOSIT_IN"))
                .andExpect(jsonPath("$.content[1].amount").value(1000.0));
        mockMvc.perform(asCustomer(customer, close(account, id))).andExpect(status().isConflict());
    }

    @Test
    void closedEarlyItEarnsTheLowerRateForTheDaysHeld() throws Exception {
        long customer = newCustomerId();
        long account = createAccount(customer, "SAVINGS");
        deposit(account, "1000.00");
        mockMvc.perform(asCustomer(customer, open(account, "1000.00", 24))).andExpect(status().isOk());
        long id = idOf(account);
        jdbc.update("update recurring_deposit_payments set paid_on = paid_on - 73 where deposit_id = ?", id);

        mockMvc.perform(asCustomer(customer, close(account, id))).andExpect(status().isOk())
                .andExpect(jsonPath("$.deposits[0].status").value("CLOSED_EARLY"))
                .andExpect(jsonPath("$.deposits[0].interest").value(2.0)); // 1000 x 1% x 73/365
        assertThat(balance(account)).isEqualByComparingTo("1002.00");
    }

    @Test
    void onlyWithinTheLimitsAndOnlyOnTheCustomersOwnAccount() throws Exception {
        long customer = newCustomerId();
        long account = createAccount(customer, "CHECKING");
        deposit(account, "300.00");
        mockMvc.perform(asCustomer(customer, open(account, "300.01", 6))).andExpect(status().is(422));
        mockMvc.perform(asCustomer(customer, open(account, "99.99", 6))).andExpect(status().is(422));
        mockMvc.perform(asCustomer(customer, open(account, "100.00", 7))).andExpect(status().isBadRequest());
        mockMvc.perform(asCustomer(newCustomerId(), open(account, "100.00", 6))).andExpect(status().isForbidden());
        mockMvc.perform(asCustomer(customer, open(account, "100.00", 6))).andExpect(status().isOk());

        long stranger = newCustomerId();
        long strangers = createAccount(stranger, "CHECKING");
        mockMvc.perform(asCustomer(stranger, close(strangers, idOf(account)))).andExpect(status().isNotFound());
        mockMvc.perform(asCustomer(stranger, close(account, idOf(account)))).andExpect(status().isForbidden());
    }

    private static BigDecimal interest(LocalDate from, LocalDate until) {
        return new BigDecimal("500").multiply(new BigDecimal("4.50"))
                .multiply(BigDecimal.valueOf(ChronoUnit.DAYS.between(from, until)))
                .divide(new BigDecimal("36500"), 2, RoundingMode.DOWN);
    }

    private void openedOn(long id, LocalDate day) {
        jdbc.update("update recurring_deposits set opened_on = ?, matures_on = (?::date + make_interval(months => term_months))::date where id = ?",
                day, day, id);
    }

    private long idOf(long account) {
        return jdbc.queryForObject("select id from recurring_deposits where account_id = ?", Long.class, account);
    }

    private MockHttpServletRequestBuilder open(long account, String amount, int months) {
        return post("/api/accounts/{id}/recurring-deposits", account).contentType(MediaType.APPLICATION_JSON)
                .content("{\"monthlyAmount\": \"" + amount + "\", \"months\": " + months + "}");
    }

    private MockHttpServletRequestBuilder close(long account, long deposit) {
        return post("/api/accounts/{id}/recurring-deposits/{deposit}/close", account, deposit);
    }
}
