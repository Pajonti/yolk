package eu.pajonti.yolk.ingestion.extractors;

import eu.pajonti.yolk.shared.CoverStorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * FFprobe-based audio metadata extractor (REQ-03-02):
 * - Extracts duration, codec, bitrate, sample rate, channels, ID3/MP4/Vorbis/Audible tags & chapters.
 * - Parses OverDrive MediaMarkers XML embedded in MP3 tags.
 * - Smart Track Order sorting for multi-disc/multi-track audiobook folders.
 */
@Component
public class AudioExtractor {

    private static final Logger log = LoggerFactory.getLogger(AudioExtractor.class);
    private static final Pattern DISC_PATTERN = Pattern.compile("(?:disc|disk|cd|part)\\s*0*(\\d+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern TRACK_PATTERN = Pattern.compile("(?:track|ch|chapter|pt)?\\s*0*(\\d+)", Pattern.CASE_INSENSITIVE);

    private final ObjectMapper objectMapper;

    public AudioExtractor(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public ExtractedMetadata extractSingle(Path audioFile) {
        return extractTracks(List.of(audioFile));
    }

    public ExtractedMetadata extractTracks(List<Path> rawTracks) {
        ExtractedMetadata meta = new ExtractedMetadata();
        meta.setCoverSlot(CoverStorageService.CoverSlot.AUDIO);
        if (rawTracks == null || rawTracks.isEmpty()) {
            return meta;
        }

        List<Path> sorted = sortSmartTrackOrder(rawTracks);
        double totalDuration = 0.0;
        List<Map<String, Object>> trackEntries = new ArrayList<>();
        List<Map<String, Object>> chapters = new ArrayList<>();
        boolean probedAny = false;

        for (int i = 0; i < sorted.size(); i++) {
            Path track = sorted.get(i);
            JsonNode probe = runFfprobe(track);
            double trackDur = 0.0;

            if (probe != null) {
                probedAny = true;
                JsonNode format = probe.path("format");
                trackDur = format.path("duration").asDouble(0.0);
                if (i == 0) {
                    applyFormatTags(meta, format.path("tags"), format);
                    applyAudioStreamStats(meta, probe.path("streams"));
                }

                // Embedded FFmpeg chapters
                JsonNode chNode = probe.path("chapters");
                if (chNode.isArray() && !chNode.isEmpty()) {
                    for (JsonNode c : chNode) {
                        double start = totalDuration + c.path("start_time").asDouble(0.0);
                        double end = totalDuration + c.path("end_time").asDouble(0.0);
                        String chTitle = c.path("tags").path("title").asText("Chapter " + (chapters.size() + 1));
                        chapters.add(Map.of("id", chapters.size(), "start", start, "end", end, "title", chTitle));
                    }
                } else {
                    // Check OverDrive MediaMarkers XML tag
                    String markersXml = findTagIgnoreCase(format.path("tags"), "OverDrive MediaMarkers");
                    if (markersXml != null) {
                        parseOverDriveMarkers(markersXml, totalDuration, trackDur, chapters);
                    }
                }
            }

            Map<String, Object> trackMap = new LinkedHashMap<>();
            trackMap.put("index", i);
            trackMap.put("fileName", track.getFileName().toString());
            trackMap.put("startOffset", totalDuration);
            trackMap.put("duration", trackDur);
            trackEntries.add(trackMap);
            totalDuration += trackDur;
        }

        if (probedAny && totalDuration > 0) {
            meta.setDurationSeconds(totalDuration);
        }
        if (chapters.isEmpty() && sorted.size() > 1 && totalDuration > 0) {
            for (Map<String, Object> tr : trackEntries) {
                double st = ((Number) tr.get("startOffset")).doubleValue();
                double d = ((Number) tr.get("duration")).doubleValue();
                String title = stripExtension(String.valueOf(tr.get("fileName")));
                chapters.add(Map.of("id", chapters.size(), "start", st, "end", st + d, "title", title));
            }
        }
        meta.setChapterCount(chapters.size());
        try {
            meta.setChaptersJson(objectMapper.writeValueAsString(chapters));
            meta.setAudioTracksJson(objectMapper.writeValueAsString(trackEntries));
        } catch (Exception ignored) {
            // Keep default []
        }

        // Extract embedded cover art from first track using ffmpeg if available
        if (probedAny) {
            byte[] cover = extractCoverWithFfmpeg(sorted.getFirst());
            if (cover != null && cover.length > 64) {
                meta.setCoverBytes(cover);
            }
        }
        return meta;
    }

    public List<Path> sortSmartTrackOrder(List<Path> tracks) {
        List<Path> copy = new ArrayList<>(tracks);
        copy.sort(Comparator
                .comparingInt(this::extractDiscNumber)
                .thenComparingInt(this::extractTrackNumber)
                .thenComparing(p -> p.toString(), CbxExtractor.NATURAL_ORDER));
        return copy;
    }

    private int extractDiscNumber(Path path) {
        String s = path.toString();
        Matcher m = DISC_PATTERN.matcher(s);
        if (m.find()) {
            try {
                return Integer.parseInt(m.group(1));
            } catch (NumberFormatException ignored) {
                // fallback
            }
        }
        return 1;
    }

    private int extractTrackNumber(Path path) {
        String name = stripExtension(path.getFileName().toString());
        Matcher m = TRACK_PATTERN.matcher(name);
        if (m.find()) {
            try {
                return Integer.parseInt(m.group(1));
            } catch (NumberFormatException ignored) {
                // fallback
            }
        }
        return Integer.MAX_VALUE;
    }

    private void applyFormatTags(ExtractedMetadata meta, JsonNode tags, JsonNode format) {
        if (format.has("bit_rate")) {
            try {
                meta.setBitrate(Integer.parseInt(format.path("bit_rate").asText()));
            } catch (NumberFormatException ignored) {
                // ignore
            }
        }
        if (tags == null || !tags.isObject()) return;

        String album = findTagIgnoreCase(tags, "album");
        String title = findTagIgnoreCase(tags, "title");
        meta.setTitle(album != null ? album : title);
        meta.setSubtitle(findTagIgnoreCase(tags, "subtitle"));
        meta.setDescription(firstNonNull(findTagIgnoreCase(tags, "description"), findTagIgnoreCase(tags, "comment")));
        meta.setPublisher(findTagIgnoreCase(tags, "publisher"));
        meta.setPublishedDate(firstNonNull(findTagIgnoreCase(tags, "date"), findTagIgnoreCase(tags, "year")));
        meta.setLanguage(findTagIgnoreCase(tags, "language"));
        meta.setSeriesName(firstNonNull(findTagIgnoreCase(tags, "series"), findTagIgnoreCase(tags, "mvnm")));
        meta.setSeriesPositionStr(firstNonNull(findTagIgnoreCase(tags, "series-part"), findTagIgnoreCase(tags, "mvin")));

        String author = firstNonNull(findTagIgnoreCase(tags, "album_artist"), findTagIgnoreCase(tags, "artist"));
        for (String a : ExtractedMetadata.splitCommaValues(author)) meta.addAuthor(a);
        String narrator = firstNonNull(findTagIgnoreCase(tags, "composer"), findTagIgnoreCase(tags, "narrator"));
        for (String n : ExtractedMetadata.splitCommaValues(narrator)) meta.addNarrator(n);
        String genre = findTagIgnoreCase(tags, "genre");
        for (String g : ExtractedMetadata.splitCommaValues(genre)) meta.addCategory(g);

        ExtractedMetadata.addIdentifier(meta, findTagIgnoreCase(tags, "asin"));
        ExtractedMetadata.addIdentifier(meta, findTagIgnoreCase(tags, "isbn"));
    }

    private void applyAudioStreamStats(ExtractedMetadata meta, JsonNode streams) {
        if (!streams.isArray()) return;
        for (JsonNode s : streams) {
            if ("audio".equalsIgnoreCase(s.path("codec_type").asText())) {
                meta.setCodec(s.path("codec_name").asText(null));
                if (s.has("sample_rate")) {
                    try {
                        meta.setSampleRate(Integer.parseInt(s.path("sample_rate").asText()));
                    } catch (NumberFormatException ignored) {
                        // ignore
                    }
                }
                if (s.has("channels")) {
                    meta.setChannels(s.path("channels").asInt());
                }
                break;
            }
        }
    }

    private void parseOverDriveMarkers(String xml, double trackOffset, double trackDur, List<Map<String, Object>> out) {
        try {
            Document doc = XmlSafeParser.parseBytes(xml.getBytes(StandardCharsets.UTF_8));
            NodeList markers = doc.getElementsByTagName("Marker");
            List<Double> starts = new ArrayList<>();
            List<String> names = new ArrayList<>();
            for (int i = 0; i < markers.getLength(); i++) {
                if (!(markers.item(i) instanceof Element el)) continue;
                NodeList nameNodes = el.getElementsByTagName("Name");
                NodeList timeNodes = el.getElementsByTagName("Time");
                if (nameNodes.getLength() > 0 && timeNodes.getLength() > 0) {
                    names.add(nameNodes.item(0).getTextContent().trim());
                    starts.add(trackOffset + parseTimestampSeconds(timeNodes.item(0).getTextContent().trim()));
                }
            }
            for (int i = 0; i < starts.size(); i++) {
                double start = starts.get(i);
                double end = (i + 1 < starts.size()) ? starts.get(i + 1) : (trackOffset + trackDur);
                out.add(Map.of("id", out.size(), "start", start, "end", Math.max(start, end), "title", names.get(i)));
            }
        } catch (Exception e) {
            log.debug("OverDrive MediaMarkers parse warning: {}", e.getMessage());
        }
    }

    private double parseTimestampSeconds(String ts) {
        String[] parts = ts.split(":");
        try {
            if (parts.length == 3) {
                return Integer.parseInt(parts[0]) * 3600.0 + Integer.parseInt(parts[1]) * 60.0 + Double.parseDouble(parts[2]);
            }
            if (parts.length == 2) {
                return Integer.parseInt(parts[0]) * 60.0 + Double.parseDouble(parts[1]);
            }
            return Double.parseDouble(ts);
        } catch (NumberFormatException e) {
            return 0.0;
        }
    }

    private JsonNode runFfprobe(Path file) {
        try {
            Process p = new ProcessBuilder(
                    "ffprobe", "-v", "quiet", "-print_format", "json",
                    "-show_format", "-show_streams", "-show_chapters",
                    file.toAbsolutePath().toString()
            ).start();
            byte[] out = p.getInputStream().readAllBytes();
            if (!p.waitFor(10, TimeUnit.SECONDS) || p.exitValue() != 0) {
                p.destroyForcibly();
                return null;
            }
            return objectMapper.readTree(out);
        } catch (Exception e) {
            log.debug("ffprobe unavailable or failed for {}: {}", file.getFileName(), e.getMessage());
            return null;
        }
    }

    private byte[] extractCoverWithFfmpeg(Path file) {
        try {
            Process p = new ProcessBuilder(
                    "ffmpeg", "-v", "quiet", "-i", file.toAbsolutePath().toString(),
                    "-an", "-vcodec", "mjpeg", "-frames:v", "1", "-f", "image2pipe", "-"
            ).start();
            byte[] out = p.getInputStream().readAllBytes();
            if (!p.waitFor(8, TimeUnit.SECONDS) || p.exitValue() != 0) {
                p.destroyForcibly();
                return null;
            }
            return out.length > 64 ? out : null;
        } catch (Exception e) {
            return null;
        }
    }

    private String findTagIgnoreCase(JsonNode tags, String key) {
        if (tags == null || !tags.isObject()) return null;
        String target = key.toLowerCase(Locale.ROOT);
        for (var entry : tags.properties()) {
            if (entry.getKey().toLowerCase(Locale.ROOT).equals(target)) {
                String v = entry.getValue().asText("").trim();
                if (!v.isEmpty()) return v;
            }
        }
        return null;
    }

    private String firstNonNull(String a, String b) {
        return a != null && !a.isBlank() ? a : b;
    }

    private String stripExtension(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }
}
