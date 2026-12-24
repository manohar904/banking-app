package com.bank.account.dto;

import com.bank.account.AccountType;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

/** currency: INR when left out, or one of the foreign currencies (ExchangeRates), which needs its rate set first. */
public record CreateAccountRequest(
        @NotNull Long customerId,
        @NotNull AccountType type,
        @Pattern(regexp = "INR|USD|EUR|GBP|AED", message = "must be INR, USD, EUR, GBP or AED") String currency) {

    public String currencyOrHome() {
        return currency == null ? "INR" : currency;
    }
}
