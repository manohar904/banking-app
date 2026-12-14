package com.bank.customer.notes;

import com.bank.common.ResourceNotFoundException;
import com.bank.common.events.DomainEvents;
import com.bank.common.security.Callers;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Notes staff keep about a customer, so whoever helps them next knows what happened before. Staff only: customers
 * never see them. Pinned notes come first. The text stays out of events and the audit log, which only record that
 * a note was added or removed, and by whom.
 */
@Service
@Transactional
public class CustomerNotes {

    static final int MAX_PER_CUSTOMER = 200;

    public record NewNote(@NotBlank @Size(max = 1000) String text, boolean pinned) {
    }

    public record Note(Long id, Long customerId, Long authorUserId, String text, boolean pinned, Instant createdAt) {
    }

    private final JdbcTemplate jdbc;
    private final DomainEvents events;
    private final Clock clock = Clock.systemUTC();

    CustomerNotes(JdbcTemplate jdbc, DomainEvents events) {
        this.jdbc = jdbc;
        this.events = events;
    }

    @Transactional(readOnly = true)
    public List<Note> list(Long customerId) {
        requireCustomer(customerId);
        return jdbc.query("""
                select id, customer_id, author_user_id, text, pinned, created_at from customer_notes
                where customer_id = ? order by pinned desc, created_at desc, id desc
                """, (row, number) -> new Note(row.getLong(1), row.getLong(2), row.getLong(3), row.getString(4),
                        row.getBoolean(5), row.getTimestamp(6).toInstant()), customerId);
    }

    public List<Note> add(Authentication caller, Long customerId, NewNote note) {
        requireCustomer(customerId);
        Integer count = jdbc.queryForObject("select count(*) from customer_notes where customer_id = ?", Integer.class,
                customerId);
        if (count != null && count >= MAX_PER_CUSTOMER) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "This customer has " + MAX_PER_CUSTOMER + " notes. Remove old ones first.");
        }
        Long id = jdbc.queryForObject("""
                insert into customer_notes (customer_id, author_user_id, text, pinned, created_at)
                values (?, ?, ?, ?, ?) returning id
                """, Long.class, customerId, authorOf(caller), note.text().strip(), note.pinned(),
                Timestamp.from(clock.instant()));
        events.record("CUSTOMER_NOTE_ADDED", "note-" + id, Map.of("customerId", customerId));
        return list(customerId);
    }

    /** Pins a note to the top, or unpins it. */
    public List<Note> pin(Long customerId, Long noteId, boolean pinned) {
        if (jdbc.update("update customer_notes set pinned = ? where id = ? and customer_id = ?", pinned, noteId,
                customerId) == 0) {
            throw new ResourceNotFoundException("Note " + noteId + " not found.");
        }
        return list(customerId);
    }

    public List<Note> remove(Long customerId, Long noteId) {
        if (jdbc.update("delete from customer_notes where id = ? and customer_id = ?", noteId, customerId) == 0) {
            throw new ResourceNotFoundException("Note " + noteId + " not found.");
        }
        events.record("CUSTOMER_NOTE_REMOVED", "note-" + noteId, Map.of("customerId", customerId));
        return list(customerId);
    }

    private void requireCustomer(Long customerId) {
        Integer found = jdbc.queryForObject("select count(*) from customers where id = ?", Integer.class, customerId);
        if (found == null || found == 0) {
            throw new ResourceNotFoundException("Customer " + customerId + " not found.");
        }
    }

    private static Long authorOf(Authentication caller) {
        if (caller instanceof JwtAuthenticationToken token) {
            return Callers.userIdOf(token.getToken());
        }
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only signed-in staff can write notes.");
    }
}
