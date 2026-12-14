package com.bank.account.overdraft;

import com.bank.account.dto.AccountResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;
import java.math.BigDecimal;
import lombok.RequiredArgsConstructor;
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

    @PutMapping
    public AccountResponse set(@PathVariable Long id, @Valid @RequestBody SetLimit request) {
        return overdrafts.setLimit(id, request.limit());
    }
}
