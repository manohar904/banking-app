package com.bank.account.recurring;

import static org.assertj.core.api.Assertions.assertThat;

import com.bank.account.recurring.RecurringPayments.Every;
import com.bank.account.recurring.RecurringPayments.Found;
import com.bank.account.recurring.RecurringPayments.Payment;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;

class RecurringPaymentRulesTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 12);

    @Test
    void aMonthlyBillWithAmountsThatChangeALittleIsFound() {
        List<Found> found = RecurringPayments.find(List.of(
                pay("111111111111", "2026-09-01", "48.20"),
                pay("111111111111", "2026-10-01", "50.00"),
                pay("111111111111", "2026-11-03", "52.75"),
                pay("111111111111", "2026-12-01", "50.10")), TODAY);

        assertThat(found).hasSize(1);
        Found bill = found.getFirst();
        assertThat(bill.every()).isEqualTo(Every.MONTH);
        assertThat(bill.times()).isEqualTo(4);
        assertThat(bill.typicalAmount()).isEqualByComparingTo("50.10");
        assertThat(bill.lowestAmount()).isEqualByComparingTo("48.20");
        assertThat(bill.highestAmount()).isEqualByComparingTo("52.75");
        assertThat(bill.lastPaidOn()).isEqualTo(LocalDate.of(2026, 12, 1));
        assertThat(bill.nextExpectedOn()).isEqualTo(LocalDate.of(2027, 1, 1));
    }

    @Test
    void weeklyPaymentsAreFoundAndListedMostRecentFirst() {
        List<Found> found = RecurringPayments.find(List.of(
                pay("222222222222", "2026-11-21", "20.00"),
                pay("222222222222", "2026-11-28", "20.00"),
                pay("222222222222", "2026-12-05", "20.00"),
                pay("111111111111", "2026-09-01", "800.00"),
                pay("111111111111", "2026-10-01", "800.00"),
                pay("111111111111", "2026-11-01", "800.00")), TODAY);

        assertThat(found).extracting(Found::toAccountNumber).containsExactly("222222222222", "111111111111");
        assertThat(found.getFirst().every()).isEqualTo(Every.WEEK);
        assertThat(found.getFirst().nextExpectedOn()).isEqualTo(LocalDate.of(2026, 12, 12));
    }

    @Test
    void twoPaymentsAreNotEnough() {
        assertThat(RecurringPayments.find(List.of(
                pay("111111111111", "2026-10-01", "50.00"),
                pay("111111111111", "2026-11-01", "50.00")), TODAY)).isEmpty();
    }

    @Test
    void twoPaymentsOnOneDayCountAsOne() {
        assertThat(RecurringPayments.find(List.of(
                pay("111111111111", "2026-10-01", "25.00"),
                pay("111111111111", "2026-11-01", "25.00"),
                pay("111111111111", "2026-11-01", "25.00"),
                pay("111111111111", "2026-12-01", "50.00")), TODAY)).isEmpty(); // 25, 50, 50: too different
    }

    @Test
    void irregularGapsVeryDifferentAmountsAndStoppedPaymentsAreLeftOut() {
        assertThat(RecurringPayments.find(List.of(
                pay("111111111111", "2026-08-01", "50.00"),
                pay("111111111111", "2026-08-20", "50.00"),
                pay("111111111111", "2026-10-01", "50.00")), TODAY)).isEmpty();
        assertThat(RecurringPayments.find(List.of(
                pay("111111111111", "2026-10-01", "50.00"),
                pay("111111111111", "2026-11-01", "120.00"),
                pay("111111111111", "2026-12-01", "50.00")), TODAY)).isEmpty();
        assertThat(RecurringPayments.find(List.of(
                pay("111111111111", "2026-06-01", "50.00"),
                pay("111111111111", "2026-07-01", "50.00"),
                pay("111111111111", "2026-08-01", "50.00")), TODAY)).isEmpty();
    }

    @Test
    void gapsAreAboutAWeekOrAboutAMonth() {
        assertThat(RecurringPayments.gapKind(5)).isNull();
        assertThat(RecurringPayments.gapKind(6)).isEqualTo(Every.WEEK);
        assertThat(RecurringPayments.gapKind(8)).isEqualTo(Every.WEEK);
        assertThat(RecurringPayments.gapKind(14)).isNull();
        assertThat(RecurringPayments.gapKind(25)).isEqualTo(Every.MONTH);
        assertThat(RecurringPayments.gapKind(35)).isEqualTo(Every.MONTH);
        assertThat(RecurringPayments.gapKind(36)).isNull();
    }

    private static Payment pay(String to, String on, String amount) {
        return new Payment(to, LocalDate.parse(on), new BigDecimal(amount));
    }
}
