package com.bank.account;

import java.time.YearMonth;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** For customer-service, which emails them. The gateway does not route /internal, and it requires a service token. */
@RestController
@RequiredArgsConstructor
class InternalStatementController {

    private final AccountStatements statements;

    /** The month's PDF for each account the customer owns and had by the end of it. */
    @GetMapping("/internal/customers/{customerId}/statements")
    List<AccountStatements.File> statements(@PathVariable Long customerId, @RequestParam YearMonth month) {
        return statements.forCustomer(customerId, month);
    }
}
