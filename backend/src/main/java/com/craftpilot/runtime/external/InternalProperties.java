package com.craftpilot.runtime.external;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * {@code craftpilot.internal.*}: the switch for {@code launch-research-lg} and the management port its external
 * workers talk to (contract section 2). Off by default. When on, the configuration is validated at startup and the
 * application refuses to start on any problem:
 * <ul>
 *   <li>{@code worker-secret} (service credential) and {@code run-token-key} (HMAC key for run tokens) must be
 *       configured; they have no default value, are at least 32 bytes and must differ;</li>
 *   <li>{@code address} must be a loopback address (first version, contract 9.2).</li>
 * </ul>
 * Error messages name the property, never its value.
 */
@Component
public class InternalProperties {
    public static final String LG_WORKFLOW = "launch-research-lg";
    static final int MIN_SECRET_BYTES = 32;

    private final boolean enabled;
    private final String address;
    private final int port;
    private final byte[] workerSecret;
    private final byte[] runTokenKey;

    public InternalProperties(@Value("${craftpilot.internal.enabled:false}") boolean enabled,
                              @Value("${craftpilot.internal.address:127.0.0.1}") String address,
                              @Value("${craftpilot.internal.port:18081}") int port,
                              @Value("${craftpilot.internal.worker-secret:}") String workerSecret,
                              @Value("${craftpilot.internal.run-token-key:}") String runTokenKey) {
        this.enabled = enabled;
        this.address = address == null ? "" : address.strip();
        this.port = port;
        this.workerSecret = bytes(workerSecret);
        this.runTokenKey = bytes(runTokenKey);
        if (enabled) {
            validate();
        }
    }

    private void validate() {
        require(workerSecret.length > 0, "craftpilot.internal.worker-secret (CRAFTPILOT_INTERNAL_WORKER_SECRET) "
                + "must be configured when craftpilot.internal.enabled=true");
        require(workerSecret.length >= MIN_SECRET_BYTES, "craftpilot.internal.worker-secret must be at least "
                + MIN_SECRET_BYTES + " bytes");
        require(runTokenKey.length > 0, "craftpilot.internal.run-token-key (CRAFTPILOT_INTERNAL_RUN_TOKEN_KEY) "
                + "must be configured when craftpilot.internal.enabled=true");
        require(runTokenKey.length >= MIN_SECRET_BYTES, "craftpilot.internal.run-token-key must be at least "
                + MIN_SECRET_BYTES + " bytes");
        require(!MessageDigest.isEqual(workerSecret, runTokenKey),
                "craftpilot.internal.worker-secret and craftpilot.internal.run-token-key must differ");
        require(port >= 0 && port <= 65535, "craftpilot.internal.port must be between 0 and 65535");
        require(isLoopback(address), "craftpilot.internal.address must be a loopback address "
                + "(127.0.0.1 or ::1) in this version");
    }

    private static boolean isLoopback(String address) {
        if (address.isEmpty()) {
            return false;
        }
        try {
            return InetAddress.getByName(address).isLoopbackAddress();
        } catch (UnknownHostException ex) {
            return false;
        }
    }

    private static void require(boolean ok, String message) {
        if (!ok) {
            throw new IllegalStateException(message);
        }
    }

    private static byte[] bytes(String value) {
        return value == null ? new byte[0] : value.strip().getBytes(StandardCharsets.UTF_8);
    }

    public boolean enabled() {
        return enabled;
    }

    public String address() {
        return address;
    }

    public int port() {
        return port;
    }

    /** Constant-time comparison with the configured service credential; false when the switch is off. */
    public boolean matchesWorkerSecret(String presented) {
        if (!enabled || presented == null || workerSecret.length == 0) {
            return false;
        }
        return MessageDigest.isEqual(workerSecret, presented.getBytes(StandardCharsets.UTF_8));
    }

    byte[] runTokenKey() {
        return runTokenKey.clone();
    }
}
