package com.bank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.math.BigDecimal;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** Disputed payments: reported by the customer, refunded or turned down by staff. */
class DisputesIntegrationTest extends BankApiTest {

    @Test
    void aRefundedTransferGoesBackToItsAccountOnceAndTheReceiverKeepsTheirs() throws Exception {
        long customer = newCustomerId();
        long friend = newCustomerId();
        long from = createAccount(customer, "CHECKING");
        long to = createAccount(friend, "CHECKING");
        Mockito.when(customerService.nameOf(customer)).thenReturn(Optional.of("Ada Lovelace"));
        deposit(from, "500.00");
        mockMvc.perform(transfer(customer, from, numberOf(to), "120.00")).andExpect(status().isOk());
        long sent = entry(from, "TRANSFER_OUT");

        long id = id(mockMvc.perform(asCustomer(customer, report("TRANSFER", sent, "NOT_ME")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("OPEN"))
                .andExpect(jsonPath("$.amount").value(120.0))
                .andExpect(jsonPath("$.toAccountNumber").value(numberOf(to)))
                .andReturn().getResponse().getContentAsString());
        mockMvc.perform(asCustomer(customer, report("TRANSFER", sent, "OTHER"))).andExpect(status().isConflict());
        assertThat(balance(from)).as("nothing moves until staff decide").isEqualByComparingTo("380.00");

        mockMvc.perform(asCustomer(customer, resolve(id, "REFUNDED", null))).andExpect(status().isForbidden());
        mockMvc.perform(asStaff(resolve(id, "REFUNDED", null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REFUNDED"))
                .andExpect(jsonPath("$.customerName").value("Ada Lovelace"));
        mockMvc.perform(asStaff(resolve(id, "REFUNDED", null))).andExpect(status().isConflict());

        assertThat(balance(from)).isEqualByComparingTo("500.00");
        assertThat(balance(to)).isEqualByComparingTo("120.00");
        mockMvc.perform(asCustomer(customer, get("/api/accounts/{id}/transactions", from).param("direction", "IN")))
                .andExpect(jsonPath("$.content[0].type").value("REFUND"));
        mockMvc.perform(asCustomer(customer, get("/api/disputes")))
                .andExpect(jsonPath("$.content.length()").value(1))
                .andExpect(jsonPath("$.content[0].status").value("REFUNDED"))
                .andExpect(jsonPath("$.content[0].resolvedByUserId").value(nullValue()));
        mockMvc.perform(asCustomer(friend, get("/api/disputes"))).andExpect(jsonPath("$.content.length()").value(0));
    }

    @Test
    void aRefundedPurchaseComesOffTheCardFirstAndTheRestGoesToAnAccount() throws Exception {
        long customer = newCustomerId();
        long account = createAccount(customer, "CHECKING");
        deposit(account, "200.00");
        long card = card(customer);
        purchase(card, "100.00");
        long purchase = jdbc.queryForObject("select id from card_transactions where card_id = ?", Long.class, card);
        mockMvc.perform(asCustomer(customer, post("/api/cards/{id}/payments", card))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"fromAccountId\": " + account + ", \"amount\": 70}")).andExpect(status().isOk());

        long id = id(mockMvc.perform(asCustomer(customer, report("CARD", purchase, "NOT_RECEIVED")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.merchant").value("Shop"))
                .andReturn().getResponse().getContentAsString());
        mockMvc.perform(asStaff(resolve(id, "REFUNDED", "Sorry about that."))).andExpect(status().isOk());

        // 30.00 was still owed; the 70.00 already paid comes back to the account.
        assertThat(jdbc.queryForObject("select owed from cards where id = ?", BigDecimal.class, card))
                .isEqualByComparingTo("0.00");
        assertThat(balance(account)).isEqualByComparingTo("200.00");
        mockMvc.perform(asCustomer(customer, get("/api/cards/{id}/transactions", card)))
                .andExpect(jsonPath("$.content[0].type").value("REFUND"))
                .andExpect(jsonPath("$.content[0].amount").value(30.0));
        assertThat(jdbc.queryForObject("select count(*) from card_cashback where card_id = ?", Integer.class, card))
                .as("cashback not paid yet is taken back").isZero();
    }

    @Test
    void aPurchaseAlreadyPaidOffNeedsAnAccountToRefundInto() throws Exception {
        long customer = newCustomerId();
        long card = card(customer);
        purchase(card, "40.00");
        long purchase = jdbc.queryForObject("select id from card_transactions where card_id = ?", Long.class, card);
        long id = id(mockMvc.perform(asCustomer(customer, report("CARD", purchase, "PAID_TWICE")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        jdbc.update("update cards set owed = 15 where id = ?", card);

        mockMvc.perform(asStaff(resolve(id, "REFUNDED", null))).andExpect(status().isConflict());

        assertThat(jdbc.queryForObject("select owed from cards where id = ?", BigDecimal.class, card))
                .as("nothing half done").isEqualByComparingTo("15.00");
        assertThat(jdbc.queryForObject("select status from disputes where id = ?", String.class, id)).isEqualTo("OPEN");
    }

    @Test
    void turningOneDownNeedsAnAnswerAndMovesNoMoney() throws Exception {
        long customer = newCustomerId();
        long from = createAccount(customer, "CHECKING");
        long to = createAccount(newCustomerId(), "CHECKING");
        deposit(from, "50.00");
        mockMvc.perform(transfer(customer, from, numberOf(to), "20.00")).andExpect(status().isOk());
        long id = id(mockMvc.perform(asCustomer(customer, report("TRANSFER", entry(from, "TRANSFER_OUT"), "OTHER")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());

        mockMvc.perform(asStaff(resolve(id, "REJECTED", "  "))).andExpect(status().isBadRequest());
        mockMvc.perform(asStaff(resolve(id, "REJECTED", "You confirmed it by email."))).andExpect(status().isOk());

        assertThat(balance(from)).isEqualByComparingTo("30.00");
        mockMvc.perform(asCustomer(customer, get("/api/disputes")))
                .andExpect(jsonPath("$.content[0].answer").value("You confirmed it by email."));
        String payloads = String.join(" ", jdbc.queryForList(
                "select payload from outbox_events where payload like ?", String.class, "%" + customer + "%"));
        assertThat(payloads).contains("DISPUTE_OPENED", "DISPUTE_RESOLVED").doesNotContain("You confirmed");
    }

    @Test
    void onlyTheCustomersOwnRecentPaymentsToOthersCanBeReported() throws Exception {
        long customer = newCustomerId();
        long stranger = newCustomerId();
        long checking = createAccount(customer, "CHECKING");
        long savings = createAccount(customer, "SAVINGS");
        long other = createAccount(stranger, "CHECKING");
        deposit(checking, "500.00");
        mockMvc.perform(transfer(customer, checking, numberOf(savings), "10.00")).andExpect(status().isOk());
        long toSelf = entry(checking, "TRANSFER_OUT");
        mockMvc.perform(asCustomer(customer, report("TRANSFER", toSelf, "OTHER"))).andExpect(status().isBadRequest());
        mockMvc.perform(asCustomer(customer, report("TRANSFER", entry(checking, "DEPOSIT"), "OTHER")))
                .andExpect(status().isNotFound());

        mockMvc.perform(transfer(customer, checking, numberOf(other), "20.00")).andExpect(status().isOk());
        long sent = jdbc.queryForObject("select max(id) from account_transactions where account_id = ?", Long.class,
                checking);
        mockMvc.perform(asCustomer(stranger, report("TRANSFER", sent, "NOT_ME"))).andExpect(status().isNotFound());
        mockMvc.perform(asStaff(report("TRANSFER", sent, "NOT_ME"))).andExpect(status().isForbidden());
        jdbc.update("update account_transactions set created_at = created_at - interval '121 days' where id = ?", sent);
        mockMvc.perform(asCustomer(customer, report("TRANSFER", sent, "NOT_ME"))).andExpect(status().is(422));

        long card = card(customer);
        purchase(card, "5.00");
        long purchase = jdbc.queryForObject("select id from card_transactions where card_id = ?", Long.class, card);
        mockMvc.perform(asCustomer(stranger, report("CARD", purchase, "NOT_ME"))).andExpect(status().isNotFound());
        mockMvc.perform(get("/api/disputes")).andExpect(status().isUnauthorized());
    }

    private static MockHttpServletRequestBuilder report(String kind, long transaction, String reason) {
        return post("/api/disputes").contentType(MediaType.APPLICATION_JSON).content("{\"kind\": \"" + kind
                + "\", \"transactionId\": " + transaction + ", \"reason\": \"" + reason + "\", \"details\": \"Please check\"}");
    }

    private static MockHttpServletRequestBuilder resolve(long id, String outcome, String answer) {
        return post("/api/disputes/{id}/resolve", id).contentType(MediaType.APPLICATION_JSON).content("{\"outcome\": \""
                + outcome + "\", \"answer\": " + (answer == null ? "null" : "\"" + answer + "\"") + "}");
    }

    private static long id(String json) {
        return ((Number) JsonPath.read(json, "$.id")).longValue();
    }

    private long entry(long account, String type) {
        return jdbc.queryForObject("select max(id) from account_transactions where account_id = ? and type = ?",
                Long.class, account, type);
    }

    private long card(long customer) throws Exception {
        return id(mockMvc.perform(asStaff(post("/api/cards")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"customerId\": " + customer + ", \"creditLimit\": 1000}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
    }

    private void purchase(long card, String amount) throws Exception {
        mockMvc.perform(asStaff(post("/api/cards/{id}/purchases", card)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount\": " + amount + ", \"merchant\": \"Shop\"}")).andExpect(status().isOk());
    }
}
