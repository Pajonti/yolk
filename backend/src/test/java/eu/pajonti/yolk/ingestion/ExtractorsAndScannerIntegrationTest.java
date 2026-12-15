package eu.pajonti.yolk.ingestion;

import eu.pajonti.yolk.catalog.LibraryService;
import eu.pajonti.yolk.ingestion.extractors.CbxExtractor;
import eu.pajonti.yolk.ingestion.extractors.EpubExtractor;
import eu.pajonti.yolk.ingestion.extractors.ExtractedMetadata;
import eu.pajonti.yolk.ingestion.extractors.Fb2Extractor;
import eu.pajonti.yolk.ingestion.extractors.PdfExtractor;
import eu.pajonti.yolk.jooq.tables.ComicMetadata;
import eu.pajonti.yolk.jooq.tables.FileChecksums;
import eu.pajonti.yolk.jooq.tables.MediaFiles;
import eu.pajonti.yolk.jooq.tables.Works;
import eu.pajonti.yolk.shared.FormatSniffer;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDDocumentInformation;
import org.apache.pdfbox.pdmodel.PDPage;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.server.ResponseStatusException;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
class ExtractorsAndScannerIntegrationTest {

    @TempDir
    static Path tempRoot;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("yolk.config-dir", () -> tempRoot.resolve("config").toAbsolutePath().toString());
        registry.add("yolk.libraries-dir", () -> tempRoot.resolve("libraries").toAbsolutePath().toString());
        registry.add("yolk.ingest-dir", () -> tempRoot.resolve("ingest").toAbsolutePath().toString());
        registry.add("yolk.downloads-dir", () -> tempRoot.resolve("downloads").toAbsolutePath().toString());
        registry.add("yolk.auth.argon2-memory-kib", () -> 4096);
    }

    @Autowired
    private LibraryService libraryService;

    @Autowired
    private LibraryScannerService scannerService;

    @Autowired
    private HybridWatcherService watcherService;

    @Autowired
    private EpubExtractor epubExtractor;

    @Autowired
    private PdfExtractor pdfExtractor;

    @Autowired
    private CbxExtractor cbxExtractor;

    @Autowired
    private Fb2Extractor fb2Extractor;

    @Autowired
    @Qualifier("readDsl")
    private DSLContext readDsl;

    @Test
    void extractsAllFormatsScansIncrementallyReconcilesMovesAndConfinesBrowser() throws Exception {
        Path libDir = tempRoot.resolve("libraries/main");
        Files.createDirectories(libDir);
        Files.createDirectories(tempRoot.resolve("ingest"));
        Files.createDirectories(tempRoot.resolve("downloads"));

        byte[] samplePng = createPngBytes(300, 450, new Color(4, 120, 87));

        // 1. Create valid EPUB3 fixture
        Path epubFile = libDir.resolve("Frank Herbert/Dune.epub");
        Files.createDirectories(epubFile.getParent());
        writeSampleEpub(epubFile, "Dune", "Frank Herbert", "Cycle de Dune", "1", "9780441172719", samplePng);

        ExtractedMetadata epubMeta = epubExtractor.extract(epubFile);
        assertThat(epubMeta.getTitle()).isEqualTo("Dune");
        assertThat(epubMeta.getAuthors()).contains("Frank Herbert");
        assertThat(epubMeta.getSeriesName()).isEqualTo("Cycle de Dune");
        assertThat(epubMeta.getSeriesPositionNum()).isEqualTo(1.0);
        assertThat(epubMeta.getIsbn13()).isEqualTo("9780441172719");
        assertThat(epubMeta.getCoverBytes()).isNotEmpty();

        // 2. Create valid PDF fixture via PDFBox
        Path pdfFile = libDir.resolve("Spec.pdf");
        writeSamplePdf(pdfFile, "Architecture Yolk", "Équipe Yolk");
        ExtractedMetadata pdfMeta = pdfExtractor.extract(pdfFile);
        assertThat(pdfMeta.getTitle()).isEqualTo("Architecture Yolk");
        assertThat(pdfMeta.getPageCount()).isEqualTo(2);
        assertThat(pdfMeta.getCoverBytes()).isNotEmpty();

        // 3. Create valid Manga CBZ fixture with ComicInfo.xml
        Path cbzFile = libDir.resolve("Akira_01.cbz");
        writeSampleCbz(cbzFile, samplePng);
        ExtractedMetadata cbzMeta = cbxExtractor.extract(cbzFile, FormatSniffer.DetectedFormat.CBZ);
        assertThat(cbzMeta.getTitle()).isEqualTo("Akira");
        assertThat(cbzMeta.getPageCount()).isEqualTo(2);
        assertThat(cbzMeta.getComicInfo()).isNotNull();
        assertThat(cbzMeta.getComicInfo().manga()).isTrue();
        assertThat(cbzMeta.getComicInfo().readingDirection()).isEqualTo("RTL");

        // 4. Create valid FB2 fixture
        Path fb2File = libDir.resolve("Solaris.fb2");
        writeSampleFb2(fb2File, samplePng);
        ExtractedMetadata fb2Meta = fb2Extractor.extract(fb2File);
        assertThat(fb2Meta.getTitle()).isEqualTo("Solaris");
        assertThat(fb2Meta.getAuthors()).contains("Stanisław Lem");
        assertThat(fb2Meta.getCoverBytes()).isNotEmpty();

        // 5. Confined directory browser allows /libraries and blocks /etc
        assertThat(libraryService.browseConfinedDirectory(tempRoot.resolve("libraries").toString()))
                .extracting(LibraryService.DirectoryEntry::name)
                .contains("main");
        assertThatThrownBy(() -> libraryService.browseConfinedDirectory("/etc"))
                .isInstanceOf(ResponseStatusException.class);

        // 6. Create library and run full scan
        LibraryService.LibraryView lib = libraryService.create(new LibraryService.CreateLibraryInput(
                "Médiathèque Principale", "MIXED", "BOOK_PER_FILE", "SAFE_COPY_ON_WRITE",
                null, null, true, null, null, List.of(), List.of(), List.of(),
                List.of(new LibraryService.CreateRootInput(libDir.toString(), "ANY", true)),
                List.of()
        ));

        LibraryScannerService.ScanSummary firstScan = scannerService.scanLibrarySync(lib.id(), false, null);
        assertThat(firstScan.addedOrUpdated()).isEqualTo(4);
        assertThat(firstScan.markedMissing()).isZero();

        String duneWorkId = readDsl.select(Works.WORKS.ID)
                .from(Works.WORKS)
                .where(Works.WORKS.TITLE.eq("Dune"))
                .fetchOne(0, String.class);
        assertThat(duneWorkId).isNotBlank();

        // Verify partialMD5 checksums recorded & ComicMetadata persisted
        Integer checksumCount = readDsl.selectCount().from(FileChecksums.FILE_CHECKSUMS).fetchOne(0, Integer.class);
        assertThat(checksumCount).isGreaterThanOrEqualTo(4);
        Integer mangaCount = readDsl.selectCount().from(ComicMetadata.COMIC_METADATA)
                .where(ComicMetadata.COMIC_METADATA.IS_MANGA.eq(1)).fetchOne(0, Integer.class);
        assertThat(mangaCount).isEqualTo(1);

        // 7. Second incremental scan skips all 4 unchanged files
        LibraryScannerService.ScanSummary secondScan = scannerService.scanLibrarySync(lib.id(), false, null);
        assertThat(secondScan.skippedUnchanged()).isEqualTo(4);
        assertThat(secondScan.addedOrUpdated()).isZero();

        // 8. Move/rename EPUB on disk -> scanner reconciles preserving exact same workId!
        Path movedEpub = libDir.resolve("Frank Herbert/Dune_Renamed.epub");
        Files.move(epubFile, movedEpub);
        LibraryScannerService.ScanSummary moveScan = scannerService.scanLibrarySync(lib.id(), false, null);
        assertThat(moveScan.movedReconciled()).isEqualTo(1);
        assertThat(moveScan.markedMissing()).isZero();

        String duneWorkIdAfterMove = readDsl.select(MediaFiles.MEDIA_FILES.WORK_ID)
                .from(MediaFiles.MEDIA_FILES)
                .where(MediaFiles.MEDIA_FILES.FILE_NAME.eq("Dune_Renamed.epub"))
                .fetchOne(0, String.class);
        assertThat(duneWorkIdAfterMove).isEqualTo(duneWorkId);

        // 9. Delete FB2 on disk -> marked is_missing=1 without destroying work
        Files.delete(fb2File);
        LibraryScannerService.ScanSummary missingScan = scannerService.scanLibrarySync(lib.id(), false, null);
        assertThat(missingScan.markedMissing()).isEqualTo(1);
        Integer solarisMissing = readDsl.select(Works.WORKS.IS_MISSING)
                .from(Works.WORKS)
                .where(Works.WORKS.TITLE.eq("Solaris"))
                .fetchOne(0, Integer.class);
        assertThat(solarisMissing).isEqualTo(1);

        // 10. External NAS webhook ingests a new file surgically
        Path webhookEpub = libDir.resolve("Frank Herbert/Dune Messiah.epub");
        writeSampleEpub(webhookEpub, "Dune Messiah", "Frank Herbert", "Cycle de Dune", "2", "9780441172696", samplePng);
        Map<String, Object> webhookRes = watcherService.handleExternalWebhook(
                new HybridWatcherService.WatcherNotification(webhookEpub.toString(), "CREATED", lib.id())
        );
        assertThat(webhookRes).containsEntry("handled", true);
        assertThat(readDsl.fetchExists(Works.WORKS, Works.WORKS.TITLE.eq("Dune Messiah"))).isTrue();
    }

    private byte[] createPngBytes(int w, int h, Color color) throws Exception {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        var g = img.createGraphics();
        g.setColor(color);
        g.fillRect(0, 0, w, h);
        g.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }

    private void writeSampleEpub(Path target, String title, String author, String series, String index, String isbn, byte[] cover) throws Exception {
        String container = """
                <?xml version="1.0" encoding="UTF-8"?>
                <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                  <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
                </container>
                """;
        String opf = """
                <?xml version="1.0" encoding="UTF-8"?>
                <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:title>%s</dc:title>
                    <dc:creator>%s</dc:creator>
                    <dc:language>fr</dc:language>
                    <dc:identifier>%s</dc:identifier>
                    <dc:description>&lt;p&gt;Roman culte.&lt;/p&gt;</dc:description>
                    <meta name="calibre:series" content="%s"/>
                    <meta name="calibre:series_index" content="%s"/>
                    <meta name="cover" content="cover-img"/>
                  </metadata>
                  <manifest>
                    <item id="cover-img" href="cover.png" media-type="image/png" properties="cover-image"/>
                    <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                  </manifest>
                  <spine><itemref idref="ch1"/></spine>
                </package>
                """.formatted(title, author, isbn, series, index);

        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(target))) {
            put(zos, "mimetype", "application/epub+zip".getBytes(StandardCharsets.UTF_8));
            put(zos, "META-INF/container.xml", container.getBytes(StandardCharsets.UTF_8));
            put(zos, "OEBPS/content.opf", opf.getBytes(StandardCharsets.UTF_8));
            put(zos, "OEBPS/cover.png", cover);
            put(zos, "OEBPS/ch1.xhtml", "<html xmlns=\"http://www.w3.org/1999/xhtml\"><body><h1>Chapter 1</h1></body></html>".getBytes(StandardCharsets.UTF_8));
        }
    }

    private void writeSamplePdf(Path target, String title, String author) throws Exception {
        try (PDDocument doc = new PDDocument()) {
            PDDocumentInformation info = doc.getDocumentInformation();
            info.setTitle(title);
            info.setAuthor(author);
            doc.addPage(new PDPage());
            doc.addPage(new PDPage());
            doc.save(target.toFile());
        }
    }

    private void writeSampleCbz(Path target, byte[] pagePng) throws Exception {
        String comicInfo = """
                <?xml version="1.0" encoding="UTF-8"?>
                <ComicInfo>
                  <Title>Akira</Title>
                  <Series>Akira</Series>
                  <Number>1</Number>
                  <Writer>Katsuhiro Otomo</Writer>
                  <Manga>YesAndRightToLeft</Manga>
                  <Characters>Kaneda, Tetsuo</Characters>
                </ComicInfo>
                """;
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(target))) {
            put(zos, "ComicInfo.xml", comicInfo.getBytes(StandardCharsets.UTF_8));
            put(zos, "page01.png", pagePng);
            put(zos, "page02.png", pagePng);
        }
    }

    private void writeSampleFb2(Path target, byte[] coverPng) throws Exception {
        String b64 = Base64.getEncoder().encodeToString(coverPng);
        String fb2 = """
                <?xml version="1.0" encoding="UTF-8"?>
                <FictionBook xmlns="http://www.gribuser.ru/xml/fictionbook/2.0" xmlns:l="http://www.w3.org/1999/xlink">
                  <description>
                    <title-info>
                      <genre>sf</genre>
                      <author><first-name>Stanisław</first-name><last-name>Lem</last-name></author>
                      <book-title>Solaris</book-title>
                      <lang>fr</lang>
                      <coverpage><image l:href="#cover.png"/></coverpage>
                    </title-info>
                  </description>
                  <binary id="cover.png" content-type="image/png">%s</binary>
                </FictionBook>
                """.formatted(b64);
        Files.writeString(target, fb2, StandardCharsets.UTF_8);
    }

    private void put(ZipOutputStream zos, String name, byte[] bytes) throws Exception {
        zos.putNextEntry(new ZipEntry(name));
        zos.write(bytes);
        zos.closeEntry();
    }
}
