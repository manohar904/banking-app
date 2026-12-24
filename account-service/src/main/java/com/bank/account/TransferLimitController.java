package com.bank.account;

import com.bank.account.approval.Approvals;
import com.bank.common.security.Callers;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;
import java.math.BigDecimal;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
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
    private final Approvals approvals;

    /** A customer gets their own; staff say whose with customerId=. */
    @GetMapping
    public TransferLimits.Limits get(Authentication caller, @RequestParam(required = false) Long customerId) {
        return limits.limits(whose(caller, customerId));
    }

    /** A raise waits for a second member of staff (202 with the request); see Approvals. Lowering doesn't. */
    @PutMapping
    public ResponseEntity<?> setByStaff(@Valid @RequestBody StaffLimit request, Authentication caller) {
        customers.requireExists(request.customerId());
        TransferLimits.Limits now = limits.limits(request.customerId());
        if (approvals.neededForRaise(request.todayOnly() ? now.dailyLimit() : now.usualLimit(), request.limit())) {
            return approvals.ask(caller, Approvals.Kind.TRANSFER_LIMIT, request.customerId(),
                    Map.of("customerId", request.customerId(), "limit", request.limit(), "todayOnly", request.todayOnly()),
                    "Daily transfer limit of customer " + request.customerId() + " raised to "
                            + request.limit().toPlainString() + " INR" + (request.todayOnly() ? " for today" : ""));
        }
        return ResponseEntity.ok(limits.setByStaff(request.customerId(), request.limit(), request.todayOnly()));
    }

    /** Back to the bank's limit. When that is higher than staff set, it is a raise, and waits as one. */
    @DeleteMapping
    public ResponseEntity<?> resetByStaff(@RequestParam Long customerId, Authentication caller) {
        customers.requireExists(customerId);
        TransferLimits.Limits now = limits.limits(customerId);
        BigDecimal current = now.todayLimit() != null ? now.todayLimit()
                : now.staffLimit() != null ? now.staffLimit() : now.bankLimit();
        if (approvals.neededForRaise(current, now.bankLimit())) {
            return approvals.ask(caller, Approvals.Kind.TRANSFER_LIMIT_RESET, customerId, Map.of("customerId", customerId),
                    "Daily transfer limit of customer " + customerId + " back to the bank's "
                            + now.bankLimit().toPlainString() + " INR");
        }
        return ResponseEntity.ok(limits.resetByStaff(customerId));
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
