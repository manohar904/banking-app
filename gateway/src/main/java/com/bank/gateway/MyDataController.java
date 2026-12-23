package com.bank.gateway;

import com.bank.common.security.InternalClients;
import com.bank.common.security.InternalTokens;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * "Download my data": a ZIP of everything the bank holds about the signed-in customer, one JSON file per kind of
 * thing, gathered from each service with a token for that customer. Handled here because no one service holds it
 * all. More specific than ApiProxyController's /api/**, so it is never forwarded.
 */
@RestController
@Slf4j
public class MyDataController {

    /** Each service's part is gathered at once, but a customer with years of history has many rows. */
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    static final String README = """
            A copy of everything the bank holds about you, made on %s (UTC).

            Each file is one kind of thing, as a list of records in JSON, which spreadsheet programs and
            text editors can open. Amounts are in the account's currency; times are in UTC.

            Not included: your password (we only keep a scrambled form that can't be turned back), sign-in and
            transfer codes, which member of staff did what, the bank's own working notes, why a payment was
            flagged, and other people's details (the other holder of a joint account, the other side of a
            money request).

            We emailed you that this copy was made. If you didn't make it, change your password now.
            """;

    /** Amounts exactly as the services sent them: 10.50 stays 10.50, never a rounded double. */
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
            .enable(SerializationFeature.INDENT_OUTPUT)
            .build();

    private final InternalTokens tokens;
    private final RestClient customers;
    private final RestClient accounts;
    private final RestClient auth;
    private final Clock clock = Clock.systemUTC();

    MyDataController(InternalClients clients, InternalTokens tokens,
            @Value("${bank.services.customer-url}") String customerUrl,
            @Value("${bank.services.account-url}") String accountUrl,
            @Value("${bank.services.auth-url}") String authUrl) {
        this.tokens = tokens;
        this.customers = clients.to(customerUrl, TIMEOUT);
        this.accounts = clients.to(accountUrl, TIMEOUT);
        this.auth = clients.to(authUrl, TIMEOUT);
    }

    @GetMapping("/api/my-data")
    ResponseEntity<?> download(@AuthenticationPrincipal SignedInUser user) throws IOException {
        if (!"CUSTOMER".equals(user.role()) || user.customerId() == null) {
            return problem(HttpStatus.FORBIDDEN, "Only customers can download their data, each their own.");
        }
        String token = "Bearer " + tokens.forUser(user.userId(), user.role(), user.customerId());
        Map<String, JsonNode> profile;
        Map<String, JsonNode> signIn;
        Map<String, JsonNode> banking;
        try {
            banking = gather(accounts, "/api/my-data", token);
            signIn = gather(auth, "/api/auth/my-data", token);
            // Last: customer-service tells the customer a copy was made, so only once the rest was gathered.
            profile = gather(customers, "/api/my-data", token);
        } catch (RestClientException | JacksonException e) {
            log.warn("Could not gather customer {}'s data: {}", user.customerId(), e.toString());
            return problem(HttpStatus.SERVICE_UNAVAILABLE,
                    "Your data could not be gathered just now. Nothing was downloaded; please try again shortly.");
        }
        LocalDate today = LocalDate.now(clock);
        Map<String, JsonNode> files = new LinkedHashMap<>(profile);
        files.putAll(signIn);
        files.putAll(banking);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("application/zip"))
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment().filename("my-bank-data-" + today + ".zip").build().toString())
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(zip(files, today));
    }

    private static Map<String, JsonNode> gather(RestClient service, String path, String token) {
        String answer = service.get().uri(path).header(HttpHeaders.AUTHORIZATION, token)
                .retrieve().body(String.class);
        Map<String, JsonNode> parts = new LinkedHashMap<>();
        if (answer != null) {
            // Names become file names in the ZIP, so only plain ones: never a path.
            JSON.readTree(answer).properties().stream().filter(part -> part.getKey().matches("[a-z][a-z-]{0,40}"))
                    .forEach(part -> parts.put(part.getKey(), part.getValue()));
        }
        return parts;
    }

    private byte[] zip(Map<String, JsonNode> files, LocalDate today) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("README.txt"));
            zip.write(README.formatted(today).getBytes(StandardCharsets.UTF_8));
            for (Map.Entry<String, JsonNode> file : files.entrySet()) {
                zip.putNextEntry(new ZipEntry(file.getKey() + ".json"));
                zip.write(JSON.writeValueAsBytes(file.getValue()));
            }
        }
        return bytes.toByteArray();
    }

    private static ResponseEntity<ProblemDetail> problem(HttpStatus status, String detail) {
        return ResponseEntity.status(status).body(ProblemDetail.forStatusAndDetail(status, detail));
    }
}
