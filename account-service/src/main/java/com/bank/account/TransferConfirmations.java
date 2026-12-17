package com.bank.account;

import com.bank.common.events.DomainEvents;
import com.bank.common.idempotency.IdempotencyFilter;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * A transfer a customer sends of confirm-above or more, to an account that isn't theirs, needs a 6-digit code
 * emailed to them: if someone else signed in as them, they would also need the customer's email. The code is
 * for that one transfer (same account, amount and destination), works once, for {@value #MINUTES} minutes and
 * {@value #MAX_ATTEMPTS} tries. Only a hash is stored, and the code never goes into events or logs. Zero turns
 * this off.
 */
@Service
@Transactional
public class TransferConfirmations {

    static final int MINUTES = 10;
    static final int MAX_ATTEMPTS = 5;
    /** Codes a customer can ask for in an hour, so they can't be used to flood an inbox. */
    static final int PER_HOUR = 6;

    private final JdbcTemplate jdbc;
    private final AccountRepository accounts;
    private final CustomerServiceClient customerService;
    private final DomainEvents events;
    private final BigDecimal confirmAbove;
    private final SecureRandom random = new SecureRandom();
    private final Clock clock = Clock.systemUTC();

    TransferConfirmations(JdbcTemplate jdbc, AccountRepository accounts, CustomerServiceClient customerService,
            DomainEvents events,
            @Value("${bank.transfers.confirm-above}") BigDecimal confirmAbove) {
        this.jdbc = jdbc;
        this.accounts = accounts;
        this.customerService = customerService;
        this.events = events;
        this.confirmAbove = confirmAbove;
    }

    /** True when this transfer needs a code: large enough, and not to one of the customer's own accounts. */
    @Transactional(readOnly = true)
    public boolean needed(Long customerId, String toAccountNumber, BigDecimal amount) {
        if (confirmAbove.signum() <= 0 || amount.compareTo(confirmAbove) < 0) {
            return false;
        }
        return accounts.findByAccountNumber(toAccountNumber)
                .map(to -> !accounts.isHeldBy(to.getId(), customerId))
                .orElse(true);
    }

    /** Makes a code, emails it, and answers with what the customer needs to send the transfer again. */
    public TransferCodeRequiredException start(Long customerId, Long fromAccountId, String toAccountNumber,
            BigDecimal amount) {
        Instant now = clock.instant();
        Integer lastHour = jdbc.queryForObject(
                "select count(*) from transfer_confirmations where customer_id = ? and created_at > ?", Integer.class,
                customerId, Timestamp.from(now.minus(Duration.ofHours(1))));
        if (lastHour != null && lastHour >= PER_HOUR) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                    "Too many codes were asked for in the last hour. Please wait a while and try again.");
        }
        UUID id = UUID.randomUUID();
        String code = String.format(Locale.ROOT, "%06d", random.nextInt(1_000_000));
        jdbc.update("""
                insert into transfer_confirmations (id, customer_id, from_account_id, to_account_number, amount,
                    code_hash, created_at, expires_at)
                values (?, ?, ?, ?, ?, ?, ?, ?)
                """, id, customerId, fromAccountId, toAccountNumber, amount, hash(id, code), Timestamp.from(now),
                Timestamp.from(now.plus(Duration.ofMinutes(MINUTES))));
        String sentTo = customerService.sendTransferCode(customerId, code, amount, toAccountNumber, MINUTES);
        // For the audit log; the code stays out.
        events.record("TRANSFER_CODE_SENT", fromAccountId, Map.of("customerId", customerId, "amount", amount));
        // The answer is a 428, but the code was emailed: it has to be kept, or it could never be used.
        IdempotencyFilter.keepChangesOnFailure();
        return new TransferCodeRequiredException(id, sentTo, MINUTES);
    }

    /**
     * Checks the code for exactly this transfer and uses it up. Called in the transfer's own transaction, so if the
     * transfer then fails the code can be used again. A wrong code counts as a try even then.
     */
    @Transactional(noRollbackFor = WrongTransferCodeException.class)
    public void use(Long customerId, Long fromAccountId, String toAccountNumber, BigDecimal amount, UUID id,
            String code) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                select customer_id, from_account_id, to_account_number, amount, code_hash, attempts, expires_at, used_at
                from transfer_confirmations where id = ? for update
                """, id);
        if (rows.isEmpty()) {
            throw expired();
        }
        Map<String, Object> row = rows.getFirst();
        boolean sameTransfer = customerId.equals(((Number) row.get("customer_id")).longValue())
                && fromAccountId.equals(((Number) row.get("from_account_id")).longValue())
                && toAccountNumber.equals(row.get("to_account_number"))
                && amount.compareTo((BigDecimal) row.get("amount")) == 0;
        if (!sameTransfer || row.get("used_at") != null
                || ((Timestamp) row.get("expires_at")).toInstant().isBefore(clock.instant())) {
            throw expired();
        }
        int attempts = ((Number) row.get("attempts")).intValue();
        if (attempts >= MAX_ATTEMPTS) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT,
                    "That code was entered wrongly too many times. Send the transfer again for a new code.");
        }
        if (!MessageDigest.isEqual(hash(id, code).getBytes(StandardCharsets.US_ASCII),
                ((String) row.get("code_hash")).getBytes(StandardCharsets.US_ASCII))) {
            // The caller's transaction commits on this exception, so the try stays counted.
            jdbc.update("update transfer_confirmations set attempts = attempts + 1 where id = ?", id);
            IdempotencyFilter.keepChangesOnFailure();
            int left = MAX_ATTEMPTS - attempts - 1;
            throw new WrongTransferCodeException(left > 0
                    ? "That code isn't right. You can try " + left + " more " + (left == 1 ? "time." : "times.")
                    : "That code was entered wrongly too many times. Send the transfer again for a new code.");
        }
        jdbc.update("update transfer_confirmations set used_at = ? where id = ?", Timestamp.from(clock.instant()), id);
    }

    private static ResponseStatusException expired() {
        return new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT,
                "That code has expired or was for a different transfer. Send the transfer again for a new code.");
    }

    private static String hash(UUID id, String code) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((id + ":" + code).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
