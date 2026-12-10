package com.bank.account.flag;

import com.bank.account.flag.PaymentFlags.FlagView;
import com.bank.account.flag.PaymentFlags.Review;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Pageable;
import org.springframework.data.web.PageableDefault;
import org.springframework.data.web.PagedModel;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Unusual transfers for staff to look at. Staff only; see SecurityConfig. */
@RestController
@RequestMapping("/api/payment-flags")
@RequiredArgsConstructor
public class PaymentFlagController {

    private final PaymentFlags flags;

    /** Open flags first, then reviewed ones, newest first. status= and customerId= narrow the list. */
    @GetMapping
    public PagedModel<FlagView> list(@RequestParam(required = false) String status,
            @RequestParam(required = false) Long customerId, @PageableDefault(size = 20) Pageable pageable) {
        return new PagedModel<>(flags.list(status, customerId, pageable));
    }

    @PostMapping("/{id}/review")
    public FlagView review(Authentication caller, @PathVariable Long id, @Valid @RequestBody Review review) {
        return flags.review(caller, id, review);
    }
}
