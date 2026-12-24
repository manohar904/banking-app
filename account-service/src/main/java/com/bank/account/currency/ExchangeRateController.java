package com.bank.account.currency;

import com.bank.account.Account;
import com.bank.account.AccountRepository;
import com.bank.account.currency.ExchangeRates.Conversion;
import com.bank.account.currency.ExchangeRates.Rate;
import com.bank.account.currency.ExchangeRates.Rates;
import com.bank.common.ResourceNotFoundException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;
import java.math.BigDecimal;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Exchange rates: everyone reads them, staff set them (see SecurityConfig), and a quote shows what will arrive. */
@RestController
@RequestMapping("/api/exchange-rates")
@RequiredArgsConstructor
public class ExchangeRateController {

    public record NewRate(@NotNull @DecimalMin(value = "0.000001") @Digits(integer = 13, fraction = 6) BigDecimal inrPerUnit) {
    }

    private final ExchangeRates rates;
    private final AccountRepository accounts;

    @GetMapping
    public Rates all() {
        return rates.all();
    }

    @PutMapping("/{currency}")
    public Rate set(@PathVariable String currency, @Valid @RequestBody NewRate rate) {
        return rates.set(currency, rate.inrPerUnit());
    }

    /**
     * What arrives if amount is sent from this account to that account number, before sending it: converted, at the
     * customer's rate, when the two are in different currencies.
     */
    @PreAuthorize("@access.canViewAccount(authentication, #fromAccountId)")
    @GetMapping("/quote")
    public Conversion quote(@RequestParam Long fromAccountId, @RequestParam String toAccountNumber,
            @RequestParam BigDecimal amount) {
        Account from = accounts.findById(fromAccountId)
                .orElseThrow(() -> new ResourceNotFoundException("Account " + fromAccountId + " not found."));
        Account to = accounts.findByAccountNumber(toAccountNumber)
                .orElseThrow(() -> new ResourceNotFoundException("No account has the number " + toAccountNumber + "."));
        if (amount.signum() <= 0 || amount.scale() > 2) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Enter an amount, with at most 2 decimals.");
        }
        return rates.convert(from.getCurrency(), to.getCurrency(), amount);
    }
}
