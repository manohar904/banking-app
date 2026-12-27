package com.bank.customer;

import com.bank.common.security.ServiceSecurity;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.web.SecurityFilterChain;

/** Writes are staff-only. @PreAuthorize on the controller adds the per-customer ownership check. */
@Configuration
class SecurityConfig {

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, JwtDecoder decoder) throws Exception {
        return ServiceSecurity.build(http, decoder, requests -> requests
                // Notes about a customer are for staff only; customers never see them.
                .requestMatchers("/api/customers/*/notes", "/api/customers/*/notes/**").hasRole("STAFF")
                .requestMatchers(HttpMethod.DELETE, "/api/customers/*").hasAuthority(ServiceSecurity.MANAGER)
                .requestMatchers(HttpMethod.GET, "/api/customers").hasRole("STAFF")
                .requestMatchers(HttpMethod.GET, "/api/customers/*").hasAnyRole(ServiceSecurity.PEOPLE)
                // Only the customer asks for statements by email; staff see whether they have.
                .requestMatchers(HttpMethod.PUT, "/api/customers/*/statement-emails").hasRole("CUSTOMER")
                .requestMatchers("/api/customers", "/api/customers/*", "/api/customers/*/transaction-emails")
                .hasRole("STAFF")
                // Help: customers ask and staff write to a customer first; both sides read, reply, mark read
                // and close. HelpService checks that a customer only touches their own conversations.
                .requestMatchers("/api/help-requests", "/api/help-requests/*", "/api/help-requests/*/messages",
                        "/api/help-requests/*/read", "/api/help-requests/*/close")
                .hasAnyRole(ServiceSecurity.PEOPLE)
                // Download my data: customers only, each their own. The gateway asks for it.
                .requestMatchers(HttpMethod.GET, "/api/my-data").hasRole("CUSTOMER")
                // Notifications: each customer reads their own. Staff have none.
                .requestMatchers("/api/notifications", "/api/notifications/read").hasRole("CUSTOMER"));
    }
}
