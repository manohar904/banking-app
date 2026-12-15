package com.bank.customer;

import com.bank.customer.dto.CustomerResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.math.BigDecimal;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** For other services. The gateway does not route /internal, and it requires a service token. */
@RestController
@RequestMapping("/internal/customers")
@RequiredArgsConstructor
public class InternalCustomerController {

    /** A code account-service made to confirm a large transfer, and what it is for. */
    public record TransferCode(@NotNull @Pattern(regexp = "\\d{6}") String code,
            @NotNull @DecimalMin("0.01") BigDecimal amount,
            @NotNull @Pattern(regexp = "\\d{12}") String toAccountNumber,
            @Min(1) @Max(60) int minutes) {
    }

    private final CustomerService customerService;
    private final TransferCodeMailer transferCodes;

    @GetMapping("/{id}")
    public CustomerResponse get(@PathVariable Long id) {
        return customerService.get(id);
    }

    /** Emails the customer the code. Answers with where it went, partly hidden. */
    @PostMapping("/{id}/transfer-codes")
    public Map<String, String> sendTransferCode(@PathVariable Long id, @Valid @RequestBody TransferCode request) {
        return Map.of("sentTo", transferCodes.send(id, request.code(), request.amount(), request.toAccountNumber(),
                request.minutes()));
    }
}
