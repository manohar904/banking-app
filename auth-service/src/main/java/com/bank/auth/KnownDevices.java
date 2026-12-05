package com.bank.auth;

import com.bank.common.events.DomainEvents;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Remembers which browsers each customer signs in from, and tells them when one they have not used
 * before signs in: by email and in the app, through a NEW_DEVICE_SIGNED_IN event that
 * customer-service turns into both.
 *
 * <p>The very first browser recorded for someone is not reported, so nobody is told about their own
 * first sign-in, or about the first sign-in after this was added. Staff have no customer record to
 * tell, so only customers are tracked.
 */
@Slf4j
@Service
public class KnownDevices {

    static final String NEW_DEVICE = "NEW_DEVICE_SIGNED_IN";

    private final JdbcTemplate jdbc;
    private final AppUserRepository users;
    private final DomainEvents events;

    KnownDevices(JdbcTemplate jdbc, AppUserRepository users, DomainEvents events) {
        this.jdbc = jdbc;
        this.users = users;
        this.events = events;
    }

    /** Records the sign-in. True when it was from a new device and the person is being told. */
    @Transactional
    public boolean signedIn(long userId, String deviceHash, String browser, String network) {
        AppUser user = users.findById(userId).orElse(null);
        if (user == null || user.getCustomerId() == null) {
            return false;
        }
        if (jdbc.update("update known_devices set last_seen_at = now() where user_id = ? and device_hash = ?",
                userId, deviceHash) > 0) {
            return false;
        }
        boolean first = Boolean.TRUE.equals(jdbc.queryForObject(
                "select not exists (select 1 from known_devices where user_id = ?)", Boolean.class, userId));
        // Nothing added means another sign-in from this browser got there first, and that one tells them.
        int added = jdbc.update("insert into known_devices (user_id, device_hash) values (?, ?) on conflict do nothing",
                userId, deviceHash);
        if (added == 0 || first) {
            return false;
        }
        events.record(NEW_DEVICE, user.getCustomerId(), Map.of(
                "customerId", user.getCustomerId(), "browser", browser, "network", network));
        return true;
    }

    /** A browser unused for this long is a stranger again: browsers drop the cookie by then anyway. */
    @Scheduled(cron = "0 40 3 * * *")
    @Transactional
    public void forgetUnused() {
        int removed = jdbc.update("delete from known_devices where last_seen_at < now() - interval '400 days'");
        if (removed > 0) {
            log.info("Forgot {} devices unused for 400 days", removed);
        }
    }
}
