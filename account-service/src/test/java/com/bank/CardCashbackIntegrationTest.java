package com.bank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bank.account.card.CardCashback;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;

/** Cashback on card purchases, paid monthly. The default rate is 1%. */
class CardCashbackIntegrationTest extends BankApiTest {

    @Autowired
    private CardCashback cashback;

    @Test
    void purchasesEarnCashbackPaidOnceIntoTheOldestCheckingAccount() throws Exception {
        long customer = newCustomerId();
        createAccount(customer, "SAVINGS");
        long checking = createAccount(customer, "CHECKING");
        long card = card(customer);
        purchase(card, "120.00");
        purchase(card, "33.99"); // 0.3399: part-cents are dropped
        purchase(card, "0.50");  // under a cent, so nothing

        mockMvc.perform(asCustomer(customer, get("/api/cards/{id}/cashback", card)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.waiting").value(1.53))
                .andExpect(jsonPath("$.paidTotal").value(0.00))
                .andExpect(jsonPath("$.accountNumber").value(numberOf(checking)))
                .andExpect(jsonPath("$.chosen").value(false));
        assertThat(cashback.payIfDue(card)).as("this month's is not due yet").isFalse();

        earnedLastMonth(card);
        assertThat(cashback.dueCardIds()).contains(card);
        assertThat(cashback.payIfDue(card)).isTrue();
        assertThat(cashback.payIfDue(card)).as("paid once").isFalse();

        assertThat(balance(checking)).isEqualByComparingTo("1.53");
        mockMvc.perform(asCustomer(customer, get("/api/accounts/{id}/transactions", checking)
                        .param("direction", "IN")))
                .andExpect(jsonPath("$.content[0].type").value("CASHBACK"))
                .andExpect(jsonPath("$.content[0].amount").value(1.53));
        mockMvc.perform(asCustomer(customer, get("/api/accounts/{id}/summary", checking)))
                .andExpect(jsonPath("$[0].moneyIn").value(1.53));
        mockMvc.perform(asCustomer(customer, get("/api/cards/{id}/cashback", card)))
                .andExpect(jsonPath("$.waiting").value(0.00))
                .andExpect(jsonPath("$.paidTotal").value(1.53));
        assertThat(jdbc.queryForObject("select count(*) from outbox_events where payload like ?", Integer.class,
                "%CASHBACK_PAID%" + customer + "%")).isEqualTo(1);
    }

    @Test
    void theCustomerPicksOneOfTheirOwnAccounts() throws Exception {
        long customer = newCustomerId();
        long checking = createAccount(customer, "CHECKING");
        long savings = createAccount(customer, "SAVINGS");
        long stranger = newCustomerId();
        long strangers = createAccount(stranger, "CHECKING");
        long card = card(customer);
        purchase(card, "200.00");

        mockMvc.perform(asCustomer(customer, payInto(card, strangers))).andExpect(status().isNotFound());
        mockMvc.perform(asCustomer(stranger, payInto(card, strangers))).andExpect(status().isNotFound());
        mockMvc.perform(asCustomer(stranger, get("/api/cards/{id}/cashback", card))).andExpect(status().isNotFound());
        mockMvc.perform(asCustomer(customer, payInto(card, savings)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accountNumber").value(numberOf(savings)))
                .andExpect(jsonPath("$.chosen").value(true));

        earnedLastMonth(card);
        assertThat(cashback.payIfDue(card)).isTrue();
        assertThat(balance(savings)).isEqualByComparingTo("2.00");
        assertThat(balance(checking)).isEqualByComparingTo("0.00");
    }

    @Test
    void withoutAnAccountItWaits() throws Exception {
        long customer = newCustomerId();
        long card = card(customer);
        purchase(card, "100.00");
        earnedLastMonth(card);

        assertThat(cashback.payIfDue(card)).isFalse();
        long account = createAccount(customer, "SAVINGS");
        assertThat(cashback.payIfDue(card)).isTrue();
        assertThat(balance(account)).isEqualByComparingTo("1.00");
    }

    private long card(long customer) throws Exception {
        String json = mockMvc.perform(asStaff(post("/api/cards")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"customerId\": " + customer + ", \"creditLimit\": 1000}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return ((Number) JsonPath.read(json, "$.id")).longValue();
    }

    private void purchase(long card, String amount) throws Exception {
        mockMvc.perform(asStaff(post("/api/cards/{id}/purchases", card)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount\": " + amount + ", \"merchant\": \"Shop\"}")).andExpect(status().isOk());
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder payInto(long card, long account) {
        return put("/api/cards/{id}/cashback", card).contentType(MediaType.APPLICATION_JSON)
                .content("{\"accountId\": " + account + "}");
    }

    private void earnedLastMonth(long card) {
        jdbc.update("update card_cashback set earned_at = earned_at - interval '32 days' where card_id = ?", card);
    }
}
