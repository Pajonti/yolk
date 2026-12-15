package eu.pajonti.yolk.metadata;

import com.sun.net.httpserver.HttpServer;
import eu.pajonti.yolk.catalog.LibraryService;
import eu.pajonti.yolk.jooq.tables.Works;
import eu.pajonti.yolk.jooq.tables.records.WorksRecord;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
class MetadataAndIsbnIntegrationTest {

    @TempDir
    static Path tempRoot;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("yolk.config-dir", () -> tempRoot.resolve("config").toAbsolutePath().toString());
        registry.add("yolk.auth.argon2-memory-kib", () -> 4096);
    }

    @Autowired
    private MetadataAggregatorService aggregator;

    @Autowired
    private CustomOpenApiProviderService customProviderService;

    @Autowired
    private PhysicalBookAndIsbnService physicalBookService;

    @Autowired
    private LibraryService libraryService;

    @Autowired
    @Qualifier("writeDsl")
    private DSLContext writeDsl;

    @Autowired
    @Qualifier("readDsl")
    private DSLContext readDsl;

    @Test
    void mergesByPriorityMatrixRespectsLocksQueuesReviewAndQueriesCustomOpenApiProvider() throws Exception {
        assertThat(aggregator.listProviders()).hasSizeGreaterThanOrEqualTo(9);

        LibraryService.LibraryView lib = libraryService.create(new LibraryService.CreateLibraryInput(
                "Physiques & Métadonnées", "BOOK", "BOOK_PER_FILE", "SAFE_COPY_ON_WRITE",
                null, null, false, null, null, List.of(), List.of(), List.of(), List.of(), List.of()
        ));

        // 1. Priority matrix p1->p4 merge
        MetadataCandidate fromBnf = MetadataCandidate.builder("bnf", "ark-1")
                .title("Dune (Édition Française)")
                .authors(List.of("Frank Herbert"))
                .publisher("Robert Laffont")
                .build();
        MetadataCandidate fromHardcover = MetadataCandidate.builder("hardcover", "hc-42")
                .title("Dune")
                .description("Long rich epic description on Arrakis.")
                .seriesName("Dune")
                .seriesPosition("1")
                .moods(List.of("epic", "philosophical"))
                .build();

        MetadataCandidate merged = aggregator.mergeByPriorityMatrix(
                List.of(fromHardcover, fromBnf),
                Map.of("title", List.of("bnf", "hardcover"), "description", List.of("hardcover", "bnf"), "series", List.of("hardcover"))
        );
        assertThat(merged.title()).isEqualTo("Dune (Édition Française)");
        assertThat(merged.description()).contains("Arrakis");
        assertThat(merged.seriesName()).isEqualTo("Dune");

        // 2. Create physical book, lock 'title', apply metadata -> title stays locked, description & series updated
        String workId = physicalBookService.createPhysicalBook(new PhysicalBookAndIsbnService.CreatePhysicalBookInput(
                lib.id(), "Mon Titre Verrouillé", null, List.of("Frank Herbert"),
                null, null, "fr", null, null, "9780441172719", null, null, null
        ));
        writeDsl.update(Works.WORKS)
                .set(Works.WORKS.LOCKED_FIELDS_JSON, "[\"title\"]")
                .where(Works.WORKS.ID.eq(workId))
                .execute();

        var review = aggregator.queueReviewProposal(workId, "hardcover", List.of(fromHardcover));
        assertThat(aggregator.listReviewQueue("PENDING")).extracting(MetadataAggregatorService.ReviewProposalView::id).contains(review.id());

        aggregator.resolveReviewProposal(review.id(), true, 0, Set.of());
        WorksRecord after = readDsl.selectFrom(Works.WORKS).where(Works.WORKS.ID.eq(workId)).fetchOne();
        assertThat(after.getTitle()).isEqualTo("Mon Titre Verrouillé");
        assertThat(after.getDescription()).contains("Arrakis");
        assertThat(after.getFtsSeriesText()).contains("Dune");

        // 3. Custom OpenAPI 3.0 provider queried against local mock HTTP server (with encrypted auth header)
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/search", exchange -> {
                String auth = exchange.getRequestHeaders().getFirst("Authorization");
                byte[] body = "Bearer secret-tok".equals(auth)
                        ? "{\"matches\":[{\"id\":\"c1\",\"title\":\"Hyperion\",\"author\":\"Dan Simmons\",\"publishedYear\":\"1989\"}]}".getBytes(StandardCharsets.UTF_8)
                        : "{\"matches\":[]}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
            server.start();
            int port = server.getAddress().getPort();

            var cp = customProviderService.create(new CustomOpenApiProviderService.UpsertCustomProviderInput(
                    "LocalMockABS", "BOOK", "http://127.0.0.1:" + port, "Bearer secret-tok", true, 10
            ));
            assertThat(cp.hasAuthHeader()).isTrue();

            List<MetadataCandidate> hits = aggregator.searchAll(
                    new MetadataQuery("Hyperion", "Dan Simmons", null, null, "BOOK", null, null),
                    List.of("custom:LocalMockABS")
            );
            assertThat(hits).hasSize(1);
            assertThat(hits.getFirst().title()).isEqualTo("Hyperion");
            assertThat(hits.getFirst().publishedYear()).isEqualTo(1989);
        } finally {
            server.stop(0);
        }

        // 4. Bulk ISBN import: validates checksums, strips Excel formatting, deduplicates existing 9780441172719
        String rawIsbns = """
                isbn
                ="9780441172719"
                978-2-07-036002-4
                0-306-40615-2
                9780000000000
                """;
        PhysicalBookAndIsbnService.IsbnImportReport report = physicalBookService.importBulkIsbns(lib.id(), rawIsbns, false);
        assertThat(report.validIsbns()).isEqualTo(3);
        assertThat(report.skippedDuplicates()).isEqualTo(1);
        assertThat(report.created()).isEqualTo(2);
        assertThat(report.invalidEntries()).containsExactly("9780000000000");
    }
}
