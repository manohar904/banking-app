package com.bank.account;

import com.bank.common.security.Callers;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;
import java.math.BigDecimal;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * A customer's daily transfer limit. Staff set it for a customer (for good or today only) or put it back to the
 * bank's; a customer reads theirs and may lower it themselves. Who may call what is in SecurityConfig.
 */
@RestController
@RequestMapping("/api/transfer-limit")
@RequiredArgsConstructor
public class TransferLimitController {

    public record StaffLimit(@NotNull Long customerId,
            @NotNull @DecimalMin("0.00") @Digits(integer = 17, fraction = 2) BigDecimal limit, boolean todayOnly) {
    }

    public record OwnLimit(@NotNull @DecimalMin("0.00") @Digits(integer = 17, fraction = 2) BigDecimal limit) {
    }

    private final TransferLimits limits;
    private final CustomerServiceClient customers;

    /** A customer gets their own; staff say whose with customerId=. */
    @GetMapping
    public TransferLimits.Limits get(Authentication caller, @RequestParam(required = false) Long customerId) {
        return limits.limits(whose(caller, customerId));
    }

    @PutMapping
    public TransferLimits.Limits setByStaff(@Valid @RequestBody StaffLimit request) {
        customers.requireExists(request.customerId());
        return limits.setByStaff(request.customerId(), request.limit(), request.todayOnly());
    }

    @DeleteMapping
    public TransferLimits.Limits resetByStaff(@RequestParam Long customerId) {
        customers.requireExists(customerId);
        return limits.resetByStaff(customerId);
    }

    @PutMapping("/own")
    public TransferLimits.Limits setOwn(Authentication caller, @Valid @RequestBody OwnLimit request) {
        return limits.setOwn(Callers.customerIdOf(caller), request.limit());
    }

    @DeleteMapping("/own")
    public TransferLimits.Limits removeOwn(Authentication caller) {
        return limits.removeOwn(Callers.customerIdOf(caller));
    }

    private static Long whose(Authentication caller, Long customerId) {
        if (!Callers.isStaff(caller)) {
            return Callers.customerIdOf(caller);
        }
        if (customerId == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Say whose limit with customerId=.");
        }
        return customerId;
    }
}
