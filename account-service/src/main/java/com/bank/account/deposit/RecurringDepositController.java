package com.bank.account.deposit;

import com.bank.account.deposit.RecurringDeposits.Deposits;
import com.bank.account.deposit.RecurringDeposits.NewDeposit;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Recurring deposits from one account, for whoever may use the account and for staff. Each call answers with them all. */
@RestController
@RequestMapping("/api/accounts/{id}/recurring-deposits")
@RequiredArgsConstructor
public class RecurringDepositController {

    private final RecurringDeposits deposits;

    @PreAuthorize("@access.canViewAccount(authentication, #id)")
    @GetMapping
    public Deposits list(@PathVariable Long id) {
        return deposits.list(id);
    }

    @PreAuthorize("@access.canViewAccount(authentication, #id)")
    @PostMapping
    public Deposits open(@PathVariable Long id, @Valid @RequestBody NewDeposit request) {
        return deposits.open(id, request);
    }

    /** Before it matures, so with less interest. */
    @PreAuthorize("@access.canViewAccount(authentication, #id)")
    @PostMapping("/{depositId}/close")
    public Deposits close(@PathVariable Long id, @PathVariable Long depositId) {
        return deposits.closeEarly(id, depositId);
    }
}
