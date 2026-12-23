package com.bank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bank.auth.CustomerServiceClient;
import com.bank.auth.KnownDevices;
import com.bank.common.security.InternalTokens;
import com.bank.common.security.TestGateway;
import com.jayway.jsonpath.JsonPath;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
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

/** Telling people about sign-ins from browsers they have not used before, against real PostgreSQL. */
@SpringBootTest(properties = "bank.kafka.enabled=false")
@AutoConfigureMockMvc
@Testcontainers
class NewDeviceSignInIntegrationTest {

    private static final String LAPTOP = "a".repeat(64);
    private static final String PHONE = "b".repeat(64);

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

    @Autowired
    private KnownDevices knownDevices;

    @MockitoBean
    private CustomerServiceClient customerService;

    @MockitoBean
    private JavaMailSender mail;

    @Test
    void aCustomersDataHasTheirSignInAndBrowsersButNoSecrets() throws Exception {
        long customer = newCustomerId();
        long user = newLogin(customer);
        signedIn(user, LAPTOP, "Chrome on Windows", "This computer").andExpect(status().isNoContent());

        String json = mockMvc.perform(as(gateway.forUser(user, "CUSTOMER", customer), get("/api/auth/my-data")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$['sign-in'][0].email").isString())
                .andExpect(jsonPath("$['sign-in'][0].two_step_enabled").value(false))
                .andExpect(jsonPath("$['known-browsers'].length()").value(1))
                .andReturn().getResponse().getContentAsString();
        assertThat(json).doesNotContain("password").doesNotContain(LAPTOP);

        mockMvc.perform(as(gateway.forUser(0L, "STAFF", null), get("/api/auth/my-data")))
                .andExpect(status().isForbidden());
    }

    @Test
    void onlyABrowserNotSeenBeforeIsReportedAndOnlyOnce() throws Exception {
        long customer = newCustomerId();
        long user = newLogin(customer);

        signedIn(user, LAPTOP, "Chrome on Windows", "This computer").andExpect(status().isNoContent());
        assertThat(newDeviceEvents(customer)).as("the first browser is their own first sign-in").isEmpty();
        signedIn(user, LAPTOP, "Chrome on Windows", "This computer").andExpect(status().isNoContent());
        assertThat(newDeviceEvents(customer)).as("a browser seen before").isEmpty();

        signedIn(user, PHONE, "Safari on iPhone", "Tailscale").andExpect(status().isNoContent());

        assertThat(newDeviceEvents(customer)).singleElement().satisfies(payload -> {
            assertThat(JsonPath.<Number>read(payload, "$.data.customerId").longValue()).isEqualTo(customer);
            assertThat(JsonPath.<String>read(payload, "$.data.browser")).isEqualTo("Safari on iPhone");
            assertThat(JsonPath.<String>read(payload, "$.data.network")).isEqualTo("Tailscale");
            assertThat(payload).as("the device id is no one else's business").doesNotContain(PHONE);
        });
        signedIn(user, PHONE, "Safari on iPhone", "Tailscale").andExpect(status().isNoContent());
        assertThat(newDeviceEvents(customer)).hasSize(1);
        assertThat(jdbc.queryForObject("select count(*) from known_devices where user_id = ?", Integer.class, user))
                .isEqualTo(2);
    }

    @Test
    void eachPersonHasTheirOwnBrowsers() throws Exception {
        long ada = newCustomerId();
        long adaUser = newLogin(ada);
        long grace = newCustomerId();
        long graceUser = newLogin(grace);
        signedIn(adaUser, LAPTOP, "Chrome on Windows", "This computer");
        signedIn(graceUser, PHONE, "Safari on iPhone", "Tailscale");

        // Grace on Ada's laptop is new to Grace, whoever else used it.
        signedIn(graceUser, LAPTOP, "Chrome on Windows", "This computer").andExpect(status().isNoContent());

        assertThat(newDeviceEvents(grace)).hasSize(1);
        assertThat(newDeviceEvents(ada)).isEmpty();
    }

    @Test
    void staffAreNotTrackedAndUnknownUsersAreIgnored() throws Exception {
        long staff = jdbc.queryForObject("""
                insert into users (email, password_hash, role, created_at, updated_at)
                values (?, 'not-a-hash', 'STAFF', now(), now()) returning id
                """, Long.class, uniqueEmail());

        signedIn(staff, LAPTOP, "Chrome on Windows", "This computer").andExpect(status().isNoContent());
        signedIn(staff, PHONE, "Safari on iPhone", "Tailscale").andExpect(status().isNoContent());
        signedIn(Long.MAX_VALUE, PHONE, "Safari on iPhone", "Tailscale").andExpect(status().isNoContent());

        assertThat(jdbc.queryForObject("select count(*) from known_devices where user_id in (?, ?)", Integer.class,
                staff, Long.MAX_VALUE)).isZero();
    }

    @Test
    void onlyOtherServicesCanReportASignInAndOnlyWithAProperDeviceHash() throws Exception {
        long customer = newCustomerId();
        long user = newLogin(customer);

        mockMvc.perform(as(gateway.forUser(user, "CUSTOMER", customer), post("/internal/users/{id}/sign-ins", user))
                        .contentType(MediaType.APPLICATION_JSON).content(body(LAPTOP, "Chrome", "Internet")))
                .andExpect(status().isForbidden());
        signedIn(user, "not-a-hash", "Chrome", "Internet").andExpect(status().isBadRequest());
        signedIn(user, LAPTOP, "x".repeat(61), "Internet").andExpect(status().isBadRequest());

        assertThat(jdbc.queryForObject("select count(*) from known_devices where user_id = ?", Integer.class, user))
                .isZero();
    }

    @Test
    void browsersUnusedFor400DaysAreForgotten() throws Exception {
        long user = newLogin(newCustomerId());
        signedIn(user, LAPTOP, "Chrome on Windows", "This computer");
        signedIn(user, PHONE, "Safari on iPhone", "Tailscale");
        jdbc.update("update known_devices set last_seen_at = now() - interval '401 days' where device_hash = ? "
                + "and user_id = ?", PHONE, user);

        knownDevices.forgetUnused();

        assertThat(jdbc.queryForList("select device_hash from known_devices where user_id = ?", String.class, user))
                .containsExactly(LAPTOP);
    }

    private List<String> newDeviceEvents(long customer) {
        return jdbc.queryForList("select payload from outbox_events where aggregate_id = ? and payload like ? order by id",
                String.class, String.valueOf(customer), "%\"type\":\"NEW_DEVICE_SIGNED_IN\"%");
    }

    private ResultActions signedIn(long userId, String device, String browser, String network) throws Exception {
        return mockMvc.perform(as(tokens.forThisService(), post("/internal/users/{id}/sign-ins", userId))
                .contentType(MediaType.APPLICATION_JSON).content(body(device, browser, network)));
    }

    private static String body(String device, String browser, String network) {
        return "{\"device\": \"%s\", \"browser\": \"%s\", \"network\": \"%s\"}".formatted(device, browser, network);
    }

    /** A customer's login; returns its user id. */
    private long newLogin(long customer) throws Exception {
        String email = uniqueEmail();
        when(customerService.emailOf(customer)).thenReturn(email);
        mockMvc.perform(as(gateway.forUser(0L, "STAFF", null), put("/api/customers/{id}/login", customer))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"password\": \"customer-password\"}"))
                .andExpect(status().isNoContent());
        return jdbc.queryForObject("select id from users where customer_id = ?", Long.class, customer);
    }

    private static MockHttpServletRequestBuilder as(String token, MockHttpServletRequestBuilder request) {
        return request.header(HttpHeaders.AUTHORIZATION, "Bearer " + token);
    }

    private static long newCustomerId() {
        return ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE);
    }

    private static String uniqueEmail() {
        return UUID.randomUUID() + "@example.com";
    }
}
