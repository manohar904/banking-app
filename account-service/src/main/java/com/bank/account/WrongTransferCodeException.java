package com.bank.account;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** The code was wrong. Its own type so the transaction still commits the try being counted. */
public class WrongTransferCodeException extends ResponseStatusException {

    WrongTransferCodeException(String reason) {
        super(HttpStatus.UNPROCESSABLE_CONTENT, reason);
    }
}
