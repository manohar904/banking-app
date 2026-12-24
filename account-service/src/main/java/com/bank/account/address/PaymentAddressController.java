package com.bank.account.address;

import com.bank.account.address.PaymentAddresses.Found;
import com.bank.account.address.PaymentAddresses.Own;
import com.bank.common.security.Callers;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Pay by name; see PaymentAddresses. Who may call what is in SecurityConfig. */
@RestController
@RequestMapping("/api/payment-address")
@RequiredArgsConstructor
public class PaymentAddressController {

    public record SetAddress(@NotBlank @Size(max = 30) String handle, @NotNull Long accountId) {
    }

    private final PaymentAddresses addresses;

    /** A customer gets their own; staff say whose with customerId=. */
    @GetMapping
    public Own own(Authentication caller, @RequestParam(required = false) Long customerId) {
        return addresses.own(whose(caller, customerId));
    }

    @PutMapping
    public Own set(Authentication caller, @Valid @RequestBody SetAddress request) {
        return addresses.set(Callers.customerIdOf(caller), request.handle(), request.accountId());
    }

    @DeleteMapping
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void remove(Authentication caller, @RequestParam(required = false) Long customerId) {
        addresses.remove(whose(caller, customerId));
    }

    @GetMapping("/lookup")
    public Found lookUp(@RequestParam String address) {
        return addresses.lookUp(address);
    }

    private static Long whose(Authentication caller, Long customerId) {
        if (!Callers.isStaff(caller)) {
            return Callers.customerIdOf(caller);
        }
        if (customerId == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Say whose: customerId=.");
        }
        return customerId;
    }
}
