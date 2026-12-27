package com.bank.account;

import com.bank.account.statement.StatementCsv;
import com.bank.account.statement.StatementPdf;
import com.bank.account.statement.StatementPdf.Column;
import com.bank.common.ResourceNotFoundException;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * An account's statement for one calendar month, as a PDF: the balance at the start, every entry in the
 * month, and the balance at the end. The same entries also come as a CSV for spreadsheets. Months start at midnight in the bank's time zone, the same one the
 * daily transfer limit uses. The month still going shows everything so far.
 */
@Service
@Transactional(readOnly = true)
public class AccountStatements {

    private static final Set<TransactionType> MONEY_OUT = TransactionType.MONEY_OUT;
    private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("MMMM yyyy", Locale.ROOT);
    private static final DateTimeFormatter FULL_MONTH = DateTimeFormatter.ofPattern("MMMM yyyy", Locale.ENGLISH);

    /** A statement as a file. */
    public record File(String name, byte[] content) {
    }

    private final AccountRepository accounts;
    private final AccountTransactionRepository ledger;
    private final CustomerServiceClient customerService;
    private final Clock clock;

    AccountStatements(AccountRepository accounts, AccountTransactionRepository ledger,
            CustomerServiceClient customerService, @Value("${bank.transfers.time-zone}") ZoneId timeZone) {
        this.accounts = accounts;
        this.ledger = ledger;
        this.customerService = customerService;
        this.clock = Clock.system(timeZone);
    }

    /**
     * Who may see the account is checked by the caller. No month means this one. A month before the
     * account was opened or still to come is a 400.
     */
    public File forMonth(Long accountId, YearMonth asked) {
        Month statement = month(accountId, asked);
        Account account = statement.account();
        YearMonth month = statement.month();
        ZoneId zone = clock.getZone();
        BigDecimal opening = statement.opening();
        List<AccountTransaction> entries = statement.entries();

        BigDecimal in = BigDecimal.ZERO.setScale(2);
        BigDecimal out = BigDecimal.ZERO.setScale(2);
        BigDecimal closing = opening;
        boolean soFar = statement.soFar();
        LocalDate lastDay = soFar ? LocalDate.now(clock) : month.atEndOfMonth();

        StatementPdf pdf = new StatementPdf("Account statement");
        customerService.nameOf(account.getCustomerId()).ifPresent(name -> pdf.detail("Name", name));
        pdf.detail("Account", account.getAccountNumber() + " (" + typeName(account.getType()) + ")")
                .detail("Currency", "INR".equals(account.getCurrency()) ? null : account.getCurrency())
                .detail("Period", StatementPdf.day(month.atDay(1)) + " to " + StatementPdf.day(lastDay)
                        + (soFar ? " (month so far)" : ""))
                .detail("Made on", StatementPdf.day(LocalDate.now(clock)))
                .table("Transactions", "No money moved in or out of the account this month.",
                        new Column("Date", 1.2f, false), new Column("Description", 3f, false),
                        new Column("Money out", 1.3f, true), new Column("Money in", 1.3f, true),
                        new Column("Balance", 1.4f, true));
        for (AccountTransaction entry : entries) {
            boolean isOut = MONEY_OUT.contains(entry.getType());
            if (isOut) {
                out = out.add(entry.getAmount());
            } else {
                in = in.add(entry.getAmount());
            }
            closing = entry.getBalanceAfter();
            pdf.row(StatementPdf.day(LocalDate.ofInstant(entry.getCreatedAt(), zone)), describe(entry),
                    isOut ? StatementPdf.money(entry.getAmount()) : "",
                    isOut ? "" : StatementPdf.money(entry.getAmount()),
                    StatementPdf.money(entry.getBalanceAfter()));
        }
        pdf.summary("Balance at the start", StatementPdf.money(opening))
                .summary("Money in", StatementPdf.money(in))
                .summary("Money out", StatementPdf.money(out))
                .summary(soFar ? "Balance now" : "Balance at the end", StatementPdf.money(closing))
                .footnote("If anything here looks wrong, please contact the bank through Help.");
        return new File("statement-" + account.getAccountNumber() + "-" + month + ".pdf", pdf.toBytes());
    }

    /** The month's statement of each account the customer owns, leaving out accounts opened after it. */
    public List<File> forCustomer(Long customerId, YearMonth month) {
        return accounts.findByCustomerIdOrderById(customerId).stream()
                .filter(account -> !month.isBefore(YearMonth.from(account.getCreatedAt().atZone(clock.getZone()))))
                .map(account -> forMonth(account.getId(), month))
                .toList();
    }

    /**
     * The account's year in one PDF, for tax returns and record keeping: the balance at the start and end, money
     * in and out, and interest earned, in total and month by month. The year still going shows the year so far.
     * A year before the account was opened or still to come is a 400. Who may see the account is checked by the
     * caller.
     */
    public File forYear(Long accountId, int year) {
        Account account = accounts.findById(accountId)
                .orElseThrow(() -> new ResourceNotFoundException("Account " + accountId + " not found."));
        ZoneId zone = clock.getZone();
        LocalDate today = LocalDate.now(clock);
        int opened = account.getCreatedAt().atZone(zone).getYear();
        if (year > today.getYear()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "There is no statement for a year still to come.");
        }
        if (year < opened) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "The account was opened in " + opened + ".");
        }
        boolean soFar = year == today.getYear();
        Instant from = LocalDate.of(year, 1, 1).atStartOfDay(zone).toInstant();
        Instant until = LocalDate.of(year + 1, 1, 1).atStartOfDay(zone).toInstant();
        BigDecimal opening = ledger.findFirstByAccountIdAndCreatedAtLessThanOrderByIdDesc(accountId, from)
                .map(AccountTransaction::getBalanceAfter).orElse(BigDecimal.ZERO.setScale(2));
        List<AccountTransaction> entries =
                ledger.findByAccountIdAndCreatedAtGreaterThanEqualAndCreatedAtLessThanOrderById(accountId, from, until);

        StatementPdf pdf = new StatementPdf("Year-end statement " + year);
        customerService.nameOf(account.getCustomerId()).ifPresent(name -> pdf.detail("Name", name));
        LocalDate lastDay = soFar ? today : LocalDate.of(year, 12, 31);
        pdf.detail("Account", account.getAccountNumber() + " (" + typeName(account.getType()) + ")")
                .detail("Currency", "INR".equals(account.getCurrency()) ? null : account.getCurrency())
                .detail("Period", StatementPdf.day(LocalDate.of(year, 1, 1)) + " to " + StatementPdf.day(lastDay)
                        + (soFar ? " (year so far)" : ""))
                .detail("Made on", StatementPdf.day(today))
                .table("Month by month", "No money moved in or out of the account this year.",
                        new Column("Month", 1.6f, false), new Column("Money in", 1.3f, true),
                        new Column("Money out", 1.3f, true), new Column("Interest earned", 1.3f, true),
                        new Column("Balance at the end", 1.5f, true));

        BigDecimal in = BigDecimal.ZERO.setScale(2);
        BigDecimal out = BigDecimal.ZERO.setScale(2);
        BigDecimal interest = BigDecimal.ZERO.setScale(2);
        BigDecimal balance = opening;
        int next = 0;
        for (int number = 1; number <= 12; number++) {
            YearMonth month = YearMonth.of(year, number);
            if (month.isAfter(YearMonth.from(lastDay))) {
                break;
            }
            Instant end = month.plusMonths(1).atDay(1).atStartOfDay(zone).toInstant();
            BigDecimal monthIn = BigDecimal.ZERO.setScale(2);
            BigDecimal monthOut = BigDecimal.ZERO.setScale(2);
            BigDecimal monthInterest = BigDecimal.ZERO.setScale(2);
            boolean moved = false;
            while (next < entries.size() && entries.get(next).getCreatedAt().isBefore(end)) {
                AccountTransaction entry = entries.get(next++);
                moved = true;
                if (MONEY_OUT.contains(entry.getType())) {
                    monthOut = monthOut.add(entry.getAmount());
                } else {
                    monthIn = monthIn.add(entry.getAmount());
                }
                if (entry.getType() == TransactionType.INTEREST) {
                    monthInterest = monthInterest.add(entry.getAmount());
                }
                balance = entry.getBalanceAfter();
            }
            in = in.add(monthIn);
            out = out.add(monthOut);
            interest = interest.add(monthInterest);
            if (moved || !month.isBefore(YearMonth.from(account.getCreatedAt().atZone(zone)))) {
                pdf.row(FULL_MONTH.format(month), StatementPdf.money(monthIn), StatementPdf.money(monthOut),
                        StatementPdf.money(monthInterest), StatementPdf.money(balance));
            }
        }
        pdf.summary("Balance at the start", StatementPdf.money(opening))
                .summary("Money in", StatementPdf.money(in))
                .summary("Money out", StatementPdf.money(out))
                .summary("Interest earned", StatementPdf.money(interest))
                .summary(soFar ? "Balance now" : "Balance at the end", StatementPdf.money(balance))
                .footnote("Interest earned is included in money in. Keep this statement for your records; if"
                        + " anything here looks wrong, please contact the bank through Help.");
        return new File("year-end-statement-" + account.getAccountNumber() + "-" + year + ".pdf", pdf.toBytes());
    }

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT);

    /**
     * A receipt for one transfer sent or received, to show someone else: so it leaves out the balance, and names
     * only this account's side. Both sides' receipts carry the same reference. Who may see the account is checked
     * by the caller; an entry that is not on it is a 404, and one that is not a transfer a 400.
     */
    public File receipt(Long accountId, Long transactionId) {
        AccountTransaction entry = ledger.findByIdAndAccountId(transactionId, accountId)
                .orElseThrow(() -> new ResourceNotFoundException("Transaction " + transactionId + " not found."));
        boolean sent = entry.getType() == TransactionType.TRANSFER_OUT;
        if (!sent && entry.getType() != TransactionType.TRANSFER_IN) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Only transfers have a receipt.");
        }
        Account account = entry.getAccount();
        String own = account.getAccountNumber();
        String other = entry.getCounterpartyAccountNumber();
        // On a joint account, the holder who sent it rather than always the owner.
        Long person = sent && entry.getSentByCustomerId() != null ? entry.getSentByCustomerId() : account.getCustomerId();
        var at = entry.getCreatedAt().atZone(clock.getZone());

        StatementPdf pdf = new StatementPdf("Transfer receipt");
        pdf.detail("Reference", entry.getTransferId().toString())
                .detail("Date", StatementPdf.day(at.toLocalDate()) + ", " + TIME.format(at) + " ("
                        + clock.getZone().getId() + ")");
        customerService.nameOf(person).ifPresent(name -> pdf.detail(sent ? "Sent by" : "Received by", name));
        pdf.detail("From account", sent ? own : other)
                .detail("To account", sent ? other : own)
                .summary("Amount", StatementPdf.money(entry.getAmount())
                        + ("INR".equals(account.getCurrency()) ? "" : " " + account.getCurrency()));
        if (entry.getOriginalCurrency() != null) {
            pdf.summary("Sent as", StatementPdf.money(entry.getOriginalAmount()) + " " + entry.getOriginalCurrency())
                    .summary("Rate", "1 " + entry.getOriginalCurrency() + " = " + entry.getExchangeRate().stripTrailingZeros()
                            .toPlainString() + " " + account.getCurrency() + ", the bank's margin included");
        }
        pdf.summary("Status", "Completed")
                .footnote("The money moved at the time shown. If anything here looks wrong, please contact the bank"
                        + " through Help and give the reference.");
        return new File("receipt-" + at.toLocalDate() + "-" + transactionId + ".pdf", pdf.toBytes());
    }

    /**
     * The same month's entries as the PDF, as a CSV to open in a spreadsheet: one line per entry, oldest
     * first, with the date and time in the bank's time zone. Same checks as {@link #forMonth}.
     */
    public File csvForMonth(Long accountId, YearMonth asked) {
        Month statement = month(accountId, asked);
        ZoneId zone = clock.getZone();
        // Rupee accounts as before; another currency is named in the amount columns.
        String currency = statement.account().getCurrency();
        String in = "INR".equals(currency) ? "" : " (" + currency + ")";
        StatementCsv csv = new StatementCsv("Date", "Time", "Description", "Money out" + in, "Money in" + in, "Balance" + in);
        for (AccountTransaction entry : statement.entries()) {
            boolean isOut = MONEY_OUT.contains(entry.getType());
            var at = entry.getCreatedAt().atZone(zone);
            csv.row(at.toLocalDate().toString(), TIME.format(at), describe(entry),
                    isOut ? entry.getAmount() : null, isOut ? null : entry.getAmount(), entry.getBalanceAfter());
        }
        return new File("transactions-" + statement.account().getAccountNumber() + "-" + statement.month() + ".csv",
                csv.toBytes());
    }

    /** A month asked for, checked, with the balance before it and its entries. */
    private record Month(Account account, YearMonth month, boolean soFar, BigDecimal opening,
            List<AccountTransaction> entries) {
    }

    /**
     * No month means this one. A month before the account was opened or still to come is a 400.
     */
    private Month month(Long accountId, YearMonth asked) {
        Account account = accounts.findById(accountId)
                .orElseThrow(() -> new ResourceNotFoundException("Account " + accountId + " not found."));
        ZoneId zone = clock.getZone();
        YearMonth now = YearMonth.now(clock);
        YearMonth month = asked == null ? now : asked;
        YearMonth opened = YearMonth.from(account.getCreatedAt().atZone(zone));
        if (month.isAfter(now)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "There is no statement for a month still to come.");
        }
        if (month.isBefore(opened)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "The account was opened in " + MONTH.format(opened) + ".");
        }
        Instant from = month.atDay(1).atStartOfDay(zone).toInstant();
        Instant until = month.plusMonths(1).atDay(1).atStartOfDay(zone).toInstant();
        BigDecimal opening = ledger.findFirstByAccountIdAndCreatedAtLessThanOrderByIdDesc(accountId, from)
                .map(AccountTransaction::getBalanceAfter).orElse(BigDecimal.ZERO.setScale(2));
        List<AccountTransaction> entries =
                ledger.findByAccountIdAndCreatedAtGreaterThanEqualAndCreatedAtLessThanOrderById(accountId, from, until);
        return new Month(account, month, month.equals(now), opening, entries);
    }

    /** One calendar month's money in and out, and the balance at its end (or now, for this month). */
    public record MonthSummary(String month, BigDecimal moneyIn, BigDecimal moneyOut, BigDecimal endBalance) {
    }

    /** Most months a summary can cover. */
    public static final int MAX_SUMMARY_MONTHS = 24;

    /**
     * Money in and out for each of the last few months, oldest first, ending with this one. Months before
     * the account was opened are left out. Who may see the account is checked by the caller.
     */
    public List<MonthSummary> summary(Long accountId, int months) {
        if (months < 1 || months > MAX_SUMMARY_MONTHS) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Ask for between 1 and " + MAX_SUMMARY_MONTHS + " months.");
        }
        Account account = accounts.findById(accountId)
                .orElseThrow(() -> new ResourceNotFoundException("Account " + accountId + " not found."));
        ZoneId zone = clock.getZone();
        YearMonth now = YearMonth.now(clock);
        YearMonth opened = YearMonth.from(account.getCreatedAt().atZone(zone));
        YearMonth first = now.minusMonths(months - 1L);
        if (first.isBefore(opened)) {
            first = opened;
        }
        Instant from = first.atDay(1).atStartOfDay(zone).toInstant();
        BigDecimal balance = ledger.findFirstByAccountIdAndCreatedAtLessThanOrderByIdDesc(accountId, from)
                .map(AccountTransaction::getBalanceAfter).orElse(BigDecimal.ZERO.setScale(2));
        List<AccountTransaction> entries = ledger.findByAccountIdAndCreatedAtGreaterThanEqualAndCreatedAtLessThanOrderById(
                accountId, from, now.plusMonths(1).atDay(1).atStartOfDay(zone).toInstant());

        List<MonthSummary> result = new ArrayList<>();
        int next = 0;
        for (YearMonth month = first; !month.isAfter(now); month = month.plusMonths(1)) {
            Instant end = month.plusMonths(1).atDay(1).atStartOfDay(zone).toInstant();
            BigDecimal in = BigDecimal.ZERO.setScale(2);
            BigDecimal out = BigDecimal.ZERO.setScale(2);
            while (next < entries.size() && entries.get(next).getCreatedAt().isBefore(end)) {
                AccountTransaction entry = entries.get(next++);
                if (MONEY_OUT.contains(entry.getType())) {
                    out = out.add(entry.getAmount());
                } else {
                    in = in.add(entry.getAmount());
                }
                balance = entry.getBalanceAfter();
            }
            result.add(new MonthSummary(month.toString(), in, out, balance));
        }
        return result;
    }

    private static String describe(AccountTransaction entry) {
        return switch (entry.getType()) {
            case DEPOSIT -> "Deposit";
            case WITHDRAWAL -> "Withdrawal";
            case TRANSFER_OUT -> "Transfer to " + entry.getCounterpartyAccountNumber();
            case TRANSFER_IN -> "Transfer from " + entry.getCounterpartyAccountNumber() + (entry.getOriginalCurrency() == null
                    ? "" : " (sent as " + entry.getOriginalAmount().toPlainString() + " " + entry.getOriginalCurrency() + ")");
            case LOAN_PAYOUT -> "Loan paid out";
            case LOAN_REPAYMENT -> "Loan repayment";
            case CARD_PAYMENT -> "Credit card payment";
            case INTEREST -> "Interest";
            case ROUND_UP_OUT -> "Round-up to savings " + entry.getCounterpartyAccountNumber();
            case ROUND_UP_IN -> "Round-up from " + entry.getCounterpartyAccountNumber();
            case OVERDRAFT_INTEREST -> "Overdraft interest";
            case CASHBACK -> "Card cashback";
            case FIXED_DEPOSIT_OUT -> "Fixed deposit opened";
            case FIXED_DEPOSIT_IN -> "Fixed deposit paid out";
            case RECURRING_DEPOSIT_OUT -> "Recurring deposit payment";
            case RECURRING_DEPOSIT_IN -> "Recurring deposit paid out";
            case SWEEP_OUT -> "Auto-sweep to savings " + entry.getCounterpartyAccountNumber();
            case SWEEP_IN -> "Auto-sweep from " + entry.getCounterpartyAccountNumber();
            case BILL_PAYMENT -> "Bill payment to " + entry.getBillerName();
            case REFUND -> "Refund of a disputed payment";
        };
    }

    private static String typeName(AccountType type) {
        return switch (type) {
            case CHECKING -> "checking account";
            case SAVINGS -> "savings account";
        };
    }
}
