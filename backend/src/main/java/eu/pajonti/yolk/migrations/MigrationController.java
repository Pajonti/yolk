package eu.pajonti.yolk.migrations;

import eu.pajonti.yolk.security.AuthContext;
import eu.pajonti.yolk.security.YolkPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/v1/migrations")
@Tag(name = "Migrations", description = "Reversible external migrations (Calibre, Audiobookshelf, Readarr, Grimmory, Goodreads CSV, Authors CSV, Unmatched Adoption) with full provenance rollback")
public class MigrationController {

    private final MigrationEngineService migrationService;
    private final MigrationProvenanceRecorder provenanceRecorder;

    public MigrationController(
            MigrationEngineService migrationService,
            MigrationProvenanceRecorder provenanceRecorder
    ) {
        this.migrationService = migrationService;
        this.provenanceRecorder = provenanceRecorder;
    }

    @GetMapping
    @Operation(summary = "List migration runs and their preview/execution/rollback status")
    public List<MigrationEngineService.MigrationRunView> listRuns(
            @RequestParam(defaultValue = "30") int limit
    ) {
        return migrationService.listRuns(AuthContext.requireAuthenticated(), limit);
    }

    @PostMapping("/calibre")
    @Operation(summary = "Preview or import a Calibre metadata.db SQLite library (read-only) including custom columns and covers")
    public MigrationEngineService.MigrationRunView importCalibre(
            @RequestBody MigrationEngineService.CalibreImportRequest req,
            HttpServletRequest http
    ) {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        return migrationService.importCalibre(principal, req, http.getRemoteAddr(), http.getHeader("User-Agent"));
    }

    @PostMapping("/audiobookshelf")
    @Operation(summary = "Preview or import libraries, podcasts and progress from an Audiobookshelf server with path remapping")
    public MigrationEngineService.MigrationRunView importAudiobookshelf(
            @RequestBody MigrationEngineService.AudiobookshelfImportRequest req,
            HttpServletRequest http
    ) {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        return migrationService.importAudiobookshelf(principal, req, http.getRemoteAddr(), http.getHeader("User-Agent"));
    }

    @PostMapping("/readarr")
    @Operation(summary = "Preview or import monitored authors, indexers, download clients and blocklist from Readarr readarr.db (read-only)")
    public MigrationEngineService.MigrationRunView importReadarr(
            @RequestBody MigrationEngineService.ReadarrImportRequest req,
            HttpServletRequest http
    ) {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        return migrationService.importReadarr(principal, req, http.getRemoteAddr(), http.getHeader("User-Agent"));
    }

    @PostMapping("/grimmory")
    @Operation(summary = "Preview or import a Grimmory / BookLore JSON export (works, shelves, progress, notes)")
    public MigrationEngineService.MigrationRunView importGrimmory(
            @RequestBody MigrationEngineService.GrimmoryImportRequest req,
            HttpServletRequest http
    ) {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        return migrationService.importGrimmoryJson(principal, req, http.getRemoteAddr(), http.getHeader("User-Agent"));
    }

    @PostMapping("/goodreads/preview")
    @Operation(summary = "Phase 1: Parse Goodreads CSV (UTF-8 BOM, =\"ISBN\" cleanup, shelf filters) and create preview run")
    public MigrationEngineService.MigrationRunView previewGoodreads(
            @RequestBody MigrationEngineService.GoodreadsPreviewRequest req
    ) {
        return migrationService.previewGoodreadsCsv(AuthContext.requireAuthenticated(), req);
    }

    @PostMapping("/goodreads/{runId}/commit")
    @Operation(summary = "Phase 2: Commit a previewed Goodreads CSV migration run with full provenance tracking")
    public MigrationEngineService.MigrationRunView commitGoodreads(
            @PathVariable String runId,
            @RequestBody(required = false) MigrationEngineService.GoodreadsCommitRequest req,
            HttpServletRequest http
    ) {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        return migrationService.commitGoodreadsRun(principal, runId, req, http.getRemoteAddr(), http.getHeader("User-Agent"));
    }

    @PostMapping("/authors-csv")
    @Operation(summary = "Import monitored authors from a CSV list with provenance tracking")
    public MigrationEngineService.MigrationRunView importAuthorsCsv(
            @RequestBody MigrationEngineService.AuthorsCsvImportRequest req,
            HttpServletRequest http
    ) {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        return migrationService.importAuthorsCsv(principal, req, http.getRemoteAddr(), http.getHeader("User-Agent"));
    }

    @GetMapping("/unmatched")
    @Operation(summary = "List unmatched library disk units pending adoption")
    public List<MigrationEngineService.UnmatchedUnitView> listUnmatched(
            @RequestParam(required = false) String libraryId,
            @RequestParam(defaultValue = "false") boolean includeIgnored
    ) {
        return migrationService.listUnmatchedUnits(AuthContext.requireAuthenticated(), libraryId, includeIgnored);
    }

    @PostMapping("/unmatched/{unitId}/adopt")
    @Operation(summary = "Adopt an unmatched unit into a catalog work (returns a reversible runId for Undo)")
    public MigrationEngineService.AdoptUnmatchedResult adoptUnmatched(
            @PathVariable String unitId,
            @RequestBody(required = false) MigrationEngineService.AdoptUnmatchedRequest req,
            HttpServletRequest http
    ) {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        return migrationService.adoptUnmatchedUnit(principal, unitId, req, http.getRemoteAddr(), http.getHeader("User-Agent"));
    }

    @PostMapping("/unmatched/{unitId}/ignore")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Toggle ignored flag on an unmatched disk unit")
    public void ignoreUnmatched(
            @PathVariable String unitId,
            @RequestParam(defaultValue = "true") boolean ignored
    ) {
        migrationService.setUnmatchedIgnored(AuthContext.requireAuthenticated(), unitId, ignored);
    }

    @GetMapping("/{runId}/rollback-preview")
    @Operation(summary = "Preview exact entities to be deleted or restored when rolling back a migration run")
    public MigrationProvenanceRecorder.RollbackPreview previewRollback(@PathVariable String runId) {
        AuthContext.requireAuthenticated();
        return provenanceRecorder.previewRollback(runId);
    }

    @PostMapping("/{runId}/rollback")
    @Operation(summary = "Atomically roll back a migration run in reverse provenance order (delete CREATED, restore UPDATED snapshots)")
    public MigrationProvenanceRecorder.RollbackResult executeRollback(
            @PathVariable String runId,
            HttpServletRequest http
    ) {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        return provenanceRecorder.executeRollback(principal, runId, http.getRemoteAddr(), http.getHeader("User-Agent"));
    }
}
