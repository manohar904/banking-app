package com.bank.account.overdraft;

import com.bank.account.currency.ExchangeRates;
import com.bank.account.Account;
import com.bank.account.AccountRepository;
import com.bank.account.AccountTransaction;
import com.bank.account.AccountTransactionRepository;
import com.bank.account.AccountType;
import com.bank.account.child.ChildLinks;
import com.bank.account.TransactionType;
import com.bank.account.dto.AccountResponse;
import com.bank.common.ResourceNotFoundException;
import com.bank.common.events.DomainEvents;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Overdrafts on checking accounts. Staff set a limit; the balance may then go down to minus that limit. On the
 * first of each month the account is charged interest for the month before, on each day's closing balance below
 * zero at a yearly rate, the way savings interest is paid. Part-cents are dropped, and under a cent is not
 * charged. overdraft_interest_months makes each month charged once.
 */
@Service
@Transactional
public class Overdrafts {

    private static final BigDecimal DAYS_IN_YEAR = BigDecimal.valueOf(365);
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    private final AccountRepository accounts;
    private final AccountTransactionRepository ledger;
    private final JdbcTemplate jdbc;
    private final DomainEvents events;
    private final ChildLinks childLinks;
    private final BigDecimal annualRate;
    private final BigDecimal maxLimit;
    private final Clock clock;

    Overdrafts(AccountRepository accounts, AccountTransactionRepository ledger, JdbcTemplate jdbc, DomainEvents events,
            ChildLinks childLinks,
            @Value("${bank.overdraft.annual-interest-rate}") BigDecimal annualRate,
            @Value("${bank.overdraft.max-limit}") BigDecimal maxLimit,
            @Value("${bank.transfers.time-zone}") ZoneId timeZone) {
        this.accounts = accounts;
        this.ledger = ledger;
        this.childLinks = childLinks;
        this.jdbc = jdbc;
        this.events = events;
        this.annualRate = annualRate;
        this.maxLimit = maxLimit;
        this.clock = Clock.system(timeZone);
    }

    /** Percent a year. */
    public BigDecimal annualRate() {
        return annualRate;
    }

    /** Staff only. Zero removes the overdraft, which needs the balance to be zero or more first. */
    public AccountResponse setLimit(Long accountId, BigDecimal limit) {
        Account account = accounts.findById(accountId)
                .orElseThrow(() -> new ResourceNotFoundException("Account " + accountId + " not found."));
        if (limit.compareTo(maxLimit) > 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "The highest overdraft limit is " + maxLimit.toPlainString() + ".");
        }
        if (limit.signum() > 0 && account.getType() != AccountType.CHECKING) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Only checking accounts can have an overdraft.");
        }
        if (limit.signum() > 0) {
            childLinks.refuseIfChild(account.getCustomerId(), "an overdraft");
            ExchangeRates.requireHome(account.getCurrency(), "an overdraft");
        }
        try {
            account.overdraftLimit(limit);
        } catch (IllegalStateException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage());
        }
        Account saved = accounts.saveAndFlush(account);
        String number = saved.getAccountNumber();
        events.record("OVERDRAFT_LIMIT_SET", saved.getId(), Map.of("customerId", saved.getCustomerId(),
                "overdraftLimit", saved.getOverdraftLimit(), "accountEnding", number.substring(number.length() - 4)));
        return AccountResponse.from(saved);
    }

    /** The month to charge now: the one before this one. */
    public YearMonth dueMonth() {
        return YearMonth.now(clock).minusMonths(1);
    }

    /**
     * Checking accounts that may owe interest for the month and have not been charged for it: those with an
     * overdraft now, and those overdrawn at some point since the month before it began (a limit can only be
     * removed once the balance is back above zero).
     */
    @Transactional(readOnly = true)
    public List<Long> dueIds(YearMonth month) {
        return jdbc.queryForList("""
                select a.id from accounts a
                where a.type = 'CHECKING' and a.created_at < ?
                  and (a.overdraft_limit > 0 or exists (select 1 from account_transactions t
                       where t.account_id = a.id and t.balance_after < 0 and t.created_at >= ?))
                  and not exists (select 1 from overdraft_interest_months m where m.account_id = a.id and m.month = ?)
                order by a.id
                """, Long.class, start(month.plusMonths(1)), start(month.minusMonths(1)), month.atDay(1));
    }

    /** Charges one month's interest. False when another copy of the service did it, or nothing was owed. */
    public boolean charge(Long accountId, YearMonth month) {
        Account account = accounts.findById(accountId).orElse(null);
        if (account == null) {
            return false;
        }
        LocalDate opened = LocalDate.ofInstant(account.getCreatedAt(), clock.getZone());
        LocalDate from = month.atDay(1).isBefore(opened) ? opened : month.atDay(1);
        BigDecimal interest = owed(accountId, from, month.plusMonths(1).atDay(1));
        if (account.getOverdraftLimit().signum() == 0) {
            // The overdraft was removed since, which needed the balance back above zero. An account without one
            // can't go below zero, so what doesn't fit in the balance is written off.
            interest = interest.min(account.getBalance().max(BigDecimal.ZERO));
        }
        try {
            jdbc.update("insert into overdraft_interest_months (account_id, month, amount, charged_at) values (?, ?, ?, ?)",
                    accountId, month.atDay(1), interest, Timestamp.from(clock.instant()));
        } catch (DuplicateKeyException e) {
            return false;
        }
        if (interest.signum() <= 0) {
            return false;
        }
        account.charge(interest);
        Account saved = accounts.saveAndFlush(account);
        ledger.save(new AccountTransaction(saved, TransactionType.OVERDRAFT_INTEREST, interest));
        String number = saved.getAccountNumber();
        events.record("OVERDRAFT_INTEREST_CHARGED", saved.getId(), Map.of("amount", interest,
                "balanceAfter", saved.getBalance(), "customerId", saved.getCustomerId(),
                "accountEnding", number.substring(number.length() - 4), "month", month.toString()));
        return true;
    }

    /** Interest on each day's closing balance below zero, from one day up to, not including, another. */
    BigDecimal owed(Long accountId, LocalDate from, LocalDate until) {
        ZoneId zone = clock.getZone();
        Instant start = from.atStartOfDay(zone).toInstant();
        BigDecimal balance = ledger.findFirstByAccountIdAndCreatedAtLessThanOrderByIdDesc(accountId, start)
                .map(AccountTransaction::getBalanceAfter).orElse(BigDecimal.ZERO);
        Iterator<AccountTransaction> entries = ledger.findByAccountIdAndCreatedAtGreaterThanEqualAndCreatedAtLessThanOrderById(
                accountId, start, until.atStartOfDay(zone).toInstant()).iterator();
        AccountTransaction next = entries.hasNext() ? entries.next() : null;
        BigDecimal overdrawnDays = BigDecimal.ZERO;
        for (LocalDate day = from; day.isBefore(until); day = day.plusDays(1)) {
            Instant endOfDay = day.plusDays(1).atStartOfDay(zone).toInstant();
            while (next != null && next.getCreatedAt().isBefore(endOfDay)) {
                balance = next.getBalanceAfter();
                next = entries.hasNext() ? entries.next() : null;
            }
            if (balance.signum() < 0) {
                overdrawnDays = overdrawnDays.add(balance.negate());
            }
        }
        return overdrawnDays.multiply(annualRate).divide(HUNDRED.multiply(DAYS_IN_YEAR), 2, RoundingMode.DOWN);
    }

    private Timestamp start(YearMonth month) {
        return Timestamp.from(month.atDay(1).atStartOfDay(clock.getZone()).toInstant());
    }
}
