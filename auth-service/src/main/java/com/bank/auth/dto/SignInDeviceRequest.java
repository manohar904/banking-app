package com.bank.auth.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * From the gateway after a sign-in: which browser it was, as the hash of its device cookie, and the
 * plain names shown to the person. Never the address itself.
 */
public record SignInDeviceRequest(
        @NotBlank @Pattern(regexp = "[0-9a-f]{64}") String device,
        @NotBlank @Size(max = 60) String browser,
        @NotBlank @Size(max = 30) String network) {
}
