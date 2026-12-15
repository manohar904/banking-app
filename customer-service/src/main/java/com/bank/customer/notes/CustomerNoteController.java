package com.bank.customer.notes;

import com.bank.customer.notes.CustomerNotes.NewNote;
import com.bank.customer.notes.CustomerNotes.Note;
import jakarta.validation.Valid;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Staff notes about a customer. Staff only; see SecurityConfig. Each call answers with all the customer's notes. */
@RestController
@RequestMapping("/api/customers/{customerId}/notes")
@RequiredArgsConstructor
public class CustomerNoteController {

    private final CustomerNotes notes;

    @GetMapping
    public List<Note> list(@PathVariable Long customerId) {
        return notes.list(customerId);
    }

    @PostMapping
    public List<Note> add(Authentication caller, @PathVariable Long customerId, @Valid @RequestBody NewNote note) {
        return notes.add(caller, customerId, note);
    }

    @PutMapping("/{noteId}/pinned")
    public List<Note> pin(@PathVariable Long customerId, @PathVariable Long noteId, @RequestParam boolean pinned) {
        return notes.pin(customerId, noteId, pinned);
    }

    @DeleteMapping("/{noteId}")
    public List<Note> remove(@PathVariable Long customerId, @PathVariable Long noteId) {
        return notes.remove(customerId, noteId);
    }
}
