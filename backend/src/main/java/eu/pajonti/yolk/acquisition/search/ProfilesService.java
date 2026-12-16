package eu.pajonti.yolk.acquisition.search;

import eu.pajonti.yolk.jooq.tables.DelayProfiles;
import eu.pajonti.yolk.jooq.tables.MetadataProfiles;
import eu.pajonti.yolk.jooq.tables.QualityProfiles;
import eu.pajonti.yolk.jooq.tables.records.DelayProfilesRecord;
import eu.pajonti.yolk.jooq.tables.records.MetadataProfilesRecord;
import eu.pajonti.yolk.jooq.tables.records.QualityProfilesRecord;
import eu.pajonti.yolk.security.AuthContext;
import eu.pajonti.yolk.users.AuditAction;
import eu.pajonti.yolk.users.AuditService;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

@Service
public class ProfilesService {

    private final DSLContext writeDsl;
    private final DSLContext readDsl;
    private final ObjectMapper objectMapper;
    private final AuditService auditService;

    public ProfilesService(
            @Qualifier("writeDsl") DSLContext writeDsl,
            @Qualifier("readDsl") DSLContext readDsl,
            ObjectMapper objectMapper,
            AuditService auditService
    ) {
        this.writeDsl = writeDsl;
        this.readDsl = readDsl;
        this.objectMapper = objectMapper;
        this.auditService = auditService;
    }

    public record QualityProfileView(
            String id,
            String name,
            String mediaType,
            List<String> formats,
            double minSizeMb,
            double maxSizeMb,
            boolean upgradeAllowed,
            String cutoffFormat,
            boolean removeReplaced,
            boolean isDefault
    ) {}

    public record UpsertQualityProfileInput(
            String name,
            String mediaType,
            List<String> formats,
            Double minSizeMb,
            Double maxSizeMb,
            Boolean upgradeAllowed,
            String cutoffFormat,
            Boolean removeReplaced,
            Boolean isDefault
    ) {}

    public record MetadataProfileView(
            String id,
            String name,
            List<String> allowedLanguages,
            double minPopularity,
            boolean skipMissingDate,
            boolean skipMissingIsbn,
            boolean skipPartsAndSets,
            boolean skipSeriesSecondary,
            boolean isDefault
    ) {}

    public record UpsertMetadataProfileInput(
            String name,
            List<String> allowedLanguages,
            Double minPopularity,
            Boolean skipMissingDate,
            Boolean skipMissingIsbn,
            Boolean skipPartsAndSets,
            Boolean skipSeriesSecondary,
            Boolean isDefault
    ) {}

    public record DelayProfileView(
            String id,
            String name,
            String preferredProtocol,
            int usenetDelayMinutes,
            int torrentDelayMinutes,
            boolean bypassIfHighestQuality,
            boolean isDefault
    ) {}

    public record UpsertDelayProfileInput(
            String name,
            String preferredProtocol,
            Integer usenetDelayMinutes,
            Integer torrentDelayMinutes,
            Boolean bypassIfHighestQuality,
            Boolean isDefault
    ) {}

    public List<QualityProfileView> listQualityProfiles() {
        return readDsl.selectFrom(QualityProfiles.QUALITY_PROFILES)
                .orderBy(QualityProfiles.QUALITY_PROFILES.MEDIA_TYPE.asc(), QualityProfiles.QUALITY_PROFILES.NAME.asc())
                .fetch(this::toQualityView);
    }

    public QualityProfileView resolveQualityProfile(String profileId, String mediaType) {
        if (profileId != null && !profileId.isBlank()) {
            QualityProfilesRecord exact = readDsl.selectFrom(QualityProfiles.QUALITY_PROFILES)
                    .where(QualityProfiles.QUALITY_PROFILES.ID.eq(profileId))
                    .fetchOne();
            if (exact != null) return toQualityView(exact);
        }
        String slot = normalizeMediaType(mediaType);
        QualityProfilesRecord def = readDsl.selectFrom(QualityProfiles.QUALITY_PROFILES)
                .where(QualityProfiles.QUALITY_PROFILES.MEDIA_TYPE.eq(slot))
                .orderBy(QualityProfiles.QUALITY_PROFILES.IS_DEFAULT.desc(), QualityProfiles.QUALITY_PROFILES.CREATED_AT.asc())
                .limit(1)
                .fetchOne();
        if (def != null) return toQualityView(def);
        return new QualityProfileView("fallback", "Default", slot, List.of("EPUB", "M4B", "MP3", "CBZ", "PDF"), 0, 0, true, null, false, true);
    }

    @Transactional
    public QualityProfileView createQualityProfile(UpsertQualityProfileInput input) {
        String id = UUID.randomUUID().toString();
        String now = Instant.now().toString();
        String mediaType = normalizeMediaType(input.mediaType());
        boolean makeDefault = Boolean.TRUE.equals(input.isDefault());
        if (makeDefault) {
            writeDsl.update(QualityProfiles.QUALITY_PROFILES)
                    .set(QualityProfiles.QUALITY_PROFILES.IS_DEFAULT, 0)
                    .where(QualityProfiles.QUALITY_PROFILES.MEDIA_TYPE.eq(mediaType))
                    .execute();
        }
        List<String> formats = cleanFormats(input.formats());
        writeDsl.insertInto(QualityProfiles.QUALITY_PROFILES)
                .set(QualityProfiles.QUALITY_PROFILES.ID, id)
                .set(QualityProfiles.QUALITY_PROFILES.NAME, requireNonBlank(input.name(), "name"))
                .set(QualityProfiles.QUALITY_PROFILES.MEDIA_TYPE, mediaType)
                .set(QualityProfiles.QUALITY_PROFILES.FORMATS_JSON, writeJson(formats))
                .set(QualityProfiles.QUALITY_PROFILES.MIN_SIZE_MB, input.minSizeMb() == null ? 0.0 : Math.max(0.0, input.minSizeMb()))
                .set(QualityProfiles.QUALITY_PROFILES.MAX_SIZE_MB, input.maxSizeMb() == null ? 0.0 : Math.max(0.0, input.maxSizeMb()))
                .set(QualityProfiles.QUALITY_PROFILES.UPGRADE_ALLOWED, Boolean.FALSE.equals(input.upgradeAllowed()) ? 0 : 1)
                .set(QualityProfiles.QUALITY_PROFILES.CUTOFF_FORMAT, input.cutoffFormat() == null ? null : input.cutoffFormat().trim().toUpperCase(Locale.ROOT))
                .set(QualityProfiles.QUALITY_PROFILES.REMOVE_REPLACED, Boolean.TRUE.equals(input.removeReplaced()) ? 1 : 0)
                .set(QualityProfiles.QUALITY_PROFILES.IS_DEFAULT, makeDefault ? 1 : 0)
                .set(QualityProfiles.QUALITY_PROFILES.CREATED_AT, now)
                .set(QualityProfiles.QUALITY_PROFILES.UPDATED_AT, now)
                .execute();
        auditService.record(AuditAction.SETTINGS_UPDATED, "INFO", AuthContext.current().orElse(null), "quality_profile", id, null, null, Map.of("name", input.name()));
        return toQualityView(writeDsl.selectFrom(QualityProfiles.QUALITY_PROFILES).where(QualityProfiles.QUALITY_PROFILES.ID.eq(id)).fetchOne());
    }

    @Transactional
    public QualityProfileView updateQualityProfile(String id, UpsertQualityProfileInput input) {
        QualityProfilesRecord existing = writeDsl.selectFrom(QualityProfiles.QUALITY_PROFILES)
                .where(QualityProfiles.QUALITY_PROFILES.ID.eq(id))
                .fetchOne();
        if (existing == null) throw new IllegalArgumentException("Quality profile not found");
        String mediaType = input.mediaType() == null ? existing.getMediaType() : normalizeMediaType(input.mediaType());
        boolean makeDefault = input.isDefault() != null ? input.isDefault() : existing.getIsDefault() == 1;
        if (makeDefault) {
            writeDsl.update(QualityProfiles.QUALITY_PROFILES)
                    .set(QualityProfiles.QUALITY_PROFILES.IS_DEFAULT, 0)
                    .where(QualityProfiles.QUALITY_PROFILES.MEDIA_TYPE.eq(mediaType))
                    .execute();
        }
        writeDsl.update(QualityProfiles.QUALITY_PROFILES)
                .set(QualityProfiles.QUALITY_PROFILES.NAME, input.name() == null ? existing.getName() : requireNonBlank(input.name(), "name"))
                .set(QualityProfiles.QUALITY_PROFILES.MEDIA_TYPE, mediaType)
                .set(QualityProfiles.QUALITY_PROFILES.FORMATS_JSON, input.formats() == null ? existing.getFormatsJson() : writeJson(cleanFormats(input.formats())))
                .set(QualityProfiles.QUALITY_PROFILES.MIN_SIZE_MB, input.minSizeMb() == null ? existing.getMinSizeMb() : Math.max(0.0, input.minSizeMb()))
                .set(QualityProfiles.QUALITY_PROFILES.MAX_SIZE_MB, input.maxSizeMb() == null ? existing.getMaxSizeMb() : Math.max(0.0, input.maxSizeMb()))
                .set(QualityProfiles.QUALITY_PROFILES.UPGRADE_ALLOWED, input.upgradeAllowed() == null ? existing.getUpgradeAllowed() : (input.upgradeAllowed() ? 1 : 0))
                .set(QualityProfiles.QUALITY_PROFILES.CUTOFF_FORMAT, input.cutoffFormat() == null ? existing.getCutoffFormat() : input.cutoffFormat().trim().toUpperCase(Locale.ROOT))
                .set(QualityProfiles.QUALITY_PROFILES.REMOVE_REPLACED, input.removeReplaced() == null ? existing.getRemoveReplaced() : (input.removeReplaced() ? 1 : 0))
                .set(QualityProfiles.QUALITY_PROFILES.IS_DEFAULT, makeDefault ? 1 : 0)
                .set(QualityProfiles.QUALITY_PROFILES.UPDATED_AT, Instant.now().toString())
                .where(QualityProfiles.QUALITY_PROFILES.ID.eq(id))
                .execute();
        auditService.record(AuditAction.SETTINGS_UPDATED, "INFO", AuthContext.current().orElse(null), "quality_profile", id, null, null, Map.of("name", input.name() == null ? existing.getName() : input.name()));
        return toQualityView(writeDsl.selectFrom(QualityProfiles.QUALITY_PROFILES).where(QualityProfiles.QUALITY_PROFILES.ID.eq(id)).fetchOne());
    }

    @Transactional
    public void deleteQualityProfile(String id) {
        writeDsl.deleteFrom(QualityProfiles.QUALITY_PROFILES).where(QualityProfiles.QUALITY_PROFILES.ID.eq(id)).execute();
    }

    public List<MetadataProfileView> listMetadataProfiles() {
        return readDsl.selectFrom(MetadataProfiles.METADATA_PROFILES)
                .orderBy(MetadataProfiles.METADATA_PROFILES.NAME.asc())
                .fetch(this::toMetadataView);
    }

    public MetadataProfileView resolveMetadataProfile(String profileId) {
        if (profileId != null && !profileId.isBlank()) {
            MetadataProfilesRecord rec = readDsl.selectFrom(MetadataProfiles.METADATA_PROFILES)
                    .where(MetadataProfiles.METADATA_PROFILES.ID.eq(profileId))
                    .fetchOne();
            if (rec != null) return toMetadataView(rec);
        }
        MetadataProfilesRecord def = readDsl.selectFrom(MetadataProfiles.METADATA_PROFILES)
                .orderBy(MetadataProfiles.METADATA_PROFILES.IS_DEFAULT.desc(), MetadataProfiles.METADATA_PROFILES.CREATED_AT.asc())
                .limit(1)
                .fetchOne();
        return def != null ? toMetadataView(def) : new MetadataProfileView("fallback", "Default", List.of("fr", "en"), 0.0, false, false, true, false, true);
    }

    @Transactional
    public MetadataProfileView createMetadataProfile(UpsertMetadataProfileInput input) {
        String id = UUID.randomUUID().toString();
        String now = Instant.now().toString();
        boolean makeDefault = Boolean.TRUE.equals(input.isDefault());
        if (makeDefault) {
            writeDsl.update(MetadataProfiles.METADATA_PROFILES).set(MetadataProfiles.METADATA_PROFILES.IS_DEFAULT, 0).execute();
        }
        writeDsl.insertInto(MetadataProfiles.METADATA_PROFILES)
                .set(MetadataProfiles.METADATA_PROFILES.ID, id)
                .set(MetadataProfiles.METADATA_PROFILES.NAME, requireNonBlank(input.name(), "name"))
                .set(MetadataProfiles.METADATA_PROFILES.ALLOWED_LANGUAGES_JSON, writeJson(cleanLanguages(input.allowedLanguages())))
                .set(MetadataProfiles.METADATA_PROFILES.MIN_POPULARITY, input.minPopularity() == null ? 0.0 : input.minPopularity())
                .set(MetadataProfiles.METADATA_PROFILES.SKIP_MISSING_DATE, Boolean.TRUE.equals(input.skipMissingDate()) ? 1 : 0)
                .set(MetadataProfiles.METADATA_PROFILES.SKIP_MISSING_ISBN, Boolean.TRUE.equals(input.skipMissingIsbn()) ? 1 : 0)
                .set(MetadataProfiles.METADATA_PROFILES.SKIP_PARTS_AND_SETS, Boolean.FALSE.equals(input.skipPartsAndSets()) ? 0 : 1)
                .set(MetadataProfiles.METADATA_PROFILES.SKIP_SERIES_SECONDARY, Boolean.TRUE.equals(input.skipSeriesSecondary()) ? 1 : 0)
                .set(MetadataProfiles.METADATA_PROFILES.IS_DEFAULT, makeDefault ? 1 : 0)
                .set(MetadataProfiles.METADATA_PROFILES.CREATED_AT, now)
                .set(MetadataProfiles.METADATA_PROFILES.UPDATED_AT, now)
                .execute();
        auditService.record(AuditAction.SETTINGS_UPDATED, "INFO", AuthContext.current().orElse(null), "metadata_profile", id, null, null, Map.of("name", input.name()));
        return toMetadataView(writeDsl.selectFrom(MetadataProfiles.METADATA_PROFILES).where(MetadataProfiles.METADATA_PROFILES.ID.eq(id)).fetchOne());
    }

    @Transactional
    public MetadataProfileView updateMetadataProfile(String id, UpsertMetadataProfileInput input) {
        MetadataProfilesRecord existing = writeDsl.selectFrom(MetadataProfiles.METADATA_PROFILES)
                .where(MetadataProfiles.METADATA_PROFILES.ID.eq(id))
                .fetchOne();
        if (existing == null) throw new IllegalArgumentException("Metadata profile not found");
        boolean makeDefault = input.isDefault() != null ? input.isDefault() : existing.getIsDefault() == 1;
        if (makeDefault) {
            writeDsl.update(MetadataProfiles.METADATA_PROFILES).set(MetadataProfiles.METADATA_PROFILES.IS_DEFAULT, 0).execute();
        }
        writeDsl.update(MetadataProfiles.METADATA_PROFILES)
                .set(MetadataProfiles.METADATA_PROFILES.NAME, input.name() == null ? existing.getName() : requireNonBlank(input.name(), "name"))
                .set(MetadataProfiles.METADATA_PROFILES.ALLOWED_LANGUAGES_JSON, input.allowedLanguages() == null ? existing.getAllowedLanguagesJson() : writeJson(cleanLanguages(input.allowedLanguages())))
                .set(MetadataProfiles.METADATA_PROFILES.MIN_POPULARITY, input.minPopularity() == null ? existing.getMinPopularity() : input.minPopularity())
                .set(MetadataProfiles.METADATA_PROFILES.SKIP_MISSING_DATE, input.skipMissingDate() == null ? existing.getSkipMissingDate() : (input.skipMissingDate() ? 1 : 0))
                .set(MetadataProfiles.METADATA_PROFILES.SKIP_MISSING_ISBN, input.skipMissingIsbn() == null ? existing.getSkipMissingIsbn() : (input.skipMissingIsbn() ? 1 : 0))
                .set(MetadataProfiles.METADATA_PROFILES.SKIP_PARTS_AND_SETS, input.skipPartsAndSets() == null ? existing.getSkipPartsAndSets() : (input.skipPartsAndSets() ? 1 : 0))
                .set(MetadataProfiles.METADATA_PROFILES.SKIP_SERIES_SECONDARY, input.skipSeriesSecondary() == null ? existing.getSkipSeriesSecondary() : (input.skipSeriesSecondary() ? 1 : 0))
                .set(MetadataProfiles.METADATA_PROFILES.IS_DEFAULT, makeDefault ? 1 : 0)
                .set(MetadataProfiles.METADATA_PROFILES.UPDATED_AT, Instant.now().toString())
                .where(MetadataProfiles.METADATA_PROFILES.ID.eq(id))
                .execute();
        return toMetadataView(writeDsl.selectFrom(MetadataProfiles.METADATA_PROFILES).where(MetadataProfiles.METADATA_PROFILES.ID.eq(id)).fetchOne());
    }

    @Transactional
    public void deleteMetadataProfile(String id) {
        writeDsl.deleteFrom(MetadataProfiles.METADATA_PROFILES).where(MetadataProfiles.METADATA_PROFILES.ID.eq(id)).execute();
    }

    public List<DelayProfileView> listDelayProfiles() {
        return readDsl.selectFrom(DelayProfiles.DELAY_PROFILES)
                .orderBy(DelayProfiles.DELAY_PROFILES.NAME.asc())
                .fetch(this::toDelayView);
    }

    public DelayProfileView resolveDefaultDelayProfile() {
        DelayProfilesRecord def = readDsl.selectFrom(DelayProfiles.DELAY_PROFILES)
                .orderBy(DelayProfiles.DELAY_PROFILES.IS_DEFAULT.desc(), DelayProfiles.DELAY_PROFILES.CREATED_AT.asc())
                .limit(1)
                .fetchOne();
        return def != null ? toDelayView(def) : new DelayProfileView("fallback", "Default", "USENET", 0, 60, true, true);
    }

    @Transactional
    public DelayProfileView createDelayProfile(UpsertDelayProfileInput input) {
        String id = UUID.randomUUID().toString();
        String now = Instant.now().toString();
        boolean makeDefault = Boolean.TRUE.equals(input.isDefault());
        if (makeDefault) {
            writeDsl.update(DelayProfiles.DELAY_PROFILES).set(DelayProfiles.DELAY_PROFILES.IS_DEFAULT, 0).execute();
        }
        writeDsl.insertInto(DelayProfiles.DELAY_PROFILES)
                .set(DelayProfiles.DELAY_PROFILES.ID, id)
                .set(DelayProfiles.DELAY_PROFILES.NAME, requireNonBlank(input.name(), "name"))
                .set(DelayProfiles.DELAY_PROFILES.PREFERRED_PROTOCOL, normalizeProtocol(input.preferredProtocol()))
                .set(DelayProfiles.DELAY_PROFILES.USENET_DELAY_MINUTES, input.usenetDelayMinutes() == null ? 0 : Math.max(0, input.usenetDelayMinutes()))
                .set(DelayProfiles.DELAY_PROFILES.TORRENT_DELAY_MINUTES, input.torrentDelayMinutes() == null ? 60 : Math.max(0, input.torrentDelayMinutes()))
                .set(DelayProfiles.DELAY_PROFILES.BYPASS_IF_HIGHEST_QUALITY, Boolean.FALSE.equals(input.bypassIfHighestQuality()) ? 0 : 1)
                .set(DelayProfiles.DELAY_PROFILES.IS_DEFAULT, makeDefault ? 1 : 0)
                .set(DelayProfiles.DELAY_PROFILES.CREATED_AT, now)
                .set(DelayProfiles.DELAY_PROFILES.UPDATED_AT, now)
                .execute();
        return toDelayView(writeDsl.selectFrom(DelayProfiles.DELAY_PROFILES).where(DelayProfiles.DELAY_PROFILES.ID.eq(id)).fetchOne());
    }

    @Transactional
    public DelayProfileView updateDelayProfile(String id, UpsertDelayProfileInput input) {
        DelayProfilesRecord existing = writeDsl.selectFrom(DelayProfiles.DELAY_PROFILES)
                .where(DelayProfiles.DELAY_PROFILES.ID.eq(id))
                .fetchOne();
        if (existing == null) throw new IllegalArgumentException("Delay profile not found");
        boolean makeDefault = input.isDefault() != null ? input.isDefault() : existing.getIsDefault() == 1;
        if (makeDefault) {
            writeDsl.update(DelayProfiles.DELAY_PROFILES).set(DelayProfiles.DELAY_PROFILES.IS_DEFAULT, 0).execute();
        }
        writeDsl.update(DelayProfiles.DELAY_PROFILES)
                .set(DelayProfiles.DELAY_PROFILES.NAME, input.name() == null ? existing.getName() : requireNonBlank(input.name(), "name"))
                .set(DelayProfiles.DELAY_PROFILES.PREFERRED_PROTOCOL, input.preferredProtocol() == null ? existing.getPreferredProtocol() : normalizeProtocol(input.preferredProtocol()))
                .set(DelayProfiles.DELAY_PROFILES.USENET_DELAY_MINUTES, input.usenetDelayMinutes() == null ? existing.getUsenetDelayMinutes() : Math.max(0, input.usenetDelayMinutes()))
                .set(DelayProfiles.DELAY_PROFILES.TORRENT_DELAY_MINUTES, input.torrentDelayMinutes() == null ? existing.getTorrentDelayMinutes() : Math.max(0, input.torrentDelayMinutes()))
                .set(DelayProfiles.DELAY_PROFILES.BYPASS_IF_HIGHEST_QUALITY, input.bypassIfHighestQuality() == null ? existing.getBypassIfHighestQuality() : (input.bypassIfHighestQuality() ? 1 : 0))
                .set(DelayProfiles.DELAY_PROFILES.IS_DEFAULT, makeDefault ? 1 : 0)
                .set(DelayProfiles.DELAY_PROFILES.UPDATED_AT, Instant.now().toString())
                .where(DelayProfiles.DELAY_PROFILES.ID.eq(id))
                .execute();
        return toDelayView(writeDsl.selectFrom(DelayProfiles.DELAY_PROFILES).where(DelayProfiles.DELAY_PROFILES.ID.eq(id)).fetchOne());
    }

    @Transactional
    public void deleteDelayProfile(String id) {
        writeDsl.deleteFrom(DelayProfiles.DELAY_PROFILES).where(DelayProfiles.DELAY_PROFILES.ID.eq(id)).execute();
    }

    private QualityProfileView toQualityView(QualityProfilesRecord r) {
        return new QualityProfileView(
                r.getId(), r.getName(), r.getMediaType(), readStringList(r.getFormatsJson()),
                r.getMinSizeMb() == null ? 0.0 : r.getMinSizeMb(),
                r.getMaxSizeMb() == null ? 0.0 : r.getMaxSizeMb(),
                r.getUpgradeAllowed() == 1, r.getCutoffFormat(), r.getRemoveReplaced() == 1, r.getIsDefault() == 1
        );
    }

    private MetadataProfileView toMetadataView(MetadataProfilesRecord r) {
        return new MetadataProfileView(
                r.getId(), r.getName(), readStringList(r.getAllowedLanguagesJson()),
                r.getMinPopularity() == null ? 0.0 : r.getMinPopularity(),
                r.getSkipMissingDate() == 1, r.getSkipMissingIsbn() == 1,
                r.getSkipPartsAndSets() == 1, r.getSkipSeriesSecondary() == 1, r.getIsDefault() == 1
        );
    }

    private DelayProfileView toDelayView(DelayProfilesRecord r) {
        return new DelayProfileView(
                r.getId(), r.getName(), r.getPreferredProtocol(),
                r.getUsenetDelayMinutes(), r.getTorrentDelayMinutes(),
                r.getBypassIfHighestQuality() == 1, r.getIsDefault() == 1
        );
    }

    private static String normalizeMediaType(String value) {
        if (value == null || value.isBlank()) return "EBOOK";
        String up = value.trim().toUpperCase(Locale.ROOT);
        if (!List.of("EBOOK", "AUDIOBOOK", "COMIC").contains(up)) {
            throw new IllegalArgumentException("Unsupported mediaType: " + value);
        }
        return up;
    }

    private static String normalizeProtocol(String value) {
        if (value == null || value.isBlank()) return "USENET";
        String up = value.trim().toUpperCase(Locale.ROOT);
        if (!List.of("USENET", "TORRENT").contains(up)) {
            throw new IllegalArgumentException("Unsupported protocol: " + value);
        }
        return up;
    }

    private static List<String> cleanFormats(List<String> input) {
        if (input == null) return List.of("EPUB");
        return input.stream()
                .filter(s -> s != null && !s.isBlank())
                .map(s -> s.trim().toUpperCase(Locale.ROOT))
                .distinct()
                .toList();
    }

    private static List<String> cleanLanguages(List<String> input) {
        if (input == null || input.isEmpty()) return List.of("fr", "en");
        return input.stream()
                .filter(s -> s != null && !s.isBlank())
                .map(s -> s.trim().toLowerCase(Locale.ROOT))
                .distinct()
                .toList();
    }

    private static String requireNonBlank(String value, String field) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " is required");
        return value.trim();
    }

    private List<String> readStringList(String json) {
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private String writeJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            return "[]";
        }
    }
}
