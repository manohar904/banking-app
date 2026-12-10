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

/** Account nicknames, against real PostgreSQL and the real security rules. Requires Docker. */
@SpringBootTest(properties = "bank.kafka.enabled=false")
@AutoConfigureMockMvc
@Testcontainers
class AccountNicknamesIntegrationTest {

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
    void aCustomerNamesTheirAccountAndEveryListShowsIt() throws Exception {
        long customer = newCustomerId();
        long account = createAccount(customer);

        mockMvc.perform(asCustomer(customer, get("/api/accounts/{id}", account)))
                .andExpect(jsonPath("$.nickname").doesNotExist());

        mockMvc.perform(rename(customer, account, "{\"nickname\": \"  Bills  \"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.nickname").value("Bills"));
        mockMvc.perform(asCustomer(customer, get("/api/accounts?customerId={c}", customer)))
                .andExpect(jsonPath("$.content[0].nickname").value("Bills"));

        // The name stays out of events.
        assertThat(jdbc.queryForObject("select count(*) from outbox_events where aggregate_id = ? and payload like ?",
                Integer.class, String.valueOf(account), "%\"ACCOUNT_NICKNAME_SET\"%")).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from outbox_events where payload like '%Bills%'",
                Integer.class)).isZero();

        mockMvc.perform(asCustomer(customer, delete("/api/accounts/{id}/nickname", account)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.nickname").doesNotExist());
        mockMvc.perform(asCustomer(customer, get("/api/accounts/{id}", account)))
                .andExpect(jsonPath("$.nickname").doesNotExist());
    }

    @Test
    void aNicknameIsShortPlainTextAndOnlyTheOwnerOrStaffMaySetIt() throws Exception {
        long customer = newCustomerId();
        long account = createAccount(customer);

        mockMvc.perform(rename(customer, account, "{\"nickname\": \" \"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errors.nickname").exists());
        mockMvc.perform(rename(customer, account, "{\"nickname\": \"" + "x".repeat(31) + "\"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errors.nickname").exists());
        mockMvc.perform(rename(customer, account, "{\"nickname\": \"Line\\nbreak\"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errors.nickname").exists());

        long stranger = newCustomerId();
        mockMvc.perform(rename(stranger, account, "{\"nickname\": \"Mine\"}")).andExpect(status().isForbidden());
        mockMvc.perform(asCustomer(stranger, delete("/api/accounts/{id}/nickname", account)))
                .andExpect(status().isForbidden());
        mockMvc.perform(put("/api/accounts/{id}/nickname", account).contentType(MediaType.APPLICATION_JSON)
                .content("{\"nickname\": \"Mine\"}")).andExpect(status().isUnauthorized());

        mockMvc.perform(asStaff(put("/api/accounts/{id}/nickname", account)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"nickname\": \"Rainy day\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.nickname").value("Rainy day"));
        mockMvc.perform(asCustomer(customer, get("/api/accounts/{id}", account)))
                .andExpect(jsonPath("$.nickname").value("Rainy day"));
    }

    private MockHttpServletRequestBuilder rename(long customer, long account, String json) {
        return asCustomer(customer, put("/api/accounts/{id}/nickname", account))
                .contentType(MediaType.APPLICATION_JSON).content(json);
    }

    private long createAccount(long customer) throws Exception {
        String json = mockMvc.perform(asStaff(post("/api/accounts")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"customerId\": " + customer + ", \"type\": \"CHECKING\"}"))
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
