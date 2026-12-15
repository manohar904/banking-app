package com.bank.account.dashboard;

import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** The bank at a glance. Staff only; see SecurityConfig. */
@RestController
@RequiredArgsConstructor
public class StaffDashboardController {

    private final StaffDashboard dashboard;

    @GetMapping("/api/dashboard")
    public StaffDashboard.Figures figures() {
        return dashboard.figures();
    }
}
