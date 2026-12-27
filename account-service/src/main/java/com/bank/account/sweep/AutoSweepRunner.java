package com.bank.account.sweep;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Sweeps each account that has it on, once a day. Runs every hour, so a day the service was down at midnight is
 * swept later. Each account is handled in its own transaction.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "bank.auto-sweep.enabled", matchIfMissing = true)
@RequiredArgsConstructor
@Slf4j
public class AutoSweepRunner {

    private final AutoSweeps sweeps;

    @Scheduled(cron = "${bank.auto-sweep.cron}", zone = "${bank.transfers.time-zone}")
    public int run() {
        int moved = 0;
        for (Long id : sweeps.dueIds()) {
            try {
                if (sweeps.sweepIfDue(id)) {
                    moved++;
                }
            } catch (RuntimeException e) {
                // For example money moved on the account at the same moment. The next run tries again.
                log.warn("Could not sweep account {}: {}", id, e.toString());
            }
        }
        if (moved > 0) {
            log.info("Accounts swept to savings: {}", moved);
        }
        return moved;
    }
}
