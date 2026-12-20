package eu.pajonti.yolk.metadata.manager;

import eu.pajonti.yolk.catalog.CatalogService;
import eu.pajonti.yolk.catalog.LibraryService;
import eu.pajonti.yolk.catalog.customfields.CustomFieldService;
import eu.pajonti.yolk.ingestion.WorkUpsertService;
import eu.pajonti.yolk.ingestion.extractors.ExtractedMetadata;
import eu.pajonti.yolk.security.ContentRestrictionService;
import eu.pajonti.yolk.security.RolePreset;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.shared.CoverStorageService;
import eu.pajonti.yolk.shared.FormatSniffer;
import eu.pajonti.yolk.shelves.MagicShelfService;
import eu.pajonti.yolk.users.UserService;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MetadataManagerCustomFieldsAndCoversIntegrationTest {

    static final Path TEMP_ROOT;

    static {
        try {
            TEMP_ROOT = Files.createTempDirectory("yolk-meta-custom-covers-");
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
    @Autowired CatalogService catalogService;
    @Autowired MetadataManagerService metadataManager;
    @Autowired CustomFieldService customFieldService;
    @Autowired MagicShelfService magicShelfService;
    @Autowired ContentRestrictionService restrictionService;
    @Autowired CoverStorageService coverStorage;

    YolkPrincipal admin;
    YolkPrincipal kid;
    LibraryService.LibraryView library;
    Path libRoot;

    @BeforeAll
    void setup() throws Exception {
        userService.createRootUser("admin", "Admin", "admin@yolk.local", "AdminPass123!");
        admin = userService.toPrincipal(userService.findRecordByUsername("admin").orElseThrow(), "s1", YolkPrincipal.AuthSource.COOKIE);

        userService.createUser("kid", "Kid", "kid@yolk.local", "KidPass123!", RolePreset.USER, null, "LOCAL", null, null);
        kid = userService.toPrincipal(userService.findRecordByUsername("kid").orElseThrow(), "s2", YolkPrincipal.AuthSource.COOKIE);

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
    void metadataManagerSelectSimilarMergeSplitAndRelink() throws Exception {
        String w1 = createDummyWork("w1.epub", "Dune", "Frank Herbert", "Sci-Fi", "Chilton");
        String w2 = createDummyWork("w2.epub", "Dune Messiah", "Frank Herbrt", "SciFi", "Chilton Books");
        String w3 = createDummyWork("w3.epub", "Good Omens", "Terry Pratchett & Neil Gaiman", "Fantasy", "Gollancz");

        // Select Similar on AUTHORS detects Frank Herbert <-> Frank Herbrt
        var similarAuthors = metadataManager.findSimilar(admin, "AUTHORS", 0.78);
        assertThat(similarAuthors).isNotEmpty();
        var cluster = similarAuthors.getFirst();
        assertThat(cluster.members()).hasSize(2);

        String targetId = cluster.members().stream().filter(m -> m.name().equals("Frank Herbert")).findFirst().orElseThrow().id();
        String typoId = cluster.members().stream().filter(m -> m.name().equals("Frank Herbrt")).findFirst().orElseThrow().id();

        var merged = metadataManager.merge(admin, "AUTHORS", new MetadataManagerService.MergeRequest(targetId, List.of(typoId)), "127.0.0.1", "JUnit");
        assertThat(merged.affectedEntities()).isEqualTo(1);
        assertThat(merged.affectedWorks()).isEqualTo(1);

        // Select Similar on TAGS detects Sci-Fi <-> SciFi (compact match = 1.0)
        var similarTags = metadataManager.findSimilar(admin, "TAGS", 0.80);
        assertThat(similarTags).isNotEmpty();

        // Split combined author "Terry Pratchett & Neil Gaiman"
        String combinedId = metadataManager.listEntities(admin, "AUTHORS", "Pratchett").getFirst().id();
        var splitRes = metadataManager.split(admin, "AUTHORS", new MetadataManagerService.SplitRequest(combinedId, null, "&"), "127.0.0.1", "JUnit");
        assertThat(splitRes.affectedEntities()).isEqualTo(2);
        assertThat(metadataManager.listEntities(admin, "AUTHORS", "Gaiman")).hasSize(1);
        assertThat(metadataManager.listEntities(admin, "AUTHORS", "Pratchett")).hasSize(1);

        // Author Relink
        String gaimanId = metadataManager.listEntities(admin, "AUTHORS", "Gaiman").getFirst().id();
        var relink = metadataManager.relinkAuthor(admin, gaimanId,
                new MetadataManagerService.RelinkAuthorRequest(null, "Neil R. Gaiman", List.of(w3)), "127.0.0.1", "JUnit");
        assertThat(relink.affectedWorks()).isEqualTo(1);
        assertThat(catalogService.getWorkDetail(admin, w3).card().authors()).contains("Neil R. Gaiman");
    }

    @Test
    void customFieldsIntegrateWithMagicShelvesAndContentRestrictions() throws Exception {
        String wAllowed = createDummyWork("cf1.epub", "Clean Classic", "Author A", "Classic", "Pub");
        String wBlocked = createDummyWork("cf2.epub", "Restricted Thriller", "Author B", "Thriller", "Pub");

        var tierField = customFieldService.createDef(admin, new CustomFieldService.UpsertFieldDefRequest(
                "audience_tier", "Audience Tier", "ENUM", "Age tier", List.of("kids", "adult"), "kids", true, 1
        ), "127.0.0.1", "JUnit");
        var pagesReadField = customFieldService.createDef(admin, new CustomFieldService.UpsertFieldDefRequest(
                "spice_level", "Spice Level", "INT", "Intensity 1-5", null, null, false, 2
        ), "127.0.0.1", "JUnit");

        customFieldService.setWorkValues(admin, wAllowed, List.of(
                new CustomFieldService.SetWorkCustomValueInput(tierField.id(), null, "kids", null, null, null),
                new CustomFieldService.SetWorkCustomValueInput(pagesReadField.id(), null, null, 1.0, null, null)
        ), "127.0.0.1", "JUnit");
        customFieldService.setWorkValues(admin, wBlocked, List.of(
                new CustomFieldService.SetWorkCustomValueInput(tierField.id(), null, "adult", null, null, null),
                new CustomFieldService.SetWorkCustomValueInput(pagesReadField.id(), null, null, 5.0, null, null)
        ), "127.0.0.1", "JUnit");

        // Magic Shelf using custom.audience_tier & custom.spice_level
        String filterJson = """
                {
                  "op": "AND",
                  "rules": [
                    {"field": "custom.audience_tier", "operator": "eq", "value": "adult"},
                    {"field": "custom.spice_level", "operator": "gte", "value": 4}
                  ]
                }
                """;
        var ms = magicShelfService.create(admin, new MagicShelfService.UpsertMagicShelfInput(
                "High Intensity", "Filtered by custom fields", "flame", false, filterJson, false, false
        ));
        var worksInShelf = magicShelfService.evaluateMagicShelf(admin, ms.id(), 50);
        assertThat(worksInShelf).extracting(CatalogService.WorkCardView::id).containsExactly(wBlocked);

        // Content Restriction EXCLUDE custom field audience_tier=adult hides wBlocked from kid!
        restrictionService.replaceForUser(kid.userId(), List.of(
                new ContentRestrictionService.RestrictionRule(null,
                        ContentRestrictionService.RestrictionType.CUSTOM_FIELD,
                        ContentRestrictionService.RestrictionMode.EXCLUDE,
                        "audience_tier=adult")
        ));
        var kidPage = catalogService.queryWorks(kid, new CatalogService.CatalogFilter(
                null, library.id(), null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, "added_at", "desc", null, null, 50
        ));
        assertThat(kidPage.items()).extracting(CatalogService.WorkCardView::id)
                .contains(wAllowed)
                .doesNotContain(wBlocked);
    }

    @Test
    void smartCoverCropTrimsLetterboxAndProceduralGeneratorProduces600x900HdCover() throws Exception {
        // 1. Smart Crop: 400x600 image with 80px black letterbox bars top & bottom around a vibrant blue/gold center
        BufferedImage letterboxed = new BufferedImage(400, 600, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = letterboxed.createGraphics();
        g.setColor(Color.BLACK);
        g.fillRect(0, 0, 400, 600);
        g.setColor(new Color(40, 120, 220));
        g.fillRect(40, 80, 320, 440);
        g.setColor(Color.ORANGE);
        g.fillOval(120, 200, 160, 160);
        g.dispose();

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        ImageIO.write(letterboxed, "png", baos);
        var cropped = coverStorage.storeCoverBytes("work-crop", CoverStorageService.CoverSlot.BOOK, baos.toByteArray(), true);
        assertThat(cropped.hash()).isNotBlank();
        Path croppedFile = coverStorage.resolveCoverVariant("work-crop", CoverStorageService.CoverSlot.BOOK, CoverStorageService.CoverSize.OG).orElseThrow();
        BufferedImage decodedCropped = ImageIO.read(croppedFile.toFile());
        assertThat(decodedCropped.getHeight()).isLessThan(520);
        assertThat(decodedCropped.getWidth()).isLessThan(380);

        // 2. Procedural HD Java2D cover -> exact 600x900
        var proc = coverStorage.generateProceduralCover(
                "work-proc", CoverStorageService.CoverSlot.BOOK,
                "Le Seigneur des Anneaux", "J. R. R. Tolkien", "Terre du Milieu", "emerald"
        );
        assertThat(proc.hash()).isNotBlank();
        Path procFile = coverStorage.resolveCoverVariant("work-proc", CoverStorageService.CoverSlot.BOOK, CoverStorageService.CoverSize.OG).orElseThrow();
        BufferedImage decodedProc = ImageIO.read(procFile.toFile());
        assertThat(decodedProc.getWidth()).isEqualTo(600);
        assertThat(decodedProc.getHeight()).isEqualTo(900);
    }

    private String createDummyWork(String fileName, String title, String author, String tag, String publisher) throws Exception {
        Path p = libRoot.resolve(fileName);
        Files.writeString(p, "dummy-" + fileName);
        ExtractedMetadata meta = new ExtractedMetadata();
        meta.setTitle(title);
        meta.addAuthor(author);
        meta.addTag(tag);
        meta.setPublisher(publisher);
        return workUpsertService.upsertFileWork(library.id(), library.roots().getFirst().id(), null,
                p, fileName, FormatSniffer.DetectedFormat.EPUB, "EBOOK", "PRIMARY", false, meta);
    }
}
