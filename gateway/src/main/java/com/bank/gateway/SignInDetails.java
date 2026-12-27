package com.bank.gateway;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.security.web.authentication.WebAuthenticationDetails;

/** Where a sign-in comes from: the address, and the plain browser name shown in the person's sign-in history. */
class SignInDetails extends WebAuthenticationDetails {

    private final String browser;

    SignInDetails(HttpServletRequest request) {
        super(request);
        this.browser = DeviceNames.browser(request.getHeader(HttpHeaders.USER_AGENT));
    }

    String browser() {
        return browser;
    }
}
