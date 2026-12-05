package com.bank.gateway;

import com.bank.common.security.InternalClients;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * Lets the auth service tell a customer when a browser they have not used before signs in to their
 * account. Each browser gets a random id in a long-lived cookie, which outlasts sessions; after each
 * sign-in its hash is sent to the auth service, which remembers the ones it has seen.
 *
 * <p>The cookie is not a key to anything: it does not sign anyone in, and someone who copied it would
 * only avoid one alert, after already having the password. A problem here never stops a sign-in.
 */
@Slf4j
@Component
class NewDeviceCheck {

    static final String COOKIE = "BANK_DEVICE";
    /** The longest a browser keeps a cookie (Chrome's cap); renewed at each sign-in. */
    private static final Duration REMEMBER_FOR = Duration.ofDays(400);
    private static final Pattern WELL_FORMED = Pattern.compile("[A-Za-z0-9_-]{43}");

    private final RestClient authService;
    private final SecureRandom random = new SecureRandom();

    NewDeviceCheck(InternalClients clients, @Value("${bank.services.auth-url}") String authUrl) {
        this.authService = clients.to(authUrl);
    }

    /** Called once a session is signed in. */
    void signedIn(HttpServletRequest request, HttpServletResponse response, SignedInUser user) {
        String device = deviceOf(request);
        // Only over HTTPS when the page is, like the session cookie, so it also works on plain localhost.
        response.addHeader(HttpHeaders.SET_COOKIE, ResponseCookie.from(COOKIE, device)
                .httpOnly(true).secure(request.isSecure()).sameSite("Strict").path("/").maxAge(REMEMBER_FOR)
                .build().toString());
        if (user.customerId() == null) {
            return; // Staff have no customer record to tell.
        }
        try {
            authService.post().uri("/internal/users/{userId}/sign-ins", user.userId())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("device", hash(device),
                            "browser", DeviceNames.browser(request.getHeader(HttpHeaders.USER_AGENT)),
                            "network", DeviceNames.network(request.getRemoteAddr())))
                    .retrieve()
                    .toBodilessEntity();
        } catch (RestClientException e) {
            log.warn("Could not check whether user {} signed in from a new device: {}", user.userId(), e.toString());
        }
    }

    /** This browser's id, or a new one if it has none yet (or something that is not one of ours). */
    private String deviceOf(HttpServletRequest request) {
        if (request.getCookies() != null) {
            for (Cookie cookie : request.getCookies()) {
                if (COOKIE.equals(cookie.getName()) && WELL_FORMED.matcher(cookie.getValue()).matches()) {
                    return cookie.getValue();
                }
            }
        }
        byte[] id = new byte[32];
        random.nextBytes(id);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(id);
    }

    static String hash(String device) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(device.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Every Java has SHA-256", e);
        }
    }
}
