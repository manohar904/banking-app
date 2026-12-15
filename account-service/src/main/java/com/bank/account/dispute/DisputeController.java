package com.bank.account.dispute;

import com.bank.account.dispute.Disputes.NewDispute;
import com.bank.account.dispute.Disputes.Resolve;
import com.bank.account.dispute.Disputes.View;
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

/** Payments customers report. Who may call what is in SecurityConfig; Disputes keeps customers to their own. */
@RestController
@RequestMapping("/api/disputes")
@RequiredArgsConstructor
public class DisputeController {

    private final Disputes disputes;

    /** A customer gets the ones they reported. For staff, status= and customerId= narrow the list. */
    @GetMapping
    public PagedModel<View> list(Authentication caller, @RequestParam(required = false) String status,
            @RequestParam(required = false) Long customerId, @PageableDefault(size = 20) Pageable pageable) {
        return new PagedModel<>(disputes.list(caller, status, customerId, pageable));
    }

    /** Customers only. */
    @PostMapping
    public View report(Authentication caller, @Valid @RequestBody NewDispute request) {
        return disputes.report(caller, request);
    }

    /** Staff only. */
    @PostMapping("/{id}/resolve")
    public View resolve(Authentication caller, @PathVariable Long id, @Valid @RequestBody Resolve request) {
        return disputes.resolve(caller, id, request);
    }
}
