package com.bank.account;

import com.bank.common.ResourceNotFoundException;
import com.bank.common.security.InternalClients;
import java.math.BigDecimal;
import java.util.Map;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

@Slf4j
@Component
public class CustomerServiceClient {

    private record Name(String firstName, String lastName) {
    }

    private final RestClient client;
    /** For calls that wait on an email being sent: Gmail often takes longer than the usual 5 seconds. */
    private final RestClient emailingClient;

    CustomerServiceClient(InternalClients clients, @Value("${bank.services.customer-url}") String baseUrl) {
        this.client = clients.to(baseUrl);
        this.emailingClient = clients.to(baseUrl, InternalClients.SENDS_EMAIL_TIMEOUT);
    }

    public void requireExists(Long customerId) {
        try {
            client.get().uri("/internal/customers/{id}", customerId).retrieve().toBodilessEntity();
        } catch (HttpClientErrorException.NotFound e) {
            throw new ResourceNotFoundException("Customer " + customerId + " not found.");
        }
    }

    /**
     * Has customer-service email the customer a code that confirms a transfer, and answers with where it went,
     * partly hidden. Never log the code.
     */
    public String sendTransferCode(Long customerId, String code, BigDecimal amount, String toAccountNumber,
            int minutes) {
        try {
            SentTo sent = emailingClient.post().uri("/internal/customers/{id}/transfer-codes", customerId)
                    .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                    .body(Map.of("code", code, "amount", amount, "toAccountNumber", toAccountNumber, "minutes", minutes))
                    .retrieve().body(SentTo.class);
            return sent == null ? "your email address" : sent.sentTo();
        } catch (RestClientException e) {
            log.warn("Could not have a transfer code emailed to customer {}: {}", customerId,
                    e.getClass().getSimpleName());
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "The code could not be emailed just now, so nothing was sent. Please try again in a few minutes.");
        }
    }

    private record SentTo(String sentTo) {
    }

    /** The customer's full name, or empty if it can't be had right now. Statements are made without it then. */
    public Optional<String> nameOf(Long customerId) {
        try {
            Name name = client.get().uri("/internal/customers/{id}", customerId).retrieve().body(Name.class);
            return Optional.ofNullable(name).map(found -> (found.firstName() + " " + found.lastName()).strip());
        } catch (RestClientException e) {
            log.warn("Could not look up customer {} for a statement: {}", customerId, e.getClass().getSimpleName());
            return Optional.empty();
        }
    }
}
