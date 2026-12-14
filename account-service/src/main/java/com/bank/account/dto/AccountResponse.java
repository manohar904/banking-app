package com.bank.account.dto;

import com.bank.account.Account;
import com.bank.account.AccountType;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/**
 * nextInterestOn is a savings account's next interest payment (empty until the interest job first sees
 * a new account). annualInterestRate is only filled in when one account is read. nickname is the name the
 * customer gave the account, or null. setAside is the part of the balance in savings pots, and available
 * what can be taken out. jointHolderIds are the other customers who hold it (filled in when accounts are read;
 * null otherwise).
 */
public record AccountResponse(
        Long id,
        String accountNumber,
        AccountType type,
        BigDecimal balance,
        Long customerId,
        Instant createdAt,
        Instant updatedAt,
        LocalDate nextInterestOn,
        BigDecimal annualInterestRate,
        String nickname,
        BigDecimal setAside,
        BigDecimal available,
        List<Long> jointHolderIds) {

    public static AccountResponse from(Account account) {
        return new AccountResponse(
                account.getId(),
                account.getAccountNumber(),
                account.getType(),
                account.getBalance(),
                account.getCustomerId(),
                account.getCreatedAt(),
                account.getUpdatedAt(),
                account.getNextInterestOn(),
                null,
                account.getNickname(),
                account.getSetAside(),
                account.available(),
                null);
    }

    public AccountResponse withAnnualInterestRate(BigDecimal rate) {
        return new AccountResponse(id, accountNumber, type, balance, customerId, createdAt, updatedAt, nextInterestOn,
                rate, nickname, setAside, available, jointHolderIds);
    }

    /** The other customers who hold the account with its owner; an empty list when it is not joint. */
    public AccountResponse withJointHolders(List<Long> holders) {
        return new AccountResponse(id, accountNumber, type, balance, customerId, createdAt, updatedAt, nextInterestOn,
                annualInterestRate, nickname, setAside, available, List.copyOf(holders));
    }
}
