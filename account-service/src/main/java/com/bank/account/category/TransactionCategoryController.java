package com.bank.account.category;

import com.bank.account.category.TransactionCategories.MonthCategories;
import com.bank.account.category.TransactionCategories.SetCategory;
import com.bank.account.dto.TransactionResponse.CategoryView;
import jakarta.validation.Valid;
import java.time.YearMonth;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Spending categories. The account's owner and staff may see and change them. */
@RestController
@RequestMapping("/api/accounts/{id}")
@RequiredArgsConstructor
public class TransactionCategoryController {

    private final TransactionCategories categories;
    private final CategoryBudgets budgets;

    /** Money out per category in one month, this month unless month=YYYY-MM says otherwise. */
    @PreAuthorize("@access.canViewAccount(authentication, #id)")
    @GetMapping("/categories")
    public MonthCategories forMonth(@PathVariable Long id, @RequestParam(required = false) YearMonth month) {
        return categories.forMonth(id, month);
    }

    @PreAuthorize("@access.canViewAccount(authentication, #id)")
    @PutMapping("/transactions/{transactionId}/category")
    public CategoryView set(@PathVariable Long id, @PathVariable Long transactionId,
            @Valid @RequestBody SetCategory request) {
        CategoryView changed = categories.set(id, transactionId, request.category());
        budgets.check(id); // moving a payment into a category can take its budget over
        return changed;
    }

    /** Back to the category the entry's type gives it. */
    @PreAuthorize("@access.canViewAccount(authentication, #id)")
    @DeleteMapping("/transactions/{transactionId}/category")
    public CategoryView reset(@PathVariable Long id, @PathVariable Long transactionId) {
        CategoryView changed = categories.reset(id, transactionId);
        budgets.check(id);
        return changed;
    }
}
