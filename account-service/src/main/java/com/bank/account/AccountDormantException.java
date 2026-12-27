package com.bank.account;

/**
 * Money can't leave a dormant account. A kind of InsufficientFundsException, because it is dealt with in the same
 * way: a 422 for a person, and a payment that could not be taken for the jobs that take payments.
 */
public class AccountDormantException extends InsufficientFundsException {

    public AccountDormantException(String accountNumber) {
        super("Account " + accountNumber + " is dormant because it was not used for a long time. "
                + "Money can't be taken out until the bank reactivates it.");
    }
}
