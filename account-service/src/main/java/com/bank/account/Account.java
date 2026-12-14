package com.bank.account;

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
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

@Entity
@Table(name = "accounts")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED) // required by JPA, not for application code
public class Account {

    private static final int MONEY_SCALE = 2;

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, unique = true, length = 12)
    private String accountNumber;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private AccountType type;

    @Column(nullable = false, precision = 19, scale = MONEY_SCALE)
    private BigDecimal balance;

    /** The customer lives in the customer service, so this is an id rather than a relation. */
    @Column(nullable = false, updatable = false)
    private Long customerId;

    /** Optimistic lock: stops concurrent updates from silently overwriting each other. */
    @Version
    private Long version;

    @CreationTimestamp
    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    @UpdateTimestamp
    @Column(nullable = false)
    private Instant updatedAt;

    /** Savings only: the day the next interest payment is due, for the month before it. */
    private LocalDate nextInterestOn;

    /** A name the customer gave the account, such as "Bills". Null when it has none. */
    @Column(length = 30)
    private String nickname;

    /** Savings only: the part of the balance put aside in pots. It stays in the balance but can't be taken out. */
    @Column(nullable = false, precision = 19, scale = MONEY_SCALE)
    private BigDecimal setAside;

    public Account(Long customerId, String accountNumber, AccountType type) {
        this.customerId = customerId;
        this.accountNumber = accountNumber;
        this.type = type;
        this.balance = BigDecimal.ZERO.setScale(MONEY_SCALE);
        this.setAside = BigDecimal.ZERO.setScale(MONEY_SCALE);
    }

    public void deposit(BigDecimal amount) {
        balance = balance.add(validated(amount));
    }

    /** What can be taken out: the balance less what is set aside in pots. */
    public BigDecimal available() {
        return balance.subtract(setAside);
    }

    public void withdraw(BigDecimal amount) {
        BigDecimal validAmount = validated(amount);
        // compareTo, not equals: BigDecimal.equals treats 1.0 and 1.00 as different values.
        if (available().compareTo(validAmount) < 0) {
            throw new InsufficientFundsException(setAside.signum() > 0
                    ? "Insufficient funds in account " + accountNumber + ": " + setAside.toPlainString()
                            + " of the balance is in pots. Take it out of a pot first."
                    : "Insufficient funds in account " + accountNumber + ".");
        }
        balance = balance.subtract(validAmount);
    }

    /** Puts part of the available balance aside in a pot. */
    public void putAside(BigDecimal amount) {
        BigDecimal validAmount = validated(amount);
        if (type != AccountType.SAVINGS) {
            throw new IllegalStateException("Only savings accounts have pots.");
        }
        if (available().compareTo(validAmount) < 0) {
            throw new InsufficientFundsException("Only " + available().toPlainString()
                    + " of this account's balance is not in a pot already.");
        }
        setAside = setAside.add(validAmount);
    }

    /** Lets money in a pot be used again. The caller checks the pot holds it. */
    public void release(BigDecimal amount) {
        BigDecimal validAmount = validated(amount);
        if (setAside.compareTo(validAmount) < 0) {
            throw new IllegalStateException("Less than " + validAmount.toPlainString() + " is set aside.");
        }
        setAside = setAside.subtract(validAmount);
    }

    /** Sets when the next interest payment is due. Only savings accounts earn interest. */
    public void nextInterestOn(LocalDate day) {
        if (type != AccountType.SAVINGS) {
            throw new IllegalStateException("Only savings accounts earn interest.");
        }
        nextInterestOn = day;
    }

    /** Gives the account a name, or takes it away with null. Surrounding spaces are dropped. */
    public void nickname(String name) {
        nickname = name == null || name.isBlank() ? null : name.strip();
    }

    public boolean hasZeroBalance() {
        return balance.signum() == 0;
    }

    /** Brings the amount to two decimals. Throws rather than rounding away part of a sum. */
    private static BigDecimal validated(BigDecimal amount) {
        if (amount == null || amount.signum() <= 0) {
            throw new IllegalArgumentException("Amount must be positive.");
        }
        return amount.setScale(MONEY_SCALE, RoundingMode.UNNECESSARY);
    }
}
