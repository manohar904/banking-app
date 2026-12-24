package com.bank.account.card;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;

/** What the cards API takes and gives back. Amounts have the same limits as the ledger's columns. */
public final class CardDtos {

    private CardDtos() {
    }

    public record IssueCard(
            @NotNull Long customerId,
            @NotNull @DecimalMin("0.01") @Digits(integer = 17, fraction = 2) BigDecimal creditLimit) {
    }

    public record NewLimit(@NotNull @DecimalMin("0.01") @Digits(integer = 17, fraction = 2) BigDecimal creditLimit) {
    }

    /** channel: IN_STORE when left out. international: bought abroad; false when left out. */
    public record Purchase(
            @NotNull @DecimalMin("0.01") @Digits(integer = 17, fraction = 2) BigDecimal amount,
            @NotBlank @Size(max = 100) String merchant,
            CardControls.Channel channel,
            Boolean international) {
    }

    /** monthlyCap: null for none. */
    public record SetControls(boolean online, boolean international, boolean contactless,
            @DecimalMin("0.01") @Digits(integer = 17, fraction = 2) BigDecimal monthlyCap) {
    }

    public record Payment(
            @NotNull Long fromAccountId,
            @NotNull @DecimalMin("0.01") @Digits(integer = 17, fraction = 2) BigDecimal amount) {
    }

    public record ReplaceCard(@NotNull CardReplacements.Reason reason) {
    }

    /** A number the card used to have, and the one that replaced it. */
    public record ReplacementResponse(String oldLastFour, String newLastFour, CardReplacements.Reason reason,
            Instant replacedAt) {

        static ReplacementResponse from(CardReplacements.Replacement replacement) {
            return new ReplacementResponse(replacement.oldLastFour(), replacement.newLastFour(),
                    replacement.reason(), replacement.replacedAt());
        }
    }

    public record CardResponse(
            Long id,
            Long customerId,
            String lastFour,
            LocalDate expiresOn,
            CardStatus status,
            BigDecimal creditLimit,
            BigDecimal owed,
            BigDecimal available,
            Instant createdAt,
            Instant closedAt,
            LocalDate nextStatementOn) {

        static CardResponse from(Card card) {
            return new CardResponse(card.getId(), card.getCustomerId(), card.getLastFour(), card.getExpiresOn(),
                    card.getStatus(), card.getCreditLimit(), card.getOwed(), card.available(), card.getCreatedAt(),
                    card.getClosedAt(), card.getNextStatementOn());
        }
    }

    /** paidSince is what was paid after the statement was made, up to the next statement or now. */
    public record CardStatementResponse(
            Long id,
            LocalDate periodStart,
            LocalDate periodEnd,
            BigDecimal interest,
            BigDecimal balance,
            BigDecimal minimumPayment,
            LocalDate dueOn,
            BigDecimal paidSince,
            Instant createdAt) {

        static CardStatementResponse from(CardStatement statement, BigDecimal paidSince) {
            return new CardStatementResponse(statement.getId(), statement.getPeriodStart(), statement.getPeriodEnd(),
                    statement.getInterest(), statement.getBalance(), statement.getMinimumPayment(),
                    statement.getDueOn(), paidSince, statement.getCreatedAt());
        }
    }

    /** accountNumber is the account a payment came from; merchant where a purchase was made. */
    public record CardTransactionResponse(
            Long id,
            CardTransaction.Type type,
            BigDecimal amount,
            BigDecimal owedAfter,
            String merchant,
            String accountNumber,
            Instant createdAt) {
    }
}
