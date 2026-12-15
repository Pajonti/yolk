package eu.pajonti.yolk.metadata;

import eu.pajonti.yolk.catalog.LibraryService;
import eu.pajonti.yolk.ingestion.WorkUpsertService;
import eu.pajonti.yolk.ingestion.extractors.ExtractedMetadata;
import eu.pajonti.yolk.jooq.tables.WorkIdentifiers;
import eu.pajonti.yolk.jooq.tables.Works;
import eu.pajonti.yolk.shared.TextNormalizer;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Physical books catalog & bulk ISBN-10/13 import with checksum validation and deduplication (REQ-01-03).
 */
@Service
public class PhysicalBookAndIsbnService {

    public record CreatePhysicalBookInput(
            String libraryId,
            String title,
            String subtitle,
            List<String> authors,
            String publisher,
            Integer publishedYear,
            String language,
            Integer pageCount,
            String isbn10,
            String isbn13,
            String seriesName,
            String seriesPosition,
            String description
    ) {}

    public record IsbnImportReport(
            int totalParsed,
            int validIsbns,
            int created,
            int skippedDuplicates,
            List<String> invalidEntries,
            List<String> createdWorkIds
    ) {}

    private final DSLContext writeDsl;
    private final DSLContext readDsl;
    private final LibraryService libraryService;
    private final WorkUpsertService workUpsertService;
    private final MetadataAggregatorService aggregatorService;

    public PhysicalBookAndIsbnService(
            @Qualifier("writeDsl") DSLContext writeDsl,
            @Qualifier("readDsl") DSLContext readDsl,
            LibraryService libraryService,
            WorkUpsertService workUpsertService,
            MetadataAggregatorService aggregatorService
    ) {
        this.writeDsl = writeDsl;
        this.readDsl = readDsl;
        this.libraryService = libraryService;
        this.workUpsertService = workUpsertService;
        this.aggregatorService = aggregatorService;
    }

    @Transactional
    public String createPhysicalBook(CreatePhysicalBookInput input) {
        if (input == null || input.libraryId() == null || input.title() == null || input.title().isBlank()) {
            throw new IllegalArgumentException("libraryId and title are required");
        }
        if (libraryService.findRecord(input.libraryId()).isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Library not found");
        }

        String now = Instant.now().toString();
        String workId = UUID.randomUUID().toString();
        String title = TextNormalizer.toCanonicalNfc(input.title());

        writeDsl.insertInto(Works.WORKS)
                .set(Works.WORKS.ID, workId)
                .set(Works.WORKS.UUID, UUID.randomUUID().toString())
                .set(Works.WORKS.LIBRARY_ID, input.libraryId())
                .set(Works.WORKS.MEDIA_MODE, "PHYSICAL")
                .set(Works.WORKS.IS_PHYSICAL, 1)
                .set(Works.WORKS.TITLE, title)
                .set(Works.WORKS.SORT_TITLE, TextNormalizer.titleSortKey(title))
                .set(Works.WORKS.SUBTITLE, input.subtitle())
                .set(Works.WORKS.DESCRIPTION, input.description())
                .set(Works.WORKS.PUBLISHER, input.publisher())
                .set(Works.WORKS.PUBLISHED_YEAR, input.publishedYear())
                .set(Works.WORKS.PAGE_COUNT, input.pageCount())
                .set(Works.WORKS.LANGUAGE, input.language())
                .set(Works.WORKS.IS_MISSING, 0)
                .set(Works.WORKS.ADDED_AT, now)
                .set(Works.WORKS.UPDATED_AT, now)
                .execute();

        ExtractedMetadata meta = new ExtractedMetadata();
        meta.setTitle(title);
        meta.setPublisher(input.publisher());
        meta.setPublishedYear(input.publishedYear());
        meta.setLanguage(input.language());
        meta.setPageCount(input.pageCount());
        meta.setIsbn10(input.isbn10());
        meta.setIsbn13(input.isbn13());
        meta.setSeriesName(input.seriesName());
        meta.setSeriesPositionStr(input.seriesPosition());
        if (input.authors() != null) {
            input.authors().forEach(meta::addAuthor);
        }
        workUpsertService.attachMetadataRelationsOn(writeDsl, workId, meta, now);
        workUpsertService.refreshFtsSummaryColumnsOn(writeDsl, workId);
        return workId;
    }

    public IsbnImportReport importBulkIsbns(String libraryId, String rawInput, boolean enrichOnline) {
        if (libraryService.findRecord(libraryId).isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Library not found");
        }
        List<String> tokens = extractRawTokens(rawInput);
        Set<String> validSet = new LinkedHashSet<>();
        List<String> invalid = new ArrayList<>();

        for (String token : tokens) {
            String clean = token.replaceAll("^=\"|\"$", "").replaceAll("[^0-9Xx]", "").toUpperCase();
            if (isValidIsbn13(clean) || isValidIsbn10(clean)) {
                validSet.add(clean);
            } else if (!clean.isEmpty()) {
                invalid.add(token);
            }
        }

        int created = 0;
        int skipped = 0;
        List<String> createdIds = new ArrayList<>();

        for (String isbn : validSet) {
            boolean duplicate = readDsl.fetchExists(
                    WorkIdentifiers.WORK_IDENTIFIERS,
                    WorkIdentifiers.WORK_IDENTIFIERS.EXTERNAL_ID.eq(isbn)
            );
            if (duplicate) {
                skipped++;
                continue;
            }
            String isbn13 = isbn.length() == 13 ? isbn : null;
            String isbn10 = isbn.length() == 10 ? isbn : null;
            String title = "ISBN " + isbn;
            String workId = createPhysicalBook(new CreatePhysicalBookInput(
                    libraryId, title, null, List.of(), null, null, null, null,
                    isbn10, isbn13, null, null, null
            ));
            if (enrichOnline) {
                List<MetadataCandidate> matches = aggregatorService.searchAll(
                        new MetadataQuery(null, null, isbn, null, "BOOK", null, null), List.of()
                );
                if (!matches.isEmpty()) {
                    aggregatorService.applyCandidateToWork(workId, matches.getFirst(), MetadataAggregatorService.ApplyMode.REPLACE_WHEN_PROVIDED, null);
                }
            }
            created++;
            createdIds.add(workId);
        }

        return new IsbnImportReport(tokens.size(), validSet.size(), created, skipped, invalid, createdIds);
    }

    public static boolean isValidIsbn13(String isbn) {
        if (isbn == null || !isbn.matches("^97[89]\\d{10}$")) return false;
        int sum = 0;
        for (int i = 0; i < 12; i++) {
            int d = isbn.charAt(i) - '0';
            sum += (i % 2 == 0) ? d : d * 3;
        }
        int check = (10 - (sum % 10)) % 10;
        return check == (isbn.charAt(12) - '0');
    }

    public static boolean isValidIsbn10(String isbn) {
        if (isbn == null || !isbn.matches("^\\d{9}[0-9X]$")) return false;
        int sum = 0;
        for (int i = 0; i < 9; i++) {
            sum += (10 - i) * (isbn.charAt(i) - '0');
        }
        char last = isbn.charAt(9);
        sum += (last == 'X') ? 10 : (last - '0');
        return sum % 11 == 0;
    }

    private List<String> extractRawTokens(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        String noBom = raw.replace("\uFEFF", "");
        List<String> out = new ArrayList<>();
        for (String line : noBom.split("[\\r\\n,;\\t]+")) {
            String t = line.trim();
            if (!t.isEmpty() && !t.equalsIgnoreCase("isbn") && !t.equalsIgnoreCase("isbn13")) {
                out.add(t);
            }
        }
        return out;
    }
}
