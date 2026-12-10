package com.bank.account.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/** A name for an account, such as "Bills". Control characters are refused. */
public record NicknameRequest(
        @NotBlank @Size(max = 30)
        @Pattern(regexp = "[^\\p{Cntrl}]*", message = "must not contain control characters")
        String nickname) {
}
