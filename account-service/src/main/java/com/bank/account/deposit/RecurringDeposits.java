package com.bank.account.deposit;

import com.bank.account.Account;
import com.bank.account.AccountRepository;
import com.bank.account.AccountTransaction;
import com.bank.account.AccountTransactionRepository;
import com.bank.account.InsufficientFundsException;
import com.bank.account.TransactionType;
import com.bank.account.currency.ExchangeRates;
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
 * Recurring deposits: the same amount saved from an account every month for 6, 12 or 24 months at a rate fixed when
 * it is opened. The first payment is taken then, the others on the same day of the following months. At the end
 * everything saved goes back to the account with its interest. It can be closed early, at the lower early rate.
 *
 * <p>A payment that can't be taken for want of money is tried every hour for a few days, then that month is missed:
 * the customer simply saves, and earns, less. Each payment earns interest on its own, for the days it was held,
 * worked out as for fixed deposits. Who may see or change the account is checked by the caller.
 */
@Service
@Transactional
public class RecurringDeposits {

    static final int MAX_ACTIVE = 5;

    public enum Status { ACTIVE, MATURED, CLOSED_EARLY }

    /** What {@link #process} did. */
    public enum Outcome { NOTHING_DUE, TAKEN, NOT_ENOUGH_MONEY, MISSED, PAID_OUT }

    public record NewDeposit(
            @NotNull @DecimalMin("0.01") @Digits(integer = 17, fraction = 2) BigDecimal monthlyAmount,
            @NotNull Integer months) {
    }

    public record Term(int months, BigDecimal annualRate) {
    }

    /**
     * interest: what it pays at the end if every payment still to come is made, or what it paid once it is over.
     * interestIfClosedNow and nextPaymentOn are null unless it is still going; nextPaymentOn also when all are done.
     */
    public record Deposit(Long id, BigDecimal monthlyAmount, int months, BigDecimal annualRate, LocalDate openedOn,
            LocalDate maturesOn, Status status, BigDecimal saved, int paymentsMade, int paymentsMissed,
            LocalDate nextPaymentOn, boolean paymentLate, BigDecimal interest, BigDecimal interestIfClosedNow,
            LocalDate closedOn) {
    }

    /** What can be opened now, and this account's deposits: those still going first, newest first. */
    public record Deposits(List<Term> terms, BigDecimal earlyAnnualRate, BigDecimal minAmount, BigDecimal maxAmount,
            List<Deposit> deposits) {
    }

    private record Row(Long id, Long accountId, BigDecimal monthlyAmount, int months, BigDecimal annualRate,
            BigDecimal earlyRate, LocalDate openedOn, LocalDate maturesOn, int monthsDone, boolean problemTold,
            Status status, BigDecimal interestPaid, LocalDate closedOn) {

        /** When the next monthly payment is due, or null when none are left. */
        LocalDate nextPaymentOn() {
            return monthsDone < months ? openedOn.plusMonths(monthsDone) : null;
        }
    }

    private record Payment(BigDecimal amount, LocalDate paidOn) {
    }

    private static final String COLUMNS = """
            select id, account_id, monthly_amount, term_months, annual_rate, early_annual_rate, opened_on, matures_on,
                   months_done, problem_told, status, interest_paid, closed_on
            from recurring_deposits
            """;

    private final JdbcTemplate jdbc;
    private final AccountRepository accounts;
    private final AccountTransactionRepository ledger;
    private final DomainEvents events;
    private final Map<Integer, BigDecimal> rates = new TreeMap<>();
    private final BigDecimal earlyRate;
    private final BigDecimal minAmount;
    private final BigDecimal maxAmount;
    private final int giveUpAfterDays;
    private final Clock clock;

    RecurringDeposits(JdbcTemplate jdbc, AccountRepository accounts, AccountTransactionRepository ledger,
            DomainEvents events,
            @Value("${bank.recurring-deposits.rates.months-6}") BigDecimal sixMonths,
            @Value("${bank.recurring-deposits.rates.months-12}") BigDecimal twelveMonths,
            @Value("${bank.recurring-deposits.rates.months-24}") BigDecimal twentyFourMonths,
            @Value("${bank.recurring-deposits.rates.early}") BigDecimal earlyRate,
            @Value("${bank.recurring-deposits.min-amount}") BigDecimal minAmount,
            @Value("${bank.recurring-deposits.max-amount}") BigDecimal maxAmount,
            @Value("${bank.recurring-deposits.give-up-after-days}") int giveUpAfterDays,
            @Value("${bank.transfers.time-zone}") ZoneId timeZone) {
        this.jdbc = jdbc;
        this.accounts = accounts;
        this.ledger = ledger;
        this.events = events;
        this.rates.put(6, sixMonths);
        this.rates.put(12, twelveMonths);
        this.rates.put(24, twentyFourMonths);
        this.earlyRate = earlyRate;
        this.minAmount = minAmount;
        this.maxAmount = maxAmount;
        this.giveUpAfterDays = giveUpAfterDays;
        this.clock = Clock.system(timeZone);
    }

    @Transactional(readOnly = true)
    public Deposits list(Long accountId) {
        account(accountId);
        LocalDate today = LocalDate.now(clock);
        List<Row> rows = jdbc.query(COLUMNS + " where account_id = ? order by (status = 'ACTIVE') desc, id desc",
                (found, number) -> row(found), accountId);
        return new Deposits(rates.entrySet().stream().map(rate -> new Term(rate.getKey(), rate.getValue())).toList(),
                earlyRate, minAmount, maxAmount, rows.stream().map(row -> view(row, today)).toList());
    }

    /** Opens it and takes the first payment. Only from the account's own money: never its overdraft. */
    public Deposits open(Long accountId, NewDeposit request) {
        Account account = account(accountId);
        ExchangeRates.requireHome(account.getCurrency(), "a recurring deposit");
        BigDecimal amount = request.monthlyAmount().setScale(2, RoundingMode.UNNECESSARY);
        BigDecimal rate = rates.get(request.months());
        if (rate == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Pick 6, 12 or 24 months.");
        }
        if (amount.compareTo(minAmount) < 0 || amount.compareTo(maxAmount) > 0) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "Save between "
                    + minAmount.toPlainString() + " and " + maxAmount.toPlainString() + " a month.");
        }
        if (account.ownMoneyAvailable().compareTo(amount) < 0) {
            throw new InsufficientFundsException("The first payment is taken now, and this account has "
                    + account.ownMoneyAvailable().max(BigDecimal.ZERO).toPlainString() + " that can be saved.");
        }
        Integer active = jdbc.queryForObject(
                "select count(*) from recurring_deposits where account_id = ? and status = 'ACTIVE'", Integer.class,
                accountId);
        if (active != null && active >= MAX_ACTIVE) {
            throw new ConflictException("An account can have " + MAX_ACTIVE + " recurring deposits at once.");
        }
        LocalDate today = LocalDate.now(clock);
        LocalDate maturesOn = today.plusMonths(request.months());
        Long id = jdbc.queryForObject("""
                insert into recurring_deposits (account_id, monthly_amount, term_months, annual_rate,
                    early_annual_rate, opened_on, matures_on, created_at)
                values (?, ?, ?, ?, ?, ?, ?, ?) returning id
                """, Long.class, accountId, amount, request.months(), rate, earlyRate.min(rate), Date.valueOf(today),
                Date.valueOf(maturesOn), Timestamp.from(clock.instant()));
        // Two at the same moment: the account's version check refuses the second.
        Account saved = take(lock(id), account, today);
        events.record("RECURRING_DEPOSIT_OPENED", auditId(id), Map.of("customerId", saved.getCustomerId(),
                "accountId", accountId, "amount", amount, "balanceAfter", saved.getBalance(),
                "accountEnding", ending(saved), "months", request.months(), "maturesOn", maturesOn.toString()));
        return list(accountId);
    }

    /** Pays back what was saved before it matures, with interest at the early rate. One already due is paid in full. */
    public Deposits closeEarly(Long accountId, Long id) {
        Row deposit = lock(id);
        if (deposit == null || !deposit.accountId().equals(accountId)) {
            throw new ResourceNotFoundException("Recurring deposit " + id + " not found.");
        }
        if (deposit.status() != Status.ACTIVE) {
            throw new ConflictException("This recurring deposit has already been paid out.");
        }
        payOut(deposit, LocalDate.now(clock));
        return list(accountId);
    }

    /** Deposits with a payment to take or that have matured. */
    @Transactional(readOnly = true)
    public List<Long> dueIds() {
        Date today = Date.valueOf(LocalDate.now(clock));
        return jdbc.queryForList("""
                select id from recurring_deposits
                where status = 'ACTIVE' and (matures_on <= ?
                    or (months_done < term_months and opened_on + make_interval(months => months_done) <= ?))
                order by id
                """, Long.class, today, today);
    }

    /** Does the one thing that is due, if any: pays the deposit out, or takes (or gives up on) a monthly payment. */
    public Outcome process(Long id) {
        LocalDate today = LocalDate.now(clock);
        Row deposit = lock(id);
        if (deposit == null || deposit.status() != Status.ACTIVE) {
            return Outcome.NOTHING_DUE;
        }
        if (!deposit.maturesOn().isAfter(today)) {
            payOut(deposit, today);
            return Outcome.PAID_OUT;
        }
        LocalDate due = deposit.nextPaymentOn();
        if (due == null || due.isAfter(today)) {
            return Outcome.NOTHING_DUE;
        }
        Account account = account(deposit.accountId());
        if (account.ownMoneyAvailable().compareTo(deposit.monthlyAmount()) >= 0) {
            Account saved = take(deposit, account, today);
            events.record("RECURRING_DEPOSIT_PAYMENT", auditId(id), Map.of("customerId", saved.getCustomerId(),
                    "accountId", saved.getId(), "amount", deposit.monthlyAmount(), "balanceAfter", saved.getBalance(),
                    "accountEnding", ending(saved)));
            return Outcome.TAKEN;
        }
        boolean missed = today.isAfter(due.plusDays(giveUpAfterDays));
        if (!deposit.problemTold()) {
            LocalDate lastTry = due.plusDays(giveUpAfterDays);
            events.record("RECURRING_DEPOSIT_NOT_TAKEN", auditId(id), Map.of("customerId", account.getCustomerId(),
                    "accountId", account.getId(), "amount", deposit.monthlyAmount(), "accountEnding", ending(account),
                    "missed", missed, "lastTry", lastTry.toString()));
        }
        if (missed) {
            jdbc.update("update recurring_deposits set months_done = months_done + 1, problem_told = false where id = ?", id);
            return Outcome.MISSED;
        }
        jdbc.update("update recurring_deposits set problem_told = true where id = ?", id);
        return Outcome.NOT_ENOUGH_MONEY;
    }

    /** Takes the next monthly payment. The deposit's row is locked, so each is taken once. */
    private Account take(Row deposit, Account account, LocalDate today) {
        account.withdraw(deposit.monthlyAmount());
        Account saved = accounts.saveAndFlush(account);
        ledger.save(new AccountTransaction(saved, TransactionType.RECURRING_DEPOSIT_OUT, deposit.monthlyAmount()));
        jdbc.update("insert into recurring_deposit_payments (deposit_id, number, amount, paid_on) values (?, ?, ?, ?)",
                deposit.id(), deposit.monthsDone() + 1, deposit.monthlyAmount(), Date.valueOf(today));
        jdbc.update("update recurring_deposits set months_done = months_done + 1, problem_told = false where id = ?",
                deposit.id());
        return saved;
    }

    /** The deposit's row is locked, so it is paid out once. */
    private void payOut(Row deposit, LocalDate today) {
        boolean matured = !deposit.maturesOn().isAfter(today);
        List<Payment> payments = payments(deposit.id());
        BigDecimal saved = total(payments);
        BigDecimal interest = matured ? interest(payments, deposit.annualRate(), deposit.maturesOn())
                : interest(payments, deposit.earlyRate(), today);
        // There is always at least the payment taken when it was opened.
        Account account = account(deposit.accountId());
        account.deposit(saved);
        account = accounts.saveAndFlush(account);
        ledger.save(new AccountTransaction(account, TransactionType.RECURRING_DEPOSIT_IN, saved));
        if (interest.signum() > 0) {
            // An INTEREST entry of its own, so year-end statements and the interest report count it.
            account.deposit(interest);
            account = accounts.saveAndFlush(account);
            ledger.save(new AccountTransaction(account, TransactionType.INTEREST, interest));
        }
        jdbc.update("update recurring_deposits set status = ?, interest_paid = ?, closed_on = ? where id = ?",
                (matured ? Status.MATURED : Status.CLOSED_EARLY).name(), interest, Date.valueOf(today), deposit.id());
        events.record("RECURRING_DEPOSIT_PAID_OUT", auditId(deposit.id()), Map.of("customerId",
                account.getCustomerId(), "accountId", account.getId(), "amount", saved.add(interest), "principal",
                saved, "interest", interest, "early", !matured, "balanceAfter", account.getBalance(),
                "accountEnding", ending(account)));
    }

    private Deposit view(Row row, LocalDate today) {
        List<Payment> payments = payments(row.id());
        boolean active = row.status() == Status.ACTIVE;
        LocalDate next = active ? row.nextPaymentOn() : null;
        BigDecimal interest = row.interestPaid();
        BigDecimal now = null;
        if (active) {
            boolean due = !row.maturesOn().isAfter(today);
            now = due ? interest(payments, row.annualRate(), row.maturesOn()) : interest(payments, row.earlyRate(), today);
            interest = interest(payments, row.annualRate(), row.maturesOn());
            for (int month = row.monthsDone(); !due && month < row.months(); month++) {
                LocalDate on = row.openedOn().plusMonths(month);
                interest = interest.add(FixedDeposits.interest(row.monthlyAmount(), row.annualRate(),
                        on.isBefore(today) ? today : on, row.maturesOn()));
            }
        }
        return new Deposit(row.id(), row.monthlyAmount(), row.months(), row.annualRate(), row.openedOn(),
                row.maturesOn(), row.status(), total(payments), payments.size(), row.monthsDone() - payments.size(),
                next, next != null && row.problemTold(), interest, now, row.closedOn());
    }

    private List<Payment> payments(Long id) {
        return jdbc.query("select amount, paid_on from recurring_deposit_payments where deposit_id = ? order by number",
                (rows, number) -> new Payment(rows.getBigDecimal(1), rows.getDate(2).toLocalDate()), id);
    }

    private static BigDecimal total(List<Payment> payments) {
        return payments.stream().map(Payment::amount).reduce(BigDecimal.ZERO.setScale(2), BigDecimal::add);
    }

    private static BigDecimal interest(List<Payment> payments, BigDecimal annualRate, LocalDate until) {
        return payments.stream().map(payment -> FixedDeposits.interest(payment.amount(), annualRate, payment.paidOn(), until))
                .reduce(BigDecimal.ZERO.setScale(2), BigDecimal::add);
    }

    private Row lock(Long id) {
        return jdbc.query(COLUMNS + " where id = ? for update", (rows, number) -> row(rows), id).stream()
                .findFirst().orElse(null);
    }

    private static Row row(ResultSet rows) throws SQLException {
        Date closed = rows.getDate(13);
        return new Row(rows.getLong(1), rows.getLong(2), rows.getBigDecimal(3), rows.getInt(4), rows.getBigDecimal(5),
                rows.getBigDecimal(6), rows.getDate(7).toLocalDate(), rows.getDate(8).toLocalDate(), rows.getInt(9),
                rows.getBoolean(10), Status.valueOf(rows.getString(11)), rows.getBigDecimal(12),
                closed == null ? null : closed.toLocalDate());
    }

    private Account account(Long id) {
        return accounts.findById(id).orElseThrow(() -> new ResourceNotFoundException("Account " + id + " not found."));
    }

    private static String ending(Account account) {
        String number = account.getAccountNumber();
        return number.substring(number.length() - 4);
    }

    /** Deposit and account ids can be the same number, so the audit log names these "recurring-deposit-<id>". */
    private static String auditId(Long id) {
        return "recurring-deposit-" + id;
    }
}
