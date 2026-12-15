package com.bank.account.summary;

import java.time.YearMonth;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Sends last month's summaries. Runs every hour, a batch of customers at a time, so a month missed while the
 * service was down is sent once it is back. Each customer is handled in their own transaction; one that fails
 * is tried again the next hour.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "bank.monthly-summary.enabled", matchIfMissing = true)
@RequiredArgsConstructor
@Slf4j
public class MonthlySummaryRunner {

    private final MonthlySummaries summaries;

    @Scheduled(cron = "${bank.monthly-summary.cron}", zone = "${bank.transfers.time-zone}")
    public int run() {
        YearMonth month = summaries.dueMonth();
        int sent = 0;
        for (Long customerId : summaries.dueCustomers(month)) {
            try {
                if (summaries.send(customerId, month)) {
                    sent++;
                }
            } catch (RuntimeException e) {
                log.warn("Could not send the {} summary to customer {}: {}", month, customerId, e.toString());
            }
        }
        if (sent > 0) {
            log.info("Monthly summaries for {}: {} sent", month, sent);
        }
        return sent;
    }
}
