package com.bank.customer;

import com.bank.common.data.PersonalDataExport;
import com.bank.common.events.DomainEvents;
import com.bank.common.security.Callers;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * "Download my data": this service's part, for the signed-in customer only. The gateway asks for it last, after the
 * other services answered, so the customer is told about a download only once the rest was gathered.
 * Staff's own notes about the customer are the bank's working notes and are left out; so is who on the staff wrote
 * each Help answer, as in the app.
 */
@RestController
@RequiredArgsConstructor
class MyDataController {

    private final JdbcTemplate jdbc;
    private final DomainEvents events;

    @GetMapping("/api/my-data")
    @Transactional
    public Map<String, List<Map<String, Object>>> myData(Authentication caller) {
        long customer = Callers.customerIdOf(caller);
        Map<String, List<Map<String, Object>>> parts = new PersonalDataExport(jdbc)
                .add("profile", """
                        select id as customer_id, first_name, last_name, email, transaction_emails_enabled,
                               statement_emails_from is not null as statement_emails_enabled,
                               created_at, updated_at
                        from customers where id = ?""", customer)
                .add("help-conversations", """
                        select id, subject, status, opened_by_bank, created_at, updated_at
                        from help_requests where customer_id = ? order by id""", customer)
                .add("help-messages", """
                        select m.request_id as conversation_id,
                               case when m.from_bank then 'the bank' else 'you' end as written_by,
                               m.body as message, m.created_at
                        from help_messages m join help_requests r on r.id = m.request_id
                        where r.customer_id = ? order by m.id""", customer)
                .add("notifications", """
                        select type, title, detail, created_at, read_at
                        from notifications where customer_id = ? order by id""", customer)
                .parts();
        events.record(TransactionMessages.DATA_DOWNLOADED, String.valueOf(customer), Map.of("customerId", customer));
        return parts;
    }
}
