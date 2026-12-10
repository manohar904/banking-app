package com.bank.account.request;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class BillSharesTest {

    @Test
    void anEvenSplitIsTheSameForEveryone() {
        assertThat(MoneyRequestService.shares(new BigDecimal("90.00"), 2, true))
                .containsExactly(new BigDecimal("30.00"), new BigDecimal("30.00"), new BigDecimal("30.00"));
    }

    @Test
    void theAskerTakesTheOddCents() {
        assertThat(MoneyRequestService.shares(new BigDecimal("100.00"), 2, true))
                .containsExactly(new BigDecimal("33.33"), new BigDecimal("33.33"), new BigDecimal("33.34"));
    }

    @Test
    void withoutTheAskerTheFirstPeoplePayACentMore() {
        List<BigDecimal> shares = MoneyRequestService.shares(new BigDecimal("10.02"), 3, false);
        assertThat(shares).containsExactly(new BigDecimal("3.34"), new BigDecimal("3.34"), new BigDecimal("3.34"),
                new BigDecimal("0.00"));
        assertThat(MoneyRequestService.shares(new BigDecimal("10.00"), 3, false))
                .containsExactly(new BigDecimal("3.34"), new BigDecimal("3.33"), new BigDecimal("3.33"),
                        new BigDecimal("0.00"));
    }

    @Test
    void theSharesAlwaysAddUpToTheTotal() {
        for (int cents = 1; cents < 3000; cents += 7) {
            BigDecimal total = BigDecimal.valueOf(cents, 2);
            for (int others = 1; others <= 10; others++) {
                for (boolean me : new boolean[] {true, false}) {
                    if (cents < others + (me ? 1 : 0)) {
                        continue;
                    }
                    assertThat(MoneyRequestService.shares(total, others, me).stream()
                            .reduce(BigDecimal.ZERO, BigDecimal::add)).isEqualByComparingTo(total);
                }
            }
        }
    }

    @Test
    void lessThanACentEachCannotBeSplit() {
        assertThatThrownBy(() -> MoneyRequestService.shares(new BigDecimal("0.02"), 2, true))
                .isInstanceOf(ResponseStatusException.class);
    }
}
