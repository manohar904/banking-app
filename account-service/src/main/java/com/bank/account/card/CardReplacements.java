package com.bank.account.card;

import java.time.Instant;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** The numbers a card used to have, and why each was replaced. Rows are only ever inserted. */
@Repository
@RequiredArgsConstructor
public class CardReplacements {

    public enum Reason { LOST, STOLEN, DAMAGED }

    /** One old number. */
    record Replacement(String oldLastFour, String newLastFour, Reason reason, Instant replacedAt) {
    }

    private final JdbcTemplate jdbc;

    void record(long cardId, String oldLastFour, String newLastFour, Reason reason, Instant at) {
        jdbc.update("""
                insert into card_replacements (card_id, old_last_four, new_last_four, reason, replaced_at)
                values (?, ?, ?, ?, ?)""", cardId, oldLastFour, newLastFour, reason.name(),
                java.sql.Timestamp.from(at));
    }

    /** Newest first. */
    List<Replacement> of(long cardId) {
        return jdbc.query("""
                select old_last_four, new_last_four, reason, replaced_at from card_replacements
                where card_id = ? order by id desc""",
                (row, n) -> new Replacement(row.getString(1), row.getString(2), Reason.valueOf(row.getString(3)),
                        row.getTimestamp(4).toInstant()), cardId);
    }
}
