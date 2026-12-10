package com.bank.account.category;

import com.bank.account.Account;
import com.bank.account.AccountRepository;
import com.bank.account.category.TransactionCategories.CategoryTotal;
import com.bank.common.ResourceNotFoundException;
import com.bank.common.events.DomainEvents;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Monthly budgets per spending category, per account. Spending is what {@link TransactionCategories}
 * counts for the category this month (the customer's picks, or the ones worked out from each payment's
 * type). The customer is told once a month when a budget is 80% used (BUDGET_NEARLY_USED) and once
 * when it is passed (BUDGET_PASSED). It only tells: no payment is ever stopped. Who may see or change
 * the account is checked by the caller.
 */
@Service
@Transactional
public class CategoryBudgets {

    /** When the "nearly used" message goes out. */
    static final int WARN_AT_PERCENT = 80;

    public record SetBudget(@NotNull @DecimalMin("0.01") @Digits(integer = 17, fraction = 2) BigDecimal amount) {
    }

    /** One budget and this month's spending against it. percent is whole, rounded down and at most 100. */
    public record BudgetView(SpendingCategory category, BigDecimal amount, BigDecimal spent, BigDecimal remaining,
            int percent, boolean over) {
    }

    private record Budget(SpendingCategory category, BigDecimal amount, LocalDate alerted80For,
            LocalDate alerted100For) {
    }

    private final JdbcTemplate jdbc;
    private final AccountRepository accounts;
    private final TransactionCategories categories;
    private final DomainEvents events;
    private final Clock clock;

    CategoryBudgets(JdbcTemplate jdbc, AccountRepository accounts, TransactionCategories categories,
            DomainEvents events, @Value("${bank.transfers.time-zone}") ZoneId timeZone) {
        this.jdbc = jdbc;
        this.accounts = accounts;
        this.categories = categories;
        this.events = events;
        this.clock = Clock.system(timeZone);
    }

    /** The account's budgets with this month's spending, in the order the categories are listed. */
    @Transactional(readOnly = true)
    public List<BudgetView> list(Long accountId) {
        account(accountId);
        Map<SpendingCategory, BigDecimal> spent = spentThisMonth(accountId);
        return budgets(accountId, false).stream()
                .sorted(Comparator.comparing(Budget::category))
                .map(budget -> view(budget.category(), budget.amount(),
                        spent.getOrDefault(budget.category(), BigDecimal.ZERO.setScale(2))))
                .toList();
    }

    /** Sets a category's budget, or changes its amount; a new amount can be told about again this month. */
    public BudgetView set(Long accountId, SpendingCategory category, BigDecimal amount) {
        Account account = account(accountId);
        if (category == SpendingCategory.UNSORTED) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Pick a category for the budget.");
        }
        Timestamp now = Timestamp.from(clock.instant());
        jdbc.update("""
                insert into category_budgets (account_id, category, amount, created_at, updated_at)
                values (?, ?, ?, ?, ?)
                on conflict (account_id, category) do update set amount = excluded.amount,
                    alerted_80_for = null, alerted_100_for = null, updated_at = excluded.updated_at
                """, accountId, category.name(), amount.setScale(2), now, now);
        events.record("BUDGET_SET", accountId, Map.of("customerId", account.getCustomerId(),
                "category", category.name(), "budget", amount.setScale(2)));
        check(account);
        return view(category, amount.setScale(2),
                spentThisMonth(accountId).getOrDefault(category, BigDecimal.ZERO.setScale(2)));
    }

    /** Removes a category's budget. Removing one that is not there is fine. */
    public void remove(Long accountId, SpendingCategory category) {
        Account account = account(accountId);
        if (jdbc.update("delete from category_budgets where account_id = ? and category = ?",
                accountId, category.name()) > 0) {
            events.record("BUDGET_REMOVED", accountId, Map.of("customerId", account.getCustomerId(),
                    "category", category.name()));
        }
    }

    /**
     * Tells the customer about budgets that have just reached 80% or been passed this month. Call after
     * money has gone out of the account, or after a payment was put in another category, in the same
     * database transaction. The budget rows are locked, so two payments at once tell only once.
     */
    public void check(Account account) {
        List<Budget> budgets = budgets(account.getId(), true);
        if (budgets.isEmpty()) {
            return;
        }
        Map<SpendingCategory, BigDecimal> spent = spentThisMonth(account.getId());
        LocalDate month = YearMonth.now(clock).atDay(1);
        String number = account.getAccountNumber();
        for (Budget budget : budgets) {
            BigDecimal amount = spent.getOrDefault(budget.category(), BigDecimal.ZERO.setScale(2));
            String event;
            if (amount.compareTo(budget.amount()) > 0 && !month.equals(budget.alerted100For())) {
                event = "BUDGET_PASSED";
                jdbc.update("update category_budgets set alerted_100_for = ?, alerted_80_for = ? "
                        + "where account_id = ? and category = ?", Date.valueOf(month), Date.valueOf(month),
                        account.getId(), budget.category().name());
            } else if (percent(amount, budget.amount()) >= WARN_AT_PERCENT && amount.compareTo(budget.amount()) <= 0
                    && !month.equals(budget.alerted80For())) {
                event = "BUDGET_NEARLY_USED";
                jdbc.update("update category_budgets set alerted_80_for = ? where account_id = ? and category = ?",
                        Date.valueOf(month), account.getId(), budget.category().name());
            } else {
                continue;
            }
            events.record(event, account.getId(), Map.of("customerId", account.getCustomerId(),
                    "accountEnding", number.substring(number.length() - 4), "category", budget.category().name(),
                    "amount", amount, "budget", budget.amount()));
        }
    }

    private Map<SpendingCategory, BigDecimal> spentThisMonth(Long accountId) {
        return categories.forMonth(accountId, null).categories().stream()
                .collect(Collectors.toMap(CategoryTotal::category, CategoryTotal::amount));
    }

    /** The same, for an account known only by its id. */
    public void check(Long accountId) {
        check(account(accountId));
    }

    private List<Budget> budgets(Long accountId, boolean lock) {
        return jdbc.query("select category, amount, alerted_80_for, alerted_100_for from category_budgets "
                + "where account_id = ?" + (lock ? " for update" : ""), (row, number) -> new Budget(
                        SpendingCategory.valueOf(row.getString(1)), row.getBigDecimal(2).setScale(2),
                        day(row.getDate(3)), day(row.getDate(4))), accountId);
    }

    private static LocalDate day(Date date) {
        return date == null ? null : date.toLocalDate();
    }

    private Account account(Long accountId) {
        return accounts.findById(accountId)
                .orElseThrow(() -> new ResourceNotFoundException("Account " + accountId + " not found."));
    }

    /** The sums, apart so they can be tested on their own. */
    static BudgetView view(SpendingCategory category, BigDecimal amount, BigDecimal spent) {
        boolean over = spent.compareTo(amount) > 0;
        return new BudgetView(category, amount, spent, amount.subtract(spent).max(BigDecimal.ZERO).setScale(2),
                over ? 100 : Math.min(100, percent(spent, amount)), over);
    }

    private static int percent(BigDecimal spent, BigDecimal amount) {
        return spent.multiply(BigDecimal.valueOf(100)).divide(amount, 0, RoundingMode.DOWN).intValue();
    }
}
