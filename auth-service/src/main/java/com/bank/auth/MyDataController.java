package com.bank.auth;

import com.bank.common.data.PersonalDataExport;
import com.bank.common.security.Callers;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * "Download my data": this service's part, for the signed-in customer only. Never the password hash, codes or reset
 * links; browsers are only known by a hash, so only when each was first and last seen.
 */
@RestController
@RequiredArgsConstructor
class MyDataController {

    private final JdbcTemplate jdbc;

    @GetMapping("/api/auth/my-data")
    @Transactional(readOnly = true)
    public Map<String, List<Map<String, Object>>> myData(@AuthenticationPrincipal Jwt token) {
        long user = Callers.userIdOf(token);
        return new PersonalDataExport(jdbc)
                .add("sign-in", """
                        select email, two_step_enabled, created_at, updated_at
                        from users where id = ?""", user)
                .add("known-browsers", """
                        select first_seen_at, last_seen_at
                        from known_devices where user_id = ? order by first_seen_at""", user)
                .add("sign-ins", """
                        select outcome, browser, network, at
                        from sign_in_history where user_id = ? order by id""", user)
                .parts();
    }
}
