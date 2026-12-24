package com.bank.auth;

import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.MailException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Component;

/** Tells all staff when a colleague is added or approved. Sent in the background; a failure is only logged. */
@Slf4j
@Component
public class StaffMailer {

    private static final int MAX_WAITING = 100;

    private final JavaMailSender mail;
    private final String from;
    private final ThreadPoolExecutor sender = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(MAX_WAITING));

    StaffMailer(JavaMailSender mail, @Value("${bank.password-reset.from}") String from) {
        this.mail = mail;
        this.from = from;
    }

    void tellStaff(List<String> to, String subject, String text) {
        if (from.isBlank() || to.isEmpty()) {
            return;
        }
        try {
            sender.execute(() -> to.forEach(address -> deliver(address, subject, text)));
        } catch (RejectedExecutionException e) {
            log.warn("Too many staff emails are waiting; one was dropped.");
        }
    }

    private void deliver(String to, String subject, String text) {
        SimpleMailMessage message = new SimpleMailMessage();
        message.setFrom(from);
        message.setTo(to);
        message.setSubject(subject);
        message.setText(text);
        try {
            mail.send(message);
        } catch (MailException e) {
            log.warn("A staff email could not be sent: {}", e.getClass().getSimpleName());
        }
    }
}
