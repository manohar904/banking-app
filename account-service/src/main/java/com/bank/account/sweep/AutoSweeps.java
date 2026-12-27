package com.bank.account.sweep;

import com.bank.account.Account;
import com.bank.account.AccountRepository;
import com.bank.account.AccountTransaction;
import com.bank.account.AccountTransactionRepository;
import com.bank.account.AccountType;
import com.bank.account.TransactionType;
import com.bank.account.currency.ExchangeRates;
import com.bank.common.ResourceNotFoundException;
import com.bank.common.events.DomainEvents;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Auto-sweep: once a day, what a checking account holds above an amount the customer chose to keep in it moves to
 * one of the same customer's savings accounts. The first sweep is the day after it is turned on or changed. Like
 * round-ups it is saving, not spending: it sets off no spending alert and does not count towards the daily transfer
 * limit. Who may see or change the account is checked by the caller.
 */
@Service
@Transactional
public class AutoSweeps {

    /** Less than this over is left alone, so that the ledger isn't filled with pennies. */
    static final BigDecimal SMALLEST = new BigDecimal("1.00");

    public record SetSweep(@NotNull Long savingsAccountId,
            @NotNull @DecimalMin("0.00") @Digits(integer = 17, fraction = 2) BigDecimal keepAmount) {
    }

    /** movedThisMonth and movedInTotal are what this account's sweeps have moved so far. */
    public record SweepResponse(Long accountId, Long savingsAccountId, String savingsAccountNumber,
            BigDecimal keepAmount, LocalDate nextOn, BigDecimal movedThisMonth, BigDecimal movedInTotal) {
    }

    private record Rule(Long savingsAccountId, BigDecimal keepAmount, LocalDate nextOn) {
    }

    private static final String RULE = "select savings_account_id, keep_amount, next_on from auto_sweeps where account_id = ?";

    private final JdbcTemplate jdbc;
    private final AccountRepository accounts;
    private final AccountTransactionRepository ledger;
    private final DomainEvents events;
    private final Clock clock;

    AutoSweeps(JdbcTemplate jdbc, AccountRepository accounts, AccountTransactionRepository ledger, DomainEvents events,
            @Value("${bank.transfers.time-zone}") ZoneId timeZone) {
        this.jdbc = jdbc;
        this.accounts = accounts;
        this.ledger = ledger;
        this.events = events;
        this.clock = Clock.system(timeZone);
    }

    @Transactional(readOnly = true)
    public Optional<SweepResponse> find(Long accountId) {
        account(accountId);
        return rule(RULE, accountId).map(rule -> response(accountId, rule));
    }

    /** Turns it on, or changes where the money goes and how much stays. */
    public SweepResponse set(Long accountId, SetSweep request) {
        Account account = account(accountId);
        if (account.getType() != AccountType.CHECKING) {
            throw badRequest("Auto-sweep is for checking accounts.");
        }
        Account savings = accounts.findById(request.savingsAccountId())
                .filter(found -> found.getCustomerId().equals(account.getCustomerId()))
                .orElseThrow(() -> new ResourceNotFoundException("Account " + request.savingsAccountId() + " not found."));
        if (savings.getType() != AccountType.SAVINGS) {
            throw badRequest("Auto-sweep moves money into a savings account.");
        }
        ExchangeRates.requireHome(account.getCurrency(), "auto-sweep");
        ExchangeRates.requireHome(savings.getCurrency(), "auto-sweep");
        BigDecimal keep = request.keepAmount().setScale(2, RoundingMode.UNNECESSARY);
        LocalDate tomorrow = LocalDate.now(clock).plusDays(1);
        Timestamp now = Timestamp.from(clock.instant());
        jdbc.update("""
                insert into auto_sweeps (account_id, savings_account_id, keep_amount, next_on, created_at, updated_at)
                values (?, ?, ?, ?, ?, ?)
                on conflict (account_id) do update set savings_account_id = excluded.savings_account_id,
                    keep_amount = excluded.keep_amount, next_on = excluded.next_on, updated_at = excluded.updated_at
                """, accountId, savings.getId(), keep, Date.valueOf(tomorrow), now, now);
        events.record("AUTO_SWEEP_SET", accountId, Map.of("customerId", account.getCustomerId(),
                "savingsAccountId", savings.getId(), "keepAmount", keep));
        return response(accountId, new Rule(savings.getId(), keep, tomorrow));
    }

    /** Turns it off. Turning it off when it is off is fine. */
    public void remove(Long accountId) {
        Account account = account(accountId);
        if (jdbc.update("delete from auto_sweeps where account_id = ?", accountId) > 0) {
            events.record("AUTO_SWEEP_REMOVED", accountId, Map.of("customerId", account.getCustomerId()));
        }
    }

    @Transactional(readOnly = true)
    public List<Long> dueIds() {
        return jdbc.queryForList("select s.account_id from auto_sweeps s join accounts a on a.id = s.account_id "
                        + "where s.next_on <= ? and a.dormant_since is null order by s.account_id", Long.class,
                Date.valueOf(LocalDate.now(clock)));
    }

    /** Moves what is over the amount to keep, if today's sweep has not been done. Returns whether money moved. */
    public boolean sweepIfDue(Long accountId) {
        LocalDate today = LocalDate.now(clock);
        // Locked, so two copies of the service can't both do today's.
        Rule rule = rule(RULE + " for update", accountId).orElse(null);
        if (rule == null || rule.nextOn().isAfter(today)) {
            return false;
        }
        jdbc.update("update auto_sweeps set next_on = ? where account_id = ?", Date.valueOf(today.plusDays(1)), accountId);
        Account account = account(accountId);
        // The account's own money only: never its overdraft.
        BigDecimal over = account.ownMoneyAvailable().subtract(rule.keepAmount());
        if (over.compareTo(SMALLEST) < 0) {
            return false;
        }
        Account savings = account(rule.savingsAccountId());
        UUID transferId = UUID.randomUUID();
        // The lower account id first, as transfers do, so two moves cannot wait on each other.
        if (account.getId() < savings.getId()) {
            take(account, savings, over, transferId);
            give(savings, account, over, transferId);
        } else {
            give(savings, account, over, transferId);
            take(account, savings, over, transferId);
        }
        String number = account.getAccountNumber();
        events.record("AUTO_SWEEP_MOVED", accountId, Map.of("customerId", account.getCustomerId(), "amount", over,
                "savingsAccountId", savings.getId(), "transferId", transferId.toString(),
                "balanceAfter", account.getBalance(), "accountEnding", number.substring(number.length() - 4)));
        return true;
    }

    private void take(Account from, Account to, BigDecimal amount, UUID transferId) {
        from.withdraw(amount);
        Account saved = accounts.saveAndFlush(from);
        ledger.save(new AccountTransaction(saved, TransactionType.SWEEP_OUT, amount, transferId, to.getAccountNumber(), null));
    }

    private void give(Account to, Account from, BigDecimal amount, UUID transferId) {
        to.deposit(amount);
        Account saved = accounts.saveAndFlush(to);
        ledger.save(new AccountTransaction(saved, TransactionType.SWEEP_IN, amount, transferId, from.getAccountNumber(), null));
    }

    private Optional<Rule> rule(String sql, Long accountId) {
        return jdbc.query(sql, (row, number) -> new Rule(row.getLong(1), row.getBigDecimal(2).setScale(2),
                row.getDate(3).toLocalDate()), accountId).stream().findFirst();
    }

    private SweepResponse response(Long accountId, Rule rule) {
        String number = accounts.findById(rule.savingsAccountId()).map(Account::getAccountNumber).orElse(null);
        return new SweepResponse(accountId, rule.savingsAccountId(), number, rule.keepAmount(), rule.nextOn(),
                sum(accountId, YearMonth.now(clock).atDay(1).atStartOfDay(clock.getZone()).toInstant()),
                sum(accountId, Instant.EPOCH));
    }

    private BigDecimal sum(Long accountId, Instant since) {
        BigDecimal sum = ledger.sumOfTypesSince(accountId, Set.of(TransactionType.SWEEP_OUT), since);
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
