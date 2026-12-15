package com.bank.account.card;

import com.bank.common.ConflictException;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Entity
@Table(name = "cards")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED) // required by JPA, not for application code
public class Card {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** The customer lives in the customer service, so this is an id rather than a relation. */
    @Column(nullable = false, updatable = false)
    private Long customerId;

    /** The only part of the number the bank keeps. */
    /** Changes only when the card is replaced (see {@link #replace}). */
    @Column(nullable = false, length = 4)
    private String lastFour;

    @Column(nullable = false)
    private LocalDate expiresOn;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private CardStatus status;

    @Column(nullable = false, precision = 19, scale = 2)
    private BigDecimal creditLimit;

    @Column(nullable = false, precision = 19, scale = 2)
    private BigDecimal owed;

    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    private Instant closedAt;

    /** The first of the month after the last statement: when the next one is made. */
    @Column(nullable = false)
    private LocalDate nextStatementOn;

    /** Optimistic lock, as on accounts. Cards are also locked while being changed; see CardRepository. */
    @Version
    private Long version;

    Card(Long customerId, String lastFour, LocalDate expiresOn, BigDecimal creditLimit, Instant now, LocalDate today) {
        this.customerId = customerId;
        this.lastFour = lastFour;
        this.expiresOn = expiresOn;
        this.status = CardStatus.ACTIVE;
        this.creditLimit = creditLimit;
        this.owed = BigDecimal.ZERO.setScale(2);
        this.createdAt = now;
        this.nextStatementOn = YearMonth.from(today).plusMonths(1).atDay(1);
    }

    public BigDecimal available() {
        return creditLimit.subtract(owed).max(BigDecimal.ZERO);
    }

    /** Refused unless the card is active, in date and has enough credit left. */
    void purchase(BigDecimal amount, LocalDate today) {
        if (status == CardStatus.FROZEN) {
            throw new ConflictException("This card is frozen. Unfreeze it to use it.");
        }
        requireOpen();
        if (today.isAfter(expiresOn)) {
            throw new ConflictException("This card has expired.");
        }
        if (amount.compareTo(available()) > 0) {
            throw new CardLimitExceededException("This is more than the card's available credit of "
                    + available().toPlainString() + ".");
        }
        owed = owed.add(amount);
    }

    /** A frozen card can still be paid off; only a closed one can't. */
    void payment(BigDecimal amount) {
        requireOpen();
        if (owed.signum() == 0) {
            throw new ConflictException("Nothing is owed on this card.");
        }
        if (amount.compareTo(owed) > 0) {
            throw new CardLimitExceededException("This is more than is owed on the card ("
                    + owed.toPlainString() + ").");
        }
        owed = owed.subtract(amount);
    }

    /**
     * Takes a refund off what is owed, whatever the card's status, and returns how much of it that was: what is
     * owed never goes below zero.
     */
    BigDecimal refund(BigDecimal amount) {
        BigDecimal used = amount.min(owed);
        owed = owed.subtract(used);
        return used;
    }

    /** Interest can take what is owed over the limit; it is still owed, and purchases stop until it is paid down. */
    void addInterest(BigDecimal interest) {
        owed = owed.add(interest);
    }

    /** Called once the statement due on nextStatementOn has been made. */
    void statementMade() {
        nextStatementOn = nextStatementOn.plusMonths(1);
    }

    void freeze() {
        requireOpen();
        status = CardStatus.FROZEN;
    }

    void unfreeze() {
        requireOpen();
        status = CardStatus.ACTIVE;
    }

    /**
     * A new number and expiry date for a card reported lost, stolen or damaged. Everything else stays: what
     * is owed, the limit and the statements. The new card starts unfrozen, since the old number it may have
     * been frozen for no longer works.
     */
    void replace(String newLastFour, LocalDate newExpiresOn) {
        requireOpen();
        if (newLastFour.equals(lastFour)) {
            throw new IllegalArgumentException("A replacement needs a different number.");
        }
        lastFour = newLastFour;
        expiresOn = newExpiresOn;
        status = CardStatus.ACTIVE;
    }

    /** Lowering the limit below what is already owed would leave the card over its limit. */
    void changeLimit(BigDecimal limit) {
        requireOpen();
        if (limit.compareTo(owed) < 0) {
            throw new ConflictException("The limit can't be lower than what is owed (" + owed.toPlainString() + ").");
        }
        creditLimit = limit;
    }

    void close(Instant now) {
        requireOpen();
        if (owed.signum() != 0) {
            throw new ConflictException("A card can only be closed when nothing is owed on it.");
        }
        status = CardStatus.CLOSED;
        closedAt = now;
    }

    private void requireOpen() {
        if (status == CardStatus.CLOSED) {
            throw new ConflictException("This card is closed.");
        }
    }
}
