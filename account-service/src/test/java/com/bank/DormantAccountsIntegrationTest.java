package com.bank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bank.account.dormant.DormantAccounts;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;

/** An account nobody has used for 24 months lets no money out until staff reactivate it. */
class DormantAccountsIntegrationTest extends BankApiTest {

    @Autowired
    private DormantAccounts dormant;

    @Test
    void anUnusedAccountLetsNoMoneyOutUntilStaffReactivateIt() throws Exception {
        long customer = newCustomerId();
        long account = createAccount(customer, "CHECKING");
        long other = createAccount(newCustomerId(), "CHECKING");
        deposit(account, "100.00");
        age(account, 25);

        assertThat(dormant.dueIds()).contains(account).doesNotContain(other);
        assertThat(dormant.markIfUnused(account)).isTrue();
        assertThat(dormant.markIfUnused(account)).as("only once").isFalse();
        assertThat(events(account, "ACCOUNT_DORMANT")).isEqualTo(1);

        mockMvc.perform(transfer(customer, account, numberOf(other), "10.00")).andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("dormant")));
        mockMvc.perform(asStaff(post("/api/accounts/{id}/withdraw", account)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount\": 10}")).andExpect(status().isUnprocessableContent());
        deposit(account, "5.00");
        assertThat(balance(account)).isEqualByComparingTo("105.00");
        mockMvc.perform(asCustomer(customer, get("/api/accounts/{id}", account)))
                .andExpect(jsonPath("$.dormantSince").isNotEmpty());

        mockMvc.perform(asCustomer(customer, post("/api/accounts/{id}/reactivate", account))).andExpect(status().isForbidden());
        mockMvc.perform(asStaff(post("/api/accounts/{id}/reactivate", account))).andExpect(status().isOk())
                .andExpect(jsonPath("$.dormantSince").isEmpty());
        mockMvc.perform(asStaff(post("/api/accounts/{id}/reactivate", account))).andExpect(status().isConflict());
        assertThat(events(account, "ACCOUNT_REACTIVATED")).isEqualTo(1);

        age(account, 25); // the entries are old again, but it was reactivated just now
        assertThat(dormant.dueIds()).doesNotContain(account);
        mockMvc.perform(transfer(customer, account, numberOf(other), "10.00")).andExpect(status().isOk());
    }

    @Test
    void interestIsNotUseButAPaymentOrSomethingStillRunningIs() throws Exception {
        long customer = newCustomerId();
        long onlyInterest = createAccount(customer, "SAVINGS");
        deposit(onlyInterest, "100.00");
        age(onlyInterest, 30);
        jdbc.update("insert into account_transactions (account_id, type, amount, amount_inr, balance_after, created_at) "
                + "values (?, 'INTEREST', 1, 1, 101, now())", onlyInterest);
        long used = createAccount(customer, "CHECKING");
        deposit(used, "100.00");
        age(used, 23);
        long withDeposit = createAccount(customer, "CHECKING");
        deposit(withDeposit, "5000.00");
        mockMvc.perform(asCustomer(customer, post("/api/accounts/{id}/fixed-deposits", withDeposit))
                .contentType(MediaType.APPLICATION_JSON).content("{\"amount\": 1000, \"months\": 12}"))
                .andExpect(status().is2xxSuccessful());
        age(withDeposit, 30);

        assertThat(dormant.dueIds()).contains(onlyInterest).doesNotContain(used, withDeposit);
        assertThat(dormant.markIfUnused(used)).isFalse();
    }

    /** Makes the account and everything on it this many months old. */
    private void age(long account, int months) {
        jdbc.update("update accounts set created_at = now() - make_interval(months => ?) where id = ?", months, account);
        jdbc.update("update account_transactions set created_at = now() - make_interval(months => ?) where account_id = ?",
                months, account);
    }

    private int events(long account, String type) {
        return jdbc.queryForObject("select count(*) from outbox_events where aggregate_id = ? and payload like ?",
                Integer.class, String.valueOf(account), "%\"type\":\"" + type + "\"%");
    }
}
