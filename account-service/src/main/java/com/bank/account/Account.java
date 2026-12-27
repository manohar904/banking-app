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

    /** Checking only: how far below zero the balance may go. Zero means no overdraft. */
    @Column(nullable = false, precision = 19, scale = MONEY_SCALE)
    private BigDecimal overdraftLimit;

    /** INR, the bank's own currency, or one of the foreign ones in ExchangeRates. Never changes. */
    @Column(nullable = false, updatable = false, length = 3)
    private String currency;

    /** When the account was marked dormant for not being used; null while it is in use. See DormantAccounts. */
    private Instant dormantSince;

    /** When staff last reactivated it. */
    private Instant reactivatedAt;

    public Account(Long customerId, String accountNumber, AccountType type) {
        this(customerId, accountNumber, type, "INR");
    }

    public Account(Long customerId, String accountNumber, AccountType type, String currency) {
        this.currency = currency;
        this.customerId = customerId;
        this.accountNumber = accountNumber;
        this.type = type;
        this.balance = BigDecimal.ZERO.setScale(MONEY_SCALE);
        this.setAside = BigDecimal.ZERO.setScale(MONEY_SCALE);
        this.overdraftLimit = BigDecimal.ZERO.setScale(MONEY_SCALE);
    }

    public void deposit(BigDecimal amount) {
        balance = balance.add(validated(amount));
    }

    /** What can be taken out: the balance less what is set aside in pots, plus any overdraft. */
    public BigDecimal available() {
        return balance.subtract(setAside).add(overdraftLimit);
    }

    /** What can be taken out without going overdrawn. Zero or less when already overdrawn. */
    public BigDecimal ownMoneyAvailable() {
        return balance.subtract(setAside);
    }

    /** Throws while the account is dormant: money can come in, but not go out. */
    public void requireNotDormant() {
        if (dormantSince != null) {
            throw new AccountDormantException(accountNumber);
        }
    }

    public void reactivate(Instant now) {
        dormantSince = null;
        reactivatedAt = now;
    }

    public void withdraw(BigDecimal amount) {
        requireNotDormant();
        BigDecimal validAmount = validated(amount);
        // compareTo, not equals: BigDecimal.equals treats 1.0 and 1.00 as different values.
        if (available().compareTo(validAmount) < 0) {
            String why = "Insufficient funds in account " + accountNumber + ".";
            if (setAside.signum() > 0) {
                why = "Insufficient funds in account " + accountNumber + ": " + setAside.toPlainString()
                        + " of the balance is in pots. Take it out of a pot first.";
            } else if (overdraftLimit.signum() > 0) {
                why = "Insufficient funds in account " + accountNumber + ", even with its overdraft of "
                        + overdraftLimit.toPlainString() + ".";
            }
            throw new InsufficientFundsException(why);
        }
        balance = balance.subtract(validAmount);
    }

    /**
     * Takes a charge the bank is owed, such as overdraft interest. Unlike a withdrawal it may take the balance
     * past the overdraft limit: the money is owed either way.
     */
    public void charge(BigDecimal amount) {
        balance = balance.subtract(validated(amount));
    }

    /** Sets how far below zero a checking account may go; zero removes the overdraft. */
    public void overdraftLimit(BigDecimal limit) {
        if (limit == null || limit.signum() < 0) {
            throw new IllegalArgumentException("An overdraft limit can't be below zero.");
        }
        BigDecimal valid = limit.setScale(MONEY_SCALE, RoundingMode.UNNECESSARY);
        if (valid.signum() > 0 && type != AccountType.CHECKING) {
            throw new IllegalStateException("Only checking accounts can have an overdraft.");
        }
        if (balance.add(valid).signum() < 0) {
            throw new IllegalStateException("The account is overdrawn by " + balance.negate().toPlainString()
                    + ", more than that limit. Pay it back first.");
        }
        overdraftLimit = valid;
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
