package com.bank.account.request;

import com.bank.account.request.MoneyRequestDtos.NewRequest;
import com.bank.account.request.MoneyRequestDtos.NewSplit;
import com.bank.account.request.MoneyRequestDtos.SplitResult;
import com.bank.account.request.MoneyRequestDtos.Payment;
import com.bank.account.request.MoneyRequestDtos.RequestView;
import com.bank.account.request.MoneyRequestDtos.Requests;
import jakarta.validation.Valid;
import java.net.URI;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Customers asking each other for money. Staff may only read them; see SecurityConfig. */
@RestController
@RequestMapping("/api/money-requests")
@RequiredArgsConstructor
public class MoneyRequestController {

    private final MoneyRequestService requests;

    /** A customer gets their own; staff say whose with customerId=. */
    @GetMapping
    public Requests list(Authentication caller, @RequestParam(required = false) Long customerId) {
        return requests.list(caller, customerId);
    }

    @PostMapping
    public ResponseEntity<RequestView> create(Authentication caller, @Valid @RequestBody NewRequest request) {
        RequestView created = requests.create(caller, request);
        return ResponseEntity.created(URI.create("/api/money-requests/" + created.id())).body(created);
    }

    /** One request to each person sharing a bill, for an equal share. */
    @PostMapping("/split")
    @ResponseStatus(HttpStatus.CREATED)
    public SplitResult split(Authentication caller, @Valid @RequestBody NewSplit split) {
        return requests.split(caller, split);
    }

    @PostMapping("/{id}/pay")
    public RequestView pay(Authentication caller, @PathVariable Long id, @Valid @RequestBody Payment payment) {
        return requests.pay(caller, id, payment.fromAccountId());
    }

    @PostMapping("/{id}/decline")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void decline(Authentication caller, @PathVariable Long id) {
        requests.decline(caller, id);
    }

    @PostMapping("/{id}/cancel")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void cancel(Authentication caller, @PathVariable Long id) {
        requests.cancel(caller, id);
    }
}
