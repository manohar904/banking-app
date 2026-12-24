package com.bank.account.deposit;

import com.bank.account.currency.ExchangeRates;
import com.bank.account.Account;
import com.bank.account.AccountRepository;
import com.bank.account.AccountTransaction;
import com.bank.account.AccountTransactionRepository;
import com.bank.account.InsufficientFundsException;
import com.bank.account.TransactionType;
import com.bank.common.ConflictException;
import com.bank.common.ResourceNotFoundException;
import com.bank.common.events.DomainEvents;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Fixed deposits: money locked away from an account for 3, 6 or 12 months at a rate fixed when it is opened.
 * When it matures the money and its interest go back to the same account. It can be closed early, at the lower
 * early rate for the days it was held. Interest is principal x rate / 365 for each day, dropping part-cents.
 * Days are in the bank's time zone. Who may see or change the account is checked by the caller.
 */
@Service
@Transactional
public class FixedDeposits {

    static final int MAX_ACTIVE = 10;

    public enum Status { ACTIVE, MATURED, CLOSED_EARLY }

    public record NewDeposit(@NotNull @DecimalMin("0.01") @Digits(integer = 17, fraction = 2) BigDecimal amount,
            @NotNull Integer months) {
    }

    public record Term(int months, BigDecimal annualRate) {
    }

    /**
     * interest is what it pays when it matures, or what it paid once it is over. interestIfClosedNow is null
     * unless it is still going.
     */
    public record Deposit(Long id, BigDecimal principal, int months, BigDecimal annualRate, LocalDate openedOn,
            LocalDate maturesOn, Status status, BigDecimal interest, BigDecimal interestIfClosedNow,
            LocalDate closedOn) {
    }

    /** What can be opened now, and this account's deposits: those still going first, newest first. */
    public record Deposits(List<Term> terms, BigDecimal earlyAnnualRate, BigDecimal minAmount, BigDecimal maxAmount,
            List<Deposit> deposits) {
    }

    private record Row(Long id, Long accountId, BigDecimal principal, int months, BigDecimal annualRate,
            BigDecimal earlyRate, LocalDate openedOn, LocalDate maturesOn, Status status, BigDecimal interestPaid,
            LocalDate closedOn) {
    }

    private static final String COLUMNS = """
            select id, account_id, principal, term_months, annual_rate, early_annual_rate, opened_on, matures_on,
                   status, interest_paid, closed_on
            from fixed_deposits
            """;
    private static final BigDecimal PERCENT_DAYS_IN_YEAR = BigDecimal.valueOf(36_500);

    private final JdbcTemplate jdbc;
    private final AccountRepository accounts;
    private final AccountTransactionRepository ledger;
    private final DomainEvents events;
    private final Map<Integer, BigDecimal> rates = new TreeMap<>();
    private final BigDecimal earlyRate;
    private final BigDecimal minAmount;
    private final BigDecimal maxAmount;
    private final Clock clock;

    FixedDeposits(JdbcTemplate jdbc, AccountRepository accounts, AccountTransactionRepository ledger,
            DomainEvents events,
            @Value("${bank.fixed-deposits.rates.months-3}") BigDecimal threeMonths,
            @Value("${bank.fixed-deposits.rates.months-6}") BigDecimal sixMonths,
            @Value("${bank.fixed-deposits.rates.months-12}") BigDecimal twelveMonths,
            @Value("${bank.fixed-deposits.rates.early}") BigDecimal earlyRate,
            @Value("${bank.fixed-deposits.min-amount}") BigDecimal minAmount,
            @Value("${bank.fixed-deposits.max-amount}") BigDecimal maxAmount,
            @Value("${bank.transfers.time-zone}") ZoneId timeZone) {
        this.jdbc = jdbc;
        this.accounts = accounts;
        this.ledger = ledger;
        this.events = events;
        this.rates.put(3, threeMonths);
        this.rates.put(6, sixMonths);
        this.rates.put(12, twelveMonths);
        this.earlyRate = earlyRate;
        this.minAmount = minAmount;
        this.maxAmount = maxAmount;
        this.clock = Clock.system(timeZone);
    }

    @Transactional(readOnly = true)
    public Deposits list(Long accountId) {
        account(accountId);
        LocalDate today = LocalDate.now(clock);
        List<Deposit> deposits = jdbc.query(COLUMNS + " where account_id = ? order by (status = 'ACTIVE') desc, id desc",
                (rows, number) -> view(row(rows), today), accountId);
        return new Deposits(rates.entrySet().stream().map(rate -> new Term(rate.getKey(), rate.getValue())).toList(),
                earlyRate, minAmount, maxAmount, deposits);
    }

    /** Takes the money out of the account and locks it away. Only the account's own money: never its overdraft. */
    public Deposits open(Long accountId, NewDeposit request) {
        Account account = account(accountId);
        ExchangeRates.requireHome(account.getCurrency(), "a fixed deposit");
        BigDecimal amount = request.amount().setScale(2, RoundingMode.UNNECESSARY);
        BigDecimal rate = rates.get(request.months());
        if (rate == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Pick 3, 6 or 12 months.");
        }
        if (amount.compareTo(minAmount) < 0 || amount.compareTo(maxAmount) > 0) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "A fixed deposit is between "
                    + minAmount.toPlainString() + " and " + maxAmount.toPlainString() + ".");
        }
        if (account.ownMoneyAvailable().compareTo(amount) < 0) {
            throw new InsufficientFundsException("This account has "
                    + account.ownMoneyAvailable().max(BigDecimal.ZERO).toPlainString() + " that can be locked away.");
        }
        Integer active = jdbc.queryForObject(
                "select count(*) from fixed_deposits where account_id = ? and status = 'ACTIVE'", Integer.class, accountId);
        if (active != null && active >= MAX_ACTIVE) {
            throw new ConflictException("An account can have " + MAX_ACTIVE + " fixed deposits at once.");
        }
        // Two at the same moment: the account's version check refuses the second.
        account.withdraw(amount);
        Account saved = accounts.saveAndFlush(account);
        ledger.save(new AccountTransaction(saved, TransactionType.FIXED_DEPOSIT_OUT, amount));
        LocalDate today = LocalDate.now(clock);
        LocalDate maturesOn = today.plusMonths(request.months());
        Long id = jdbc.queryForObject("""
                insert into fixed_deposits (account_id, principal, term_months, annual_rate, early_annual_rate,
                    opened_on, matures_on, created_at)
                values (?, ?, ?, ?, ?, ?, ?, ?) returning id
                """, Long.class, accountId, amount, request.months(), rate, earlyRate.min(rate), Date.valueOf(today),
                Date.valueOf(maturesOn), Timestamp.from(clock.instant()));
        events.record("FIXED_DEPOSIT_OPENED", auditId(id), Map.of("customerId", saved.getCustomerId(),
                "accountId", accountId, "amount", amount, "balanceAfter", saved.getBalance(),
                "accountEnding", ending(saved), "maturesOn", maturesOn.toString()));
        return list(accountId);
    }

    /** Pays it back before it matures, with interest at the early rate. One already due is paid out in full. */
    public Deposits closeEarly(Long accountId, Long id) {
        Row deposit = lock(id);
        if (deposit == null || !deposit.accountId().equals(accountId)) {
            throw new ResourceNotFoundException("Fixed deposit " + id + " not found.");
        }
        if (deposit.status() != Status.ACTIVE) {
            throw new ConflictException("This fixed deposit has already been paid out.");
        }
        payOut(deposit, LocalDate.now(clock));
        return list(accountId);
    }

    @Transactional(readOnly = true)
    public List<Long> dueIds() {
        return jdbc.queryForList("select id from fixed_deposits where status = 'ACTIVE' and matures_on <= ? order by id",
                Long.class, Date.valueOf(LocalDate.now(clock)));
    }

    /** Pays it out if it has matured. Returns whether it did. */
    public boolean payIfMatured(Long id) {
        LocalDate today = LocalDate.now(clock);
        Row deposit = lock(id);
        if (deposit == null || deposit.status() != Status.ACTIVE || deposit.maturesOn().isAfter(today)) {
            return false;
        }
        payOut(deposit, today);
        return true;
    }

    /** The deposit's row is locked, so it is paid out once. */
    private void payOut(Row deposit, LocalDate today) {
        boolean matured = !deposit.maturesOn().isAfter(today);
        BigDecimal interest = matured ? fullInterest(deposit) : earlyInterest(deposit, today);
        Account account = account(deposit.accountId());
        account.deposit(deposit.principal());
        Account saved = accounts.saveAndFlush(account);
        ledger.save(new AccountTransaction(saved, TransactionType.FIXED_DEPOSIT_IN, deposit.principal()));
        if (interest.signum() > 0) {
            // An INTEREST entry of its own, so year-end statements and the interest report count it.
            saved.deposit(interest);
            saved = accounts.saveAndFlush(saved);
            ledger.save(new AccountTransaction(saved, TransactionType.INTEREST, interest));
        }
        jdbc.update("update fixed_deposits set status = ?, interest_paid = ?, closed_on = ? where id = ?",
                (matured ? Status.MATURED : Status.CLOSED_EARLY).name(), interest, Date.valueOf(today), deposit.id());
        events.record("FIXED_DEPOSIT_PAID_OUT", auditId(deposit.id()), Map.of("customerId", saved.getCustomerId(),
                "accountId", saved.getId(), "amount", deposit.principal().add(interest), "principal",
                deposit.principal(), "interest", interest, "early", !matured, "balanceAfter", saved.getBalance(),
                "accountEnding", ending(saved)));
    }

    private static Deposit view(Row row, LocalDate today) {
        boolean active = row.status() == Status.ACTIVE;
        BigDecimal now = !active ? null : row.maturesOn().isAfter(today) ? earlyInterest(row, today) : fullInterest(row);
        return new Deposit(row.id(), row.principal(), row.months(), row.annualRate(), row.openedOn(), row.maturesOn(),
                row.status(), active ? fullInterest(row) : row.interestPaid(), now, row.closedOn());
    }

    private static BigDecimal fullInterest(Row row) {
        return interest(row.principal(), row.annualRate(), row.openedOn(), row.maturesOn());
    }

    private static BigDecimal earlyInterest(Row row, LocalDate today) {
        return interest(row.principal(), row.earlyRate(), row.openedOn(), today);
    }

    static BigDecimal interest(BigDecimal principal, BigDecimal annualRate, LocalDate from, LocalDate until) {
        return principal.multiply(annualRate).multiply(BigDecimal.valueOf(ChronoUnit.DAYS.between(from, until)))
                .divide(PERCENT_DAYS_IN_YEAR, 2, RoundingMode.DOWN);
    }

    private Row lock(Long id) {
        return jdbc.query(COLUMNS + " where id = ? for update", (rows, number) -> row(rows), id).stream()
                .findFirst().orElse(null);
    }

    private static Row row(ResultSet rows) throws SQLException {
        Date closed = rows.getDate(11);
        return new Row(rows.getLong(1), rows.getLong(2), rows.getBigDecimal(3), rows.getInt(4), rows.getBigDecimal(5),
                rows.getBigDecimal(6), rows.getDate(7).toLocalDate(), rows.getDate(8).toLocalDate(),
                Status.valueOf(rows.getString(9)), rows.getBigDecimal(10), closed == null ? null : closed.toLocalDate());
    }

    private Account account(Long id) {
        return accounts.findById(id).orElseThrow(() -> new ResourceNotFoundException("Account " + id + " not found."));
    }

    private static String ending(Account account) {
        String number = account.getAccountNumber();
        return number.substring(number.length() - 4);
    }

    /** Deposit and account ids can be the same number, so the audit log names these "fixed-deposit-<id>". */
    private static String auditId(Long id) {
        return "fixed-deposit-" + id;
    }
}
