package com.bank.account.deposit;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Pays out fixed deposits that have matured. Runs every hour, so ones that matured while the service was down are
 * paid once it is back. Each is handled in its own transaction.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "bank.fixed-deposits.enabled", matchIfMissing = true)
@RequiredArgsConstructor
@Slf4j
public class FixedDepositRunner {

    private final FixedDeposits deposits;

    @Scheduled(cron = "${bank.fixed-deposits.cron}", zone = "${bank.transfers.time-zone}")
    public int run() {
        int paid = 0;
        for (Long id : deposits.dueIds()) {
            try {
                if (deposits.payIfMatured(id)) {
                    paid++;
                }
            } catch (RuntimeException e) {
                // For example money moved on the account at the same moment. The next run tries again.
                log.warn("Could not pay out fixed deposit {}: {}", id, e.toString());
            }
        }
        if (paid > 0) {
            log.info("Fixed deposits paid out: {}", paid);
        }
        return paid;
    }
}
