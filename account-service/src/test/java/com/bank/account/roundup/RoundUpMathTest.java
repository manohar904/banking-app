package com.bank.account.roundup;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class RoundUpMathTest {

    @ParameterizedTest
    @CsvSource({
        "12.35, 1.00, 0.65",
        "12.00, 1.00, 0.00",
        "0.01, 1.00, 0.99",
        "12.35, 5.00, 2.65",
        "15.00, 5.00, 0.00",
        "12.35, 10.00, 7.65",
        "99.99, 10.00, 0.01",
    })
    void roundsUpToTheNextWholeMultiple(String amount, String roundTo, String extra) {
        assertThat(RoundUps.extra(new BigDecimal(amount), new BigDecimal(roundTo))).isEqualByComparingTo(extra);
        assertThat(RoundUps.extra(new BigDecimal(amount), new BigDecimal(roundTo)).scale()).isEqualTo(2);
    }
}
