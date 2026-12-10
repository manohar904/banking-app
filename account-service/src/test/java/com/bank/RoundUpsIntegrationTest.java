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

/** Round-ups, against real PostgreSQL and the real security rules. Requires Docker. */
@SpringBootTest(properties = "bank.kafka.enabled=false")
@AutoConfigureMockMvc
@Testcontainers
class RoundUpsIntegrationTest {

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
    void eachPaymentOutIsRoundedUpAndTheChangeGoesToSavings() throws Exception {
        long customer = newCustomerId();
        long checking = createAccount(customer, "CHECKING");
        long savings = createAccount(customer, "SAVINGS");
        long other = createAccount(newCustomerId(), "CHECKING");
        deposit(checking, "500.00");

        mockMvc.perform(asCustomer(customer, get("/api/accounts/{id}/round-up", checking)))
                .andExpect(status().isNoContent());
        mockMvc.perform(setRoundUp(customer, checking, savings, "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.roundTo").value(1.00))
                .andExpect(jsonPath("$.savingsAccountNumber").value(numberOf(savings)))
                .andExpect(jsonPath("$.savedInTotal").value(0.00));

        withdraw(checking, "12.35");
        assertThat(balance(checking)).isEqualByComparingTo("487.00");
        assertThat(balance(savings)).isEqualByComparingTo("0.65");

        // A transfer to someone else is rounded up too, but does not use up more of the daily limit.
        transfer(customer, checking, numberOf(other), "10.50");
        assertThat(balance(checking)).isEqualByComparingTo("476.00");
        assertThat(balance(savings)).isEqualByComparingTo("1.15");
        mockMvc.perform(asCustomer(customer, get("/api/accounts/{id}/transfer-allowance", checking)))
                .andExpect(jsonPath("$.sentToday").value(10.50));

        // Whole amounts and money going into the savings account itself are left alone.
        withdraw(checking, "6.00");
        transfer(customer, checking, numberOf(savings), "20.25");
        assertThat(balance(checking)).isEqualByComparingTo("449.75");
        assertThat(balance(savings)).isEqualByComparingTo("21.40");

        mockMvc.perform(asCustomer(customer, get("/api/accounts/{id}/transactions", checking)))
                .andExpect(jsonPath("$.content[2].type").value("ROUND_UP_OUT"))
                .andExpect(jsonPath("$.content[2].amount").value(0.50))
                .andExpect(jsonPath("$.content[2].category").value("SAVINGS"))
                .andExpect(jsonPath("$.content[2].counterpartyAccountNumber").value(numberOf(savings)));
        mockMvc.perform(asCustomer(customer, get("/api/accounts/{id}/transactions?direction=IN", savings)))
                .andExpect(jsonPath("$.page.totalElements").value(3))
                .andExpect(jsonPath("$.content[1].type").value("ROUND_UP_IN"));
        mockMvc.perform(asCustomer(customer, get("/api/accounts/{id}/round-up", checking)))
                .andExpect(jsonPath("$.savedThisMonth").value(1.15))
                .andExpect(jsonPath("$.savedInTotal").value(1.15));

        // Statements count it as money out; spending alerts do not count it as spending.
        mockMvc.perform(asCustomer(customer, put("/api/accounts/{id}/spending-alert", checking))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"amount\": 1000}"))
                .andExpect(jsonPath("$.spentThisMonth").value(49.10));
        mockMvc.perform(asCustomer(customer, get("/api/accounts/{id}/summary?months=1", checking)))
                .andExpect(jsonPath("$[0].moneyOut").value(50.25));

        // Changing it to 10 and then turning it off.
        mockMvc.perform(setRoundUp(customer, checking, savings, "10")).andExpect(status().isOk());
        withdraw(checking, "1.75");
        assertThat(balance(checking)).isEqualByComparingTo("439.75"); // 1.75 rounded up to 10.00 moves 8.25
        mockMvc.perform(asCustomer(customer, delete("/api/accounts/{id}/round-up", checking)))
                .andExpect(status().isNoContent());
        withdraw(checking, "0.30");
        assertThat(balance(checking)).isEqualByComparingTo("439.45");
        assertThat(jdbc.queryForObject("select count(*) from outbox_events where aggregate_id = ? and payload like ?",
                Integer.class, String.valueOf(checking), "%\"ROUND_UP_SAVED\"%")).isEqualTo(3);
    }

    @Test
    void aRoundUpThatWouldOverdrawIsSkippedAndThePaymentStillGoesThrough() throws Exception {
        long customer = newCustomerId();
        long checking = createAccount(customer, "CHECKING");
        long savings = createAccount(customer, "SAVINGS");
        deposit(checking, "8.00");
        mockMvc.perform(setRoundUp(customer, checking, savings, "5")).andExpect(status().isOk());

        withdraw(checking, "6.00"); // rounding up to 10.00 would need 4.00 more, and 2.00 is left

        assertThat(balance(checking)).isEqualByComparingTo("2.00");
        assertThat(balance(savings)).isEqualByComparingTo("0.00");
    }

    @Test
    void roundUpsGoFromACheckingAccountToTheSameCustomersSavingsAccount() throws Exception {
        long customer = newCustomerId();
        long checking = createAccount(customer, "CHECKING");
        long secondChecking = createAccount(customer, "CHECKING");
        long savings = createAccount(customer, "SAVINGS");
        long strangersSavings = createAccount(newCustomerId(), "SAVINGS");

        mockMvc.perform(setRoundUp(customer, checking, secondChecking, "1")).andExpect(status().isBadRequest());
        mockMvc.perform(setRoundUp(customer, savings, checking, "1")).andExpect(status().isBadRequest());
        mockMvc.perform(setRoundUp(customer, checking, strangersSavings, "1")).andExpect(status().isNotFound());
        mockMvc.perform(setRoundUp(customer, checking, savings, "3")).andExpect(status().isBadRequest());
        mockMvc.perform(setRoundUp(customer, checking, savings, "1.5")).andExpect(status().isBadRequest());
        mockMvc.perform(asCustomer(customer, put("/api/accounts/{id}/round-up", checking))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"roundTo\": 1}"))
                .andExpect(status().isBadRequest());

        long stranger = newCustomerId();
        mockMvc.perform(setRoundUp(stranger, checking, savings, "1")).andExpect(status().isForbidden());
        mockMvc.perform(asCustomer(stranger, get("/api/accounts/{id}/round-up", checking)))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/accounts/{id}/round-up", checking)).andExpect(status().isUnauthorized());

        mockMvc.perform(asStaff(put("/api/accounts/{id}/round-up", checking)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"savingsAccountId\": " + savings + ", \"roundTo\": 5}"))
                .andExpect(status().isOk());
        mockMvc.perform(asCustomer(customer, get("/api/accounts/{id}/round-up", checking)))
                .andExpect(jsonPath("$.roundTo").value(5.00));
    }

    private MockHttpServletRequestBuilder setRoundUp(long customer, long account, long savings, String roundTo) {
        return asCustomer(customer, put("/api/accounts/{id}/round-up", account))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"savingsAccountId\": " + savings + ", \"roundTo\": " + roundTo + "}");
    }

    private java.math.BigDecimal balance(long account) {
        return jdbc.queryForObject("select balance from accounts where id = ?", java.math.BigDecimal.class, account);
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
