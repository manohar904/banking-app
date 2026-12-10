package com.bank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bank.account.CustomerServiceClient;
import com.bank.account.request.MoneyRequestService;
import com.bank.common.security.TestGateway;
import com.jayway.jsonpath.JsonPath;
import java.math.BigDecimal;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.BeforeEach;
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
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Customers asking each other for money, against real PostgreSQL and the real security rules. */
@SpringBootTest(properties = "bank.kafka.enabled=false")
@AutoConfigureMockMvc
@Testcontainers
class MoneyRequestsIntegrationTest {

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
    private MoneyRequestService moneyRequests;

    @MockitoBean
    private CustomerServiceClient customerService;

    private long ada;
    private long adaAccount;
    private long grace;
    private long graceAccount;

    @BeforeEach
    void twoCustomers() throws Exception {
        when(customerService.nameOf(anyLong())).thenReturn(Optional.of("Ada Lovelace"));
        ada = newCustomerId();
        adaAccount = createAccount(ada);
        grace = newCustomerId();
        graceAccount = createAccount(grace);
        deposit(graceAccount, "100.00");
    }

    @Test
    void theOtherPersonSeesWhoIsAskingPaysItAsATransferAndTheAskerSeesItPaid() throws Exception {
        long request = idOf(ask(ada, adaAccount, numberOf(graceAccount), "25.50", "Dinner on Friday")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("REQUESTED"))
                .andExpect(jsonPath("$.askedAccountNumber").value(numberOf(graceAccount)))
                .andExpect(jsonPath("$.requesterName").doesNotExist())
                .andReturn().getResponse().getContentAsString());

        mockMvc.perform(asCustomer(grace, get("/api/money-requests")))
                .andExpect(jsonPath("$.received[0].id").value(request))
                .andExpect(jsonPath("$.received[0].requesterName").value("Ada Lovelace"))
                .andExpect(jsonPath("$.received[0].note").value("Dinner on Friday"))
                .andExpect(jsonPath("$.received[0].askedAccountNumber").doesNotExist())
                .andExpect(jsonPath("$.sent.length()").value(0));

        pay(grace, request, graceAccount).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("PAID"));

        assertThat(balance(graceAccount)).isEqualByComparingTo("74.50");
        assertThat(balance(adaAccount)).isEqualByComparingTo("25.50");
        assertThat(jdbc.queryForObject("select by_customer from account_transactions where account_id = ? "
                + "and type = 'TRANSFER_OUT'", Boolean.class, graceAccount))
                .as("counts towards the payer's daily limit").isTrue();
        mockMvc.perform(asCustomer(ada, get("/api/money-requests")))
                .andExpect(jsonPath("$.sent[0].status").value("PAID"))
                .andExpect(jsonPath("$.sent[0].toAccountNumber").value(numberOf(adaAccount)));
        // Paying twice pays once.
        pay(grace, request, graceAccount).andExpect(status().isConflict());
        assertThat(balance(graceAccount)).isEqualByComparingTo("74.50");
        String told = jdbc.queryForObject("select payload from outbox_events where aggregate_id = ? and payload like ?",
                String.class, "request-" + request, "%MONEY_REQUESTED%");
        assertThat(told).contains("\"customerId\":" + grace).contains("\"amount\":25.50").doesNotContain("Dinner");
    }

    @Test
    void notEnoughMoneyPaysNothingAndTheRequestStaysWaiting() throws Exception {
        long request = idOf(ask(ada, adaAccount, numberOf(graceAccount), "500.00", null)
                .andReturn().getResponse().getContentAsString());

        pay(grace, request, graceAccount).andExpect(status().isUnprocessableContent());

        assertThat(balance(graceAccount)).isEqualByComparingTo("100.00");
        assertThat(statusOf(request)).isEqualTo("REQUESTED");
    }

    @Test
    void declinedAndCancelledRequestsCanNoLongerBePaid() throws Exception {
        long declined = idOf(ask(ada, adaAccount, numberOf(graceAccount), "5.00", null)
                .andReturn().getResponse().getContentAsString());
        long cancelled = idOf(ask(ada, adaAccount, numberOf(graceAccount), "6.00", null)
                .andReturn().getResponse().getContentAsString());

        mockMvc.perform(asCustomer(ada, post("/api/money-requests/{id}/decline", declined)))
                .andExpect(status().isNotFound()); // only the person asked can decline
        mockMvc.perform(asCustomer(grace, post("/api/money-requests/{id}/decline", declined)))
                .andExpect(status().isNoContent());
        mockMvc.perform(asCustomer(grace, post("/api/money-requests/{id}/cancel", cancelled)))
                .andExpect(status().isNotFound()); // only the asker can cancel
        mockMvc.perform(asCustomer(ada, post("/api/money-requests/{id}/cancel", cancelled)))
                .andExpect(status().isNoContent());

        pay(grace, declined, graceAccount).andExpect(status().isConflict());
        pay(grace, cancelled, graceAccount).andExpect(status().isConflict());
        assertThat(balance(graceAccount)).isEqualByComparingTo("100.00");
        assertThat(jdbc.queryForObject("select payload from outbox_events where aggregate_id = ? and payload like ?",
                String.class, "request-" + declined, "%MONEY_REQUEST_DECLINED%")).contains("\"customerId\":" + ada);
    }

    @Test
    void onlyTheTwoCustomersSeeOrTouchARequest() throws Exception {
        long request = idOf(ask(ada, adaAccount, numberOf(graceAccount), "5.00", null)
                .andReturn().getResponse().getContentAsString());
        long stranger = newCustomerId();
        long strangerAccount = createAccount(stranger);
        deposit(strangerAccount, "50.00");

        mockMvc.perform(asCustomer(stranger, get("/api/money-requests")))
                .andExpect(jsonPath("$.received.length()").value(0)).andExpect(jsonPath("$.sent.length()").value(0));
        pay(stranger, request, strangerAccount).andExpect(status().isNotFound());
        // Grace can't pay from someone else's account either.
        pay(grace, request, strangerAccount).andExpect(status().isNotFound());
        // Staff can read, not act.
        mockMvc.perform(asStaff(get("/api/money-requests").param("customerId", String.valueOf(grace))))
                .andExpect(jsonPath("$.received[0].id").value(request));
        mockMvc.perform(asStaff(post("/api/money-requests/{id}/decline", request))).andExpect(status().isForbidden());
    }

    @Test
    void askingNeedsSomeoneElsesRealAccountAndYourOwnAccountToPayInto() throws Exception {
        long adaSavings = createAccount(ada);
        ask(ada, adaAccount, numberOf(adaSavings), "5.00", null).andExpect(status().isBadRequest());
        ask(ada, adaAccount, "000000000000", "5.00", null).andExpect(status().isNotFound());
        ask(ada, graceAccount, numberOf(graceAccount), "5.00", null).andExpect(status().isNotFound());
        ask(ada, adaAccount, numberOf(graceAccount), "0.00", null).andExpect(status().isBadRequest());
        ask(ada, adaAccount, numberOf(graceAccount), "5.00", "x".repeat(101)).andExpect(status().isBadRequest());
        mockMvc.perform(asStaff(post("/api/money-requests")).contentType(MediaType.APPLICATION_JSON)
                        .content(body(adaAccount, numberOf(graceAccount), "5.00", null)))
                .andExpect(status().isForbidden());
    }

    @Test
    void atMostTwentyRequestsWaitAtOnce() throws Exception {
        for (int i = 0; i < 20; i++) {
            ask(ada, adaAccount, numberOf(graceAccount), "1.00", null).andExpect(status().isCreated());
        }
        ask(ada, adaAccount, numberOf(graceAccount), "1.00", null).andExpect(status().isConflict());
    }

    @Test
    void anUnansweredRequestExpiresAfterThirtyDays() throws Exception {
        long request = idOf(ask(ada, adaAccount, numberOf(graceAccount), "5.00", null)
                .andReturn().getResponse().getContentAsString());
        jdbc.update("update money_requests set expires_at = now() - interval '1 minute' where id = ?", request);

        mockMvc.perform(asCustomer(ada, get("/api/money-requests")))
                .andExpect(jsonPath("$.sent[0].status").value("EXPIRED"));
        pay(grace, request, graceAccount).andExpect(status().isConflict());

        moneyRequests.expireOld();
        assertThat(statusOf(request)).isEqualTo("EXPIRED");
    }

    @Test
    void splittingABillAsksEachPersonForAnEqualShareAndTheAskerTakesTheOddCents() throws Exception {
        long linus = newCustomerId();
        long linusAccount = createAccount(linus);

        String json = split(ada, adaAccount, "100.00", true, numberOf(graceAccount), numberOf(linusAccount))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.yourShare").value(33.34))
                .andExpect(jsonPath("$.requests.length()").value(2))
                .andExpect(jsonPath("$.requests[0].amount").value(33.33))
                .andExpect(jsonPath("$.requests[0].askedAccountNumber").value(numberOf(graceAccount)))
                .andExpect(jsonPath("$.requests[0].note").value("Pizza"))
                .andExpect(jsonPath("$.requests[1].amount").value(33.33))
                .andExpect(jsonPath("$.requests[1].askedAccountNumber").value(numberOf(linusAccount)))
                .andReturn().getResponse().getContentAsString();
        String splitId = JsonPath.read(json, "$.splitId");
        mockMvc.perform(asCustomer(ada, get("/api/money-requests")))
                .andExpect(jsonPath("$.sent[0].splitId").value(splitId))
                .andExpect(jsonPath("$.sent[1].splitId").value(splitId));
        // Each person gets an ordinary request, and pays it like one.
        long gracesRequest = ((Number) JsonPath.read(json, "$.requests[0].id")).longValue();
        mockMvc.perform(asCustomer(grace, get("/api/money-requests")))
                .andExpect(jsonPath("$.received[0].amount").value(33.33))
                .andExpect(jsonPath("$.received[0].splitId").doesNotExist());
        pay(grace, gracesRequest, graceAccount).andExpect(status().isOk());
        assertThat(balance(adaAccount)).isEqualByComparingTo("33.33");
        assertThat(jdbc.queryForObject("select count(*) from outbox_events where payload like ?", Integer.class,
                "%BILL_SPLIT%" + ada + "%")).isEqualTo(1);
    }

    @Test
    void leavingYourselfOutSplitsTheWholeBillBetweenTheOthers() throws Exception {
        long linus = newCustomerId();
        long linusAccount = createAccount(linus);

        split(ada, adaAccount, "10.01", false, numberOf(graceAccount), numberOf(linusAccount))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.yourShare").value(0.00))
                .andExpect(jsonPath("$.requests[0].amount").value(5.01))
                .andExpect(jsonPath("$.requests[1].amount").value(5.00));
    }

    @Test
    void aSplitIsAllOrNothing() throws Exception {
        long before = jdbc.queryForObject("select count(*) from money_requests where requester_customer_id = ?",
                Long.class, ada);
        // Someone's number is wrong: nobody is asked.
        split(ada, adaAccount, "30.00", true, numberOf(graceAccount), "000000000000").andExpect(status().isNotFound());
        // The asker's own account, the same number twice, nobody named, a total too small to share.
        long adaSecond = createAccount(ada);
        split(ada, adaAccount, "30.00", true, numberOf(graceAccount), numberOf(adaSecond)).andExpect(status().isBadRequest());
        split(ada, adaAccount, "30.00", true, numberOf(graceAccount), numberOf(graceAccount)).andExpect(status().isBadRequest());
        split(ada, adaAccount, "30.00", true).andExpect(status().isBadRequest());
        split(ada, adaAccount, "0.01", true, numberOf(graceAccount)).andExpect(status().isBadRequest());
        // More requests than may wait at once.
        for (int i = 0; i < 19; i++) {
            ask(ada, adaAccount, numberOf(graceAccount), "1.00", null).andExpect(status().isCreated());
        }
        long linusAccount = createAccount(newCustomerId());
        split(ada, adaAccount, "30.00", true, numberOf(graceAccount), numberOf(linusAccount))
                .andExpect(status().isConflict());
        assertThat(jdbc.queryForObject("select count(*) from money_requests where requester_customer_id = ?",
                Long.class, ada)).isEqualTo(before + 19);
        // Only customers split bills, into their own accounts.
        mockMvc.perform(asStaff(post("/api/money-requests/split")).contentType(MediaType.APPLICATION_JSON)
                .content(splitBody(adaAccount, "30.00", true, numberOf(graceAccount)))).andExpect(status().isForbidden());
        split(grace, adaAccount, "30.00", true, numberOf(linusAccount)).andExpect(status().isNotFound());
    }

    private ResultActions split(long customer, long intoAccount, String total, boolean includeMe, String... numbers)
            throws Exception {
        return mockMvc.perform(asCustomer(customer, post("/api/money-requests/split"))
                .contentType(MediaType.APPLICATION_JSON).content(splitBody(intoAccount, total, includeMe, numbers)));
    }

    private static String splitBody(long intoAccount, String total, boolean includeMe, String... numbers) {
        String list = java.util.Arrays.stream(numbers).map(n -> "\"" + n + "\"")
                .collect(java.util.stream.Collectors.joining(", "));
        return "{\"toAccountId\": %d, \"total\": %s, \"includeMe\": %s, \"accountNumbers\": [%s], \"note\": \"Pizza\"}"
                .formatted(intoAccount, total, includeMe, list);
    }

    private ResultActions ask(long customer, long intoAccount, String askedNumber, String amount, String note)
            throws Exception {
        return mockMvc.perform(asCustomer(customer, post("/api/money-requests")).contentType(MediaType.APPLICATION_JSON)
                .content(body(intoAccount, askedNumber, amount, note)));
    }

    private static String body(long intoAccount, String askedNumber, String amount, String note) {
        return "{\"toAccountId\": %d, \"fromAccountNumber\": \"%s\", \"amount\": %s, \"note\": %s}".formatted(
                intoAccount, askedNumber, amount, note == null ? "null" : "\"" + note + "\"");
    }

    private ResultActions pay(long customer, long request, long fromAccount) throws Exception {
        return mockMvc.perform(asCustomer(customer, post("/api/money-requests/{id}/pay", request))
                .contentType(MediaType.APPLICATION_JSON).content("{\"fromAccountId\": " + fromAccount + "}"));
    }

    private String statusOf(long request) {
        return jdbc.queryForObject("select status from money_requests where id = ?", String.class, request);
    }

    private long createAccount(long customer) throws Exception {
        return idOf(mockMvc.perform(asStaff(post("/api/accounts")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"customerId\": " + customer + ", \"type\": \"CHECKING\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString());
    }

    private void deposit(long account, String amount) throws Exception {
        mockMvc.perform(asStaff(post("/api/accounts/{id}/deposit", account)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount\": " + amount + "}")).andExpect(status().isOk());
    }

    private BigDecimal balance(long account) {
        return jdbc.queryForObject("select balance from accounts where id = ?", BigDecimal.class, account);
    }

    private String numberOf(long account) {
        return jdbc.queryForObject("select account_number from accounts where id = ?", String.class, account);
    }

    private static long idOf(String json) {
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
