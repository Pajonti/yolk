package eu.pajonti.yolk.catalog;

import eu.pajonti.yolk.ingestion.LibraryScannerService;
import eu.pajonti.yolk.jooq.tables.UserWorkProgress;
import eu.pajonti.yolk.metadata.PhysicalBookAndIsbnService;
import eu.pajonti.yolk.security.ContentRestrictionService;
import eu.pajonti.yolk.security.Permission;
import eu.pajonti.yolk.security.RolePreset;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.shelves.MagicShelfService;
import eu.pajonti.yolk.shelves.ShelfService;
import eu.pajonti.yolk.users.UserService;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
class CatalogAndMagicShelvesIntegrationTest {

    @TempDir
    static Path tempRoot;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("yolk.config-dir", () -> tempRoot.resolve("config").toAbsolutePath().toString());
        registry.add("yolk.auth.argon2-memory-kib", () -> 4096);
    }

    @Autowired
    private UserService userService;

    @Autowired
    private LibraryService libraryService;

    @Autowired
    private LibraryScannerService scannerService;

    @Autowired
    private PhysicalBookAndIsbnService physicalBookService;

    @Autowired
    private CatalogService catalogService;

    @Autowired
    private ShelfService shelfService;

    @Autowired
    private MagicShelfService magicShelfService;

    @Autowired
    private ContentRestrictionService restrictionService;

    @Autowired
    @Qualifier("writeDsl")
    private DSLContext writeDsl;

    @Test
    void supportsFts5FacetsKeysetSecurityScopeShelvesMagicShelvesBulkAndStreamingZip() throws Exception {
        // 1. Setup root admin and a restricted kid user
        var adminView = userService.createRootUser("admin", "Admin", "admin@yolk.local", "AdminPass123!");
        var kidView = userService.createUser("kid", "Kid Reader", "kid@yolk.local", "KidPass123!", RolePreset.USER, null, "LOCAL", null, null);

        YolkPrincipal admin = new YolkPrincipal(
                adminView.id(), adminView.username(), adminView.displayName(), adminView.email(),
                RolePreset.ROOT, Set.of(Permission.values()), "sess-admin", 1, YolkPrincipal.AuthSource.COOKIE
        );
        YolkPrincipal kid = new YolkPrincipal(
                kidView.id(), kidView.username(), kidView.displayName(), kidView.email(),
                RolePreset.USER, Set.of(Permission.CAN_READ, Permission.CAN_DOWNLOAD), "sess-kid", 1, YolkPrincipal.AuthSource.COOKIE
        );

        // 2. Create two libraries (general with a real EPUB on disk + secret library)
        Path lib1Dir = Files.createDirectories(tempRoot.resolve("lib1"));
        writeTinyEpub(lib1Dir.resolve("etranger.epub"), "L'Étranger", "Albert Camus");

        var lib1 = libraryService.create(new LibraryService.CreateLibraryInput(
                "Générale", "BOOK", "BOOK_PER_FILE", "SAFE_COPY_ON_WRITE",
                null, null, false, null, null, List.of(), List.of(), List.of(),
                List.of(new LibraryService.CreateRootInput(lib1Dir.toAbsolutePath().toString(), "ANY", true)),
                List.of()
        ));
        var lib2 = libraryService.create(new LibraryService.CreateLibraryInput(
                "Adulte Privée", "BOOK", "BOOK_PER_FILE", "SAFE_COPY_ON_WRITE",
                null, null, false, null, null, List.of(), List.of(), List.of(), List.of(), List.of()
        ));
        // Restrict lib2 exclusively to admin so non-assigned users (kid) cannot see it
        libraryService.replaceAssignedUsers(lib2.id(), List.of(admin.userId()));

        scannerService.scanLibrarySync(lib1.id(), false, null);

        // 3. Seed works: continuous series (Dune #1 & #2), gapped series (Fondation #1 & #3), restricted works
        String dune1 = physicalBookService.createPhysicalBook(new PhysicalBookAndIsbnService.CreatePhysicalBookInput(
                lib1.id(), "Dune", null, List.of("Frank Herbert"), "Laffont", 1965, "fr", 620, null, "9782221252055", "Dune", "1", null
        ));
        String dune2 = physicalBookService.createPhysicalBook(new PhysicalBookAndIsbnService.CreatePhysicalBookInput(
                lib1.id(), "Le Messie de Dune", null, List.of("Frank Herbert"), "Laffont", 1969, "fr", 340, null, null, "Dune", "2", null
        ));
        String fond1 = physicalBookService.createPhysicalBook(new PhysicalBookAndIsbnService.CreatePhysicalBookInput(
                lib1.id(), "Fondation", null, List.of("Isaac Asimov"), null, 1951, "fr", 255, null, null, "Fondation", "1", null
        ));
        String fond3 = physicalBookService.createPhysicalBook(new PhysicalBookAndIsbnService.CreatePhysicalBookInput(
                lib1.id(), "Seconde Fondation", null, List.of("Isaac Asimov"), null, 1953, "fr", 280, null, null, "Fondation", "3", null
        ));
        String nsfwWork = physicalBookService.createPhysicalBook(new PhysicalBookAndIsbnService.CreatePhysicalBookInput(
                lib1.id(), "Roman Mature", null, List.of("Auteur X"), null, 2020, "fr", 300, null, null, null, null, null
        ));
        String secretWork = physicalBookService.createPhysicalBook(new PhysicalBookAndIsbnService.CreatePhysicalBookInput(
                lib2.id(), "Secret Tome", null, List.of("Auteur Secret"), null, 2021, "fr", 210, null, null, null, null, null
        ));

        // Update inline work metadata and verify read-your-own-writes immediately!
        var updatedNsfw = catalogService.updateWork(admin, nsfwWork, new CatalogService.UpdateWorkInput(
                null, null, "<p>Contenu <b>adulte</b><script>alert(1)</script></p>", null, null, null, null, 320,
                18, true, null, null, null, null, List.of("Fiction"), List.of("nsfw"), List.of("dark"), null
        ));
        assertThat(updatedNsfw.explicit()).isTrue();
        assertThat(updatedNsfw.ageRating()).isEqualTo(18);
        assertThat(updatedNsfw.tags()).contains("nsfw");
        assertThat(updatedNsfw.description()).doesNotContain("<script>");

        // Restrict kid: exclude tag 'nsfw', cap age rating to 12, block explicit
        restrictionService.replaceForUser(kid.userId(), List.of(
                new ContentRestrictionService.RestrictionRule(null, ContentRestrictionService.RestrictionType.TAG, ContentRestrictionService.RestrictionMode.EXCLUDE, "nsfw"),
                new ContentRestrictionService.RestrictionRule(null, ContentRestrictionService.RestrictionType.AGE_RATING, ContentRestrictionService.RestrictionMode.EXCLUDE, "12"),
                new ContentRestrictionService.RestrictionRule(null, ContentRestrictionService.RestrictionType.EXPLICIT, ContentRestrictionService.RestrictionMode.EXCLUDE, "true")
        ));

        // 4. FTS5 diacritic-insensitive search ("etranger" finds "L'Étranger")
        var ftsPage = catalogService.queryWorks(admin, new CatalogService.CatalogFilter(
                "etranger", null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, "added_at", "desc", null, null, 20
        ));
        assertThat(ftsPage.items()).extracting(CatalogService.WorkCardView::title).containsExactly("L'Étranger");
        String etrangerId = ftsPage.items().getFirst().id();

        // Command palette search respects security scope
        var adminSearch = catalogService.unifiedCommandSearch(admin, "Secret");
        var kidSearch = catalogService.unifiedCommandSearch(kid, "Secret");
        assertThat((List<?>) adminSearch.get("works")).hasSize(1);
        assertThat((List<?>) kidSearch.get("works")).isEmpty();

        // Kid cannot see nsfwWork or secretWork in catalog
        var kidCatalog = catalogService.queryWorks(kid, new CatalogService.CatalogFilter(
                null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, "title", "asc", null, null, 50
        ));
        assertThat(kidCatalog.items())
                .extracting(CatalogService.WorkCardView::id)
                .contains(etrangerId, dune1, dune2, fond1, fond3)
                .doesNotContain(nsfwWork, secretWork);

        // 5. Keyset cursor pagination + deterministic random pagination
        var p1 = catalogService.queryWorks(admin, new CatalogService.CatalogFilter(
                null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, "title", "asc", null, null, 2
        ));
        assertThat(p1.items()).hasSize(2);
        assertThat(p1.hasMore()).isTrue();
        var p2 = catalogService.queryWorks(admin, new CatalogService.CatalogFilter(
                null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, "title", "asc", null, p1.nextCursor(), 2
        ));
        assertThat(p2.items()).hasSize(2);
        assertThat(p2.items().stream().map(CatalogService.WorkCardView::id).toList())
                .doesNotContainAnyElementsOf(p1.items().stream().map(CatalogService.WorkCardView::id).toList());

        var rndA = catalogService.queryWorks(admin, new CatalogService.CatalogFilter(
                null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, "random", "asc", "seed-2026", null, 10
        ));
        var rndB = catalogService.queryWorks(admin, new CatalogService.CatalogFilter(
                null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, "random", "asc", "seed-2026", null, 10
        ));
        assertThat(rndA.items().stream().map(CatalogService.WorkCardView::id).toList())
                .isEqualTo(rndB.items().stream().map(CatalogService.WorkCardView::id).toList());

        // Facets
        var facets = catalogService.computeFacets(admin, lib1.id());
        assertThat(facets.formats()).extracting(CatalogService.FacetBucket::value).contains("EPUB");
        assertThat(facets.tags()).extracting(CatalogService.FacetBucket::value).contains("nsfw");

        // 6. Shelves CRUD + manual drag-and-drop reorder + security isolation on public shelf
        var shelf = shelfService.create(admin, new ShelfService.UpsertShelfInput(
                "Classiques SF", "Mes préférés", "star", true, false, true
        ));
        shelfService.addWork(admin, shelf.id(), dune1);
        shelfService.addWork(admin, shelf.id(), dune2);
        shelfService.addWork(admin, shelf.id(), nsfwWork);
        shelfService.reorderWorks(admin, shelf.id(), List.of(dune2, dune1, nsfwWork));

        var adminShelfWorks = shelfService.listShelfWorks(admin, shelf.id());
        assertThat(adminShelfWorks).extracting(CatalogService.WorkCardView::id).containsExactly(dune2, dune1, nsfwWork);

        var kidShelfWorks = shelfService.listShelfWorks(kid, shelf.id());
        assertThat(kidShelfWorks).extracting(CatalogService.WorkCardView::id).containsExactly(dune2, dune1);

        // 7. Magic Shelves: series_gaps=any_gap, series_position=next_unread, nested AND/OR + cache invalidation
        // Mark Dune #1 as READ for admin
        String now = Instant.now().toString();
        writeDsl.insertInto(UserWorkProgress.USER_WORK_PROGRESS)
                .set(UserWorkProgress.USER_WORK_PROGRESS.USER_ID, admin.userId())
                .set(UserWorkProgress.USER_WORK_PROGRESS.WORK_ID, dune1)
                .set(UserWorkProgress.USER_WORK_PROGRESS.READ_STATUS, "READ")
                .set(UserWorkProgress.USER_WORK_PROGRESS.PROGRESS_PERCENT, 100.0)
                .set(UserWorkProgress.USER_WORK_PROGRESS.UPDATED_AT, now)
                .execute();

        var gapShelf = magicShelfService.create(admin, new MagicShelfService.UpsertMagicShelfInput(
                "Séries incomplètes", null, "alert", true,
                """
                {"op":"AND","rules":[{"field":"series_gaps","operator":"eq","value":"any_gap"}]}
                """,
                false, true
        ));
        var gapItems = magicShelfService.evaluateMagicShelf(admin, gapShelf.id(), 50);
        assertThat(gapItems).extracting(CatalogService.WorkCardView::id).containsExactlyInAnyOrder(fond1, fond3);

        var nextShelf = magicShelfService.create(admin, new MagicShelfService.UpsertMagicShelfInput(
                "Tomes suivants", null, "arrow-right", false,
                """
                {"op":"AND","rules":[
                  {"field":"series_position","operator":"eq","value":"next_unread"},
                  {"field":"added_at","operator":"within_last","value":7}
                ]}
                """,
                false, true
        ));
        assertThat(magicShelfService.evaluateMagicShelf(admin, nextShelf.id(), 50))
                .extracting(CatalogService.WorkCardView::id)
                .containsExactly(dune2);

        // Kid evaluating a Magic Shelf matching all French books STILL cannot see nsfwWork or secretWork!
        var frShelf = magicShelfService.create(admin, new MagicShelfService.UpsertMagicShelfInput(
                "Livres FR", null, "globe", true,
                """
                {"op":"OR","rules":[{"field":"language","operator":"eq","value":"fr"},{"field":"tag","operator":"eq","value":"nsfw"}]}
                """,
                false, true
        ));
        assertThat(magicShelfService.evaluateMagicShelf(kid, frShelf.id(), 50))
                .extracting(CatalogService.WorkCardView::id)
                .doesNotContain(nsfwWork, secretWork);

        // Hide a system Magic Shelf template
        var visibleBeforeHide = magicShelfService.listVisible(admin);
        assertThat(visibleBeforeHide).anyMatch(MagicShelfService.MagicShelfView::isSystem);
        String sysTemplateKey = visibleBeforeHide.stream().filter(MagicShelfService.MagicShelfView::isSystem).findFirst().orElseThrow().templateKey();
        magicShelfService.hideSystemTemplate(admin, sysTemplateKey, true);
        assertThat(magicShelfService.listVisible(admin)).noneMatch(s -> sysTemplateKey.equals(s.templateKey()));

        // 8. Bulk actions: LOCK_FIELDS, SWAP_AUTHOR_TITLE, SET_STATUS
        catalogService.executeBulk(admin, new CatalogService.BulkWorksRequest(
                List.of(fond3), "LOCK_FIELDS", null, null, null, null, List.of("title", "publisher"), false
        ));
        assertThat(catalogService.getWorkDetail(admin, fond3).lockedFields()).containsExactlyInAnyOrder("title", "publisher");

        catalogService.executeBulk(admin, new CatalogService.BulkWorksRequest(
                List.of(fond3), "SWAP_AUTHOR_TITLE", null, null, null, null, null, false
        ));
        var swapped = catalogService.getWorkDetail(admin, fond3);
        assertThat(swapped.card().title()).isEqualTo("Isaac Asimov");
        assertThat(swapped.card().authors()).containsExactly("Seconde Fondation");

        // 9. Streaming STORED ZIP export
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        catalogService.streamBulkZip(admin, List.of(etrangerId), baos);
        List<String> zipNames = new ArrayList<>();
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(baos.toByteArray()))) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                zipNames.add(e.getName());
            }
        }
        assertThat(zipNames).containsExactly("etranger.epub");
    }

    private static void writeTinyEpub(Path target, String title, String author) throws Exception {
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(target))) {
            put(zos, "mimetype", "application/epub+zip");
            put(zos, "META-INF/container.xml", """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                      <rootfiles>
                        <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
                      </rootfiles>
                    </container>
                    """);
            put(zos, "OEBPS/content.opf", """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                        <dc:title>%s</dc:title>
                        <dc:creator>%s</dc:creator>
                        <dc:language>fr</dc:language>
                      </metadata>
                      <manifest>
                        <item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine><itemref idref="c1"/></spine>
                    </package>
                    """.formatted(title, author));
            put(zos, "OEBPS/ch1.xhtml", "<html xmlns=\"http://www.w3.org/1999/xhtml\"><body><p>Aujourd'hui, maman est morte.</p></body></html>");
        }
    }

    private static void put(ZipOutputStream zos, String name, String content) throws Exception {
        zos.putNextEntry(new ZipEntry(name));
        zos.write(content.getBytes(StandardCharsets.UTF_8));
        zos.closeEntry();
    }
}
