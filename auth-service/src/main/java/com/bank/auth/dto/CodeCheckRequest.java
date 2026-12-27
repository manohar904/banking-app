package com.bank.auth.dto;

import java.util.UUID;

/** A sign-in code as typed, which code it answers, and plain names for where it was typed. */
public record CodeCheckRequest(UUID codeId, String code, String browser, String network) {

    /** Keeps the code out of logs and error messages. */
    @Override
    public String toString() {
        return "CodeCheckRequest[codeId=" + codeId + "]";
    }
}
