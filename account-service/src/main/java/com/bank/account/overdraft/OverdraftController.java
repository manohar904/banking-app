package com.bank.account.overdraft;

import com.bank.account.AccountService;
import com.bank.account.approval.Approvals;
import com.bank.account.dto.AccountResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;
import java.math.BigDecimal;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Staff set a checking account's overdraft limit; 0 removes it. Staff only; see SecurityConfig. */
@RestController
@RequestMapping("/api/accounts/{id}/overdraft")
@RequiredArgsConstructor
public class OverdraftController {

    public record SetLimit(@NotNull @DecimalMin("0.00") @Digits(integer = 17, fraction = 2) BigDecimal limit) {
    }

    private final Overdrafts overdrafts;
    private final AccountService accounts;
    private final Approvals approvals;

    /** Any increase waits for a second member of staff (202 with the request); see Approvals. Lowering doesn't. */
    @PutMapping
    public ResponseEntity<?> set(@PathVariable Long id, @Valid @RequestBody SetLimit request, Authentication caller) {
        AccountResponse account = accounts.get(id);
        if (approvals.neededForRaise(account.overdraftLimit(), request.limit())) {
            return approvals.ask(caller, Approvals.Kind.OVERDRAFT, account.customerId(),
                    Map.of("accountId", id, "limit", request.limit()), "Overdraft of account " + account.accountNumber()
                            + " raised from " + account.overdraftLimit().toPlainString() + " to "
                            + request.limit().toPlainString() + " " + account.currency());
        }
        return ResponseEntity.ok(overdrafts.setLimit(id, request.limit()));
    }
}
