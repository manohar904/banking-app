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
    ROUND_UP_IN,
    /** Interest charged on an overdrawn checking account, monthly. */
    OVERDRAFT_INTEREST,
    /** Cashback on card purchases, paid monthly. */
    CASHBACK,
    /** Money locked away in a fixed deposit. */
    FIXED_DEPOSIT_OUT,
    /** A fixed deposit's money coming back. Its interest is an INTEREST entry of its own. */
    FIXED_DEPOSIT_IN,
    /** A monthly payment into a recurring deposit. */
    RECURRING_DEPOSIT_OUT,
    /** What a recurring deposit saved coming back. Its interest is an INTEREST entry of its own. */
    RECURRING_DEPOSIT_IN,
    /** Money over what a checking account keeps, leaving for savings. Shares a transfer id with its SWEEP_IN. */
    SWEEP_OUT,
    /** The same money, arriving in savings. */
    SWEEP_IN,
    /** A bill paid to one of the billers staff keep. */
    BILL_PAYMENT,
    /** A disputed payment the bank refunded. */
    REFUND;

    /** What statements and the money in and out chart count as money out. */
    public static final Set<TransactionType> MONEY_OUT = Collections.unmodifiableSet(
            EnumSet.of(WITHDRAWAL, TRANSFER_OUT, LOAN_REPAYMENT, CARD_PAYMENT, ROUND_UP_OUT, OVERDRAFT_INTEREST,
                    FIXED_DEPOSIT_OUT, RECURRING_DEPOSIT_OUT, SWEEP_OUT, BILL_PAYMENT));

    /** Money out that is spending, for spending alerts: not round-ups, sweeps or deposits, which are saved, nor charges. */
    public static final Set<TransactionType> SPENDING = Collections.unmodifiableSet(
            EnumSet.of(WITHDRAWAL, TRANSFER_OUT, LOAN_REPAYMENT, CARD_PAYMENT, BILL_PAYMENT));
}
