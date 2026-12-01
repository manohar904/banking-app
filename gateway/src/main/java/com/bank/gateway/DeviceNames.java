package com.bank.gateway;

import java.net.InetAddress;

/**
 * Plain names for a browser and for where it connected from, for the list of signed-in devices.
 * Only a rough guide: a browser can claim to be anything, and there is no location lookup.
 */
final class DeviceNames {

    private DeviceNames() {
    }

    /** "Chrome on Windows", "Safari on iPhone", and so on, from the User-Agent header. */
    static String browser(String userAgent) {
        if (userAgent == null || userAgent.isBlank()) {
            return "Unknown browser";
        }
        String browser;
        // Order matters: Edge and Opera also say Chrome, and Chrome also says Safari.
        if (userAgent.contains("Edg/") || userAgent.contains("EdgA/") || userAgent.contains("EdgiOS/")) {
            browser = "Edge";
        } else if (userAgent.contains("OPR/")) {
            browser = "Opera";
        } else if (userAgent.contains("SamsungBrowser/")) {
            browser = "Samsung Internet";
        } else if (userAgent.contains("Firefox/") || userAgent.contains("FxiOS/")) {
            browser = "Firefox";
        } else if (userAgent.contains("Chrome/") || userAgent.contains("CriOS/")) {
            browser = "Chrome";
        } else if (userAgent.contains("Safari/")) {
            browser = "Safari";
        } else {
            browser = "Unknown browser";
        }
        String system;
        if (userAgent.contains("iPhone")) {
            system = "iPhone";
        } else if (userAgent.contains("iPad")) {
            system = "iPad";
        } else if (userAgent.contains("Android")) {
            system = "Android";
        } else if (userAgent.contains("Windows")) {
            system = "Windows";
        } else if (userAgent.contains("Mac OS X") || userAgent.contains("Macintosh")) {
            system = "Mac";
        } else if (userAgent.contains("CrOS")) {
            system = "ChromeOS";
        } else if (userAgent.contains("Linux")) {
            system = "Linux";
        } else {
            return browser;
        }
        return browser + " on " + system;
    }

    /** Which kind of network an address belongs to. */
    static String network(String address) {
        InetAddress parsed;
        try {
            // Only ever an IP address here (from the connection), so this never looks anything up.
            parsed = address == null || address.isBlank() ? null : InetAddress.ofLiteral(address);
        } catch (IllegalArgumentException e) {
            parsed = null;
        }
        if (parsed == null) {
            return "Unknown network";
        }
        byte[] ip = parsed.getAddress();
        int first = ip[0] & 0xff;
        int second = ip.length > 1 ? ip[1] & 0xff : 0;
        if (parsed.isLoopbackAddress() || (ip.length == 4 && first == 172 && second >= 16 && second <= 31)) {
            // 172.16-31 is Docker's own network: the browser on this computer, through the published port.
            return "This computer";
        }
        if (ip.length == 4 && first == 100 && second >= 64 && second <= 127) {
            return "Tailscale";
        }
        if (parsed.isSiteLocalAddress() || parsed.isLinkLocalAddress()
                || (ip.length == 16 && (first & 0xfe) == 0xfc)) {
            return "Local network";
        }
        return "Internet";
    }
}
