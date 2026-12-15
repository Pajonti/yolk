package eu.pajonti.yolk.ingestion.extractors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Extracts local metadata from sidecar files (metadata.json, metadata.opf, .nfo, desc.txt, reader.txt)
 * and structured library folder/file naming (/Author/Series/Title [ASIN] {Narrator} (YYYY) Vol. X).
 */
@Component
public class SidecarAndPathExtractor {

    private static final Logger log = LoggerFactory.getLogger(SidecarAndPathExtractor.class);

    private static final Pattern ASIN_PATTERN = Pattern.compile("\\[(B0[0-9A-Z]{8})]", Pattern.CASE_INSENSITIVE);
    private static final Pattern NARRATOR_PATTERN = Pattern.compile("\\{([^}]+)}");
    private static final Pattern YEAR_PATTERN = Pattern.compile("(?:\\((\\d{4})\\)|^(\\d{4})\\s*-\\s*)");
    private static final Pattern VOL_PREFIX_PATTERN = Pattern.compile("^(?:(?:Vol\\.?|Volume|Book|Tome|Part|#)\\s*)?(\\d+(?:\\.\\d+)?)\\s*[-–—:]\\s*(.+)$", Pattern.CASE_INSENSITIVE);

    private final ObjectMapper objectMapper;
    private final EpubExtractor epubExtractor;

    public SidecarAndPathExtractor(ObjectMapper objectMapper, EpubExtractor epubExtractor) {
        this.objectMapper = objectMapper;
        this.epubExtractor = epubExtractor;
    }

    public ExtractedMetadata extractSidecarJson(Path dir) {
        ExtractedMetadata meta = new ExtractedMetadata();
        if (dir == null || !Files.isDirectory(dir)) return meta;
        Path jsonPath = dir.resolve("metadata.json");
        if (!Files.isRegularFile(jsonPath)) return meta;
        try {
            JsonNode root = objectMapper.readTree(Files.readString(jsonPath, StandardCharsets.UTF_8));
            meta.setTitle(text(root, "title"));
            meta.setSubtitle(text(root, "subtitle"));
            meta.setDescription(text(root, "description"));
            meta.setPublisher(text(root, "publisher"));
            meta.setPublishedDate(firstNonNull(text(root, "publishedDate"), text(root, "publishedYear")));
            meta.setLanguage(text(root, "language"));
            if (root.path("authors").isArray()) {
                for (JsonNode a : root.path("authors")) meta.addAuthor(a.asText());
            }
            if (root.path("narrators").isArray()) {
                for (JsonNode n : root.path("narrators")) meta.addNarrator(n.asText());
            }
            if (root.path("genres").isArray()) {
                for (JsonNode g : root.path("genres")) meta.addCategory(g.asText());
            }
            if (root.path("tags").isArray()) {
                for (JsonNode t : root.path("tags")) meta.addTag(t.asText());
            }
            if (root.path("series").isArray() && !root.path("series").isEmpty()) {
                String firstSeries = root.path("series").get(0).asText("");
                int hash = firstSeries.indexOf('#');
                if (hash > 0) {
                    meta.setSeriesName(firstSeries.substring(0, hash).trim());
                    meta.setSeriesPositionStr(firstSeries.substring(hash + 1).trim());
                } else {
                    meta.setSeriesName(firstSeries);
                }
            }
            ExtractedMetadata.addIdentifier(meta, text(root, "isbn"));
            ExtractedMetadata.addIdentifier(meta, text(root, "asin"));
        } catch (Exception e) {
            log.debug("metadata.json parse warning in {}: {}", dir, e.getMessage());
        }
        return meta;
    }

    public ExtractedMetadata extractOpfFile(Path dir) {
        ExtractedMetadata meta = new ExtractedMetadata();
        if (dir == null || !Files.isDirectory(dir)) return meta;
        Path opf = dir.resolve("metadata.opf");
        if (!Files.isRegularFile(opf)) return meta;
        try {
            epubExtractor.parseOpfBytes(Files.readAllBytes(opf), meta);
        } catch (Exception e) {
            log.debug("metadata.opf parse warning in {}: {}", dir, e.getMessage());
        }
        return meta;
    }

    public ExtractedMetadata extractTxtFiles(Path dir) {
        ExtractedMetadata meta = new ExtractedMetadata();
        if (dir == null || !Files.isDirectory(dir)) return meta;
        try {
            Path desc = dir.resolve("desc.txt");
            if (Files.isRegularFile(desc)) {
                meta.setDescription(Files.readString(desc, StandardCharsets.UTF_8));
            }
            Path reader = dir.resolve("reader.txt");
            if (Files.isRegularFile(reader)) {
                for (String n : ExtractedMetadata.splitCommaValues(Files.readString(reader, StandardCharsets.UTF_8))) {
                    meta.addNarrator(n);
                }
            }
            for (String coverName : List.of("cover.jpg", "cover.jpeg", "cover.png", "cover.webp", "folder.jpg")) {
                Path c = dir.resolve(coverName);
                if (Files.isRegularFile(c)) {
                    meta.setCoverBytes(Files.readAllBytes(c));
                    break;
                }
            }
        } catch (Exception ignored) {
            // Best effort
        }
        return meta;
    }

    public ExtractedMetadata extractFromFolderStructure(Path rootDir, Path itemPath) {
        ExtractedMetadata meta = new ExtractedMetadata();
        Path rel = (rootDir != null && itemPath.startsWith(rootDir))
                ? rootDir.relativize(itemPath)
                : itemPath.getFileName();

        List<String> parts = new ArrayList<>();
        for (Path p : rel) {
            parts.add(p.toString());
        }
        if (parts.isEmpty()) return meta;

        String rawLeaf = parts.getLast();
        if (Files.isRegularFile(itemPath)) {
            rawLeaf = stripKnownExtension(rawLeaf);
        }

        // Extract [ASIN], {Narrator}, (YYYY) tokens from leaf
        String cleaned = rawLeaf;
        Matcher asinM = ASIN_PATTERN.matcher(cleaned);
        if (asinM.find()) {
            meta.setAsin(asinM.group(1).toUpperCase());
            cleaned = asinM.replaceAll("").trim();
        }
        Matcher narM = NARRATOR_PATTERN.matcher(cleaned);
        if (narM.find()) {
            for (String n : ExtractedMetadata.splitCommaValues(narM.group(1))) {
                meta.addNarrator(n);
            }
            cleaned = narM.replaceAll("").trim();
        }
        Matcher yearM = YEAR_PATTERN.matcher(cleaned);
        if (yearM.find()) {
            String y = yearM.group(1) != null ? yearM.group(1) : yearM.group(2);
            meta.setPublishedYear(Integer.parseInt(y));
            cleaned = yearM.replaceFirst("").trim();
        }

        // Check volume prefix like "01 - Dune" or "Vol. 2 - Dune Messiah"
        Matcher volM = VOL_PREFIX_PATTERN.matcher(cleaned);
        if (volM.matches()) {
            meta.setSeriesPositionStr(volM.group(1));
            cleaned = volM.group(2).trim();
        }

        // Folder depth conventions: /Author/Title or /Author/Series/Title
        if (parts.size() >= 3) {
            meta.addAuthor(parts.get(0));
            meta.setSeriesName(parts.get(1));
        } else if (parts.size() == 2) {
            meta.addAuthor(parts.get(0));
        } else {
            // Single filename "Author - Title"
            int dash = cleaned.indexOf(" - ");
            if (dash > 1 && dash < cleaned.length() - 3) {
                meta.addAuthor(cleaned.substring(0, dash).trim());
                cleaned = cleaned.substring(dash + 3).trim();
            }
        }

        // Subtitle split after remaining " - "
        int subDash = cleaned.indexOf(" - ");
        if (subDash > 1 && subDash < cleaned.length() - 3) {
            meta.setTitle(cleaned.substring(0, subDash).trim());
            meta.setSubtitle(cleaned.substring(subDash + 3).trim());
        } else {
            meta.setTitle(cleaned.isEmpty() ? rawLeaf : cleaned);
        }
        return meta;
    }

    private String stripKnownExtension(String name) {
        if (name.toLowerCase().endsWith(".kepub.epub")) {
            return name.substring(0, name.length() - 11);
        }
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    private String text(JsonNode node, String field) {
        if (!node.has(field) || node.get(field).isNull()) return null;
        String v = node.get(field).asText("").trim();
        return v.isEmpty() ? null : v;
    }

    private String firstNonNull(String a, String b) {
        return a != null && !a.isBlank() ? a : b;
    }
}
