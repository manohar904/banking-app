package com.bank.customer;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Locale;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.mail.MailException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/**
 * Emails the code that confirms a large transfer, for account-service. Sent straight away rather than through
 * events, so the code never reaches Kafka or the logs, and so the customer is told at once if it could not be
 * sent. Never log the code.
 */
@Component
public class TransferCodeMailer {

    private final JavaMailSender mail;
    private final CustomerRepository customers;
    private final String from;

    TransferCodeMailer(JavaMailSender mail, CustomerRepository customers,
            @Value("${bank.transaction-emails.from}") String from) {
        this.mail = mail;
        this.customers = customers;
        this.from = from;
    }

    /** Answers with where it went, shown to the customer partly hidden, such as "m***@gmail.com". */
    String send(Long customerId, String code, BigDecimal amount, String toAccountNumber, int minutes) {
        if (from.isBlank()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Codes can't be emailed because the bank has no email account set up.");
        }
        Customer customer = customers.findById(customerId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Customer not found."));
        String money = String.format(Locale.ROOT, "%,.2f", amount.setScale(2, RoundingMode.UNNECESSARY));
        SimpleMailMessage message = new SimpleMailMessage();
        message.setFrom(from);
        message.setTo(customer.getEmail());
        message.setSubject("Your code to send " + money + ": " + code);
        message.setText("""
                Hello %s,

                Enter this code in the app to send %s to the account ending %s:

                %s

                It works once, for %d minutes, and only for this transfer. Never give it to anyone, including bank staff.

                If you are not sending this transfer, someone may be in your account: change your password now and tell
                us through Help.
                """.formatted(customer.getFirstName(), money, toAccountNumber.substring(toAccountNumber.length() - 4),
                code, minutes));
        try {
            mail.send(message);
        } catch (MailException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "The code could not be emailed just now. Please try again in a few minutes.");
        }
        return masked(customer.getEmail());
    }

    static String masked(String email) {
        int at = email.indexOf('@');
        return at <= 1 ? "***" + email.substring(Math.max(at, 0)) : email.charAt(0) + "***" + email.substring(at);
    }
}
