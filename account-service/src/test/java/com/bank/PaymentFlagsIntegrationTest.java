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

/** Suspicious activity flags, against real PostgreSQL and the real security rules. Requires Docker. */
@SpringBootTest(properties = {"bank.kafka.enabled=false", "bank.transfers.customer-daily-limit=10000.00",
        "bank.payment-flags.large-amount=500.00", "bank.payment-flags.times-usual=5",
        "bank.payment-flags.relative-minimum=100.00", "bank.payment-flags.new-payee-amount=300.00",
        "bank.payment-flags.rapid-count=5", "bank.payment-flags.rapid-minutes=10"})
@AutoConfigureMockMvc
@Testcontainers
class PaymentFlagsIntegrationTest {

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
    void ordinaryTransfersAreNotFlagged() throws Exception {
        long customer = newCustomerId();
        long checking = createAccount(customer, "CHECKING");
        long savings = createAccount(customer, "SAVINGS");
        long friend = createAccount(newCustomerId(), "CHECKING");
        deposit(checking, "5000.00");

        transfer(customer, checking, numberOf(friend), "100.00");  // new payee, but small
        transfer(customer, checking, numberOf(friend), "400.00");  // paid before, under the large amount
        transfer(customer, checking, numberOf(savings), "2000.00"); // the customer's own account

        assertThat(flagsOf(customer)).isZero();
        // Staff transfers are never checked.
        mockMvc.perform(asStaff(post("/api/accounts/{id}/transfer", checking)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"toAccountNumber\": \"" + numberOf(friend) + "\", \"amount\": 1500}")).andExpect(status().isOk());
        assertThat(flagsOf(customer)).isZero();
    }

    @Test
    void aLargeFirstPaymentIsFlaggedAndTheCustomerIsTold() throws Exception {
        long customer = newCustomerId();
        long checking = createAccount(customer, "CHECKING");
        long stranger = createAccount(newCustomerId(), "CHECKING");
        deposit(checking, "5000.00");

        transfer(customer, checking, numberOf(stranger), "600.00");

        mockMvc.perform(asStaff(get("/api/payment-flags?customerId={c}", customer)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(1))
                .andExpect(jsonPath("$.content[0].amount").value(600.00))
                .andExpect(jsonPath("$.content[0].reasons[0]").value("LARGE_AMOUNT"))
                .andExpect(jsonPath("$.content[0].reasons[1]").value("NEW_PAYEE"))
                .andExpect(jsonPath("$.content[0].status").value("OPEN"))
                .andExpect(jsonPath("$.content[0].toAccountNumber").value(numberOf(stranger)))
                .andExpect(jsonPath("$.content[0].accountNumber").value(numberOf(checking)));
        String told = jdbc.queryForObject("select payload from outbox_events where payload like ? and payload like ?",
                String.class, "%PAYMENT_FLAGGED%", "%\"customerId\":" + customer + "%");
        assertThat(told).contains("\"amount\":600.00").contains("\"accountEnding\"");
    }

    @Test
    void manyTimesTheCustomersUsualTransferIsFlagged() throws Exception {
        long customer = newCustomerId();
        long checking = createAccount(customer, "CHECKING");
        long landlord = createAccount(newCustomerId(), "CHECKING");
        deposit(checking, "5000.00");
        for (int i = 0; i < 3; i++) {
            transfer(customer, checking, numberOf(landlord), "30.00");
        }
        assertThat(flagsOf(customer)).isZero();

        // 5 x the average of 30.00. (Just under it is in LargeAmountRuleTest: a fifth transfer here would
        // also be "rapid".)
        transfer(customer, checking, numberOf(landlord), "150.00");

        mockMvc.perform(asStaff(get("/api/payment-flags?customerId={c}", customer)))
                .andExpect(jsonPath("$.content.length()").value(1))
                .andExpect(jsonPath("$.content[0].reasons.length()").value(1))
                .andExpect(jsonPath("$.content[0].reasons[0]").value("LARGE_AMOUNT"));
    }

    @Test
    void manyTransfersInAFewMinutesAreFlaggedOncePerBurst() throws Exception {
        long customer = newCustomerId();
        long checking = createAccount(customer, "CHECKING");
        long shop = createAccount(newCustomerId(), "CHECKING");
        deposit(checking, "100.00");
        for (int i = 0; i < 4; i++) {
            transfer(customer, checking, numberOf(shop), "1.00");
        }
        assertThat(flagsOf(customer)).isZero();
        transfer(customer, checking, numberOf(shop), "1.00");
        transfer(customer, checking, numberOf(shop), "1.00");

        mockMvc.perform(asStaff(get("/api/payment-flags?customerId={c}", customer)))
                .andExpect(jsonPath("$.content.length()").value(1))
                .andExpect(jsonPath("$.content[0].reasons[0]").value("RAPID"));
    }

    @Test
    void staffReviewEachFlagOnceAndOnlyStaffSeeThem() throws Exception {
        long customer = newCustomerId();
        long checking = createAccount(customer, "CHECKING");
        long stranger = createAccount(newCustomerId(), "CHECKING");
        deposit(checking, "5000.00");
        transfer(customer, checking, numberOf(stranger), "700.00");
        long flag = jdbc.queryForObject("select id from payment_flags where customer_id = ?", Long.class, customer);

        mockMvc.perform(asCustomer(customer, get("/api/payment-flags"))).andExpect(status().isForbidden());
        mockMvc.perform(get("/api/payment-flags")).andExpect(status().isUnauthorized());
        mockMvc.perform(asCustomer(customer, post("/api/payment-flags/{id}/review", flag))
                .contentType(MediaType.APPLICATION_JSON).content("{\"outcome\": \"LOOKS_FINE\"}"))
                .andExpect(status().isForbidden());

        mockMvc.perform(asStaff(get("/api/payment-flags?status=OPEN")))
                .andExpect(jsonPath("$.content[?(@.id == " + flag + ")]").exists());
        mockMvc.perform(asStaff(post("/api/payment-flags/{id}/review", flag)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"outcome\": \"LOOKS_FINE\", \"note\": \"Called the customer: rent deposit\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("LOOKS_FINE"))
                .andExpect(jsonPath("$.reviewNote").value("Called the customer: rent deposit"))
                .andExpect(jsonPath("$.reviewedByUserId").value(1));
        mockMvc.perform(asStaff(post("/api/payment-flags/{id}/review", flag)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"outcome\": \"FRAUD\"}")).andExpect(status().isConflict());
        mockMvc.perform(asStaff(get("/api/payment-flags?status=OPEN")))
                .andExpect(jsonPath("$.content[?(@.id == " + flag + ")]").doesNotExist());
        mockMvc.perform(asStaff(get("/api/payment-flags?status=MAYBE"))).andExpect(status().isBadRequest());
        String reviewed = jdbc.queryForObject("select payload from outbox_events where aggregate_id = ? and payload like ?",
                String.class, "flag-" + flag, "%PAYMENT_FLAG_REVIEWED%");
        assertThat(reviewed).contains("LOOKS_FINE").doesNotContain("rent deposit");
    }

    private int flagsOf(long customer) {
        return jdbc.queryForObject("select count(*) from payment_flags where customer_id = ?", Integer.class, customer);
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
