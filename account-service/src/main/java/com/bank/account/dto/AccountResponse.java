package com.bank.account.dto;

import com.bank.account.Account;
import com.bank.account.AccountType;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/**
 * nextInterestOn is a savings account's next interest payment (empty until the interest job first sees
 * a new account). annualInterestRate is only filled in when one account is read: the rate a savings account
 * earns, or the rate a checking account's overdraft costs. nickname is the name the customer gave the account,
 * or null. setAside is the part of the balance in savings pots; overdraftLimit how far below zero a checking
 * account may go; available what can be taken out, counting both. jointHolderIds are the other customers who
 * hold it (filled in when accounts are read; null otherwise). currency is INR or a foreign currency (ExchangeRates);
 * every amount of the account is in it. dormantSince is set while the account is dormant (DormantAccounts).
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
        BigDecimal overdraftLimit,
        BigDecimal available,
        List<Long> jointHolderIds,
        String currency,
        Instant dormantSince) {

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
                account.getOverdraftLimit(),
                account.available(),
                null,
                account.getCurrency(),
                account.getDormantSince());
    }

    public AccountResponse withAnnualInterestRate(BigDecimal rate) {
        return new AccountResponse(id, accountNumber, type, balance, customerId, createdAt, updatedAt, nextInterestOn,
                rate, nickname, setAside, overdraftLimit, available, jointHolderIds, currency,
                dormantSince);
    }

    /** The other customers who hold the account with its owner; an empty list when it is not joint. */
    public AccountResponse withJointHolders(List<Long> holders) {
        return new AccountResponse(id, accountNumber, type, balance, customerId, createdAt, updatedAt, nextInterestOn,
                annualInterestRate, nickname, setAside, overdraftLimit, available, List.copyOf(holders), currency,
                dormantSince);
    }
}
