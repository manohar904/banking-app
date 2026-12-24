package com.bank.auth;

import com.bank.auth.StaffMembers.StaffMember;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Staff and their colleagues; see StaffMembers. Staff only (SecurityConfig). */
@RestController
@RequestMapping("/api/auth/staff")
@RequiredArgsConstructor
public class StaffController {

    /** The password is shared with the new member of staff securely; they should change it. */
    public record NewStaff(@NotBlank @Email @Size(max = 254) String email,
            @NotBlank @Size(min = 12, max = 72) String password) {
    }

    private final StaffMembers staff;

    @GetMapping
    public List<StaffMember> list() {
        return staff.list();
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public StaffMember add(Authentication caller, @Valid @RequestBody NewStaff request) {
        return staff.add(caller, request.email(), request.password());
    }

    @PostMapping("/{id}/approve")
    public StaffMember approve(Authentication caller, @PathVariable Long id) {
        return staff.approve(caller, id);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void reject(Authentication caller, @PathVariable Long id) {
        staff.reject(caller, id);
    }
}
