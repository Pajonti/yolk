package eu.pajonti.yolk.shared;

import eu.pajonti.yolk.jooq.tables.Libraries;
import eu.pajonti.yolk.jooq.tables.MagicShelves;
import eu.pajonti.yolk.jooq.tables.Works;
import eu.pajonti.yolk.ops.DbIntegrityService;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.text.Normalizer;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
class V002SchemaAndFts5IntegrationTest {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("yolk.config-dir", () -> tempDir.toAbsolutePath().toString());
        registry.add("yolk.auth.argon2-memory-kib", () -> 4096);
    }

    @Autowired
    @Qualifier("writeDsl")
    private DSLContext writeDsl;

    @Autowired
    @Qualifier("readDsl")
    private DSLContext readDsl;

    @Autowired
    private CoverStorageService coverStorageService;

    @Autowired
    private DbIntegrityService dbIntegrityService;

    @Test
    void v002SeedsSystemMagicShelvesAndSupportsDiacriticInsensitiveWorksFts5() throws Exception {
        Integer systemShelves = readDsl.selectCount()
                .from(MagicShelves.MAGIC_SHELVES)
                .where(MagicShelves.MAGIC_SHELVES.IS_SYSTEM.eq(1))
                .fetchOne(0, Integer.class);
        assertThat(systemShelves).isEqualTo(6);

        String now = Instant.now().toString();
        String libId = UUID.randomUUID().toString();
        String workId = UUID.randomUUID().toString();

        writeDsl.insertInto(Libraries.LIBRARIES)
                .set(Libraries.LIBRARIES.ID, libId)
                .set(Libraries.LIBRARIES.NAME, "Romans FR")
                .set(Libraries.LIBRARIES.MEDIA_TYPE, "BOOK")
                .set(Libraries.LIBRARIES.CREATED_AT, now)
                .set(Libraries.LIBRARIES.UPDATED_AT, now)
                .execute();

        writeDsl.insertInto(Works.WORKS)
                .set(Works.WORKS.ID, workId)
                .set(Works.WORKS.UUID, UUID.randomUUID().toString())
                .set(Works.WORKS.LIBRARY_ID, libId)
                .set(Works.WORKS.TITLE, "L'Étranger")
                .set(Works.WORKS.SORT_TITLE, TextNormalizer.titleSortKey("L'Étranger"))
                .set(Works.WORKS.FTS_AUTHORS_TEXT, "Albert Camus")
                .set(Works.WORKS.ADDED_AT, now)
                .set(Works.WORKS.UPDATED_AT, now)
                .execute();

        List<String> noAccent = readDsl.fetch("SELECT work_id FROM works_fts WHERE works_fts MATCH ?", "Etranger")
                .getValues(0, String.class);
        String nfdQuery = Normalizer.normalize("Étranger", Normalizer.Form.NFD);
        List<String> nfdMatch = readDsl.fetch("SELECT work_id FROM works_fts WHERE works_fts MATCH ?", nfdQuery)
                .getValues(0, String.class);

        assertThat(noAccent).contains(workId);
        assertThat(nfdMatch).contains(workId);

        // Cover multi-resolution thumbnails + 2x2 series mosaic
        BufferedImage img = new BufferedImage(400, 600, BufferedImage.TYPE_INT_RGB);
        var g = img.createGraphics();
        g.setColor(new Color(4, 120, 87));
        g.fillRect(0, 0, 400, 600);
        g.dispose();
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        ImageIO.write(img, "png", png);

        CoverStorageService.StoredCover stored = coverStorageService.storeCoverBytes(workId, CoverStorageService.CoverSlot.BOOK, png.toByteArray());
        assertThat(stored.hash()).hasSize(16);
        assertThat(coverStorageService.resolveCoverVariant(workId, CoverStorageService.CoverSlot.BOOK, CoverStorageService.CoverSize.SM)).isPresent();
        assertThat(coverStorageService.resolveCoverVariant(workId, CoverStorageService.CoverSlot.BOOK, CoverStorageService.CoverSize.MD)).isPresent();
        assertThat(coverStorageService.buildOrGetSeriesMosaic("series-1", List.of(workId))).isPresent();

        DbIntegrityService.DbCheckReport report = dbIntegrityService.check();
        assertThat(report.integrityOk()).isTrue();
        assertThat(report.foreignKeysOk()).isTrue();
    }
}
