package com.bank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bank.auth.CustomerServiceClient;
import com.bank.common.security.InternalTokens;
import com.bank.common.security.StaffRole;
import com.bank.common.security.TestGateway;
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
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Staff add colleagues: the second alone, after that only with someone else's approval. Its own database, so it
 * starts with no staff at all.
 */
@SpringBootTest(properties = "bank.kafka.enabled=false")
@AutoConfigureMockMvc
@Testcontainers
class StaffIntegrationTest {

    private static final String PASSWORD = "a-long-staff-password";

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

    @Autowired
    private InternalTokens tokens;

    @MockitoBean
    private CustomerServiceClient customerService;

    @MockitoBean
    private JavaMailSender mail;

    @Test
    void theSecondIsAddedAloneAndLaterOnesWaitForSomeoneElse() throws Exception {
        // The other test may have added some first.
        jdbc.update("delete from users where role = 'STAFF'");
        // Until there are two who can sign in, a new one can sign in at once.
        long first = idOf(add(1L, uniqueEmail()).andExpect(status().isCreated())
                .andExpect(jsonPath("$.pending").value(false)));
        long second = idOf(add(first, uniqueEmail()).andExpect(jsonPath("$.pending").value(false)));

        String email = uniqueEmail();
        long third = idOf(add(first, email).andExpect(status().isCreated())
                .andExpect(jsonPath("$.pending").value(true))
                .andExpect(jsonPath("$.addedByUserId").value((int) first)));
        signIn(email).andExpect(status().isUnauthorized());

        mockMvc.perform(as(first, post("/api/auth/staff/{id}/approve", third))).andExpect(status().isForbidden());
        mockMvc.perform(as(second, post("/api/auth/staff/{id}/approve", third)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pending").value(false))
                .andExpect(jsonPath("$.approvedByUserId").value((int) second));
        signIn(email).andExpect(status().isOk());
        mockMvc.perform(as(second, post("/api/auth/staff/{id}/approve", third))).andExpect(status().isConflict());

        // Turned down: gone. Only one waiting can be.
        long fourth = idOf(add(second, uniqueEmail()).andExpect(jsonPath("$.pending").value(true)));
        mockMvc.perform(as(first, delete("/api/auth/staff/{id}", fourth))).andExpect(status().isNoContent());
        assertThat(jdbc.queryForObject("select count(*) from users where id = ?", Long.class, fourth)).isZero();
        mockMvc.perform(as(first, delete("/api/auth/staff/{id}", third))).andExpect(status().isConflict());

        mockMvc.perform(as(first, get("/api/auth/staff"))).andExpect(jsonPath("$.length()").value(3));
        assertThat(jdbc.queryForList("select payload from outbox_events where payload like '%STAFF_%'", String.class))
                .anyMatch(payload -> payload.contains("STAFF_ADDED_PENDING"))
                .anyMatch(payload -> payload.contains("STAFF_APPROVED"))
                .anyMatch(payload -> payload.contains("STAFF_REJECTED"));
    }

    @Test
    void onlyStaffSeeAndAddStaffAndEachEmailOnce() throws Exception {
        mockMvc.perform(as(gateway.forUser(5L, "CUSTOMER", 5L), get("/api/auth/staff"))).andExpect(status().isForbidden());
        String email = uniqueEmail();
        add(1L, email).andExpect(status().isCreated());
        add(1L, email.toUpperCase()).andExpect(status().isConflict());
        add(1L, "not-an-email").andExpect(status().isBadRequest());
        mockMvc.perform(as(1L, post("/api/auth/staff")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\": \"" + uniqueEmail() + "\", \"password\": \"short\", \"role\": \"TELLER\"}")).andExpect(status().isBadRequest());
    }

    @Test
    void aManagerChangesAColleaguesRoleAndTwoManagersMustBeLeft() throws Exception {
        jdbc.update("delete from users where role = 'STAFF'");
        long first = idOf(add(1L, uniqueEmail()));
        String tellersEmail = uniqueEmail();
        long teller = idOf(add(first, tellersEmail, "TELLER").andExpect(jsonPath("$.pending").value(false))
                .andExpect(jsonPath("$.role").value("TELLER")));
        long second = idOf(add(first, uniqueEmail()).andExpect(jsonPath("$.pending").value(false)));
        signIn(tellersEmail).andExpect(status().isOk()).andExpect(jsonPath("$.staffRole").value("TELLER"));

        changeRole(first, second, "TELLER").andExpect(status().isConflict()); // would leave one manager
        changeRole(first, first, "AUDITOR").andExpect(status().isForbidden());
        changeRole(teller, teller, "MANAGER").andExpect(status().isForbidden()); // whatever the token says
        changeRole(first, teller, "MANAGER").andExpect(status().isOk()).andExpect(jsonPath("$.role").value("MANAGER"));
        changeRole(first, second, "AUDITOR").andExpect(status().isOk());
        changeRole(first, Long.MAX_VALUE, "AUDITOR").andExpect(status().isNotFound());
        changeRole(first, teller, "BOSS").andExpect(status().isBadRequest());
        assertThat(jdbc.queryForList("select payload from outbox_events where payload like '%STAFF_ROLE_CHANGED%'",
                String.class)).hasSizeGreaterThanOrEqualTo(2);
    }

    @Test
    void onlyManagersChangeTheStaffButEveryoneKeepsTheirOwnSignIn() throws Exception {
        for (StaffRole role : new StaffRole[] {StaffRole.TELLER, StaffRole.AUDITOR, null}) {
            String token = gateway.forStaff(1L, role);
            mockMvc.perform(as(token, get("/api/auth/staff"))).andExpect(status().isOk());
            mockMvc.perform(as(token, post("/api/auth/staff")).contentType(MediaType.APPLICATION_JSON).content("{}"))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.detail").value(role == null
                            ? "Please sign out and sign in again to do this."
                            : "Your staff role does not allow this. Ask a manager."));
            mockMvc.perform(as(token, post("/api/auth/staff/{id}/approve", 1))).andExpect(status().isForbidden());
            // Not refused for the role: only the empty request is wrong.
            mockMvc.perform(as(token, post("/api/auth/password")).contentType(MediaType.APPLICATION_JSON).content("{}"))
                    .andExpect(status().isBadRequest());
        }
        mockMvc.perform(as(gateway.forStaff(1L, StaffRole.AUDITOR), put("/api/customers/{id}/login", 5))
                .contentType(MediaType.APPLICATION_JSON).content("{\"password\": \"customer-password\"}"))
                .andExpect(status().isForbidden());
    }

    private ResultActions changeRole(long by, long id, String role) throws Exception {
        return mockMvc.perform(as(by, put("/api/auth/staff/{id}/role", id)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"role\": \"" + role + "\"}"));
    }

    private ResultActions add(long by, String email) throws Exception {
        return add(by, email, "MANAGER");
    }

    private ResultActions add(long by, String email, String role) throws Exception {
        return mockMvc.perform(as(by, post("/api/auth/staff")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\": \"" + email + "\", \"password\": \"" + PASSWORD + "\", \"role\": \"" + role + "\"}"));
    }

    private ResultActions signIn(String email) throws Exception {
        return mockMvc.perform(post("/internal/authentications")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.forThisService())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\": \"" + email + "\", \"password\": \"" + PASSWORD + "\", \"clientAddress\": \"10.0.0."
                        + (int) (Math.random() * 200) + "\"}"));
    }

    private MockHttpServletRequestBuilder as(long staffUserId, MockHttpServletRequestBuilder request) {
        return as(gateway.forUser(staffUserId, "STAFF", null), request);
    }

    private static MockHttpServletRequestBuilder as(String token, MockHttpServletRequestBuilder request) {
        return request.header(HttpHeaders.AUTHORIZATION, "Bearer " + token);
    }

    private static long idOf(ResultActions result) throws Exception {
        return ((Number) JsonPath.read(result.andReturn().getResponse().getContentAsString(), "$.id")).longValue();
    }

    private static String uniqueEmail() {
        return UUID.randomUUID() + "@example.com";
    }
}
