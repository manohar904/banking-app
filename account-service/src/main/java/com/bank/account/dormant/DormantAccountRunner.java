package com.bank.account.dormant;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/** Marks unused accounts dormant, once a night. Each account is handled in its own transaction. */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "bank.dormant-accounts.enabled", matchIfMissing = true)
@RequiredArgsConstructor
@Slf4j
public class DormantAccountRunner {

    private final DormantAccounts dormant;

    @Scheduled(cron = "${bank.dormant-accounts.cron}", zone = "${bank.transfers.time-zone}")
    public int run() {
        int marked = 0;
        for (Long id : dormant.dueIds()) {
            try {
                if (dormant.markIfUnused(id)) {
                    marked++;
                }
            } catch (RuntimeException e) {
                log.warn("Could not mark account {} dormant: {}", id, e.toString());
            }
        }
        if (marked > 0) {
            log.info("Accounts marked dormant: {}", marked);
        }
        return marked;
    }
}
