package com.bank.account.sweep;

import com.bank.account.sweep.AutoSweeps.SetSweep;
import com.bank.account.sweep.AutoSweeps.SweepResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** A checking account's auto-sweep. Whoever may use the account, and staff, may see and change it. */
@RestController
@RequestMapping("/api/accounts/{id}/sweep")
@RequiredArgsConstructor
public class AutoSweepController {

    private final AutoSweeps sweeps;

    /** The rule and what it has moved, or 204 when it is off. */
    @PreAuthorize("@access.canViewAccount(authentication, #id)")
    @GetMapping
    public ResponseEntity<SweepResponse> get(@PathVariable Long id) {
        return sweeps.find(id).map(ResponseEntity::ok).orElseGet(() -> ResponseEntity.noContent().build());
    }

    @PreAuthorize("@access.canViewAccount(authentication, #id)")
    @PutMapping
    public SweepResponse set(@PathVariable Long id, @Valid @RequestBody SetSweep request) {
        return sweeps.set(id, request);
    }

    @PreAuthorize("@access.canViewAccount(authentication, #id)")
    @DeleteMapping
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void remove(@PathVariable Long id) {
        sweeps.remove(id);
    }
}
