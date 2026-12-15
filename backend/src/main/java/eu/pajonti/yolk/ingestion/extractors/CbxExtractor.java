package eu.pajonti.yolk.ingestion.extractors;

import eu.pajonti.yolk.shared.FormatSniffer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.w3c.dom.Document;
import org.w3c.dom.NodeList;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * CBZ/CBR/CB7/CBT extractor:
 * - Natural image sorting (page2.jpg < page10.jpg).
 * - Full ComicInfo.xml support (characters, teams, locations, creators by role, manga/RTL, arcs).
 * - Native ZipFile for CBZ, bsdtar/7zz CLI fallback for CBR/CB7/CBT (ADR-11: zero junrar).
 */
@Component
public class CbxExtractor {

    private static final Logger log = LoggerFactory.getLogger(CbxExtractor.class);
    private static final Set<String> IMAGE_EXTS = Set.of("jpg", "jpeg", "png", "webp", "gif", "bmp");
    private static final Pattern CHUNK_PATTERN = Pattern.compile("(\\d+|\\D+)");

    public static final Comparator<String> NATURAL_ORDER = (a, b) -> {
        Matcher ma = CHUNK_PATTERN.matcher(a.toLowerCase(Locale.ROOT));
        Matcher mb = CHUNK_PATTERN.matcher(b.toLowerCase(Locale.ROOT));
        while (ma.find() && mb.find()) {
            String ca = ma.group();
            String cb = mb.group();
            int cmp;
            if (Character.isDigit(ca.charAt(0)) && Character.isDigit(cb.charAt(0))) {
                String na = ca.replaceFirst("^0+(?!$)", "");
                String nb = cb.replaceFirst("^0+(?!$)", "");
                cmp = Integer.compare(na.length(), nb.length());
                if (cmp == 0) cmp = na.compareTo(nb);
            } else {
                cmp = ca.compareTo(cb);
            }
            if (cmp != 0) return cmp;
        }
        return Integer.compare(a.length(), b.length());
    };

    public ExtractedMetadata extract(Path archivePath, FormatSniffer.DetectedFormat format) {
        ExtractedMetadata meta = new ExtractedMetadata();
        if (format == FormatSniffer.DetectedFormat.CBZ) {
            extractFromZip(archivePath, meta);
        } else {
            extractViaCli(archivePath, meta);
        }
        return meta;
    }

    public static boolean isComicImageEntry(String entryName) {
        if (entryName == null) return false;
        String lower = entryName.toLowerCase(Locale.ROOT);
        if (lower.endsWith("/") || lower.contains("__macosx/") || lower.contains("/._")) {
            return false;
        }
        String fileName = lower.contains("/") ? lower.substring(lower.lastIndexOf('/') + 1) : lower;
        if (fileName.startsWith(".")) return false;
        int dot = fileName.lastIndexOf('.');
        return dot > 0 && IMAGE_EXTS.contains(fileName.substring(dot + 1));
    }

    private void extractFromZip(Path cbzPath, ExtractedMetadata meta) {
        try (ZipFile zip = new ZipFile(cbzPath.toFile())) {
            List<String> imageEntries = new ArrayList<>();
            ZipEntry comicInfoEntry = null;
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry e = entries.nextElement();
                String name = e.getName();
                if (!e.isDirectory() && name.toLowerCase(Locale.ROOT).endsWith("comicinfo.xml")) {
                    comicInfoEntry = e;
                } else if (!e.isDirectory() && isComicImageEntry(name)) {
                    imageEntries.add(name);
                }
            }

            imageEntries.sort(NATURAL_ORDER);
            meta.setPageCount(imageEntries.size());

            if (comicInfoEntry != null) {
                try (InputStream in = zip.getInputStream(comicInfoEntry)) {
                    parseComicInfoXml(in.readNBytes(1024 * 1024), meta);
                }
            }
            if (!imageEntries.isEmpty()) {
                ZipEntry firstImg = zip.getEntry(imageEntries.getFirst());
                if (firstImg != null) {
                    try (InputStream in = zip.getInputStream(firstImg)) {
                        meta.setCoverBytes(in.readNBytes(15 * 1024 * 1024));
                    }
                }
            }
        } catch (Exception e) {
            log.debug("CBZ extraction warning for {}: {}", cbzPath.getFileName(), e.getMessage());
        }
    }

    private void extractViaCli(Path archivePath, ExtractedMetadata meta) {
        Path tmpDir = null;
        try {
            tmpDir = Files.createTempDirectory("yolk-cbx-probe-");
            Process p = new ProcessBuilder("bsdtar", "-xf", archivePath.toAbsolutePath().toString(), "-C", tmpDir.toString())
                    .redirectErrorStream(true)
                    .start();
            if (!p.waitFor(20, TimeUnit.SECONDS) || p.exitValue() != 0) {
                p.destroyForcibly();
                Process p7 = new ProcessBuilder("7zz", "x", "-y", "-o" + tmpDir, archivePath.toAbsolutePath().toString())
                        .redirectErrorStream(true)
                        .start();
                if (!p7.waitFor(20, TimeUnit.SECONDS)) {
                    p7.destroyForcibly();
                    return;
                }
            }
            List<Path> images = new ArrayList<>();
            Path comicInfo = null;
            try (var walk = Files.walk(tmpDir)) {
                for (Path pItem : walk.filter(Files::isRegularFile).toList()) {
                    String rel = tmpDir.relativize(pItem).toString().replace('\\', '/');
                    if (rel.toLowerCase(Locale.ROOT).endsWith("comicinfo.xml")) {
                        comicInfo = pItem;
                    } else if (isComicImageEntry(rel)) {
                        images.add(pItem);
                    }
                }
            }
            Path finalTmp = tmpDir;
            images.sort(Comparator.comparing(f -> finalTmp.relativize(f).toString().replace('\\', '/'), NATURAL_ORDER));
            meta.setPageCount(images.size());
            if (comicInfo != null) {
                parseComicInfoXml(Files.readAllBytes(comicInfo), meta);
            }
            if (!images.isEmpty()) {
                meta.setCoverBytes(Files.readAllBytes(images.getFirst()));
            }
        } catch (Exception e) {
            log.debug("CBR/CB7/CBT extraction warning for {}: {}", archivePath.getFileName(), e.getMessage());
        } finally {
            deleteQuietly(tmpDir);
        }
    }

    public void parseComicInfoXml(byte[] xmlBytes, ExtractedMetadata meta) {
        try {
            Document doc = XmlSafeParser.parseBytes(xmlBytes);
            String title = text(doc, "Title");
            String series = text(doc, "Series");
            String number = text(doc, "Number");
            String volume = text(doc, "Volume");
            String summary = text(doc, "Summary");
            String publisher = text(doc, "Publisher");
            String imprint = text(doc, "Imprint");
            String year = text(doc, "Year");
            String month = text(doc, "Month");
            String day = text(doc, "Day");
            String lang = text(doc, "LanguageISO");
            String manga = text(doc, "Manga");
            String bw = text(doc, "BlackAndWhite");
            String ageRating = text(doc, "AgeRating");

            if (title != null) {
                meta.setTitle(title);
            } else if (series != null) {
                meta.setTitle(number != null ? series + " #" + number : series);
            }
            meta.setSeriesName(series);
            meta.setSeriesPositionStr(number);
            meta.setDescription(summary);
            meta.setPublisher(publisher);
            meta.setLanguage(lang);
            meta.setContentRating(ageRating);
            meta.setAgeRating(parseComicAgeRating(ageRating));
            if (year != null && year.matches("\\d{4}")) {
                meta.setPublishedYear(Integer.parseInt(year));
                String date = year
                        + (month != null && month.matches("\\d{1,2}") ? String.format("-%02d", Integer.parseInt(month)) : "")
                        + (day != null && day.matches("\\d{1,2}") ? String.format("-%02d", Integer.parseInt(day)) : "");
                meta.setPublishedDate(date);
            }

            addCreators(meta, "WRITER", text(doc, "Writer"), true);
            addCreators(meta, "PENCILLER", text(doc, "Penciller"), false);
            addCreators(meta, "INKER", text(doc, "Inker"), false);
            addCreators(meta, "COLORIST", text(doc, "Colorist"), false);
            addCreators(meta, "LETTERER", text(doc, "Letterer"), false);
            addCreators(meta, "COVER_ARTIST", text(doc, "CoverArtist"), false);
            addCreators(meta, "EDITOR", text(doc, "Editor"), false);

            for (String g : ExtractedMetadata.splitCommaValues(text(doc, "Genre"))) meta.addCategory(g);
            for (String t : ExtractedMetadata.splitCommaValues(text(doc, "Tags"))) meta.addTag(t);
            for (String c : ExtractedMetadata.splitCommaValues(text(doc, "Characters"))) meta.addComicCharacter(c);
            for (String tm : ExtractedMetadata.splitCommaValues(text(doc, "Teams"))) meta.addComicTeam(tm);
            for (String loc : ExtractedMetadata.splitCommaValues(text(doc, "Locations"))) meta.addComicLocation(loc);

            boolean isManga = manga != null && manga.toLowerCase(Locale.ROOT).startsWith("yes");
            String direction = (manga != null && manga.toLowerCase(Locale.ROOT).contains("righttoleft")) || isManga ? "RTL" : "LTR";
            boolean isBw = "yes".equalsIgnoreCase(bw);
            Integer volNum = (volume != null && volume.matches("\\d+")) ? Integer.parseInt(volume) : null;

            meta.setComicInfo(new ExtractedMetadata.ComicInfoData(
                    number,
                    volume,
                    volNum,
                    text(doc, "StoryArc"),
                    text(doc, "StoryArcNumber"),
                    text(doc, "AlternateSeries"),
                    text(doc, "AlternateNumber"),
                    imprint,
                    text(doc, "Format"),
                    isBw,
                    isManga,
                    direction,
                    text(doc, "Web"),
                    text(doc, "Notes")
            ));
        } catch (Exception e) {
            log.debug("ComicInfo.xml parse warning: {}", e.getMessage());
        }
    }

    private void addCreators(ExtractedMetadata meta, String role, String raw, boolean alsoAsAuthor) {
        for (String name : ExtractedMetadata.splitCommaValues(raw)) {
            meta.addComicCreator(role, name);
            if (alsoAsAuthor) {
                meta.addAuthor(name);
            }
        }
    }

    private Integer parseComicAgeRating(String raw) {
        if (raw == null) return null;
        String lower = raw.toLowerCase(Locale.ROOT);
        if (lower.contains("18") || lower.contains("adults") || lower.contains("x18") || lower.contains("mature 17")) return 18;
        if (lower.contains("15") || lower.contains("16") || lower.contains("m")) return 16;
        if (lower.contains("teen") || lower.contains("12") || lower.contains("13") || lower.contains("pg")) return 12;
        if (lower.contains("everyone") || lower.contains("all ages") || lower.equals("g")) return 0;
        return null;
    }

    private String text(Document doc, String tag) {
        NodeList list = doc.getElementsByTagName(tag);
        if (list.getLength() == 0) return null;
        String val = list.item(0).getTextContent();
        return val == null || val.isBlank() ? null : val.trim();
    }

    private void deleteQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) return;
        try (var walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (Exception ignored) {
                    // ignore
                }
            });
        } catch (Exception ignored) {
            // ignore
        }
    }
}
