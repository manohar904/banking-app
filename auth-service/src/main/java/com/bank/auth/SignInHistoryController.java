package com.bank.auth;

import com.bank.common.security.Callers;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** The signed-in person's own recent sign-ins; nobody else's, not even for staff. */
@RestController
@RequiredArgsConstructor
class SignInHistoryController {

    private final SignInHistory history;

    @GetMapping("/api/auth/sign-ins")
    List<SignInHistory.Entry> mine(@AuthenticationPrincipal Jwt token) {
        return history.of(Callers.userIdOf(token));
    }
}
