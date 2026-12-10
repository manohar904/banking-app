package com.bank.account.flag;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

class LargeAmountRuleTest {

    private static final BigDecimal LARGE = new BigDecimal("750.00");
    private static final BigDecimal TIMES = new BigDecimal("5");
    private static final BigDecimal MINIMUM = new BigDecimal("200.00");

    private static boolean large(String amount, long earlier, String average) {
        return PaymentFlags.isLarge(new BigDecimal(amount), earlier, average == null ? null : new BigDecimal(average),
                LARGE, TIMES, MINIMUM);
    }

    @Test
    void theLargeAmountIsAlwaysFlagged() {
        assertThat(large("750.00", 0, null)).isTrue();
        assertThat(large("749.99", 0, null)).isFalse();
    }

    @Test
    void manyTimesTheUsualIsFlaggedOnceThereIsEnoughHistoryAndItIsNotTiny() {
        assertThat(large("250.00", 3, "50.00")).isTrue();
        assertThat(large("249.99", 3, "50.00")).isFalse();
        assertThat(large("250.00", 2, "50.00")).as("too little history").isFalse();
        assertThat(large("150.00", 10, "10.00")).as("under the relative minimum").isFalse();
    }
}
