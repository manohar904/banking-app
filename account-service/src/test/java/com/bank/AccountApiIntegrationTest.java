package com.bank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bank.account.CustomerServiceClient;
import com.bank.common.ResourceNotFoundException;
import com.bank.common.idempotency.IdempotencyFilter;
import com.bank.common.security.InternalTokens;
import com.bank.common.security.TestGateway;
import com.jayway.jsonpath.JsonPath;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.client.ResourceAccessException;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Runs the service against real PostgreSQL, through its real security rules. Requires Docker. The
 * customer service is stubbed; e2e-tests covers the services working together.
 *
 * <p>The tests are deliberately not @Transactional: commits, rollbacks and constraint failures at
 * commit time are what is being tested. Each test creates its own account instead.
 */
@SpringBootTest(properties = {
        "bank.kafka.enabled=false",
        "bank.transfers.customer-daily-limit=100.00"
})
@AutoConfigureMockMvc
@Testcontainers
class AccountApiIntegrationTest {

    /** Same image as compose.yaml. */
    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18-alpine");

    /** Signs tokens for people, as the real gateway does. */
    static TestGateway gateway = TestGateway.start();

    @DynamicPropertySource
    static void trustTheTestGateway(DynamicPropertyRegistry registry) {
        gateway.register(registry);
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private InternalTokens tokens;

    @Autowired
    private IdempotencyFilter idempotency;

    @MockitoBean
    private CustomerServiceClient customerService;

    @Test
    void migrationsApplyToAnEmptyDatabase() {
        // Reaching this test also means Hibernate validated the entities against the schema.
        assertThat(jdbc.queryForObject("select count(*) from flyway_schema_history", Long.class)).isPositive();
        assertThat(jdbc.queryForObject(
                "select count(*) from flyway_schema_history where not success", Long.class)).isZero();
    }

    @Test
    void depositAndWithdrawalUpdateTheBalanceAndTheLedger() throws Exception {
        long account = createAccount(newCustomerId());

        move(account, "deposit", "100.50").andExpect(status().isOk());
        move(account, "withdraw", "25.25")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.balance").value(75.25));

        assertThat(balance(account)).isEqualByComparingTo("75.25");
        mockMvc.perform(asStaff(get("/api/accounts/{id}/transactions", account)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page.totalElements").value(2))
                .andExpect(jsonPath("$.content[0].type").value("WITHDRAWAL"))
                .andExpect(jsonPath("$.content[0].balanceAfter").value(75.25))
                .andExpect(jsonPath("$.content[1].type").value("DEPOSIT"))
                .andExpect(jsonPath("$.content[1].balanceAfter").value(100.5));
    }

    @Test
    void overdraftChangesNothing() throws Exception {
        long account = createAccount(newCustomerId());
        move(account, "deposit", "10.00").andExpect(status().isOk());

        move(account, "withdraw", "10.01").andExpect(status().isUnprocessableContent());

        assertThat(balance(account)).isEqualByComparingTo("10.00");
        assertThat(ledgerEntries(account)).isEqualTo(1);
    }

    @Test
    void depositThatOverflowsTheBalanceColumnIsRolledBack() throws Exception {
        long account = createAccount(newCustomerId());
        String largestAmount = "99999999999999999.99";
        move(account, "deposit", largestAmount).andExpect(status().isOk());

        move(account, "deposit", largestAmount).andExpect(status().is4xxClientError());

        assertThat(balance(account)).isEqualByComparingTo(largestAmount);
        assertThat(ledgerEntries(account)).isEqualTo(1);
    }

    @Test
    void accountWithHistoryCannotBeDeletedEvenAtZeroBalance() throws Exception {
        long account = createAccount(newCustomerId());
        move(account, "deposit", "5.00").andExpect(status().isOk());
        move(account, "withdraw", "5.00").andExpect(status().isOk());

        mockMvc.perform(asStaff(delete("/api/accounts/{id}", account))).andExpect(status().isConflict());

        mockMvc.perform(asStaff(get("/api/accounts/{id}", account))).andExpect(status().isOk());
    }

    @Test
    void unusedAccountCanBeDeleted() throws Exception {
        long account = createAccount(newCustomerId());

        mockMvc.perform(asStaff(delete("/api/accounts/{id}", account))).andExpect(status().isNoContent());

        mockMvc.perform(asStaff(get("/api/accounts/{id}", account))).andExpect(status().isNotFound());
    }

    @Test
    void searchNarrowsTheHistoryByKindDayAmountAndOtherAccount() throws Exception {
        long customer = newCustomerId();
        long account = createAccount(customer);
        move(account, "deposit", "100.00").andExpect(status().isOk());
        jdbc.update("update account_transactions set created_at = timestamp with time zone '2026-01-10 12:00:00+00'"
                + " where account_id = ?", account);
        long bob = createAccount(newCustomerId());
        long carol = createAccount(newCustomerId());
        transfer(account, numberOf(bob), "30.25").andExpect(status().isOk());
        transfer(account, numberOf(carol), "5.00").andExpect(status().isOk());
        move(account, "withdraw", "10.00").andExpect(status().isOk());

        searchTotal(account, Map.of("direction", List.of("IN")), 1);
        searchTotal(account, Map.of("direction", List.of("OUT")), 3);
        searchTotal(account, Map.of("type", List.of("TRANSFER_OUT")), 2);
        searchTotal(account, Map.of("type", List.of("TRANSFER_OUT", "WITHDRAWAL")), 3);
        searchTotal(account, Map.of("direction", List.of("OUT"), "minAmount", List.of("6"),
                "maxAmount", List.of("30.25")), 2);
        searchTotal(account, Map.of("from", List.of("2026-01-10"), "to", List.of("2026-01-10")), 1);
        searchTotal(account, Map.of("from", List.of("2026-01-11")), 3);
        // The last few digits are enough, and several numbers (a payee name matching two payees) can be asked for.
        searchTotal(account, Map.of("accountNumber", List.of(numberOf(bob).substring(8))), 1);
        searchTotal(account, Map.of("accountNumber", List.of(numberOf(bob), numberOf(carol))), 2);

        mockMvc.perform(as(gateway.forUser(1L, "CUSTOMER", customer), get("/api/accounts/{id}/transactions", account))
                        .param("accountNumber", numberOf(bob)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].amount").value(30.25))
                .andExpect(jsonPath("$.content[0].counterpartyAccountNumber").value(numberOf(bob)));
        mockMvc.perform(as(gateway.forUser(1L, "CUSTOMER", customer), get("/api/accounts/{id}/transactions", bob))
                        .param("direction", "IN"))
                .andExpect(status().isForbidden());
        mockMvc.perform(asStaff(get("/api/accounts/{id}/transactions", Long.MAX_VALUE)).param("direction", "IN"))
                .andExpect(status().isNotFound());
    }

    @Test
    void aSearchThatCannotMatchAnythingSaysWhy() throws Exception {
        long account = createAccount(newCustomerId());

        for (Map<String, String> bad : List.of(
                Map.of("from", "2026-02-01", "to", "2026-01-01"),
                Map.of("from", "2999-01-01"),
                Map.of("minAmount", "-1"),
                Map.of("minAmount", "20", "maxAmount", "10"),
                Map.of("accountNumber", "12ab"),
                Map.of("accountNumber", "1234567890123"),
                Map.of("type", "NOPE"),
                Map.of("direction", "SIDEWAYS"),
                Map.of("from", "yesterday"),
                Map.of("direction", "IN", "sort", "nope"))) {
            var request = asStaff(get("/api/accounts/{id}/transactions", account));
            bad.forEach(request::param);
            mockMvc.perform(request).andExpect(status().isBadRequest());
        }
    }

    @Test
    void unknownSortPropertyOnADerivedQueryReturns400() throws Exception {
        long account = createAccount(newCustomerId());

        mockMvc.perform(asStaff(get("/api/accounts/{id}/transactions", account)).param("sort", "nope"))
                .andExpect(status().isBadRequest());
    }

    /** Requests that lose the optimistic lock get a 409, so only accepted deposits may count. */
    @Test
    void simultaneousDepositsNeverLoseMoney() throws Exception {
        long account = createAccount(newCustomerId());

        List<Integer> statuses = runSimultaneously(List.of(
                deposit(account), deposit(account), deposit(account), deposit(account), deposit(account),
                deposit(account), deposit(account), deposit(account), deposit(account), deposit(account),
                deposit(account), deposit(account), deposit(account), deposit(account), deposit(account),
                deposit(account), deposit(account), deposit(account), deposit(account), deposit(account)));

        assertThat(statuses).containsAnyOf(200).isSubsetOf(200, 409);
        long accepted = Collections.frequency(statuses, 200);
        assertThat(balance(account)).isEqualByComparingTo(BigDecimal.valueOf(accepted));
        assertThat(ledgerEntries(account)).isEqualTo(accepted);
    }

    @Test
    void transferMovesTheMoneyAndRecordsBothSides() throws Exception {
        long from = fundedAccount("100.00");
        long to = fundedAccount("5.00");

        transfer(from, numberOf(to), "30.25")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(from))
                .andExpect(jsonPath("$.balance").value(69.75));

        assertThat(balance(from)).isEqualByComparingTo("69.75");
        assertThat(balance(to)).isEqualByComparingTo("35.25");
        mockMvc.perform(asStaff(get("/api/accounts/{id}/transactions", from)))
                .andExpect(jsonPath("$.content[0].type").value("TRANSFER_OUT"))
                .andExpect(jsonPath("$.content[0].amount").value(30.25))
                .andExpect(jsonPath("$.content[0].balanceAfter").value(69.75))
                .andExpect(jsonPath("$.content[0].counterpartyAccountNumber").value(numberOf(to)));
        mockMvc.perform(asStaff(get("/api/accounts/{id}/transactions", to)))
                .andExpect(jsonPath("$.content[0].type").value("TRANSFER_IN"))
                .andExpect(jsonPath("$.content[0].balanceAfter").value(35.25))
                .andExpect(jsonPath("$.content[0].counterpartyAccountNumber").value(numberOf(from)));
        assertThat(jdbc.queryForObject("""
                select count(distinct transfer_id) from account_transactions
                where account_id in (?, ?) and transfer_id is not null
                """, Long.class, from, to)).isEqualTo(1);
    }

    /** The order the two sides are written in depends on the ids, so both directions are tried. */
    @Test
    void transferWorksInBothDirections() throws Exception {
        long lower = fundedAccount("10.00");
        long higher = fundedAccount("10.00");

        transfer(higher, numberOf(lower), "4.00").andExpect(status().isOk());
        transfer(lower, numberOf(higher), "1.00").andExpect(status().isOk());

        assertThat(balance(lower)).isEqualByComparingTo("13.00");
        assertThat(balance(higher)).isEqualByComparingTo("7.00");
    }

    @Test
    void transferWithoutEnoughMoneyChangesNothing() throws Exception {
        long lower = fundedAccount("10.00");
        long higher = fundedAccount("10.00");

        transfer(lower, numberOf(higher), "10.01").andExpect(status().isUnprocessableContent());
        // Here the receiving side is written first, so it has to be rolled back.
        transfer(higher, numberOf(lower), "10.01").andExpect(status().isUnprocessableContent());

        assertThat(balance(lower)).isEqualByComparingTo("10.00");
        assertThat(balance(higher)).isEqualByComparingTo("10.00");
        assertThat(ledgerEntries(lower)).isEqualTo(1);
        assertThat(ledgerEntries(higher)).isEqualTo(1);
    }

    @Test
    void transferThatWouldOverflowTheReceiverTakesNothingFromTheSender() throws Exception {
        long from = fundedAccount("10.00");
        long to = fundedAccount("99999999999999999.99");

        transfer(from, numberOf(to), "1.00").andExpect(status().is4xxClientError());

        assertThat(balance(from)).isEqualByComparingTo("10.00");
        assertThat(balance(to)).isEqualByComparingTo("99999999999999999.99");
        assertThat(ledgerEntries(from)).isEqualTo(1);
    }

    @Test
    void anAccountCannotTransferToItself() throws Exception {
        long account = fundedAccount("10.00");

        transfer(account, numberOf(account), "1.00").andExpect(status().isBadRequest());

        assertThat(balance(account)).isEqualByComparingTo("10.00");
        assertThat(ledgerEntries(account)).isEqualTo(1);
    }

    @Test
    void transferToOrFromAnUnknownAccountIs404() throws Exception {
        long account = fundedAccount("10.00");

        transfer(account, "000000000000", "1.00").andExpect(status().isNotFound());
        transfer(Long.MAX_VALUE, numberOf(account), "1.00").andExpect(status().isNotFound());

        assertThat(balance(account)).isEqualByComparingTo("10.00");
    }

    @Test
    void transferRequestsAreValidated() throws Exception {
        long from = fundedAccount("10.00");
        long to = fundedAccount("10.00");

        transfer(from, "123", "1.00").andExpect(status().isBadRequest());
        transfer(from, numberOf(to), "0.00").andExpect(status().isBadRequest());
        transfer(from, numberOf(to), "1.001").andExpect(status().isBadRequest());

        assertThat(balance(from)).isEqualByComparingTo("10.00");
    }

    @Test
    void customerCanTransferFromTheirOwnAccount() throws Exception {
        long ada = newCustomerId();
        long from = createAccount(ada);
        move(from, "deposit", "10.00").andExpect(status().isOk());
        long to = fundedAccount("1.00");

        customerTransfer(ada, from, numberOf(to), "4.00")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.balance").value(6.00));

        assertThat(balance(to)).isEqualByComparingTo("5.00");
        assertThat(jdbc.queryForObject("select by_customer from account_transactions where account_id = ?"
                + " and type = 'TRANSFER_OUT'", Boolean.class, from)).isTrue();
    }

    @Test
    void customerCannotTransferFromSomeoneElsesAccount() throws Exception {
        long ada = newCustomerId();
        createAccount(ada);
        long someoneElses = fundedAccount("10.00");
        long to = fundedAccount("1.00");

        customerTransfer(ada, someoneElses, numberOf(to), "1.00").andExpect(status().isForbidden());
        customerTransfer(ada, Long.MAX_VALUE, numberOf(to), "1.00").andExpect(status().isForbidden());

        assertThat(balance(someoneElses)).isEqualByComparingTo("10.00");
    }

    @Test
    void customerTransfersStopAtTheDailyLimitOverAllTheirAccounts() throws Exception {
        long ada = newCustomerId();
        long checking = createAccount(ada);
        long savings = createAccount(ada);
        move(checking, "deposit", "500.00").andExpect(status().isOk());
        move(savings, "deposit", "500.00").andExpect(status().isOk());
        long to = fundedAccount("1.00");

        customerTransfer(ada, checking, numberOf(to), "60.00").andExpect(status().isOk());
        customerTransfer(ada, savings, numberOf(to), "40.01")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("40.00")));
        customerTransfer(ada, savings, numberOf(to), "40.00").andExpect(status().isOk());
        customerTransfer(ada, checking, numberOf(to), "0.01")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("tomorrow")));

        assertThat(balance(checking)).isEqualByComparingTo("440.00");
        assertThat(balance(savings)).isEqualByComparingTo("460.00");
    }

    @Test
    void staffTransfersHaveNoLimitAndDoNotUseTheCustomersAllowance() throws Exception {
        long ada = newCustomerId();
        long from = createAccount(ada);
        move(from, "deposit", "500.00").andExpect(status().isOk());
        long to = fundedAccount("1.00");

        transfer(from, numberOf(to), "300.00").andExpect(status().isOk());

        mockMvc.perform(as(gateway.forUser(1L, "CUSTOMER", ada), get("/api/accounts/{id}/transfer-allowance", from)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.dailyLimit").value(100.00))
                .andExpect(jsonPath("$.sentToday").value(0))
                .andExpect(jsonPath("$.remainingToday").value(100.00));
        customerTransfer(ada, from, numberOf(to), "100.00").andExpect(status().isOk());
        mockMvc.perform(asStaff(get("/api/accounts/{id}/transfer-allowance", from)))
                .andExpect(jsonPath("$.sentToday").value(100.00))
                .andExpect(jsonPath("$.remainingToday").value(0));
    }

    @Test
    void customerCannotSeeSomeoneElsesAllowance() throws Exception {
        long ada = newCustomerId();
        createAccount(ada);
        long someoneElses = fundedAccount("1.00");

        mockMvc.perform(as(gateway.forUser(1L, "CUSTOMER", ada),
                        get("/api/accounts/{id}/transfer-allowance", someoneElses)))
                .andExpect(status().isForbidden());
    }

    @Test
    void simultaneousCustomerTransfersCannotTogetherPassTheLimit() throws Exception {
        long ada = newCustomerId();
        long from = createAccount(ada);
        move(from, "deposit", "500.00").andExpect(status().isOk());
        String to = numberOf(fundedAccount("1.00"));

        List<Callable<Integer>> requests = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            requests.add(() -> customerTransfer(ada, from, to, "30.00").andReturn().getResponse().getStatus());
        }
        List<Integer> statuses = runSimultaneously(requests);

        // 3 x 30.00 fit under 100.00. The rest are refused or lost the race for the row and changed nothing.
        assertThat(Collections.frequency(statuses, 200)).isLessThanOrEqualTo(3);
        assertThat(balance(from)).isGreaterThanOrEqualTo(new BigDecimal("410.00"));
        assertThat(balance(from).add(new BigDecimal(Collections.frequency(statuses, 200) * 30)))
                .isEqualByComparingTo("500.00");
    }

    @Test
    void customerSeesATransferInTheirHistory() throws Exception {
        long ada = newCustomerId();
        long account = createAccount(ada);
        long from = fundedAccount("10.00");
        transfer(from, numberOf(account), "2.00").andExpect(status().isOk());

        mockMvc.perform(as(gateway.forUser(1L, "CUSTOMER", ada), get("/api/accounts/{id}/transactions", account)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].type").value("TRANSFER_IN"))
                .andExpect(jsonPath("$.content[0].transferId").doesNotExist());
    }

    @Test
    void transferRepeatedWithTheSameKeyIsAppliedOnce() throws Exception {
        long from = fundedAccount("10.00");
        long to = fundedAccount("0.01");
        String body = "{\"toAccountNumber\": \"" + numberOf(to) + "\", \"amount\": 3.00}";
        MockHttpServletRequestBuilder request = asStaff(post("/api/accounts/{id}/transfer", from))
                .header(IdempotencyFilter.KEY_HEADER, "transfer-key")
                .contentType(MediaType.APPLICATION_JSON).content(body);

        mockMvc.perform(request).andExpect(status().isOk());
        mockMvc.perform(request)
                .andExpect(status().isOk())
                .andExpect(header().string(IdempotencyFilter.REPLAYED_HEADER, "true"));

        assertThat(balance(from)).isEqualByComparingTo("7.00");
        assertThat(balance(to)).isEqualByComparingTo("3.01");
    }

    /** Opposite directions at once: a deadlock would show up here as a 500. */
    @Test
    void simultaneousOppositeTransfersNeverLoseMoneyOrDeadlock() throws Exception {
        long first = fundedAccount("1000.00");
        long second = fundedAccount("1000.00");
        String firstNumber = numberOf(first);
        String secondNumber = numberOf(second);
        Callable<Integer> forwards = () -> transfer(first, secondNumber, "1.00").andReturn().getResponse().getStatus();
        Callable<Integer> backwards = () -> transfer(second, firstNumber, "2.00").andReturn().getResponse().getStatus();
        List<Callable<Integer>> requests = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            requests.add(forwards);
            requests.add(backwards);
        }

        List<Integer> statuses = runSimultaneously(requests);

        assertThat(statuses).containsAnyOf(200).isSubsetOf(200, 409);
        long acceptedForwards = 0;
        long acceptedBackwards = 0;
        for (int i = 0; i < statuses.size(); i++) {
            if (statuses.get(i) == 200) {
                if (i % 2 == 0) {
                    acceptedForwards++;
                } else {
                    acceptedBackwards++;
                }
            }
        }
        assertThat(balance(first)).isEqualByComparingTo(
                BigDecimal.valueOf(1000 - acceptedForwards + 2 * acceptedBackwards));
        assertThat(balance(second)).isEqualByComparingTo(
                BigDecimal.valueOf(1000 + acceptedForwards - 2 * acceptedBackwards));
        assertThat(ledgerEntries(first)).isEqualTo(1 + acceptedForwards + acceptedBackwards);
        assertThat(ledgerEntries(second)).isEqualTo(1 + acceptedForwards + acceptedBackwards);
    }

    @Test
    void auditLogSaysWhoDidWhatToWhich() throws Exception {
        long account = createAccount(newCustomerId());
        String staffMember = gateway.forUser(77L, "STAFF", null);

        mockMvc.perform(as(staffMember, post("/api/accounts/{id}/deposit", account))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"amount\": 100.10}"))
                .andExpect(status().isOk());

        mockMvc.perform(asStaff(get("/api/accounts/audit").param("targetId", String.valueOf(account))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page.totalElements").value(2))
                .andExpect(jsonPath("$.content[0].action").value("MONEY_DEPOSITED"))
                .andExpect(jsonPath("$.content[0].actorUserId").value(77))
                .andExpect(jsonPath("$.content[0].actorRole").value("STAFF"))
                .andExpect(jsonPath("$.content[0].targetId").value(String.valueOf(account)))
                .andExpect(jsonPath("$.content[0].details.amount").value(100.10))
                .andExpect(jsonPath("$.content[0].occurredAt").isNotEmpty())
                .andExpect(jsonPath("$.content[1].action").value("ACCOUNT_OPENED"));
    }

    @Test
    void auditLogCanBeFilteredByWhoDidIt() throws Exception {
        long staffId = ThreadLocalRandom.current().nextLong(1000, Long.MAX_VALUE);
        long account = createAccount(newCustomerId());
        mockMvc.perform(as(gateway.forUser(staffId, "STAFF", null), post("/api/accounts/{id}/deposit", account))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"amount\": 1.00}"))
                .andExpect(status().isOk());

        mockMvc.perform(asStaff(get("/api/accounts/audit").param("actorUserId", String.valueOf(staffId))))
                .andExpect(jsonPath("$.page.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].action").value("MONEY_DEPOSITED"));
    }

    @Test
    void aTransferIsAuditedOnBothAccounts() throws Exception {
        long from = fundedAccount("10.00");
        long to = fundedAccount("10.00");

        transfer(from, numberOf(to), "1.00").andExpect(status().isOk());

        assertThat(auditActions(from)).first().isEqualTo("TRANSFER_SENT");
        assertThat(auditActions(to)).first().isEqualTo("TRANSFER_RECEIVED");
    }

    @Test
    void anActionThatFailedIsNotAudited() throws Exception {
        long account = fundedAccount("1.00");
        List<String> before = auditActions(account);

        move(account, "withdraw", "2.00").andExpect(status().isUnprocessableContent());

        assertThat(auditActions(account)).isEqualTo(before);
    }

    @Test
    void eventsSayWhoTheyWereDoneFor() throws Exception {
        long account = createAccount(newCustomerId());
        mockMvc.perform(as(gateway.forUser(78L, "STAFF", null), post("/api/accounts/{id}/deposit", account))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"amount\": 1.00}"))
                .andExpect(status().isOk());

        assertThat(jdbc.queryForObject(
                "select payload from outbox_events where aggregate_id = ? order by id desc limit 1", String.class,
                String.valueOf(account))).contains("\"actorUserId\":78", "\"actorRole\":\"STAFF\"");
    }

    @Test
    void customerCannotReadTheAuditLog() throws Exception {
        long ada = newCustomerId();
        createAccount(ada);

        mockMvc.perform(as(gateway.forUser(1L, "CUSTOMER", ada), get("/api/accounts/audit")))
                .andExpect(status().isForbidden());
    }

    @Test
    void auditLogEntriesCannotBeChangedOrRemoved() throws Exception {
        long account = createAccount(newCustomerId());
        String target = String.valueOf(account);

        assertThatThrownBy(() -> jdbc.update("update audit_log set actor_user_id = 1 where target_id = ?", target))
                .isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> jdbc.update("delete from audit_log where target_id = ?", target))
                .isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> jdbc.execute("truncate audit_log"))
                .isInstanceOf(DataAccessException.class);

        assertThat(auditActions(account)).containsExactly("ACCOUNT_OPENED");
    }

    @Test
    void databaseRejectsANegativeBalanceEvenWithoutTheApplication() throws Exception {
        long account = createAccount(newCustomerId());

        assertThatThrownBy(() -> jdbc.update("update accounts set balance = -1 where id = ?", account))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    // What the customer service used to get from a shared database.

    @Test
    void accountForAnUnknownCustomerIsRefused() throws Exception {
        long customer = newCustomerId();
        doThrow(new ResourceNotFoundException("Customer " + customer + " not found."))
                .when(customerService).requireExists(customer);

        postAccount(customer).andExpect(status().isNotFound());

        assertThat(accountsOf(customer)).isZero();
    }

    @Test
    void accountCannotBeOpenedWhileTheCustomerServiceIsDown() throws Exception {
        long customer = newCustomerId();
        doThrow(new ResourceAccessException("down", new IOException())).when(customerService).requireExists(customer);

        postAccount(customer).andExpect(status().isServiceUnavailable());

        assertThat(accountsOf(customer)).isZero();
    }

    @Test
    void customerWithAccountsCannotBeRetired() throws Exception {
        long customer = newCustomerId();
        createAccount(customer);

        retire(customer).andExpect(status().isConflict());

        // Refusing must not block them: they are still a customer.
        postAccount(customer).andExpect(status().isCreated());
    }

    @Test
    void retiredCustomerCannotGetAnAccount() throws Exception {
        long customer = newCustomerId();
        retire(customer).andExpect(status().isNoContent());
        retire(customer).andExpect(status().isNoContent()); // a delete that is retried

        postAccount(customer).andExpect(status().isNotFound());

        assertThat(accountsOf(customer)).isZero();
    }

    /** The race the foreign key used to win: whichever goes first, the other must lose. */
    @Test
    void openingAnAccountAndRetiringTheCustomerNeverBothSucceed() throws Exception {
        for (int round = 0; round < 30; round++) {
            long customer = newCustomerId();

            List<Integer> statuses = runSimultaneously(List.of(
                    () -> postAccount(customer).andReturn().getResponse().getStatus(),
                    () -> retire(customer).andReturn().getResponse().getStatus()));

            if (statuses.get(0) == 201) {
                assertThat(statuses.get(1)).isEqualTo(409);
                assertThat(accountsOf(customer)).isEqualTo(1);
            } else {
                assertThat(statuses).containsExactly(404, 204);
                assertThat(accountsOf(customer)).isZero();
            }
        }
    }

    // Access rules.

    @Test
    void staffCanFindAnAccountByItsNumber() throws Exception {
        long account = fundedAccount("12.50");

        mockMvc.perform(asStaff(get("/api/accounts/by-number/{number}", numberOf(account))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(account))
                .andExpect(jsonPath("$.balance").value(12.50));
        mockMvc.perform(asStaff(get("/api/accounts/by-number/{number}", "000000000000")))
                .andExpect(status().isNotFound());
        mockMvc.perform(asStaff(get("/api/accounts/by-number/{number}", "123")))
                .andExpect(status().isNotFound());
    }

    @Test
    void customerCannotLookUpAccountsByNumber() throws Exception {
        long ada = newCustomerId();
        long own = createAccount(ada);

        mockMvc.perform(as(gateway.forUser(1L, "CUSTOMER", ada), get("/api/accounts/by-number/{number}", numberOf(own))))
                .andExpect(status().isForbidden());
    }

    @Test
    void customerSeesOnlyTheirOwnAccounts() throws Exception {
        long ada = newCustomerId();
        long account = createAccount(ada);
        long other = createAccount(newCustomerId());
        String token = gateway.forUser(1L, "CUSTOMER", ada);

        mockMvc.perform(as(token, get("/api/accounts/{id}", account))).andExpect(status().isOk());
        mockMvc.perform(as(token, get("/api/accounts").param("customerId", String.valueOf(ada))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page.totalElements").value(1));

        mockMvc.perform(as(token, get("/api/accounts/{id}", other))).andExpect(status().isForbidden());
        mockMvc.perform(as(token, get("/api/accounts/{id}/transactions", other))).andExpect(status().isForbidden());
        mockMvc.perform(as(token, get("/api/accounts"))).andExpect(status().isForbidden());
        mockMvc.perform(as(token, get("/api/accounts/{id}", Long.MAX_VALUE))).andExpect(status().isForbidden());
    }

    @Test
    void customerCannotMoveMoney() throws Exception {
        long ada = newCustomerId();
        long account = createAccount(ada);

        mockMvc.perform(as(gateway.forUser(1L, "CUSTOMER", ada), post("/api/accounts/{id}/deposit", account))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"amount\": 1.00}"))
                .andExpect(status().isForbidden());

        assertThat(balance(account)).isEqualByComparingTo("0");
    }

    @Test
    void nothingWorksWithoutAValidToken() throws Exception {
        mockMvc.perform(get("/api/accounts/1")).andExpect(status().isUnauthorized());
        mockMvc.perform(as("not-a-token", get("/api/accounts/1"))).andExpect(status().isUnauthorized());

        // Its own key pair, but claiming to be the gateway.
        String forged = new InternalTokens("gateway", Map.of()).forUser(1L, "STAFF", null);
        mockMvc.perform(as(forged, get("/api/accounts"))).andExpect(status().isUnauthorized());
    }

    @Test
    void thisServiceCannotIssueATokenForAPersonEvenToItself() throws Exception {
        // What someone who broke into this service could make: only the gateway may vouch for a person.
        mockMvc.perform(as(tokens.forUser(1L, "STAFF", null), get("/api/accounts")))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(as(gateway.forUser(1L, "STAFF", null), get("/api/accounts")))
                .andExpect(status().isOk());
    }

    @Test
    void onlyOtherServicesMayUseInternalEndpoints() throws Exception {
        long customer = newCustomerId();

        mockMvc.perform(put("/internal/retired-customers/{id}", customer)).andExpect(status().isUnauthorized());
        mockMvc.perform(asStaff(put("/internal/retired-customers/{id}", customer))).andExpect(status().isForbidden());

        postAccount(customer).andExpect(status().isCreated());
    }

    @Test
    void depositRepeatedWithTheSameKeyIsAppliedOnce() throws Exception {
        long account = createAccount(newCustomerId());

        String first = moveWithKey(account, "deposit", "10.00", "key-1")
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist(IdempotencyFilter.REPLAYED_HEADER))
                .andReturn().getResponse().getContentAsString();
        String repeat = moveWithKey(account, "deposit", "10.00", "key-1")
                .andExpect(status().isOk())
                .andExpect(header().string(IdempotencyFilter.REPLAYED_HEADER, "true"))
                .andExpect(header().string(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE))
                .andReturn().getResponse().getContentAsString();

        assertThat(repeat).isEqualTo(first);
        assertThat(balance(account)).isEqualByComparingTo("10.00");
        assertThat(ledgerEntries(account)).isEqualTo(1);
    }

    /** The case keys are for: the answer was lost, so the client sends it again while it may still run. */
    @Test
    void simultaneousRepeatsWithTheSameKeyAreAppliedOnce() throws Exception {
        long account = createAccount(newCustomerId());
        Callable<Integer> deposit = () ->
                moveWithKey(account, "deposit", "1.00", "same-key").andReturn().getResponse().getStatus();

        List<Integer> statuses = runSimultaneously(Collections.nCopies(8, deposit));

        assertThat(statuses).containsOnly(200);
        assertThat(balance(account)).isEqualByComparingTo("1.00");
        assertThat(ledgerEntries(account)).isEqualTo(1);
    }

    @Test
    void keyReusedForADifferentRequestIsRefused() throws Exception {
        long account = createAccount(newCustomerId());
        moveWithKey(account, "deposit", "10.00", "key-2").andExpect(status().isOk());

        moveWithKey(account, "deposit", "99.00", "key-2").andExpect(status().isUnprocessableContent());
        moveWithKey(account, "withdraw", "10.00", "key-2").andExpect(status().isUnprocessableContent());

        assertThat(balance(account)).isEqualByComparingTo("10.00");
    }

    /** A failure changed nothing, so it is not remembered: the same request can work later. */
    @Test
    void failedRequestCanBeRetriedWithTheSameKey() throws Exception {
        long account = createAccount(newCustomerId());
        moveWithKey(account, "withdraw", "5.00", "key-3").andExpect(status().isUnprocessableContent());

        move(account, "deposit", "8.00").andExpect(status().isOk());
        moveWithKey(account, "withdraw", "5.00", "key-3")
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist(IdempotencyFilter.REPLAYED_HEADER));

        assertThat(balance(account)).isEqualByComparingTo("3.00");
    }

    @Test
    void openingAnAccountRepeatedWithTheSameKeyOpensOne() throws Exception {
        long customer = newCustomerId();
        String location = postAccountWithKey(customer, "open-1").andExpect(status().isCreated())
                .andReturn().getResponse().getHeader(HttpHeaders.LOCATION);

        postAccountWithKey(customer, "open-1")
                .andExpect(status().isCreated())
                .andExpect(header().string(HttpHeaders.LOCATION, location))
                .andExpect(header().string(IdempotencyFilter.REPLAYED_HEADER, "true"));

        assertThat(accountsOf(customer)).isEqualTo(1);
    }

    /** Keys belong to the caller, so another person's request is never answered with someone else's. */
    @Test
    void theSameKeyFromAnotherCallerIsANewRequest() throws Exception {
        long account = createAccount(newCustomerId());
        moveWithKey(account, "deposit", "1.00", "shared").andExpect(status().isOk());

        mockMvc.perform(as(gateway.forUser(1L, "STAFF", null), post("/api/accounts/" + account + "/deposit"))
                        .header(IdempotencyFilter.KEY_HEADER, "shared")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\": 1.00}"))
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist(IdempotencyFilter.REPLAYED_HEADER));

        assertThat(balance(account)).isEqualByComparingTo("2.00");
    }

    @Test
    void malformedKeyIsRefused() throws Exception {
        long account = createAccount(newCustomerId());

        moveWithKey(account, "deposit", "1.00", "has spaces").andExpect(status().isBadRequest());
        moveWithKey(account, "deposit", "1.00", "x".repeat(101)).andExpect(status().isBadRequest());

        assertThat(balance(account)).isEqualByComparingTo("0");
    }

    @Test
    void expiredKeysAreRemoved() throws Exception {
        long account = createAccount(newCustomerId());
        moveWithKey(account, "deposit", "1.00", "old-key").andExpect(status().isOk());
        jdbc.update("update idempotency_keys set created_at = now() - interval '25 hours' where idem_key = 'old-key'");

        idempotency.removeExpiredKeys();

        assertThat(jdbc.queryForObject("select count(*) from idempotency_keys where idem_key = 'old-key'", Long.class))
                .isZero();
    }

    @Test
    void healthIsPublicForContainerChecksButOtherEndpointsAreNot() throws Exception {
        mockMvc.perform(get("/actuator/health")).andExpect(status().isOk());
        mockMvc.perform(get("/actuator/env")).andExpect(status().isUnauthorized());
    }

    private static long newCustomerId() {
        return ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE);
    }

    private MockHttpServletRequestBuilder asStaff(MockHttpServletRequestBuilder request) {
        return as(gateway.forUser(0L, "STAFF", null), request);
    }

    private static MockHttpServletRequestBuilder as(String token, MockHttpServletRequestBuilder request) {
        return request.header(HttpHeaders.AUTHORIZATION, "Bearer " + token);
    }

    private long createAccount(long customerId) throws Exception {
        Number id = JsonPath.read(postAccount(customerId).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString(), "$.id");
        return id.longValue();
    }

    private ResultActions postAccount(long customerId) throws Exception {
        return mockMvc.perform(asStaff(post("/api/accounts"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"customerId\": " + customerId + ", \"type\": \"CHECKING\"}"));
    }

    private ResultActions retire(long customerId) throws Exception {
        return mockMvc.perform(as(tokens.forThisService(), put("/internal/retired-customers/{id}", customerId)));
    }

    private ResultActions move(long accountId, String operation, String amount) throws Exception {
        return mockMvc.perform(asStaff(post("/api/accounts/" + accountId + "/" + operation))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount\": " + amount + "}"));
    }

    private ResultActions moveWithKey(long accountId, String operation, String amount, String key) throws Exception {
        return mockMvc.perform(asStaff(post("/api/accounts/" + accountId + "/" + operation))
                .header(IdempotencyFilter.KEY_HEADER, key)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount\": " + amount + "}"));
    }

    private ResultActions postAccountWithKey(long customerId, String key) throws Exception {
        return mockMvc.perform(asStaff(post("/api/accounts"))
                .header(IdempotencyFilter.KEY_HEADER, key)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"customerId\": " + customerId + ", \"type\": \"CHECKING\"}"));
    }

    /** Newest first. */
    private List<String> auditActions(long accountId) {
        return jdbc.queryForList("select action from audit_log where target_id = ? order by id desc", String.class,
                String.valueOf(accountId));
    }

    private void searchTotal(long accountId, Map<String, List<String>> params, int expected) throws Exception {
        var request = asStaff(get("/api/accounts/{id}/transactions", accountId));
        params.forEach((name, values) -> request.param(name, values.toArray(String[]::new)));
        mockMvc.perform(request)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page.totalElements").value(expected))
                .andExpect(jsonPath("$.content.length()").value(expected));
    }

    private long fundedAccount(String amount) throws Exception {
        long account = createAccount(newCustomerId());
        move(account, "deposit", amount).andExpect(status().isOk());
        return account;
    }

    private String numberOf(long accountId) {
        return jdbc.queryForObject("select account_number from accounts where id = ?", String.class, accountId);
    }

    private ResultActions customerTransfer(long customerId, long fromId, String toNumber, String amount)
            throws Exception {
        return mockMvc.perform(as(gateway.forUser(1L, "CUSTOMER", customerId), post("/api/accounts/{id}/transfer", fromId))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"toAccountNumber\": \"" + toNumber + "\", \"amount\": " + amount + "}"));
    }

    private ResultActions transfer(long fromId, String toNumber, String amount) throws Exception {
        return mockMvc.perform(asStaff(post("/api/accounts/{id}/transfer", fromId))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"toAccountNumber\": \"" + toNumber + "\", \"amount\": " + amount + "}"));
    }

    private Callable<Integer> deposit(long account) {
        return () -> move(account, "deposit", "1.00").andReturn().getResponse().getStatus();
    }

    private BigDecimal balance(long accountId) {
        return jdbc.queryForObject("select balance from accounts where id = ?", BigDecimal.class, accountId);
    }

    private long ledgerEntries(long accountId) {
        return jdbc.queryForObject(
                "select count(*) from account_transactions where account_id = ?", Long.class, accountId);
    }

    private long accountsOf(long customerId) {
        return jdbc.queryForObject("select count(*) from accounts where customer_id = ?", Long.class, customerId);
    }

    /** Releases all requests at once, so that they really do overlap. Statuses are in request order. */
    private static List<Integer> runSimultaneously(List<Callable<Integer>> requests) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(requests.size())) {
            List<Future<Integer>> results = new ArrayList<>();
            for (Callable<Integer> request : requests) {
                results.add(pool.submit(() -> {
                    start.await();
                    return request.call();
                }));
            }
            start.countDown();
            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> result : results) {
                statuses.add(result.get(60, TimeUnit.SECONDS));
            }
            return statuses;
        }
    }
}
