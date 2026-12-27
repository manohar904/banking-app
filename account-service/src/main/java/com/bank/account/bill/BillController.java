package com.bank.account.bill;

import com.bank.account.bill.Bills.Biller;
import com.bank.account.bill.Bills.NewPayment;
import com.bank.account.bill.Bills.Payment;
import com.bank.account.bill.Bills.SaveBiller;
import com.bank.common.security.Callers;
import jakarta.validation.Valid;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Billers, which staff keep, and the bills customers pay to them. Who may call what is in SecurityConfig. */
@RestController
@RequiredArgsConstructor
public class BillController {

    private final Bills bills;

    /** Customers see the ones they can pay; staff all of them. */
    @GetMapping("/api/billers")
    public List<Biller> billers(Authentication caller) {
        return bills.billers(Callers.isStaff(caller));
    }

    @PostMapping("/api/billers")
    @ResponseStatus(HttpStatus.CREATED)
    public Biller add(@Valid @RequestBody SaveBiller request) {
        return bills.add(request);
    }

    @PutMapping("/api/billers/{id}")
    public Biller change(@PathVariable Long id, @Valid @RequestBody SaveBiller request) {
        return bills.change(id, request);
    }

    /** The last bills paid: a customer's own; staff say whose with customerId=. */
    @GetMapping("/api/bill-payments")
    public List<Payment> payments(Authentication caller, @RequestParam(required = false) Long customerId) {
        Long whose = Callers.isStaff(caller) ? customerId : Callers.customerIdOf(caller);
        if (whose == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Say whose: customerId=.");
        }
        return bills.payments(whose);
    }

    /** From an account the customer owns or holds jointly. */
    @PreAuthorize("@access.canViewAccount(authentication, #request.accountId())")
    @PostMapping("/api/bill-payments")
    @ResponseStatus(HttpStatus.CREATED)
    public Payment pay(Authentication caller, @Valid @RequestBody NewPayment request) {
        return bills.pay(Callers.customerIdOf(caller), request);
    }
}
