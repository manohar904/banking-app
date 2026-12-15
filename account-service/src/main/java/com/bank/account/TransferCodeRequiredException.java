package com.bank.account;

import java.util.UUID;

/**
 * A large transfer needs the code just emailed. Answered 428 with confirmationId and sentTo, so the page can ask
 * for the code and send the transfer again with both.
 */
public class TransferCodeRequiredException extends RuntimeException {

    private final UUID confirmationId;
    private final String sentTo;
    private final int minutes;

    TransferCodeRequiredException(UUID confirmationId, String sentTo, int minutes) {
        super("To send this much, enter the code we emailed to " + sentTo + ". It works for " + minutes + " minutes.");
        this.confirmationId = confirmationId;
        this.sentTo = sentTo;
        this.minutes = minutes;
    }

    public UUID confirmationId() {
        return confirmationId;
    }

    public String sentTo() {
        return sentTo;
    }

    public int minutes() {
        return minutes;
    }
}
