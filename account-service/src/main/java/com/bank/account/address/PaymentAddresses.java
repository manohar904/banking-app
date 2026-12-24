package com.bank.account.address;

import com.bank.account.Account;
import com.bank.account.AccountRepository;
import com.bank.account.CustomerServiceClient;
import com.bank.common.ConflictException;
import com.bank.common.ResourceNotFoundException;
import com.bank.common.events.DomainEvents;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Pay by name: each customer may pick one short name, shown as name@bank, that pays into the account they choose.
 * Anyone signed in can look a name up to pay it: they get the account number to send to and a short form of the
 * owner's name (first name and last initial) to check they have the right person, nothing more.
 */
@Service
@Transactional
@RequiredArgsConstructor
public class PaymentAddresses {

    public static final String SUFFIX = "@bank";
    private static final Pattern HANDLE = Pattern.compile("[a-z][a-z0-9.]{2,19}");
    /** Names that could be mistaken for the bank itself. */
    private static final Set<String> RESERVED = Set.of("bank", "admin", "staff", "support", "help", "security",
            "fraud", "service", "info", "official", "manager", "team", "noreply", "no.reply");

    /** A customer's own name, for their page. All null when they have none. */
    public record Own(String handle, String address, Long accountId, String accountNumber) {
        static final Own NONE = new Own(null, null, null, null);
    }

    /** What someone paying the name sees. */
    public record Found(String address, String name, String accountNumber, String currency) {
    }

    private final JdbcTemplate jdbc;
    private final AccountRepository accounts;
    private final CustomerServiceClient customerService;
    private final DomainEvents events;
    private final Clock clock = Clock.systemUTC();

    @Transactional(readOnly = true)
    public Own own(Long customerId) {
        List<Own> found = jdbc.query("""
                select p.handle, p.account_id, a.account_number from payment_addresses p join accounts a on a.id = p.account_id
                where p.customer_id = ?""", (row, n) -> new Own(row.getString(1), row.getString(1) + SUFFIX,
                row.getLong(2), row.getString(3)), customerId);
        return found.isEmpty() ? Own.NONE : found.get(0);
    }

    /** Picks or changes the customer's name, and the account it pays into (one of their own). */
    public Own set(Long customerId, String wanted, Long accountId) {
        String handle = normalized(wanted);
        if (!HANDLE.matcher(handle).matches() || handle.contains("..") || handle.endsWith(".")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Use 3 to 20 letters, digits and dots, starting"
                    + " with a letter, for example ramu.k");
        }
        if (RESERVED.contains(handle)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, handle + SUFFIX + " is kept for the bank.");
        }
        if (!accounts.existsByIdAndCustomerId(accountId, customerId)) {
            throw new ResourceNotFoundException("Account " + accountId + " not found.");
        }
        Timestamp now = Timestamp.from(clock.instant());
        try {
            int changed = jdbc.update("update payment_addresses set handle = ?, account_id = ?, updated_at = ? "
                    + "where customer_id = ?", handle, accountId, now, customerId);
            if (changed == 0) {
                jdbc.update("""
                        insert into payment_addresses (handle, customer_id, account_id, created_at, updated_at)
                        values (?, ?, ?, ?, ?)""", handle, customerId, accountId, now, now);
            }
        } catch (DuplicateKeyException e) {
            throw new ConflictException(handle + SUFFIX + " is taken. Try another.");
        }
        events.record("PAYMENT_ADDRESS_SET", customerId, Map.of("customerId", customerId, "address", handle + SUFFIX));
        return own(customerId);
    }

    /** By the customer, or by staff (for example for a misleading name). */
    public void remove(Long customerId) {
        if (jdbc.update("delete from payment_addresses where customer_id = ?", customerId) > 0) {
            events.record("PAYMENT_ADDRESS_REMOVED", customerId, Map.of("customerId", customerId));
        }
    }

    /** name@bank, or just name, in any case. Unknown names are a 404. */
    @Transactional(readOnly = true)
    public Found lookUp(String address) {
        String handle = normalized(address);
        if (handle.endsWith(SUFFIX)) {
            handle = handle.substring(0, handle.length() - SUFFIX.length());
        }
        List<Long[]> found = jdbc.query("select customer_id, account_id from payment_addresses where handle = ?",
                (row, n) -> new Long[] {row.getLong(1), row.getLong(2)}, handle);
        if (found.isEmpty()) {
            throw new ResourceNotFoundException("Nobody has the name " + handle + SUFFIX + ".");
        }
        Account account = accounts.findById(found.get(0)[1])
                .orElseThrow(() -> new ResourceNotFoundException("Nobody has the name " + address + "."));
        return new Found(handle + SUFFIX, shortName(customerService.nameOf(found.get(0)[0]).orElse(null)),
                account.getAccountNumber(), account.getCurrency());
    }

    /** "Ramu Kumar" becomes "Ramu K.": enough to check, without handing out a full name. */
    static String shortName(String full) {
        if (full == null || full.isBlank()) {
            return "a customer of the bank";
        }
        String[] parts = full.strip().split("\\s+");
        return parts.length == 1 ? parts[0] : parts[0] + " " + parts[parts.length - 1].charAt(0) + ".";
    }

    private static String normalized(String text) {
        return text == null ? "" : text.strip().toLowerCase(Locale.ROOT);
    }
}
