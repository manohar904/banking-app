package com.bank.account.report;

import com.bank.account.AccountController;
import com.bank.account.statement.StatementCsv;
import java.nio.charset.StandardCharsets;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** The interest and fee report. Staff only; see SecurityConfig. */
@RestController
@RequiredArgsConstructor
public class InterestAndFeesController {

    private final InterestAndFees report;

    @GetMapping("/api/reports/interest-and-fees")
    public InterestAndFees.Report forYear(@RequestParam int year) {
        return report.forYear(year);
    }

    @GetMapping(value = "/api/reports/interest-and-fees.csv", produces = StatementCsv.CONTENT_TYPE)
    public ResponseEntity<byte[]> csv(@RequestParam int year) {
        return AccountController.asDownload("interest-and-fees-" + year + ".csv", report.csv(year),
                new MediaType("text", "csv", StandardCharsets.UTF_8));
    }
}
