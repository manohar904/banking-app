package com.bank.account.child;

import com.bank.account.child.Children.Child;
import com.bank.account.child.Children.Family;
import com.bank.account.dto.TransactionResponse;
import com.bank.common.security.Callers;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;
import java.math.BigDecimal;
import java.time.DayOfWeek;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.web.PageableDefault;
import org.springframework.data.web.PagedModel;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Children's accounts; see Children. Who may call what is in SecurityConfig. */
@RestController
@RequestMapping("/api/children")
@RequiredArgsConstructor
public class ChildController {

    public record NewLink(@NotNull Long childCustomerId, @NotNull Long parentCustomerId) {
    }

    public record PocketMoneyRequest(
            @NotNull @DecimalMin("0.01") @Digits(integer = 17, fraction = 2) BigDecimal amount,
            @NotNull DayOfWeek day, @NotNull Long fromAccountId, @NotNull Long toAccountId) {
    }

    public record LimitRequest(@NotNull @DecimalMin("0.00") @Digits(integer = 17, fraction = 2) BigDecimal limit) {
    }

    private final Children children;

    /** A customer gets their own family; staff say whose with customerId=. */
    @GetMapping
    public Family family(Authentication caller, @RequestParam(required = false) Long customerId) {
        if (!Callers.isStaff(caller)) {
            return children.family(Callers.customerIdOf(caller));
        }
        if (customerId == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Say whose family: customerId.");
        }
        return children.family(customerId);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public Child link(@Valid @RequestBody NewLink link) {
        return children.link(link.childCustomerId(), link.parentCustomerId());
    }

    @DeleteMapping("/{childId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void unlink(@PathVariable Long childId) {
        children.unlink(childId);
    }

    @GetMapping("/{childId}/accounts/{accountId}/transactions")
    public PagedModel<TransactionResponse> transactions(Authentication caller, @PathVariable Long childId,
            @PathVariable Long accountId,
            @PageableDefault(sort = "id", direction = Sort.Direction.DESC) Pageable pageable) {
        return new PagedModel<>(children.transactions(caller, childId, accountId, pageable));
    }

    @PutMapping("/{childId}/pocket-money")
    public Child setPocketMoney(Authentication caller, @PathVariable Long childId,
            @Valid @RequestBody PocketMoneyRequest request) {
        return children.setPocketMoney(caller, childId, request.amount(), request.day(), request.fromAccountId(),
                request.toAccountId());
    }

    @DeleteMapping("/{childId}/pocket-money")
    public Child stopPocketMoney(Authentication caller, @PathVariable Long childId) {
        return children.stopPocketMoney(caller, childId);
    }

    @PutMapping("/{childId}/limit")
    public Child setLimit(Authentication caller, @PathVariable Long childId, @Valid @RequestBody LimitRequest request) {
        return children.setLimit(caller, childId, request.limit());
    }

    @DeleteMapping("/{childId}/limit")
    public Child removeLimit(Authentication caller, @PathVariable Long childId) {
        return children.removeLimit(caller, childId);
    }
}
