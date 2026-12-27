package com.bank.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.bank.common.security.Callers;
import com.bank.common.security.InternalTokens;
import com.jayway.jsonpath.JsonPath;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublisher;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Runs the real gateway on a real port, with small stand-ins for the services behind it and a real
 * Redis for the sessions. Requires Docker.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "bank.kafka.enabled=false",
                "management.server.port=0",
                "spring.data.redis.password="
        })
@ExtendWith(OutputCaptureExtension.class)
@Testcontainers
class GatewayTest {

    /** Same image as compose.yaml. */
    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> redis = new GenericContainer<>("redis:8.8.4-alpine").withExposedPorts(6379);

    private static final StubService customers = new StubService("customer-service");
    private static final StubService accounts = new StubService("account-service");
    private static final StubService auth = new StubService("auth-service");

    @DynamicPropertySource
    static void serviceUrls(DynamicPropertyRegistry registry) {
        registry.add("bank.services.customer-url", customers::url);
        registry.add("bank.services.account-url", accounts::url);
        registry.add("bank.services.auth-url", auth::url);
    }

    @AfterAll
    static void stopStubs() {
        customers.stop();
        accounts.stop();
        auth.stop();
    }

    @LocalServerPort
    private int port;

    @LocalManagementPort
    private int managementPort;

    @Autowired
    private ServiceStatus status;

    @Autowired
    private InternalTokens tokens;

    private Browser browser;

    @BeforeEach
    void freshBrowser() {
        browser = new Browser(port);
        customers.reset();
        accounts.reset();
        auth.reset();
    }

    @Test
    void frontEndIsServedWithoutSigningIn() throws Exception {
        HttpResponse<String> page = browser.get("/index.html");

        assertThat(page.statusCode()).isEqualTo(200);
        assertThat(page.headers().firstValue("Content-Type").orElseThrow()).startsWith("text/html");
        assertThat(page.headers().firstValue("Content-Security-Policy")).isPresent();
        assertThat(browser.get("/").statusCode()).isEqualTo(200);
        assertThat(browser.get("/app.js").statusCode()).isEqualTo(200);
        assertThat(browser.get("/styles.css").statusCode()).isEqualTo(200);
    }

    @Test
    void aCustomerDownloadsAZipOfTheirDataGatheredAsThemselves() throws Exception {
        browser.signIn();
        String part = "{\"accounts\": [{\"id\": 1, \"balance\": 12345678901234.50}], \"../escape\": [], \"profile\": []}";
        customers.answer(200, part);
        accounts.answer(200, part);
        auth.answer(200, part);

        HttpResponse<byte[]> answer = browser.client.send(browser.request("/api/my-data").GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());

        assertThat(answer.statusCode()).isEqualTo(200);
        assertThat(answer.headers().firstValue("Content-Type").orElseThrow()).isEqualTo("application/zip");
        assertThat(answer.headers().firstValue("Content-Disposition").orElseThrow())
                .startsWith("attachment").contains("my-bank-data-");
        assertThat(answer.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        java.util.Map<String, String> files = new java.util.LinkedHashMap<>();
        try (java.util.zip.ZipInputStream zip = new java.util.zip.ZipInputStream(
                new java.io.ByteArrayInputStream(answer.body()))) {
            for (java.util.zip.ZipEntry entry; (entry = zip.getNextEntry()) != null; ) {
                files.put(entry.getName(), new String(zip.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        // A name that is not a plain word is never a file, so nothing can be written outside the folder.
        assertThat(files.keySet()).containsExactly("README.txt", "accounts.json", "profile.json");
        assertThat(files.get("accounts.json")).contains("\"balance\" : 12345678901234.50");
        assertThat(files.get("README.txt")).contains("everything the bank holds about you");

        assertThat(accounts.lastPath.get()).isEqualTo("/api/my-data");
        assertThat(auth.lastPath.get()).isEqualTo("/api/auth/my-data");
        assertThat(customers.lastPath.get()).isEqualTo("/api/my-data");
        // Each service is asked as the customer, so it can only hand out their own data.
        for (StubService service : List.of(customers, accounts, auth)) {
            Jwt token = tokens.decoder().decode(service.lastAuthorization.get().substring("Bearer ".length()));
            assertThat(token.getClaimAsString("role")).isEqualTo("CUSTOMER");
            assertThat(token.<Number>getClaim("customerId").longValue()).isEqualTo(42L);
        }
    }

    @Test
    void whenAPartCannotBeGatheredNothingIsDownloadedAndTheCustomerIsNotTold() throws Exception {
        browser.signIn();
        accounts.answer(500, "{}");

        HttpResponse<String> answer = browser.get("/api/my-data");

        assertThat(answer.statusCode()).isEqualTo(503);
        assertThat(answer.body()).contains("Nothing was downloaded");
        // customer-service, which tells the customer, is asked last, so it was never asked.
        assertThat(customers.lastPath.get()).isNull();
    }

    @Test
    void staffHaveNoDataToDownload() throws Exception {
        browser.signIn("staff-password");

        assertThat(browser.get("/api/my-data").statusCode()).isEqualTo(403);
        assertThat(accounts.lastPath.get()).isNull();
    }

    @Test
    void anonymousCallsStopAtTheGateway() throws Exception {
        assertThat(browser.get("/api/customers").statusCode()).isEqualTo(401);
        assertThat(browser.get("/api/accounts/1").statusCode()).isEqualTo(401);

        assertThat(customers.lastPath.get()).isNull();
        assertThat(accounts.lastPath.get()).isNull();
    }

    @Test
    void anythingOutsideTheKnownFilesAndApiIsRefused() throws Exception {
        assertThat(browser.get("/login").statusCode()).isEqualTo(401);
        assertThat(browser.get("/application.yaml").statusCode()).isEqualTo(401);
        assertThat(browser.get("/internal/customers/1").statusCode()).isEqualTo(401);

        browser.signIn();
        assertThat(browser.get("/internal/customers/1").statusCode()).isEqualTo(403);
        assertThat(customers.lastPath.get()).isNull();
    }

    @Test
    void forgotPasswordWorksWithoutSigningInAndGoesToTheAuthServiceAsThisService() throws Exception {
        auth.answer(202, "");

        HttpResponse<String> response = browser.write("POST", "/api/auth/password-reset", "{\"email\": \"ada@example.com\"}");

        assertThat(response.statusCode()).isEqualTo(202);
        assertThat(auth.lastPath.get()).isEqualTo("/internal/password-reset-requests");
        assertThat(auth.lastBody.get()).contains("ada@example.com");
        Jwt token = tokens.decoder().decode(auth.lastAuthorization.get().substring("Bearer ".length()));
        assertThat(token.getClaimAsString("role")).isEqualTo("SERVICE");
    }

    @Test
    void theGatewayPublishesOnlyThePublicHalfOfItsSigningKey() throws Exception {
        HttpResponse<String> response = browser.get(InternalTokens.PUBLIC_KEYS_PATH);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("\"kty\":\"EC\"", "\"x\":", "\"y\":").doesNotContain("\"d\":");
    }

    @Test
    void theManagementPortServesTheSamePublicKeyForTheServices() throws Exception {
        HttpResponse<String> fromManagement = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + "/actuator/jwks")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        String fromMainPort = browser.get(InternalTokens.PUBLIC_KEYS_PATH).body();

        assertThat(fromManagement.statusCode()).isEqualTo(200);
        assertThat(fromManagement.body()).contains("\"kty\":\"EC\"").doesNotContain("\"d\":");
        assertThat(kid(fromManagement.body())).isEqualTo(kid(fromMainPort));
    }

    private static String kid(String keySet) {
        return keySet.replaceAll("(?s).*\"kid\":\"([^\"]+)\".*", "$1");
    }

    @Test
    void aRefusedResetLinkKeepsItsMessage() throws Exception {
        auth.answer(400, "{\"detail\":\"This reset link is invalid\"}");

        HttpResponse<String> response = browser.write("POST", "/api/auth/password-reset/confirm", "{\"token\": \"x\"}");

        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(response.body()).contains("This reset link is invalid");
        assertThat(auth.lastPath.get()).isEqualTo("/internal/password-resets");
    }

    @Test
    void forgotPasswordStillNeedsACsrfToken() throws Exception {
        HttpResponse<String> refused = browser.send(browser.request("/api/auth/password-reset")
                .header("Content-Type", "application/json").POST(BodyPublishers.ofString("{}")));

        assertThat(refused.statusCode()).isEqualTo(403);
        assertThat(auth.lastPath.get()).isNull();
    }

    @Test
    void anOversizedForgotPasswordRequestIsRefused() throws Exception {
        HttpResponse<String> response = browser.write("POST", "/api/auth/password-reset", "x".repeat(5000));

        assertThat(response.statusCode()).isEqualTo(413);
        assertThat(auth.lastPath.get()).isNull();
    }

    @Test
    void forgotPasswordSaysSoWhenTheAuthServiceIsDown() throws Exception {
        auth.stop();
        try {
            assertThat(browser.write("POST", "/api/auth/password-reset", "{}").statusCode()).isEqualTo(503);
        } finally {
            auth.start();
        }
    }

    @Test
    void onlyTheForgotPasswordPathsAreOpen() throws Exception {
        assertThat(browser.write("POST", "/api/auth/password", "{}").statusCode()).isEqualTo(401);
        assertThat(browser.write("POST", "/api/auth/password-reset/other", "{}").statusCode()).isEqualTo(401);
        assertThat(browser.get("/api/auth/password-reset").statusCode()).isEqualTo(401);
    }

    @Test
    void tooManySignInAttemptsAreReportedAsSuch() throws Exception {
        auth.signInsLimited.set(true);

        HttpResponse<String> response = browser.signIn();

        assertThat(response.statusCode()).isEqualTo(429);
        assertThat(response.body()).contains("Too many sign-in attempts");
        assertThat(auth.passwordChecks.get()).isEqualTo(1);
        assertThat(browser.get("/api/customers").statusCode()).isEqualTo(401);
    }

    @Test
    void theBrowsersAddressIsSentWithTheSignIn() throws Exception {
        browser.signIn();

        assertThat(auth.lastSignInBody.get()).contains("\"clientAddress\":\"127.0.0.1\"", "\"network\":\"This computer\"", "\"browser\":");
    }

    @Test
    void eachSignInAttemptChecksThePasswordOnce() throws Exception {
        browser.signIn("wrong-password");
        assertThat(auth.passwordChecks.get()).isEqualTo(1);

        browser.signIn();
        assertThat(auth.passwordChecks.get()).isEqualTo(2);
    }

    @Test
    void wrongPasswordIsTheSameAnswerAsAnyOtherFailedSignIn() throws Exception {
        HttpResponse<String> response = browser.signIn("wrong-password");

        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(response.body()).contains("Incorrect email or password.");
        assertThat(browser.get("/api/customers").statusCode()).isEqualTo(401);
    }

    @Test
    void callsGoToTheServiceThatOwnsTheData() throws Exception {
        browser.signIn();

        browser.get("/api/customers?page=2&size=5");
        assertThat(customers.lastPath.get()).isEqualTo("/api/customers?page=2&size=5");
        browser.get("/api/customers/5");
        assertThat(customers.lastPath.get()).isEqualTo("/api/customers/5");
        browser.get("/api/help-requests/3");
        assertThat(customers.lastPath.get()).isEqualTo("/api/help-requests/3");
        browser.get("/api/notifications");
        assertThat(customers.lastPath.get()).isEqualTo("/api/notifications");
        browser.get("/api/accounts");
        assertThat(accounts.lastPath.get()).isEqualTo("/api/accounts");
        browser.get("/api/accounts/9/transactions");
        assertThat(accounts.lastPath.get()).isEqualTo("/api/accounts/9/transactions");
        browser.get("/api/loans/4");
        assertThat(accounts.lastPath.get()).isEqualTo("/api/loans/4");
        browser.get("/api/cards?customerId=2");
        assertThat(accounts.lastPath.get()).isEqualTo("/api/cards?customerId=2");
        browser.get("/api/children");
        assertThat(accounts.lastPath.get()).isEqualTo("/api/children");
        browser.get("/api/children/5/accounts/6/transactions");
        assertThat(accounts.lastPath.get()).isEqualTo("/api/children/5/accounts/6/transactions");
        browser.get("/api/exchange-rates");
        assertThat(accounts.lastPath.get()).isEqualTo("/api/exchange-rates");
        browser.get("/api/billers");
        assertThat(accounts.lastPath.get()).isEqualTo("/api/billers");
        browser.get("/api/bill-payments");
        assertThat(accounts.lastPath.get()).isEqualTo("/api/bill-payments");
        browser.get("/api/dashboard");
        assertThat(accounts.lastPath.get()).isEqualTo("/api/dashboard");
        browser.get("/api/reports/interest-and-fees?year=2026");
        assertThat(accounts.lastPath.get()).isEqualTo("/api/reports/interest-and-fees?year=2026");
        browser.get("/api/auth/me");
        assertThat(auth.lastPath.get()).isEqualTo("/api/auth/me");
        browser.write("PUT", "/api/customers/5/login", "{}");
        assertThat(auth.lastPath.get()).isEqualTo("/api/customers/5/login");
    }

    @Test
    void unknownApiPathsAreNotForwarded() throws Exception {
        browser.signIn();

        assertThat(browser.get("/api/other").statusCode()).isEqualTo(404);
        assertThat(browser.get("/api/customersfoo").statusCode()).isEqualTo(404);
    }

    @Test
    void servicesGetASignedTokenInsteadOfTheBrowsersCredentials() throws Exception {
        browser.signIn();

        browser.send(browser.request("/api/customers/1").header("Authorization", "Bearer made-up").GET());

        assertThat(customers.lastCookie.get()).isNull();
        Jwt token = tokens.decoder().decode(customers.lastAuthorization.get().substring("Bearer ".length()));
        assertThat(token.getClaimAsString("role")).isEqualTo("CUSTOMER");
        assertThat(Callers.userIdOf(token)).isEqualTo(7L);
        assertThat(token.<Number>getClaim("customerId").longValue()).isEqualTo(42L);
    }

    @Test
    void writesNeedACsrfTokenAndAreNotForwardedWithoutOne() throws Exception {
        browser.signIn();

        HttpResponse<String> refused = browser.send(browser.request("/api/accounts/1/deposit")
                .header("Content-Type", "application/json").POST(BodyPublishers.ofString("{}")));

        assertThat(refused.statusCode()).isEqualTo(403);
        assertThat(accounts.lastPath.get()).isNull();
    }

    @Test
    void answersComeBackUnchanged() throws Exception {
        browser.signIn();
        accounts.answer(201, "{\"balance\":100.10}");

        HttpResponse<String> response = browser.write("POST", "/api/accounts", "{\"customerId\": 1}");

        assertThat(response.statusCode()).isEqualTo(201);
        // Exact text: the front end relies on amounts keeping their digits.
        assertThat(response.body()).isEqualTo("{\"balance\":100.10}");
        assertThat(response.headers().firstValue("Location")).contains("/somewhere");
        assertThat(response.headers().firstValue("Content-Type").orElseThrow()).startsWith("application/json");
        assertThat(accounts.lastBody.get()).isEqualTo("{\"customerId\": 1}");
    }

    @Test
    void signOutEndsTheSession() throws Exception {
        browser.signIn();
        assertThat(browser.get("/api/customers").statusCode()).isEqualTo(200);

        assertThat(browser.write("POST", "/api/auth/logout", "").statusCode()).isEqualTo(204);

        assertThat(browser.get("/api/customers").statusCode()).isEqualTo(401);
    }

    @Test
    void serviceThatIsDownGivesAnAnswerSayingNothingChanged() throws Exception {
        browser.signIn();
        accounts.stop();
        try {
            HttpResponse<String> response = browser.write("POST", "/api/accounts/1/deposit", "{}");

            assertThat(response.statusCode()).isEqualTo(503);
            assertThat(response.body()).contains("Nothing was changed");
        } finally {
            accounts.start();
        }
    }

    @Test
    void lostAnswerIsNotReportedAsNothingChanged() throws Exception {
        browser.signIn();
        accounts.hangUp.set(true);

        HttpResponse<String> response = browser.write("POST", "/api/accounts/1/deposit", "{}");

        assertThat(response.statusCode()).isEqualTo(504);
        assertThat(response.body()).contains("may or may not have been applied");
    }

    @Test
    void sessionsAreKeptInRedisAndRemovedOnSignOut() throws Exception {
        browser.signIn();
        String session = browser.cookie("SESSION");
        assertThat(session).isNotNull();
        assertThat(sessionKeys()).anyMatch(key -> key.endsWith(sessionId(session)));

        browser.write("POST", "/api/auth/logout", "");

        assertThat(sessionKeys()).noneMatch(key -> key.endsWith(sessionId(session)));
    }

    /** For example a session saved by an older gateway whose classes have since changed. */
    @Test
    void sessionThatCannotBeReadCountsAsSignedOut() throws Exception {
        browser.signIn();
        String key = sessionKeys().stream().filter(k -> k.endsWith(sessionId(browser.cookie("SESSION"))))
                .findFirst().orElseThrow();

        redis.execInContainer("redis-cli", "hset", key, "sessionAttr:SPRING_SECURITY_CONTEXT", "not-java");

        HttpResponse<String> response = browser.get("/api/customers");
        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(customers.lastPath.get()).isNull();
    }

    private static List<String> sessionKeys() throws Exception {
        String keys = redis.execInContainer("redis-cli", "--scan", "--pattern", "bank:sessions:sessions:*").getStdout();
        return keys.lines().filter(line -> !line.isBlank()).toList();
    }

    /** The cookie holds the session id in Base64. */
    private static String sessionId(String cookie) {
        return new String(Base64.getDecoder().decode(cookie), StandardCharsets.UTF_8);
    }

    /** The service continues the gateway's trace, so one request can be followed across services. */
    @Test
    void forwardedRequestsCarryTheTrace() throws Exception {
        browser.signIn();
        String incomingTrace = "4bf92f3577b34da6a3ce929d0e0e4736";

        browser.send(browser.request("/api/accounts/1")
                .header("traceparent", "00-" + incomingTrace + "-00f067aa0ba902b7-01").GET());

        String forwarded = accounts.lastTraceparent.get();
        assertThat(forwarded).matches("00-[0-9a-f]{32}-[0-9a-f]{16}-01");
        // Same trace, new parent: the gateway's own span for the call.
        assertThat(forwarded.split("-")[1]).isEqualTo(incomingTrace);
        assertThat(forwarded.split("-")[2]).isNotEqualTo("00f067aa0ba902b7");
    }

    @Test
    void idempotencyKeyIsPassedOnAndAReplayIsMarked() throws Exception {
        browser.signIn();

        HttpResponse<String> response = browser.send(browser.writeRequest("POST", "/api/accounts/1/deposit", "{}")
                .header("Idempotency-Key", "abc-123"));

        assertThat(accounts.lastIdempotencyKey.get()).isEqualTo("abc-123");
        assertThat(response.headers().firstValue("Idempotent-Replayed")).contains("true");
    }

    @Test
    void lostAnswerWithAKeySaysItIsSafeToSendAgain() throws Exception {
        browser.signIn();
        accounts.hangUp.set(true);

        HttpResponse<String> response = browser.send(browser.writeRequest("POST", "/api/accounts/1/deposit", "{}")
                .header("Idempotency-Key", "abc-124"));

        assertThat(response.statusCode()).isEqualTo(504);
        assertThat(response.body()).contains("safe to send this again with the same Idempotency-Key");
    }

    @Test
    void authServiceBeingDownIsNotReportedAsAWrongPasswordAndTheCauseIsLogged(CapturedOutput output) throws Exception {
        auth.stop();
        try {
            HttpResponse<String> response = browser.signIn();

            assertThat(response.statusCode()).isEqualTo(503);
            assertThat(response.body()).contains("temporarily unavailable");
            assertThat(output.getOut()).contains("Sign-in could not be completed: The auth service could not check the password.")
                    .contains("ResourceAccessException");
        } finally {
            auth.start();
        }
    }

    @Test
    void aSignInWhoseCodeEmailIsSlowToSendStillAsksForTheCode() throws Exception {
        auth.twoStep.set(true);
        auth.signInDelayMillis.set(6_000); // longer than the usual 5 seconds for calls between services

        HttpResponse<String> response = browser.signIn();

        assertThat(response.statusCode()).isEqualTo(202);
        assertThat(response.body()).contains("\"codeRequired\":true");
    }

    /** Keeps cookies and sends the CSRF token back, as the front end does. */
    @Test
    void withTwoStepSignInTheSessionIsOnlySignedInOnceTheCodeIsRight() throws Exception {
        auth.twoStep.set(true);

        HttpResponse<String> first = browser.signIn();
        assertThat(first.statusCode()).isEqualTo(202);
        assertThat(first.body()).contains("\"codeRequired\":true").contains("a**@example.com")
                .doesNotContain(StubService.CODE_ID);
        assertThat(browser.get("/api/customers").statusCode()).isEqualTo(401);

        HttpResponse<String> wrong = browser.write("POST", "/api/auth/login/code", "{\"code\": \"111111\"}");
        assertThat(wrong.statusCode()).isEqualTo(401);
        assertThat(wrong.body()).contains("not right");
        assertThat(browser.get("/api/customers").statusCode()).isEqualTo(401);

        String sessionBefore = browser.cookie("SESSION");
        assertThat(browser.write("POST", "/api/auth/login/code", "{\"code\": \"123456\"}").statusCode()).isEqualTo(204);
        assertThat(auth.lastCodeBody.get()).contains(StubService.CODE_ID).contains("123456");
        assertThat(browser.cookie("SESSION")).as("a new session id once signed in").isNotEqualTo(sessionBefore);
        assertThat(browser.get("/api/customers").statusCode()).isEqualTo(200);
        Jwt token = tokens.decoder().decode(customers.lastAuthorization.get().substring("Bearer ".length()));
        assertThat(token.getClaimAsString("role")).isEqualTo("CUSTOMER");
        assertThat(token.<Number>getClaim("customerId").longValue()).isEqualTo(42L);
    }

    @Test
    void aCodeWithoutARightPasswordFirstIsRefused() throws Exception {
        HttpResponse<String> response = browser.write("POST", "/api/auth/login/code", "{\"code\": \"123456\"}");

        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(response.body()).contains("sign in again");
        assertThat(auth.lastCodeBody.get()).isNull();
        assertThat(browser.get("/api/customers").statusCode()).isEqualTo(401);
    }

    @Test
    void anExpiredCodeMeansStartingAgainFromThePassword() throws Exception {
        auth.twoStep.set(true);
        browser.signIn();

        HttpResponse<String> expired = browser.write("POST", "/api/auth/login/code", "{\"code\": \"999999\"}");
        assertThat(expired.statusCode()).isEqualTo(401);
        assertThat(expired.body()).contains("sign in again");

        auth.lastCodeBody.set(null);
        assertThat(browser.write("POST", "/api/auth/login/code", "{\"code\": \"123456\"}").statusCode()).isEqualTo(401);
        assertThat(auth.lastCodeBody.get()).as("not even asked").isNull();
    }

    @Test
    void theCodeStepStillNeedsACsrfToken() throws Exception {
        auth.twoStep.set(true);
        browser.signIn();

        HttpResponse<String> refused = browser.send(browser.request("/api/auth/login/code")
                .header("Content-Type", "application/json").POST(BodyPublishers.ofString("{\"code\": \"123456\"}")));

        assertThat(refused.statusCode()).isEqualTo(403);
        assertThat(auth.lastCodeBody.get()).isNull();
    }

    // Signed-in devices. Every test signs in as the same user, so their list starts empty here.

    private static final String CHROME_ON_WINDOWS = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/142.0.0.0 Safari/537.36";
    private static final String SAFARI_ON_IPHONE = "Mozilla/5.0 (iPhone; CPU iPhone OS 18_6 like Mac OS X) "
            + "AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.6 Mobile/15E148 Safari/604.1";

    private Browser device(String userAgent) throws Exception {
        Browser device = new Browser(port, userAgent);
        assertThat(device.signIn().statusCode()).isEqualTo(204);
        return device;
    }

    private void forgetDevices() {
        redisData.delete("bank:devices:7");
    }

    @Autowired
    private StringRedisTemplate redisData;

    @Test
    void signingInAddsTheDeviceWithoutShowingItsSessionId() throws Exception {
        forgetDevices();
        Browser laptop = device(CHROME_ON_WINDOWS);

        HttpResponse<String> list = laptop.get("/api/auth/devices");

        assertThat(list.statusCode()).isEqualTo(200);
        assertThat(JsonPath.<List<String>>read(list.body(), "$[*].browser")).containsExactly("Chrome on Windows");
        assertThat(JsonPath.<String>read(list.body(), "$[0].network")).isEqualTo("This computer");
        assertThat(JsonPath.<Boolean>read(list.body(), "$[0].current")).isTrue();
        assertThat(JsonPath.<String>read(list.body(), "$[0].lastSeenAt")).isNotBlank();
        assertThat(list.body()).doesNotContain(laptop.cookie("SESSION"));
    }

    @Test
    void anotherDeviceCanBeSignedOutFromHere() throws Exception {
        forgetDevices();
        Browser laptop = device(CHROME_ON_WINDOWS);
        Browser phone = device(SAFARI_ON_IPHONE);
        String body = laptop.get("/api/auth/devices").body();
        assertThat(JsonPath.<List<String>>read(body, "$[*].browser"))
                .containsExactly("Chrome on Windows", "Safari on iPhone"); // this device first
        String phoneId = JsonPath.<List<String>>read(body, "$[?(@.current == false)].id").get(0);

        assertThat(laptop.write("DELETE", "/api/auth/devices/" + phoneId, "").statusCode()).isEqualTo(204);

        assertThat(phone.get("/api/customers").statusCode()).as("the phone is signed out").isEqualTo(401);
        assertThat(laptop.get("/api/customers").statusCode()).isEqualTo(200);
        assertThat(JsonPath.<List<String>>read(laptop.get("/api/auth/devices").body(), "$[*].browser"))
                .containsExactly("Chrome on Windows");
        // Gone already, so a second try is a 404.
        assertThat(laptop.write("DELETE", "/api/auth/devices/" + phoneId, "").statusCode()).isEqualTo(404);
    }

    @Test
    void thisDeviceIsSignedOutWithSignOutNotFromTheList() throws Exception {
        forgetDevices();
        Browser laptop = device(CHROME_ON_WINDOWS);
        String ownId = JsonPath.read(laptop.get("/api/auth/devices").body(), "$[0].id");

        HttpResponse<String> refused = laptop.write("DELETE", "/api/auth/devices/" + ownId, "");

        assertThat(refused.statusCode()).isEqualTo(400);
        assertThat(refused.body()).contains("Use Sign out");
        assertThat(laptop.get("/api/customers").statusCode()).isEqualTo(200);
    }

    @Test
    void signingOutEverywhereElseKeepsOnlyThisDevice() throws Exception {
        forgetDevices();
        Browser laptop = device(CHROME_ON_WINDOWS);
        Browser phone = device(SAFARI_ON_IPHONE);
        Browser other = device(null);

        HttpResponse<String> answer = laptop.write("POST", "/api/auth/devices/sign-out-others", "");

        assertThat(answer.statusCode()).isEqualTo(200);
        assertThat(JsonPath.<Integer>read(answer.body(), "$.signedOut")).isEqualTo(2);
        assertThat(phone.get("/api/customers").statusCode()).isEqualTo(401);
        assertThat(other.get("/api/customers").statusCode()).isEqualTo(401);
        assertThat(laptop.get("/api/customers").statusCode()).isEqualTo(200);
    }

    @Test
    void signingOutTakesTheDeviceOffTheList() throws Exception {
        forgetDevices();
        Browser laptop = device(CHROME_ON_WINDOWS);
        Browser phone = device(SAFARI_ON_IPHONE);

        assertThat(phone.write("POST", "/api/auth/logout", "").statusCode()).isEqualTo(204);

        assertThat(JsonPath.<List<String>>read(laptop.get("/api/auth/devices").body(), "$[*].browser"))
                .containsExactly("Chrome on Windows");
    }

    @Test
    void twoStepSignInAddsTheDeviceToo() throws Exception {
        forgetDevices();
        auth.twoStep.set(true);
        Browser phone = new Browser(port, SAFARI_ON_IPHONE);
        assertThat(phone.signIn().statusCode()).isEqualTo(202);
        assertThat(phone.write("POST", "/api/auth/login/code", "{\"code\": \"123456\"}").statusCode()).isEqualTo(204);

        String body = phone.get("/api/auth/devices").body();

        assertThat(JsonPath.<List<String>>read(body, "$[*].browser")).containsExactly("Safari on iPhone");
        assertThat(JsonPath.<Boolean>read(body, "$[0].current")).isTrue();
    }

    // Sign-in from a new device: the gateway names the browser to the auth service, which decides.

    @Test
    void eachSignInReportsTheBrowsersDeviceCookieAsAHashNeverTheCookieItself() throws Exception {
        Browser laptop = new Browser(port, CHROME_ON_WINDOWS);
        HttpResponse<String> signedIn = laptop.signIn();
        assertThat(signedIn.statusCode()).isEqualTo(204);
        String cookie = laptop.cookie(NewDeviceCheck.COOKIE);
        assertThat(cookie).as("a device cookie is given").matches("[A-Za-z0-9_-]{43}");
        assertThat(signedIn.headers().allValues("Set-Cookie")).anySatisfy(header -> assertThat(header)
                .startsWith(NewDeviceCheck.COOKIE + "=").contains("HttpOnly", "SameSite=Strict", "Max-Age=34560000"));

        assertThat(auth.signInReports).singleElement().satisfies(report -> assertThat(report)
                .startsWith("/internal/users/7/sign-ins ")
                .contains("\"device\":\"" + NewDeviceCheck.hash(cookie) + "\"")
                .contains("\"browser\":\"Chrome on Windows\"", "\"network\":\"This computer\"")
                .doesNotContain(cookie));

        // The same browser again keeps its id; another browser has its own.
        assertThat(laptop.signIn().statusCode()).isEqualTo(204);
        assertThat(laptop.cookie(NewDeviceCheck.COOKIE)).isEqualTo(cookie);
        Browser phone = device(SAFARI_ON_IPHONE);
        assertThat(phone.cookie(NewDeviceCheck.COOKIE)).isNotEqualTo(cookie);
        assertThat(auth.signInReports).hasSize(3);
        assertThat(auth.signInReports.get(1)).contains(NewDeviceCheck.hash(cookie));
        assertThat(auth.signInReports.get(2)).contains(NewDeviceCheck.hash(phone.cookie(NewDeviceCheck.COOKIE)))
                .contains("Safari on iPhone");
    }

    @Test
    void aTwoStepSignInIsReportedOnlyOnceTheCodeIsRight() throws Exception {
        auth.twoStep.set(true);
        Browser phone = new Browser(port, SAFARI_ON_IPHONE);
        assertThat(phone.signIn().statusCode()).isEqualTo(202);
        assertThat(auth.signInReports).as("the password alone is not a sign-in").isEmpty();

        assertThat(phone.write("POST", "/api/auth/login/code", "{\"code\": \"123456\"}").statusCode()).isEqualTo(204);

        assertThat(auth.signInReports).singleElement().satisfies(report -> assertThat(report)
                .contains(NewDeviceCheck.hash(phone.cookie(NewDeviceCheck.COOKIE))).contains("Safari on iPhone"));
    }

    @Test
    void aFailedNewDeviceCheckDoesNotStopTheSignIn(CapturedOutput output) throws Exception {
        auth.signInReportStatus.set(500);

        assertThat(browser.signIn().statusCode()).isEqualTo(204);
        assertThat(browser.get("/api/auth/devices").statusCode()).isEqualTo(200);
        assertThat(output.getOut()).contains("Could not check whether user 7 signed in from a new device");
    }

    @Test
    void aMadeUpDeviceCookieIsReplacedWithARealOne() throws Exception {
        browser.setCookie(NewDeviceCheck.COOKIE, "not-one-of-ours");

        HttpResponse<String> signedIn = browser.signIn();
        assertThat(signedIn.statusCode()).isEqualTo(204);

        String given = signedIn.headers().allValues("Set-Cookie").stream()
                .filter(header -> header.startsWith(NewDeviceCheck.COOKIE + "="))
                .map(header -> header.substring(NewDeviceCheck.COOKIE.length() + 1, header.indexOf(';')))
                .findFirst().orElseThrow();
        assertThat(given).matches("[A-Za-z0-9_-]{43}");
        assertThat(auth.signInReports).singleElement().satisfies(report -> assertThat(report)
                .contains(NewDeviceCheck.hash(given))
                .doesNotContain(NewDeviceCheck.hash("not-one-of-ours")));
    }

    @Test
    void theStatusPageIsOpenToAnyoneAndSaysWhichPartsAreUp() throws Exception {
        status.check();

        HttpResponse<String> page = browser.get("/status.html");
        HttpResponse<String> answer = browser.get("/status.json");

        assertThat(page.statusCode()).isEqualTo(200);
        assertThat(answer.statusCode()).isEqualTo(200);
        assertThat(JsonPath.<List<String>>read(answer.body(), "$.parts[*].key"))
                .containsExactly("website", "sign-in", "accounts", "customers", "sessions");
        assertThat(JsonPath.<List<Boolean>>read(answer.body(), "$.parts[*].up")).containsOnly(true);
        assertThat(JsonPath.<Boolean>read(answer.body(), "$.allUp")).isTrue();
        assertThat(JsonPath.<List<Object>>read(answer.body(), "$.parts[0].days")).hasSize(30);
        assertThat(JsonPath.<Double>read(answer.body(), "$.parts[2].days[29]")).isEqualTo(100.0);
        assertThat(accounts.lastPath.get()).isEqualTo("/actuator/health");
    }

    @Test
    void aPayQrCodeIsDrawnOnlyForSignedInPeopleAndOnlyForPayLinks() throws Exception {
        String link = URLEncoder.encode("https://bank.example/#pay=123456789012&amount=12.50", StandardCharsets.UTF_8);
        assertThat(browser.get("/api/pay-qr?link=" + link).statusCode()).as("needs sign-in").isEqualTo(401);

        assertThat(browser.signIn().statusCode()).isEqualTo(204);
        HttpResponse<String> drawn = browser.get("/api/pay-qr?link=" + link);
        assertThat(drawn.statusCode()).isEqualTo(200);
        assertThat(drawn.headers().firstValue("Content-Type")).hasValueSatisfying(type -> assertThat(type)
                .startsWith("image/svg+xml"));
        assertThat(drawn.body()).startsWith("<svg").contains("<path");

        String elsewhere = URLEncoder.encode("https://evil.example/login", StandardCharsets.UTF_8);
        assertThat(browser.get("/api/pay-qr?link=" + elsewhere).statusCode()).isEqualTo(400);
        assertThat(accounts.lastPath.get()).as("never forwarded").isNull();
    }

    @Test
    void someoneWhoseStaffRoleChangesIsSignedOut() throws Exception {
        forgetDevices();
        Browser manager = new Browser(port, CHROME_ON_WINDOWS);
        manager.signIn("staff-password");
        Browser colleague = device(SAFARI_ON_IPHONE); // user 7

        auth.answer(409, "{}");
        manager.write("PUT", "/api/auth/staff/7/role", "{\"role\": \"AUDITOR\"}");
        assertThat(colleague.get("/api/customers").statusCode()).as("nothing changed").isEqualTo(200);
        auth.answer(200, "{}");
        assertThat(manager.write("PUT", "/api/auth/staff/7/role", "{\"role\": \"AUDITOR\"}").statusCode()).isEqualTo(200);

        assertThat(colleague.get("/api/customers").statusCode()).isEqualTo(401);
        assertThat(manager.get("/api/customers").statusCode()).isEqualTo(200);
    }

    @Test
    void someoneElsesDeviceCannotBeSignedOut() throws Exception {
        forgetDevices();
        Browser laptop = device(CHROME_ON_WINDOWS);

        // Not one of this user's devices, whatever it is.
        HttpResponse<String> refused = laptop.write("DELETE", "/api/auth/devices/" + UUID.randomUUID(), "");

        assertThat(refused.statusCode()).isEqualTo(404);
        assertThat(browser.get("/api/auth/devices").statusCode()).as("needs sign-in").isEqualTo(401);
    }

    private static final class Browser {

        private final int port;
        private final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        private final HttpClient client;
        private final String userAgent;

        Browser(int port) {
            this(port, null);
        }

        /** A browser that says what it is, as real ones do in the User-Agent header. */
        Browser(int port, String userAgent) {
            this.port = port;
            this.userAgent = userAgent;
            this.client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).cookieHandler(cookies).build();
        }

        HttpRequest.Builder request(String path) {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
            return userAgent == null ? request : request.header("User-Agent", userAgent);
        }

        HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<String> get(String path) throws Exception {
            return send(request(path).GET());
        }

        HttpResponse<String> write(String method, String path, String json) throws Exception {
            return send(writeRequest(method, path, json));
        }

        HttpRequest.Builder writeRequest(String method, String path, String json) throws Exception {
            BodyPublisher body = json.isEmpty() ? BodyPublishers.noBody() : BodyPublishers.ofString(json);
            return request(path).header("Content-Type", "application/json")
                    .header("X-XSRF-TOKEN", csrfToken()).method(method, body);
        }

        HttpResponse<String> signIn() throws Exception {
            return signIn("right-password");
        }

        HttpResponse<String> signIn(String password) throws Exception {
            return send(request("/api/auth/login")
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .header("X-XSRF-TOKEN", csrfToken())
                    .POST(BodyPublishers.ofString("email=ada%40example.com&password=" + password)));
        }

        private String csrfToken() throws Exception {
            if (cookie() == null) {
                get("/index.html");
            }
            return cookie();
        }

        private String cookie() {
            return cookie("XSRF-TOKEN");
        }

        String cookie(String name) {
            return cookies.getCookieStore().getCookies().stream()
                    .filter(cookie -> cookie.getName().equals(name))
                    .map(java.net.HttpCookie::getValue)
                    .findFirst().orElse(null);
        }

        /** As if this browser already had the cookie, from an earlier visit. */
        void setCookie(String name, String value) {
            java.net.HttpCookie cookie = new java.net.HttpCookie(name, value);
            cookie.setPath("/");
            cookie.setVersion(0);
            cookies.getCookieStore().add(URI.create("http://127.0.0.1:" + port + "/"), cookie);
        }
    }

    /** Stands in for a service: records what arrived and returns a canned answer. */
    private static final class StubService {

        final AtomicReference<String> lastPath = new AtomicReference<>();
        final AtomicReference<String> lastCookie = new AtomicReference<>();
        final AtomicReference<String> lastAuthorization = new AtomicReference<>();
        final AtomicReference<String> lastBody = new AtomicReference<>();
        final AtomicReference<String> lastIdempotencyKey = new AtomicReference<>();
        final AtomicReference<String> lastTraceparent = new AtomicReference<>();
        final AtomicInteger passwordChecks = new AtomicInteger();
        final AtomicReference<String> lastSignInBody = new AtomicReference<>();
        final AtomicReference<Boolean> signInsLimited = new AtomicReference<>(false);
        final AtomicReference<Boolean> hangUp = new AtomicReference<>(false);
        static final String CODE_ID = "5f0c7a52-3d3e-4c1e-9a55-0d6f8c2b9e11";
        final AtomicReference<Boolean> twoStep = new AtomicReference<>(false);
        final AtomicReference<String> lastCodeBody = new AtomicReference<>();
        /** How long a password check takes, as when the code email is slow to send. */
        final AtomicInteger signInDelayMillis = new AtomicInteger();
        /** Each finished sign-in the gateway reported, for the new-device check: path, then body. */
        final List<String> signInReports = new java.util.concurrent.CopyOnWriteArrayList<>();
        final AtomicInteger signInReportStatus = new AtomicInteger(204);
        private volatile int status = 200;
        private volatile String body = "{}";
        private final int port;
        private HttpServer server;

        StubService(String name) {
            try {
                this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
                this.port = server.getAddress().getPort();
                serve();
            } catch (IOException e) {
                throw new IllegalStateException(name, e);
            }
        }

        String url() {
            return "http://127.0.0.1:" + port;
        }

        void reset() {
            lastPath.set(null);
            lastCookie.set(null);
            lastAuthorization.set(null);
            lastBody.set(null);
            lastIdempotencyKey.set(null);
            lastTraceparent.set(null);
            passwordChecks.set(0);
            signInsLimited.set(false);
            hangUp.set(false);
            twoStep.set(false);
            lastCodeBody.set(null);
            signInDelayMillis.set(0);
            signInReports.clear();
            signInReportStatus.set(204);
            answer(200, "{}");
        }

        void answer(int status, String body) {
            this.status = status;
            this.body = body;
        }

        void stop() {
            server.stop(0);
        }

        void start() {
            try {
                server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
                serve();
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }

        private void serve() {
            server.createContext("/", this::handle);
            server.start();
        }

        private void handle(HttpExchange exchange) throws IOException {
            String requestBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            // No pooled connections, so that stopping a stub looks like a service that is really down.
            exchange.getResponseHeaders().set("Connection", "close");
            if (exchange.getRequestURI().getPath().equals("/internal/authentications")) {
                passwordChecks.incrementAndGet();
                lastSignInBody.set(requestBody);
                if (signInDelayMillis.get() > 0) {
                    try {
                        Thread.sleep(signInDelayMillis.get());
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                if (signInsLimited.get()) {
                    respond(exchange, 429, "{}");
                    return;
                }
                if (requestBody.contains("staff-password")) {
                    respond(exchange, 200, "{\"userId\":3,\"email\":\"grace@example.com\",\"role\":\"STAFF\"}");
                    return;
                }
                boolean right = requestBody.contains("right-password");
                if (right && twoStep.get()) {
                    respond(exchange, 202, "{\"codeId\":\"" + CODE_ID + "\",\"sentTo\":\"a**@example.com\"}");
                    return;
                }
                respond(exchange, right ? 200 : 401, right
                        ? "{\"userId\":7,\"email\":\"ada@example.com\",\"role\":\"CUSTOMER\",\"customerId\":42}" : "{}");
                return;
            }
            if (exchange.getRequestURI().getPath().matches("/internal/users/\\d+/sign-ins")) {
                signInReports.add(exchange.getRequestURI().getPath() + " " + requestBody);
                respond(exchange, signInReportStatus.get(), "{}");
                return;
            }
            if (exchange.getRequestURI().getPath().equals("/internal/sign-in-codes")) {
                lastCodeBody.set(requestBody);
                if (requestBody.contains("\"123456\"")) {
                    respond(exchange, 200, "{\"userId\":7,\"email\":\"ada@example.com\",\"role\":\"CUSTOMER\",\"customerId\":42}");
                } else {
                    respond(exchange, requestBody.contains("\"999999\"") ? 410 : 401, "{}");
                }
                return;
            }
            lastPath.set(exchange.getRequestURI().toString());
            lastCookie.set(exchange.getRequestHeaders().getFirst("Cookie"));
            lastAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            lastBody.set(requestBody);
            lastIdempotencyKey.set(exchange.getRequestHeaders().getFirst("Idempotency-Key"));
            lastTraceparent.set(exchange.getRequestHeaders().getFirst("traceparent"));
            if (hangUp.get()) {
                exchange.close();
                return;
            }
            exchange.getResponseHeaders().set("Location", "/somewhere");
            exchange.getResponseHeaders().set("Idempotent-Replayed", "true");
            exchange.getResponseHeaders().set("Set-Cookie", "leak=1");
            respond(exchange, status, body);
        }

        private static void respond(HttpExchange exchange, int status, String body) throws IOException {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        }
    }
}
