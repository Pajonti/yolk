package eu.pajonti.yolk.acquisition.pipeline;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * Strict 11-state Download Finite State Machine governing the acquisition lifecycle.
 */
public enum DownloadState {
    GRABBED,
    DOWNLOADING,
    COMPLETED,
    IMPORT_PENDING,
    IMPORTING,
    IMPORTED,
    FAILED,
    IMPORT_FAILED,
    IMPORT_BLOCKED,
    IMPORT_EXTERNAL,
    IMPORT_HELD;

    private static final Map<DownloadState, Set<DownloadState>> ALLOWED = new EnumMap<>(DownloadState.class);

    static {
        ALLOWED.put(GRABBED, EnumSet.of(DOWNLOADING, COMPLETED, FAILED));
        ALLOWED.put(DOWNLOADING, EnumSet.of(DOWNLOADING, COMPLETED, FAILED));
        ALLOWED.put(COMPLETED, EnumSet.of(IMPORT_PENDING, IMPORTING, IMPORT_FAILED, IMPORT_BLOCKED, IMPORT_HELD, FAILED));
        ALLOWED.put(IMPORT_PENDING, EnumSet.of(IMPORTING, IMPORT_FAILED, IMPORT_BLOCKED, IMPORT_HELD));
        ALLOWED.put(IMPORTING, EnumSet.of(IMPORTED, IMPORT_FAILED, IMPORT_BLOCKED, IMPORT_EXTERNAL, IMPORT_HELD));
        ALLOWED.put(IMPORT_HELD, EnumSet.of(IMPORTING, IMPORT_EXTERNAL, IMPORTED, IMPORT_FAILED, FAILED));
        ALLOWED.put(IMPORT_FAILED, EnumSet.of(IMPORT_PENDING, IMPORTING, FAILED));
        ALLOWED.put(IMPORT_BLOCKED, EnumSet.of(IMPORT_PENDING, IMPORTING, FAILED));
        ALLOWED.put(IMPORT_EXTERNAL, EnumSet.of(IMPORTED, FAILED));
        ALLOWED.put(IMPORTED, EnumSet.of(FAILED)); // only on 1-click Reject Import
        ALLOWED.put(FAILED, EnumSet.of(GRABBED, IMPORT_PENDING));
    }

    public boolean canTransitionTo(DownloadState target) {
        if (target == null) return false;
        if (this == target) return true;
        return ALLOWED.getOrDefault(this, Set.of()).contains(target);
    }

    public boolean isTerminal() {
        return this == IMPORTED || this == IMPORT_EXTERNAL || this == FAILED || this == IMPORT_BLOCKED;
    }

    public static DownloadState parse(String raw) {
        return DownloadState.valueOf(raw.trim().toUpperCase(java.util.Locale.ROOT));
    }
}
