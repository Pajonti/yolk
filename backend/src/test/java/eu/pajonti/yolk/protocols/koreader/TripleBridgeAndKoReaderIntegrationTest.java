package eu.pajonti.yolk.protocols.koreader;

import eu.pajonti.yolk.catalog.LibraryService;
import eu.pajonti.yolk.ingestion.LibraryScannerService;
import eu.pajonti.yolk.jooq.tables.*;
import eu.pajonti.yolk.protocols.bridge.EpubSpineAnalyzer;
import eu.pajonti.yolk.protocols.bridge.KepubConverterService;
import eu.pajonti.yolk.protocols.bridge.TriplePositionBridgeService;
import eu.pajonti.yolk.security.RolePreset;
import eu.pajonti.yolk.security.SessionService;
import eu.pajonti.yolk.shared.KoReaderPartialMd5;
import eu.pajonti.yolk.users.UserService;
import jakarta.servlet.http.Cookie;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class TripleBridgeAndKoReaderIntegrationTest {

    static final Path TEMP_ROOT;

    static {
        try {
            TEMP_ROOT = Files.createTempDirectory("yolk-phase4-bridge-");
            Files.createDirectories(TEMP_ROOT.resolve("libraries/books"));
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

    @Autowired MockMvc mockMvc;
    @Autowired UserService userService;
    @Autowired SessionService sessionService;
    @Autowired LibraryService libraryService;
    @Autowired LibraryScannerService scannerService;
    @Autowired KepubConverterService kepubConverter;
    @Autowired TriplePositionBridgeService bridgeService;
    @Autowired @Qualifier("readDsl") DSLContext readDsl;
    @Autowired @Qualifier("writeDsl") DSLContext writeDsl;

    @Test
    void convertsToKepubIndexesSpanMapAndBridgesKoReaderKoboAndWebPositionsUsingChecksumHistory() throws Exception {
        Path epub = TEMP_ROOT.resolve("libraries/books/hyperion.epub");
        createSampleEpub(epub, "Hyperion", "Dan Simmons");
        String partialMd5 = KoReaderPartialMd5.computePartialMd5(epub);

        var admin = userService.createRootUser("bradmin", "Bridge Admin", "br@yolk.local", "BridgePass123!");
        var requester = userService.createUser("brreq", "Requester", "req@yolk.local", "ReqPass123!", RolePreset.REQUESTER, null, "LOCAL", null, null);
        var adminRec = userService.findRecordById(admin.id()).orElseThrow();
        var sess = sessionService.createSession(adminRec, false, "127.0.0.1", "JUnit");
        Cookie cSess = new Cookie(SessionService.COOKIE_SESSION, sess.accessCookieValue());
        Cookie cCsrf = new Cookie(SessionService.COOKIE_CSRF, sess.csrfTokenValue());

        var lib = libraryService.create(new LibraryService.CreateLibraryInput(
                "Books", "BOOK", "BOOK_PER_FILE", null, null, null, false, null, null, null, null, null,
                List.of(new LibraryService.CreateRootInput(TEMP_ROOT.resolve("libraries/books").toString(), "EBOOK", true)),
                null
        ));
        scannerService.scanLibrarySync(lib.id(), false, null);

        var mf = readDsl.selectFrom(MediaFiles.MEDIA_FILES).fetchOne();
        assertThat(mf).isNotNull();

        // Add a historical pre-polish partialMD5 checksum to prove unlimited checksum history matching!
        String legacyHash = "0123456789abcdef0123456789abcdef";
        writeDsl.insertInto(FileChecksums.FILE_CHECKSUMS)
                .set(FileChecksums.FILE_CHECKSUMS.ID, UUID.randomUUID().toString())
                .set(FileChecksums.FILE_CHECKSUMS.MEDIA_FILE_ID, mf.getId())
                .set(FileChecksums.FILE_CHECKSUMS.WORK_ID, mf.getWorkId())
                .set(FileChecksums.FILE_CHECKSUMS.ALGORITHM, "KOREADER_MD5")
                .set(FileChecksums.FILE_CHECKSUMS.CHECKSUM, legacyHash)
                .set(FileChecksums.FILE_CHECKSUMS.CREATED_AT, Instant.now().minusSeconds(3600).toString())
                .execute();

        // 1. Convert EPUB -> KEPUB & verify kobo_span_maps indexed!
        var kepubRes = kepubConverter.convertOrGetCached(mf, epub, "Hyperion", 85);
        assertThat(Files.isRegularFile(kepubRes.kepubPath())).isTrue();
        assertThat(kepubRes.spanMap().spine()).hasSize(2);
        assertThat(readDsl.selectCount().from(KoboSpanMaps.KOBO_SPAN_MAPS).fetchOneInto(Integer.class)).isGreaterThanOrEqualTo(1);

        // 2. Create dedicated KOReader credential
        mockMvc.perform(post("/api/v1/protocols/credentials")
                        .cookie(cSess, cCsrf)
                        .header("X-CSRF-Token", sess.csrfTokenValue())
                        .header("X-Requested-With", "yolk-ui")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"protocol\":\"KOREADER\",\"username\":\"ko_user\",\"password\":\"KoSecret99\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.protocol").value("KOREADER"));

        String md5Pass = ProtocolCredentialService.md5Hex("KoSecret99");

        // 3. Official KOReader MD5 header auth succeeds; REQUESTER Basic Auth is blocked 403!
        mockMvc.perform(get("/api/koreader/users/auth")
                        .header("x-auth-user", "ko_user")
                        .header("x-auth-key", md5Pass))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authorized").value(true));

        String reqBasic = "Basic " + Base64.getEncoder().encodeToString((requester.username() + ":ReqPass123!").getBytes(StandardCharsets.UTF_8));
        mockMvc.perform(get("/api/koreader/users/auth").header("Authorization", reqBasic))
                .andExpect(status().isForbidden());

        // 4. PUT KOReader progress on chapter 2 -> translates XPointer to CFI & KoboSpan in DB!
        mockMvc.perform(put("/api/koreader/syncs/progress")
                        .header("x-auth-user", "ko_user")
                        .header("x-auth-key", md5Pass)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "document": "%s",
                                  "progress": "/body/DocFragment[2]/body/p[2]",
                                  "percentage": 0.65,
                                  "device": "Kobo Libra",
                                  "device_id": "libra-1"
                                }
                                """.formatted(partialMd5)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.document").value(partialMd5));

        var fp = readDsl.selectFrom(UserFileProgress.USER_FILE_PROGRESS)
                .where(UserFileProgress.USER_FILE_PROGRESS.MEDIA_FILE_ID.eq(mf.getId()))
                .fetchOne();
        assertThat(fp).isNotNull();
        assertThat(fp.getPositionData()).startsWith("epubcfi(/6/4!/4/4");
        assertThat(fp.getPositionHref()).contains("ch2.xhtml#kobo.2.1");
        assertThat(fp.getProgressPercent()).isEqualTo(65.0);

        // 5. GET KOReader progress using the LEGACY pre-polish partialMD5 hash via HTTP Basic Auth!
        String koBasic = "Basic " + Base64.getEncoder().encodeToString("ko_user:KoSecret99".getBytes(StandardCharsets.UTF_8));
        mockMvc.perform(get("/api/koreader/syncs/progress/" + legacyHash)
                        .header("Authorization", koBasic))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.progress").value("/body/DocFragment[2]/body/p[2]"))
                .andExpect(jsonPath("$.percentage").value(0.65));

        // 6. Kobo sync updates progress to chapter 1 para 1 -> KOReader immediately sees updated position!
        var principal = userService.toPrincipal(adminRec, null, eu.pajonti.yolk.security.YolkPrincipal.AuthSource.API_KEY);
        var koboPos = bridgeService.syncFromKobo(principal, mf.getWorkId(), "ch1.xhtml", "kobo.1.1", 20.0, 15.0, "Reading", 1.0, 98.5);
        assertThat(koboPos.cfi()).isEqualTo(EpubSpineAnalyzer.formatCfi(0, 0));
        assertThat(koboPos.koreaderXPointer()).isEqualTo("/body/DocFragment[1]/body/p[1]");

        // 7. Downloadable lightweight Lua helper on /kosync
        mockMvc.perform(get("/kosync"))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("/api/koreader")));
    }

    public static void createSampleEpub(Path target, String title, String author) throws Exception {
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(target))) {
            zos.putNextEntry(new ZipEntry("mimetype"));
            zos.write("application/epub+zip".getBytes(StandardCharsets.US_ASCII));
            zos.closeEntry();

            zos.putNextEntry(new ZipEntry("META-INF/container.xml"));
            zos.write("""
                    <?xml version="1.0" encoding="UTF-8"?>
                    <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                      <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
                    </container>
                    """.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();

            zos.putNextEntry(new ZipEntry("OEBPS/content.opf"));
            zos.write("""
                    <?xml version="1.0" encoding="UTF-8"?>
                    <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                        <dc:identifier id="uid">urn:uuid:%s</dc:identifier>
                        <dc:title>%s</dc:title>
                        <dc:creator>%s</dc:creator>
                        <dc:language>en</dc:language>
                      </metadata>
                      <manifest>
                        <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                        <item id="ch2" href="ch2.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine>
                        <itemref idref="ch1"/>
                        <itemref idref="ch2"/>
                      </spine>
                    </package>
                    """.formatted(UUID.randomUUID(), title, author).getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();

            zos.putNextEntry(new ZipEntry("OEBPS/ch1.xhtml"));
            zos.write("""
                    <?xml version="1.0" encoding="UTF-8"?>
                    <html xmlns="http://www.w3.org/1999/xhtml"><head><title>Chapter 1</title></head>
                    <body><p>The Hegemony Consul sat on the balcony of his ebony spaceship and played Rachmaninoff.</p>
                    <p>Lightning struck the forest below while the storm gathered over Hyperion.</p></body></html>
                    """.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();

            zos.putNextEntry(new ZipEntry("OEBPS/ch2.xhtml"));
            zos.write("""
                    <?xml version="1.0" encoding="UTF-8"?>
                    <html xmlns="http://www.w3.org/1999/xhtml"><head><title>Chapter 2</title></head>
                    <body><p>Seven pilgrims journeyed toward the Time Tombs across the Sea of Grass.</p>
                    <p>Each carried a secret that could reshape the fate of humanity.</p></body></html>
                    """.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
    }
}
