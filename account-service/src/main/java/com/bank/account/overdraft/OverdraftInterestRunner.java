package com.bank.account.overdraft;

import java.time.YearMonth;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Charges last month's overdraft interest. Runs every hour, so a month missed while the service was down is
 * charged once it is back. Each account is handled in its own transaction; one that fails is tried next hour.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "bank.overdraft.enabled", matchIfMissing = true)
@RequiredArgsConstructor
@Slf4j
public class OverdraftInterestRunner {

    private final Overdrafts overdrafts;

    @Scheduled(cron = "${bank.overdraft.cron}", zone = "${bank.transfers.time-zone}")
    public int run() {
        YearMonth month = overdrafts.dueMonth();
        int charged = 0;
        for (Long id : overdrafts.dueIds(month)) {
            try {
                if (overdrafts.charge(id, month)) {
                    charged++;
                }
            } catch (RuntimeException e) {
                // For example money moved on the account at the same moment. The next run tries again.
                log.warn("Could not charge overdraft interest on account {}: {}", id, e.toString());
            }
        }
        if (charged > 0) {
            log.info("Overdraft interest for {}: {} accounts charged", month, charged);
        }
        return charged;
    }
}
