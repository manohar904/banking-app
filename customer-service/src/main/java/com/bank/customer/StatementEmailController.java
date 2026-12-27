package com.bank.customer;

import com.bank.customer.dto.CustomerResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** A customer asks for their statements by email, or stops them. Only they can: it sends account details by email. */
@RestController
@RequiredArgsConstructor
class StatementEmailController {

    record StatementEmailsRequest(@NotNull Boolean enabled) {
    }

    private final StatementEmails emails;

    @PreAuthorize("@access.canViewCustomer(authentication, #id)")
    @PutMapping("/api/customers/{id}/statement-emails")
    CustomerResponse set(@PathVariable Long id, @Valid @RequestBody StatementEmailsRequest request) {
        return emails.set(id, request.enabled());
    }
}
