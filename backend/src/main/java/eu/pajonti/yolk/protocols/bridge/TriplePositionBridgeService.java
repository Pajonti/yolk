package eu.pajonti.yolk.protocols.bridge;

import eu.pajonti.yolk.catalog.CatalogSecurityScope;
import eu.pajonti.yolk.jooq.tables.*;
import eu.pajonti.yolk.jooq.tables.records.MediaFilesRecord;
import eu.pajonti.yolk.jooq.tables.records.UserFileProgressRecord;
import eu.pajonti.yolk.readers.ReaderFileResolver;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.shared.RealtimeEventBus;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.*;

/**
 * Triple Reading Position Bridge (REQ-12-01):
 * Translates reading positions symmetrically between:
 *   Web Reader (EPUB CFI) <-> Kobo (href + koboSpanId + contentSourceProgressPercent) <-> KOReader (XPointer + partialMD5 history) <-> Hardcover (pages).
 */
@Service
public class TriplePositionBridgeService {

    private final DSLContext readDsl;
    private final DSLContext writeDsl;
    private final CatalogSecurityScope securityScope;
    private final ReaderFileResolver fileResolver;
    private final EpubSpineAnalyzer spineAnalyzer;
    private final RealtimeEventBus eventBus;

    public TriplePositionBridgeService(
            @Qualifier("readDsl") DSLContext readDsl,
            @Qualifier("writeDsl") DSLContext writeDsl,
            CatalogSecurityScope securityScope,
            ReaderFileResolver fileResolver,
            EpubSpineAnalyzer spineAnalyzer,
            RealtimeEventBus eventBus
    ) {
        this.readDsl = readDsl;
        this.writeDsl = writeDsl;
        this.securityScope = securityScope;
        this.fileResolver = fileResolver;
        this.spineAnalyzer = spineAnalyzer;
        this.eventBus = eventBus;
    }

    public record NormalizedReadingPosition(
            String workId,
            String mediaFileId,
            double progressPercent,
            double contentSourceProgressPercent,
            String cfi,
            String koboHref,
            String koboSpanId,
            String koreaderXPointer,
            int hardcoverPage,
            String source,
            String deviceName,
            String readStatus,
            String updatedAt
    ) {}

    /**
     * Resolves a KOReader document hash against unlimited file_checksums history (KOREADER_MD5 or SHA256).
     */
    public Optional<MediaFilesRecord> resolveMediaFileByKoReaderHash(YolkPrincipal principal, String documentHash) {
        if (documentHash == null || documentHash.isBlank()) return Optional.empty();
        String norm = documentHash.trim().toLowerCase(Locale.ROOT);
        List<String> mfIds = readDsl.select(FileChecksums.FILE_CHECKSUMS.MEDIA_FILE_ID)
                .from(FileChecksums.FILE_CHECKSUMS)
                .where(FileChecksums.FILE_CHECKSUMS.CHECKSUM.equalIgnoreCase(norm))
                .orderBy(FileChecksums.FILE_CHECKSUMS.CREATED_AT.desc())
                .fetchInto(String.class);

        for (String mfId : mfIds) {
            MediaFilesRecord mf = readDsl.selectFrom(MediaFiles.MEDIA_FILES)
                    .where(MediaFiles.MEDIA_FILES.ID.eq(mfId))
                    .and(MediaFiles.MEDIA_FILES.IS_MISSING.eq(0))
                    .fetchOne();
            if (mf == null) continue;
            boolean visible = readDsl.fetchExists(
                    readDsl.selectOne().from(Works.WORKS)
                            .where(Works.WORKS.ID.eq(mf.getWorkId()).and(securityScope.visibleWorksCondition(principal)))
            );
            if (visible) return Optional.of(mf);
        }
        return Optional.empty();
    }

    @Transactional
    public NormalizedReadingPosition syncFromKoReader(
            YolkPrincipal principal,
            String documentHash,
            String xpointer,
            double percentage0to1,
            String deviceName
    ) {
        MediaFilesRecord mf = resolveMediaFileByKoReaderHash(principal, documentHash)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Document checksum not matched in Yolk library"));
        ReaderFileResolver.ResolvedMediaFile resolved = fileResolver.resolveForRead(principal, mf.getId());
        EpubSpineAnalyzer.BookSpanMap spanMap = spineAnalyzer.getOrBuildSpanMap(mf.getId(), resolved.diskPath());
        EpubSpineAnalyzer.TranslatedLocation loc = spineAnalyzer.fromKoReaderXPointer(spanMap, xpointer, percentage0to1);

        String now = Instant.now().toString();
        String status = deriveReadStatus(loc.globalProgressPercent(), null);
        persistUnifiedProgress(
                principal.userId(), mf.getWorkId(), mf.getId(),
                loc.cfi(), loc.href() + "#" + loc.koboSpanId(),
                loc.globalProgressPercent(), loc.contentSourceProgressPercent(),
                "KOREADER", deviceName == null ? "KOReader" : deviceName, status, now
        );

        int hcPage = EpubSpineAnalyzer.toHardcoverPage(resolved.work().getPageCount(), loc.globalProgressPercent());
        broadcastReadingSync(principal.userId(), mf.getWorkId(), mf.getId(), loc, "KOREADER");
        return new NormalizedReadingPosition(
                mf.getWorkId(), mf.getId(), loc.globalProgressPercent(), loc.contentSourceProgressPercent(),
                loc.cfi(), loc.href(), loc.koboSpanId(), loc.koreaderXPointer(), hcPage,
                "KOREADER", deviceName == null ? "KOReader" : deviceName, status, now
        );
    }

    @Transactional
    public NormalizedReadingPosition syncFromKobo(
            YolkPrincipal principal,
            String workId,
            String href,
            String koboSpanId,
            Double contentSourcePct,
            Double overallPct,
            String koboStatus,
            double minThreshold,
            double finishedThreshold
    ) {
        fileResolver.assertWorkVisible(principal, workId);
        MediaFilesRecord mf = findPrimaryReadableFile(workId);
        if (mf == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No readable ebook attached to work");
        }
        ReaderFileResolver.ResolvedMediaFile resolved = fileResolver.resolveForRead(principal, mf.getId());
        EpubSpineAnalyzer.BookSpanMap spanMap = spineAnalyzer.getOrBuildSpanMap(mf.getId(), resolved.diskPath());
        EpubSpineAnalyzer.TranslatedLocation loc = spineAnalyzer.fromKoboLocation(spanMap, href, koboSpanId, contentSourcePct, overallPct);

        String status = deriveReadStatus(loc.globalProgressPercent(), koboStatus, minThreshold, finishedThreshold);
        double persistedPct = "READ".equals(status) ? 100.0 : loc.globalProgressPercent();
        String now = Instant.now().toString();

        persistUnifiedProgress(
                principal.userId(), workId, mf.getId(),
                loc.cfi(), loc.href() + "#" + loc.koboSpanId(),
                persistedPct, loc.contentSourceProgressPercent(),
                "KOBO", "Kobo eReader", status, now
        );

        int hcPage = EpubSpineAnalyzer.toHardcoverPage(resolved.work().getPageCount(), persistedPct);
        broadcastReadingSync(principal.userId(), workId, mf.getId(), loc, "KOBO");
        return new NormalizedReadingPosition(
                workId, mf.getId(), persistedPct, loc.contentSourceProgressPercent(),
                loc.cfi(), loc.href(), loc.koboSpanId(), loc.koreaderXPointer(), hcPage,
                "KOBO", "Kobo eReader", status, now
        );
    }

    public Optional<NormalizedReadingPosition> readNormalizedForFile(YolkPrincipal principal, MediaFilesRecord mf) {
        UserFileProgressRecord fp = readDsl.selectFrom(UserFileProgress.USER_FILE_PROGRESS)
                .where(UserFileProgress.USER_FILE_PROGRESS.USER_ID.eq(principal.userId()))
                .and(UserFileProgress.USER_FILE_PROGRESS.MEDIA_FILE_ID.eq(mf.getId()))
                .fetchOne();
        var wp = readDsl.selectFrom(UserWorkProgress.USER_WORK_PROGRESS)
                .where(UserWorkProgress.USER_WORK_PROGRESS.USER_ID.eq(principal.userId()))
                .and(UserWorkProgress.USER_WORK_PROGRESS.WORK_ID.eq(mf.getWorkId()))
                .fetchOne();
        if (fp == null && wp == null) return Optional.empty();

        ReaderFileResolver.ResolvedMediaFile resolved = fileResolver.resolveForRead(principal, mf.getId());
        EpubSpineAnalyzer.BookSpanMap spanMap = spineAnalyzer.getOrBuildSpanMap(mf.getId(), resolved.diskPath());
        double pct = fp != null && fp.getProgressPercent() != null ? fp.getProgressPercent() : (wp != null ? wp.getProgressPercent() : 0.0);

        EpubSpineAnalyzer.TranslatedLocation loc;
        if (fp != null && fp.getPositionData() != null && fp.getPositionData().startsWith("epubcfi(")) {
            loc = spineAnalyzer.fromCfi(spanMap, fp.getPositionData(), pct);
        } else if (fp != null && fp.getPositionHref() != null && fp.getPositionHref().contains("#kobo.")) {
            String[] parts = fp.getPositionHref().split("#", 2);
            loc = spineAnalyzer.fromKoboLocation(spanMap, parts[0], parts[1], fp.getContentSourceProgressPercent(), pct);
        } else {
            loc = spineAnalyzer.fromGlobalPercent(spanMap, pct);
        }

        int hcPage = EpubSpineAnalyzer.toHardcoverPage(resolved.work().getPageCount(), pct);
        String status = wp != null ? wp.getReadStatus() : deriveReadStatus(pct, null);
        return Optional.of(new NormalizedReadingPosition(
                mf.getWorkId(), mf.getId(), pct, loc.contentSourceProgressPercent(),
                loc.cfi(), loc.href(), loc.koboSpanId(), loc.koreaderXPointer(), hcPage,
                fp != null ? fp.getSource() : "WEB",
                fp != null && fp.getDeviceName() != null ? fp.getDeviceName() : "Yolk",
                status,
                fp != null ? fp.getUpdatedAt() : (wp != null ? wp.getUpdatedAt() : Instant.now().toString())
        ));
    }

    public MediaFilesRecord findPrimaryReadableFile(String workId) {
        return readDsl.selectFrom(MediaFiles.MEDIA_FILES)
                .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(workId))
                .and(MediaFiles.MEDIA_FILES.SLOT.in("EBOOK", "COMIC"))
                .and(MediaFiles.MEDIA_FILES.IS_MISSING.eq(0))
                .orderBy(MediaFiles.MEDIA_FILES.ROLE.asc(), MediaFiles.MEDIA_FILES.ADDED_AT.asc())
                .limit(1)
                .fetchOne();
    }

    private void persistUnifiedProgress(
            String userId, String workId, String mediaFileId,
            String cfi, String hrefWithSpan,
            double globalPct, double contentSourcePct,
            String source, String deviceName, String readStatus, String now
    ) {
        boolean finished = "READ".equals(readStatus);
        writeDsl.insertInto(UserFileProgress.USER_FILE_PROGRESS)
                .set(UserFileProgress.USER_FILE_PROGRESS.USER_ID, userId)
                .set(UserFileProgress.USER_FILE_PROGRESS.MEDIA_FILE_ID, mediaFileId)
                .set(UserFileProgress.USER_FILE_PROGRESS.WORK_ID, workId)
                .set(UserFileProgress.USER_FILE_PROGRESS.POSITION_DATA, cfi)
                .set(UserFileProgress.USER_FILE_PROGRESS.POSITION_HREF, hrefWithSpan)
                .set(UserFileProgress.USER_FILE_PROGRESS.PROGRESS_PERCENT, globalPct)
                .set(UserFileProgress.USER_FILE_PROGRESS.CONTENT_SOURCE_PROGRESS_PERCENT, contentSourcePct)
                .set(UserFileProgress.USER_FILE_PROGRESS.SOURCE, source)
                .set(UserFileProgress.USER_FILE_PROGRESS.DEVICE_NAME, deviceName)
                .set(UserFileProgress.USER_FILE_PROGRESS.UPDATED_AT, now)
                .onConflict(UserFileProgress.USER_FILE_PROGRESS.USER_ID, UserFileProgress.USER_FILE_PROGRESS.MEDIA_FILE_ID)
                .doUpdate()
                .set(UserFileProgress.USER_FILE_PROGRESS.POSITION_DATA, cfi)
                .set(UserFileProgress.USER_FILE_PROGRESS.POSITION_HREF, hrefWithSpan)
                .set(UserFileProgress.USER_FILE_PROGRESS.PROGRESS_PERCENT, globalPct)
                .set(UserFileProgress.USER_FILE_PROGRESS.CONTENT_SOURCE_PROGRESS_PERCENT, contentSourcePct)
                .set(UserFileProgress.USER_FILE_PROGRESS.SOURCE, source)
                .set(UserFileProgress.USER_FILE_PROGRESS.DEVICE_NAME, deviceName)
                .set(UserFileProgress.USER_FILE_PROGRESS.UPDATED_AT, now)
                .execute();

        writeDsl.insertInto(UserWorkProgress.USER_WORK_PROGRESS)
                .set(UserWorkProgress.USER_WORK_PROGRESS.USER_ID, userId)
                .set(UserWorkProgress.USER_WORK_PROGRESS.WORK_ID, workId)
                .set(UserWorkProgress.USER_WORK_PROGRESS.READ_STATUS, readStatus)
                .set(UserWorkProgress.USER_WORK_PROGRESS.PROGRESS_PERCENT, globalPct)
                .set(UserWorkProgress.USER_WORK_PROGRESS.DATE_STARTED, now)
                .set(UserWorkProgress.USER_WORK_PROGRESS.DATE_FINISHED, finished ? now : null)
                .set(UserWorkProgress.USER_WORK_PROGRESS.LAST_READ_AT, now)
                .set(UserWorkProgress.USER_WORK_PROGRESS.STATUS_MODIFIED_AT, now)
                .set(UserWorkProgress.USER_WORK_PROGRESS.UPDATED_AT, now)
                .onConflict(UserWorkProgress.USER_WORK_PROGRESS.USER_ID, UserWorkProgress.USER_WORK_PROGRESS.WORK_ID)
                .doUpdate()
                .set(UserWorkProgress.USER_WORK_PROGRESS.READ_STATUS, readStatus)
                .set(UserWorkProgress.USER_WORK_PROGRESS.PROGRESS_PERCENT, globalPct)
                .set(UserWorkProgress.USER_WORK_PROGRESS.DATE_FINISHED, finished ? now : null)
                .set(UserWorkProgress.USER_WORK_PROGRESS.LAST_READ_AT, now)
                .set(UserWorkProgress.USER_WORK_PROGRESS.STATUS_MODIFIED_AT, now)
                .set(UserWorkProgress.USER_WORK_PROGRESS.UPDATED_AT, now)
                .execute();
    }

    private void broadcastReadingSync(String userId, String workId, String mediaFileId, EpubSpineAnalyzer.TranslatedLocation loc, String source) {
        eventBus.sendToUser(userId, "READING_PROGRESS_SYNC", Map.of(
                "workId", workId,
                "mediaFileId", mediaFileId,
                "cfi", loc.cfi(),
                "progressPercent", loc.globalProgressPercent(),
                "source", source
        ));
    }

    private static String deriveReadStatus(double pct, String externalHint) {
        return deriveReadStatus(pct, externalHint, 1.0, 98.5);
    }

    private static String deriveReadStatus(double pct, String externalHint, double minThreshold, double finishedThreshold) {
        if ("Finished".equalsIgnoreCase(externalHint) || pct >= finishedThreshold) return "READ";
        if ("Reading".equalsIgnoreCase(externalHint) || pct >= minThreshold) return "READING";
        if ("ReadyToRead".equalsIgnoreCase(externalHint)) return "UNREAD";
        return pct > 0.0 ? "READING" : "UNREAD";
    }
}
