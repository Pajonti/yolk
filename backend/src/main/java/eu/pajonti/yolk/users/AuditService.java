package eu.pajonti.yolk.users;

import eu.pajonti.yolk.jooq.tables.AuditLogs;
import eu.pajonti.yolk.ops.GeoIpService;
import eu.pajonti.yolk.security.SecretCryptoService;
import eu.pajonti.yolk.security.YolkPrincipal;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Service
public class AuditService {

    private static final Logger log = LoggerFactory.getLogger(AuditService.class);

    public record AuditLogEntry(
            long id,
            String timestamp,
            String action,
            String severity,
            String actorUserId,
            String actorUsername,
            String targetType,
            String targetId,
            String ipAddress,
            String userAgent,
            String detailsJson,
            String countryCode,
            String countryName
    ) {}

    public record AuditQueryResult(List<AuditLogEntry> items, long total) {}

    private final DSLContext writeDsl;
    private final DSLContext readDsl;
    private final SecretCryptoService crypto;
    private final ObjectMapper objectMapper;
    private final ObjectProvider<GeoIpService> geoIpProvider;

    public AuditService(
            @Qualifier("writeDsl") DSLContext writeDsl,
            @Qualifier("readDsl") DSLContext readDsl,
            SecretCryptoService crypto,
            ObjectMapper objectMapper,
            ObjectProvider<GeoIpService> geoIpProvider
    ) {
        this.writeDsl = writeDsl;
        this.readDsl = readDsl;
        this.crypto = crypto;
        this.objectMapper = objectMapper;
        this.geoIpProvider = geoIpProvider;
    }

    public void record(
            AuditAction action,
            String severity,
            YolkPrincipal actor,
            String targetType,
            String targetId,
            String ipAddress,
            String userAgent,
            Map<String, Object> details
    ) {
        recordRaw(
                action.name(),
                severity,
                actor != null ? actor.userId() : null,
                actor != null ? actor.username() : null,
                targetType,
                targetId,
                ipAddress,
                userAgent,
                details
        );
    }

    public void recordAnonymous(
            AuditAction action,
            String severity,
            String attemptedUsername,
            String ipAddress,
            String userAgent,
            Map<String, Object> details
    ) {
        recordRaw(action.name(), severity, null, attemptedUsername, "AUTH", null, ipAddress, userAgent, details);
    }

    private void recordRaw(
            String action,
            String severity,
            String actorUserId,
            String actorUsername,
            String targetType,
            String targetId,
            String ipAddress,
            String userAgent,
            Map<String, Object> details
    ) {
        String detailsJson = null;
        if (details != null && !details.isEmpty()) {
            try {
                detailsJson = crypto.redactText(objectMapper.writeValueAsString(details));
            } catch (Exception e) {
                log.debug("Failed to serialize audit details: {}", e.getMessage());
            }
        }
        String countryCode = null;
        String countryName = null;
        try {
            GeoIpService geo = geoIpProvider.getIfAvailable();
            if (geo != null && ipAddress != null && !ipAddress.isBlank()) {
                var loc = geo.lookup(ipAddress);
                if (loc.isPresent()) {
                    countryCode = loc.get().countryCode();
                    countryName = loc.get().countryName();
                }
            }
        } catch (Exception ignored) {
            // Never block audit logging on GeoIP errors
        }
        try {
            writeDsl.insertInto(AuditLogs.AUDIT_LOGS)
                    .set(AuditLogs.AUDIT_LOGS.TIMESTAMP, Instant.now().toString())
                    .set(AuditLogs.AUDIT_LOGS.ACTION, action)
                    .set(AuditLogs.AUDIT_LOGS.SEVERITY, severity == null ? "INFO" : severity)
                    .set(AuditLogs.AUDIT_LOGS.ACTOR_USER_ID, actorUserId)
                    .set(AuditLogs.AUDIT_LOGS.ACTOR_USERNAME, actorUsername)
                    .set(AuditLogs.AUDIT_LOGS.TARGET_TYPE, targetType)
                    .set(AuditLogs.AUDIT_LOGS.TARGET_ID, targetId)
                    .set(AuditLogs.AUDIT_LOGS.IP_ADDRESS, ipAddress)
                    .set(AuditLogs.AUDIT_LOGS.USER_AGENT, userAgent)
                    .set(AuditLogs.AUDIT_LOGS.DETAILS_JSON, detailsJson)
                    .set(AuditLogs.AUDIT_LOGS.COUNTRY_CODE, countryCode)
                    .set(AuditLogs.AUDIT_LOGS.COUNTRY_NAME, countryName)
                    .execute();
        } catch (Exception e) {
            log.warn("Failed to persist audit entry {}: {}", action, e.getMessage());
        }
    }

    public AuditQueryResult search(String action, String severity, String query, int limit, int offset) {
        int safeLimit = Math.max(1, Math.min(200, limit));
        int safeOffset = Math.max(0, offset);

        List<Condition> conditions = new ArrayList<>();
        if (action != null && !action.isBlank()) {
            conditions.add(AuditLogs.AUDIT_LOGS.ACTION.eq(action.trim().toUpperCase()));
        }
        if (severity != null && !severity.isBlank()) {
            conditions.add(AuditLogs.AUDIT_LOGS.SEVERITY.eq(severity.trim().toUpperCase()));
        }
        if (query != null && !query.isBlank()) {
            String ftsQuery = sanitizeFtsQuery(query);
            if (!ftsQuery.isEmpty()) {
                conditions.add(DSL.condition(
                        "audit_logs.id IN (SELECT rowid FROM audit_logs_fts WHERE audit_logs_fts MATCH ?)",
                        ftsQuery
                ));
            }
        }

        Condition where = conditions.isEmpty() ? DSL.trueCondition() : DSL.and(conditions);
        long total = readDsl.selectCount().from(AuditLogs.AUDIT_LOGS).where(where).fetchOne(0, Long.class);
        List<AuditLogEntry> items = readDsl.selectFrom(AuditLogs.AUDIT_LOGS)
                .where(where)
                .orderBy(AuditLogs.AUDIT_LOGS.ID.desc())
                .limit(safeLimit)
                .offset(safeOffset)
                .fetch(r -> new AuditLogEntry(
                        r.getId(),
                        r.getTimestamp(),
                        r.getAction(),
                        r.getSeverity(),
                        r.getActorUserId(),
                        r.getActorUsername(),
                        r.getTargetType(),
                        r.getTargetId(),
                        r.getIpAddress(),
                        r.getUserAgent(),
                        r.getDetailsJson(),
                        r.getCountryCode(),
                        r.getCountryName()
                ));
        return new AuditQueryResult(items, total);
    }

    private String sanitizeFtsQuery(String raw) {
        String cleaned = raw.replaceAll("[\"'()*^:]", " ").trim();
        if (cleaned.isEmpty()) {
            return "";
        }
        String[] tokens = cleaned.split("\\s+");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < tokens.length; i++) {
            if (i > 0) {
                sb.append(" AND ");
            }
            sb.append('"').append(tokens[i]).append("\"*");
        }
        return sb.toString();
    }
}
