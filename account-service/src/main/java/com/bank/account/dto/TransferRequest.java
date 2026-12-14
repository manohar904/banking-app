package com.bank.account.dto;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.math.BigDecimal;
import java.util.UUID;

/**
 * Where the money goes and how much. Amount limits match MoneyRequest. A large transfer a customer sends needs a
 * code: the first try is answered 428 with a confirmationId, and the code is emailed; send the transfer again with
 * both.
 */
public record TransferRequest(
        @NotNull
        @Pattern(regexp = "\\d{12}", message = "must be a 12-digit account number")
        String toAccountNumber,

        @NotNull
        @DecimalMin("0.01")
        @Digits(integer = 17, fraction = 2)
        BigDecimal amount,

        UUID confirmationId,

        @Pattern(regexp = "\\d{6}", message = "is the 6 digits from the email")
        String code) {

    public TransferRequest(String toAccountNumber, BigDecimal amount) {
        this(toAccountNumber, amount, null, null);
    }
}
