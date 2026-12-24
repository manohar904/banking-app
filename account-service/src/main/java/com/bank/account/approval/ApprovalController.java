package com.bank.account.approval;

import com.bank.account.approval.Approvals.Approval;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Requests waiting for a second member of staff; see Approvals. Staff only (SecurityConfig). */
@RestController
@RequestMapping("/api/approvals")
@RequiredArgsConstructor
public class ApprovalController {

    public record Rejection(@Size(max = 500) String note) {
    }

    private final Approvals approvals;

    /** waiting=false: the latest decided ones instead. */
    @GetMapping
    public List<Approval> list(@RequestParam(defaultValue = "true") boolean waiting) {
        return approvals.list(waiting);
    }

    @PostMapping("/{id}/approve")
    public Approval approve(Authentication caller, @PathVariable Long id) {
        return approvals.approve(caller, id);
    }

    @PostMapping("/{id}/reject")
    public Approval reject(Authentication caller, @PathVariable Long id,
            @Valid @RequestBody(required = false) Rejection rejection) {
        return approvals.reject(caller, id, rejection == null ? null : rejection.note());
    }
}
