package eu.pajonti.yolk.audio;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Negotiates Direct Play vs dynamic FFmpeg HLS transcoding based on codec/container & client capabilities.
 */
public final class AudioCapabilityNegotiator {

    private static final Set<String> ALWAYS_TRANSCODE_FORMATS = Set.of("FLAC", "WMA", "AIFF", "AIF", "ALAC", "AC3", "WAV", "CAF");
    private static final Set<String> HLS_COPY_COMPATIBLE_CODECS = Set.of("aac", "mp3");

    private AudioCapabilityNegotiator() {}

    public record NegotiationDecision(
            String playMethod,     // DIRECT | HLS
            String mimeType,
            boolean canStreamCopyInHls,
            String reason
    ) {}

    public static NegotiationDecision negotiate(
            String fileType,
            String codec,
            List<String> supportedMimeTypes,
            boolean forceDirectPlay,
            boolean forceTranscode
    ) {
        String fmt = fileType == null ? "MP3" : fileType.trim().toUpperCase(Locale.ROOT);
        String normCodec = codec == null ? "" : codec.trim().toLowerCase(Locale.ROOT);
        String mime = mimeTypeForFormat(fmt);
        boolean canCopy = HLS_COPY_COMPATIBLE_CODECS.contains(normCodec) || fmt.equals("MP3") || fmt.equals("M4B") || fmt.equals("M4A") || fmt.equals("AAC");

        if (forceTranscode && !forceDirectPlay) {
            return new NegotiationDecision("HLS", "application/vnd.apple.mpegurl", canCopy, "Client requested forceTranscode");
        }
        if (forceDirectPlay) {
            return new NegotiationDecision("DIRECT", mime, canCopy, "Client requested forceDirectPlay");
        }
        if (ALWAYS_TRANSCODE_FORMATS.contains(fmt) || normCodec.contains("flac") || normCodec.contains("alac") || normCodec.contains("wma") || normCodec.contains("pcm")) {
            return new NegotiationDecision("HLS", "application/vnd.apple.mpegurl", false, "Incompatible codec/container (" + fmt + ") requires HLS AAC transcoding");
        }
        if (supportedMimeTypes != null && !supportedMimeTypes.isEmpty()) {
            boolean accepted = supportedMimeTypes.stream()
                    .filter(s -> s != null && !s.isBlank())
                    .map(s -> s.toLowerCase(Locale.ROOT))
                    .anyMatch(s -> s.equals(mime) || s.equals("audio/*") || (mime.equals("audio/mp4") && s.contains("mp4")));
            if (!accepted) {
                return new NegotiationDecision("HLS", "application/vnd.apple.mpegurl", canCopy, "MIME " + mime + " not listed in client supportedMimeTypes");
            }
        }
        return new NegotiationDecision("DIRECT", mime, canCopy, "Direct Play supported (" + mime + ")");
    }

    public static String mimeTypeForFormat(String fileType) {
        String fmt = fileType == null ? "" : fileType.trim().toUpperCase(Locale.ROOT);
        return switch (fmt) {
            case "M4B", "M4A", "MP4", "AAC" -> "audio/mp4";
            case "MP3" -> "audio/mpeg";
            case "FLAC" -> "audio/flac";
            case "OPUS" -> "audio/opus";
            case "OGG", "OGA" -> "audio/ogg";
            case "WAV" -> "audio/wav";
            case "WEBM", "WEBMA" -> "audio/webm";
            default -> "application/octet-stream";
        };
    }
}
