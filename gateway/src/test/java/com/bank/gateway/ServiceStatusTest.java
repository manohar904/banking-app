package com.bank.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class ServiceStatusTest {

    @Test
    void uptimeIsThePercentOfChecksPassedOrNothingWhenNothingWasChecked() {
        assertThat(ServiceStatus.percent(1440, 1440)).isEqualTo(100.0);
        assertThat(ServiceStatus.percent(1438, 1440)).isEqualTo(99.86);
        assertThat(ServiceStatus.percent(0, 60)).isEqualTo(0.0);
        assertThat(ServiceStatus.percent(70, 60)).isEqualTo(100.0);
        assertThat(ServiceStatus.percent(0, 0)).isNull();
    }
}
