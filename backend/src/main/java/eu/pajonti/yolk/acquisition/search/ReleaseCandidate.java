package eu.pajonti.yolk.acquisition.search;

import java.util.List;
import java.util.Map;

public final class ReleaseCandidate {

    private ReleaseCandidate() {}

    public record RawRelease(
            String indexerId,
            String indexerName,
            int indexerPriority,
            String protocol,          // USENET | TORRENT | SOULSEEK
            String guid,
            String title,
            String downloadUrl,
            String infoUrl,
            String infoHash,
            long sizeBytes,
            int seeders,
            int peers,
            boolean freeleech,
            String publishedAt,
            List<Integer> categories,
            String detectedFormat,
            String detectedLanguage,
            boolean retail,
            boolean unabridged,
            boolean abridged,
            String extractedNarrator,
            Integer extractedYear,
            boolean slskdResult,
            String slskdUsername,
            String slskdFilename
    ) {}

    public record RejectionReason(String spec, String message) {}

    public record ScoreBreakdown(
            double total,
            double formatScore,
            double languageScore,
            double editionScore,
            double narratorScore,
            double yearScore,
            double popularityScore,
            double audioDensityScore,
            double identifierMatchScore,
            double indexerPriorityScore,
            Map<String, Double> notes
    ) {}

    public record EvaluatedRelease(
            RawRelease release,
            boolean accepted,
            boolean isUpgrade,
            boolean meetsCutoff,
            ScoreBreakdown score,
            List<RejectionReason> rejections
    ) {}

    public record SearchDebugTrace(
            String workId,
            String workTitle,
            String mediaSlot,
            String searchedAt,
            List<QueryCascadeBuilder.SearchQueryVariant> queriesExecuted,
            List<IndexerTrace> indexerTraces,
            int totalRawCount,
            int acceptedCount,
            int rejectedCount
    ) {}

    public record IndexerTrace(
            String indexerId,
            String indexerName,
            String status,
            int rawItems,
            boolean cannedFeedFiltered,
            long latencyMs,
            String error
    ) {}

    public record InteractiveSearchResult(
            String workId,
            String mediaSlot,
            List<EvaluatedRelease> accepted,
            List<EvaluatedRelease> rejected,
            SearchDebugTrace debug
    ) {}
}
