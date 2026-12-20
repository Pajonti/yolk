package eu.pajonti.yolk.protocols.bridge;

import eu.pajonti.yolk.ingestion.extractors.XmlSafeParser;
import eu.pajonti.yolk.jooq.tables.KoboSpanMaps;
import eu.pajonti.yolk.shared.KoReaderPartialMd5;
import org.jooq.DSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Analyses EPUB OPF spine documents to compute character-accurate reading percentages
 * and build persistent kobo_span_maps for paragraph-accurate translation between:
 * - Web EPUB CFI (epubcfi(/6/N!/4/M))
 * - Kobo Span location (href + kobo.p.s + contentSourceProgressPercent)
 * - KOReader XPointer (/body/DocFragment[i]/body/p[j])
 * - Hardcover page count
 */
@Service
public class EpubSpineAnalyzer {

    private static final Logger log = LoggerFactory.getLogger(EpubSpineAnalyzer.class);
    private static final Pattern TAG_STRIP = Pattern.compile("<[^>]+>");
    private static final Pattern KOBO_SPAN_ID = Pattern.compile("id=[\"'](kobo\\.(\\d+)\\.(\\d+))[\"']");
    private static final Pattern PARA_TAG = Pattern.compile("<(?:p|div|h[1-6]|li)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern CFI_SPINE_PATTERN = Pattern.compile("epubcfi\\(/6/(\\d+)!(?:/4/(\\d+))?", Pattern.CASE_INSENSITIVE);
    private static final Pattern XPOINTER_PATTERN = Pattern.compile("DocFragment\\[(\\d+)\\](?:/body/[^\\[]*\\[(\\d+)\\])?", Pattern.CASE_INSENSITIVE);
    private static final Pattern KOBO_ID_PARSE = Pattern.compile("kobo\\.(\\d+)\\.(\\d+)");

    public record SpineEntryMap(
            int spineIndex,
            String idref,
            String href,
            int charStart,
            int charEnd,
            int paragraphCount,
            int spanCount
    ) {}

    public record BookSpanMap(
            String mediaFileId,
            String fileHash,
            int totalChars,
            List<SpineEntryMap> spine
    ) {}

    public record TranslatedLocation(
            int spineIndex,
            String href,
            int paragraphIndex,
            String cfi,
            String koboSpanId,
            double contentSourceProgressPercent,
            String koreaderXPointer,
            double globalProgressPercent
    ) {}

    private final DSLContext readDsl;
    private final DSLContext writeDsl;
    private final ObjectMapper objectMapper;

    public EpubSpineAnalyzer(
            @Qualifier("readDsl") DSLContext readDsl,
            @Qualifier("writeDsl") DSLContext writeDsl,
            ObjectMapper objectMapper
    ) {
        this.readDsl = readDsl;
        this.writeDsl = writeDsl;
        this.objectMapper = objectMapper;
    }

    public BookSpanMap getOrBuildSpanMap(String mediaFileId, Path epubPath) {
        try {
            String fileHash = KoReaderPartialMd5.computeSha256(epubPath);
            var existing = readDsl.selectFrom(KoboSpanMaps.KOBO_SPAN_MAPS)
                    .where(KoboSpanMaps.KOBO_SPAN_MAPS.MEDIA_FILE_ID.eq(mediaFileId))
                    .and(KoboSpanMaps.KOBO_SPAN_MAPS.FILE_HASH.eq(fileHash))
                    .fetchOne();
            if (existing != null) {
                return objectMapper.readValue(existing.getSpanMapJson(), BookSpanMap.class);
            }
            BookSpanMap built = analyzeEpub(mediaFileId, fileHash, epubPath);
            String json = objectMapper.writeValueAsString(built);
            String now = Instant.now().toString();
            writeDsl.insertInto(KoboSpanMaps.KOBO_SPAN_MAPS)
                    .set(KoboSpanMaps.KOBO_SPAN_MAPS.ID, UUID.randomUUID().toString())
                    .set(KoboSpanMaps.KOBO_SPAN_MAPS.MEDIA_FILE_ID, mediaFileId)
                    .set(KoboSpanMaps.KOBO_SPAN_MAPS.FILE_HASH, fileHash)
                    .set(KoboSpanMaps.KOBO_SPAN_MAPS.TOTAL_CHARS, built.totalChars())
                    .set(KoboSpanMaps.KOBO_SPAN_MAPS.SPINE_COUNT, built.spine().size())
                    .set(KoboSpanMaps.KOBO_SPAN_MAPS.SPAN_MAP_JSON, json)
                    .set(KoboSpanMaps.KOBO_SPAN_MAPS.CREATED_AT, now)
                    .onConflict(KoboSpanMaps.KOBO_SPAN_MAPS.MEDIA_FILE_ID, KoboSpanMaps.KOBO_SPAN_MAPS.FILE_HASH)
                    .doUpdate()
                    .set(KoboSpanMaps.KOBO_SPAN_MAPS.TOTAL_CHARS, built.totalChars())
                    .set(KoboSpanMaps.KOBO_SPAN_MAPS.SPINE_COUNT, built.spine().size())
                    .set(KoboSpanMaps.KOBO_SPAN_MAPS.SPAN_MAP_JSON, json)
                    .execute();
            return built;
        } catch (Exception e) {
            log.debug("EPUB spine analysis fallback for {}: {}", epubPath, e.getMessage());
            return new BookSpanMap(mediaFileId, "", 1000, List.of(new SpineEntryMap(0, "ch1", "index.xhtml", 0, 1000, 10, 10)));
        }
    }

    public BookSpanMap analyzeEpub(String mediaFileId, String fileHash, Path epubPath) throws IOException {
        List<SpineEntryMap> entries = new ArrayList<>();
        int totalChars = 0;

        try (ZipFile zip = new ZipFile(epubPath.toFile())) {
            String opfPath = resolveOpfPath(zip);
            if (opfPath == null) {
                return new BookSpanMap(mediaFileId, fileHash, 1000, List.of(new SpineEntryMap(0, "ch1", "index.xhtml", 0, 1000, 10, 10)));
            }
            String opfDir = opfPath.contains("/") ? opfPath.substring(0, opfPath.lastIndexOf('/') + 1) : "";
            Document opfDoc = parseZipXml(zip, opfPath);
            Map<String, String> manifestById = new LinkedHashMap<>();
            NodeList items = opfDoc.getElementsByTagName("item");
            for (int i = 0; i < items.getLength(); i++) {
                if (items.item(i) instanceof Element el) {
                    String id = el.getAttribute("id");
                    String href = el.getAttribute("href");
                    if (!id.isBlank() && !href.isBlank()) {
                        manifestById.put(id, href);
                    }
                }
            }

            NodeList itemrefs = opfDoc.getElementsByTagName("itemref");
            int idx = 0;
            for (int i = 0; i < itemrefs.getLength(); i++) {
                if (!(itemrefs.item(i) instanceof Element el)) continue;
                String idref = el.getAttribute("idref");
                String href = manifestById.get(idref);
                if (href == null) continue;
                String fullEntry = normalizeZipPath(opfDir + href);
                ZipEntry ze = zip.getEntry(fullEntry);
                if (ze == null) ze = zip.getEntry(href);
                int chars = 100;
                int paras = 1;
                int spans = 1;
                if (ze != null && ze.getSize() < 16L * 1024 * 1024) {
                    String html = readZipString(zip, ze);
                    String plain = TAG_STRIP.matcher(html).replaceAll(" ").replaceAll("\\s+", " ").trim();
                    chars = Math.max(1, plain.length());
                    int pCount = 0;
                    Matcher pm = PARA_TAG.matcher(html);
                    while (pm.find()) pCount++;
                    paras = Math.max(1, pCount);
                    int sCount = 0;
                    Matcher sm = KOBO_SPAN_ID.matcher(html);
                    while (sm.find()) sCount++;
                    spans = sCount > 0 ? sCount : paras;
                }
                entries.add(new SpineEntryMap(idx++, idref, href, totalChars, totalChars + chars, paras, spans));
                totalChars += chars;
            }
        } catch (Exception e) {
            log.debug("OPF parse error for {}: {}", epubPath, e.getMessage());
        }

        if (entries.isEmpty()) {
            entries.add(new SpineEntryMap(0, "ch1", "index.xhtml", 0, 1000, 10, 10));
            totalChars = 1000;
        }
        return new BookSpanMap(mediaFileId, fileHash, Math.max(1, totalChars), entries);
    }

    public TranslatedLocation fromGlobalPercent(BookSpanMap map, double globalPct) {
        double pct = clampPct(globalPct);
        int targetChar = (int) Math.round((pct / 100.0) * map.totalChars());
        SpineEntryMap doc = map.spine().getFirst();
        for (SpineEntryMap s : map.spine()) {
            if (targetChar <= s.charEnd()) {
                doc = s;
                break;
            }
            doc = s;
        }
        int spanLen = Math.max(1, doc.charEnd() - doc.charStart());
        double localFrac = Math.max(0.0, Math.min(1.0, (targetChar - doc.charStart()) / (double) spanLen));
        int paraIdx = Math.max(0, Math.min(doc.paragraphCount() - 1, (int) Math.floor(localFrac * doc.paragraphCount())));
        return buildTranslated(doc, paraIdx, localFrac * 100.0, pct);
    }

    public TranslatedLocation fromCfi(BookSpanMap map, String cfi, Double fallbackGlobalPct) {
        if (cfi != null && !cfi.isBlank()) {
            Matcher m = CFI_SPINE_PATTERN.matcher(cfi.trim());
            if (m.find()) {
                int spineStep = Integer.parseInt(m.group(1));
                int spineIdx = Math.max(0, Math.min(map.spine().size() - 1, (spineStep / 2) - 1));
                SpineEntryMap doc = map.spine().get(spineIdx);
                int paraIdx = 0;
                if (m.group(2) != null) {
                    int pStep = Integer.parseInt(m.group(2));
                    paraIdx = Math.max(0, Math.min(doc.paragraphCount() - 1, (pStep / 2) - 1));
                }
                double localFrac = doc.paragraphCount() > 1 ? paraIdx / (double) doc.paragraphCount() : 0.0;
                double globalPct = fallbackGlobalPct != null && fallbackGlobalPct > 0
                        ? clampPct(fallbackGlobalPct)
                        : computeGlobalPercent(map, doc, localFrac);
                return buildTranslated(doc, paraIdx, localFrac * 100.0, globalPct);
            }
        }
        return fromGlobalPercent(map, fallbackGlobalPct == null ? 0.0 : fallbackGlobalPct);
    }

    public TranslatedLocation fromKoReaderXPointer(BookSpanMap map, String xpointer, double percentage0to1) {
        double globalPct = clampPct(percentage0to1 <= 1.0 ? percentage0to1 * 100.0 : percentage0to1);
        if (xpointer != null && !xpointer.isBlank()) {
            Matcher m = XPOINTER_PATTERN.matcher(xpointer.trim());
            if (m.find()) {
                int docFrag1Based = Integer.parseInt(m.group(1));
                int spineIdx = Math.max(0, Math.min(map.spine().size() - 1, docFrag1Based - 1));
                SpineEntryMap doc = map.spine().get(spineIdx);
                int paraIdx = m.group(2) != null
                        ? Math.max(0, Math.min(doc.paragraphCount() - 1, Integer.parseInt(m.group(2)) - 1))
                        : 0;
                double localFrac = doc.paragraphCount() > 1 ? paraIdx / (double) doc.paragraphCount() : 0.0;
                double effectiveGlobal = globalPct > 0.0 ? globalPct : computeGlobalPercent(map, doc, localFrac);
                return new TranslatedLocation(
                        doc.spineIndex(), doc.href(), paraIdx,
                        formatCfi(doc.spineIndex(), paraIdx),
                        formatKoboSpan(paraIdx),
                        localFrac * 100.0,
                        xpointer.trim(),
                        effectiveGlobal
                );
            }
        }
        return fromGlobalPercent(map, globalPct);
    }

    public TranslatedLocation fromKoboLocation(
            BookSpanMap map, String href, String koboSpanId, Double contentSourceProgressPct, Double overallPct
    ) {
        SpineEntryMap doc = null;
        if (href != null && !href.isBlank()) {
            String cleanHref = href.contains("#") ? href.substring(0, href.indexOf('#')) : href;
            for (SpineEntryMap s : map.spine()) {
                if (s.href().equalsIgnoreCase(cleanHref) || s.href().endsWith("/" + cleanHref) || cleanHref.endsWith("/" + s.href())) {
                    doc = s;
                    break;
                }
            }
        }
        if (doc == null) {
            return fromGlobalPercent(map, overallPct != null ? overallPct : (contentSourceProgressPct != null ? contentSourceProgressPct : 0.0));
        }

        int paraIdx = 0;
        double localFrac = 0.0;
        if (koboSpanId != null) {
            Matcher m = KOBO_ID_PARSE.matcher(koboSpanId);
            if (m.find()) {
                paraIdx = Math.max(0, Math.min(doc.paragraphCount() - 1, Integer.parseInt(m.group(1)) - 1));
                localFrac = doc.paragraphCount() > 1 ? paraIdx / (double) doc.paragraphCount() : 0.0;
            }
        } else if (contentSourceProgressPct != null) {
            double cPct = contentSourceProgressPct <= 1.0 ? contentSourceProgressPct * 100.0 : contentSourceProgressPct;
            localFrac = Math.max(0.0, Math.min(1.0, cPct / 100.0));
            paraIdx = Math.max(0, Math.min(doc.paragraphCount() - 1, (int) Math.floor(localFrac * doc.paragraphCount())));
        }

        double computedGlobal = computeGlobalPercent(map, doc, localFrac);
        double effectiveGlobal = (overallPct != null && overallPct > 0.0)
                ? clampPct(overallPct <= 1.0 ? overallPct * 100.0 : overallPct)
                : computedGlobal;

        return buildTranslated(doc, paraIdx, localFrac * 100.0, effectiveGlobal);
    }

    public static int toHardcoverPage(Integer totalPages, double globalPercent) {
        int pages = (totalPages != null && totalPages > 0) ? totalPages : 100;
        return Math.max(0, Math.min(pages, (int) Math.round(pages * clampPct(globalPercent) / 100.0)));
    }

    private TranslatedLocation buildTranslated(SpineEntryMap doc, int paraIdx, double localPct, double globalPct) {
        return new TranslatedLocation(
                doc.spineIndex(),
                doc.href(),
                paraIdx,
                formatCfi(doc.spineIndex(), paraIdx),
                formatKoboSpan(paraIdx),
                Math.max(0.0, Math.min(100.0, localPct)),
                formatXPointer(doc.spineIndex(), paraIdx),
                clampPct(globalPct)
        );
    }

    private double computeGlobalPercent(BookSpanMap map, SpineEntryMap doc, double localFrac) {
        double charPos = doc.charStart() + localFrac * Math.max(1, doc.charEnd() - doc.charStart());
        return clampPct((charPos / Math.max(1, map.totalChars())) * 100.0);
    }

    public static String formatCfi(int spineIndex, int paraIndex) {
        return "epubcfi(/6/" + ((spineIndex + 1) * 2) + "!/4/" + ((paraIndex + 1) * 2) + ")";
    }

    public static String formatKoboSpan(int paraIndex) {
        return "kobo." + (paraIndex + 1) + ".1";
    }

    public static String formatXPointer(int spineIndex, int paraIndex) {
        return "/body/DocFragment[" + (spineIndex + 1) + "]/body/p[" + (paraIndex + 1) + "]";
    }

    private static double clampPct(double pct) {
        return Math.max(0.0, Math.min(100.0, pct));
    }

    private static String resolveOpfPath(ZipFile zip) throws Exception {
        ZipEntry container = zip.getEntry("META-INF/container.xml");
        if (container != null) {
            Document doc = parseZipXml(zip, "META-INF/container.xml");
            NodeList roots = doc.getElementsByTagName("rootfile");
            if (roots.getLength() > 0 && roots.item(0) instanceof Element el) {
                String p = el.getAttribute("full-path");
                if (p != null && !p.isBlank()) return p;
            }
        }
        var en = zip.entries();
        while (en.hasMoreElements()) {
            ZipEntry ze = en.nextElement();
            if (!ze.isDirectory() && ze.getName().toLowerCase(Locale.ROOT).endsWith(".opf")) {
                return ze.getName();
            }
        }
        return null;
    }

    private static Document parseZipXml(ZipFile zip, String entryName) throws Exception {
        ZipEntry ze = zip.getEntry(entryName);
        if (ze == null) throw new IOException("Missing ZIP entry: " + entryName);
        try (InputStream in = zip.getInputStream(ze)) {
            return XmlSafeParser.parseBytes(in.readAllBytes());
        }
    }

    private static String readZipString(ZipFile zip, ZipEntry ze) throws IOException {
        try (InputStream in = zip.getInputStream(ze)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String normalizeZipPath(String raw) {
        Deque<String> parts = new ArrayDeque<>();
        for (String p : raw.replace('\\', '/').split("/")) {
            if (p.isEmpty() || ".".equals(p)) continue;
            if ("..".equals(p)) {
                if (!parts.isEmpty()) parts.removeLast();
            } else {
                parts.addLast(p);
            }
        }
        return String.join("/", parts);
    }
}
