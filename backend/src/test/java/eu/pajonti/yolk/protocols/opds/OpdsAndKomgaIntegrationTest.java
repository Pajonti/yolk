package eu.pajonti.yolk.protocols.opds;

import eu.pajonti.yolk.catalog.LibraryService;
import eu.pajonti.yolk.ingestion.LibraryScannerService;
import eu.pajonti.yolk.jooq.tables.MediaFiles;
import eu.pajonti.yolk.jooq.tables.Works;
import eu.pajonti.yolk.protocols.koreader.ProtocolCredentialService;
import eu.pajonti.yolk.security.ApiKeyService;
import eu.pajonti.yolk.security.RolePreset;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.shelves.MagicShelfService;
import eu.pajonti.yolk.shelves.ShelfService;
import eu.pajonti.yolk.users.UserService;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class OpdsAndKomgaIntegrationTest {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("yolk.config-dir", () -> tempDir.resolve("config").toString());
        r.add("yolk.libraries-dir", () -> tempDir.resolve("books").toString());
        r.add("yolk.ingest-dir", () -> tempDir.resolve("ingest").toString());
        r.add("yolk.downloads-dir", () -> tempDir.resolve("downloads").toString());
    }

    @Autowired MockMvc mockMvc;
    @Autowired UserService userService;
    @Autowired ApiKeyService apiKeyService;
    @Autowired ProtocolCredentialService credentialService;
    @Autowired LibraryService libraryService;
    @Autowired LibraryScannerService scannerService;
    @Autowired ShelfService shelfService;
    @Autowired MagicShelfService magicShelfService;
    @Autowired @Qualifier("readDsl") DSLContext readDsl;

    @Test
    void opds12OpenSearchAndKomgaCbxPdfStreamingWithCleanModeAndRequesterGuard() throws Exception {
        // 1. Setup users & files (EPUB, CBZ, real PDF)
        var admin = userService.createRootUser("protoadmin", "Proto Admin", "proto@yolk.local", "ProtoPass12345!");
        var req = userService.createUser("protoreq", "Requester", "req@yolk.local", "ReqPass12345!", RolePreset.REQUESTER, null, "LOCAL", null, null);
        YolkPrincipal adminP = userService.toPrincipal(userService.findRecordById(admin.id()).orElseThrow(), null, YolkPrincipal.AuthSource.COOKIE);

        var reqKey = apiKeyService.createKey(req.id(), admin.id(), "req-key", null, null);
        var adminKey = apiKeyService.createKey(admin.id(), admin.id(), "admin-key", null, null);

        credentialService.createOrUpdate(adminP, new ProtocolCredentialService.UpsertCredentialRequest(
                "OPDS", "opds_reader", "OpdsSecret99!", "title_asc", List.of("recent", "shelves", "magic_shelves")
        ));
        credentialService.createOrUpdate(adminP, new ProtocolCredentialService.UpsertCredentialRequest(
                "KOMGA", "komga_reader", "KomgaSecret99!", null, null
        ));

        Path booksRoot = tempDir.resolve("books");
        Files.createDirectories(booksRoot);
        createSampleEpub(booksRoot.resolve("Foundation.epub"), "Foundation", "Isaac Asimov");
        createSampleCbz(booksRoot.resolve("Blame Vol 1.cbz"));
        createSamplePdf(booksRoot.resolve("Manual.pdf"));

        var lib = libraryService.create(new LibraryService.CreateLibraryInput(
                "Proto Lib", "BOOK", "BOOK_PER_FILE", null, null, null, false, null, null, null, null, null,
                List.of(new LibraryService.CreateRootInput(booksRoot.toString(), "EBOOK", true)),
                null
        ));
        scannerService.scanLibrarySync(lib.id(), false, null);

        String epubWorkId = readDsl.select(Works.WORKS.ID).from(Works.WORKS).where(Works.WORKS.TITLE.eq("Foundation")).fetchOneInto(String.class);
        String cbzWorkId = readDsl.select(Works.WORKS.ID).from(Works.WORKS).where(Works.WORKS.TITLE.like("%Blame%")).fetchOneInto(String.class);
        String pdfWorkId = readDsl.select(Works.WORKS.ID).from(Works.WORKS).where(Works.WORKS.TITLE.like("%Manual%")).fetchOneInto(String.class);
        String epubFileId = readDsl.select(MediaFiles.MEDIA_FILES.ID).from(MediaFiles.MEDIA_FILES)
                .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(epubWorkId)).fetchOneInto(String.class);
        assertThat(epubWorkId).isNotBlank();
        assertThat(cbzWorkId).isNotBlank();
        assertThat(pdfWorkId).isNotBlank();

        var shelf = shelfService.create(adminP, new ShelfService.UpsertShelfInput("Sci-Fi Shelf", null, "bookmark", false, false, true));
        shelfService.addWork(adminP, shelf.id(), epubWorkId);
        var magic = magicShelfService.create(adminP, new MagicShelfService.UpsertMagicShelfInput(
                "All PDFs", null, "sparkles", false,
                "{\"op\":\"AND\",\"rules\":[{\"field\":\"title\",\"operator\":\"contains\",\"value\":\"Manual\"}]}",
                false, true
        ));

        // 2. OPDS auth & REQUESTER guard
        mockMvc.perform(get("/opds"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("WWW-Authenticate", org.hamcrest.Matchers.containsString("Basic")));

        mockMvc.perform(get("/opds").header("X-Api-Key", reqKey.rawSecret()))
                .andExpect(status().isForbidden());

        String opdsBasic = "Basic " + Base64.getEncoder().encodeToString("opds_reader:OpdsSecret99!".getBytes(StandardCharsets.UTF_8));
        String rootXml = mockMvc.perform(get("/opds").header("Authorization", opdsBasic))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(rootXml).contains("Recent Additions", "Shelves", "Magic Shelves", "/opds/opensearch.xml");
        assertThat(rootXml).doesNotContain("Random Selection"); // custom menu excludes random!

        mockMvc.perform(get("/opds/opensearch.xml").header("Authorization", opdsBasic))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("/opds/search?q={searchTerms}")));

        String searchXml = mockMvc.perform(get("/opds/search").param("q", "Foundation").header("Authorization", opdsBasic))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(searchXml).contains("Foundation", "Isaac Asimov", "/opds/download/" + epubFileId);

        String magicXml = mockMvc.perform(get("/opds/magic-shelves/" + magic.id()).header("Authorization", opdsBasic))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(magicXml).contains("Manual");

        mockMvc.perform(get("/opds/download/" + epubFileId).header("Authorization", opdsBasic))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("application/epub+zip"));

        // 3. Komga auth & REQUESTER guard
        mockMvc.perform(get("/komga/api/v1/libraries").header("X-API-Key", reqKey.rawSecret()))
                .andExpect(status().isForbidden());

        String komgaBasic = "Basic " + Base64.getEncoder().encodeToString("komga_reader:KomgaSecret99!".getBytes(StandardCharsets.UTF_8));
        mockMvc.perform(get("/komga/api/v1/libraries").header("Authorization", komgaBasic))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].name").value("Proto Lib"));

        // Virtual group_unknown series contains standalone books
        mockMvc.perform(get("/komga/api/v1/series").header("X-API-Key", adminKey.rawSecret()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[?(@.id=='group_unknown')]").exists());

        // Clean Mode strips authors
        mockMvc.perform(get("/komga/api/v1/books/" + epubWorkId).param("clean", "false").header("Authorization", komgaBasic))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.metadata.authors[0].name").value("Isaac Asimov"));

        mockMvc.perform(get("/komga/api/v1/books/" + epubWorkId).param("clean", "true").header("Authorization", komgaBasic))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cleanMode").value(true))
                .andExpect(jsonPath("$.metadata.authors").isEmpty());

        // CBZ page streaming
        mockMvc.perform(get("/komga/api/v1/books/" + cbzWorkId + "/pages").header("Authorization", komgaBasic))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2));

        byte[] cbzPage1 = mockMvc.perform(get("/komga/api/v1/books/" + cbzWorkId + "/pages/1").header("Authorization", komgaBasic))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray();
        assertThat(cbzPage1.length).isGreaterThan(50);

        // PDF page rendering via Apache PDFBox PDFRenderer -> PNG
        mockMvc.perform(get("/komga/api/v1/books/" + pdfWorkId + "/pages").header("Authorization", komgaBasic))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].mediaType").value("image/png"));

        byte[] pdfPng = mockMvc.perform(get("/komga/api/v1/books/" + pdfWorkId + "/pages/1").header("Authorization", komgaBasic))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.IMAGE_PNG))
                .andReturn().getResponse().getContentAsByteArray();
        // Verify PNG magic signature: 89 50 4E 47
        assertThat(pdfPng.length).isGreaterThan(100);
        assertThat(pdfPng[0]).isEqualTo((byte) 0x89);
        assertThat(pdfPng[1]).isEqualTo((byte) 'P');
        assertThat(pdfPng[2]).isEqualTo((byte) 'N');
        assertThat(pdfPng[3]).isEqualTo((byte) 'G');

        // Read progress PATCH & DELETE + Collections (Shelves + Magic Shelves)
        mockMvc.perform(patch("/komga/api/v1/books/" + cbzWorkId + "/read-progress")
                        .header("Authorization", komgaBasic)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"page\":2,\"completed\":true}"))
                .andExpect(status().isNoContent());

        mockMvc.perform(get("/komga/api/v1/books/" + cbzWorkId).header("Authorization", komgaBasic))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.readProgress.completed").value(true));

        mockMvc.perform(delete("/komga/api/v1/books/" + cbzWorkId + "/read-progress").header("Authorization", komgaBasic))
                .andExpect(status().isNoContent());

        mockMvc.perform(get("/komga/api/v1/collections").header("Authorization", komgaBasic))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("Sci-Fi Shelf")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("All PDFs")));
    }

    private static void createSampleEpub(Path target, String title, String author) throws IOException {
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(target))) {
            putEntry(zos, "mimetype", "application/epub+zip");
            putEntry(zos, "META-INF/container.xml", """
                    <?xml version="1.0"?>
                    <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                      <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
                    </container>
                    """);
            putEntry(zos, "OEBPS/content.opf", """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                        <dc:title>%s</dc:title>
                        <dc:creator>%s</dc:creator>
                        <dc:language>en</dc:language>
                      </metadata>
                      <manifest><item id="c1" href="c1.xhtml" media-type="application/xhtml+xml"/></manifest>
                      <spine><itemref idref="c1"/></spine>
                    </package>
                    """.formatted(title, author));
            putEntry(zos, "OEBPS/c1.xhtml", "<html><body><p>Psychohistory begins on Trantor.</p></body></html>");
        }
    }

    private static void createSampleCbz(Path target) throws IOException {
        BufferedImage img = new BufferedImage(100, 140, BufferedImage.TYPE_INT_RGB);
        var g = img.createGraphics();
        g.setColor(Color.BLUE);
        g.fillRect(0, 0, 100, 140);
        g.dispose();
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        ImageIO.write(img, "png", png);
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(target))) {
            zos.putNextEntry(new ZipEntry("01.png"));
            zos.write(png.toByteArray());
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("02.png"));
            zos.write(png.toByteArray());
            zos.closeEntry();
        }
    }

    private static void createSamplePdf(Path target) throws IOException {
        try (PDDocument doc = new PDDocument()) {
            for (int i = 1; i <= 2; i++) {
                PDPage page = new PDPage(PDRectangle.A5);
                doc.addPage(page);
                try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                    cs.beginText();
                    cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA_BOLD), 14);
                    cs.newLineAtOffset(40, 300);
                    cs.showText("Yolk Manual Page " + i);
                    cs.endText();
                }
            }
            doc.save(target.toFile());
        }
    }

    private static void putEntry(ZipOutputStream zos, String name, String content) throws IOException {
        zos.putNextEntry(new ZipEntry(name));
        zos.write(content.getBytes(StandardCharsets.UTF_8));
        zos.closeEntry();
    }
}
