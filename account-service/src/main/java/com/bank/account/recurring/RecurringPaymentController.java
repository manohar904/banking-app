package com.bank.account.recurring;

import com.bank.account.AccountService;
import com.bank.account.recurring.RecurringPayments.Found;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Payments the account makes regularly, found from its history. The account's owner and staff may see them. */
@RestController
@RequestMapping("/api/accounts/{id}/recurring")
@RequiredArgsConstructor
public class RecurringPaymentController {

    private final RecurringPayments recurringPayments;
    private final AccountService accountService;

    @PreAuthorize("@access.canViewAccount(authentication, #id)")
    @GetMapping
    public List<Found> list(@PathVariable Long id) {
        accountService.get(id); // an unknown account is a 404, not an empty list
        return recurringPayments.forAccount(id);
    }
}
