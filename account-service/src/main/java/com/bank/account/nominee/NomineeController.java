package com.bank.account.nominee;

import com.bank.account.nominee.Nominees.Nominee;
import com.bank.account.nominee.Nominees.SetNominees;
import jakarta.validation.Valid;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** An account's nominees. The owner reads and changes them, staff only read them; Nominees checks whose account it is. */
@RestController
@RequestMapping("/api/accounts/{id}/nominees")
@RequiredArgsConstructor
class NomineeController {

    private final Nominees nominees;

    @GetMapping
    List<Nominee> list(Authentication caller, @PathVariable Long id) {
        return nominees.of(caller, id);
    }

    @PutMapping
    List<Nominee> set(Authentication caller, @PathVariable Long id, @Valid @RequestBody SetNominees request) {
        return nominees.set(caller, id, request.nominees());
    }
}
