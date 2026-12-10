package com.bank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bank.account.CustomerServiceClient;
import com.bank.common.security.TestGateway;
import com.jayway.jsonpath.JsonPath;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Category budgets, against real PostgreSQL and the real security rules. Requires Docker. */
@SpringBootTest(properties = "bank.kafka.enabled=false")
@AutoConfigureMockMvc
@Testcontainers
class CategoryBudgetsIntegrationTest {

    /** Same image as compose.yaml. */
    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18-alpine");

    static TestGateway gateway = TestGateway.start();

    @DynamicPropertySource
    static void trustTheTestGateway(DynamicPropertyRegistry registry) {
        gateway.register(registry);
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @MockitoBean
    private CustomerServiceClient customerService;


    @Test
    void theCustomerIsToldOnceAt80PercentAndOnceWhenABudgetIsPassed() throws Exception {
        long customer = newCustomerId();
        long checking = createAccount(customer, "CHECKING");
        deposit(checking, "1000.00");

        mockMvc.perform(setBudget(customer, checking, "CASH", "100"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.spent").value(0.00))
                .andExpect(jsonPath("$.remaining").value(100.00));

        withdraw(checking, "79.99");
        assertThat(budgetEvents(checking)).isEmpty();
        withdraw(checking, "0.01"); // 80.00 of 100.00
        assertThat(budgetEvents(checking)).containsExactly("BUDGET_NEARLY_USED");
        withdraw(checking, "10.00");
        assertThat(budgetEvents(checking)).containsExactly("BUDGET_NEARLY_USED");
        withdraw(checking, "10.01"); // 100.01: passed
        withdraw(checking, "5.00");
        assertThat(budgetEvents(checking)).containsExactly("BUDGET_NEARLY_USED", "BUDGET_PASSED");
        String passed = jdbc.queryForObject("select payload from outbox_events where aggregate_id = ? and payload like ?",
                String.class, String.valueOf(checking), "%BUDGET_PASSED%");
        assertThat(passed).contains("\"category\":\"CASH\"").contains("\"amount\":100.01").contains("\"budget\":100.00")
                .contains("\"customerId\":" + customer);

        mockMvc.perform(asCustomer(customer, get("/api/accounts/{id}/budgets", checking)))
                .andExpect(jsonPath("$[0].category").value("CASH"))
                .andExpect(jsonPath("$[0].spent").value(105.01))
                .andExpect(jsonPath("$[0].remaining").value(0.00))
                .andExpect(jsonPath("$[0].percent").value(100))
                .andExpect(jsonPath("$[0].over").value(true));

        // A new amount can be told about again: 105.01 of 130.00 is 80%.
        mockMvc.perform(setBudget(customer, checking, "CASH", "130")).andExpect(jsonPath("$.percent").value(80));
        assertThat(budgetEvents(checking)).containsExactly("BUDGET_NEARLY_USED", "BUDGET_PASSED", "BUDGET_NEARLY_USED");
    }

    @Test
    void movingAPaymentIntoACategoryCountsTowardsItsBudget() throws Exception {
        long customer = newCustomerId();
        long checking = createAccount(customer, "CHECKING");
        long other = createAccount(newCustomerId(), "CHECKING");
        deposit(checking, "500.00");
        mockMvc.perform(setBudget(customer, checking, "GROCERIES", "50")).andExpect(status().isOk());

        transfer(customer, checking, numberOf(other), "60.00");
        assertThat(budgetEvents(checking)).isEmpty(); // not sorted yet
        long payment = jdbc.queryForObject("select max(id) from account_transactions where account_id = ?",
                Long.class, checking);
        mockMvc.perform(asCustomer(customer, put("/api/accounts/{id}/transactions/{t}/category", checking, payment))
                .contentType(MediaType.APPLICATION_JSON).content("{\"category\": \"GROCERIES\"}"))
                .andExpect(status().isOk());

        assertThat(budgetEvents(checking)).containsExactly("BUDGET_PASSED");
    }

    @Test
    void budgetsNeedARealCategoryAPositiveAmountAndTheAccountsOwner() throws Exception {
        long customer = newCustomerId();
        long checking = createAccount(customer, "CHECKING");

        mockMvc.perform(setBudget(customer, checking, "UNSORTED", "10")).andExpect(status().isBadRequest());
        mockMvc.perform(setBudget(customer, checking, "LUXURY", "10")).andExpect(status().isBadRequest());
        mockMvc.perform(setBudget(customer, checking, "BILLS", "0")).andExpect(status().isBadRequest());
        mockMvc.perform(setBudget(customer, checking, "BILLS", "1.005")).andExpect(status().isBadRequest());
        long stranger = newCustomerId();
        mockMvc.perform(setBudget(stranger, checking, "BILLS", "10")).andExpect(status().isForbidden());
        mockMvc.perform(asCustomer(stranger, get("/api/accounts/{id}/budgets", checking))).andExpect(status().isForbidden());

        mockMvc.perform(setBudget(customer, checking, "TRAVEL", "300")).andExpect(status().isOk());
        mockMvc.perform(setBudget(customer, checking, "BILLS", "200")).andExpect(status().isOk());
        mockMvc.perform(asCustomer(customer, get("/api/accounts/{id}/budgets", checking)))
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].category").value("BILLS"))
                .andExpect(jsonPath("$[1].category").value("TRAVEL"));
        mockMvc.perform(asCustomer(customer, delete("/api/accounts/{id}/budgets/TRAVEL", checking)))
                .andExpect(status().isNoContent());
        mockMvc.perform(asCustomer(customer, delete("/api/accounts/{id}/budgets/TRAVEL", checking)))
                .andExpect(status().isNoContent());
        mockMvc.perform(asCustomer(customer, get("/api/accounts/{id}/budgets", checking)))
                .andExpect(jsonPath("$.length()").value(1));
    }

    private java.util.List<String> budgetEvents(long account) {
        return jdbc.queryForList("select case when payload like '%BUDGET_PASSED%' then 'BUDGET_PASSED' "
                + "else 'BUDGET_NEARLY_USED' end from outbox_events where aggregate_id = ? "
                + "and (payload like '%BUDGET_PASSED%' or payload like '%BUDGET_NEARLY_USED%') order by id",
                String.class, String.valueOf(account));
    }

    private MockHttpServletRequestBuilder setBudget(long customer, long account, String category, String amount) {
        return asCustomer(customer, put("/api/accounts/{id}/budgets/{c}", account, category))
                .contentType(MediaType.APPLICATION_JSON).content("{\"amount\": " + amount + "}");
    }

    private void withdraw(long account, String amount) throws Exception {
        mockMvc.perform(asStaff(post("/api/accounts/{id}/withdraw", account)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount\": " + amount + "}")).andExpect(status().isOk());
    }
    private void transfer(long customer, long from, String to, String amount) throws Exception {
        mockMvc.perform(asCustomer(customer, post("/api/accounts/{id}/transfer", from))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"toAccountNumber\": \"" + to + "\", \"amount\": " + amount + "}")).andExpect(status().isOk());
    }

    private String numberOf(long account) {
        return jdbc.queryForObject("select account_number from accounts where id = ?", String.class, account);
    }

    private void deposit(long account, String amount) throws Exception {
        mockMvc.perform(asStaff(post("/api/accounts/{id}/deposit", account)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount\": " + amount + "}")).andExpect(status().isOk());
    }

    private long createAccount(long customer, String type) throws Exception {
        String json = mockMvc.perform(asStaff(post("/api/accounts")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"customerId\": " + customer + ", \"type\": \"" + type + "\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return ((Number) JsonPath.read(json, "$.id")).longValue();
    }

    private static long newCustomerId() {
        return ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE);
    }

    private MockHttpServletRequestBuilder asStaff(MockHttpServletRequestBuilder request) {
        return as(gateway.forUser(1L, "STAFF", null), request);
    }

    private MockHttpServletRequestBuilder asCustomer(long customerId, MockHttpServletRequestBuilder request) {
        return as(gateway.forUser(2L, "CUSTOMER", customerId), request);
    }

    private static MockHttpServletRequestBuilder as(String token, MockHttpServletRequestBuilder request) {
        return request.header(HttpHeaders.AUTHORIZATION, "Bearer " + token);
    }
}
