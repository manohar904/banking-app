package com.bank.gateway;

import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Lets people see where they are signed in and sign other devices out. Handled here rather than in
 * a service because the sessions live in the gateway. More specific than ApiProxyController's /api/**,
 * so these paths are never forwarded.
 */
@RestController
public class SignedInDevicesController {

    private final SignedInDevices devices;

    SignedInDevicesController(SignedInDevices devices) {
        this.devices = devices;
    }

    @GetMapping("/api/auth/devices")
    List<SignedInDevices.DeviceView> list(@AuthenticationPrincipal SignedInUser user, HttpServletRequest request) {
        return devices.list(user, request);
    }

    @DeleteMapping("/api/auth/devices/{deviceId}")
    ResponseEntity<?> signOut(@AuthenticationPrincipal SignedInUser user, @PathVariable String deviceId,
            HttpServletRequest request) {
        if (Objects.equals(deviceId, SignedInDevices.currentDevice(request))) {
            return problem(HttpStatus.BAD_REQUEST, "This is the device you are using. Use Sign out instead.");
        }
        if (!devices.signOut(user, deviceId)) {
            // Also the answer for another person's device, so device ids reveal nothing.
            return problem(HttpStatus.NOT_FOUND, "That device is no longer signed in.");
        }
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/api/auth/devices/sign-out-others")
    Map<String, Integer> signOutOthers(@AuthenticationPrincipal SignedInUser user, HttpServletRequest request) {
        return Map.of("signedOut", devices.signOutOthers(user, request));
    }

    private static ResponseEntity<ProblemDetail> problem(HttpStatus status, String detail) {
        return ResponseEntity.status(status).body(ProblemDetail.forStatusAndDetail(status, detail));
    }
}
