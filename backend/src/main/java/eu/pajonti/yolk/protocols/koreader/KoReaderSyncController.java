package eu.pajonti.yolk.protocols.koreader;

import eu.pajonti.yolk.jooq.tables.records.MediaFilesRecord;
import eu.pajonti.yolk.protocols.bridge.TriplePositionBridgeService;
import eu.pajonti.yolk.security.AuthContext;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.users.AuditAction;
import eu.pajonti.yolk.users.AuditService;
import io.swagger.v3.oas.annotations.Hidden;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * KOReader Sync (KOSync) compatible server (REQ-12-03):
 * - Supports official KOReader plugin (x-auth-user + x-auth-key MD5 headers) AND HTTP Basic Auth
 * - Matches documents resiliently via unlimited file_checksums (KOREADER_MD5) history
 * - Translates XPointer <-> EPUB CFI <-> KoboSpanMap via TriplePositionBridgeService
 * - Exposes GET /kosync downloadable minimal Lua plugin
 */
@RestController
@Hidden
public class KoReaderSyncController {

    private final TriplePositionBridgeService bridgeService;
    private final AuditService auditService;

    public KoReaderSyncController(
            TriplePositionBridgeService bridgeService,
            AuditService auditService
    ) {
        this.bridgeService = bridgeService;
        this.auditService = auditService;
    }

    public record KoProgressPayload(
            String document,
            String progress,
            double percentage,
            String device,
            String device_id
    ) {}

    @PostMapping("/api/koreader/users/create")
    public ResponseEntity<Map<String, Object>> createUserBlocked() {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of(
                "message", "Public KOSync registration is disabled. Create a KOReader credential in Yolk -> Protocols."
        ));
    }

    @GetMapping("/api/koreader/users/auth")
    public Map<String, Object> auth() {
        YolkPrincipal p = AuthContext.current().orElseThrow();
        return Map.of("username", p.username(), "authorized", true);
    }

    @PutMapping("/api/koreader/syncs/progress")
    public Map<String, Object> putProgress(@RequestBody KoProgressPayload payload) {
        YolkPrincipal p = AuthContext.current().orElseThrow();
        if (payload == null || payload.document() == null || payload.document().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "document hash is required");
        }
        var synced = bridgeService.syncFromKoReader(
                p,
                payload.document(),
                payload.progress(),
                payload.percentage(),
                payload.device() != null ? payload.device() : payload.device_id()
        );
        auditService.record(AuditAction.KOREADER_SYNC_COMPLETED, "INFO", p, "WORK", synced.workId(), null, null,
                Map.of("document", payload.document(), "progressPercent", synced.progressPercent()));
        return Map.of(
                "document", payload.document(),
                "timestamp", Instant.now().getEpochSecond()
        );
    }

    @GetMapping("/api/koreader/syncs/progress/{document}")
    public ResponseEntity<Map<String, Object>> getProgress(@PathVariable String document) {
        YolkPrincipal p = AuthContext.current().orElseThrow();
        Optional<MediaFilesRecord> mfOpt = bridgeService.resolveMediaFileByKoReaderHash(p, document);
        if (mfOpt.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", "Document not found"));
        }
        Optional<TriplePositionBridgeService.NormalizedReadingPosition> posOpt = bridgeService.readNormalizedForFile(p, mfOpt.get());
        if (posOpt.isEmpty()) {
            return ResponseEntity.ok(Map.of());
        }
        var pos = posOpt.get();
        long epochSec = Instant.now().getEpochSecond();
        try {
            epochSec = Instant.parse(pos.updatedAt()).getEpochSecond();
        } catch (Exception ignored) {}

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("document", document);
        out.put("progress", pos.koreaderXPointer());
        out.put("percentage", Math.max(0.0, Math.min(1.0, pos.progressPercent() / 100.0)));
        out.put("device", pos.deviceName());
        out.put("device_id", pos.source());
        out.put("timestamp", epochSec);
        return ResponseEntity.ok(out);
    }

    @GetMapping(value = "/kosync", produces = MediaType.TEXT_PLAIN_VALUE)
    public ResponseEntity<String> downloadLightweightPlugin(HttpServletRequest req) {
        String base = req.getScheme() + "://" + req.getServerName()
                + ((req.getServerPort() == 80 || req.getServerPort() == 443) ? "" : ":" + req.getServerPort());
        String lua = """
                -- Yolk Lightweight KOSync Configuration Helper
                -- Point KOReader Progress Sync -> Custom Sync Server to:
                --   %s/api/koreader
                -- Authentication: dedicated KOReader username/password from Yolk -> Protocols (MD5 or HTTP Basic Auth)
                return {
                    custom_server = "%s/api/koreader",
                    auth_mode = "basic_or_md5",
                    app = "Yolk",
                }
                """.formatted(base, base);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"yolk_kosync.lua\"")
                .body(lua);
    }
}
