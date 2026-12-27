package com.bank.account.dormant;

import com.bank.account.Account;
import com.bank.account.AccountRepository;
import com.bank.common.ConflictException;
import com.bank.common.ResourceNotFoundException;
import com.bank.common.events.DomainEvents;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Accounts with no money in or out for a long time are marked dormant, and Account refuses to let money leave them
 * until staff reactivate them. What the bank does by itself (interest and cashback) is not use. An account that
 * pays for something still running, such as a loan or a scheduled payment, is never marked.
 */
@Service
@Transactional
public class DormantAccounts {

    /** Takes the time before which nothing may have happened, twice. */
    private static final String UNUSED = """
            a.dormant_since is null
            and greatest(a.created_at, a.reactivated_at) < ?
            and not exists (select 1 from account_transactions t where t.account_id = a.id and t.created_at >= ?
                            and t.type not in ('INTEREST', 'OVERDRAFT_INTEREST', 'CASHBACK'))
            and not exists (select 1 from loans l where l.account_id = a.id and l.status in ('REQUESTED', 'ACTIVE'))
            and not exists (select 1 from scheduled_payments s where s.from_account_id = a.id and s.status = 'ACTIVE')
            and not exists (select 1 from fixed_deposits f where f.account_id = a.id and f.status = 'ACTIVE')
            and not exists (select 1 from recurring_deposits r where r.account_id = a.id and r.status = 'ACTIVE')
            and not exists (select 1 from children c where c.pocket_money_from_account_id = a.id)
            """;

    private record Unused(Long id, Long version, Long customerId, String number) {
    }

    private final JdbcTemplate jdbc;
    private final AccountRepository accounts;
    private final DomainEvents events;
    private final Clock clock;
    private final int months;

    DormantAccounts(JdbcTemplate jdbc, AccountRepository accounts, DomainEvents events,
            @Value("${bank.transfers.time-zone}") ZoneId timeZone, @Value("${bank.dormant-accounts.after-months}") int months) {
        if (months < 1) {
            throw new IllegalArgumentException("bank.dormant-accounts.after-months must be at least 1.");
        }
        this.jdbc = jdbc;
        this.accounts = accounts;
        this.events = events;
        this.clock = Clock.system(timeZone);
        this.months = months;
    }

    @Transactional(readOnly = true)
    public List<Long> dueIds() {
        Timestamp cutoff = cutoff();
        return jdbc.queryForList("select a.id from accounts a where " + UNUSED + " order by a.id", Long.class, cutoff, cutoff);
    }

    /** Marks the account, unless it has been used after all. Returns whether it was marked now. */
    public boolean markIfUnused(Long id) {
        Timestamp cutoff = cutoff();
        List<Unused> found = jdbc.query("select a.id, a.version, a.customer_id, a.account_number from accounts a "
                + "where a.id = ? and " + UNUSED, (row, number) -> new Unused(row.getLong(1), row.getLong(2),
                row.getLong(3), row.getString(4)), id, cutoff, cutoff);
        if (found.isEmpty()) {
            return false;
        }
        Unused account = found.getFirst();
        // The version, as every change to an account checks: money moving at this moment wins.
        if (jdbc.update("update accounts set dormant_since = ?, version = version + 1, updated_at = now() "
                + "where id = ? and version = ?", Timestamp.from(clock.instant()), id, account.version()) == 0) {
            return false;
        }
        events.record("ACCOUNT_DORMANT", id, Map.of("customerId", account.customerId(),
                "accountEnding", ending(account.number()), "months", months));
        return true;
    }

    /** Staff let the account be used again, having made sure it is the customer who asks. */
    public void reactivate(Long id) {
        Account account = accounts.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Account " + id + " not found."));
        if (account.getDormantSince() == null) {
            throw new ConflictException("This account is not dormant.");
        }
        account.reactivate(clock.instant());
        Account saved = accounts.saveAndFlush(account);
        events.record("ACCOUNT_REACTIVATED", id, Map.of("customerId", saved.getCustomerId(),
                "accountEnding", ending(saved.getAccountNumber())));
    }

    private Timestamp cutoff() {
        Instant cutoff = ZonedDateTime.now(clock).minusMonths(months).toInstant();
        return Timestamp.from(cutoff);
    }

    private static String ending(String number) {
        return number.substring(number.length() - 4);
    }
}
