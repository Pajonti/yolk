package eu.pajonti.yolk.audio.tools;

import eu.pajonti.yolk.audio.AudioPlaybackService;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Generates standard FFmpeg FFMETADATA1 files (escaped tags + millisecond [CHAPTER] blocks)
 * and formats/parses timestamps supporting audiobooks > 100 hours (HH:MM:SS).
 */
public final class FfmpegMetadataFormatter {

    private FfmpegMetadataFormatter() {}

    public static String buildFfmetadata(Map<String, String> tags, List<AudioPlaybackService.AudioChapterView> chapters) {
        StringBuilder sb = new StringBuilder();
        sb.append(";FFMETADATA1\n");
        if (tags != null) {
            for (Map.Entry<String, String> e : tags.entrySet()) {
                if (e.getKey() == null || e.getKey().isBlank() || e.getValue() == null || e.getValue().isBlank()) {
                    continue;
                }
                sb.append(escapeKey(e.getKey())).append('=').append(escapeValue(e.getValue())).append('\n');
            }
        }
        if (chapters != null && !chapters.isEmpty()) {
            for (AudioPlaybackService.AudioChapterView ch : chapters) {
                long startMs = Math.max(0L, Math.round(ch.start() * 1000.0));
                long endMs = Math.max(startMs + 1L, Math.round(ch.end() * 1000.0));
                String title = ch.title() == null || ch.title().isBlank() ? "Chapter " + (ch.id() + 1) : ch.title();
                sb.append('\n');
                sb.append("[CHAPTER]\n");
                sb.append("TIMEBASE=1/1000\n");
                sb.append("START=").append(startMs).append('\n');
                sb.append("END=").append(endMs).append('\n');
                sb.append("title=").append(escapeValue(title)).append('\n');
            }
        }
        return sb.toString();
    }

    public static String escapeKey(String raw) {
        return raw.replace("\\", "\\\\")
                .replace("=", "\\=")
                .replace(";", "\\;")
                .replace("#", "\\#")
                .replace("\r", "")
                .replace("\n", "");
    }

    public static String escapeValue(String raw) {
        return raw.replace("\\", "\\\\")
                .replace("=", "\\=")
                .replace(";", "\\;")
                .replace("#", "\\#")
                .replace("\r\n", "\\\n")
                .replace("\r", "\\\n")
                .replace("\n", "\\\n");
    }

    /**
     * Formats seconds into HH:MM:SS (supporting durations > 100 hours, e.g. 125:04:09).
     */
    public static String formatTimestamp(double seconds) {
        long totalSec = Math.max(0L, Math.round(seconds));
        long h = totalSec / 3600;
        long m = (totalSec % 3600) / 60;
        long s = totalSec % 60;
        return String.format(Locale.ROOT, "%02d:%02d:%02d", h, m, s);
    }

    /**
     * Parses HH:MM:SS(.ms) (including >100h), MM:SS(.ms), or plain seconds.
     */
    public static double parseTimestamp(String raw) {
        if (raw == null || raw.isBlank()) {
            return 0.0;
        }
        String trimmed = raw.trim();
        String[] parts = trimmed.split(":");
        try {
            if (parts.length == 3) {
                return Long.parseLong(parts[0]) * 3600.0
                        + Long.parseLong(parts[1]) * 60.0
                        + Double.parseDouble(parts[2]);
            }
            if (parts.length == 2) {
                return Long.parseLong(parts[0]) * 60.0
                        + Double.parseDouble(parts[1]);
            }
            return Double.parseDouble(trimmed);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid timestamp format (expected HH:MM:SS or seconds): " + raw);
        }
    }
}
