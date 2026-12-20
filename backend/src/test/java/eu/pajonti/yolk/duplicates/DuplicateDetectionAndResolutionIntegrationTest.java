package eu.pajonti.yolk.duplicates;

import eu.pajonti.yolk.catalog.LibraryService;
import eu.pajonti.yolk.ingestion.WorkUpsertService;
import eu.pajonti.yolk.ingestion.extractors.ExtractedMetadata;
import eu.pajonti.yolk.jooq.tables.MediaFiles;
import eu.pajonti.yolk.jooq.tables.Works;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.shared.FormatSniffer;
import eu.pajonti.yolk.users.UserService;
import org.jooq.DSLContext;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DuplicateDetectionAndResolutionIntegrationTest {

    static final Path TEMP_ROOT;

    static {
        try {
            TEMP_ROOT = Files.createTempDirectory("yolk-duplicates-test-");
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("yolk.config-dir", () -> TEMP_ROOT.resolve("config").toString());
        r.add("yolk.libraries-dir", () -> TEMP_ROOT.resolve("libraries").toString());
        r.add("yolk.ingest-dir", () -> TEMP_ROOT.resolve("ingest").toString());
        r.add("yolk.downloads-dir", () -> TEMP_ROOT.resolve("downloads").toString());
    }

    @Autowired UserService userService;
    @Autowired LibraryService libraryService;
    @Autowired WorkUpsertService workUpsertService;
    @Autowired DuplicateDetectionService detectionService;
    @Autowired DuplicateResolutionService resolutionService;
    @Autowired @Qualifier("readDsl") DSLContext readDsl;

    YolkPrincipal admin;
    LibraryService.LibraryView library;
    Path libRoot;

    @BeforeAll
    void setup() throws Exception {
        userService.createRootUser("admin", "Admin", "admin@yolk.local", "AdminPass123!");
        var rec = userService.findRecordByUsername("admin").orElseThrow();
        admin = userService.toPrincipal(rec, "sess-dup", YolkPrincipal.AuthSource.COOKIE);

        libRoot = TEMP_ROOT.resolve("libraries/books");
        Files.createDirectories(libRoot);
        library = libraryService.create(new LibraryService.CreateLibraryInput(
                "Books", "BOOK", "BOOK_PER_FILE", "SAFE_COPY_ON_WRITE",
                "book", "BOOK", false, null, null, null, null, null,
                List.of(new LibraryService.CreateRootInput(libRoot.toString(), "ANY", true)),
                null
        ));
    }

    @Test
    void detectsUnionFindGroupsAcrossSignalsDismissesAndResolvesWithMergeAndBackup() throws Exception {
        Path f1 = libRoot.resolve("dune/dune_ed1.epub");
        Path f2 = libRoot.resolve("dune/dune_ed2.mobi");
        Path f3 = libRoot.resolve("other/dune_ed3.pdf");
        Files.createDirectories(f1.getParent());
        Files.createDirectories(f3.getParent());
        Files.write(f1, "EPUB_CONTENT_RICH_VERSION_0001".getBytes(StandardCharsets.UTF_8));
        Files.write(f2, "MOBI_CONTENT_SHORT".getBytes(StandardCharsets.UTF_8));
        Files.write(f3, "PDF_CONTENT_MUCH_LARGER_PAYLOAD_".repeat(50).getBytes(StandardCharsets.UTF_8));

        // Work 1: ISBN-10 + rich metadata
        ExtractedMetadata m1 = new ExtractedMetadata();
        m1.setTitle("Dune");
        m1.addAuthor("Frank Herbert");
        m1.setIsbn10("0441172717"); // converts to 9780441172719!
        m1.setDescription("Arrakis desert planet epic");
        m1.setPublishedYear(1965);
        m1.setPublisher("Chilton");
        String w1 = workUpsertService.upsertFileWork(library.id(), library.roots().getFirst().id(), null,
                f1, "dune/dune_ed1.epub", FormatSniffer.DetectedFormat.EPUB, "EBOOK", "PRIMARY", false, m1);

        // Work 2: ISBN-13 matching Work 1's ISBN-10 + same folder!
        ExtractedMetadata m2 = new ExtractedMetadata();
        m2.setTitle("Dune (Paperback)");
        m2.addAuthor("Frank Herbert");
        m2.setIsbn13("9780441172719");
        String w2 = workUpsertService.upsertFileWork(library.id(), library.roots().getFirst().id(), null,
                f2, "dune/dune_ed2.mobi", FormatSniffer.DetectedFormat.MOBI, "EBOOK", "PRIMARY", false, m2);

        // Work 3: Linked transitively via TITLE_AUTHOR ("Dune" | "Frank Herbert")
        ExtractedMetadata m3 = new ExtractedMetadata();
        m3.setTitle("The Dune");
        m3.addAuthor("Frank Herbert");
        String w3 = workUpsertService.upsertFileWork(library.id(), library.roots().getFirst().id(), null,
                f3, "other/dune_ed3.pdf", FormatSniffer.DetectedFormat.PDF, "EBOOK", "PRIMARY", false, m3);

        var scan = detectionService.rebuildIndex(admin, library.id());
        assertThat(scan.worksIndexed()).isGreaterThanOrEqualTo(3);
        assertThat(scan.openGroupsCount()).isGreaterThanOrEqualTo(1);

        var groups = detectionService.listGroups(admin, library.id(), null, false);
        var duneGroup = groups.stream()
                .filter(g -> g.members().stream().anyMatch(m -> m.workId().equals(w1)))
                .findFirst()
                .orElseThrow();

        // Transitive Union-Find merged all 3 works into 1 cluster!
        assertThat(duneGroup.members()).extracting(DuplicateDetectionService.DuplicateWorkItem::workId)
                .containsExactlyInAnyOrder(w1, w2, w3);
        assertThat(duneGroup.signals()).contains("ISBN", "TITLE_AUTHOR", "SAME_FOLDER");

        // Test dismiss + undismiss
        detectionService.dismissGroup(admin, List.of(w1, w2, w3), "Not duplicates");
        assertThat(detectionService.listGroups(admin, library.id(), null, false)
                .stream().noneMatch(g -> g.groupId().equals(duneGroup.groupId()))).isTrue();
        detectionService.undismissPair(admin, w1, w2);
        assertThat(detectionService.listGroups(admin, library.id(), null, false)
                .stream().anyMatch(g -> g.groupId().equals(duneGroup.groupId()))).isTrue();

        // Preview highest_quality_format -> picks EPUB (w1) over MOBI (w2) and PDF (w3)
        var hqPreview = resolutionService.preview(admin, new DuplicateResolutionService.ResolveRequest(
                List.of(w1, w2, w3), "highest_quality_format", null, true, true));
        assertThat(hqPreview.survivorWorkId()).isEqualTo(w1);

        // Preview largest_file_size -> picks PDF (w3)
        var largePreview = resolutionService.preview(admin, new DuplicateResolutionService.ResolveRequest(
                List.of(w1, w2, w3), "largest_file_size", null, true, true));
        assertThat(largePreview.survivorWorkId()).isEqualTo(w3);

        // Execute MERGE on (w1, w2) -> w1 survives with BOTH files (EPUB + MOBI), backup manifest created!
        var mergeResult = resolutionService.execute(admin, new DuplicateResolutionService.ResolveRequest(
                List.of(w1, w2), "merge", null, true, true), "127.0.0.1", "JUnit");
        assertThat(mergeResult.survivorWorkId()).isEqualTo(w1);
        assertThat(mergeResult.removedWorkIds()).containsExactly(w2);
        assertThat(mergeResult.filesReparented()).isEqualTo(1);
        assertThat(mergeResult.backupDir()).isNotBlank();
        assertThat(Files.isDirectory(Path.of(mergeResult.backupDir()))).isTrue();

        // w1 now owns 2 files; detach the MOBI file into a brand-new work, then re-attach it!
        List<String> w1Files = readDsl.select(MediaFiles.MEDIA_FILES.ID).from(MediaFiles.MEDIA_FILES)
                .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(w1)).fetchInto(String.class);
        assertThat(w1Files).hasSize(2);

        String mobiFileId = readDsl.select(MediaFiles.MEDIA_FILES.ID).from(MediaFiles.MEDIA_FILES)
                .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(w1).and(MediaFiles.MEDIA_FILES.FILE_TYPE.eq("MOBI")))
                .fetchOneInto(String.class);

        var detached = resolutionService.detachFile(admin, mobiFileId,
                new DuplicateResolutionService.DetachFileRequest("Dune Standalone MOBI"), "127.0.0.1", "JUnit");
        assertThat(detached.targetWorkId()).isNotEqualTo(w1);
        assertThat(readDsl.fetchExists(Works.WORKS, Works.WORKS.ID.eq(detached.targetWorkId()))).isTrue();

        var reattached = resolutionService.attachFile(admin, mobiFileId,
                new DuplicateResolutionService.AttachFileRequest(w1, true), "127.0.0.1", "JUnit");
        assertThat(reattached.targetWorkId()).isEqualTo(w1);
        assertThat(reattached.sourceWorkDeleted()).isTrue();
        assertThat(resolutionService.listHistory(admin, 10)).isNotEmpty();
    }
}
