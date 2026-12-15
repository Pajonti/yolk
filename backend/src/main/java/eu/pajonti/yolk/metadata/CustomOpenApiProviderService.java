package eu.pajonti.yolk.metadata;

import eu.pajonti.yolk.jooq.tables.CustomMetadataProviders;
import eu.pajonti.yolk.jooq.tables.records.CustomMetadataProvidersRecord;
import eu.pajonti.yolk.security.SecretCryptoService;
import eu.pajonti.yolk.security.SsrfGuard;
import org.jooq.DSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.UriComponentsBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Audiobookshelf-compatible Custom OpenAPI 3.0 Metadata Providers (REQ-05-01):
 * Calls GET {baseUrl}/search?query=&author=&isbn=&mediaType= with encrypted Authorization header via SsrfGuard.SERVICE.
 */
@Service
public class CustomOpenApiProviderService {

    private static final Logger log = LoggerFactory.getLogger(CustomOpenApiProviderService.class);

    public record CustomProviderView(
            String id,
            String name,
            String mediaType,
            String baseUrl,
            boolean hasAuthHeader,
            boolean enabled,
            int priority
    ) {}

    public record UpsertCustomProviderInput(
            String name,
            String mediaType,
            String baseUrl,
            String authHeader,
            Boolean enabled,
            Integer priority
    ) {}

    private final DSLContext writeDsl;
    private final DSLContext readDsl;
    private final SecretCryptoService crypto;
    private final SsrfGuard ssrfGuard;
    private final ObjectMapper objectMapper;
    private final RestClient restClient = RestClient.builder().build();

    public CustomOpenApiProviderService(
            @Qualifier("writeDsl") DSLContext writeDsl,
            @Qualifier("readDsl") DSLContext readDsl,
            SecretCryptoService crypto,
            SsrfGuard ssrfGuard,
            ObjectMapper objectMapper
    ) {
        this.writeDsl = writeDsl;
        this.readDsl = readDsl;
        this.crypto = crypto;
        this.ssrfGuard = ssrfGuard;
        this.objectMapper = objectMapper;
    }

    public List<CustomProviderView> listAll() {
        return readDsl.selectFrom(CustomMetadataProviders.CUSTOM_METADATA_PROVIDERS)
                .orderBy(CustomMetadataProviders.CUSTOM_METADATA_PROVIDERS.PRIORITY.asc())
                .fetch(this::toView);
    }

    @Transactional
    public CustomProviderView create(UpsertCustomProviderInput input) {
        if (input.name() == null || input.name().isBlank() || input.baseUrl() == null || input.baseUrl().isBlank()) {
            throw new IllegalArgumentException("Provider name and baseUrl are required");
        }
        String cleanUrl = input.baseUrl().trim().replaceAll("/+$", "");
        ssrfGuard.validateUri(URI.create(cleanUrl), SsrfGuard.Policy.SERVICE);

        String id = UUID.randomUUID().toString();
        String now = Instant.now().toString();
        String encAuth = (input.authHeader() != null && !input.authHeader().isBlank())
                ? crypto.encrypt(input.authHeader().trim())
                : null;

        writeDsl.insertInto(CustomMetadataProviders.CUSTOM_METADATA_PROVIDERS)
                .set(CustomMetadataProviders.CUSTOM_METADATA_PROVIDERS.ID, id)
                .set(CustomMetadataProviders.CUSTOM_METADATA_PROVIDERS.NAME, input.name().trim())
                .set(CustomMetadataProviders.CUSTOM_METADATA_PROVIDERS.MEDIA_TYPE, input.mediaType() == null ? "ALL" : input.mediaType().toUpperCase())
                .set(CustomMetadataProviders.CUSTOM_METADATA_PROVIDERS.BASE_URL, cleanUrl)
                .set(CustomMetadataProviders.CUSTOM_METADATA_PROVIDERS.AUTH_HEADER_ENC, encAuth)
                .set(CustomMetadataProviders.CUSTOM_METADATA_PROVIDERS.ENABLED, input.enabled() == null || input.enabled() ? 1 : 0)
                .set(CustomMetadataProviders.CUSTOM_METADATA_PROVIDERS.PRIORITY, input.priority() == null ? 50 : input.priority())
                .set(CustomMetadataProviders.CUSTOM_METADATA_PROVIDERS.CREATED_AT, now)
                .set(CustomMetadataProviders.CUSTOM_METADATA_PROVIDERS.UPDATED_AT, now)
                .execute();

        return toView(writeDsl.selectFrom(CustomMetadataProviders.CUSTOM_METADATA_PROVIDERS)
                .where(CustomMetadataProviders.CUSTOM_METADATA_PROVIDERS.ID.eq(id)).fetchOne());
    }

    @Transactional
    public void delete(String id) {
        int count = writeDsl.deleteFrom(CustomMetadataProviders.CUSTOM_METADATA_PROVIDERS)
                .where(CustomMetadataProviders.CUSTOM_METADATA_PROVIDERS.ID.eq(id))
                .execute();
        if (count == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Custom provider not found");
        }
    }

    public List<MetadataCandidate> searchProvider(CustomMetadataProvidersRecord rec, MetadataQuery query) {
        try {
            var builder = UriComponentsBuilder.fromUriString(rec.getBaseUrl() + "/search")
                    .queryParam("query", query.title() != null ? query.title() : query.primarySearchText());
            if (query.author() != null && !query.author().isBlank()) builder.queryParam("author", query.author());
            if (query.isbn() != null && !query.isbn().isBlank()) builder.queryParam("isbn", query.isbn());
            if (query.mediaType() != null && !query.mediaType().isBlank()) builder.queryParam("mediaType", query.mediaType());

            URI uri = builder.build().encode().toUri();
            ssrfGuard.validateUri(uri, SsrfGuard.Policy.SERVICE);

            var reqSpec = restClient.get().uri(uri);
            if (rec.getAuthHeaderEnc() != null && !rec.getAuthHeaderEnc().isBlank()) {
                reqSpec = reqSpec.header("Authorization", crypto.decrypt(rec.getAuthHeaderEnc()));
            }
            String raw = reqSpec.retrieve().body(String.class);
            JsonNode root = objectMapper.readTree(raw);
            JsonNode matches = root.path("matches").isArray() ? root.path("matches") : (root.isArray() ? root : null);
            if (matches == null) return List.of();

            List<MetadataCandidate> out = new ArrayList<>();
            int idx = 0;
            for (JsonNode m : matches) {
                List<String> authors = new ArrayList<>();
                if (m.has("author") && m.get("author").isTextual()) authors.add(m.get("author").asText());
                if (m.path("authors").isArray()) {
                    for (JsonNode a : m.path("authors")) authors.add(a.asText());
                }
                List<String> narrators = new ArrayList<>();
                if (m.has("narrator") && m.get("narrator").isTextual()) narrators.add(m.get("narrator").asText());

                String seriesName = null;
                String seriesPos = null;
                if (m.path("series").isArray() && !m.path("series").isEmpty()) {
                    seriesName = m.path("series").get(0).path("series").asText(null);
                    seriesPos = m.path("series").get(0).path("sequence").asText(null);
                }

                out.add(MetadataCandidate.builder("custom:" + rec.getName(), m.path("id").asText("ext-" + idx++))
                        .confidence(0.86)
                        .title(m.path("title").asText(null))
                        .subtitle(m.path("subtitle").asText(null))
                        .description(m.path("description").asText(null))
                        .authors(authors)
                        .narrators(narrators)
                        .publisher(m.path("publisher").asText(null))
                        .publishedYear(m.has("publishedYear") ? parseYearInt(m.path("publishedYear").asText()) : null)
                        .language(m.path("language").asText(null))
                        .isbn13(m.path("isbn").asText(null))
                        .asin(m.path("asin").asText(null))
                        .seriesName(seriesName)
                        .seriesPosition(seriesPos)
                        .coverUrl(m.path("cover").asText(null))
                        .durationSeconds(m.has("duration") ? m.path("duration").asDouble() * 60.0 : null)
                        .build());
            }
            return out;
        } catch (Exception e) {
            log.debug("Custom OpenAPI provider {} search failed: {}", rec.getName(), e.getMessage());
            return List.of();
        }
    }

    public List<CustomMetadataProvidersRecord> listEnabledRecords() {
        return readDsl.selectFrom(CustomMetadataProviders.CUSTOM_METADATA_PROVIDERS)
                .where(CustomMetadataProviders.CUSTOM_METADATA_PROVIDERS.ENABLED.eq(1))
                .orderBy(CustomMetadataProviders.CUSTOM_METADATA_PROVIDERS.PRIORITY.asc())
                .fetch();
    }

    private Integer parseYearInt(String s) {
        if (s == null || !s.matches("\\d{4}")) return null;
        return Integer.parseInt(s);
    }

    private CustomProviderView toView(CustomMetadataProvidersRecord r) {
        return new CustomProviderView(
                r.getId(), r.getName(), r.getMediaType(), r.getBaseUrl(),
                r.getAuthHeaderEnc() != null && !r.getAuthHeaderEnc().isBlank(),
                r.getEnabled() == 1, r.getPriority()
        );
    }
}
