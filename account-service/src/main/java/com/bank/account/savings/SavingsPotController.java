package com.bank.account.savings;

import com.bank.account.savings.SavingsPots.Move;
import com.bank.account.savings.SavingsPots.NewPot;
import com.bank.account.savings.SavingsPots.Pots;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** A savings account's pots. The account's owner and staff may see and change them; each call answers with all of them. */
@RestController
@RequestMapping("/api/accounts/{id}/pots")
@RequiredArgsConstructor
public class SavingsPotController {

    private final SavingsPots pots;

    @PreAuthorize("@access.canViewAccount(authentication, #id)")
    @GetMapping
    public Pots list(@PathVariable Long id) {
        return pots.list(id);
    }

    @PreAuthorize("@access.canViewAccount(authentication, #id)")
    @PostMapping
    public Pots create(@PathVariable Long id, @Valid @RequestBody NewPot request) {
        return pots.create(id, request);
    }

    @PreAuthorize("@access.canViewAccount(authentication, #id)")
    @PostMapping("/{potId}/add")
    public Pots add(@PathVariable Long id, @PathVariable Long potId, @Valid @RequestBody Move request) {
        return pots.add(id, potId, request.amount());
    }

    @PreAuthorize("@access.canViewAccount(authentication, #id)")
    @PostMapping("/{potId}/take")
    public Pots take(@PathVariable Long id, @PathVariable Long potId, @Valid @RequestBody Move request) {
        return pots.take(id, potId, request.amount());
    }

    @PreAuthorize("@access.canViewAccount(authentication, #id)")
    @DeleteMapping("/{potId}")
    public Pots remove(@PathVariable Long id, @PathVariable Long potId) {
        return pots.remove(id, potId);
    }
}
