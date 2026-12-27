package com.bank.customer;

import com.bank.common.ResourceNotFoundException;
import com.bank.common.events.DomainEvents;
import com.bank.customer.dto.CustomerResponse;
import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;
import java.sql.Date;
import java.time.Clock;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.MailException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

/**
 * Emails last month's PDF statements to the customers who asked for them. Runs every hour, a batch at a time, so a
 * month missed while something was down goes out once it is back. statement_emails remembers who has had which month.
 */
@Slf4j
@Service
public class StatementEmails {

    private static final int BATCH = 100;
    /** An hour apart, so about a day. */
    static final int MAX_ATTEMPTS = 24;
    /** In a row: then mail is probably down, so the rest wait for the next run. */
    private static final int GIVE_UP_AFTER = 3;
    private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("MMMM yyyy", Locale.ENGLISH);

    private enum Result { SENT, NOTHING_TO_SEND, FAILED }

    private record Due(Long customerId, String email, String firstName) {
    }

    private final JdbcTemplate jdbc;
    private final CustomerRepository customers;
    private final AccountServiceClient accountService;
    private final JavaMailSender mail;
    private final DomainEvents events;
    private final TransactionTemplate transactions;
    private final String from;
    private final Clock clock;

    StatementEmails(JdbcTemplate jdbc, CustomerRepository customers, AccountServiceClient accountService,
            JavaMailSender mail, DomainEvents events, PlatformTransactionManager transactionManager,
            @Value("${bank.transaction-emails.from}") String from,
            @Value("${bank.statement-emails.time-zone}") ZoneId timeZone) {
        this.jdbc = jdbc;
        this.customers = customers;
        this.accountService = accountService;
        this.mail = mail;
        this.events = events;
        this.transactions = new TransactionTemplate(transactionManager);
        this.from = from;
        this.clock = Clock.system(timeZone);
    }

    /** Turned on, the first statements are the ones for the month still going. */
    public CustomerResponse set(Long customerId, boolean enabled) {
        if (enabled && from.isBlank()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Email is not set up for this bank, so statements cannot be sent.");
        }
        return transactions.execute(status -> {
            Customer customer = customers.findById(customerId)
                    .orElseThrow(() -> new ResourceNotFoundException("Customer " + customerId + " not found."));
            if (enabled != customer.isStatementEmailsEnabled()) {
                customer.setStatementEmailsFrom(enabled ? YearMonth.now(clock).atDay(1) : null);
                events.record("STATEMENT_EMAILS_CHANGED", customerId, Map.of("enabled", enabled));
            }
            return CustomerResponse.from(customers.saveAndFlush(customer));
        });
    }

    /** Returns how many customers were sent theirs. */
    @Scheduled(cron = "${bank.statement-emails.cron}", zone = "${bank.statement-emails.time-zone}")
    public int sendDue() {
        if (from.isBlank()) {
            return 0;
        }
        YearMonth month = YearMonth.now(clock).minusMonths(1);
        int sent = 0;
        int failedInARow = 0;
        for (Due due : due(month)) {
            List<AccountServiceClient.Statement> statements;
            try {
                // Before the transaction, so no database connection waits for the PDFs.
                statements = accountService.statements(due.customerId(), month);
            } catch (RestClientException e) {
                log.warn("Could not get customer {}'s statements for {}: {}", due.customerId(), month,
                        e.getClass().getSimpleName());
                if (++failedInARow == GIVE_UP_AFTER) {
                    break;
                }
                continue;
            }
            Result result = transactions.execute(status -> send(due, month, statements));
            if (result == Result.SENT) {
                sent++;
            }
            failedInARow = result == Result.FAILED ? failedInARow + 1 : 0;
            if (failedInARow == GIVE_UP_AFTER) {
                break;
            }
        }
        if (sent > 0) {
            log.info("Statements for {} emailed to {} customers", month, sent);
        }
        return sent;
    }

    private List<Due> due(YearMonth month) {
        return jdbc.query("""
                select c.id, c.email, c.first_name from customers c
                where c.statement_emails_from <= ?
                  and not exists (select 1 from statement_emails s where s.customer_id = c.id and s.month = ?
                                  and (s.sent_at is not null or s.attempts >= ?))
                order by c.id limit ?
                """, (row, number) -> new Due(row.getLong(1), row.getString(2), row.getString(3)),
                Date.valueOf(month.atDay(1)), Date.valueOf(month.atDay(1)), MAX_ATTEMPTS, BATCH);
    }

    private Result send(Due due, YearMonth month, List<AccountServiceClient.Statement> statements) {
        Date first = Date.valueOf(month.atDay(1));
        jdbc.update("insert into statement_emails (customer_id, month) values (?, ?) on conflict do nothing",
                due.customerId(), first);
        // Skip locked: a second copy of the service is sending this one now.
        if (jdbc.queryForList("select customer_id from statement_emails where customer_id = ? and month = ? "
                + "and sent_at is null for update skip locked", Long.class, due.customerId(), first).isEmpty()) {
            return Result.NOTHING_TO_SEND;
        }
        if (!statements.isEmpty()) {
            try {
                mail.send(message(due, month, statements));
            } catch (MailException | MessagingException e) {
                log.warn("Customer {}'s statements for {} could not be emailed: {}", due.customerId(), month,
                        e.getClass().getSimpleName());
                jdbc.update("update statement_emails set attempts = attempts + 1 where customer_id = ? and month = ?",
                        due.customerId(), first);
                return Result.FAILED;
            }
            events.record("STATEMENTS_EMAILED", due.customerId(), Map.of("month", month.toString(),
                    "statements", statements.size()));
        }
        jdbc.update("update statement_emails set sent_at = now() where customer_id = ? and month = ?",
                due.customerId(), first);
        return statements.isEmpty() ? Result.NOTHING_TO_SEND : Result.SENT;
    }

    private MimeMessage message(Due due, YearMonth month, List<AccountServiceClient.Statement> statements)
            throws MessagingException {
        MimeMessage message = mail.createMimeMessage();
        MimeMessageHelper helper = new MimeMessageHelper(message, true, "UTF-8");
        helper.setFrom(from);
        helper.setTo(due.email());
        helper.setSubject("Your statements for " + MONTH.format(month));
        helper.setText("""
                Hello %s,

                %s attached.

                You asked for these every month. You can turn them off on your page in the app.
                If you don't recognise this, please contact the bank straight away.
                """.formatted(due.firstName(), statements.size() == 1
                        ? "Your account statement for " + MONTH.format(month) + " is"
                        : "The statements of your " + statements.size() + " accounts for " + MONTH.format(month) + " are"));
        for (AccountServiceClient.Statement statement : statements) {
            helper.addAttachment(statement.name(), new ByteArrayResource(statement.content()), "application/pdf");
        }
        return message;
    }
}
