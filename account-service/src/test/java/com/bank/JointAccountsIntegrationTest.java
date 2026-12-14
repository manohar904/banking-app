package com.bank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bank.account.AccountService;
import com.bank.common.ConflictException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** Joint accounts: other customers who hold an account with its owner. */
@TestPropertySource(properties = "bank.transfers.customer-daily-limit=1000.00")
class JointAccountsIntegrationTest extends BankApiTest {

    @Autowired
    private AccountService accountService;

    @Test
    void aJointHolderSeesTheAccountAndSendsFromItUnderTheirOwnDailyLimit() throws Exception {
        long owner = newCustomerId();
        long partner = newCustomerId();
        long joint = createAccount(owner, "CHECKING");
        long partnersOwn = createAccount(partner, "CHECKING");
        String elsewhere = numberOf(createAccount(newCustomerId(), "CHECKING"));
        deposit(joint, "2000.00");

        mockMvc.perform(asCustomer(partner, get("/api/accounts/{id}", joint))).andExpect(status().isForbidden());
        mockMvc.perform(addHolder(joint, partner))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.customerId").value(owner))
                .andExpect(jsonPath("$.jointHolderIds[0]").value(partner));

        mockMvc.perform(asCustomer(partner, get("/api/accounts").param("customerId", String.valueOf(partner))))
                .andExpect(jsonPath("$.page.totalElements").value(2))
                .andExpect(jsonPath("$.content[?(@.id == " + joint + ")].jointHolderIds[0]")
                        .value(org.hamcrest.Matchers.contains(partner)));
        mockMvc.perform(asCustomer(owner, get("/api/accounts/{id}", joint)))
                .andExpect(jsonPath("$.jointHolderIds[0]").value(partner));
        mockMvc.perform(asCustomer(partner, get("/api/accounts/{id}/transactions", joint))).andExpect(status().isOk());

        // Each holder has their own daily limit, counting what they sent.
        mockMvc.perform(transfer(partner, joint, elsewhere, "600.00")).andExpect(status().isOk());
        mockMvc.perform(transfer(owner, joint, elsewhere, "700.00")).andExpect(status().isOk());
        mockMvc.perform(asCustomer(partner, get("/api/accounts/{id}/transfer-allowance", joint)))
                .andExpect(jsonPath("$.sentToday").value(600.00));
        mockMvc.perform(asCustomer(owner, get("/api/accounts/{id}/transfer-allowance", joint)))
                .andExpect(jsonPath("$.sentToday").value(700.00));
        mockMvc.perform(asStaff(get("/api/accounts/{id}/transfer-allowance", joint)))
                .andExpect(jsonPath("$.sentToday").value(700.00));
        mockMvc.perform(transfer(partner, joint, elsewhere, "400.01")).andExpect(status().isUnprocessableContent());
        assertThat(jdbc.queryForObject("""
                select sent_by_customer_id from account_transactions where account_id = ? and type = 'TRANSFER_OUT'
                order by id limit 1
                """, Long.class, joint)).isEqualTo(partner);

        // Once taken off, they lose access; the account stays the owner's.
        mockMvc.perform(asStaff(delete("/api/accounts/{id}/holders/{customer}", joint, partner)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.jointHolderIds.length()").value(0));
        mockMvc.perform(asCustomer(partner, get("/api/accounts/{id}", joint))).andExpect(status().isForbidden());
        mockMvc.perform(transfer(partner, joint, elsewhere, "1.00")).andExpect(status().isForbidden());
        mockMvc.perform(asCustomer(partner, get("/api/accounts/{id}", partnersOwn))).andExpect(status().isOk());
    }

    @Test
    void onlyStaffAddHoldersOncePerCustomerAndNotTheOwner() throws Exception {
        long owner = newCustomerId();
        long partner = newCustomerId();
        long joint = createAccount(owner, "SAVINGS");

        mockMvc.perform(asCustomer(owner, post("/api/accounts/{id}/holders", joint))
                .contentType(MediaType.APPLICATION_JSON).content("{\"customerId\": " + partner + "}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(addHolder(joint, owner)).andExpect(status().isBadRequest());
        mockMvc.perform(addHolder(joint, partner)).andExpect(status().isOk());
        mockMvc.perform(addHolder(joint, partner)).andExpect(status().isConflict());
        mockMvc.perform(asStaff(delete("/api/accounts/{id}/holders/{customer}", joint, owner)))
                .andExpect(status().isNotFound());

        // A joint holder can't be deleted as a customer while they still hold it.
        assertThatThrownBy(() -> accountService.retireCustomer(partner)).isInstanceOf(ConflictException.class)
                .hasMessageContaining("joint account");
    }

    private MockHttpServletRequestBuilder addHolder(long account, long customer) {
        return asStaff(post("/api/accounts/{id}/holders", account))
                .contentType(MediaType.APPLICATION_JSON).content("{\"customerId\": " + customer + "}");
    }
}
