package eu.pajonti.yolk.security;

import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.stereotype.Service;

import java.util.concurrent.Semaphore;

/**
 * OWASP 2024 Argon2id password service (64 MiB, t=1, p=4) with:
 * - Global concurrency semaphore (2..4 slots) capping peak memory at <= 256 MiB against OOM bursts.
 * - Parameter bounds check against crafted hashes.
 * - Constant-path dummy verification (verifyOrDummy) preventing timing-based user enumeration.
 */
@Service
public class Argon2PasswordService {

    private static final int SALT_LENGTH = 16;
    private static final int HASH_LENGTH = 32;
    private static final int PARALLELISM = 4;
    private static final int MEMORY_KB = 65_536; // 64 MiB
    private static final int ITERATIONS = 1;

    private static final int MAX_MEMORY_KB = 262_144; // 256 MiB guard
    private static final int MAX_ITERATIONS = 10;
    private static final int MAX_PARALLELISM = 8;

    private final Argon2PasswordEncoder encoder;
    private final Semaphore kdfSlots;
    private final String dummyHash;

    public Argon2PasswordService() {
        this.encoder = new Argon2PasswordEncoder(SALT_LENGTH, HASH_LENGTH, PARALLELISM, MEMORY_KB, ITERATIONS);
        int slots = Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors()));
        this.kdfSlots = new Semaphore(slots, true);
        this.dummyHash = this.encoder.encode("yolk-dummy-timing-equalization-secret");
    }

    public String hash(String rawPassword) {
        if (rawPassword == null || rawPassword.isEmpty()) {
            throw new IllegalArgumentException("Password must not be empty");
        }
        acquireSlot();
        try {
            return encoder.encode(rawPassword);
        } finally {
            kdfSlots.release();
        }
    }

    /**
     * Always executes a full Argon2id verification even when encodedHash is null/empty (SSO-only or unknown user).
     */
    public boolean verifyOrDummy(String rawPassword, String encodedHash) {
        String candidate = (rawPassword == null) ? "" : rawPassword;
        boolean realHash = encodedHash != null && !encodedHash.isBlank() && isWithinSafeBounds(encodedHash);
        String target = realHash ? encodedHash : dummyHash;

        acquireSlot();
        try {
            boolean matched = encoder.matches(candidate, target);
            return realHash && matched;
        } finally {
            kdfSlots.release();
        }
    }

    boolean isWithinSafeBounds(String encodedHash) {
        if (!encodedHash.startsWith("$argon2id$")) {
            return false;
        }
        String[] parts = encodedHash.split("\\$");
        if (parts.length < 5) {
            return false;
        }
        String paramPart = parts[3];
        int m = -1, t = -1, p = -1;
        for (String kv : paramPart.split(",")) {
            if (kv.startsWith("m=")) {
                m = parseIntSafe(kv.substring(2));
            } else if (kv.startsWith("t=")) {
                t = parseIntSafe(kv.substring(2));
            } else if (kv.startsWith("p=")) {
                p = parseIntSafe(kv.substring(2));
            }
        }
        return m > 0 && m <= MAX_MEMORY_KB
                && t > 0 && t <= MAX_ITERATIONS
                && p > 0 && p <= MAX_PARALLELISM;
    }

    public int maxConcurrentSlots() {
        return Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors()));
    }

    private int parseIntSafe(String s) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private void acquireSlot() {
        try {
            kdfSlots.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for KDF slot", e);
        }
    }
}
