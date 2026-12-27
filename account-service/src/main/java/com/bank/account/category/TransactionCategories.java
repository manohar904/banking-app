package com.bank.account.category;

import com.bank.account.Account;
import com.bank.account.AccountRepository;
import com.bank.account.TransactionType;
import com.bank.account.dto.TransactionResponse;
import com.bank.common.ResourceNotFoundException;
import jakarta.validation.constraints.NotNull;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Categories for the money going out of an account, and how much went on each in a month. Only money
 * out (what statements count as money out) has a category. An entry the customer has not sorted gets
 * one from its type: loan and card repayments are LOANS_AND_CARDS, bill payments BILLS, withdrawals CASH, and round-ups, sweeps, deposits
 * and transfers to the customer's own accounts SAVINGS; anything else is UNSORTED. Who may see or change the account is
 * checked by the caller.
 */
@Service
@Transactional
public class TransactionCategories {

    public record SetCategory(@NotNull SpendingCategory category) {
    }

    public record CategoryTotal(SpendingCategory category, BigDecimal amount, int payments) {
    }

    /** Biggest first. total is all money out in the month. */
    public record MonthCategories(String month, BigDecimal total, List<CategoryTotal> categories) {
    }

    private static final String MONEY_OUT = TransactionType.MONEY_OUT.stream()
            .map(type -> "'" + type.name() + "'").collect(Collectors.joining(", "));

    /** The entry's category: the one picked, or the one its type gives. Needs t, a (its account) and c. */
    private static final String CATEGORY = """
            coalesce(c.category, case
                when t.type in ('LOAN_REPAYMENT', 'CARD_PAYMENT') then 'LOANS_AND_CARDS'
                when t.type = 'WITHDRAWAL' then 'CASH'
                when t.type = 'BILL_PAYMENT' then 'BILLS'
                when t.type in ('ROUND_UP_OUT', 'FIXED_DEPOSIT_OUT', 'RECURRING_DEPOSIT_OUT', 'SWEEP_OUT') then 'SAVINGS'
                when t.type = 'OVERDRAFT_INTEREST' then 'LOANS_AND_CARDS'
                when t.type = 'TRANSFER_OUT' and exists (select 1 from accounts own
                    where own.account_number = t.counterparty_account_number and own.customer_id = a.customer_id)
                    then 'SAVINGS'
                else 'UNSORTED' end)
            """;

    private static final String FROM = """
            from account_transactions t
            join accounts a on a.id = t.account_id
            left join transaction_categories c on c.transaction_id = t.id
            """;

    private final NamedParameterJdbcTemplate jdbc;
    private final AccountRepository accounts;
    private final Clock clock;

    TransactionCategories(NamedParameterJdbcTemplate jdbc, AccountRepository accounts,
            @Value("${bank.transfers.time-zone}") ZoneId timeZone) {
        this.jdbc = jdbc;
        this.accounts = accounts;
        this.clock = Clock.system(timeZone);
    }

    /** Fills in the category of each money-out entry on the page; money in has none. */
    @Transactional(readOnly = true)
    public Page<TransactionResponse> withCategories(Page<TransactionResponse> page) {
        List<Long> ids = page.getContent().stream()
                .filter(entry -> TransactionType.MONEY_OUT.contains(entry.type()))
                .map(TransactionResponse::id).toList();
        Map<Long, String> found = ids.isEmpty() ? Collections.emptyMap() : jdbc.query(
                "select t.id, " + CATEGORY + FROM + "where t.id in (:ids)", Map.of("ids", ids),
                (rows) -> {
                    Map<Long, String> result = new java.util.HashMap<>();
                    while (rows.next()) {
                        result.put(rows.getLong(1), rows.getString(2).strip());
                    }
                    return result;
                });
        return page.map(entry -> found.containsKey(entry.id())
                ? entry.withCategory(SpendingCategory.valueOf(found.get(entry.id()))) : entry);
    }

    /** Sorts one entry. Only money out of this account can have a category. */
    public TransactionResponse.CategoryView set(Long accountId, Long transactionId, SpendingCategory category) {
        if (category == SpendingCategory.UNSORTED) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Pick a category, or remove the one it has.");
        }
        requireMoneyOut(accountId, transactionId);
        jdbc.update("""
                insert into transaction_categories (transaction_id, account_id, category, set_at)
                values (:id, :account, :category, :now)
                on conflict (transaction_id) do update set category = excluded.category, set_at = excluded.set_at
                """, new MapSqlParameterSource("id", transactionId).addValue("account", accountId)
                .addValue("category", category.name()).addValue("now", Timestamp.from(clock.instant())));
        return new TransactionResponse.CategoryView(transactionId, category, true);
    }

    /** Takes the customer's pick away, so the entry goes back to the category its type gives. */
    public TransactionResponse.CategoryView reset(Long accountId, Long transactionId) {
        requireMoneyOut(accountId, transactionId);
        jdbc.update("delete from transaction_categories where transaction_id = :id", Map.of("id", transactionId));
        String category = jdbc.queryForObject("select " + CATEGORY + FROM + "where t.id = :id",
                Map.of("id", transactionId), String.class);
        return new TransactionResponse.CategoryView(transactionId, SpendingCategory.valueOf(category.strip()), false);
    }

    /** How much went out on each category in one month, this month unless another is asked for. */
    @Transactional(readOnly = true)
    public MonthCategories forMonth(Long accountId, YearMonth asked) {
        Account account = accounts.findById(accountId)
                .orElseThrow(() -> new ResourceNotFoundException("Account " + accountId + " not found."));
        YearMonth month = asked == null ? YearMonth.now(clock) : asked;
        if (month.isAfter(YearMonth.now(clock))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "That month is still to come.");
        }
        ZoneId zone = clock.getZone();
        List<CategoryTotal> totals = jdbc.query("select " + CATEGORY + " as category, sum(t.amount), count(*) " + FROM
                + "where t.account_id = :account and t.type in (" + MONEY_OUT + ") "
                + "and t.created_at >= :from and t.created_at < :until "
                + "group by 1 order by 2 desc, 1",
                new MapSqlParameterSource("account", account.getId())
                        .addValue("from", Timestamp.from(month.atDay(1).atStartOfDay(zone).toInstant()))
                        .addValue("until", Timestamp.from(month.plusMonths(1).atDay(1).atStartOfDay(zone).toInstant())),
                (row, number) -> new CategoryTotal(SpendingCategory.valueOf(row.getString(1).strip()),
                        row.getBigDecimal(2).setScale(2), row.getInt(3)));
        BigDecimal total = totals.stream().map(CategoryTotal::amount).reduce(BigDecimal.ZERO.setScale(2), BigDecimal::add);
        return new MonthCategories(month.toString(), total, totals);
    }

    private void requireMoneyOut(Long accountId, Long transactionId) {
        String type = jdbc.query("select type from account_transactions where id = :id and account_id = :account",
                new MapSqlParameterSource("id", transactionId).addValue("account", accountId),
                (row, number) -> row.getString(1)).stream().findFirst()
                .orElseThrow(() -> new ResourceNotFoundException("Transaction " + transactionId + " not found."));
        if (!TransactionType.MONEY_OUT.contains(TransactionType.valueOf(type))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Only money going out can have a category.");
        }
    }
}
