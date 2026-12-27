package com.bank.account.deposit;

import com.bank.account.deposit.RecurringDeposits.Outcome;
import java.util.EnumMap;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Takes the monthly payments of recurring deposits that are due, and pays out the deposits that have matured. Runs
 * every hour, so what came due while the service was down is done once it is back. Each deposit is handled in its
 * own transaction.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "bank.recurring-deposits.enabled", matchIfMissing = true)
@RequiredArgsConstructor
@Slf4j
public class RecurringDepositRunner {

    private final RecurringDeposits deposits;

    @Scheduled(cron = "${bank.recurring-deposits.cron}", zone = "${bank.transfers.time-zone}")
    public Map<Outcome, Integer> run() {
        Map<Outcome, Integer> outcomes = new EnumMap<>(Outcome.class);
        for (Long id : deposits.dueIds()) {
            try {
                outcomes.merge(deposits.process(id), 1, Integer::sum);
            } catch (RuntimeException e) {
                // For example money moved on the account at the same moment. The next run tries again.
                log.warn("Could not process recurring deposit {}: {}", id, e.toString());
            }
        }
        if (!outcomes.isEmpty()) {
            log.info("Recurring deposits: {}", outcomes);
        }
        return outcomes;
    }
}
