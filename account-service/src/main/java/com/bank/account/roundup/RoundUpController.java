package com.bank.account.roundup;

import com.bank.account.roundup.RoundUps.RoundUpResponse;
import com.bank.account.roundup.RoundUps.SetRoundUp;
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

/** A checking account's round-ups. The account's owner and staff may see and change them. */
@RestController
@RequestMapping("/api/accounts/{id}/round-up")
@RequiredArgsConstructor
public class RoundUpController {

    private final RoundUps roundUps;

    /** The rule and what it has saved, or 204 when round-ups are off. */
    @PreAuthorize("@access.canViewAccount(authentication, #id)")
    @GetMapping
    public ResponseEntity<RoundUpResponse> get(@PathVariable Long id) {
        return roundUps.find(id).map(ResponseEntity::ok).orElseGet(() -> ResponseEntity.noContent().build());
    }

    @PreAuthorize("@access.canViewAccount(authentication, #id)")
    @PutMapping
    public RoundUpResponse set(@PathVariable Long id, @Valid @RequestBody SetRoundUp request) {
        return roundUps.set(id, request);
    }

    @PreAuthorize("@access.canViewAccount(authentication, #id)")
    @DeleteMapping
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void remove(@PathVariable Long id) {
        roundUps.remove(id);
    }
}
