package com.bank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.math.BigDecimal;
import java.util.UUID;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** Card spending controls: online, abroad and contactless on or off, and a monthly cap. */
class CardControlsIntegrationTest extends BankApiTest {

    @Test
    void aCardAllowsEverythingUntilItsOwnerTurnsSomethingOff() throws Exception {
        long customer = newCustomerId();
        long card = card(customer);
        mockMvc.perform(asCustomer(customer, get("/api/cards/{id}/controls", card)))
                .andExpect(jsonPath("$.online").value(true))
                .andExpect(jsonPath("$.international").value(true))
                .andExpect(jsonPath("$.contactless").value(true))
                .andExpect(jsonPath("$.monthlyCap").doesNotExist());
        purchase(card, "10.00", "ONLINE", true).andExpect(status().isOk());

        setControls(customer, card, false, false, false, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.online").value(false))
                .andExpect(jsonPath("$.monthSpent").value(10.00));
        purchase(card, "5.00", "ONLINE", false).andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.refusedByControls").value(true))
                .andExpect(jsonPath("$.detail").value("Online purchases are turned off for this card."));
        purchase(card, "5.00", "CONTACTLESS", false).andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.detail").value(Matchers.containsString("Contactless")));
        purchase(card, "5.00", "IN_STORE", true).andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.detail").value(Matchers.containsString("abroad")));
        // Chip and PIN at home is never stopped by these.
        purchase(card, "5.00", null, null).andExpect(status().isOk());
        assertThat(owed(card)).isEqualByComparingTo("15.00");
    }

    @Test
    void theMonthlyCapCountsThisMonthsPurchases() throws Exception {
        long customer = newCustomerId();
        long card = card(customer);
        setControls(customer, card, true, true, true, "100.00").andExpect(status().isOk());

        purchase(card, "60.00", "IN_STORE", false).andExpect(status().isOk());
        purchase(card, "50.00", "IN_STORE", false).andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.detail").value(
                        "This would go over the card's monthly cap of 100.00; 40.00 is left this month."));
        purchase(card, "40.00", "IN_STORE", false).andExpect(status().isOk());
        assertThat(owed(card)).isEqualByComparingTo("100.00");
    }

    @Test
    void aRefusalIsKeptSoTheCustomerIsToldEvenBehindAnIdempotencyKey() throws Exception {
        long customer = newCustomerId();
        long card = card(customer);
        setControls(customer, card, false, true, true, null).andExpect(status().isOk());

        mockMvc.perform(purchaseRequest(card, "25.00", "ONLINE", false).header("Idempotency-Key", UUID.randomUUID().toString()))
                .andExpect(status().isUnprocessableContent());

        assertThat(jdbc.queryForList("select payload from outbox_events where aggregate_id = ? and payload like ?",
                String.class, "card-" + card, "%CARD_PURCHASE_BLOCKED%"))
                .singleElement().satisfies(payload -> assertThat(payload).contains("\"amount\":25.00")
                        .contains("Online purchases are turned off"));
        assertThat(owed(card)).isZero();
    }

    @Test
    void onlyTheCardsOwnerOrStaffChangeItsControls() throws Exception {
        long customer = newCustomerId();
        long card = card(customer);
        setControls(newCustomerId(), card, false, false, false, null).andExpect(status().isNotFound());
        mockMvc.perform(asCustomer(newCustomerId(), get("/api/cards/{id}/controls", card))).andExpect(status().isNotFound());
        mockMvc.perform(asStaff(put("/api/cards/{id}/controls", card)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"online\": false, \"international\": true, \"contactless\": true}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.online").value(false));
        setControls(customer, card, true, true, true, "0").andExpect(status().isBadRequest());
    }

    private long card(long customer) throws Exception {
        String json = mockMvc.perform(asStaff(post("/api/cards")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"customerId\": " + customer + ", \"creditLimit\": 1000}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return ((Number) JsonPath.read(json, "$.id")).longValue();
    }

    private ResultActions setControls(long caller, long card, boolean online, boolean international,
            boolean contactless, String cap) throws Exception {
        return mockMvc.perform(asCustomer(caller, put("/api/cards/{id}/controls", card)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"online\": %s, \"international\": %s, \"contactless\": %s, \"monthlyCap\": %s}"
                        .formatted(online, international, contactless, cap)));
    }

    private ResultActions purchase(long card, String amount, String channel, Boolean abroad) throws Exception {
        return mockMvc.perform(purchaseRequest(card, amount, channel, abroad));
    }

    private MockHttpServletRequestBuilder purchaseRequest(long card, String amount, String channel, Boolean abroad) {
        return asStaff(post("/api/cards/{id}/purchases", card)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount\": %s, \"merchant\": \"Shop\"%s%s}".formatted(amount,
                        channel == null ? "" : ", \"channel\": \"" + channel + "\"",
                        abroad == null ? "" : ", \"international\": " + abroad));
    }

    private BigDecimal owed(long card) {
        return jdbc.queryForObject("select owed from cards where id = ?", BigDecimal.class, card);
    }
}
