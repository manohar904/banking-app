package com.bank.account.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

/** The customer to make a joint holder of an account. */
public record HolderRequest(@NotNull @Positive Long customerId) {
}
