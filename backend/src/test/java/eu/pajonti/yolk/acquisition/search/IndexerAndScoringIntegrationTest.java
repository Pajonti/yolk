package eu.pajonti.yolk.acquisition.search;

import com.sun.net.httpserver.HttpServer;
import eu.pajonti.yolk.catalog.LibraryService;
import eu.pajonti.yolk.jooq.tables.Contributors;
import eu.pajonti.yolk.jooq.tables.WorkContributors;
import eu.pajonti.yolk.jooq.tables.WorkIdentifiers;
import eu.pajonti.yolk.jooq.tables.Works;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
class IndexerAndScoringIntegrationTest {

    static final Path TEMP_ROOT;

    static {
        try {
            TEMP_ROOT = Files.createTempDirectory("yolk-phase2-search-");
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
        r.add("yolk.cache-dir", () -> TEMP_ROOT.resolve("cache").toString());
        r.add("yolk.allow-loopback-services", () -> "true");
    }

    @Autowired ProfilesService profilesService;
    @Autowired IndexerService indexerService;
    @Autowired ReleaseDecisionEngine decisionEngine;
    @Autowired LibraryService libraryService;
    @Autowired @Qualifier("writeDsl") DSLContext writeDsl;

    @Test
    void queryCascadeHandlesIsbnNumbersAndFrenchElisions() {
        var cascade = QueryCascadeBuilder.buildCascade("L'Étranger : Tome deux", "Albert Camus", List.of("978-2-07-036002-4"));
        assertThat(cascade).anyMatch(v -> v.level() == 1 && "9782070360024".equals(v.query()));
        assertThat(cascade).anyMatch(v -> v.level() == 2 && v.query().contains("l etranger") && v.query().contains("camus"));
        assertThat(cascade).anyMatch(v -> v.level() == 4 && v.strategy().equals("ELIDED_ARTICLE_STRIPPED") && v.query().startsWith("etranger"));

        var volCascade = QueryCascadeBuilder.buildCascade("Dune Tome deux", "Frank Herbert", List.of());
        assertThat(volCascade).anyMatch(v -> v.level() == 3 && v.query().contains("dune 2"));
    }

    @Test
    void prowlarrSyncWith100xxxAndAntiWipePlusCannedDetectorQuotaCooldownAndScoring() throws Exception {
        AtomicBoolean prowlarrReturnEmpty = new AtomicBoolean(false);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);

        // Mock Prowlarr API returning a MAM-like indexer with 100xxx category and seed criteria
        server.createContext("/prowlarr/api/v1/indexer", ex -> {
            String body = prowlarrReturnEmpty.get() ? "[]" : """
                    [
                      {
                        "id": 42,
                        "name": "MyAnonamouse-Mock",
                        "enable": true,
                        "protocol": "torrent",
                        "priority": 10,
                        "capabilities": {
                          "categories": [
                            {"id": 7000, "subCategories": [{"id": 7020}, {"id": 100042}]}
                          ]
                        },
                        "fields": [
                          {"name": "seedCriteria.seedRatio", "value": 2.0},
                          {"name": "seedCriteria.seedTime", "value": 4320}
                        ]
                      }
                    ]
                    """;
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });

        // Good Torznab indexer (serves caps + relevant & noisy candidates)
        server.createContext("/good/api", ex -> {
            String q = ex.getRequestURI().getQuery() == null ? "" : ex.getRequestURI().getQuery();
            String xml;
            if (q.contains("t=caps")) {
                xml = """
                        <?xml version="1.0" encoding="UTF-8"?>
                        <caps>
                          <server title="GoodTorznab"/>
                          <searching><book-search available="yes"/><audio-search available="yes"/></searching>
                          <categories><category id="7000"><subcat id="7020"/></category></categories>
                        </caps>
                        """;
            } else {
                xml = """
                        <?xml version="1.0" encoding="UTF-8"?>
                        <rss version="2.0" xmlns:torznab="http://torznab.com/schemas/2015/feed">
                          <channel>
                            <item>
                              <title>Frank Herbert - Dune (1965) [FRENCH] RETAIL EPUB</title>
                              <guid>guid-good-epub</guid>
                              <enclosure url="http://127.0.0.1/dl/good.torrent" length="2400000" type="application/x-bittorrent"/>
                              <torznab:attr name="seeders" value="48"/>
                              <torznab:attr name="peers" value="52"/>
                              <torznab:attr name="downloadvolumefactor" value="0"/>
                              <torznab:attr name="infohash" value="aaaa1111bbbb2222cccc3333dddd4444eeee5555"/>
                            </item>
                            <item>
                              <title>Frank Herbert - Dune (1965) [FR] PDF</title>
                              <guid>guid-good-pdf</guid>
                              <enclosure url="http://127.0.0.1/dl/pdf.torrent" length="14000000" type="application/x-bittorrent"/>
                              <torznab:attr name="seeders" value="12"/>
                              <torznab:attr name="infohash" value="bbbb1111bbbb2222cccc3333dddd4444eeee5555"/>
                            </item>
                            <item>
                              <title>Dune 2021 1080p WEB-DL x265 Frank Herbert</title>
                              <guid>guid-noise-video</guid>
                              <enclosure url="http://127.0.0.1/dl/noise.torrent" length="4000000000" type="application/x-bittorrent"/>
                              <torznab:attr name="seeders" value="500"/>
                            </item>
                            <item>
                              <title>Frank Herbert - Dune Summary Study Guide EPUB</title>
                              <guid>guid-reject-word</guid>
                              <enclosure url="http://127.0.0.1/dl/summary.torrent" length="500000" type="application/x-bittorrent"/>
                              <torznab:attr name="seeders" value="15"/>
                            </item>
                            <item>
                              <title>Frank Herbert - Dune [GERMAN] EPUB</title>
                              <guid>guid-wrong-lang</guid>
                              <enclosure url="http://127.0.0.1/dl/de.torrent" length="2000000" type="application/x-bittorrent"/>
                              <torznab:attr name="seeders" value="10"/>
                            </item>
                            <item>
                              <title>Frank Herbert - Dune Complete Series Box Set EPUB</title>
                              <guid>guid-pack</guid>
                              <enclosure url="http://127.0.0.1/dl/pack.torrent" length="15000000" type="application/x-bittorrent"/>
                              <torznab:attr name="seeders" value="20"/>
                            </item>
                            <item>
                              <title>Frank Herbert - Dune Dead Torrent EPUB</title>
                              <guid>guid-dead</guid>
                              <enclosure url="http://127.0.0.1/dl/dead.torrent" length="2000000" type="application/x-bittorrent"/>
                              <torznab:attr name="seeders" value="0"/>
                            </item>
                          </channel>
                        </rss>
                        """;
            }
            byte[] bytes = xml.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/xml");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });

        // Canned/unrelated frontpage feed indexer
        server.createContext("/canned/api", ex -> {
            String xml = """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <rss version="2.0"><channel>
                      <item><title>Cooking With Potatoes EPUB</title><guid>c1</guid></item>
                      <item><title>Gardening Basics 2024 EPUB</title><guid>c2</guid></item>
                      <item><title>Linux Kernel Internals PDF</title><guid>c3</guid></item>
                      <item><title>Origami Dragons Handbook EPUB</title><guid>c4</guid></item>
                    </channel></rss>
                    """;
            byte[] bytes = xml.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });

        // Rate-limited indexer returning 429
        server.createContext("/ratelimit/api", ex -> {
            ex.sendResponseHeaders(429, -1);
            ex.close();
        });

        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();

            // 1. Prowlarr sync + 100xxx category + anti-wipe guard
            var pr = indexerService.createProwlarrInstance(new IndexerService.UpsertProwlarrInput(
                    "LocalProwlarr", base + "/prowlarr", "pr-secret", true, List.of(7000, 7020)
            ));
            var sync1 = indexerService.syncProwlarr(pr.id());
            assertThat(sync1.ok()).isTrue();
            assertThat(sync1.imported()).isEqualTo(1);
            var synced = indexerService.listIndexers().stream().filter(i -> i.name().equals("MyAnonamouse-Mock")).findFirst().orElseThrow();
            assertThat(synced.categories()).contains(7020, 100042);
            assertThat(synced.seedRatioLimit()).isEqualTo(2.0);
            assertThat(synced.seedTimeMinutes()).isEqualTo(4320);

            prowlarrReturnEmpty.set(true);
            var sync2 = indexerService.syncProwlarr(pr.id());
            assertThat(sync2.antiWipeTriggered()).isTrue();
            assertThat(indexerService.listIndexers()).anyMatch(i -> i.id().equals(synced.id()));
            // Disable Prowlarr mock indexer so it doesn't hit non-existent /prowlarr/42/api during search test
            indexerService.updateIndexer(synced.id(), new IndexerService.UpsertIndexerInput(
                    null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, false
            ));

            // 2. Register good, canned, and 429 indexers
            var goodIdx = indexerService.createIndexer(new IndexerService.UpsertIndexerInput(
                    "GoodIdx", "TORZNAB", base + "/good/api", "k1", List.of(7020), true, 10, true, true, true, false, 10, null, null, null, true
            ));
            var caps = indexerService.testIndexerCaps(goodIdx.id());
            assertThat(caps.ok()).isTrue();
            assertThat(caps.serverTitle()).isEqualTo("GoodTorznab");
            assertThat(caps.supportsBookSearch()).isTrue();

            indexerService.createIndexer(new IndexerService.UpsertIndexerInput(
                    "CannedIdx", "TORZNAB", base + "/canned/api", null, List.of(7020), true, 20, true, true, true, false, 10, null, null, null, true
            ));
            var rateIdx = indexerService.createIndexer(new IndexerService.UpsertIndexerInput(
                    "RateLimitIdx", "TORZNAB", base + "/ratelimit/api", null, List.of(7020), true, 30, true, true, true, false, 10, null, null, null, true
            ));

            // 3. Create a Dune work in SQLite
            Path libDir = TEMP_ROOT.resolve("libraries/books");
            Files.createDirectories(libDir);
            var lib = libraryService.create(new LibraryService.CreateLibraryInput(
                    "Books", "BOOK", "BOOK_PER_FOLDER", null, null, null, false, null, null,
                    null, null, null, List.of(new LibraryService.CreateRootInput(libDir.toString(), "ANY", true)), null
            ));
            String workId = UUID.randomUUID().toString();
            String authorId = UUID.randomUUID().toString();
            String now = Instant.now().toString();
            writeDsl.insertInto(Works.WORKS)
                    .set(Works.WORKS.ID, workId)
                    .set(Works.WORKS.UUID, UUID.randomUUID().toString())
                    .set(Works.WORKS.LIBRARY_ID, lib.id())
                    .set(Works.WORKS.MEDIA_MODE, "EBOOK")
                    .set(Works.WORKS.TITLE, "Dune")
                    .set(Works.WORKS.SORT_TITLE, "dune")
                    .set(Works.WORKS.PUBLISHED_YEAR, 1965)
                    .set(Works.WORKS.ADDED_AT, now)
                    .set(Works.WORKS.UPDATED_AT, now)
                    .execute();
            writeDsl.insertInto(Contributors.CONTRIBUTORS)
                    .set(Contributors.CONTRIBUTORS.ID, authorId)
                    .set(Contributors.CONTRIBUTORS.NAME, "Frank Herbert")
                    .set(Contributors.CONTRIBUTORS.SORT_NAME, "Herbert, Frank")
                    .set(Contributors.CONTRIBUTORS.NORMALIZED_NAME, "frank herbert")
                    .set(Contributors.CONTRIBUTORS.CREATED_AT, now)
                    .set(Contributors.CONTRIBUTORS.UPDATED_AT, now)
                    .execute();
            writeDsl.insertInto(WorkContributors.WORK_CONTRIBUTORS)
                    .set(WorkContributors.WORK_CONTRIBUTORS.WORK_ID, workId)
                    .set(WorkContributors.WORK_CONTRIBUTORS.CONTRIBUTOR_ID, authorId)
                    .set(WorkContributors.WORK_CONTRIBUTORS.ROLE, "AUTHOR")
                    .set(WorkContributors.WORK_CONTRIBUTORS.SORT_ORDER, 0)
                    .execute();
            writeDsl.insertInto(WorkIdentifiers.WORK_IDENTIFIERS)
                    .set(WorkIdentifiers.WORK_IDENTIFIERS.ID, UUID.randomUUID().toString())
                    .set(WorkIdentifiers.WORK_IDENTIFIERS.WORK_ID, workId)
                    .set(WorkIdentifiers.WORK_IDENTIFIERS.PROVIDER_TYPE, "isbn13")
                    .set(WorkIdentifiers.WORK_IDENTIFIERS.EXTERNAL_ID, "9780441172719")
                    .set(WorkIdentifiers.WORK_IDENTIFIERS.CREATED_AT, now)
                    .execute();

            // 4. Execute automatic search through ReleaseDecisionEngine
            var result = decisionEngine.searchWork(workId, "EBOOK", true);
            assertThat(result.accepted()).hasSize(2);
            assertThat(result.accepted().getFirst().release().guid()).isEqualTo("guid-good-epub");
            assertThat(result.accepted().getFirst().score().total())
                    .isGreaterThan(result.accepted().get(1).score().total());

            // Verify explainable rejection specs
            assertThat(result.rejected()).anyMatch(r -> r.release().guid().equals("guid-noise-video")
                    && r.rejections().stream().anyMatch(rej -> rej.spec().equals("NonBookNoiseSpec")));
            assertThat(result.rejected()).anyMatch(r -> r.release().guid().equals("guid-reject-word")
                    && r.rejections().stream().anyMatch(rej -> rej.spec().equals("RejectWordsSpec")));
            assertThat(result.rejected()).anyMatch(r -> r.release().guid().equals("guid-wrong-lang")
                    && r.rejections().stream().anyMatch(rej -> rej.spec().equals("LanguageSpec")));
            assertThat(result.rejected()).anyMatch(r -> r.release().guid().equals("guid-pack")
                    && r.rejections().stream().anyMatch(rej -> rej.spec().equals("MultiBookPackSpec")));
            assertThat(result.rejected()).anyMatch(r -> r.release().guid().equals("guid-dead")
                    && r.rejections().stream().anyMatch(rej -> rej.spec().equals("DeadTorrentSpec")));

            // Verify canned feed was filtered & rate-limited indexer entered cooldown
            assertThat(result.debug().indexerTraces()).anyMatch(t -> t.indexerName().equals("CannedIdx") && t.cannedFeedFiltered());
            var reloadedRate = indexerService.listIndexers().stream().filter(i -> i.id().equals(rateIdx.id())).findFirst().orElseThrow();
            assertThat(reloadedRate.consecutiveFailures()).isEqualTo(1);
            assertThat(reloadedRate.cooldownUntil()).isNotNull();

            // Verify 24h rolling quota cap enforcement
            var tightIdx = indexerService.createIndexer(new IndexerService.UpsertIndexerInput(
                    "TightQuota", "TORZNAB", base + "/good/api", null, List.of(7020), true, 50, true, true, true, false, 2, null, null, null, true
            ));
            assertThat(indexerService.tryConsumeQuota(tightIdx.id(), "SEARCH")).isTrue();
            assertThat(indexerService.tryConsumeQuota(tightIdx.id(), "SEARCH")).isTrue();
            assertThat(indexerService.tryConsumeQuota(tightIdx.id(), "SEARCH")).isFalse();
        } finally {
            server.stop(0);
        }
    }
}
