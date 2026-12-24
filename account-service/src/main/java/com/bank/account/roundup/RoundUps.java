package com.bank.account.roundup;

import com.bank.account.currency.ExchangeRates;
import com.bank.account.Account;
import com.bank.account.AccountRepository;
import com.bank.account.AccountTransaction;
import com.bank.account.AccountTransactionRepository;
import com.bank.account.AccountType;
import com.bank.account.TransactionType;
import com.bank.common.ResourceNotFoundException;
import com.bank.common.events.DomainEvents;
import jakarta.validation.constraints.NotNull;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Round-ups: each payment out of a checking account is rounded up to the next 1, 5 or 10, and the
 * difference moves to one of the same customer's savings accounts, in the same database transaction as
 * the payment. A payment that is already a whole multiple, a payment into that savings account, and a
 * payment that leaves too little for the round-up move nothing: a round-up never stops a payment.
 * Round-ups are not spending (spending alerts leave them out) and do not count towards the daily
 * transfer limit. Who may see or change the account is checked by the caller.
 */
@Slf4j
@Service
@Transactional
public class RoundUps {

    /** The amounts a payment can be rounded up to. */
    static final Set<BigDecimal> ROUND_TO = Set.of(new BigDecimal("1.00"), new BigDecimal("5.00"), new BigDecimal("10.00"));

    public record SetRoundUp(@NotNull Long savingsAccountId, @NotNull BigDecimal roundTo) {
    }

    /** savedThisMonth and savedInTotal are what this account's round-ups have moved so far. */
    public record RoundUpResponse(Long accountId, Long savingsAccountId, String savingsAccountNumber,
            BigDecimal roundTo, BigDecimal savedThisMonth, BigDecimal savedInTotal) {
    }

    private record Rule(Long savingsAccountId, BigDecimal roundTo) {
    }

    private final JdbcTemplate jdbc;
    private final AccountRepository accounts;
    private final AccountTransactionRepository ledger;
    private final DomainEvents events;
    private final Clock clock;

    RoundUps(JdbcTemplate jdbc, AccountRepository accounts, AccountTransactionRepository ledger, DomainEvents events,
            @Value("${bank.transfers.time-zone}") ZoneId timeZone) {
        this.jdbc = jdbc;
        this.accounts = accounts;
        this.ledger = ledger;
        this.events = events;
        this.clock = Clock.system(timeZone);
    }

    @Transactional(readOnly = true)
    public Optional<RoundUpResponse> find(Long accountId) {
        account(accountId);
        return rule(accountId).map(rule -> response(accountId, rule));
    }

    /** Turns round-ups on for the account, or changes where they go and what they round to. */
    public RoundUpResponse set(Long accountId, SetRoundUp request) {
        Account account = account(accountId);
        if (account.getType() != AccountType.CHECKING) {
            throw badRequest("Round-ups are for checking accounts.");
        }
        BigDecimal roundTo = request.roundTo().setScale(2, RoundingMode.UNNECESSARY);
        if (!ROUND_TO.contains(roundTo)) {
            throw badRequest("Round up to the next 1, 5 or 10.");
        }
        Account savings = accounts.findById(request.savingsAccountId())
                .filter(found -> found.getCustomerId().equals(account.getCustomerId()))
                .orElseThrow(() -> new ResourceNotFoundException("Account " + request.savingsAccountId() + " not found."));
        if (savings.getType() != AccountType.SAVINGS) {
            throw badRequest("Round-ups go into a savings account.");
        }
        ExchangeRates.requireHome(account.getCurrency(), "round-ups");
        ExchangeRates.requireHome(savings.getCurrency(), "round-ups");
        Timestamp now = Timestamp.from(clock.instant());
        jdbc.update("""
                insert into round_ups (account_id, savings_account_id, round_to, created_at, updated_at)
                values (?, ?, ?, ?, ?)
                on conflict (account_id) do update set savings_account_id = excluded.savings_account_id,
                    round_to = excluded.round_to, updated_at = excluded.updated_at
                """, accountId, savings.getId(), roundTo, now, now);
        events.record("ROUND_UPS_SET", accountId, Map.of("customerId", account.getCustomerId(),
                "savingsAccountId", savings.getId(), "roundTo", roundTo));
        return response(accountId, new Rule(savings.getId(), roundTo));
    }

    /** Turns round-ups off. Turning them off when they are off is fine. */
    public void remove(Long accountId) {
        Account account = account(accountId);
        if (jdbc.update("delete from round_ups where account_id = ?", accountId) > 0) {
            events.record("ROUND_UPS_REMOVED", accountId, Map.of("customerId", account.getCustomerId()));
        }
    }

    /**
     * Call after a payment of amount has left the account and its ledger entry is saved, in the same
     * database transaction. paidTo is the account number the payment went to, or null.
     */
    public void moneyWentOut(Account account, BigDecimal amount, String paidTo) {
        Optional<Rule> found = rule(account.getId());
        if (found.isEmpty()) {
            return;
        }
        Rule rule = found.get();
        BigDecimal extra = extra(amount, rule.roundTo());
        if (extra.signum() == 0) {
            return;
        }
        Account savings = accounts.findById(rule.savingsAccountId()).orElse(null);
        if (savings == null || savings.getAccountNumber().equals(paidTo)) {
            return; // Money already going into the savings account is not rounded up again.
        }
        if (account.ownMoneyAvailable().compareTo(extra) < 0) { // never into an overdraft
            log.debug("Round-up of {} skipped on account {}: not enough money", extra, account.getId());
            return;
        }
        UUID transferId = UUID.randomUUID();
        // The lower account id first, as transfers do, so two moves cannot wait on each other.
        if (account.getId() < savings.getId()) {
            take(account, savings, extra, transferId);
            give(savings, account, extra, transferId);
        } else {
            give(savings, account, extra, transferId);
            take(account, savings, extra, transferId);
        }
        // Not emailed: one email per payment is enough. The audit log keeps it.
        events.record("ROUND_UP_SAVED", account.getId(), Map.of("customerId", account.getCustomerId(),
                "amount", extra, "savingsAccountId", savings.getId(), "transferId", transferId.toString()));
    }

    /** What rounds amount up to the next multiple of roundTo; zero when it already is one. */
    static BigDecimal extra(BigDecimal amount, BigDecimal roundTo) {
        BigDecimal rounded = amount.divide(roundTo, 0, RoundingMode.CEILING).multiply(roundTo);
        return rounded.subtract(amount).setScale(2, RoundingMode.UNNECESSARY);
    }

    private void take(Account from, Account to, BigDecimal amount, UUID transferId) {
        from.withdraw(amount);
        Account saved = accounts.saveAndFlush(from);
        ledger.save(new AccountTransaction(saved, TransactionType.ROUND_UP_OUT, amount, transferId,
                to.getAccountNumber(), null));
    }

    private void give(Account to, Account from, BigDecimal amount, UUID transferId) {
        to.deposit(amount);
        Account saved = accounts.saveAndFlush(to);
        ledger.save(new AccountTransaction(saved, TransactionType.ROUND_UP_IN, amount, transferId,
                from.getAccountNumber(), null));
    }

    private Optional<Rule> rule(Long accountId) {
        List<Rule> rules = jdbc.query("select savings_account_id, round_to from round_ups where account_id = ?",
                (row, number) -> new Rule(row.getLong(1), row.getBigDecimal(2).setScale(2)), accountId);
        return rules.stream().findFirst();
    }

    private RoundUpResponse response(Long accountId, Rule rule) {
        String number = accounts.findById(rule.savingsAccountId()).map(Account::getAccountNumber).orElse(null);
        BigDecimal thisMonth = sum(accountId, YearMonth.now(clock).atDay(1).atStartOfDay(clock.getZone()).toInstant());
        BigDecimal total = sum(accountId, java.time.Instant.EPOCH);
        return new RoundUpResponse(accountId, rule.savingsAccountId(), number, rule.roundTo(), thisMonth, total);
    }

    private BigDecimal sum(Long accountId, java.time.Instant since) {
        BigDecimal sum = ledger.sumOfTypesSince(accountId, Set.of(TransactionType.ROUND_UP_OUT), since);
        return sum == null ? BigDecimal.ZERO.setScale(2) : sum.setScale(2);
    }

    private Account account(Long accountId) {
        return accounts.findById(accountId)
                .orElseThrow(() -> new ResourceNotFoundException("Account " + accountId + " not found."));
    }

    private static ResponseStatusException badRequest(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}
