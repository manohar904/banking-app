package com.bank.customer;

import java.time.Instant;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * The bell in the app: tells customers what happened to their money, the same things transaction
 * emails say. Unlike emails they need no mail server and can't be turned off, and they are kept for
 * 90 days so the customer can look back.
 */
@Slf4j
@Component
public class Notifications {

    /** How many the bell shows. Older ones are still in the account history. */
    static final int SHOWN = 30;

    record Notification(long id, String type, String title, String detail, Instant createdAt, boolean read) {
    }

    record Inbox(int unread, List<Notification> latest) {
    }

    private final JdbcTemplate jdbc;

    Notifications(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Called for every event on the topic. Most are not about a customer's money and are ignored. */
    public void handle(String payload) {
        JsonNode event = TransactionMessages.parse(payload);
        if (event == null) {
            log.warn("Ignoring an event that could not be read.");
            return;
        }
        TransactionMessages.Message message = TransactionMessages.of(event);
        if (message == null) {
            return;
        }
        // Only for a customer who still exists: an event can arrive just after they were deleted.
        jdbc.update("""
                insert into notifications (event_id, customer_id, type, title, detail)
                select ?, id, ?, ?, ? from customers where id = ?
                on conflict (event_id) do nothing
                """, message.eventId(), message.type(), message.title(), message.detail().strip(),
                message.customerId());
    }

    Inbox inbox(long customerId) {
        Integer unread = jdbc.queryForObject(
                "select count(*) from notifications where customer_id = ? and read_at is null", Integer.class, customerId);
        List<Notification> latest = jdbc.query("""
                select id, type, title, detail, created_at, read_at is not null from notifications
                where customer_id = ? order by id desc limit ?
                """, (row, number) -> new Notification(row.getLong(1), row.getString(2), row.getString(3),
                        row.getString(4), row.getTimestamp(5).toInstant(), row.getBoolean(6)), customerId, SHOWN);
        return new Inbox(unread == null ? 0 : unread, latest);
    }

    /** Marks everything up to and including this id as read, so one that arrives meanwhile stays new. */
    void markRead(long customerId, long upToId) {
        jdbc.update("update notifications set read_at = now() where customer_id = ? and id <= ? and read_at is null",
                customerId, upToId);
    }

    @Scheduled(cron = "0 30 3 * * *")
    public void removeOld() {
        int removed = jdbc.update("delete from notifications where created_at < now() - interval '90 days'");
        if (removed > 0) {
            log.info("Removed {} notifications older than 90 days", removed);
        }
    }
}
