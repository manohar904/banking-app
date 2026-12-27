package com.bank.account.nominee;

import com.bank.account.Account;
import com.bank.account.AccountRepository;
import com.bank.common.ResourceNotFoundException;
import com.bank.common.events.DomainEvents;
import com.bank.common.security.Callers;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * The people an account's owner names to receive its money if they die. Only the owner names them; the owner and
 * staff see them, joint holders don't. A record for the bank to act on: nothing is paid out by itself.
 */
@Service
@Transactional
@RequiredArgsConstructor
public class Nominees {

    static final int MAX = 4;

    public enum Relationship { SPOUSE, CHILD, PARENT, SIBLING, FRIEND, OTHER }

    public record Nominee(@NotBlank @Size(max = 100) String name, @NotNull Relationship relationship,
            @NotNull @Min(1) @Max(100) Integer sharePercent) {
    }

    /** All of the account's nominees; none removes them. */
    public record SetNominees(@NotNull @Size(max = MAX) List<@Valid @NotNull Nominee> nominees) {
    }

    private final JdbcTemplate jdbc;
    private final AccountRepository accounts;
    private final DomainEvents events;

    @Transactional(readOnly = true)
    public List<Nominee> of(Authentication caller, Long accountId) {
        account(caller, accountId);
        return jdbc.query("select name, relationship, share_percent from account_nominees where account_id = ? order by id",
                (row, number) -> new Nominee(row.getString(1), Relationship.valueOf(row.getString(2)), row.getInt(3)),
                accountId);
    }

    public List<Nominee> set(Authentication caller, Long accountId, List<Nominee> nominees) {
        Account account = account(caller, accountId);
        if (!nominees.isEmpty() && nominees.stream().mapToInt(Nominee::sharePercent).sum() != 100) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "The shares must add up to 100%.");
        }
        // Locked, so two changes at the same moment can't leave a mix of both.
        jdbc.queryForList("select id from accounts where id = ? for update", Long.class, accountId);
        int before = jdbc.update("delete from account_nominees where account_id = ?", accountId);
        if (before == 0 && nominees.isEmpty()) {
            return nominees;
        }
        Timestamp now = Timestamp.from(Instant.now());
        for (Nominee nominee : nominees) {
            jdbc.update("insert into account_nominees (account_id, name, relationship, share_percent, set_at) "
                    + "values (?, ?, ?, ?, ?)", accountId, nominee.name().strip(), nominee.relationship().name(),
                    nominee.sharePercent(), now);
        }
        // How many, not who: names stay out of events, like other free text.
        String number = account.getAccountNumber();
        events.record("NOMINEES_CHANGED", accountId, Map.of("customerId", account.getCustomerId(),
                "nominees", nominees.size(), "accountEnding", number.substring(number.length() - 4)));
        return of(caller, accountId);
    }

    /** An account that isn't the customer's own is a 404, also for its joint holders. */
    private Account account(Authentication caller, Long id) {
        return accounts.findById(id)
                .filter(found -> Callers.canViewCustomer(caller, found.getCustomerId()))
                .orElseThrow(() -> new ResourceNotFoundException("Account " + id + " not found."));
    }
}
