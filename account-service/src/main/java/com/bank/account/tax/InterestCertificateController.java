package com.bank.account.tax;

import com.bank.account.AccountController;
import com.bank.account.AccountStatements;
import com.bank.account.statement.StatementPdf;
import com.bank.common.security.Callers;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** A customer's interest certificate for a financial year; see InterestCertificates. */
@RestController
@RequiredArgsConstructor
public class InterestCertificateController {

    private final InterestCertificates certificates;

    /** year: the one the financial year starts in (2025 for 2025-26). A customer gets their own; staff say whose. */
    @GetMapping(value = "/api/accounts/interest-certificate", produces = StatementPdf.CONTENT_TYPE)
    public ResponseEntity<byte[]> certificate(Authentication caller, @RequestParam int year,
            @RequestParam(required = false) Long customerId) {
        Long whose = Callers.isStaff(caller) ? customerId : Callers.customerIdOf(caller);
        if (whose == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Say whose certificate: customerId=.");
        }
        AccountStatements.File file = certificates.forYear(whose, year);
        return AccountController.asDownload(file.name(), file.content());
    }
}
