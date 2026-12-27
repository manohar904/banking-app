package com.bank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bank.common.security.StaffRole;
import com.jayway.jsonpath.JsonPath;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** Second approval: big staff actions wait for a second member of staff. Two members of staff here, Asha and Ben. */
@TestPropertySource(properties = {"bank.approvals.enabled=true", "bank.approvals.amount=50000.00",
        "bank.approvals.card-limit=10000.00"})
class ApprovalsIntegrationTest extends BankApiTest {

    private static final long ASHA = 201L;
    private static final long BEN = 202L;

    @Test
    void aBigDepositHappensOnlyWhenSomeoneElseApprovesIt() throws Exception {
        long account = createAccount(newCustomerId(), "CHECKING");
        // Under the amount: at once.
        mockMvc.perform(money(ASHA, account, "deposit", "49999.99")).andExpect(status().isOk());

        long id = idOf(mockMvc.perform(money(ASHA, account, "deposit", "50000.00"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.approvalRequired").value(true))
                .andExpect(jsonPath("$.kind").value("DEPOSIT"))
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.summary").value(Matchers.startsWith("Deposit of 50000.00 INR into account"))));
        assertThat(balance(account)).isEqualByComparingTo("49999.99");
        mockMvc.perform(as(staff(BEN), get("/api/approvals")))
                .andExpect(jsonPath("$[?(@.id == %d)].requestedByUserId".formatted(id)).value(Matchers.contains((int) ASHA)));

        // Not by whoever asked, and not by a customer.
        mockMvc.perform(as(staff(ASHA), post("/api/approvals/{id}/approve", id))).andExpect(status().isForbidden());
        mockMvc.perform(asCustomer(newCustomerId(), post("/api/approvals/{id}/approve", id)))
                .andExpect(status().isForbidden());
        mockMvc.perform(as(staff(BEN), post("/api/approvals/{id}/approve", id)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"))
                .andExpect(jsonPath("$.decidedByUserId").value((int) BEN));
        assertThat(balance(account)).isEqualByComparingTo("99999.99");
        // Once only.
        mockMvc.perform(as(staff(BEN), post("/api/approvals/{id}/approve", id))).andExpect(status().isConflict());
        assertThat(balance(account)).isEqualByComparingTo("99999.99");
        assertThat(jdbc.queryForObject("select count(*) from outbox_events where aggregate_id = ? and payload like ?",
                Long.class, "approval-" + id, "%APPROVAL_APPROVED%")).isEqualTo(1);
    }

    @Test
    void whatCantBeDoneYetKeepsWaitingAndCanBeTurnedDownOrTakenBack() throws Exception {
        long account = createAccount(newCustomerId(), "CHECKING");
        long withdrawal = idOf(mockMvc.perform(money(ASHA, account, "withdraw", "60000.00")).andExpect(status().isAccepted()));

        // Nothing there to take: nothing changes, and it still waits.
        mockMvc.perform(as(staff(BEN), post("/api/approvals/{id}/approve", withdrawal)))
                .andExpect(status().isUnprocessableContent());
        mockMvc.perform(as(staff(BEN), get("/api/approvals")))
                .andExpect(jsonPath("$[?(@.id == %d)].status".formatted(withdrawal)).value(Matchers.contains("PENDING")));
        mockMvc.perform(as(staff(BEN), post("/api/approvals/{id}/reject", withdrawal))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"note\": \"No money there\"}"))
                .andExpect(jsonPath("$.status").value("REJECTED"))
                .andExpect(jsonPath("$.note").value("No money there"));

        long transfer = idOf(mockMvc.perform(as(staff(ASHA), post("/api/accounts/{id}/transfer", account))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"toAccountNumber\": \"" + numberOf(createAccount(newCustomerId(), "CHECKING"))
                                + "\", \"amount\": 75000.00}"))
                .andExpect(status().isAccepted()));
        mockMvc.perform(as(staff(ASHA), post("/api/approvals/{id}/reject", transfer)))
                .andExpect(jsonPath("$.status").value("CANCELLED"));

        // Lapsed: can't be approved any more.
        long lapsed = idOf(mockMvc.perform(money(ASHA, account, "deposit", "50000.00")).andExpect(status().isAccepted()));
        jdbc.update("update approvals set expires_at = now() - interval '1 minute' where id = ?", lapsed);
        mockMvc.perform(as(staff(BEN), get("/api/approvals")))
                .andExpect(jsonPath("$[?(@.id == %d)].status".formatted(lapsed)).value(Matchers.contains("EXPIRED")));
        mockMvc.perform(as(staff(BEN), post("/api/approvals/{id}/approve", lapsed))).andExpect(status().isConflict());
        assertThat(balance(account)).isEqualByComparingTo("0.00");
    }

    @Test
    void anAmountInAnotherCurrencyCountsAtItsValueInRupees() throws Exception {
        mockMvc.perform(as(staff(ASHA), put("/api/exchange-rates/GBP")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"inrPerUnit\": 100.00}")).andExpect(status().isOk());
        String json = mockMvc.perform(as(staff(ASHA), post("/api/accounts")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"customerId\": " + newCustomerId() + ", \"type\": \"SAVINGS\", \"currency\": \"GBP\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        long pounds = ((Number) JsonPath.read(json, "$.id")).longValue();

        mockMvc.perform(money(ASHA, pounds, "deposit", "499.99")).andExpect(status().isOk());
        mockMvc.perform(money(ASHA, pounds, "deposit", "500.00")).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.summary").value(Matchers.startsWith("Deposit of 500.00 GBP")));
    }

    @Test
    void raisingOverdraftsLimitsAndCardLimitsWaitsButLoweringDoesNot() throws Exception {
        long customer = newCustomerId();
        long account = createAccount(customer, "CHECKING");

        long overdraft = idOf(mockMvc.perform(as(staff(ASHA), put("/api/accounts/{id}/overdraft", account))
                .contentType(MediaType.APPLICATION_JSON).content("{\"limit\": 100}")).andExpect(status().isAccepted()));
        mockMvc.perform(as(staff(BEN), post("/api/approvals/{id}/approve", overdraft))).andExpect(status().isOk());
        mockMvc.perform(as(staff(ASHA), put("/api/accounts/{id}/overdraft", account))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"limit\": 50}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.overdraftLimit").value(50.00));

        mockMvc.perform(limit(ASHA, customer, "1500.00", false)).andExpect(status().isAccepted());
        mockMvc.perform(limit(ASHA, customer, "2000.00", true)).andExpect(status().isAccepted());
        mockMvc.perform(limit(ASHA, customer, "300.00", false)).andExpect(status().isOk())
                .andExpect(jsonPath("$.usualLimit").value(300.00));
        // Back to the bank's 1,000 from 300 is a raise too.
        mockMvc.perform(as(staff(ASHA), org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .delete("/api/transfer-limit").param("customerId", String.valueOf(customer))))
                .andExpect(status().isAccepted());

        mockMvc.perform(card(ASHA, customer, "10000.00")).andExpect(status().isAccepted());
        assertThat(jdbc.queryForObject("select count(*) from cards where customer_id = ?", Long.class, customer)).isZero();
        long card = idOf(mockMvc.perform(card(ASHA, customer, "9999.99")).andExpect(status().isCreated()));
        mockMvc.perform(as(staff(ASHA), put("/api/cards/{id}/limit", card)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"creditLimit\": 15000.00}")).andExpect(status().isAccepted());
        mockMvc.perform(as(staff(ASHA), put("/api/cards/{id}/limit", card)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"creditLimit\": 5000.00}")).andExpect(status().isOk());
    }

    @Test
    void aTellerTakesBackOnlyTheirOwnRequest() throws Exception {
        long account = createAccount(newCustomerId(), "CHECKING");
        String teller = gateway.forStaff(213L, StaffRole.TELLER);
        String colleague = gateway.forStaff(214L, StaffRole.TELLER);
        long request = idOf(mockMvc.perform(as(teller, post("/api/accounts/{id}/deposit", account))
                .contentType(MediaType.APPLICATION_JSON).content("{\"amount\": 90000}")).andExpect(status().isAccepted()));

        mockMvc.perform(as(colleague, post("/api/approvals/{id}/approve", request))).andExpect(status().isForbidden());
        mockMvc.perform(as(colleague, post("/api/approvals/{id}/reject", request))).andExpect(status().isForbidden());
        mockMvc.perform(as(teller, post("/api/approvals/{id}/reject", request))).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));
    }

    private MockHttpServletRequestBuilder money(long staff, long account, String action, String amount) {
        return as(staff(staff), post("/api/accounts/{id}/" + action, account))
                .contentType(MediaType.APPLICATION_JSON).content("{\"amount\": " + amount + "}");
    }

    private MockHttpServletRequestBuilder limit(long staff, long customer, String limit, boolean todayOnly) {
        return as(staff(staff), put("/api/transfer-limit")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"customerId\": %d, \"limit\": %s, \"todayOnly\": %s}".formatted(customer, limit, todayOnly));
    }

    private MockHttpServletRequestBuilder card(long staff, long customer, String limit) {
        return as(staff(staff), post("/api/cards")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"customerId\": " + customer + ", \"creditLimit\": " + limit + "}");
    }

    private static String staff(long userId) {
        return gateway.forUser(userId, "STAFF", null);
    }

    private static long idOf(ResultActions result) throws Exception {
        return ((Number) JsonPath.read(result.andReturn().getResponse().getContentAsString(), "$.id")).longValue();
    }
}
