package com.bank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bank.common.security.TestGateway;
import com.bank.customer.AccountServiceClient;
import com.bank.customer.AuthServiceClient;
import com.jayway.jsonpath.JsonPath;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Download my data: customer-service's part, against real PostgreSQL and the real security rules. Requires Docker. */
@SpringBootTest(properties = "bank.kafka.enabled=false")
@AutoConfigureMockMvc
@Testcontainers
class MyDataIntegrationTest {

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
    private AccountServiceClient accountService;

    @MockitoBean
    private AuthServiceClient authService;

    @MockitoBean
    private JavaMailSender mail;

    @Test
    void aCustomerGetsTheirOwnDetailsAndMessagesAndIsTold() throws Exception {
        long customer = createCustomer("Grace", "Hopper");
        long other = createCustomer("Alan", "Turing");
        long question = ask(customer, "Lost card", "I lost my card yesterday.");
        mockMvc.perform(asStaff(post("/api/help-requests/{id}/messages", question))
                .contentType(MediaType.APPLICATION_JSON).content("{\"message\": \"We froze it for you.\"}"))
                .andExpect(status().isOk());
        ask(other, "Not mine", "Someone else's question.");
        mockMvc.perform(asStaff(post("/api/customers/{id}/notes", customer))
                .contentType(MediaType.APPLICATION_JSON).content("{\"text\": \"Prefers phone calls\", \"pinned\": false}"))
                .andExpect(status().isOk());

        String json = mockMvc.perform(asCustomer(customer, get("/api/my-data")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.profile[0].first_name").value("Grace"))
                .andExpect(jsonPath("$.profile[0].customer_id").value(customer))
                .andExpect(jsonPath("$['help-conversations'].length()").value(1))
                .andExpect(jsonPath("$['help-conversations'][0].subject").value("Lost card"))
                .andExpect(jsonPath("$['help-messages'].length()").value(2))
                .andExpect(jsonPath("$['help-messages'][0].written_by").value("you"))
                .andExpect(jsonPath("$['help-messages'][1].written_by").value("the bank"))
                .andExpect(jsonPath("$['help-messages'][1].message").value("We froze it for you."))
                .andExpect(jsonPath("$.notifications").isArray())
                .andReturn().getResponse().getContentAsString();

        // Times read as times, not as JDBC objects.
        assertThat((String) JsonPath.read(json, "$.profile[0].created_at")).matches("\\d{4}-\\d\\d-\\d\\dT.*Z");
        // Not the bank's working notes, nor which member of staff answered, nor anyone else's questions.
        assertThat(json).doesNotContain("Prefers phone calls").doesNotContain("author_user_id")
                .doesNotContain("Someone else's question");
        // The customer is told a copy was made.
        assertThat(jdbc.queryForObject("select count(*) from outbox_events where aggregate_id = ? and payload like ?",
                Long.class, String.valueOf(customer), "%PERSONAL_DATA_DOWNLOADED%")).isEqualTo(1);
    }

    @Test
    void onlyCustomersDownloadTheirData() throws Exception {
        mockMvc.perform(asStaff(get("/api/my-data"))).andExpect(status().isForbidden());
        mockMvc.perform(get("/api/my-data")).andExpect(status().isUnauthorized());
    }

    private long ask(long customer, String subject, String message) throws Exception {
        String body = mockMvc.perform(asCustomer(customer, post("/api/help-requests"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"subject\": \"" + subject + "\", \"message\": \"" + message + "\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return ((Number) JsonPath.read(body, "$.id")).longValue();
    }

    private long createCustomer(String firstName, String lastName) throws Exception {
        String body = mockMvc.perform(asStaff(post("/api/customers"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"firstName\": \"%s\", \"lastName\": \"%s\", \"email\": \"%s@example.com\"}"
                                .formatted(firstName, lastName, UUID.randomUUID())))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return ((Number) JsonPath.read(body, "$.id")).longValue();
    }

    private MockHttpServletRequestBuilder asStaff(MockHttpServletRequestBuilder request) {
        return as(gateway.forUser(1L, "STAFF", null), request);
    }

    private MockHttpServletRequestBuilder asCustomer(long customerId, MockHttpServletRequestBuilder request) {
        return as(gateway.forUser(100L + customerId, "CUSTOMER", customerId), request);
    }

    private static MockHttpServletRequestBuilder as(String token, MockHttpServletRequestBuilder request) {
        return request.header(HttpHeaders.AUTHORIZATION, "Bearer " + token);
    }
}
