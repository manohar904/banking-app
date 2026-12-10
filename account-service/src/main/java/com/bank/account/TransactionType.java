package com.bank.account;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

public enum TransactionType {
    DEPOSIT,
    WITHDRAWAL,
    TRANSFER_OUT,
    TRANSFER_IN,
    LOAN_PAYOUT,
    LOAN_REPAYMENT,
    CARD_PAYMENT,
    /** Interest paid on a savings account. */
    INTEREST,
    /** The rounded-up change of a payment, leaving for savings. Shares a transfer id with its ROUND_UP_IN. */
    ROUND_UP_OUT,
    /** The rounded-up change of a payment, arriving in savings. */
    ROUND_UP_IN;

    /** What statements and the money in and out chart count as money out. */
    public static final Set<TransactionType> MONEY_OUT = Collections.unmodifiableSet(
            EnumSet.of(WITHDRAWAL, TRANSFER_OUT, LOAN_REPAYMENT, CARD_PAYMENT, ROUND_UP_OUT));

    /** Money out that is spending, for spending alerts: everything but round-ups, which are saved. */
    public static final Set<TransactionType> SPENDING = Collections.unmodifiableSet(
            EnumSet.of(WITHDRAWAL, TRANSFER_OUT, LOAN_REPAYMENT, CARD_PAYMENT));
}
