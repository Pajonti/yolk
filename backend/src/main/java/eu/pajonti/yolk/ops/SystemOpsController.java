package eu.pajonti.yolk.ops;

import eu.pajonti.yolk.security.AuthContext;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.users.AuditAction;
import eu.pajonti.yolk.users.AuditService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

@RestController
public class SystemOpsController {

    public record CreateBackupRequest(String label) {}
    public record SetLogLevelRequest(String level) {}

    private final SystemHealthService healthService;
    private final BackupService backupService;
    private final DbIntegrityService dbIntegrityService;
    private final LogBufferService logBufferService;
    private final AuditService auditService;

    public SystemOpsController(
            SystemHealthService healthService,
            BackupService backupService,
            DbIntegrityService dbIntegrityService,
            LogBufferService logBufferService,
            AuditService auditService
    ) {
        this.healthService = healthService;
        this.backupService = backupService;
        this.dbIntegrityService = dbIntegrityService;
        this.logBufferService = logBufferService;
        this.auditService = auditService;
    }

    @GetMapping("/health/live")
    public Map<String, Object> liveness() {
        return Map.of("status", "UP");
    }

    @GetMapping("/health/ready")
    public ResponseEntity<Map<String, Object>> readiness() {
        boolean ready = healthService.isDatabaseReady();
        return ResponseEntity.status(ready ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE)
                .body(Map.of("status", ready ? "UP" : "DOWN", "database", ready ? "UP" : "DOWN"));
    }

    @GetMapping("/api/v1/system/health")
    public SystemHealthService.SystemHealthReport adminHealth() {
        AuthContext.requireAdmin();
        return healthService.buildAdminHealthReport();
    }

    @GetMapping("/api/v1/system/db-check")
    public DbIntegrityService.DbCheckReport dbCheck(HttpServletRequest req) {
        YolkPrincipal admin = AuthContext.requireAdmin();
        DbIntegrityService.DbCheckReport report = dbIntegrityService.check();
        auditService.record(AuditAction.DB_INTEGRITY_CHECK, report.integrityOk() && report.foreignKeysOk() ? "INFO" : "WARN",
                admin, "DATABASE", "yolk.db", req.getRemoteAddr(), req.getHeader("User-Agent"),
                Map.of("integrityOk", report.integrityOk(), "foreignKeysOk", report.foreignKeysOk()));
        return report;
    }

    @GetMapping("/api/v1/system/backups")
    public Map<String, Object> listBackups() {
        AuthContext.requireAdmin();
        return Map.of(
                "restorePending", backupService.isRestorePending(),
                "items", backupService.listBackups()
        );
    }

    @PostMapping("/api/v1/system/backups")
    @ResponseStatus(HttpStatus.CREATED)
    public BackupService.BackupInfo createBackup(@RequestBody(required = false) CreateBackupRequest body, HttpServletRequest req) {
        YolkPrincipal admin = AuthContext.requireAdmin();
        BackupService.BackupInfo info = backupService.createBackup(body != null ? body.label() : "manual");
        auditService.record(AuditAction.BACKUP_CREATED, "INFO", admin, "BACKUP", info.fileName(),
                req.getRemoteAddr(), req.getHeader("User-Agent"), Map.of("sizeBytes", info.sizeBytes()));
        return info;
    }

    @GetMapping("/api/v1/system/backups/{fileName}/download")
    public ResponseEntity<Resource> downloadBackup(@PathVariable String fileName) {
        AuthContext.requireAdmin();
        Path file = backupService.resolveExistingBackup(fileName);
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + file.getFileName() + "\"")
                .body(new FileSystemResource(file));
    }

    @PostMapping(value = "/api/v1/system/backups/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    public BackupService.BackupInfo uploadBackup(@RequestParam("file") MultipartFile file, HttpServletRequest req) throws IOException {
        YolkPrincipal admin = AuthContext.requireAdmin();
        BackupService.BackupInfo info = backupService.uploadBackup(file.getOriginalFilename(), file.getInputStream());
        auditService.record(AuditAction.BACKUP_CREATED, "INFO", admin, "BACKUP", info.fileName(),
                req.getRemoteAddr(), req.getHeader("User-Agent"), Map.of("uploaded", true));
        return info;
    }

    @PostMapping("/api/v1/system/backups/{fileName}/restore")
    public BackupService.RestoreStageResult stageRestore(
            @PathVariable String fileName,
            @RequestHeader(value = "X-Confirm-Restore", required = false) String confirmHeader,
            HttpServletRequest req
    ) {
        YolkPrincipal admin = AuthContext.requireAdmin();
        if (!"true".equalsIgnoreCase(confirmHeader)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Header X-Confirm-Restore: true is required");
        }
        BackupService.RestoreStageResult result = backupService.stageColdRestore(fileName);
        auditService.record(AuditAction.BACKUP_RESTORE_STAGED, "WARN", admin, "BACKUP", fileName,
                req.getRemoteAddr(), req.getHeader("User-Agent"), Map.of("staged", result.staged()));
        return result;
    }

    @DeleteMapping("/api/v1/system/backups/{fileName}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteBackup(@PathVariable String fileName, HttpServletRequest req) {
        YolkPrincipal admin = AuthContext.requireAdmin();
        backupService.deleteBackup(fileName);
        auditService.record(AuditAction.BACKUP_DELETED, "WARN", admin, "BACKUP", fileName,
                req.getRemoteAddr(), req.getHeader("User-Agent"), Map.of());
    }

    @GetMapping("/api/v1/system/logs")
    public Map<String, Object> getLogs(
            @RequestParam(defaultValue = "INFO") String level,
            @RequestParam(required = false) String q,
            @RequestParam(defaultValue = "200") int limit
    ) {
        AuthContext.requireAdmin();
        return Map.of(
                "currentLevel", logBufferService.currentAppLogLevel(),
                "items", logBufferService.recentLogs(level, q, limit)
        );
    }

    @GetMapping("/api/v1/system/logs/persisted")
    public List<LogBufferService.LogEntry> getPersistedLogs(@RequestParam(defaultValue = "200") int limit) {
        AuthContext.requireAdmin();
        return logBufferService.persistedErrorLogs(limit);
    }

    @PutMapping("/api/v1/system/logs/level")
    public Map<String, String> setLogLevel(@RequestBody SetLogLevelRequest body, HttpServletRequest req) {
        YolkPrincipal admin = AuthContext.requireAdmin();
        String active = logBufferService.setAppLogLevel(body.level());
        auditService.record(AuditAction.LOG_LEVEL_CHANGED, "INFO", admin, "LOGS", active,
                req.getRemoteAddr(), req.getHeader("User-Agent"), Map.of("level", active));
        return Map.of("level", active);
    }
}
