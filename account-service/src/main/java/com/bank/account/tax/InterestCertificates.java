package com.bank.account.tax;

import com.bank.account.AccountStatements;
import com.bank.account.CustomerServiceClient;
import com.bank.account.statement.StatementPdf;
import com.bank.account.statement.StatementPdf.Column;
import java.math.BigDecimal;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Interest certificate: the interest a customer earned in one Indian financial year (1 April to 31 March), for their
 * income tax return. Savings interest counts when it was paid into the account; a fixed or recurring deposit's interest
 * when the deposit was paid out. Accounts the customer owns, each in its own currency, with the total in rupees (each payment
 * at its value in rupees when it was made). The bank deducts no tax at source, and the certificate says so.
 */
@Service
@Transactional(readOnly = true)
public class InterestCertificates {

    /** The first financial year there can be a certificate for. */
    private static final int FIRST_YEAR = 2000;

    private final JdbcTemplate jdbc;
    private final CustomerServiceClient customerService;
    private final Clock clock;

    InterestCertificates(JdbcTemplate jdbc, CustomerServiceClient customerService,
            @Value("${bank.transfers.time-zone}") ZoneId timeZone) {
        this.jdbc = jdbc;
        this.customerService = customerService;
        this.clock = Clock.system(timeZone);
    }

    /** The financial year today is in, named by the year it starts: 2026 for April 2026 to March 2027. */
    public int currentYear() {
        LocalDate today = LocalDate.now(clock);
        return today.getMonthValue() >= 4 ? today.getYear() : today.getYear() - 1;
    }

    /** year: the one the financial year starts in, so 2025 is 1 April 2025 to 31 March 2026. */
    public AccountStatements.File forYear(Long customerId, int year) {
        if (year > currentYear()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "That financial year is still to come.");
        }
        if (year < FIRST_YEAR) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Ask for " + FIRST_YEAR + " or later.");
        }
        LocalDate first = LocalDate.of(year, 4, 1);
        LocalDate last = LocalDate.of(year + 1, 3, 31);
        boolean soFar = year == currentYear();
        Timestamp from = Timestamp.from(first.atStartOfDay(clock.getZone()).toInstant());
        Timestamp until = Timestamp.from(last.plusDays(1).atStartOfDay(clock.getZone()).toInstant());
        List<Map<String, Object>> accounts = jdbc.queryForList("""
                select a.account_number, a.type, a.currency,
                       coalesce((select sum(t.amount) from account_transactions t where t.account_id = a.id
                                 and t.type = 'INTEREST' and t.created_at >= ? and t.created_at < ?), 0) as interest,
                       coalesce((select sum(t.amount_inr) from account_transactions t where t.account_id = a.id
                                 and t.type = 'INTEREST' and t.created_at >= ? and t.created_at < ?), 0) as interest_inr,
                       coalesce((select sum(d.interest_paid) from fixed_deposits d where d.account_id = a.id
                                 and d.closed_on between ? and ?), 0)
                       + coalesce((select sum(d.interest_paid) from recurring_deposits d where d.account_id = a.id
                                   and d.closed_on between ? and ?), 0) as deposits
                from accounts a where a.customer_id = ? and a.created_at < ?
                order by a.id""", from, until, from, until, Date.valueOf(first), Date.valueOf(last),
                Date.valueOf(first), Date.valueOf(last), customerId, until);

        String label = year + "-" + String.format("%02d", (year + 1) % 100);
        StatementPdf pdf = new StatementPdf("Interest certificate " + label);
        customerService.nameOf(customerId).ifPresent(name -> pdf.detail("Name", name));
        pdf.detail("Customer number", String.valueOf(customerId))
                .detail("Financial year", StatementPdf.day(first) + " to " + StatementPdf.day(last)
                        + (soFar ? " (so far)" : ""))
                .detail("Made on", StatementPdf.day(LocalDate.now(clock)))
                .table("Interest by account", "You had no accounts with the bank in this financial year.",
                        new Column("Account", 1.6f, false), new Column("Savings interest", 1.3f, true),
                        new Column("Deposit interest", 1.4f, true), new Column("Total", 1.2f, true));
        BigDecimal totalInr = BigDecimal.ZERO.setScale(2);
        for (Map<String, Object> account : accounts) {
            // A deposit's interest is also an INTEREST entry in the account; what is left is savings interest.
            BigDecimal interest = (BigDecimal) account.get("interest");
            BigDecimal deposits = (BigDecimal) account.get("deposits");
            BigDecimal savings = interest.subtract(deposits);
            String currency = (String) account.get("currency");
            String in = "INR".equals(currency) ? "" : " " + currency;
            pdf.row(account.get("account_number") + " (" + account.get("type").toString().toLowerCase() + ")",
                    StatementPdf.money(savings) + in, StatementPdf.money(deposits) + in,
                    StatementPdf.money(interest) + in);
            totalInr = totalInr.add((BigDecimal) account.get("interest_inr"));
        }
        pdf.summary("Total interest earned", StatementPdf.money(totalInr) + " INR")
                .summary("Tax deducted at source", "None")
                .footnote("Interest is counted on the day it was paid: savings interest when it was paid into the"
                        + " account, a fixed or recurring deposit's when the deposit was paid out. Amounts in another currency are"
                        + " in that currency, and counted in the total at their value in rupees when they were paid."
                        + " The bank did not deduct any tax from this interest. Keep this certificate for your"
                        + " income tax return; if anything looks wrong, contact the bank through Help.");
        return new AccountStatements.File("interest-certificate-" + label + ".pdf", pdf.toBytes());
    }
}
