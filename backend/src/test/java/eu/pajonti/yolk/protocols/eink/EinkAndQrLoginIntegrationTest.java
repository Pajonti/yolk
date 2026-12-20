package eu.pajonti.yolk.protocols.eink;

import eu.pajonti.yolk.catalog.LibraryService;
import eu.pajonti.yolk.ingestion.LibraryScannerService;
import eu.pajonti.yolk.jooq.tables.MediaFiles;
import eu.pajonti.yolk.jooq.tables.Works;
import eu.pajonti.yolk.security.SessionService;
import eu.pajonti.yolk.users.UserService;
import jakarta.servlet.http.Cookie;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class EinkAndQrLoginIntegrationTest {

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
    @Autowired SessionService sessionService;
    @Autowired LibraryService libraryService;
    @Autowired LibraryScannerService scannerService;
    @Autowired ObjectMapper objectMapper;
    @Autowired @Qualifier("readDsl") DSLContext readDsl;

    @Test
    void qrRemoteLoginFlowIssuesSingleUseSessionAndDrivesEinkLiteHtmlCatalogAndDownload() throws Exception {
        // 1. Setup user & book
        var admin = userService.createRootUser("einkadmin", "E-Ink Admin", "eink@yolk.local", "EinkAdmin12345!");
        var adminRec = userService.findRecordById(admin.id()).orElseThrow();
        var phoneSession = sessionService.createSession(adminRec, false, "127.0.0.1", "Mobile Safari");
        Cookie phoneSess = new Cookie(SessionService.COOKIE_SESSION, phoneSession.accessCookieValue());
        Cookie phoneCsrf = new Cookie(SessionService.COOKIE_CSRF, phoneSession.csrfTokenValue());

        Path booksRoot = tempDir.resolve("books");
        Files.createDirectories(booksRoot);
        createSampleEpub(booksRoot.resolve("The Left Hand of Darkness.epub"), "The Left Hand of Darkness", "Ursula K. Le Guin");

        var lib = libraryService.create(new LibraryService.CreateLibraryInput(
                "E-Ink Lib", "BOOK", "BOOK_PER_FILE", null, null, null, false, null, null, null, null, null,
                List.of(new LibraryService.CreateRootInput(booksRoot.toString(), "EBOOK", true)),
                null
        ));
        scannerService.scanLibrarySync(lib.id(), false, null);
        String workId = readDsl.select(Works.WORKS.ID).from(Works.WORKS)
                .where(Works.WORKS.TITLE.eq("The Left Hand of Darkness")).fetchOneInto(String.class);
        String fileId = readDsl.select(MediaFiles.MEDIA_FILES.ID).from(MediaFiles.MEDIA_FILES)
                .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(workId)).fetchOneInto(String.class);
        assertThat(workId).isNotBlank();
        assertThat(fileId).isNotBlank();

        // 2. E-Ink User-Agent detection
        mockMvc.perform(get("/api/v1/auth/remote/detect").header("User-Agent", "Mozilla/5.0 (Linux; U; en-US) AppleWebKit/528.5+ Kindle/3.0"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.einkDetected").value(true))
                .andExpect(jsonPath("$.deviceLabel").value("Kindle Browser"));

        // 3. /lite/login renders monochrome HTML with real SVG QR code & 6-char code
        String loginHtml = mockMvc.perform(get("/lite/login").header("User-Agent", "Kobo Touch"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_HTML))
                .andReturn().getResponse().getContentAsString();
        assertThat(loginHtml).contains("<svg xmlns=\"http://www.w3.org/2000/svg\"", "/account/remote-approve?code=", "I Approved on My Phone");

        // 4. Remote init -> poll (PENDING) -> smartphone approve -> poll (APPROVED + Set-Cookie!) -> replay poll (CONSUMED!)
        var initRes = mockMvc.perform(post("/api/v1/auth/remote/init")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"deviceLabel\":\"Kobo Libra Colour\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode initJson = objectMapper.readTree(initRes.getResponse().getContentAsString());
        String code = initJson.get("code").asText();
        String pollSecret = initJson.get("pollSecret").asText();
        assertThat(code).hasSize(6);
        assertThat(initJson.get("qrSvg").asText()).startsWith("<svg ");

        // Poll before approval -> PENDING
        mockMvc.perform(post("/api/v1/auth/remote/poll")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"" + code + "\",\"pollSecret\":\"" + pollSecret + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.authenticated").value(false));

        // Smartphone approves code
        mockMvc.perform(post("/api/v1/auth/remote/approve")
                        .cookie(phoneSess, phoneCsrf)
                        .header("X-CSRF-Token", phoneSession.csrfTokenValue())
                        .header("X-Requested-With", "yolk-ui")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"" + code + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"));

        // Poll after approval -> APPROVED + real yolk_session cookie!
        var pollRes = mockMvc.perform(post("/api/v1/auth/remote/poll")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"" + code + "\",\"pollSecret\":\"" + pollSecret + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"))
                .andExpect(jsonPath("$.authenticated").value(true))
                .andExpect(jsonPath("$.username").value("einkadmin"))
                .andReturn();

        List<String> setCookies = pollRes.getResponse().getHeaders("Set-Cookie");
        String ereaderSessionVal = setCookies.stream()
                .filter(c -> c.startsWith(SessionService.COOKIE_SESSION + "="))
                .map(c -> c.split(";", 2)[0].split("=", 2)[1])
                .findFirst().orElseThrow();
        Cookie ereaderCookie = new Cookie(SessionService.COOKIE_SESSION, ereaderSessionVal);

        // Replay poll -> strictly single-use (CONSUMED, no second session!)
        mockMvc.perform(post("/api/v1/auth/remote/poll")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"" + code + "\",\"pollSecret\":\"" + pollSecret + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CONSUMED"))
                .andExpect(jsonPath("$.authenticated").value(false));

        // 5. Authenticated E-Ink Lite HTML catalog, FTS5 search, work detail & 1-tap download
        String catalogHtml = mockMvc.perform(get("/lite/catalog").param("q", "Darkness").cookie(ereaderCookie))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(catalogHtml).contains("The Left Hand of Darkness", "Ursula K. Le Guin", "/lite/download/" + fileId);

        mockMvc.perform(get("/lite/works/" + workId).cookie(ereaderCookie))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("Download EPUB")));

        mockMvc.perform(get("/lite/download/" + fileId).cookie(ereaderCookie))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("application/epub+zip"));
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
                      </metadata>
                      <manifest><item id="c1" href="c1.xhtml" media-type="application/xhtml+xml"/></manifest>
                      <spine><itemref idref="c1"/></spine>
                    </package>
                    """.formatted(title, author));
            putEntry(zos, "OEBPS/c1.xhtml", "<html><body><p>Light is the left hand of darkness.</p></body></html>");
        }
    }

    private static void putEntry(ZipOutputStream zos, String name, String content) throws IOException {
        zos.putNextEntry(new ZipEntry(name));
        zos.write(content.getBytes(StandardCharsets.UTF_8));
        zos.closeEntry();
    }
}
