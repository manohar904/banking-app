package com.bank.account.category;

import com.bank.account.category.CategoryBudgets.BudgetView;
import com.bank.account.category.CategoryBudgets.SetBudget;
import jakarta.validation.Valid;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Monthly budgets per spending category. The account's owner and staff may see and change them. */
@RestController
@RequestMapping("/api/accounts/{id}/budgets")
@RequiredArgsConstructor
public class CategoryBudgetController {

    private final CategoryBudgets budgets;

    @PreAuthorize("@access.canViewAccount(authentication, #id)")
    @GetMapping
    public List<BudgetView> list(@PathVariable Long id) {
        return budgets.list(id);
    }

    @PreAuthorize("@access.canViewAccount(authentication, #id)")
    @PutMapping("/{category}")
    public BudgetView set(@PathVariable Long id, @PathVariable SpendingCategory category,
            @Valid @RequestBody SetBudget request) {
        return budgets.set(id, category, request.amount());
    }

    @PreAuthorize("@access.canViewAccount(authentication, #id)")
    @DeleteMapping("/{category}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void remove(@PathVariable Long id, @PathVariable SpendingCategory category) {
        budgets.remove(id, category);
    }
}
