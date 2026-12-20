package eu.pajonti.yolk.pipelines;

import eu.pajonti.yolk.catalog.LibraryService;
import eu.pajonti.yolk.ingestion.WorkUpsertService;
import eu.pajonti.yolk.ingestion.drop.DropFinalizedEvent;
import eu.pajonti.yolk.ingestion.extractors.ExtractedMetadata;
import eu.pajonti.yolk.jooq.tables.FileChecksums;
import eu.pajonti.yolk.jooq.tables.MediaFiles;
import eu.pajonti.yolk.ops.SettingsRegistry;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.shared.FormatSniffer;
import eu.pajonti.yolk.shared.HardlinkSafeWriter;
import eu.pajonti.yolk.users.UserService;
import org.jooq.DSLContext;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.server.ResponseStatusException;

import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PipelinesAndFixerIntegrationTest {

    static final Path TEMP_ROOT;

    static {
        try {
            TEMP_ROOT = Files.createTempDirectory("yolk-pipelines-test-");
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
    @Autowired KindleEpubFixerService epubFixer;
    @Autowired CalibrePipelineService calibrePipeline;
    @Autowired FileOrganizerService fileOrganizer;
    @Autowired SettingsRegistry settingsRegistry;
    @Autowired ApplicationEventPublisher eventPublisher;
    @Autowired @Qualifier("readDsl") DSLContext readDsl;

    YolkPrincipal admin;
    LibraryService.LibraryView library;
    Path libRoot;

    @BeforeAll
    void setup() throws Exception {
        userService.createRootUser("admin", "Admin", "admin@yolk.local", "AdminPass123!");
        var rec = userService.findRecordByUsername("admin").orElseThrow();
        admin = userService.toPrincipal(rec, "sess-p5", YolkPrincipal.AuthSource.COOKIE);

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
    void kindleEpubFixerRepairsBrokenEpubBreaksHardlinkSafelyAndPreservesChecksumHistory() throws Exception {
        Path downloadsDir = TEMP_ROOT.resolve("downloads");
        Files.createDirectories(downloadsDir);
        Path torrentSeed = downloadsDir.resolve("broken_seed.epub");
        byte[] brokenBytes = buildBrokenEpubBytes();
        Files.write(torrentSeed, brokenBytes);

        Path libFile = libRoot.resolve("incoming/broken_book.epub");
        Files.createDirectories(libFile.getParent());
        Files.createLink(libFile, torrentSeed); // real POSIX hardlink!

        Long seedInodeBefore = HardlinkSafeWriter.readInode(torrentSeed);
        Long libInodeBefore = HardlinkSafeWriter.readInode(libFile);
        assertThat(libInodeBefore).isEqualTo(seedInodeBefore);
        assertThat(HardlinkSafeWriter.linkCount(libFile)).isEqualTo(2);

        ExtractedMetadata meta = new ExtractedMetadata();
        meta.setTitle("Les Misérables");
        meta.addAuthor("Victor Hugo");
        meta.setSeriesName("Classiques");
        meta.setSeriesPositionStr("1");
        meta.setPublishedYear(1862);

        String workId = workUpsertService.upsertFileWork(
                library.id(), library.roots().getFirst().id(), null,
                libFile, "incoming/broken_book.epub",
                FormatSniffer.DetectedFormat.EPUB, "EBOOK", "PRIMARY", false, meta
        );
        String mediaFileId = readDsl.select(MediaFiles.MEDIA_FILES.ID).from(MediaFiles.MEDIA_FILES)
                .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(workId)).fetchOneInto(String.class);

        KindleEpubFixerService.FixResult result = epubFixer.fixMediaFile(
                admin, mediaFileId,
                new KindleEpubFixerService.FixOptions(true, true, true, true),
                "127.0.0.1", "JUnit"
        );

        assertThat(result.modified()).isTrue();
        assertThat(result.brokeHardlink()).isTrue();
        assertThat(result.utf8FixedCount()).isGreaterThan(0);
        assertThat(result.bodyIdFixedCount()).isGreaterThan(0);
        assertThat(result.languageNormalizedCount()).isEqualTo(1);
        assertThat(result.brokenImagesRemoved()).isEqualTo(1);
        assertThat(result.fontsStrippedCount()).isEqualTo(1);
        assertThat(result.scriptsRemovedCount()).isGreaterThan(0);
        assertThat(result.amazonIdsRemovedCount()).isEqualTo(1);
        assertThat(result.backupPath()).isNotBlank();
        assertThat(Files.isRegularFile(Path.of(result.backupPath()))).isTrue();

        // ADR-03: Hardlink broken cleanly, torrent seed completely untouched!
        assertThat(HardlinkSafeWriter.readInode(libFile)).isNotEqualTo(seedInodeBefore);
        assertThat(HardlinkSafeWriter.readInode(torrentSeed)).isEqualTo(seedInodeBefore);
        assertThat(Files.readAllBytes(torrentSeed)).isEqualTo(brokenBytes);

        // Both old & new partialMD5 preserved in file_checksums for KOReader continuity
        List<String> md5s = readDsl.select(FileChecksums.FILE_CHECKSUMS.CHECKSUM)
                .from(FileChecksums.FILE_CHECKSUMS)
                .where(FileChecksums.FILE_CHECKSUMS.MEDIA_FILE_ID.eq(mediaFileId)
                        .and(FileChecksums.FILE_CHECKSUMS.ALGORITHM.eq("KOREADER_MD5")))
                .fetchInto(String.class);
        assertThat(md5s).contains(result.partialMd5Before(), result.partialMd5After());

        // Inspect repaired EPUB content
        try (ZipFile fixedZip = new ZipFile(libFile.toFile())) {
            String opf = new String(fixedZip.getInputStream(fixedZip.getEntry("OEBPS/content.opf")).readAllBytes(), StandardCharsets.UTF_8);
            assertThat(opf).contains("<dc:language>fr</dc:language>");
            assertThat(opf).doesNotContain("B00TESTASIN");
            assertThat(fixedZip.getEntry("OEBPS/fonts/custom.ttf")).isNull();

            String ch1 = new String(fixedZip.getInputStream(fixedZip.getEntry("OEBPS/ch1.xhtml")).readAllBytes(), StandardCharsets.UTF_8);
            assertThat(ch1).startsWith("<?xml version=\"1.0\" encoding=\"utf-8\"?>");
            assertThat(ch1).doesNotContain("missing.png");
            assertThat(ch1).doesNotContain("<script");
            assertThat(ch1).contains("valid.png");
            assertThat(ch1).contains("id=\"p1_dup1\"");
        }
    }

    @Test
    void fileOrganizerRendersTemplatesAndAppliesAtomicMoves() throws Exception {
        String rendered = fileOrganizer.renderTemplatePath(
                "{Author}/<{Series}|Standalone>/{SeriesNumber:2} - {Title}{ ({Year}) }",
                Map.of("Author", "Frank Herbert", "Series", "Dune", "SeriesNumber", "1", "Title", "Dune", "Year", "1965"),
                214
        );
        assertThat(rendered).isEqualTo("Frank Herbert/Dune/01 - Dune (1965)");

        String standalone = fileOrganizer.renderTemplatePath(
                "{Author}/<{Series}|Standalone>/{Title}{ ({Year}) }",
                Map.of("Author", "CON", "Series", "", "Title", "Été Japonais 日本語".repeat(15), "Year", ""),
                64
        );
        assertThat(standalone).startsWith("_CON/Standalone/");
        String lastSeg = standalone.substring(standalone.lastIndexOf('/') + 1);
        assertThat(lastSeg.getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(64);

        Path src = libRoot.resolve("unsorted/dune_raw.epub");
        Files.createDirectories(src.getParent());
        Files.write(src, buildBrokenEpubBytes());

        ExtractedMetadata meta = new ExtractedMetadata();
        meta.setTitle("Dune");
        meta.addAuthor("Frank Herbert");
        meta.setSeriesName("Dune Chronicles");
        meta.setSeriesPositionStr("1");
        meta.setPublishedYear(1965);

        String workId = workUpsertService.upsertFileWork(
                library.id(), library.roots().getFirst().id(), null,
                src, "unsorted/dune_raw.epub",
                FormatSniffer.DetectedFormat.EPUB, "EBOOK", "PRIMARY", false, meta
        );

        var req = new FileOrganizerService.OrganizeRequest(
                "WORK", workId, "{Author}/{Series}/{SeriesNumber:2} - {Title}{ ({Year}) }", false, 214
        );
        var preview = fileOrganizer.preview(admin, req);
        assertThat(preview.plannedChanges()).isEqualTo(1);
        assertThat(preview.conflicts()).isEqualTo(0);
        assertThat(preview.items().getFirst().targetRelPath())
                .isEqualTo("Frank Herbert/Dune Chronicles/01 - Dune (1965).epub");

        var applied = fileOrganizer.apply(admin, req, "127.0.0.1", "JUnit");
        assertThat(applied.movedCount()).isEqualTo(1);
        assertThat(applied.errorCount()).isEqualTo(0);
        assertThat(Files.exists(src)).isFalse();
        assertThat(Files.exists(libRoot.resolve("Frank Herbert/Dune Chronicles/01 - Dune (1965).epub"))).isTrue();

        String updatedRel = readDsl.select(MediaFiles.MEDIA_FILES.REL_PATH)
                .from(MediaFiles.MEDIA_FILES)
                .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(workId))
                .fetchOneInto(String.class);
        assertThat(updatedRel).isEqualTo("Frank Herbert/Dune Chronicles/01 - Dune (1965).epub");
    }

    @Test
    void capabilitiesLists33FormatsAutoConvertQueuesOnDropAndReadOnlyBlocksWrites() throws Exception {
        var caps = calibrePipeline.capabilities();
        assertThat(caps.supportedFormats()).hasSize(33);
        assertThat(caps.targetFormats()).contains("EPUB", "KEPUB", "MOBI", "AZW3", "PDF");

        // READ_ONLY library rejects EPUB fixer
        Path roRoot = TEMP_ROOT.resolve("libraries/readonly");
        Files.createDirectories(roRoot);
        Path roEpub = roRoot.resolve("locked.epub");
        Files.write(roEpub, buildBrokenEpubBytes());
        var roLib = libraryService.create(new LibraryService.CreateLibraryInput(
                "ReadOnly", "BOOK", "BOOK_PER_FILE", "READ_ONLY",
                "lock", "BOOK", false, null, null, null, null, null,
                List.of(new LibraryService.CreateRootInput(roRoot.toString(), "ANY", true)),
                null
        ));
        ExtractedMetadata meta = new ExtractedMetadata();
        meta.setTitle("Locked Book");
        String roWorkId = workUpsertService.upsertFileWork(
                roLib.id(), roLib.roots().getFirst().id(), null,
                roEpub, "locked.epub", FormatSniffer.DetectedFormat.EPUB, "EBOOK", "PRIMARY", false, meta
        );
        String roFileId = readDsl.select(MediaFiles.MEDIA_FILES.ID).from(MediaFiles.MEDIA_FILES)
                .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(roWorkId)).fetchOneInto(String.class);

        assertThatThrownBy(() -> epubFixer.fixMediaFile(admin, roFileId, null, "127.0.0.1", "JUnit"))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("READ_ONLY");

        // Auto-convert on DropFinalizedEvent queues persistent job + cancelJob cancels cleanly
        settingsRegistry.updateBatch(Map.of(
                "convert.auto_convert_enabled", "true",
                "convert.auto_convert_source_formats", "MOBI",
                "convert.auto_convert_target_format", "EPUB"
        ), "admin");

        Path mobiFile = libRoot.resolve("drop_auto.mobi");
        Files.write(mobiFile, "BOOKMOBI_DUMMY".getBytes(StandardCharsets.US_ASCII));
        ExtractedMetadata mobiMeta = new ExtractedMetadata();
        mobiMeta.setTitle("Auto Convert Mobi");
        String mobiWorkId = workUpsertService.upsertFileWork(
                library.id(), library.roots().getFirst().id(), null,
                mobiFile, "drop_auto.mobi", FormatSniffer.DetectedFormat.MOBI, "EBOOK", "PRIMARY", false, mobiMeta
        );

        eventPublisher.publishEvent(new DropFinalizedEvent("drop-1", mobiWorkId, admin.userId()));
        var jobs = calibrePipeline.listJobs(admin, null, null, 20);
        var autoJob = jobs.stream().filter(j -> mobiWorkId.equals(j.workId())).findFirst();
        assertThat(autoJob).isPresent();
        var cancelled = calibrePipeline.cancelJob(admin, autoJob.get().id());
        assertThat(cancelled.status()).isIn("CANCELLED", "FAILED", "COMPLETED");

        settingsRegistry.updateBatch(Map.of("convert.auto_convert_enabled", "false"), "admin");
    }

    private byte[] buildBrokenEpubBytes() throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            zos.putNextEntry(new ZipEntry("mimetype"));
            zos.write("application/epub+zip".getBytes(StandardCharsets.US_ASCII));
            zos.closeEntry();

            zos.putNextEntry(new ZipEntry("META-INF/container.xml"));
            zos.write("""
                    <?xml version="1.0"?>
                    <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                      <rootfiles>
                        <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
                        <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
                      </rootfiles>
                    </container>
                    """.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();

            zos.putNextEntry(new ZipEntry("OEBPS/content.opf"));
            zos.write("""
                    <package xmlns="http://www.idpf.org/2007/opf" version="2.0">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:opf="http://www.idpf.org/2007/opf">
                        <dc:title>Broken Book</dc:title>
                        <dc:language>French</dc:language>
                        <dc:identifier opf:scheme="MOBI-ASIN">B00TESTASIN</dc:identifier>
                      </metadata>
                      <manifest>
                        <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                        <item id="img1" href="images/valid.png" media-type="image/png"/>
                        <item id="f1" href="fonts/custom.ttf" media-type="application/x-font-truetype"/>
                      </manifest>
                      <spine><itemref idref="ch1"/></spine>
                    </package>
                    """.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();

            // Windows-1252 encoded XHTML with empty body id, duplicate IDs, broken img, valid img and script tag
            String brokenXhtml = """
                    <html xmlns="http://www.w3.org/1999/xhtml">
                    <head><title>Chapitre 1 — Café</title><script>alert('xss')</script></head>
                    <body id="">
                      <p id="p1">Premier paragraphe été</p>
                      <p id="p1">Deuxième paragraphe</p>
                      <img src="images/valid.png" alt="ok"/>
                      <img src="images/missing.png" alt="broken"/>
                    </body>
                    </html>
                    """;
            zos.putNextEntry(new ZipEntry("OEBPS/ch1.xhtml"));
            zos.write(brokenXhtml.getBytes(Charset.forName("windows-1252")));
            zos.closeEntry();

            zos.putNextEntry(new ZipEntry("OEBPS/images/valid.png"));
            zos.write(new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47});
            zos.closeEntry();

            zos.putNextEntry(new ZipEntry("OEBPS/fonts/custom.ttf"));
            zos.write(new byte[]{0, 1, 0, 0, 1, 2, 3, 4});
            zos.closeEntry();
        }
        return baos.toByteArray();
    }
}
