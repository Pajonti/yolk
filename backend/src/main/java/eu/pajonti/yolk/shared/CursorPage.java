package eu.pajonti.yolk.shared;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

/**
 * Keyset pagination envelope avoiding SQL OFFSET degradation on large libraries.
 */
public record CursorPage<T>(
        List<T> items,
        String nextCursor,
        boolean hasMore,
        long totalEstimate
) {
    public static String encodeCursor(String raw) {
        if (raw == null) {
            return null;
        }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    public static String decodeCursor(String encoded) {
        if (encoded == null || encoded.isBlank()) {
            return null;
        }
        try {
            return new String(Base64.getUrlDecoder().decode(encoded), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid pagination cursor");
        }
    }
}
