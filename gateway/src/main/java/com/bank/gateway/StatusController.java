package com.bank.gateway;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** The public status page's data: open to anyone, as it only says which parts are up. */
@RestController
public class StatusController {

    private final ServiceStatus status;

    StatusController(ServiceStatus status) {
        this.status = status;
    }

    @GetMapping("/status.json")
    ResponseEntity<ServiceStatus.View> status() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(status.view());
    }
}
