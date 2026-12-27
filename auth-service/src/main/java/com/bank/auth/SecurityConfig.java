package com.bank.auth;

import com.bank.common.security.ServiceSecurity;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.web.SecurityFilterChain;

@Configuration
class SecurityConfig {

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, JwtDecoder decoder) throws Exception {
        return ServiceSecurity.build(http, decoder, requests -> requests
                // All staff see who works here; managers add, approve and change colleagues.
                .requestMatchers(HttpMethod.GET, "/api/auth/staff").hasRole("STAFF")
                .requestMatchers("/api/auth/staff", "/api/auth/staff/**").hasAuthority(ServiceSecurity.MANAGER)
                // Download my data: customers only, each their own. The gateway asks for it.
                .requestMatchers(HttpMethod.GET, "/api/auth/my-data").hasRole("CUSTOMER")
                .requestMatchers("/api/auth/**").hasAnyRole(ServiceSecurity.PEOPLE)
                .requestMatchers("/api/customers/*/login").hasRole("STAFF"));
    }

    /** Stores hashes with an algorithm prefix, so the algorithm can be upgraded later. */
    @Bean
    PasswordEncoder passwordEncoder() {
        return PasswordEncoderFactories.createDelegatingPasswordEncoder();
    }

    /** Also spends the time of a hash check on an unknown email, so timing does not reveal who exists. */
    @Bean
    AuthenticationManager credentialChecker(UserDetailsService users, PasswordEncoder encoder) {
        DaoAuthenticationProvider provider = new DaoAuthenticationProvider(users);
        provider.setPasswordEncoder(encoder);
        return new ProviderManager(provider);
    }
}
