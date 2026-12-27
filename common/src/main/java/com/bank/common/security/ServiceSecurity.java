package com.bank.common.security;

import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.annotation.web.configurers.AuthorizeHttpRequestsConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;

/**
 * The filter chain every service behind the gateway uses. Each service adds its own /api rules.
 * Anything not listed is refused, and /internal is only for other services.
 */
public final class ServiceSecurity {

    public static final String[] PEOPLE = {"STAFF", "CUSTOMER"};

    private static final String STAFF_ROLE_PREFIX = "STAFF_";
    /** The authority of a manager, for what only they may do: requests...hasAuthority(ServiceSecurity.MANAGER). */
    public static final String MANAGER = STAFF_ROLE_PREFIX + StaffRole.MANAGER;
    private static final String TELLER = STAFF_ROLE_PREFIX + StaffRole.TELLER;

    private ServiceSecurity() {
    }

    public static SecurityFilterChain build(HttpSecurity http, JwtDecoder decoder,
            Customizer<AuthorizeHttpRequestsConfigurer<HttpSecurity>.AuthorizationManagerRequestMatcherRegistry> apiRules)
            throws Exception {
        AuthenticationEntryPoint unauthenticated = (request, response, exception) ->
                Problems.write(response, HttpStatus.UNAUTHORIZED, "Please sign in.");
        AccessDeniedHandler denied = (request, response, exception) ->
                Problems.write(response, HttpStatus.FORBIDDEN, whyDenied());
        JwtAuthenticationConverter roles = new JwtAuthenticationConverter();
        roles.setJwtGrantedAuthoritiesConverter(jwt -> authorities(jwt));

        http
                .authorizeHttpRequests(requests -> {
                    // Metrics are open to the private network. Only the gateway has a published port.
                    // Public keys are safe to show anyone; they only check tokens, never make them.
                    requests.requestMatchers("/actuator/health", "/actuator/prometheus", "/error",
                                    InternalTokens.PUBLIC_KEYS_PATH).permitAll()
                            .requestMatchers("/internal/**").hasRole(InternalTokens.SERVICE_ROLE);
                    // Before the rules of the service, so none of them has to remember it.
                    requests.requestMatchers(ServiceSecurity::isChangeByReadOnlyStaff).denyAll();
                    apiRules.customize(requests);
                    requests.anyRequest().denyAll();
                })
                .oauth2ResourceServer(server -> server
                        .jwt(jwt -> jwt.decoder(decoder).jwtAuthenticationConverter(roles))
                        .authenticationEntryPoint(unauthenticated)
                        .accessDeniedHandler(denied))
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint(unauthenticated)
                        .accessDeniedHandler(denied))
                // Sessions and CSRF protection live in the gateway. Here every call carries a token.
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .csrf(AbstractHttpConfigurer::disable);
        return http.build();
    }

    /** The role itself, and for staff what kind of staff they are. */
    private static List<GrantedAuthority> authorities(Jwt jwt) {
        List<GrantedAuthority> authorities = new ArrayList<>();
        authorities.add(new SimpleGrantedAuthority("ROLE_" + jwt.getClaimAsString(InternalTokens.ROLE_CLAIM)));
        String staffRole = jwt.getClaimAsString(InternalTokens.STAFF_ROLE_CLAIM);
        if (staffRole != null) {
            authorities.add(new SimpleGrantedAuthority(STAFF_ROLE_PREFIX + staffRole));
        }
        return authorities;
    }

    private static String whyDenied() {
        Authentication caller = SecurityContextHolder.getContext().getAuthentication();
        if (caller == null || !Callers.isStaff(caller) || Callers.isManager(caller)) {
            return "You do not have access to this.";
        }
        boolean hasRole = caller.getAuthorities().stream()
                .anyMatch(authority -> String.valueOf(authority.getAuthority()).startsWith(STAFF_ROLE_PREFIX));
        return hasRole ? "Your staff role does not allow this. Ask a manager."
                // Signed in since before there were staff roles.
                : "Please sign out and sign in again to do this.";
    }

    /** Auditors, and staff whose session is from before there were roles, change only their own sign-in. */
    private static boolean isChangeByReadOnlyStaff(HttpServletRequest request) {
        if (request.getMethod().equals("GET") || request.getMethod().equals("HEAD")) {
            return false;
        }
        String path = request.getRequestURI();
        if (path.startsWith("/api/auth/") && !path.startsWith("/api/auth/staff")) {
            return false;
        }
        Authentication caller = SecurityContextHolder.getContext().getAuthentication();
        return caller != null && Callers.isStaff(caller) && caller.getAuthorities().stream()
                .noneMatch(authority -> MANAGER.equals(authority.getAuthority()) || TELLER.equals(authority.getAuthority()));
    }
}
