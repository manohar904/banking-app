package com.bank.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class DeviceNamesTest {

    @Test
    void browsersAreNamedEvenThoughMostClaimToBeSeveral() {
        assertThat(DeviceNames.browser("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) "
                + "Chrome/142.0.0.0 Safari/537.36 Edg/142.0.0.0")).isEqualTo("Edge on Windows");
        assertThat(DeviceNames.browser("Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 (KHTML, like Gecko) "
                + "Chrome/142.0.0.0 Mobile Safari/537.36")).isEqualTo("Chrome on Android");
        assertThat(DeviceNames.browser("Mozilla/5.0 (iPhone; CPU iPhone OS 18_6 like Mac OS X) AppleWebKit/605.1.15 "
                + "(KHTML, like Gecko) CriOS/142.0 Mobile/15E148 Safari/604.1")).isEqualTo("Chrome on iPhone");
        assertThat(DeviceNames.browser("Mozilla/5.0 (Macintosh; Intel Mac OS X 15_6) AppleWebKit/605.1.15 "
                + "(KHTML, like Gecko) Version/18.6 Safari/605.1.15")).isEqualTo("Safari on Mac");
        assertThat(DeviceNames.browser("Mozilla/5.0 (X11; Linux x86_64; rv:145.0) Gecko/20100101 Firefox/145.0"))
                .isEqualTo("Firefox on Linux");
        assertThat(DeviceNames.browser("curl/8.9.1")).isEqualTo("Unknown browser");
        assertThat(DeviceNames.browser(null)).isEqualTo("Unknown browser");
    }

    @Test
    void addressesAreNamedByTheKindOfNetwork() {
        assertThat(DeviceNames.network("127.0.0.1")).isEqualTo("This computer");
        assertThat(DeviceNames.network("172.18.0.1")).isEqualTo("This computer");
        assertThat(DeviceNames.network("100.101.102.103")).isEqualTo("Tailscale");
        assertThat(DeviceNames.network("192.168.1.20")).isEqualTo("Local network");
        assertThat(DeviceNames.network("203.0.113.9")).isEqualTo("Internet");
        assertThat(DeviceNames.network("not-an-address")).isEqualTo("Unknown network");
        assertThat(DeviceNames.network("")).isEqualTo("Unknown network");
    }
}
