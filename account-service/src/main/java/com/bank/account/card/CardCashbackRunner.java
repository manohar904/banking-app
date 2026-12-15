package com.bank.account.card;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Pays cashback that is due. Runs every hour, so a first of the month missed while the service was down is made
 * up once it is back. Each card is handled in its own transaction.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "bank.cards.cashback.enabled", matchIfMissing = true)
@RequiredArgsConstructor
@Slf4j
public class CardCashbackRunner {

    private final CardCashback cashback;

    @Scheduled(cron = "${bank.cards.cashback.cron}", zone = "${bank.transfers.time-zone}")
    public int run() {
        int paid = 0;
        for (Long cardId : cashback.dueCardIds()) {
            try {
                if (cashback.payIfDue(cardId)) {
                    paid++;
                }
            } catch (RuntimeException e) {
                // For example money moved on the account at the same moment. The next run tries again.
                log.warn("Could not pay cashback for card {}: {}", cardId, e.toString());
            }
        }
        if (paid > 0) {
            log.info("Cashback paid for {} cards", paid);
        }
        return paid;
    }
}
