package com.bank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bank.common.ConflictException;
import com.bank.common.security.InternalTokens;
import com.bank.common.security.TestGateway;
import com.bank.customer.AccountServiceClient;
import com.bank.customer.AuthServiceClient;
import com.bank.customer.Notifications;
import com.bank.customer.StatementEmails;
import com.bank.customer.TransactionEmails;
import com.jayway.jsonpath.JsonPath;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import java.io.IOException;
import java.sql.Date;
import java.time.Duration;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.mail.MailSendException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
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
 * other services are stubbed; e2e-tests covers them working together.
 */
@SpringBootTest(properties = {
        "bank.kafka.enabled=false",
        "bank.transaction-emails.from=bank@example.com",
        "bank.statement-emails.cron=-"
})
@AutoConfigureMockMvc
@Testcontainers
class CustomerApiIntegrationTest {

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

    @MockitoBean
    private AccountServiceClient accountService;

    @MockitoBean
    private AuthServiceClient authService;

    @MockitoBean
    private JavaMailSender mail;

    @Autowired
    private TransactionEmails transactionEmails;

    @Autowired
    private StatementEmails statementEmails;

    @Autowired
    private Notifications notifications;

    @Autowired
    private ConcurrentKafkaListenerContainerFactory<?, ?> kafkaListeners;

    @Test
    void migrationsApplyToAnEmptyDatabase() {
        // Reaching this test also means Hibernate validated the entities against the schema.
        assertThat(jdbc.queryForObject("select count(*) from flyway_schema_history", Long.class)).isPositive();
    }

    @Test
    void emailsAreUniqueRegardlessOfCase() throws Exception {
        String email = uniqueEmail();
        postCustomer(email.toUpperCase()).andExpect(status().isCreated());

        postCustomer(email).andExpect(status().isConflict());

        assertThat(customersWithEmail(email)).isEqualTo(1);
    }

    /** Requests can pass the existsByEmail check together. The unique constraint must stop them. */
    @Test
    void simultaneousSignupsCreateOneCustomer() throws Exception {
        String email = uniqueEmail();
        CountDownLatch start = new CountDownLatch(1);
        List<Integer> statuses = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(20)) {
            List<Future<Integer>> results = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                results.add(pool.submit(() -> {
                    start.await();
                    return postCustomer(email).andReturn().getResponse().getStatus();
                }));
            }
            start.countDown();
            for (Future<Integer> result : results) {
                statuses.add(result.get(60, TimeUnit.SECONDS));
            }
        }

        assertThat(Collections.frequency(statuses, 201)).isEqualTo(1);
        assertThat(Collections.frequency(statuses, 409)).isEqualTo(19);
        assertThat(customersWithEmail(email)).isEqualTo(1);
    }

    @Test
    void eventsCarryIdsButNoPersonalData() throws Exception {
        String email = uniqueEmail();
        long customer = createCustomer(email);
        mockMvc.perform(asStaff(delete("/api/customers/{id}", customer))).andExpect(status().isNoContent());

        List<String> events = jdbc.queryForList(
                "select payload from outbox_events where aggregate_id = ? order by id", String.class,
                String.valueOf(customer));

        assertThat(events).hasSize(2);
        assertThat(events.get(0)).contains("CUSTOMER_CREATED").doesNotContain(email, "Lovelace");
        assertThat(events.get(1)).contains("CUSTOMER_DELETED");
    }

    @Test
    void refusedDeleteRecordsNoEvent() throws Exception {
        long customer = createCustomer();
        doThrow(new ConflictException("A customer who still has accounts cannot be deleted."))
                .when(accountService).retireCustomer(customer);

        mockMvc.perform(asStaff(delete("/api/customers/{id}", customer))).andExpect(status().isConflict());

        assertThat(jdbc.queryForList("select payload from outbox_events where aggregate_id = ?", String.class,
                String.valueOf(customer))).hasSize(1);
    }

    @Test
    void unknownSortPropertyReturns400() throws Exception {
        mockMvc.perform(asStaff(get("/api/customers")).param("sort", "nope")).andExpect(status().isBadRequest());
    }

    // Deleting spans three services.

    @Test
    void deleteRetiresTheCustomerThenRemovesTheLoginThenTheRow() throws Exception {
        long customer = createCustomer();

        mockMvc.perform(asStaff(delete("/api/customers/{id}", customer))).andExpect(status().isNoContent());

        InOrder order = inOrder(accountService, authService);
        order.verify(accountService).retireCustomer(customer);
        order.verify(authService).deleteLogin(customer);
        mockMvc.perform(asStaff(get("/api/customers/{id}", customer))).andExpect(status().isNotFound());
    }

    @Test
    void customerWithAccountsIsNotDeletedAndKeepsTheirLogin() throws Exception {
        long customer = createCustomer();
        doThrow(new ConflictException("A customer who still has accounts cannot be deleted."))
                .when(accountService).retireCustomer(customer);

        mockMvc.perform(asStaff(delete("/api/customers/{id}", customer))).andExpect(status().isConflict());

        verify(authService, never()).deleteLogin(customer);
        mockMvc.perform(asStaff(get("/api/customers/{id}", customer))).andExpect(status().isOk());
    }

    @Test
    void deleteThatFailsPartWayKeepsTheCustomerAndCanBeRetried() throws Exception {
        long customer = createCustomer();
        doThrow(new ResourceAccessException("down", new IOException())).when(authService).deleteLogin(customer);

        mockMvc.perform(asStaff(delete("/api/customers/{id}", customer))).andExpect(status().isServiceUnavailable());
        mockMvc.perform(asStaff(get("/api/customers/{id}", customer))).andExpect(status().isOk());

        doNothing().when(authService).deleteLogin(customer);
        mockMvc.perform(asStaff(delete("/api/customers/{id}", customer))).andExpect(status().isNoContent());
        mockMvc.perform(asStaff(get("/api/customers/{id}", customer))).andExpect(status().isNotFound());
    }

    @Test
    void deletingAnUnknownCustomerReturns404AndCallsNobody() throws Exception {
        mockMvc.perform(asStaff(delete("/api/customers/{id}", Long.MAX_VALUE))).andExpect(status().isNotFound());

        verify(accountService, never()).retireCustomer(Long.MAX_VALUE);
    }

    // Changing an email spans two services.

    @Test
    void emailChangeReachesTheLogin() throws Exception {
        long customer = createCustomer();
        String newEmail = uniqueEmail();

        putCustomer(customer, newEmail.toUpperCase()).andExpect(status().isOk());

        verify(authService).changeLoginEmail(customer, newEmail);
        assertThat(customersWithEmail(newEmail)).isEqualTo(1);
    }

    @Test
    void emailTakenByAStaffLoginRollsTheCustomerBack() throws Exception {
        String email = uniqueEmail();
        long customer = createCustomer(email);
        String staffEmail = uniqueEmail();
        doThrow(new ConflictException("This email is already used by another login."))
                .when(authService).changeLoginEmail(eq(customer), anyString());

        putCustomer(customer, staffEmail).andExpect(status().isConflict());

        assertThat(customersWithEmail(staffEmail)).isZero();
        assertThat(customersWithEmail(email)).isEqualTo(1);
    }

    @Test
    void emailChangeRollsBackIfTheAuthServiceIsDown() throws Exception {
        String email = uniqueEmail();
        long customer = createCustomer(email);
        String newEmail = uniqueEmail();
        doThrow(new ResourceAccessException("down", new IOException()))
                .when(authService).changeLoginEmail(eq(customer), anyString());

        putCustomer(customer, newEmail).andExpect(status().isServiceUnavailable());

        assertThat(customersWithEmail(newEmail)).isZero();
        assertThat(customersWithEmail(email)).isEqualTo(1);
    }

    // Access rules.

    @Test
    void customerSeesOnlyThemselves() throws Exception {
        long ada = createCustomer();
        long other = createCustomer();
        String token = gateway.forUser(1L, "CUSTOMER", ada);

        mockMvc.perform(as(token, get("/api/customers/{id}", ada)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(ada));
        mockMvc.perform(as(token, get("/api/customers/{id}", other))).andExpect(status().isForbidden());
        mockMvc.perform(as(token, get("/api/customers"))).andExpect(status().isForbidden());
        mockMvc.perform(as(token, delete("/api/customers/{id}", ada))).andExpect(status().isForbidden());
    }

    @Test
    void onlyOtherServicesMayUseInternalEndpoints() throws Exception {
        long customer = createCustomer();

        mockMvc.perform(get("/internal/customers/{id}", customer)).andExpect(status().isUnauthorized());
        mockMvc.perform(asStaff(get("/internal/customers/{id}", customer))).andExpect(status().isForbidden());
        mockMvc.perform(as(tokens.forThisService(), get("/internal/customers/{id}", customer)))
                .andExpect(status().isOk());
    }

    @Test
    void serviceTokenDoesNotOpenThePublicApi() throws Exception {
        mockMvc.perform(as(tokens.forThisService(), get("/api/customers"))).andExpect(status().isForbidden());
    }

    @Test
    void auditLogSaysWhoCreatedACustomerAndHoldsNoPersonalDetails() throws Exception {
        String email = uniqueEmail();
        long customer = createCustomer(email);

        String answer = mockMvc.perform(asStaff(get("/api/customers/audit").param("targetId", String.valueOf(customer))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].action").value("CUSTOMER_CREATED"))
                .andExpect(jsonPath("$.content[0].actorRole").value("STAFF"))
                .andReturn().getResponse().getContentAsString();

        assertThat(answer).doesNotContain(email);
    }

    @Test
    void customerCannotReadTheAuditLog() throws Exception {
        long ada = createCustomer();

        mockMvc.perform(as(gateway.forUser(1L, "CUSTOMER", ada), get("/api/customers/audit")))
                .andExpect(status().isForbidden());
    }

    @Test
    void anEmailAddressIsRequiredForEveryCustomer() throws Exception {
        mockMvc.perform(asStaff(post("/api/customers")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"firstName\": \"Ada\", \"lastName\": \"Lovelace\"}"))
                .andExpect(status().isBadRequest());
        postCustomer("not-an-email").andExpect(status().isBadRequest());
    }

    @Test
    void transactionEmailsAreOnByDefaultAndCustomersCanSeeTheSetting() throws Exception {
        long ada = createCustomer();

        mockMvc.perform(as(gateway.forUser(1L, "CUSTOMER", ada), get("/api/customers/{id}", ada)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.transactionEmailsEnabled").value(true));
    }

    @Test
    void staffCanTurnTransactionEmailsOffAndOnAndItIsAudited() throws Exception {
        long customer = createCustomer();

        setTransactionEmails(asStaff(put("/api/customers/{id}/transaction-emails", customer)), false)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.transactionEmailsEnabled").value(false));
        setTransactionEmails(asStaff(put("/api/customers/{id}/transaction-emails", customer)), true)
                .andExpect(jsonPath("$.transactionEmailsEnabled").value(true));

        assertThat(jdbc.queryForObject("select count(*) from audit_log where action = 'TRANSACTION_EMAILS_CHANGED' and target_id = ?",
                Long.class, String.valueOf(customer))).isEqualTo(2);
    }

    @Test
    void customerCannotChangeTheirTransactionEmailSetting() throws Exception {
        long ada = createCustomer();

        setTransactionEmails(as(gateway.forUser(1L, "CUSTOMER", ada), put("/api/customers/{id}/transaction-emails", ada)), false)
                .andExpect(status().isForbidden());

        assertThat(emailsEnabled(ada)).isTrue();
    }

    @Test
    void aDepositEmailsTheCustomerWithExactAmountsAndOnlyTheLastFourDigits() throws Exception {
        String email = uniqueEmail();
        long customer = createCustomer(email);

        deliver("MONEY_DEPOSITED", customer, "12345678901234567.89", "99999999999999999.10");

        SimpleMailMessage message = emailsTo(email).getFirst();
        assertThat(message.getSubject()).isEqualTo("Deposit of 12,345,678,901,234,567.89 to your account ending 7265");
        assertThat(message.getFrom()).isEqualTo("bank@example.com");
        assertThat(message.getText()).contains("Hello Ada", "New balance: 99,999,999,999,999,999.10");
    }

    @Test
    void moneyInAnotherCurrencyIsShownWithItAndAConversionIsExplained() throws Exception {
        String email = uniqueEmail();
        long customer = createCustomer(email);

        transactionEmails.handle("{\"eventId\":\"" + UUID.randomUUID() + "\",\"type\":\"TRANSFER_RECEIVED\",\"data\":"
                + "{\"amount\":9.90,\"balanceAfter\":19.90,\"customerId\":" + customer + ",\"accountEnding\":\"7265\","
                + "\"currency\":\"USD\",\"originalAmount\":800.00,\"originalCurrency\":\"INR\"}}");
        transactionEmails.sendPending();

        SimpleMailMessage message = emailsTo(email).getFirst();
        assertThat(message.getSubject()).isEqualTo("Transfer of 9.90 USD to your account ending 7265");
        assertThat(message.getText()).contains("Sent as 800.00 INR, converted at the bank's rate.",
                "New balance: 19.90 USD");
    }

    @Test
    void aPurchaseTheCardsControlsRefusedIsAlwaysEmailedWithWhy() throws Exception {
        String email = uniqueEmail();
        long customer = createCustomer(email);
        setTransactionEmails(asStaff(put("/api/customers/{id}/transaction-emails", customer)), false);

        transactionEmails.handle("{\"eventId\":\"" + UUID.randomUUID() + "\",\"type\":\"CARD_PURCHASE_BLOCKED\",\"data\":"
                + "{\"customerId\":" + customer + ",\"amount\":25.00,\"accountEnding\":\"4242\","
                + "\"reason\":\"Online purchases are turned off for this card.\"}}");
        transactionEmails.sendPending();

        SimpleMailMessage message = emailsTo(email).getFirst();
        assertThat(message.getSubject()).isEqualTo("A purchase of 25.00 on your card ending 4242 was refused");
        assertThat(message.getText()).contains("Online purchases are turned off for this card.",
                "freeze the card in the app now");
    }

    @Test
    void eachKindOfMovementIsWordedCorrectly() throws Exception {
        String email = uniqueEmail();
        long customer = createCustomer(email);

        deliver("MONEY_WITHDRAWN", customer, "1.50", "2.00");
        deliver("TRANSFER_SENT", customer, "3.00", "4.00");
        deliver("TRANSFER_RECEIVED", customer, "5.00", "6.00");
        deliver("LOAN_PAID_OUT", customer, "1000.00", "1006.00");
        deliver("LOAN_REPAYMENT_TAKEN", customer, "87.69", "918.31");
        deliver("LOAN_PAYMENT_NOT_TAKEN", customer, "87.69", "50.00");
        deliver("CARD_PAYMENT_TAKEN", customer, "42.50", "875.81");

        assertThat(emailsTo(email)).extracting(SimpleMailMessage::getSubject).containsExactlyInAnyOrder(
                "Withdrawal of 1.50 from your account ending 7265",
                "Transfer of 3.00 from your account ending 7265",
                "Transfer of 5.00 to your account ending 7265",
                "Loan of 1,000.00 paid into your account ending 7265",
                "Loan repayment of 87.69 from your account ending 7265",
                "Loan payment of 87.69 could not be taken from your account ending 7265",
                "Card payment of 42.50 from your account ending 7265");
    }

    @Test
    void aCardPurchaseEmailSaysWhatIsOwedOnTheCard() throws Exception {
        String email = uniqueEmail();
        long customer = createCustomer(email);

        // The shape account-service publishes: a card has no balance, only what is owed on it.
        transactionEmails.handle("{\"eventId\":\"" + UUID.randomUUID() + "\",\"type\":\"CARD_PURCHASE\",\"data\":"
                + "{\"customerId\":" + customer + ",\"amount\":100,\"owedAfter\":100.00,\"accountEnding\":\"5066\"}}");
        transactionEmails.sendPending();

        assertThat(emailsTo(email)).singleElement().satisfies(message -> {
            assertThat(message.getSubject()).isEqualTo("Card purchase of 100.00 on your card ending 5066");
            assertThat(message.getText()).contains("Now owed on the card: 100.00").doesNotContain("New balance");
        });
    }

    @Test
    void aCardNearItsLimitEmailsAWarning() throws Exception {
        String email = uniqueEmail();
        long customer = createCustomer(email);

        transactionEmails.handle("{\"eventId\":\"" + UUID.randomUUID() + "\",\"type\":\"CARD_LIMIT_NEARLY_REACHED\","
                + "\"data\":{\"customerId\":" + customer + ",\"amount\":800.00,\"creditLimit\":1000.00,"
                + "\"accountEnding\":\"5066\"}}");
        transactionEmails.sendPending();

        assertThat(emailsTo(email)).singleElement().satisfies(message -> {
            assertThat(message.getSubject()).isEqualTo("You now owe 800.00 on your card ending 5066, close to its limit");
            assertThat(message.getText()).contains("The card's limit is 1,000.00.");
        });
    }

    @Test
    void aSpendingAlertIsEmailedEvenWithTransactionEmailsTurnedOff() throws Exception {
        String email = uniqueEmail();
        long customer = createCustomer(email);
        setTransactionEmails(asStaff(put("/api/customers/{id}/transaction-emails", customer)), false);

        // The shape account-service publishes: amount is what has gone out this month so far.
        transactionEmails.handle("{\"eventId\":\"" + UUID.randomUUID() + "\",\"type\":\"SPENDING_ALERT_PASSED\","
                + "\"data\":{\"customerId\":" + customer + ",\"amount\":1250.40,\"alertAmount\":1000.00,"
                + "\"accountEnding\":\"7265\"}}");
        transactionEmails.sendPending();

        assertThat(emailsTo(email)).singleElement().satisfies(message -> {
            assertThat(message.getSubject()).isEqualTo("You have spent 1,250.40 this month from your account ending 7265");
            assertThat(message.getText()).contains("more than the 1,000.00 you asked to be told about")
                    .contains("Payments still go through as normal.").doesNotContain("New balance");
        });
    }

    @Test
    void budgetMessagesAreEmailedEvenWithTransactionEmailsTurnedOff() throws Exception {
        String email = uniqueEmail();
        long customer = createCustomer(email);
        setTransactionEmails(asStaff(put("/api/customers/{id}/transaction-emails", customer)), false);

        // The shape account-service publishes: amount is this month's spending on the category.
        transactionEmails.handle("{\"eventId\":\"" + UUID.randomUUID() + "\",\"type\":\"BUDGET_NEARLY_USED\","
                + "\"data\":{\"customerId\":" + customer + ",\"amount\":245.10,\"budget\":300.00,"
                + "\"category\":\"GROCERIES\",\"accountEnding\":\"7265\"}}");
        transactionEmails.handle("{\"eventId\":\"" + UUID.randomUUID() + "\",\"type\":\"BUDGET_PASSED\","
                + "\"data\":{\"customerId\":" + customer + ",\"amount\":1310.00,\"budget\":1200.00,"
                + "\"category\":\"EATING_OUT\",\"accountEnding\":\"7265\"}}");
        transactionEmails.sendPending();

        assertThat(emailsTo(email)).extracting(message -> message.getSubject()).containsExactlyInAnyOrder(
                "You have used most of your Groceries budget on your account ending 7265",
                "You are over your Eating out budget on your account ending 7265");
        assertThat(emailsTo(email)).anySatisfy(message -> assertThat(message.getText())
                .contains("Spent on Eating out this month: 1,310.00 of 1,200.00.")
                .contains("Payments still go through as normal."));
    }

    @Test
    void aFlaggedPaymentIsEmailedEvenWithTransactionEmailsTurnedOff() throws Exception {
        String email = uniqueEmail();
        long customer = createCustomer(email);
        setTransactionEmails(asStaff(put("/api/customers/{id}/transaction-emails", customer)), false);

        transactionEmails.handle("{\"eventId\":\"" + UUID.randomUUID() + "\",\"type\":\"PAYMENT_FLAGGED\","
                + "\"data\":{\"customerId\":" + customer + ",\"amount\":900.00,\"accountEnding\":\"2277\","
                + "\"reasons\":[\"LARGE_AMOUNT\"]}}");
        transactionEmails.sendPending();

        assertThat(emailsTo(email)).singleElement().satisfies(message -> {
            assertThat(message.getSubject()).isEqualTo("Was this you? A transfer of 900.00 from your account ending 2277");
            assertThat(message.getText()).contains("If you made it, there is nothing to do.")
                    .contains("tell us through Help").doesNotContain("LARGE_AMOUNT");
        });
    }

    @Test
    void theMonthlySummaryListsEachAccountAndFollowsTheTransactionEmailsSetting() throws Exception {
        String email = uniqueEmail();
        long customer = createCustomer(email);
        String summary = "{\"type\":\"MONTHLY_SUMMARY\",\"data\":{\"customerId\":" + customer
                + ",\"month\":\"2026-11\",\"moneyIn\":2500.00,\"moneyOut\":1834.55,\"accounts\":["
                + "{\"accountEnding\":\"2277\",\"type\":\"CHECKING\",\"moneyIn\":2500.00,\"moneyOut\":1734.55,"
                + "\"closingBalance\":1265.45},"
                + "{\"accountEnding\":\"9012\",\"type\":\"SAVINGS\",\"moneyIn\":0,\"moneyOut\":100.00,"
                + "\"closingBalance\":4000.00}]}}";

        transactionEmails.handle("{\"eventId\":\"" + UUID.randomUUID() + "\"," + summary.substring(1));
        transactionEmails.sendPending();

        assertThat(emailsTo(email)).singleElement().satisfies(message -> {
            assertThat(message.getSubject()).isEqualTo("Your summary for November 2026");
            assertThat(message.getText())
                    .contains("Checking account ending 2277: in 2,500.00, out 1,734.55, balance at the end of the month 1,265.45")
                    .contains("Savings account ending 9012: in 0.00, out 100.00, balance at the end of the month 4,000.00")
                    .contains("In total: 2,500.00 in and 1,834.55 out.");
        });

        setTransactionEmails(asStaff(put("/api/customers/{id}/transaction-emails", customer)), false);
        transactionEmails.handle("{\"eventId\":\"" + UUID.randomUUID() + "\"," + summary.substring(1));
        transactionEmails.sendPending();
        assertThat(emailsTo(email)).hasSize(1);
    }

    @Test
    void aSignInFromANewDeviceIsEmailedEvenWithTransactionEmailsTurnedOff() throws Exception {
        String email = uniqueEmail();
        long customer = createCustomer(email);
        setTransactionEmails(asStaff(put("/api/customers/{id}/transaction-emails", customer)), false);

        transactionEmails.handle(newDeviceEvent(customer));
        transactionEmails.sendPending();

        assertThat(emailsTo(email)).singleElement().satisfies(message -> {
            assertThat(message.getSubject()).isEqualTo("New sign-in to your account from Safari on iPhone");
            assertThat(message.getText()).contains("Network: Tailscale")
                    .contains("If this was you, there is nothing to do.")
                    .contains("change your password now, then open Devices in the app");
        });
    }

    @Test
    void cardsBeingFrozenOrUnfrozenAreEmailedEvenWithTransactionEmailsTurnedOff() throws Exception {
        String email = uniqueEmail();
        long customer = createCustomer(email);
        setTransactionEmails(asStaff(put("/api/customers/{id}/transaction-emails", customer)), false);

        // The shapes account-service publishes.
        transactionEmails.handle(cardEvent("CARD_FROZEN", "CUSTOMER", "\"customerId\":" + customer + ",\"cardEnding\":\"4821\""));
        transactionEmails.handle(cardEvent("CARD_UNFROZEN", "STAFF", "\"customerId\":" + customer + ",\"cardEnding\":\"4821\""));
        transactionEmails.sendPending();

        assertThat(emailsTo(email)).extracting(SimpleMailMessage::getSubject).containsExactlyInAnyOrder(
                "Your card ending 4821 was frozen", "Your card ending 4821 was unfrozen");
        assertThat(emailsTo(email)).filteredOn(message -> message.getSubject().endsWith("unfrozen")).singleElement()
                .satisfies(message -> assertThat(message.getText())
                        .contains("freeze it again in the app straight away")
                        .contains("This was done by bank staff."));
        assertThat(emailsTo(email)).filteredOn(message -> message.getSubject().endsWith(" frozen")).singleElement()
                .satisfies(message -> assertThat(message.getText()).contains("You can still pay it.")
                        .doesNotContain("bank staff"));
    }

    @Test
    void aReplacedCardIsEmailedEvenWithTransactionEmailsTurnedOff() throws Exception {
        String email = uniqueEmail();
        long customer = createCustomer(email);
        setTransactionEmails(asStaff(put("/api/customers/{id}/transaction-emails", customer)), false);

        // The shape account-service publishes.
        transactionEmails.handle(cardEvent("CARD_REPLACED", "CUSTOMER", "\"customerId\":" + customer
                + ",\"oldCardEnding\":\"4821\",\"cardEnding\":\"0937\",\"reason\":\"STOLEN\""));
        transactionEmails.sendPending();

        assertThat(emailsTo(email)).singleElement().satisfies(message -> {
            assertThat(message.getSubject()).isEqualTo("Your card ending 4821 was replaced by a new card ending 0937");
            assertThat(message.getText()).contains("The card ending 4821 was reported stolen and can never be used again.")
                    .contains("what you owe and your statements moved to it")
                    .contains("If you did not ask for this, contact the bank through Help")
                    .doesNotContain("bank staff");
        });
    }

    @Test
    void freezingAllCardsIsOneMessageNotOnePerCard() throws Exception {
        long customer = createCustomer();

        notifications.handle(cardEvent("CARD_FROZEN", "CUSTOMER",
                "\"customerId\":" + customer + ",\"cardEnding\":\"1111\",\"together\":true"));
        notifications.handle(cardEvent("CARD_FROZEN", "CUSTOMER",
                "\"customerId\":" + customer + ",\"cardEnding\":\"2222\",\"together\":true"));
        notifications.handle(cardEvent("ALL_CARDS_FROZEN", "CUSTOMER",
                "\"customerId\":" + customer + ",\"cardEndings\":[\"1111\",\"2222\"]"));

        mockMvc.perform(asCustomer(customer, get("/api/notifications")))
                .andExpect(jsonPath("$.unread").value(1))
                .andExpect(jsonPath("$.latest[0].title").value("All your cards were frozen (ending 1111, 2222)"))
                .andExpect(jsonPath("$.latest[0].detail").value(
                        "Purchases on them are refused until you unfreeze them. You can still pay them."));
    }

    private static String cardEvent(String type, String actorRole, String data) {
        return "{\"eventId\":\"" + UUID.randomUUID() + "\",\"type\":\"" + type + "\",\"actorRole\":\"" + actorRole
                + "\",\"data\":{" + data + "}}";
    }

    @Test
    void theCustomerAskedToPayIsEmailedAndADeclineShowsUnderTheAskersBell() throws Exception {
        String email = uniqueEmail();
        long asked = createCustomer(email);
        long asker = createCustomer();

        // The shapes account-service publishes. Names and notes stay out of events.
        transactionEmails.handle("{\"eventId\":\"" + UUID.randomUUID() + "\",\"type\":\"MONEY_REQUESTED\",\"data\":"
                + "{\"customerId\":" + asked + ",\"requesterCustomerId\":" + asker + ",\"amount\":25.50}}");
        transactionEmails.sendPending();
        notifications.handle("{\"eventId\":\"" + UUID.randomUUID() + "\",\"type\":\"MONEY_REQUEST_DECLINED\",\"data\":"
                + "{\"customerId\":" + asker + ",\"amount\":25.50}}");

        assertThat(emailsTo(email)).singleElement().satisfies(message -> {
            assertThat(message.getSubject()).isEqualTo("You have been asked to pay 25.50");
            assertThat(message.getText()).contains("Open the app to see who is asking, then pay or decline it.");
        });
        mockMvc.perform(asCustomer(asker, get("/api/notifications")))
                .andExpect(jsonPath("$.latest[0].title").value("Your request for 25.50 was declined"))
                .andExpect(jsonPath("$.latest[0].detail").value("No money was sent."));
    }

    private static String newDeviceEvent(long customer) {
        // The shape auth-service publishes.
        return "{\"eventId\":\"" + UUID.randomUUID() + "\",\"type\":\"NEW_DEVICE_SIGNED_IN\",\"data\":"
                + "{\"customerId\":" + customer + ",\"browser\":\"Safari on iPhone\",\"network\":\"Tailscale\"}}";
    }

    @Test
    void aCardStatementEmailGivesTheMinimumPaymentAndOnlyComesWhenSomethingIsOwed() throws Exception {
        String email = uniqueEmail();
        long customer = createCustomer(email);

        transactionEmails.handle("{\"eventId\":\"" + UUID.randomUUID() + "\",\"type\":\"CARD_STATEMENT\",\"data\":"
                + "{\"customerId\":" + customer + ",\"amount\":0.00,\"interest\":0.00,\"minimumPayment\":0.00,"
                + "\"dueOn\":\"2026-12-22\",\"accountEnding\":\"5066\"}}");
        transactionEmails.handle("{\"eventId\":\"" + UUID.randomUUID() + "\",\"type\":\"CARD_STATEMENT\",\"data\":"
                + "{\"customerId\":" + customer + ",\"amount\":152.49,\"interest\":2.49,\"minimumPayment\":25.00,"
                + "\"dueOn\":\"2026-12-22\",\"accountEnding\":\"5066\"}}");
        transactionEmails.sendPending();

        assertThat(emailsTo(email)).singleElement().satisfies(message -> {
            assertThat(message.getSubject()).isEqualTo("Your statement: 152.49 owed on your card ending 5066");
            assertThat(message.getText()).contains("Interest added: 2.49")
                    .contains("Minimum payment: 25.00, due by 2026-12-22");
        });
    }

    @Test
    void noEmailIsSentWhenStaffHaveTurnedThemOff() throws Exception {
        String email = uniqueEmail();
        long customer = createCustomer(email);
        setTransactionEmails(asStaff(put("/api/customers/{id}/transaction-emails", customer)), false);

        deliver("MONEY_DEPOSITED", customer, "1.00", "1.00");

        assertThat(emailsTo(email)).isEmpty();
    }

    @Test
    void aRepeatedEventSendsOneEmail() throws Exception {
        String email = uniqueEmail();
        long customer = createCustomer(email);
        String event = moneyEvent(UUID.randomUUID().toString(), "MONEY_DEPOSITED", customer, "1.00", "1.00");

        transactionEmails.handle(event);
        transactionEmails.handle(event);
        transactionEmails.sendPending();
        transactionEmails.handle(event);
        transactionEmails.sendPending();

        assertThat(emailsTo(email)).hasSize(1);
    }

    @Test
    void otherEventsAndUnreadableOnesSendNothing() {
        long before = jdbc.queryForObject("select count(*) from transaction_emails", Long.class);

        transactionEmails.handle("{\"eventId\":\"a\",\"type\":\"CUSTOMER_CREATED\",\"data\":{}}");
        transactionEmails.handle("{\"eventId\":\"b\",\"type\":\"MONEY_DEPOSITED\",\"data\":{\"amount\":1.00}}");
        transactionEmails.handle(moneyEvent("c", "MONEY_DEPOSITED", Long.MAX_VALUE, "1.00", "1.00"));
        transactionEmails.handle("not json");

        assertThat(jdbc.queryForObject("select count(*) from transaction_emails", Long.class)).isEqualTo(before);
    }

    @Test
    void anEmailThatFailsIsTriedAgainLater() throws Exception {
        String email = uniqueEmail();
        long customer = createCustomer(email);
        doThrow(new MailSendException("down")).doNothing()
                .when(mail).send(org.mockito.ArgumentMatchers.argThat((SimpleMailMessage m) -> m != null && m.getTo()[0].equals(email)));
        String eventId = UUID.randomUUID().toString();
        transactionEmails.handle(moneyEvent(eventId, "MONEY_DEPOSITED", customer, "1.00", "1.00"));

        transactionEmails.sendPending();
        assertThat(sentAt(eventId)).isNull();

        // Not retried before its time.
        transactionEmails.sendPending();
        assertThat(emailsTo(email)).hasSize(1);

        jdbc.update("update transaction_emails set next_attempt_at = now() where event_id = ?", eventId);
        transactionEmails.sendPending();
        assertThat(sentAt(eventId)).isNotNull();
    }

    @Test
    void anEmailIsAbandonedAfterTooManyFailures() throws Exception {
        String email = uniqueEmail();
        long customer = createCustomer(email);
        String eventId = UUID.randomUUID().toString();
        transactionEmails.handle(moneyEvent(eventId, "MONEY_DEPOSITED", customer, "1.00", "1.00"));
        jdbc.update("update transaction_emails set attempts = 10 where event_id = ?", eventId);

        transactionEmails.sendPending();

        assertThat(emailsTo(email)).isEmpty();
    }

    private ResultActions setTransactionEmails(MockHttpServletRequestBuilder request, boolean enabled) throws Exception {
        return mockMvc.perform(request.contentType(MediaType.APPLICATION_JSON).content("{\"enabled\": " + enabled + "}"));
    }

    private boolean emailsEnabled(long customer) {
        return jdbc.queryForObject("select transaction_emails_enabled from customers where id = ?", Boolean.class, customer);
    }

    private java.sql.Timestamp sentAt(String eventId) {
        return jdbc.queryForObject("select sent_at from transaction_emails where event_id = ?", java.sql.Timestamp.class, eventId);
    }

    // Notifications: the bell in the app.

    @Test
    void aDepositShowsInTheCustomersNotificationsWordedLikeTheEmail() throws Exception {
        long customer = createCustomer();

        notifications.handle(moneyEvent(UUID.randomUUID().toString(), "MONEY_DEPOSITED", customer, "1234.50", "2000.00"));

        mockMvc.perform(asCustomer(customer, get("/api/notifications")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.unread").value(1))
                .andExpect(jsonPath("$.latest[0].title").value("Deposit of 1,234.50 to your account ending 7265"))
                .andExpect(jsonPath("$.latest[0].detail").value("New balance: 2,000.00"))
                .andExpect(jsonPath("$.latest[0].read").value(false));
    }

    @Test
    void aSignInFromANewDeviceShowsUnderTheBell() throws Exception {
        long customer = createCustomer();

        notifications.handle(newDeviceEvent(customer));

        mockMvc.perform(asCustomer(customer, get("/api/notifications")))
                .andExpect(jsonPath("$.unread").value(1))
                .andExpect(jsonPath("$.latest[0].type").value("NEW_DEVICE_SIGNED_IN"))
                .andExpect(jsonPath("$.latest[0].title").value("New sign-in to your account from Safari on iPhone"))
                .andExpect(jsonPath("$.latest[0].detail").value(org.hamcrest.Matchers.startsWith(
                        "Network: Tailscale\nIf this was you, there is nothing to do.")));
    }

    @Test
    void notificationsAreShownEvenWithTransactionEmailsTurnedOff() throws Exception {
        long customer = createCustomer();
        setTransactionEmails(asStaff(put("/api/customers/{id}/transaction-emails", customer)), false)
                .andExpect(status().isOk());

        notifications.handle(moneyEvent(UUID.randomUUID().toString(), "MONEY_WITHDRAWN", customer, "5.00", "1.00"));

        mockMvc.perform(asCustomer(customer, get("/api/notifications"))).andExpect(jsonPath("$.unread").value(1));
    }

    @Test
    void eachCustomerOnlySeesTheirOwnAndStaffHaveNone() throws Exception {
        long ada = createCustomer();
        long grace = createCustomer();
        notifications.handle(moneyEvent(UUID.randomUUID().toString(), "MONEY_DEPOSITED", ada, "5.00", "5.00"));

        mockMvc.perform(asCustomer(grace, get("/api/notifications")))
                .andExpect(jsonPath("$.unread").value(0))
                .andExpect(jsonPath("$.latest").isEmpty());
        mockMvc.perform(asStaff(get("/api/notifications"))).andExpect(status().isForbidden());
    }

    @Test
    void markingAsReadLeavesOnesThatArrivedSinceUnread() throws Exception {
        long customer = createCustomer();
        notifications.handle(moneyEvent(UUID.randomUUID().toString(), "MONEY_DEPOSITED", customer, "1.00", "1.00"));
        notifications.handle(moneyEvent(UUID.randomUUID().toString(), "MONEY_DEPOSITED", customer, "2.00", "3.00"));
        Number newest = JsonPath.read(mockMvc.perform(asCustomer(customer, get("/api/notifications")))
                .andReturn().getResponse().getContentAsString(), "$.latest[0].id");
        notifications.handle(moneyEvent(UUID.randomUUID().toString(), "MONEY_DEPOSITED", customer, "4.00", "7.00"));

        mockMvc.perform(asCustomer(customer, post("/api/notifications/read"))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"upToId\": " + newest + "}"))
                .andExpect(status().isNoContent());

        mockMvc.perform(asCustomer(customer, get("/api/notifications")))
                .andExpect(jsonPath("$.unread").value(1))
                .andExpect(jsonPath("$.latest[0].title").value("Deposit of 4.00 to your account ending 7265"))
                .andExpect(jsonPath("$.latest[0].read").value(false))
                .andExpect(jsonPath("$.latest[1].read").value(true));
    }

    @Test
    void anotherCustomersNotificationsCannotBeMarkedRead() throws Exception {
        long ada = createCustomer();
        long grace = createCustomer();
        notifications.handle(moneyEvent(UUID.randomUUID().toString(), "MONEY_DEPOSITED", ada, "5.00", "5.00"));

        mockMvc.perform(asCustomer(grace, post("/api/notifications/read"))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"upToId\": " + Long.MAX_VALUE + "}"))
                .andExpect(status().isNoContent());

        mockMvc.perform(asCustomer(ada, get("/api/notifications"))).andExpect(jsonPath("$.unread").value(1));
    }

    @Test
    void aRepeatedEventShowsOnceAndOneForADeletedCustomerIsIgnored() throws Exception {
        long customer = createCustomer();
        String event = moneyEvent(UUID.randomUUID().toString(), "MONEY_DEPOSITED", customer, "5.00", "5.00");

        notifications.handle(event);
        notifications.handle(event);
        notifications.handle(moneyEvent(UUID.randomUUID().toString(), "MONEY_DEPOSITED", Long.MAX_VALUE, "5.00", "5.00"));
        notifications.handle("{\"type\":\"CUSTOMER_CREATED\",\"data\":{}}");
        notifications.handle("not json");

        mockMvc.perform(asCustomer(customer, get("/api/notifications"))).andExpect(jsonPath("$.unread").value(1));
        assertThat(jdbc.queryForObject("select count(*) from notifications where customer_id = ?", Long.class,
                Long.MAX_VALUE)).isZero();
    }

    @Test
    void deletingACustomerRemovesTheirNotifications() throws Exception {
        long customer = createCustomer();
        notifications.handle(moneyEvent(UUID.randomUUID().toString(), "MONEY_DEPOSITED", customer, "5.00", "5.00"));

        mockMvc.perform(asStaff(delete("/api/customers/{id}", customer))).andExpect(status().isNoContent());

        assertThat(jdbc.queryForObject("select count(*) from notifications where customer_id = ?", Long.class,
                customer)).isZero();
    }

    private static MockHttpServletRequestBuilder asCustomer(long customer, MockHttpServletRequestBuilder request) {
        return as(gateway.forUser(customer + 1000, "CUSTOMER", customer), request);
    }

    private void deliver(String type, long customer, String amount, String balance) {
        transactionEmails.handle(moneyEvent(UUID.randomUUID().toString(), type, customer, amount, balance));
        transactionEmails.sendPending();
    }

    /** The same shape account-service publishes. */
    private static String moneyEvent(String eventId, String type, long customer, String amount, String balance) {
        return "{\"eventId\":\"" + eventId + "\",\"type\":\"" + type + "\",\"data\":{\"amount\":" + amount
                + ",\"balanceAfter\":" + balance + ",\"customerId\":" + customer + ",\"accountEnding\":\"7265\"}}";
    }

    private List<SimpleMailMessage> emailsTo(String email) {
        return org.mockito.Mockito.mockingDetails(mail).getInvocations().stream()
                .filter(invocation -> invocation.getMethod().getName().equals("send"))
                .map(invocation -> (Object) invocation.getArgument(0))
                .filter(SimpleMailMessage.class::isInstance).map(SimpleMailMessage.class::cast)
                .filter(message -> message.getTo()[0].equals(email))
                .toList();
    }

    private MockHttpServletRequestBuilder asStaff(MockHttpServletRequestBuilder request) {
        return as(gateway.forUser(0L, "STAFF", null), request);
    }

    private static MockHttpServletRequestBuilder as(String token, MockHttpServletRequestBuilder request) {
        return request.header(HttpHeaders.AUTHORIZATION, "Bearer " + token);
    }

    @Test
    void aTransferCodeIsEmailedStraightAwayOnlyWhenAnotherServiceAsks() throws Exception {
        String email = uniqueEmail();
        long customer = createCustomer(email);
        String body = "{\"code\": \"482913\", \"amount\": 800.00, \"toAccountNumber\": \"123456789012\", \"minutes\": 10}";

        mockMvc.perform(asStaff(post("/internal/customers/{id}/transfer-codes", customer))
                .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isForbidden());
        mockMvc.perform(as(tokens.forThisService(), post("/internal/customers/{id}/transfer-codes", customer))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sentTo").value(email.charAt(0) + "***@example.com"));

        assertThat(emailsTo(email)).singleElement().satisfies(message -> {
            assertThat(message.getSubject()).isEqualTo("Your code to send 800.00: 482913");
            assertThat(message.getText()).contains("to the account ending 9012").contains("It works once, for 10 minutes");
        });
        assertThat(jdbc.queryForObject("select count(*) from notifications where customer_id = ?", Integer.class,
                customer)).as("not a notification").isZero();
    }

    @Test
    void overdraftsAndTheirInterestAreExplained() throws Exception {
        String email = uniqueEmail();
        long customer = createCustomer(email);

        transactionEmails.handle("{\"eventId\":\"" + UUID.randomUUID() + "\",\"type\":\"OVERDRAFT_LIMIT_SET\","
                + "\"data\":{\"customerId\":" + customer + ",\"overdraftLimit\":500.00,\"accountEnding\":\"2277\"}}");
        transactionEmails.handle("{\"eventId\":\"" + UUID.randomUUID() + "\",\"type\":\"OVERDRAFT_INTEREST_CHARGED\","
                + "\"data\":{\"customerId\":" + customer + ",\"amount\":3.21,\"balanceAfter\":-153.21,"
                + "\"accountEnding\":\"2277\"}}");
        transactionEmails.sendPending();

        assertThat(emailsTo(email)).extracting(message -> message.getSubject()).containsExactlyInAnyOrder(
                "Your account ending 2277 now has an overdraft of 500.00",
                "Overdraft interest of 3.21 taken from your account ending 2277");
        assertThat(emailsTo(email)).anySatisfy(message -> assertThat(message.getText())
                .contains("New balance: -153.21"));
    }

    @Test
    void aChangedTransferLimitIsAlwaysEmailedAndSaysWhoChangedIt() throws Exception {
        String email = uniqueEmail();
        long customer = createCustomer(email);
        setTransactionEmails(asStaff(put("/api/customers/{id}/transaction-emails", customer)), false);

        transactionEmails.handle("{\"eventId\":\"" + UUID.randomUUID() + "\",\"type\":\"TRANSFER_LIMIT_CHANGED\","
                + "\"actorRole\":\"STAFF\",\"data\":{\"customerId\":" + customer + ",\"change\":\"TODAY_ONLY\","
                + "\"dailyLimit\":5000.00,\"usualLimit\":1000.00}}");
        transactionEmails.handle("{\"eventId\":\"" + UUID.randomUUID() + "\",\"type\":\"TRANSFER_LIMIT_CHANGED\","
                + "\"actorRole\":\"CUSTOMER\",\"data\":{\"customerId\":" + customer + ",\"change\":\"OWN_LIMIT\","
                + "\"dailyLimit\":200.00,\"usualLimit\":200.00}}");
        transactionEmails.sendPending();

        assertThat(emailsTo(email)).extracting(message -> message.getSubject()).containsExactlyInAnyOrder(
                "Your daily transfer limit is 5,000.00 for today",
                "You lowered your daily transfer limit to 200.00");
        assertThat(emailsTo(email)).anySatisfy(message -> assertThat(message.getText())
                .contains("From tomorrow it is 1,000.00 again.").contains("This was changed by bank staff."));
        assertThat(emailsTo(email)).anySatisfy(message -> assertThat(message.getText())
                .contains("You changed this in the app."));
    }

    @Test
    void aMessageFromTheBankIsAlwaysEmailedWithoutWhatItSays() throws Exception {
        String email = uniqueEmail();
        long customer = createCustomer(email);
        setTransactionEmails(asStaff(put("/api/customers/{id}/transaction-emails", customer)), false);

        transactionEmails.handle("{\"eventId\":\"" + UUID.randomUUID() + "\",\"type\":\"HELP_REQUEST_OPENED\","
                + "\"data\":{\"customerId\":" + customer + ",\"fromBank\":true}}");
        transactionEmails.handle("{\"eventId\":\"" + UUID.randomUUID() + "\",\"type\":\"HELP_MESSAGE_SENT\","
                + "\"data\":{\"customerId\":" + customer + ",\"fromBank\":true}}");
        // What the customer writes themselves is not sent back to them.
        transactionEmails.handle("{\"eventId\":\"" + UUID.randomUUID() + "\",\"type\":\"HELP_MESSAGE_SENT\","
                + "\"data\":{\"customerId\":" + customer + ",\"fromBank\":false}}");
        transactionEmails.sendPending();

        assertThat(emailsTo(email)).extracting(message -> message.getSubject()).containsExactlyInAnyOrder(
                "You have a new message from the bank", "The bank replied to your message");
        assertThat(emailsTo(email)).allSatisfy(message -> assertThat(message.getText())
                .contains("Open Help in the app to read it."));
    }

    @Test
    void aDownloadOfTheCustomersDataIsAlwaysEmailed() throws Exception {
        String email = uniqueEmail();
        long customer = createCustomer(email);
        setTransactionEmails(asStaff(put("/api/customers/{id}/transaction-emails", customer)), false);

        transactionEmails.handle("{\"eventId\":\"" + UUID.randomUUID() + "\",\"type\":\"PERSONAL_DATA_DOWNLOADED\","
                + "\"data\":{\"customerId\":" + customer + "}}");
        transactionEmails.sendPending();

        assertThat(emailsTo(email)).singleElement().satisfies(message -> {
            assertThat(message.getSubject()).isEqualTo("A copy of your data was downloaded");
            assertThat(message.getText()).contains("change your password now");
        });
    }

    @Test
    void childrensAccountsAreExplainedAndTheImportantPartsAlwaysEmailed() throws Exception {
        String email = uniqueEmail();
        long customer = createCustomer(email);
        setTransactionEmails(asStaff(put("/api/customers/{id}/transaction-emails", customer)), false);

        transactionEmails.handle("{\"eventId\":\"" + UUID.randomUUID() + "\",\"type\":\"CHILD_LINKED\","
                + "\"actorRole\":\"STAFF\",\"data\":{\"customerId\":" + customer + ",\"parentCustomerId\":1}}");
        transactionEmails.handle("{\"eventId\":\"" + UUID.randomUUID() + "\",\"type\":\"POCKET_MONEY_MISSED\","
                + "\"data\":{\"customerId\":" + customer + ",\"childCustomerId\":2,\"amount\":10.00,"
                + "\"problem\":\"Not enough money in the account ending 1234 on 2026-12-26.\"}}");
        transactionEmails.handle("{\"eventId\":\"" + UUID.randomUUID() + "\",\"type\":\"TRANSFER_LIMIT_CHANGED\","
                + "\"actorRole\":\"CUSTOMER\",\"data\":{\"customerId\":" + customer + ",\"change\":\"PARENT_LIMIT\","
                + "\"dailyLimit\":50.00,\"usualLimit\":50.00}}");
        // Pocket money paid is like a transfer: not emailed with transaction emails off.
        transactionEmails.handle("{\"eventId\":\"" + UUID.randomUUID() + "\",\"type\":\"POCKET_MONEY_PAID\","
                + "\"data\":{\"customerId\":" + customer + ",\"parentCustomerId\":1,\"amount\":10.00}}");
        transactionEmails.sendPending();

        assertThat(emailsTo(email)).extracting(message -> message.getSubject()).containsExactlyInAnyOrder(
                "Your parent or guardian can now see your accounts",
                "Pocket money of 10.00 was not paid",
                "Your parent or guardian set your daily transfer limit to 50.00");
        assertThat(emailsTo(email)).anySatisfy(message -> assertThat(message.getText())
                .contains("Not enough money in the account ending 1234"));
        assertThat(emailsTo(email)).anySatisfy(message -> assertThat(message.getText())
                .contains("They can't move your money."));
        assertThat(emailsTo(email)).anySatisfy(message -> assertThat(message.getText())
                .contains("Your parent or guardian changed this in the app."));
    }

    @Test
    void fixedDepositsAreExplainedWhenOpenedAndPaidOut() throws Exception {
        String email = uniqueEmail();
        long customer = createCustomer(email);

        transactionEmails.handle("{\"eventId\":\"" + UUID.randomUUID() + "\",\"type\":\"FIXED_DEPOSIT_OPENED\","
                + "\"data\":{\"customerId\":" + customer + ",\"amount\":1000.00,\"balanceAfter\":50.00,"
                + "\"accountEnding\":\"2277\",\"maturesOn\":\"2027-06-16\"}}");
        transactionEmails.handle("{\"eventId\":\"" + UUID.randomUUID() + "\",\"type\":\"FIXED_DEPOSIT_PAID_OUT\","
                + "\"data\":{\"customerId\":" + customer + ",\"amount\":1002.00,\"principal\":1000.00,"
                + "\"interest\":2.00,\"early\":true,\"balanceAfter\":1052.00,\"accountEnding\":\"2277\"}}");
        transactionEmails.sendPending();

        assertThat(emailsTo(email)).hasSize(2)
                .anySatisfy(message -> {
                    assertThat(message.getSubject()).isEqualTo("Fixed deposit of 1,000.00 opened from your account ending 2277");
                    assertThat(message.getText()).contains("paid back with its interest on 2027-06-16");
                })
                .anySatisfy(message -> {
                    assertThat(message.getSubject())
                            .isEqualTo("Fixed deposit paid out: 1,002.00 into your account ending 2277");
                    assertThat(message.getText()).contains("You put in 1,000.00 and earned 2.00 in interest, at the lower"
                            + " rate for closing it early.").contains("New balance: 1,052.00");
                });
    }

    @Test
    void recurringDepositsAreExplainedFromStartToEnd() throws Exception {
        String email = uniqueEmail();
        long customer = createCustomer(email);
        String start = "\",\"data\":{\"customerId\":" + customer + ",\"accountEnding\":\"2277\",";

        transactionEmails.handle("{\"eventId\":\"" + UUID.randomUUID() + "\",\"type\":\"RECURRING_DEPOSIT_OPENED"
                + start + "\"amount\":500.00,\"balanceAfter\":50.00,\"months\":12,\"maturesOn\":\"2027-12-27\"}}");
        transactionEmails.handle("{\"eventId\":\"" + UUID.randomUUID() + "\",\"type\":\"RECURRING_DEPOSIT_NOT_TAKEN"
                + start + "\"amount\":500.00,\"missed\":false,\"lastTry\":\"2027-01-30\"}}");
        transactionEmails.handle("{\"eventId\":\"" + UUID.randomUUID() + "\",\"type\":\"RECURRING_DEPOSIT_PAID_OUT"
                + start + "\"amount\":1510.00,\"principal\":1500.00,\"interest\":10.00,\"early\":false,"
                + "\"balanceAfter\":1560.00}}");
        transactionEmails.sendPending();

        assertThat(emailsTo(email)).hasSize(3)
                .anySatisfy(message -> assertThat(message.getText())
                        .contains("The same is saved every month for 12 months").contains("on 2027-12-27"))
                .anySatisfy(message -> {
                    assertThat(message.getSubject()).isEqualTo(
                            "Recurring deposit payment of 500.00 could not be taken from your account ending 2277");
                    assertThat(message.getText()).contains("until the end of 2027-01-30");
                })
                .anySatisfy(message -> assertThat(message.getText())
                        .contains("You put in 1,500.00 and earned 10.00 in interest."));
    }

    @Test
    void aBillPaymentAndASweepSayWhereTheMoneyWent() throws Exception {
        String email = uniqueEmail();
        long customer = createCustomer(email);
        String data = "\",\"data\":{\"customerId\":" + customer + ",\"accountEnding\":\"2277\",\"amount\":75.50,"
                + "\"balanceAfter\":20.00";
        transactionEmails.handle("{\"eventId\":\"" + UUID.randomUUID() + "\",\"type\":\"BILL_PAID" + data
                + ",\"biller\":\"City Power\"}}");
        transactionEmails.handle("{\"eventId\":\"" + UUID.randomUUID() + "\",\"type\":\"AUTO_SWEEP_MOVED" + data + "}}");
        transactionEmails.sendPending();

        assertThat(emailsTo(email)).hasSize(2)
                .anySatisfy(message -> {
                    assertThat(message.getSubject()).isEqualTo("Bill payment of 75.50 from your account ending 2277");
                    assertThat(message.getText()).contains("Paid to: City Power").contains("New balance: 20.00");
                })
                .anySatisfy(message -> assertThat(message.getSubject())
                        .isEqualTo("Auto-sweep moved 75.50 to savings from your account ending 2277"));
    }

    @Test
    void aDormantAccountAndNewNomineesAreToldEvenWithTransactionEmailsOff() throws Exception {
        String email = uniqueEmail();
        long customer = createCustomer(email);
        jdbc.update("update customers set transaction_emails_enabled = false where id = ?", customer);
        String data = "\",\"data\":{\"customerId\":" + customer + ",\"accountEnding\":\"2277\",\"months\":24}}";
        transactionEmails.handle("{\"eventId\":\"" + UUID.randomUUID() + "\",\"type\":\"ACCOUNT_DORMANT" + data);
        transactionEmails.handle("{\"eventId\":\"" + UUID.randomUUID() + "\",\"type\":\"ACCOUNT_REACTIVATED" + data);
        transactionEmails.handle("{\"eventId\":\"" + UUID.randomUUID() + "\",\"type\":\"NOMINEES_CHANGED" + data);
        transactionEmails.sendPending();

        assertThat(emailsTo(email)).extracting(message -> message.getSubject()).containsExactlyInAnyOrder(
                "Your account ending 2277 is now dormant", "Your account ending 2277 can be used again",
                "The nominees of your account ending 2277 were removed");
    }

    @Test
    void statementsAreEmailedOnceAMonthToThoseWhoAskedForThem() throws Exception {
        String email = uniqueEmail();
        long customer = createCustomer(email);
        YearMonth last = YearMonth.now(ZoneOffset.UTC).minusMonths(1);
        when(mail.createMimeMessage()).thenAnswer(call -> new MimeMessage((Session) null));
        when(accountService.statements(customer, last)).thenReturn(List.of(
                new AccountServiceClient.Statement("statement-1.pdf", new byte[] {1}),
                new AccountServiceClient.Statement("statement-2.pdf", new byte[] {2})));

        mockMvc.perform(asStaff(statementEmails(customer, true))).andExpect(status().isForbidden());
        mockMvc.perform(asCustomer(customer + 1, statementEmails(customer, true))).andExpect(status().isForbidden());
        mockMvc.perform(asCustomer(customer, statementEmails(customer, true))).andExpect(status().isOk())
                .andExpect(jsonPath("$.statementEmailsEnabled").value(true));
        statementEmails.sendDue();
        assertThat(statementsTo(email)).as("starts with the month still going").isEmpty();

        jdbc.update("update customers set statement_emails_from = ? where id = ?", Date.valueOf(last.atDay(1)), customer);
        doThrow(new MailSendException("down")).doNothing().when(mail).send(any(MimeMessage.class));
        statementEmails.sendDue();
        assertThat(jdbc.queryForObject("select attempts from statement_emails where customer_id = ? and sent_at is null",
                Integer.class, customer)).isEqualTo(1);
        statementEmails.sendDue();
        statementEmails.sendDue();

        List<MimeMessage> tries = statementsTo(email);
        assertThat(tries).as("one failed, one sent, none again").hasSize(2);
        MimeMultipart parts = (MimeMultipart) tries.get(1).getContent();
        assertThat(parts.getCount()).as("the text and two PDFs").isEqualTo(3);
        assertThat(parts.getBodyPart(1).getFileName()).isEqualTo("statement-1.pdf");
        assertThat(tries.get(1).getSubject()).startsWith("Your statements for ");

        mockMvc.perform(asCustomer(customer, statementEmails(customer, false)))
                .andExpect(jsonPath("$.statementEmailsEnabled").value(false));
    }

    private static MockHttpServletRequestBuilder statementEmails(long customer, boolean enabled) {
        return put("/api/customers/{id}/statement-emails", customer).contentType(MediaType.APPLICATION_JSON)
                .content("{\"enabled\": " + enabled + "}");
    }

    private List<MimeMessage> statementsTo(String email) throws Exception {
        List<MimeMessage> found = new ArrayList<>();
        for (var invocation : org.mockito.Mockito.mockingDetails(mail).getInvocations()) {
            if (invocation.getMethod().getName().equals("send") && invocation.getArgument(0) instanceof MimeMessage message
                    && message.getAllRecipients()[0].toString().equals(email)) {
                found.add(message);
            }
        }
        return found;
    }

    @Test
    void aReportedPaymentIsConfirmedAndItsOutcomeTold() throws Exception {
        String email = uniqueEmail();
        long customer = createCustomer(email);
        jdbc.update("update customers set transaction_emails_enabled = false where id = ?", customer); // still sent

        for (String data : new String[] {"DISPUTE_OPENED\",\"data\":{\"reason\":\"NOT_ME\"",
                "DISPUTE_RESOLVED\",\"data\":{\"outcome\":\"REFUNDED\"",
                "DISPUTE_RESOLVED\",\"data\":{\"outcome\":\"REJECTED\""}) {
            transactionEmails.handle("{\"eventId\":\"" + UUID.randomUUID() + "\",\"type\":\"" + data
                    + ",\"customerId\":" + customer + ",\"amount\":120.00}}");
        }
        transactionEmails.sendPending();

        assertThat(emailsTo(email)).extracting(message -> message.getSubject()).containsExactlyInAnyOrder(
                "We are looking into the payment of 120.00 you reported",
                "The payment of 120.00 you reported was refunded",
                "The payment of 120.00 you reported was not refunded");
        assertThat(emailsTo(email)).anySatisfy(message -> assertThat(message.getText()).contains("freeze your cards"));
    }

    @Test
    void cashbackPaidInIsEmailed() throws Exception {
        String email = uniqueEmail();
        long customer = createCustomer(email);

        transactionEmails.handle("{\"eventId\":\"" + UUID.randomUUID() + "\",\"type\":\"CASHBACK_PAID\","
                + "\"data\":{\"customerId\":" + customer + ",\"amount\":1.53,\"balanceAfter\":101.53,"
                + "\"accountEnding\":\"2277\"}}");
        transactionEmails.sendPending();

        assertThat(emailsTo(email)).singleElement().satisfies(message -> {
            assertThat(message.getSubject()).isEqualTo("Card cashback of 1.53 paid into your account ending 2277");
            assertThat(message.getText()).contains("New balance: 101.53");
        });
    }

    @Test
    void staffKeepNotesAboutACustomerThatTheCustomerNeverSees() throws Exception {
        long customer = createCustomer();
        String note = "{\"text\": \" Called about a lost card. \", \"pinned\": false}";

        mockMvc.perform(as(gateway.forUser(1L, "CUSTOMER", customer), get("/api/customers/{id}/notes", customer)))
                .andExpect(status().isForbidden());
        mockMvc.perform(as(gateway.forUser(1L, "CUSTOMER", customer), post("/api/customers/{id}/notes", customer))
                .contentType(MediaType.APPLICATION_JSON).content(note)).andExpect(status().isForbidden());

        String first = mockMvc.perform(as(gateway.forUser(5L, "STAFF", null), post("/api/customers/{id}/notes", customer))
                        .contentType(MediaType.APPLICATION_JSON).content(note))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].text").value("Called about a lost card."))
                .andExpect(jsonPath("$[0].authorUserId").value(5))
                .andReturn().getResponse().getContentAsString();
        long firstId = ((Number) JsonPath.read(first, "$[0].id")).longValue();
        mockMvc.perform(asStaff(post("/api/customers/{id}/notes", customer)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\": \"Prefers email.\", \"pinned\": false}"))
                .andExpect(jsonPath("$[0].text").value("Prefers email."));
        mockMvc.perform(asStaff(put("/api/customers/{id}/notes/{note}/pinned", customer, firstId).param("pinned", "true")))
                .andExpect(jsonPath("$[0].id").value(firstId))
                .andExpect(jsonPath("$[0].pinned").value(true));
        mockMvc.perform(asStaff(post("/api/customers/{id}/notes", customer)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"text\": \"  \"}")).andExpect(status().isBadRequest());
        assertThat(jdbc.queryForObject("select count(*) from audit_log where action = 'CUSTOMER_NOTE_ADDED' and details like ?",
                Integer.class, "%lost card%")).as("the text stays out of the audit log").isZero();

        mockMvc.perform(asStaff(delete("/api/customers/{id}/notes/{note}", customer, firstId)))
                .andExpect(jsonPath("$.length()").value(1));
        mockMvc.perform(asStaff(delete("/api/customers/{id}/notes/{note}", customer, firstId)))
                .andExpect(status().isNotFound());
        mockMvc.perform(asStaff(get("/api/customers/{id}/notes", 987654321L))).andExpect(status().isNotFound());

        mockMvc.perform(asStaff(delete("/api/customers/{id}", customer))).andExpect(status().isNoContent());
        assertThat(jdbc.queryForObject("select count(*) from customer_notes where customer_id = ?", Integer.class,
                customer)).isZero();
    }

    @Test
    void staffFindACustomerByEmailIgnoringCase() throws Exception {
        String email = uniqueEmail();
        long customer = createCustomer(email);

        mockMvc.perform(asStaff(get("/api/customers").param("email", " " + email.toUpperCase() + " ")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].id").value(customer));
        mockMvc.perform(asStaff(get("/api/customers").param("email", "nobody-" + email)))
                .andExpect(jsonPath("$.page.totalElements").value(0));
    }

    private long createCustomer() throws Exception {
        return createCustomer(uniqueEmail());
    }

    private long createCustomer(String email) throws Exception {
        Number id = JsonPath.read(postCustomer(email).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString(), "$.id");
        return id.longValue();
    }

    @Test
    void emailReaderKeepsTryingWhenKafkaRefusesIt() {
        // Without this a refusal, as on a new Kafka before kafka-setup has run, stops it for good.
        assertThat(kafkaListeners.getContainerProperties().getAuthExceptionRetryInterval())
                .isEqualTo(Duration.ofSeconds(10));
    }

    private ResultActions postCustomer(String email) throws Exception {
        return mockMvc.perform(asStaff(post("/api/customers"))
                .contentType(MediaType.APPLICATION_JSON).content(customerJson(email)));
    }

    private ResultActions putCustomer(long id, String email) throws Exception {
        return mockMvc.perform(asStaff(put("/api/customers/{id}", id))
                .contentType(MediaType.APPLICATION_JSON).content(customerJson(email)));
    }

    private long customersWithEmail(String email) {
        return jdbc.queryForObject("select count(*) from customers where email = ?", Long.class, email);
    }

    private static String customerJson(String email) {
        return "{\"firstName\": \"Ada\", \"lastName\": \"Lovelace\", \"email\": \"" + email + "\"}";
    }

    private static String uniqueEmail() {
        return UUID.randomUUID() + "@example.com";
    }
}
