package com.bank.account.dto;

import com.bank.account.AccountTransaction;
import com.bank.account.TransactionType;
import com.bank.account.category.SpendingCategory;
import java.math.BigDecimal;
import java.time.Instant;

/**
 * category is filled in for money going out, and null for money coming in. originalAmount, originalCurrency and
 * exchangeRate say what was sent, in which currency and at which rate, when money arrived converted. billerName is who a bill
 * was paid to.
 */
public record TransactionResponse(
        Long id,
        Long accountId,
        TransactionType type,
        BigDecimal amount,
        BigDecimal balanceAfter,
        String counterpartyAccountNumber,
        Instant createdAt,
        SpendingCategory category,
        BigDecimal originalAmount,
        String originalCurrency,
        BigDecimal exchangeRate,
        String billerName) {

    /** An entry's category after it was changed. chosen is false when it comes from the entry's type. */
    public record CategoryView(Long transactionId, SpendingCategory category, boolean chosen) {
    }

    public static TransactionResponse from(AccountTransaction transaction) {
        return new TransactionResponse(
                transaction.getId(),
                transaction.getAccount().getId(),
                transaction.getType(),
                transaction.getAmount(),
                transaction.getBalanceAfter(),
                transaction.getCounterpartyAccountNumber(),
                transaction.getCreatedAt(),
                null,
                transaction.getOriginalAmount(),
                transaction.getOriginalCurrency(),
                transaction.getExchangeRate(),
                transaction.getBillerName());
    }

    public TransactionResponse withCategory(SpendingCategory newCategory) {
        return new TransactionResponse(id, accountId, type, amount, balanceAfter, counterpartyAccountNumber, createdAt,
                newCategory, originalAmount, originalCurrency, exchangeRate, billerName);
    }
}
