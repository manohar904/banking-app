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

/** Spending categories, against real PostgreSQL and the real security rules. Requires Docker. */
@SpringBootTest(properties = "bank.kafka.enabled=false")
@AutoConfigureMockMvc
@Testcontainers
class TransactionCategoriesIntegrationTest {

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
    void paymentsOutGetACategoryFromTheirTypeUntilTheCustomerPicksOne() throws Exception {
        long customer = newCustomerId();
        long checking = createAccount(customer, "CHECKING");
        long savings = createAccount(customer, "SAVINGS");
        long other = createAccount(newCustomerId(), "CHECKING");
        deposit(checking, "500.00");
        mockMvc.perform(asStaff(post("/api/accounts/{id}/withdraw", checking)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount\": 20.00}")).andExpect(status().isOk());
        transfer(customer, checking, numberOf(savings), "100.00");
        transfer(customer, checking, numberOf(other), "42.50");
        transfer(customer, checking, numberOf(other), "7.50");

        String list = mockMvc.perform(asCustomer(customer, get("/api/accounts/{id}/transactions", checking)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].category").value("UNSORTED"))
                .andExpect(jsonPath("$.content[1].category").value("UNSORTED"))
                .andExpect(jsonPath("$.content[2].category").value("SAVINGS"))
                .andExpect(jsonPath("$.content[3].category").value("CASH"))
                .andExpect(jsonPath("$.content[4].category").doesNotExist()) // money in has none
                .andReturn().getResponse().getContentAsString();
        long groceries = ((Number) JsonPath.read(list, "$.content[1].id")).longValue();
        long deposit = ((Number) JsonPath.read(list, "$.content[4].id")).longValue();

        mockMvc.perform(setCategory(customer, checking, groceries, "GROCERIES"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.category").value("GROCERIES"))
                .andExpect(jsonPath("$.chosen").value(true));
        // Changing it again keeps one row.
        mockMvc.perform(setCategory(customer, checking, groceries, "EATING_OUT")).andExpect(status().isOk());
        mockMvc.perform(setCategory(customer, checking, groceries, "GROCERIES")).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("select count(*) from transaction_categories where transaction_id = ?",
                Integer.class, groceries)).isEqualTo(1);

        // Searches show them too.
        mockMvc.perform(asCustomer(customer, get("/api/accounts/{id}/transactions?direction=OUT&minAmount=40", checking)))
                .andExpect(jsonPath("$.content[0].id").value(groceries))
                .andExpect(jsonPath("$.content[0].category").value("GROCERIES"));

        mockMvc.perform(asCustomer(customer, get("/api/accounts/{id}/categories", checking)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(170.00))
                .andExpect(jsonPath("$.categories[0].category").value("SAVINGS"))
                .andExpect(jsonPath("$.categories[0].amount").value(100.00))
                .andExpect(jsonPath("$.categories[1].category").value("GROCERIES"))
                .andExpect(jsonPath("$.categories[1].amount").value(42.50))
                .andExpect(jsonPath("$.categories[1].payments").value(1))
                .andExpect(jsonPath("$.categories[2].category").value("CASH"))
                .andExpect(jsonPath("$.categories[3].category").value("UNSORTED"))
                .andExpect(jsonPath("$.categories[3].amount").value(7.50));

        mockMvc.perform(asCustomer(customer, delete("/api/accounts/{id}/transactions/{t}/category", checking, groceries)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.category").value("UNSORTED"))
                .andExpect(jsonPath("$.chosen").value(false));

        // Only money out, only real categories.
        mockMvc.perform(setCategory(customer, checking, deposit, "GROCERIES")).andExpect(status().isBadRequest());
        mockMvc.perform(setCategory(customer, checking, groceries, "UNSORTED")).andExpect(status().isBadRequest());
        mockMvc.perform(setCategory(customer, checking, groceries, "LUXURY")).andExpect(status().isBadRequest());
        // An entry of another account, even the customer's own, is not found through this one.
        mockMvc.perform(setCategory(customer, savings, groceries, "GROCERIES")).andExpect(status().isNotFound());
    }

    @Test
    void onlyTheOwnerAndStaffSeeOrChangeThem() throws Exception {
        long customer = newCustomerId();
        long checking = createAccount(customer, "CHECKING");
        deposit(checking, "50.00");
        mockMvc.perform(asStaff(post("/api/accounts/{id}/withdraw", checking)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount\": 5.00}")).andExpect(status().isOk());
        long withdrawal = jdbc.queryForObject("select max(id) from account_transactions where account_id = ?",
                Long.class, checking);

        long stranger = newCustomerId();
        mockMvc.perform(setCategory(stranger, checking, withdrawal, "BILLS")).andExpect(status().isForbidden());
        mockMvc.perform(asCustomer(stranger, get("/api/accounts/{id}/categories", checking)))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/accounts/{id}/categories", checking)).andExpect(status().isUnauthorized());

        mockMvc.perform(asStaff(put("/api/accounts/{id}/transactions/{t}/category", checking, withdrawal))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"category\": \"BILLS\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(asCustomer(customer, get("/api/accounts/{id}/categories", checking)))
                .andExpect(jsonPath("$.categories[0].category").value("BILLS"));
        // Months before the account was opened have nothing; months still to come are refused.
        String lastMonth = java.time.YearMonth.now().minusMonths(1).toString();
        mockMvc.perform(asCustomer(customer, get("/api/accounts/{id}/categories?month={m}", checking, lastMonth)))
                .andExpect(jsonPath("$.total").value(0))
                .andExpect(jsonPath("$.categories").isEmpty());
        String later = java.time.YearMonth.now().plusMonths(2).toString();
        mockMvc.perform(asCustomer(customer, get("/api/accounts/{id}/categories?month={m}", checking, later)))
                .andExpect(status().isBadRequest());
    }

    private MockHttpServletRequestBuilder setCategory(long customer, long account, long transaction, String category) {
        return asCustomer(customer, put("/api/accounts/{id}/transactions/{t}/category", account, transaction))
                .contentType(MediaType.APPLICATION_JSON).content("{\"category\": \"" + category + "\"}");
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
