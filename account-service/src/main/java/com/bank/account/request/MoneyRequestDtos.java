package com.bank.account.request;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** What the money requests API takes and gives back. */
public final class MoneyRequestDtos {

    private MoneyRequestDtos() {
    }

    /** Asks the owner of fromAccountNumber for amount, to be paid into the asker's toAccountId. */
    public record NewRequest(
            @NotNull Long toAccountId,
            @NotNull @Pattern(regexp = "[0-9]{12}", message = "must be a 12-digit account number")
            String fromAccountNumber,
            @NotNull @DecimalMin("0.01") @Digits(integer = 17, fraction = 2) BigDecimal amount,
            @Size(max = 100) String note) {
    }

    public record Payment(@NotNull Long fromAccountId) {
    }

    /**
     * Splits total equally between the people whose account numbers are given and, with includeMe, the
     * asker too, and asks each of them for their share, to be paid into the asker's toAccountId.
     */
    public record NewSplit(
            @NotNull Long toAccountId,
            @NotNull @DecimalMin("0.01") @Digits(integer = 17, fraction = 2) BigDecimal total,
            boolean includeMe,
            @NotNull @Size(min = 1, max = MAX_SPLIT_PEOPLE, message = "name between 1 and " + MAX_SPLIT_PEOPLE + " people")
            List<@NotNull @Pattern(regexp = "[0-9]{12}", message = "must be a 12-digit account number") String> accountNumbers,
            @Size(max = 100) String note) {
    }

    /** Most people one bill can be split with, besides the asker. */
    public static final int MAX_SPLIT_PEOPLE = 10;

    /** The requests a split sent, and the asker's own share (zero when they left themselves out). */
    public record SplitResult(UUID splitId, BigDecimal yourShare, List<RequestView> requests) {
    }

    /**
     * One request, from one side. The asker sees which account number they asked and where the money
     * goes; the person asked sees who is asking. The asker never sees the other person's name, so an
     * account number can't be used to find out whose it is.
     */
    public record RequestView(
            Long id,
            BigDecimal amount,
            String note,
            /** REQUESTED, PAID, DECLINED, CANCELLED or EXPIRED. */
            String status,
            Instant createdAt,
            Instant expiresAt,
            Instant answeredAt,
            /** Sent requests: the account the money goes to. */
            String toAccountNumber,
            /** Sent requests: the account number that was asked. */
            String askedAccountNumber,
            /** Received requests: who is asking, if their name could be looked up. */
            String requesterName,
            /** Sent requests: the bill split this request is part of, or null. */
            UUID splitId) {
    }

    /** Waiting requests first, then the last 60 days of answered ones, newest first within each. */
    public record Requests(List<RequestView> received, List<RequestView> sent) {
    }
}
