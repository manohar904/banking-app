package com.bank.account.card;

/** A purchase the card's own controls stop. The refusal itself is kept: the customer is told about it. */
public class CardPurchaseRefusedException extends RuntimeException {

    public CardPurchaseRefusedException(String message) {
        super(message);
    }
}
