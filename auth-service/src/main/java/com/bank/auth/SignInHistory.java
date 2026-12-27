package com.bank.auth;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Each person's sign-ins and failed tries over the last {@value #DAYS} days, for them to look through. Tries over
 * the sign-in limit are not kept, so nobody can fill someone's list by guessing. Each write is one statement that
 * does nothing when nobody has that email, so an unknown email is answered in the same way as a known one.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SignInHistory {

    static final int DAYS = 90;
    static final int SHOWN = 30;

    public enum Outcome { SIGNED_IN, WRONG_PASSWORD, WRONG_CODE }

    public record Entry(Outcome outcome, String browser, String network, Instant at) {
    }

    private final JdbcTemplate jdbc;

    /** Newest first. */
    public List<Entry> of(long userId) {
        return jdbc.query("select outcome, browser, network, at from sign_in_history where user_id = ? "
                + "order by id desc limit ?", (row, number) -> new Entry(Outcome.valueOf(row.getString(1)),
                row.getString(2), row.getString(3), row.getTimestamp(4).toInstant()), userId, SHOWN);
    }

    void signedIn(long userId, String browser, String network) {
        jdbc.update("insert into sign_in_history (user_id, outcome, browser, network) "
                + "select id, 'SIGNED_IN', ?, ? from users where id = ?", browserName(browser), networkName(network), userId);
    }

    void wrongPassword(String email, String browser, String network) {
        jdbc.update("insert into sign_in_history (user_id, outcome, browser, network) "
                + "select id, 'WRONG_PASSWORD', ?, ? from users where email = ?", browserName(browser),
                networkName(network), email == null ? "" : email.trim().toLowerCase(Locale.ROOT));
    }

    /** Whose code it is, to be asked before checking it: a code tried too often is thrown away. Null when unknown. */
    Long ownerOf(UUID codeId) {
        return jdbc.queryForList("select user_id from sign_in_codes where id = ?", Long.class, codeId).stream()
                .findFirst().orElse(null);
    }

    void wrongCode(long userId, String browser, String network) {
        jdbc.update("insert into sign_in_history (user_id, outcome, browser, network) "
                + "select id, 'WRONG_CODE', ?, ? from users where id = ?", browserName(browser), networkName(network), userId);
    }

    @Scheduled(cron = "0 50 3 * * *")
    public void forgetOld() {
        int removed = jdbc.update("delete from sign_in_history where at < now() - make_interval(days => ?)", DAYS);
        if (removed > 0) {
            log.info("Forgot {} sign-ins older than {} days", removed, DAYS);
        }
    }

    private static String browserName(String browser) {
        return shortened(browser, "Unknown browser", 60);
    }

    private static String networkName(String network) {
        return shortened(network, "Unknown network", 30);
    }

    private static String shortened(String text, String otherwise, int most) {
        return text == null || text.isBlank() ? otherwise : text.substring(0, Math.min(most, text.length()));
    }
}
