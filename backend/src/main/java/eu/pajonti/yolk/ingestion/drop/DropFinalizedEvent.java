package eu.pajonti.yolk.ingestion.drop;

/**
 * Spring ApplicationEvent published whenever a file in /ingest (especially /ingest/<username>/)
 * is finalized into a Work, enabling decoupled consumers like Send-to-eReader delayed Auto-Send.
 */
public record DropFinalizedEvent(
        String dropFileId,
        String workId,
        String targetUserId
) {}
