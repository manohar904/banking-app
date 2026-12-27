package com.bank.customer;

import com.bank.common.ConflictException;
import com.bank.common.security.InternalClients;
import java.time.Duration;
import java.time.YearMonth;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

@Component
public class AccountServiceClient {

    /** One account's statement as a PDF, with the file name to give it. */
    public record Statement(String name, byte[] content) {
    }

    private final RestClient client;
    /** Waits longer: making a PDF for each account takes a while. */
    private final RestClient statements;

    AccountServiceClient(InternalClients clients, @Value("${bank.services.account-url}") String baseUrl) {
        this.client = clients.to(baseUrl);
        this.statements = clients.to(baseUrl, Duration.ofSeconds(30));
    }

    /** The month's statement of each account the customer owns. */
    public List<Statement> statements(Long customerId, YearMonth month) {
        List<Statement> found = statements.get().uri("/internal/customers/{id}/statements?month={month}", customerId, month)
                .retrieve().body(new ParameterizedTypeReference<>() { });
        return found == null ? List.of() : found;
    }

    /** Stops the customer getting new accounts. Refused while they still have any. Safe to repeat. */
    public void retireCustomer(Long customerId) {
        try {
            client.put().uri("/internal/retired-customers/{id}", customerId).retrieve().toBodilessEntity();
        } catch (HttpClientErrorException.Conflict e) {
            throw new ConflictException("A customer who still has accounts cannot be deleted.");
        }
    }
}
