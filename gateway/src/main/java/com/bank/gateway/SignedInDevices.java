package com.bank.gateway;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.session.Session;
import org.springframework.session.SessionRepository;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * Where each person is signed in, so they can see it and sign a lost or unknown device out.
 *
 * <p>Each sign-in gets a device id, kept in Redis next to the sessions under bank:devices:{userId}
 * with the session it belongs to. The session id itself is the key to someone's account, so it never
 * leaves the gateway: the browser only ever sees device ids. A device whose session has ended (signed
 * out, or 30 minutes unused) is dropped the next time the list is read.
 */
@Component
public class SignedInDevices {

    /** The session attribute naming this session's device. */
    static final String DEVICE = SignedInDevices.class.getName() + ".DEVICE";
    private static final String KEY = "bank:devices:";
    /** Only a safety net for a list nobody reads again: entries are checked against sessions anyway. */
    private static final Duration KEEP_LIST_FOR = Duration.ofDays(30);

    /** What is stored for one device. */
    record Device(String sessionId, String browser, String address, Instant signedInAt) {
    }

    /** What the browser is shown about one device. */
    record DeviceView(String id, String browser, String network, String address, Instant signedInAt,
            Instant lastSeenAt, boolean current) {
    }

    private final StringRedisTemplate redis;
    private final SessionRepository<? extends Session> sessions;
    private final JsonMapper json;

    private final NewDeviceCheck newDeviceCheck;

    SignedInDevices(StringRedisTemplate redis, SessionRepository<? extends Session> sessions, JsonMapper json,
            NewDeviceCheck newDeviceCheck) {
        this.redis = redis;
        this.sessions = sessions;
        this.json = json;
        this.newDeviceCheck = newDeviceCheck;
    }

    /** Called once a session is signed in, after its id has changed for the sign-in. */
    void signedIn(HttpServletRequest request, HttpServletResponse response, SignedInUser user) {
        register(request, user, Instant.now());
        newDeviceCheck.signedIn(request, response, user);
    }

    private String register(HttpServletRequest request, SignedInUser user, Instant signedInAt) {
        HttpSession session = request.getSession();
        String deviceId = UUID.randomUUID().toString();
        session.setAttribute(DEVICE, deviceId);
        Device device = new Device(session.getId(), DeviceNames.browser(request.getHeader(HttpHeaders.USER_AGENT)),
                request.getRemoteAddr(), signedInAt);
        String key = KEY + user.userId();
        redis.opsForHash().put(key, deviceId, json.writeValueAsString(device));
        redis.expire(key, KEEP_LIST_FOR);
        return deviceId;
    }

    /** Called when someone signs out, so the device leaves the list straight away. */
    void signedOut(HttpServletRequest request, SignedInUser user) {
        HttpSession session = request.getSession(false);
        if (session != null && session.getAttribute(DEVICE) instanceof String deviceId) {
            redis.opsForHash().delete(KEY + user.userId(), deviceId);
        }
    }

    /** The user's devices, most recently used first. */
    List<DeviceView> list(SignedInUser user, HttpServletRequest request) {
        String current = currentDevice(request);
        if (current == null) {
            // Signed in before devices were recorded: this one is added now, the others when they next sign in.
            current = register(request, user, Instant.ofEpochMilli(request.getSession().getCreationTime()));
        }
        List<DeviceView> devices = new ArrayList<>();
        for (Map.Entry<String, Device> entry : stored(user.userId()).entrySet()) {
            Device device = entry.getValue();
            Session session = sessions.findById(device.sessionId());
            if (session == null) {
                redis.opsForHash().delete(KEY + user.userId(), entry.getKey());
                continue;
            }
            devices.add(new DeviceView(entry.getKey(), device.browser(), DeviceNames.network(device.address()),
                    device.address(), device.signedInAt(), session.getLastAccessedTime(),
                    entry.getKey().equals(current)));
        }
        devices.sort(Comparator.comparing(DeviceView::current).reversed()
                .thenComparing(DeviceView::lastSeenAt, Comparator.reverseOrder()));
        return devices;
    }

    /** Signs one of the user's devices out. False if the user has no such device. */
    boolean signOut(SignedInUser user, String deviceId) {
        Device device = stored(user.userId()).get(deviceId);
        if (device == null) {
            return false;
        }
        sessions.deleteById(device.sessionId());
        redis.opsForHash().delete(KEY + user.userId(), deviceId);
        return true;
    }

    /** Signs out every device of the user except the one making this request. Returns how many. */
    int signOutOthers(SignedInUser user, HttpServletRequest request) {
        String current = currentDevice(request);
        int signedOut = 0;
        for (String deviceId : stored(user.userId()).keySet()) {
            if (!deviceId.equals(current) && signOut(user, deviceId)) {
                signedOut++;
            }
        }
        return signedOut;
    }

    /** Ends every session of someone whose staff role changed, so the old one stops counting at once. */
    void signOutEverywhere(long userId) {
        stored(userId).values().forEach(device -> sessions.deleteById(device.sessionId()));
        redis.delete(KEY + userId);
    }

    static String currentDevice(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        return session != null && session.getAttribute(DEVICE) instanceof String id ? id : null;
    }

    private Map<String, Device> stored(long userId) {
        Map<String, Device> devices = new java.util.LinkedHashMap<>();
        redis.<String, String>opsForHash().entries(KEY + userId)
                .forEach((id, value) -> devices.put(id, json.readValue(value, Device.class)));
        return devices;
    }
}
