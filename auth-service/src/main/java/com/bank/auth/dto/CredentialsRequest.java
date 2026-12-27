package com.bank.auth.dto;

/**
 * browser and network are plain names for the person's sign-in history; null from a caller that does not say.
 * clientAddress is the browser's address as the gateway saw it. Empty when the caller does not know it.
 */
public record CredentialsRequest(String email, String password, String clientAddress, String browser,
        String network) {

    /** Keeps the password out of logs and error messages. */
    @Override
    public String toString() {
        return "CredentialsRequest[email=" + email + ", clientAddress=" + clientAddress + "]";
    }
}
