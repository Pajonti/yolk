package eu.pajonti.yolk.ingestion.drop;

import eu.pajonti.yolk.catalog.LibraryService;
import eu.pajonti.yolk.jooq.tables.Works;
import eu.pajonti.yolk.ops.SettingsRegistry;
import eu.pajonti.yolk.users.UserService;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
class YolkDropIntegrationTest {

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
    private YolkDropService dropService;

    @Autowired
    private LibraryService libraryService;

    @Autowired
    private SettingsRegistry settingsRegistry;

    @Autowired
    private UserService userService;

    @Autowired
    @Qualifier("readDsl")
    private DSLContext readDsl;

    @Test
    void supportsInteractiveReviewRegexPatternAndDirectAutoIngestModes() throws Exception {
        Path libDir = tempRoot.resolve("libraries/books");
        Path ingestDir = tempRoot.resolve("ingest");
        Files.createDirectories(libDir);
        Files.createDirectories(ingestDir);

        UserService.UserSummary alice = userService.createRootUser("alice", "Alice", "alice@yolk.local", "Password1234!");
        LibraryService.LibraryView lib = libraryService.create(new LibraryService.CreateLibraryInput(
                "Livres", "BOOK", "BOOK_PER_FILE", "SAFE_COPY_ON_WRITE",
                null, null, false, null, null, List.of(), List.of(), List.of(),
                List.of(new LibraryService.CreateRootInput(libDir.toString(), "ANY", true)),
                List.of()
        ));

        // 1. Drop a file into per-user subfolder /ingest/alice/ under REVIEW mode
        Path aliceDrop = ingestDir.resolve("alice/Isaac Asimov - Fondation (1951).epub");
        Files.createDirectories(aliceDrop.getParent());
        writeMinimalEpub(aliceDrop, "Untitled");

        int processed = dropService.scanDropFolder();
        assertThat(processed).isEqualTo(1);

        List<YolkDropService.DropFileView> pending = dropService.listDropFiles("PENDING_REVIEW");
        assertThat(pending).hasSize(1);
        assertThat(pending.getFirst().targetUserId()).isEqualTo(alice.id());

        // 2. Preview & apply safe regex filename pattern extractor
        String regex = "^(?<author>.+?) - (?<title>.+?) \\((?<year>\\d{4})\\)$";
        List<YolkDropService.RegexPreviewItem> previews = dropService.previewRegexPattern(regex, List.of(pending.getFirst().id()));
        assertThat(previews).hasSize(1);
        assertThat(previews.getFirst().matched()).isTrue();
        assertThat(previews.getFirst().extractedGroups())
                .containsEntry("author", "Isaac Asimov")
                .containsEntry("title", "Fondation")
                .containsEntry("year", "1951");

        int matched = dropService.applyRegexPattern(regex, List.of(pending.getFirst().id()));
        assertThat(matched).isEqualTo(1);

        // 3. Finalize into library -> removes source from /ingest and creates Work
        YolkDropService.DropFileView finalized = dropService.finalizeFile(pending.getFirst().id(), lib.id(), null);
        assertThat(finalized.status()).isEqualTo("FINALIZED");
        assertThat(finalized.finalWorkId()).isNotBlank();
        assertThat(Files.exists(aliceDrop)).isFalse();
        assertThat(readDsl.fetchExists(Works.WORKS, Works.WORKS.TITLE.eq("Fondation"))).isTrue();

        // 4. Switch to AUTO_INGEST mode -> dropped file placed directly without manual review
        settingsRegistry.updateBatch(Map.of(
                "drop.mode", "AUTO_INGEST",
                "drop.default_library_id", lib.id()
        ), "alice");

        Path directFile = ingestDir.resolve("Ursula Le Guin - Terremer.epub");
        writeMinimalEpub(directFile, "Terremer");
        int autoProcessed = dropService.scanDropFolder();
        assertThat(autoProcessed).isEqualTo(1);
        assertThat(Files.exists(directFile)).isFalse();
        assertThat(readDsl.fetchExists(Works.WORKS, Works.WORKS.TITLE.eq("Terremer"))).isTrue();
    }

    private void writeMinimalEpub(Path target, String title) throws Exception {
        String container = """
                <?xml version="1.0" encoding="UTF-8"?>
                <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                  <rootfiles><rootfile full-path="content.opf" media-type="application/oebps-package+xml"/></rootfiles>
                </container>
                """;
        String opf = """
                <?xml version="1.0" encoding="UTF-8"?>
                <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:title>%s</dc:title>
                  </metadata>
                </package>
                """.formatted(title);
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(target))) {
            zos.putNextEntry(new ZipEntry("mimetype"));
            zos.write("application/epub+zip".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("META-INF/container.xml"));
            zos.write(container.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("content.opf"));
            zos.write(opf.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
    }
}
