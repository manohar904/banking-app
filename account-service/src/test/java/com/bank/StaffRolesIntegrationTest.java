package com.bank;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bank.common.security.StaffRole;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** Tellers do the daily work, managers decide, auditors read. */
class StaffRolesIntegrationTest extends BankApiTest {

    @Test
    void tellersMoveMoneyAndManagersDecide() throws Exception {
        long account = createAccount(newCustomerId(), "CHECKING");
        String teller = gateway.forStaff(11L, StaffRole.TELLER);
        mockMvc.perform(as(teller, money(account, "deposit"))).andExpect(status().isOk());
        mockMvc.perform(as(teller, money(account, "withdraw"))).andExpect(status().isOk());

        for (MockHttpServletRequestBuilder decision : decisions(account)) {
            mockMvc.perform(as(teller, decision)).andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.detail").value("Your staff role does not allow this. Ask a manager."));
        }
        mockMvc.perform(asStaff(put("/api/accounts/{id}/overdraft", account)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"limit\": 0}")).andExpect(status().isOk());
    }

    @Test
    void auditorsReadEverythingAndChangeNothing() throws Exception {
        long customer = newCustomerId();
        long account = createAccount(customer, "CHECKING");
        // Also a session from before there were roles.
        for (StaffRole role : new StaffRole[] {StaffRole.AUDITOR, null}) {
            String token = gateway.forStaff(12L, role);
            for (String path : List.of("/api/accounts", "/api/accounts/" + account, "/api/dashboard", "/api/approvals",
                    "/api/loans?customerId=" + customer, "/api/billers", "/api/disputes")) {
                mockMvc.perform(as(token, get(path))).andExpect(status().isOk());
            }
            mockMvc.perform(as(token, money(account, "deposit"))).andExpect(status().isForbidden());
            mockMvc.perform(as(token, post("/api/accounts")).contentType(MediaType.APPLICATION_JSON)
                    .content("{\"customerId\": " + customer + ", \"type\": \"CHECKING\"}")).andExpect(status().isForbidden());
            for (MockHttpServletRequestBuilder decision : decisions(account)) {
                mockMvc.perform(as(token, decision)).andExpect(status().isForbidden());
            }
        }
    }

    @Test
    void aTellerTakesBackOnlyTheirOwnRequest() throws Exception {
        long account = createAccount(newCustomerId(), "CHECKING");
        String teller = gateway.forStaff(13L, StaffRole.TELLER);
        String colleague = gateway.forStaff(14L, StaffRole.TELLER);
        mockMvc.perform(as(teller, post("/api/accounts/{id}/deposit", account)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount\": 90000}")).andExpect(status().isAccepted());
        Long request = jdbc.queryForObject("select max(id) from approvals where requested_by_user_id = 13", Long.class);

        mockMvc.perform(as(colleague, post("/api/approvals/{id}/approve", request))).andExpect(status().isForbidden());
        mockMvc.perform(as(colleague, post("/api/approvals/{id}/reject", request))).andExpect(status().isForbidden());
        mockMvc.perform(as(teller, post("/api/approvals/{id}/reject", request))).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));
    }

    private static MockHttpServletRequestBuilder money(long account, String what) {
        return post("/api/accounts/{id}/" + what, account).contentType(MediaType.APPLICATION_JSON).content("{\"amount\": 5}");
    }

    /** Refused before anything is looked up, so the ids needn't exist. */
    private static List<MockHttpServletRequestBuilder> decisions(long account) {
        return List.of(post("/api/loans/1/approve"), post("/api/loans/1/reject"), post("/api/cards"),
                put("/api/cards/1/limit"), post("/api/disputes/1/resolve"), post("/api/payment-flags/1/review"),
                post("/api/approvals/1/approve"), post("/api/billers"), put("/api/billers/1"),
                put("/api/exchange-rates/USD"), put("/api/transfer-limit"), delete("/api/transfer-limit"),
                put("/api/accounts/{id}/overdraft", account), post("/api/accounts/{id}/reactivate", account),
                delete("/api/accounts/{id}", account));
    }
}
