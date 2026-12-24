package com.bank.account.currency;

import com.bank.common.ConflictException;
import com.bank.common.events.DomainEvents;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Currencies and the rates staff set for them. The bank's own currency is INR; accounts can also be held in the
 * FOREIGN ones. A rate is how many rupees one unit is worth. Money moved between currencies is converted at that rate
 * less the bank's margin (bank.currency.margin-percent), rounded down to the cent, and the customer is shown the result
 * before sending. Limits and thresholds are in rupees, so they compare an amount's value in rupees, at the rate
 * without the margin.
 */
@Service
@Transactional
public class ExchangeRates {

    public static final String HOME = "INR";
    public static final List<String> FOREIGN = List.of("USD", "EUR", "GBP", "AED");
    public static final Set<String> ALL = Set.of("INR", "USD", "EUR", "GBP", "AED");

    /** Rates are kept to 6 decimals; the rate a customer gets to 8. */
    private static final int RATE_SCALE = 8;

    public record Rate(String currency, BigDecimal inrPerUnit, Instant updatedAt) {
    }

    public record Rates(String homeCurrency, BigDecimal marginPercent, List<Rate> rates) {
    }

    /**
     * amount in from's currency becomes converted in to's. rate is what the customer gets for each unit sent, margin
     * included; 1 and no margin when both are the same currency.
     */
    public record Conversion(String fromCurrency, String toCurrency, BigDecimal amount, BigDecimal converted,
            BigDecimal rate, BigDecimal marginPercent) {

        public boolean converts() {
            return !fromCurrency.equals(toCurrency);
        }
    }

    private final JdbcTemplate jdbc;
    private final DomainEvents events;
    private final BigDecimal marginPercent;
    private final Clock clock = Clock.systemUTC();

    ExchangeRates(JdbcTemplate jdbc, DomainEvents events,
            @Value("${bank.currency.margin-percent}") BigDecimal marginPercent) {
        this.jdbc = jdbc;
        this.events = events;
        this.marginPercent = marginPercent;
    }

    @Transactional(readOnly = true)
    public Rates all() {
        Map<String, Rate> set = new java.util.HashMap<>();
        jdbc.query("select currency, inr_per_unit, updated_at from exchange_rates", (row) -> {
            set.put(row.getString(1), new Rate(row.getString(1), row.getBigDecimal(2),
                    row.getTimestamp(3).toInstant()));
        });
        return new Rates(HOME, marginPercent,
                FOREIGN.stream().map(currency -> set.getOrDefault(currency, new Rate(currency, null, null))).toList());
    }

    /** Staff only. Applies to money moved from now on; what was moved before keeps the rate it had. */
    public Rate set(String currency, BigDecimal inrPerUnit) {
        if (!FOREIGN.contains(currency)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Rates can be set for " + String.join(", ", FOREIGN) + ".");
        }
        if (inrPerUnit.signum() <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A rate must be more than zero.");
        }
        Instant now = clock.instant();
        jdbc.update("""
                insert into exchange_rates (currency, inr_per_unit, updated_at) values (?, ?, ?)
                on conflict (currency) do update set inr_per_unit = excluded.inr_per_unit, updated_at = excluded.updated_at
                """, currency, inrPerUnit, Timestamp.from(now));
        events.record("EXCHANGE_RATE_SET", currency, Map.of("currency", currency, "inrPerUnit", inrPerUnit));
        return new Rate(currency, inrPerUnit, now);
    }

    /** How many rupees one unit is worth: 1 for rupees. A currency without a rate yet can't be used. */
    @Transactional(readOnly = true)
    public BigDecimal inrPerUnit(String currency) {
        if (HOME.equals(currency)) {
            return BigDecimal.ONE;
        }
        List<BigDecimal> rate = jdbc.queryForList("select inr_per_unit from exchange_rates where currency = ?",
                BigDecimal.class, currency);
        if (rate.isEmpty()) {
            throw new ConflictException("No exchange rate for " + currency + " has been set yet. Staff set it under"
                    + " Exchange rates.");
        }
        return rate.get(0);
    }

    /** What an amount is worth in rupees, without the margin: for limits and thresholds. */
    @Transactional(readOnly = true)
    public BigDecimal toInr(String currency, BigDecimal amount) {
        return HOME.equals(currency) ? amount : amount.multiply(inrPerUnit(currency)).setScale(2, RoundingMode.HALF_EVEN);
    }

    /** What arrives when amount is sent from an account in one currency to an account in another. */
    @Transactional(readOnly = true)
    public Conversion convert(String from, String to, BigDecimal amount) {
        if (from.equals(to)) {
            return new Conversion(from, to, amount, amount, BigDecimal.ONE, BigDecimal.ZERO);
        }
        BigDecimal keep = BigDecimal.ONE.subtract(marginPercent.movePointLeft(2));
        BigDecimal rate = inrPerUnit(from).multiply(keep).divide(inrPerUnit(to), RATE_SCALE, RoundingMode.DOWN);
        BigDecimal converted = amount.multiply(rate).setScale(2, RoundingMode.DOWN);
        if (converted.signum() <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "This is too little to convert to " + to + ". Send a larger amount.");
        }
        return new Conversion(from, to, amount, converted, rate, marginPercent);
    }

    /** For things that only work in rupees (loans, cards, overdrafts, ...). what: "a loan", "round-ups". */
    public static void requireHome(String currency, String what) {
        if (!HOME.equals(currency)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    capitalized(what) + " can only use accounts in " + HOME + ", not " + currency + ".");
        }
    }

    private static String capitalized(String text) {
        return Character.toUpperCase(text.charAt(0)) + text.substring(1);
    }
}
