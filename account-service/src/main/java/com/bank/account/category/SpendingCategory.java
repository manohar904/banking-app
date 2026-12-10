package com.bank.account.category;

/**
 * What a payment out of an account was for. UNSORTED is never stored: it is what an entry shows until
 * the customer picks a category, when none can be worked out from its type.
 */
public enum SpendingCategory {
    GROCERIES,
    BILLS,
    TRANSPORT,
    EATING_OUT,
    SHOPPING,
    ENTERTAINMENT,
    HEALTH,
    HOME,
    TRAVEL,
    CASH,
    /** Money moved to another of the customer's own accounts. */
    SAVINGS,
    LOANS_AND_CARDS,
    GIFTS,
    OTHER,
    UNSORTED
}
