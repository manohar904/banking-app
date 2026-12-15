package com.bank.account.savings;

import com.bank.account.Account;
import com.bank.account.AccountRepository;
import com.bank.account.AccountType;
import com.bank.common.ConflictException;
import com.bank.common.ResourceNotFoundException;
import com.bank.common.events.DomainEvents;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Pots on a savings account: named parts of its balance put aside for something. The money never leaves the
 * account, so it earns interest as before; while it is in a pot it can't be withdrawn or sent. The account
 * keeps the total (set_aside), which every withdrawal checks, and the pots say how it is split.
 */
@Service
@Transactional
public class SavingsPots {

    static final int MAX_POTS = 10;

    public record NewPot(@NotBlank @Size(max = 30) String name,
            @DecimalMin("0.01") @Digits(integer = 17, fraction = 2) BigDecimal targetAmount) {
    }

    public record Move(@NotNull @DecimalMin("0.01") @Digits(integer = 17, fraction = 2) BigDecimal amount) {
    }

    /** percent is how far towards its target the pot is (0 to 100), or null when it has none. */
    public record Pot(Long id, String name, BigDecimal amount, BigDecimal targetAmount, Integer percent,
            Instant createdAt) {
    }

    /** The account's pots with its balance split into what is in them and what is free to use. */
    public record Pots(BigDecimal balance, BigDecimal setAside, BigDecimal available, List<Pot> pots) {
    }

    private final JdbcTemplate jdbc;
    private final AccountRepository accounts;
    private final DomainEvents events;
    private final Clock clock = Clock.systemUTC();

    SavingsPots(JdbcTemplate jdbc, AccountRepository accounts, DomainEvents events) {
        this.jdbc = jdbc;
        this.accounts = accounts;
        this.events = events;
    }

    @Transactional(readOnly = true)
    public Pots list(Long accountId) {
        Account account = savingsAccount(accountId);
        List<Pot> pots = jdbc.query("""
                select id, name, amount, target_amount, created_at from savings_pots where account_id = ? order by id
                """, (row, number) -> {
                    BigDecimal amount = row.getBigDecimal(3);
                    BigDecimal target = row.getBigDecimal(4);
                    return new Pot(row.getLong(1), row.getString(2), amount, target, percent(amount, target),
                            row.getTimestamp(5).toInstant());
                }, accountId);
        return new Pots(account.getBalance(), account.getSetAside(), account.available(), pots);
    }

    public Pots create(Long accountId, NewPot request) {
        Account account = savingsAccount(accountId);
        Integer count = jdbc.queryForObject("select count(*) from savings_pots where account_id = ?", Integer.class,
                accountId);
        if (count != null && count >= MAX_POTS) {
            throw new ConflictException("An account can have " + MAX_POTS + " pots. Remove one first.");
        }
        Timestamp now = Timestamp.from(clock.instant());
        Long id;
        try {
            id = jdbc.queryForObject("""
                    insert into savings_pots (account_id, name, target_amount, created_at, updated_at)
                    values (?, ?, ?, ?, ?) returning id
                    """, Long.class, accountId, request.name().strip(), request.targetAmount(), now, now);
        } catch (DuplicateKeyException e) {
            throw new ConflictException("This account already has a pot called \"" + request.name().strip() + "\".");
        }
        // The name stays out of events, like other free text.
        events.record("POT_CREATED", auditId(id), Map.of("customerId", account.getCustomerId(), "accountId", accountId));
        return list(accountId);
    }

    /** Moves money from the account's free balance into the pot. */
    public Pots add(Long accountId, Long potId, BigDecimal amount) {
        Account account = savingsAccount(accountId);
        lockPot(accountId, potId);
        account.putAside(amount);
        accounts.saveAndFlush(account);
        jdbc.update("update savings_pots set amount = amount + ?, updated_at = ? where id = ?", amount,
                Timestamp.from(clock.instant()), potId);
        events.record("POT_MONEY_ADDED", auditId(potId), Map.of("customerId", account.getCustomerId(),
                "accountId", accountId, "amount", amount));
        return list(accountId);
    }

    /** Moves money out of the pot, back into the account's free balance. */
    public Pots take(Long accountId, Long potId, BigDecimal amount) {
        Account account = savingsAccount(accountId);
        BigDecimal inPot = lockPot(accountId, potId);
        if (inPot.compareTo(amount) < 0) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT,
                    "This pot only has " + inPot.toPlainString() + " in it.");
        }
        account.release(amount);
        accounts.saveAndFlush(account);
        jdbc.update("update savings_pots set amount = amount - ?, updated_at = ? where id = ?", amount,
                Timestamp.from(clock.instant()), potId);
        events.record("POT_MONEY_TAKEN", auditId(potId), Map.of("customerId", account.getCustomerId(),
                "accountId", accountId, "amount", amount));
        return list(accountId);
    }

    /** Removes the pot. Whatever was in it is free to use again; nothing leaves the account. */
    public Pots remove(Long accountId, Long potId) {
        Account account = savingsAccount(accountId);
        BigDecimal inPot = lockPot(accountId, potId);
        if (inPot.signum() > 0) {
            account.release(inPot);
            accounts.saveAndFlush(account);
        }
        jdbc.update("delete from savings_pots where id = ?", potId);
        events.record("POT_REMOVED", auditId(potId), Map.of("customerId", account.getCustomerId(),
                "accountId", accountId, "amount", inPot));
        return list(accountId);
    }

    /** The pot's amount, with its row locked so two moves can't both use the same money. */
    private BigDecimal lockPot(Long accountId, Long potId) {
        List<BigDecimal> found = jdbc.queryForList(
                "select amount from savings_pots where id = ? and account_id = ? for update", BigDecimal.class,
                potId, accountId);
        if (found.isEmpty()) {
            throw new ResourceNotFoundException("Pot " + potId + " not found.");
        }
        return found.getFirst();
    }

    private Account savingsAccount(Long accountId) {
        Account account = accounts.findById(accountId)
                .orElseThrow(() -> new ResourceNotFoundException("Account " + accountId + " not found."));
        if (account.getType() != AccountType.SAVINGS) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Only savings accounts have pots.");
        }
        return account;
    }

    static Integer percent(BigDecimal amount, BigDecimal target) {
        if (target == null) {
            return null;
        }
        return amount.multiply(BigDecimal.valueOf(100)).divide(target, 0, RoundingMode.DOWN).min(BigDecimal.valueOf(100))
                .intValue();
    }

    /** Pot and account ids can be the same number, so the audit log names these "pot-<id>". */
    private static String auditId(Long id) {
        return "pot-" + id;
    }
}
