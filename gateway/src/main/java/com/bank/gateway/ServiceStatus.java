package com.bank.gateway;

import com.bank.common.security.InternalTls;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Checks once a minute whether each part of the bank is working, for the public status page, and counts the
 * checks per day (UTC) in Redis for 30 days of history. The website itself counts as up for each minute the gateway
 * was running to check, so time it was down shows as missing checks. Nothing here says more than up or down.
 */
@Component
@EnableScheduling
@Slf4j
public class ServiceStatus {

    static final int DAYS = 30;
    static final String KEY = "bank:status:";
    private static final Duration TIMEOUT = Duration.ofSeconds(3);

    /** A part of the bank people would notice if it stopped. url is null for parts checked another way. */
    record Part(String key, String name, String url) {
    }

    /** One part now, and for each of the last days (oldest first) the percent of checks it passed, or null. */
    record PartView(String key, String name, Boolean up, Double uptime, List<Double> days) {
    }

    record View(Instant checkedAt, boolean allUp, List<String> days, List<PartView> parts) {
    }

    private final List<Part> parts;
    private final HttpClient client;
    private final StringRedisTemplate redis;
    private final Map<String, Boolean> latest = new ConcurrentHashMap<>();
    private volatile Instant checkedAt;
    private final Clock clock;

    @org.springframework.beans.factory.annotation.Autowired
    ServiceStatus(InternalTls tls, StringRedisTemplate redis,
            @Value("${bank.services.account-url}") String accountUrl,
            @Value("${bank.services.customer-url}") String customerUrl,
            @Value("${bank.services.auth-url}") String authUrl) {
        this(tls.configure(HttpClient.newBuilder()).connectTimeout(TIMEOUT).build(), redis, List.of(
                new Part("website", "Website", null),
                new Part("sign-in", "Signing in", authUrl),
                new Part("accounts", "Accounts and payments", accountUrl),
                new Part("customers", "Customer details, help and emails", customerUrl),
                new Part("sessions", "Staying signed in", null)), Clock.systemUTC());
    }

    ServiceStatus(HttpClient client, StringRedisTemplate redis, List<Part> parts, Clock clock) {
        this.client = client;
        this.redis = redis;
        this.parts = parts;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${bank.status.check-every:60000}", initialDelayString = "${bank.status.first-check:10000}")
    public void check() {
        Map<String, Boolean> now = new LinkedHashMap<>();
        for (Part part : parts) {
            now.put(part.key(), switch (part.key()) {
                case "website" -> true;
                case "sessions" -> redisAnswers();
                default -> healthy(part.url());
            });
        }
        latest.putAll(now);
        checkedAt = clock.instant();
        if (Boolean.TRUE.equals(now.get("sessions"))) {
            record(now);
        }
    }

    private boolean healthy(String url) {
        try {
            HttpResponse<Void> answer = client.send(HttpRequest.newBuilder(URI.create(url + "/actuator/health"))
                    .timeout(TIMEOUT).GET().build(), HttpResponse.BodyHandlers.discarding());
            return answer.statusCode() == 200;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean redisAnswers() {
        try {
            redis.hasKey(KEY + "ping");
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private void record(Map<String, Boolean> results) {
        String key = KEY + LocalDate.now(clock);
        try {
            results.forEach((part, up) -> {
                redis.opsForHash().increment(key, part + ":checks", 1);
                if (up) {
                    redis.opsForHash().increment(key, part + ":up", 1);
                }
            });
            redis.expire(key, Duration.ofDays(DAYS + 5));
        } catch (RuntimeException e) {
            log.debug("Could not record the status checks: {}", e.toString());
        }
    }

    /** What the status page shows. History is left empty if Redis can't be read. */
    public View view() {
        LocalDate today = LocalDate.now(clock);
        List<String> dayNames = new ArrayList<>();
        List<Map<Object, Object>> counts = new ArrayList<>();
        for (LocalDate day = today.minusDays(DAYS - 1L); !day.isAfter(today); day = day.plusDays(1)) {
            dayNames.add(day.toString());
            Map<Object, Object> found;
            try {
                found = redis.opsForHash().entries(KEY + day);
            } catch (RuntimeException e) {
                found = Map.of();
            }
            counts.add(found);
        }
        long minutesToday = Duration.between(today.atStartOfDay(ZoneOffset.UTC).toInstant(), clock.instant()).toMinutes();
        List<PartView> views = new ArrayList<>();
        for (Part part : parts) {
            List<Double> days = new ArrayList<>();
            long upTotal = 0;
            long expectedTotal = 0;
            for (int i = 0; i < counts.size(); i++) {
                long checks = number(counts.get(i).get(part.key() + ":checks"));
                long up = number(counts.get(i).get(part.key() + ":up"));
                boolean isToday = i == counts.size() - 1;
                // The website is expected to be checked every minute; for other parts, only checks that ran count.
                long expected = part.key().equals("website") && checks > 0
                        ? Math.max(checks, isToday ? Math.max(1, minutesToday) : 24 * 60) : checks;
                days.add(percent(up, expected));
                upTotal += up;
                expectedTotal += expected;
            }
            views.add(new PartView(part.key(), part.name(), latest.get(part.key()), percent(upTotal, expectedTotal), days));
        }
        boolean allUp = !latest.isEmpty() && latest.values().stream().allMatch(Boolean::booleanValue);
        return new View(checkedAt, allUp, dayNames, views);
    }

    /** Percent to two decimals, or null when nothing was checked. */
    static Double percent(long up, long expected) {
        if (expected <= 0) {
            return null;
        }
        return Math.round(Math.min(up, expected) * 10000.0 / expected) / 100.0;
    }

    private static long number(Object value) {
        return value == null ? 0 : Long.parseLong(value.toString());
    }
}
