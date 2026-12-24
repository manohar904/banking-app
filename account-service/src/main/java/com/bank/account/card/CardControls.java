package com.bank.account.card;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * A card's spending controls: online, international and contactless use on or off, and a monthly cap. A card that
 * never had any allows everything. Checked before each purchase; see CardService.purchase.
 */
@Component
public class CardControls {

    /** How a purchase was made. In store means chip and PIN, or a swipe. */
    public enum Channel { IN_STORE, CONTACTLESS, ONLINE }

    /** monthlyCap is null when there is none. monthSpent is what was bought this calendar month so far. */
    public record Controls(boolean online, boolean international, boolean contactless, BigDecimal monthlyCap,
            BigDecimal monthSpent) {
    }

    private static final Controls ALL_ALLOWED = new Controls(true, true, true, null, null);

    private final JdbcTemplate jdbc;
    private final Clock clock;

    CardControls(JdbcTemplate jdbc, @Value("${bank.transfers.time-zone}") ZoneId timeZone) {
        this.jdbc = jdbc;
        this.clock = Clock.system(timeZone);
    }

    public Controls of(Long cardId) {
        List<Controls> found = jdbc.query("""
                select online_allowed, international_allowed, contactless_allowed, monthly_cap
                from card_controls where card_id = ?""", (row, n) -> new Controls(row.getBoolean(1), row.getBoolean(2),
                row.getBoolean(3), row.getBigDecimal(4), null), cardId);
        Controls controls = found.isEmpty() ? ALL_ALLOWED : found.get(0);
        return new Controls(controls.online(), controls.international(), controls.contactless(), controls.monthlyCap(),
                spentThisMonth(cardId));
    }

    void set(Long cardId, boolean online, boolean international, boolean contactless, BigDecimal monthlyCap) {
        jdbc.update("""
                insert into card_controls (card_id, online_allowed, international_allowed, contactless_allowed, monthly_cap,
                                           updated_at)
                values (?, ?, ?, ?, ?, ?)
                on conflict (card_id) do update set online_allowed = excluded.online_allowed,
                    international_allowed = excluded.international_allowed,
                    contactless_allowed = excluded.contactless_allowed, monthly_cap = excluded.monthly_cap,
                    updated_at = excluded.updated_at""",
                cardId, online, international, contactless, monthlyCap, Timestamp.from(clock.instant()));
    }

    /** Why the card's controls stop this purchase, in words for the customer; empty when they allow it. */
    Optional<String> refusal(Long cardId, BigDecimal amount, Channel channel, boolean international) {
        Controls controls = of(cardId);
        if (channel == Channel.ONLINE && !controls.online()) {
            return Optional.of("Online purchases are turned off for this card.");
        }
        if (channel == Channel.CONTACTLESS && !controls.contactless()) {
            return Optional.of("Contactless payments are turned off for this card.");
        }
        if (international && !controls.international()) {
            return Optional.of("Purchases abroad are turned off for this card.");
        }
        if (controls.monthlyCap() != null && controls.monthSpent().add(amount).compareTo(controls.monthlyCap()) > 0) {
            return Optional.of("This would go over the card's monthly cap of " + controls.monthlyCap().toPlainString()
                    + "; " + controls.monthlyCap().subtract(controls.monthSpent()).max(BigDecimal.ZERO).toPlainString()
                    + " is left this month.");
        }
        return Optional.empty();
    }

    private BigDecimal spentThisMonth(Long cardId) {
        Instant start = YearMonth.now(clock).atDay(1).atStartOfDay(clock.getZone()).toInstant();
        return jdbc.queryForObject("""
                select coalesce(sum(amount), 0) from card_transactions
                where card_id = ? and type = 'PURCHASE' and created_at >= ?""", BigDecimal.class, cardId,
                Timestamp.from(start));
    }
}
