package com.bank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bank.account.AccountService;
import com.bank.account.child.Children;
import com.bank.common.ConflictException;
import java.time.LocalDate;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

/** Children's accounts: a parent sees them, pays pocket money and sets a lower limit; children get no credit. */
class ChildrenIntegrationTest extends BankApiTest {

    @Autowired
    private Children children;

    @Autowired
    private AccountService accountService;

    @Test
    void aParentSeesTheirChildsAccountsAndHistoryButCannotMoveTheirMoney() throws Exception {
        long parent = newCustomerId();
        long child = newCustomerId();
        long parentsAccount = createAccount(parent, "CHECKING");
        long childsAccount = createAccount(child, "SAVINGS");
        deposit(childsAccount, "12.50");
        link(child, parent).andExpect(status().isCreated()).andExpect(jsonPath("$.customerId").value(child));

        mockMvc.perform(asCustomer(parent, get("/api/children")))
                .andExpect(jsonPath("$.parentCustomerId").doesNotExist())
                .andExpect(jsonPath("$.children[0].customerId").value(child))
                .andExpect(jsonPath("$.children[0].accounts[0].id").value(childsAccount))
                .andExpect(jsonPath("$.children[0].accounts[0].balance").value(12.50))
                .andExpect(jsonPath("$.children[0].pocketMoney").doesNotExist());
        mockMvc.perform(asCustomer(child, get("/api/children")))
                .andExpect(jsonPath("$.parentCustomerId").value(parent))
                .andExpect(jsonPath("$.children").isEmpty());
        mockMvc.perform(asCustomer(parent, get("/api/children/{c}/accounts/{a}/transactions", child, childsAccount)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].type").value("DEPOSIT"));

        // Only sees: the child's money is moved by nobody but the child.
        mockMvc.perform(transfer(parent, childsAccount, numberOf(parentsAccount), "5.00")).andExpect(status().isForbidden());
        mockMvc.perform(asCustomer(parent, get("/api/accounts/{id}", childsAccount))).andExpect(status().isForbidden());
        // Someone else's child, or the parent's own account through the child's path: nothing to see.
        long stranger = newCustomerId();
        mockMvc.perform(asCustomer(stranger, get("/api/children/{c}/accounts/{a}/transactions", child, childsAccount)))
                .andExpect(status().isNotFound());
        mockMvc.perform(asCustomer(parent, get("/api/children/{c}/accounts/{a}/transactions", child, parentsAccount)))
                .andExpect(status().isNotFound());
        assertThat(eventsFor(child, "CHILD_LINKED")).isEqualTo(1);
    }

    @Test
    void onlyStaffLinkAndOnlyOneParentAndNoParentIsAChild() throws Exception {
        long parent = newCustomerId();
        long child = newCustomerId();
        mockMvc.perform(asCustomer(parent, post("/api/children")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"childCustomerId\": " + child + ", \"parentCustomerId\": " + parent + "}"))
                .andExpect(status().isForbidden());
        link(child, child).andExpect(status().isBadRequest());
        link(child, parent).andExpect(status().isCreated());

        link(child, newCustomerId()).andExpect(status().isConflict());   // already has a parent
        link(parent, newCustomerId()).andExpect(status().isConflict());  // a parent can't be a child
        link(newCustomerId(), child).andExpect(status().isConflict());   // a child can't be a parent
        assertThatThrownBy(() -> accountService.retireCustomer(child)).isInstanceOf(ConflictException.class);

        mockMvc.perform(asStaff(delete("/api/children/{id}", child))).andExpect(status().isNoContent());
        mockMvc.perform(asCustomer(parent, get("/api/children"))).andExpect(jsonPath("$.children").isEmpty());
        assertThat(eventsFor(child, "CHILD_UNLINKED")).isEqualTo(1);
    }

    @Test
    void childrenGetNoCreditCardsLoansOrOverdrafts() throws Exception {
        long withCard = newCustomerId();
        mockMvc.perform(issueCard(withCard)).andExpect(status().isCreated());
        link(withCard, newCustomerId()).andExpect(status().isConflict());

        long child = newCustomerId();
        long checking = createAccount(child, "CHECKING");
        link(child, newCustomerId()).andExpect(status().isCreated());

        mockMvc.perform(issueCard(child)).andExpect(status().isConflict());
        mockMvc.perform(asStaff(put("/api/accounts/{id}/overdraft", checking))
                .contentType(MediaType.APPLICATION_JSON).content("{\"limit\": 100}")).andExpect(status().isConflict());
        mockMvc.perform(asCustomer(child, post("/api/loans")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"accountId\": %d, \"amount\": 1000.00, \"months\": 12, \"purpose\": \"A bike\"}"
                                .formatted(checking)))
                .andExpect(status().isConflict());
    }

    @Test
    void pocketMoneyIsPaidWeeklyAndTheParentIsToldWhenItCannotBe() throws Exception {
        long parent = newCustomerId();
        long child = newCustomerId();
        long from = createAccount(parent, "CHECKING");
        long into = createAccount(child, "SAVINGS");
        deposit(from, "15.00");
        link(child, parent).andExpect(status().isCreated());

        // Only the parent, only from their own account and only into the child's.
        long other = createAccount(newCustomerId(), "CHECKING");
        setPocketMoney(child, child, "10.00", from, into).andExpect(status().isNotFound());
        setPocketMoney(parent, child, "10.00", other, into).andExpect(status().isNotFound());
        setPocketMoney(parent, child, "10.00", from, other).andExpect(status().isNotFound());
        setPocketMoney(parent, child, "500.01", from, into).andExpect(status().isBadRequest());
        setPocketMoney(parent, child, "10.00", from, into).andExpect(status().isOk())
                .andExpect(jsonPath("$.pocketMoney.amount").value(10.00))
                .andExpect(jsonPath("$.pocketMoney.day").value("SATURDAY"));

        dueTwoWeeksAgo(child);
        assertThat(children.pocketMoneyDue()).contains(child);
        assertThat(children.payPocketMoneyIfDue(child)).isTrue();
        assertThat(balance(from)).isEqualByComparingTo("5.00");
        assertThat(balance(into)).isEqualByComparingTo("10.00");
        // The missed week is not paid twice: the next one is after today.
        LocalDate next = jdbc.queryForObject("select pocket_money_next_on from children where child_customer_id = ?",
                LocalDate.class, child);
        assertThat(next).isAfter(LocalDate.now(ZoneOffset.UTC));
        assertThat(children.payPocketMoneyIfDue(child)).isFalse();
        assertThat(eventsFor(child, "POCKET_MONEY_PAID")).isEqualTo(1);

        // Only 5.00 left: nothing is paid, the parent is told, and it moves on to the next week.
        dueTwoWeeksAgo(child);
        assertThat(children.payPocketMoneyIfDue(child)).isFalse();
        assertThat(balance(from)).isEqualByComparingTo("5.00");
        assertThat(balance(into)).isEqualByComparingTo("10.00");
        assertThat(eventsFor(child, "POCKET_MONEY_MISSED")).isEqualTo(1);
        mockMvc.perform(asCustomer(parent, get("/api/children")))
                .andExpect(jsonPath("$.children[0].pocketMoney.problem")
                        .value(org.hamcrest.Matchers.startsWith("Not enough money in the account ending")));

        mockMvc.perform(asCustomer(parent, delete("/api/children/{id}/pocket-money", child)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.pocketMoney").doesNotExist());
        assertThat(children.pocketMoneyDue()).doesNotContain(child);
    }

    @Test
    void aParentSetsALowerLimitTheChildCannotRemoveOrGoAbove() throws Exception {
        long parent = newCustomerId();
        long child = newCustomerId();
        link(child, parent).andExpect(status().isCreated());

        setLimit(parent, child, "1000.01").andExpect(status().isBadRequest()); // above the bank's
        setLimit(newCustomerId(), child, "50.00").andExpect(status().isNotFound());
        setLimit(child, child, "5000.00").andExpect(status().isNotFound());
        setLimit(parent, child, "50.00").andExpect(status().isOk())
                .andExpect(jsonPath("$.transferLimit.dailyLimit").value(50.00))
                .andExpect(jsonPath("$.transferLimit.parentLimit").value(50.00));

        mockMvc.perform(asCustomer(child, put("/api/transfer-limit/own")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"limit\": 60.00}")).andExpect(status().isBadRequest());
        mockMvc.perform(asCustomer(child, delete("/api/transfer-limit/own"))).andExpect(status().isOk());
        mockMvc.perform(asCustomer(child, get("/api/transfer-limit"))).andExpect(jsonPath("$.dailyLimit").value(50.00));

        // Unlinking takes the parent's limit away.
        mockMvc.perform(asStaff(delete("/api/children/{id}", child))).andExpect(status().isNoContent());
        mockMvc.perform(asCustomer(child, get("/api/transfer-limit"))).andExpect(jsonPath("$.dailyLimit").value(1000.00));
    }

    private ResultActions link(long child, long parent) throws Exception {
        return mockMvc.perform(asStaff(post("/api/children")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"childCustomerId\": " + child + ", \"parentCustomerId\": " + parent + "}"));
    }

    private ResultActions setPocketMoney(long caller, long child, String amount, long from, long into) throws Exception {
        return mockMvc.perform(asCustomer(caller, put("/api/children/{id}/pocket-money", child))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount\": %s, \"day\": \"SATURDAY\", \"fromAccountId\": %d, \"toAccountId\": %d}"
                        .formatted(amount, from, into)));
    }

    private ResultActions setLimit(long caller, long child, String limit) throws Exception {
        return mockMvc.perform(asCustomer(caller, put("/api/children/{id}/limit", child))
                .contentType(MediaType.APPLICATION_JSON).content("{\"limit\": " + limit + "}"));
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder issueCard(long customer) {
        return asStaff(post("/api/cards")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"customerId\": " + customer + ", \"creditLimit\": 1000}");
    }

    private void dueTwoWeeksAgo(long child) {
        jdbc.update("update children set pocket_money_next_on = current_date - 14 where child_customer_id = ?", child);
    }

    private long eventsFor(long child, String type) {
        return jdbc.queryForObject("select count(*) from outbox_events where aggregate_id = ? and payload like ?",
                Long.class, String.valueOf(child), "%\"type\":\"" + type + "\"%");
    }
}
