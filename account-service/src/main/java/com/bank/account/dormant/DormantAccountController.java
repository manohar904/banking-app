package com.bank.account.dormant;

import com.bank.account.AccountService;
import com.bank.account.dto.AccountResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** Lets money leave a dormant account again. Staff only; see SecurityConfig. */
@RestController
@RequiredArgsConstructor
class DormantAccountController {

    private final DormantAccounts dormant;
    private final AccountService accounts;

    @PostMapping("/api/accounts/{id}/reactivate")
    AccountResponse reactivate(@PathVariable Long id) {
        dormant.reactivate(id);
        return accounts.get(id);
    }
}
