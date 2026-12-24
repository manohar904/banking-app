package com.bank.account.child;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Pays children's weekly pocket money. Runs every hour, so pocket money due while the service was down is paid once
 * it is back. Each child is handled in their own transaction.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "bank.children.enabled", matchIfMissing = true)
@RequiredArgsConstructor
@Slf4j
public class PocketMoneyRunner {

    private final Children children;

    @Scheduled(cron = "${bank.children.cron}", zone = "${bank.transfers.time-zone}")
    public int run() {
        int paid = 0;
        for (Long child : children.pocketMoneyDue()) {
            try {
                if (children.payPocketMoneyIfDue(child)) {
                    paid++;
                }
            } catch (RuntimeException e) {
                // For example money moved on the account at the same moment. The next run tries again.
                log.warn("Could not pay customer {}'s pocket money: {}", child, e.toString());
            }
        }
        if (paid > 0) {
            log.info("Pocket money paid: {}", paid);
        }
        return paid;
    }
}
