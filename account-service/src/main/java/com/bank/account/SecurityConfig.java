package com.bank.account;

import com.bank.common.security.ServiceSecurity;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.web.SecurityFilterChain;

/**
 * Writes are staff-only, except that customers may send transfers. @PreAuthorize on the controller
 * adds the per-customer ownership checks.
 */
@Configuration
class SecurityConfig {

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, JwtDecoder decoder) throws Exception {
        return ServiceSecurity.build(http, decoder, requests -> requests
                // Only managers decide on credit, limits, prices, flagged and disputed payments, and big actions.
                .requestMatchers(HttpMethod.POST, "/api/loans/*/approve", "/api/loans/*/reject", "/api/cards",
                        "/api/disputes/*/resolve", "/api/payment-flags/*/review", "/api/approvals/*/approve",
                        "/api/billers", "/api/accounts/*/reactivate").hasAuthority(ServiceSecurity.MANAGER)
                .requestMatchers(HttpMethod.PUT, "/api/accounts/*/overdraft", "/api/cards/*/limit",
                        "/api/exchange-rates/*", "/api/billers/*", "/api/transfer-limit")
                .hasAuthority(ServiceSecurity.MANAGER)
                .requestMatchers(HttpMethod.DELETE, "/api/accounts/*", "/api/transfer-limit")
                .hasAuthority(ServiceSecurity.MANAGER)
                .requestMatchers(HttpMethod.GET, "/api/accounts", "/api/accounts/**").hasAnyRole(ServiceSecurity.PEOPLE)
                .requestMatchers(HttpMethod.POST, "/api/accounts/*/transfer").hasAnyRole(ServiceSecurity.PEOPLE)
                // A customer sets up round-ups on their own accounts; @PreAuthorize keeps them to their own.
                .requestMatchers(HttpMethod.PUT, "/api/accounts/*/round-up").hasAnyRole(ServiceSecurity.PEOPLE)
                .requestMatchers(HttpMethod.DELETE, "/api/accounts/*/round-up").hasAnyRole(ServiceSecurity.PEOPLE)
                // Only the customer says who their nominees are; staff read them.
                .requestMatchers(HttpMethod.PUT, "/api/accounts/*/nominees").hasRole("CUSTOMER")
                // Likewise auto-sweep.
                .requestMatchers(HttpMethod.PUT, "/api/accounts/*/sweep").hasAnyRole(ServiceSecurity.PEOPLE)
                .requestMatchers(HttpMethod.DELETE, "/api/accounts/*/sweep").hasAnyRole(ServiceSecurity.PEOPLE)
                // A customer names their own accounts; @PreAuthorize keeps them to their own.
                .requestMatchers(HttpMethod.PUT, "/api/accounts/*/nickname").hasAnyRole(ServiceSecurity.PEOPLE)
                .requestMatchers(HttpMethod.DELETE, "/api/accounts/*/nickname").hasAnyRole(ServiceSecurity.PEOPLE)
                // A customer sets budgets on their own accounts; @PreAuthorize keeps them to their own.
                .requestMatchers(HttpMethod.PUT, "/api/accounts/*/budgets/*").hasAnyRole(ServiceSecurity.PEOPLE)
                .requestMatchers(HttpMethod.DELETE, "/api/accounts/*/budgets/*").hasAnyRole(ServiceSecurity.PEOPLE)
                // A customer sorts their own payments into categories; @PreAuthorize keeps them to their own.
                .requestMatchers(HttpMethod.PUT, "/api/accounts/*/transactions/*/category")
                .hasAnyRole(ServiceSecurity.PEOPLE)
                .requestMatchers(HttpMethod.DELETE, "/api/accounts/*/transactions/*/category")
                .hasAnyRole(ServiceSecurity.PEOPLE)
                // A customer keeps pots on their own savings accounts; @PreAuthorize keeps them to their own.
                .requestMatchers(HttpMethod.POST, "/api/accounts/*/pots", "/api/accounts/*/pots/*/add",
                        "/api/accounts/*/pots/*/take").hasAnyRole(ServiceSecurity.PEOPLE)
                .requestMatchers(HttpMethod.DELETE, "/api/accounts/*/pots/*").hasAnyRole(ServiceSecurity.PEOPLE)
                // A customer opens and closes fixed and recurring deposits from their own accounts; likewise.
                .requestMatchers(HttpMethod.POST, "/api/accounts/*/fixed-deposits",
                        "/api/accounts/*/fixed-deposits/*/close").hasAnyRole(ServiceSecurity.PEOPLE)
                .requestMatchers(HttpMethod.POST, "/api/accounts/*/recurring-deposits",
                        "/api/accounts/*/recurring-deposits/*/close").hasAnyRole(ServiceSecurity.PEOPLE)
                // A customer sets their own savings goals; @PreAuthorize keeps them to their own accounts.
                .requestMatchers(HttpMethod.PUT, "/api/accounts/*/goal").hasAnyRole(ServiceSecurity.PEOPLE)
                .requestMatchers(HttpMethod.DELETE, "/api/accounts/*/goal").hasAnyRole(ServiceSecurity.PEOPLE)
                // Likewise their own spending alerts.
                .requestMatchers(HttpMethod.PUT, "/api/accounts/*/spending-alert").hasAnyRole(ServiceSecurity.PEOPLE)
                .requestMatchers(HttpMethod.DELETE, "/api/accounts/*/spending-alert").hasAnyRole(ServiceSecurity.PEOPLE)
                .requestMatchers("/api/accounts", "/api/accounts/**").hasRole("STAFF")
                // Loans: customers ask and may cancel their own request; staff decide; both read and
                // repay. LoanService checks that a customer only touches their own loans.
                .requestMatchers(HttpMethod.GET, "/api/loans", "/api/loans/**").hasAnyRole(ServiceSecurity.PEOPLE)
                .requestMatchers(HttpMethod.POST, "/api/loans", "/api/loans/*/cancel").hasRole("CUSTOMER")
                .requestMatchers(HttpMethod.POST, "/api/loans/*/approve", "/api/loans/*/reject").hasRole("STAFF")
                .requestMatchers(HttpMethod.POST, "/api/loans/*/repay", "/api/loans/*/pay-off")
                .hasAnyRole(ServiceSecurity.PEOPLE)
                // Cards: staff issue them, record purchases, change limits and close them; both read,
                // pay and freeze. CardService checks that a customer only touches their own cards.
                .requestMatchers(HttpMethod.GET, "/api/cards", "/api/cards/**").hasAnyRole(ServiceSecurity.PEOPLE)
                .requestMatchers(HttpMethod.POST, "/api/cards/*/payments", "/api/cards/*/freeze",
                        "/api/cards/*/unfreeze", "/api/cards/freeze-all", "/api/cards/*/replace")
                .hasAnyRole(ServiceSecurity.PEOPLE)
                .requestMatchers(HttpMethod.PUT, "/api/cards/*/cashback").hasAnyRole(ServiceSecurity.PEOPLE)
                // Spending controls: the customer for their own card (CardService checks), or staff.
                .requestMatchers(HttpMethod.PUT, "/api/cards/*/controls").hasAnyRole(ServiceSecurity.PEOPLE)
                .requestMatchers("/api/cards", "/api/cards/**").hasRole("STAFF")
                // Scheduled payments: customers and staff both set up, list and cancel them.
                // ScheduledPaymentService checks that a customer only touches their own.
                .requestMatchers(HttpMethod.GET, "/api/scheduled-payments").hasAnyRole(ServiceSecurity.PEOPLE)
                .requestMatchers(HttpMethod.POST, "/api/scheduled-payments", "/api/scheduled-payments/*/cancel")
                .hasAnyRole(ServiceSecurity.PEOPLE)
                // Money requests: only customers ask, pay, decline and cancel; staff can read them.
                // MoneyRequestService keeps customers to the requests they sent or were sent.
                .requestMatchers(HttpMethod.GET, "/api/money-requests").hasAnyRole(ServiceSecurity.PEOPLE)
                .requestMatchers(HttpMethod.POST, "/api/money-requests", "/api/money-requests/split",
                        "/api/money-requests/*/pay",
                        "/api/money-requests/*/decline", "/api/money-requests/*/cancel").hasRole("CUSTOMER")
                // The dashboard and reports are for staff.
                .requestMatchers("/api/dashboard", "/api/reports/**").hasRole("STAFF")
                // Flagged payments are for staff to review.
                .requestMatchers("/api/payment-flags", "/api/payment-flags/**").hasRole("STAFF")
                // Disputes: customers report payments, staff decide, both read. Disputes keeps customers
                // to their own payments.
                .requestMatchers(HttpMethod.GET, "/api/disputes").hasAnyRole(ServiceSecurity.PEOPLE)
                .requestMatchers(HttpMethod.POST, "/api/disputes").hasRole("CUSTOMER")
                .requestMatchers(HttpMethod.POST, "/api/disputes/*/resolve").hasRole("STAFF")
                // Bills: staff keep the billers; customers pay them; both see billers and past payments.
                .requestMatchers(HttpMethod.GET, "/api/billers", "/api/bill-payments").hasAnyRole(ServiceSecurity.PEOPLE)
                .requestMatchers("/api/billers", "/api/billers/*").hasRole("STAFF")
                .requestMatchers(HttpMethod.POST, "/api/bill-payments").hasRole("CUSTOMER")
                // Payees: customers and staff both save, list and remove them. PayeeService checks
                // that a customer only touches their own.
                .requestMatchers(HttpMethod.GET, "/api/payees").hasAnyRole(ServiceSecurity.PEOPLE)
                .requestMatchers(HttpMethod.POST, "/api/payees").hasAnyRole(ServiceSecurity.PEOPLE)
                .requestMatchers(HttpMethod.DELETE, "/api/payees/*").hasAnyRole(ServiceSecurity.PEOPLE)
                // Daily transfer limits: both read them; staff set a customer's, a customer only lowers their own.
                .requestMatchers(HttpMethod.GET, "/api/transfer-limit").hasAnyRole(ServiceSecurity.PEOPLE)
                .requestMatchers("/api/transfer-limit/own").hasRole("CUSTOMER")
                .requestMatchers("/api/transfer-limit").hasRole("STAFF")
                // Pay by name: both read a name and look names up; only a customer picks their own; both remove it.
                .requestMatchers(HttpMethod.GET, "/api/payment-address", "/api/payment-address/lookup")
                .hasAnyRole(ServiceSecurity.PEOPLE)
                .requestMatchers(HttpMethod.PUT, "/api/payment-address").hasRole("CUSTOMER")
                .requestMatchers(HttpMethod.DELETE, "/api/payment-address").hasAnyRole(ServiceSecurity.PEOPLE)
                // Second approval: staff only.
                .requestMatchers("/api/approvals", "/api/approvals/**").hasRole("STAFF")
                // Exchange rates: both read them and ask for a quote (for an account they may use); staff set them.
                .requestMatchers(HttpMethod.GET, "/api/exchange-rates", "/api/exchange-rates/quote")
                .hasAnyRole(ServiceSecurity.PEOPLE)
                .requestMatchers(HttpMethod.PUT, "/api/exchange-rates/*").hasRole("STAFF")
                // Children: both read a family (a customer only their own); staff link and unlink; only the parent
                // sets pocket money and limits. Children checks the caller is the child's parent.
                .requestMatchers(HttpMethod.GET, "/api/children", "/api/children/*/accounts/*/transactions")
                .hasAnyRole(ServiceSecurity.PEOPLE)
                .requestMatchers("/api/children/*/pocket-money", "/api/children/*/limit").hasRole("CUSTOMER")
                .requestMatchers("/api/children", "/api/children/*").hasRole("STAFF")
                // Download my data: customers only, each their own. The gateway asks for it.
                .requestMatchers(HttpMethod.GET, "/api/my-data").hasRole("CUSTOMER"));
    }
}
