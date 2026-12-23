package com.bank.common.data;

import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * "Download my data": what one service holds about one customer, as named lists of rows. The gateway puts each list
 * in the ZIP as its own file (name.json). Each service lists the columns it hands out, so a column added later, or a
 * secret such as a code hash, is never included by accident.
 */
public final class PersonalDataExport {

    private final JdbcTemplate jdbc;
    private final Map<String, List<Map<String, Object>>> parts = new LinkedHashMap<>();

    public PersonalDataExport(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Adds the rows sql finds as the file name.json. Name it in words a customer would use. */
    public PersonalDataExport add(String name, String sql, Object... args) {
        parts.put(name, jdbc.queryForList(sql, args).stream().map(PersonalDataExport::readable).toList());
        return this;
    }

    public Map<String, List<Map<String, Object>>> parts() {
        return parts;
    }

    /** Times as ISO-8601 in UTC and dates as yyyy-mm-dd, rather than as JDBC types. Keeps column order. */
    static Map<String, Object> readable(Map<String, Object> row) {
        Map<String, Object> result = new LinkedHashMap<>();
        row.forEach((column, value) -> result.put(column, switch (value) {
            case Timestamp time -> time.toInstant().toString();
            case OffsetDateTime time -> time.toInstant().toString();
            case java.sql.Date date -> date.toLocalDate().toString();
            case null, default -> value;
        }));
        return result;
    }
}
