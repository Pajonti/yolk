package eu.pajonti.yolk.pipelines;

import eu.pajonti.yolk.security.AuthContext;
import eu.pajonti.yolk.security.YolkPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/v1/pipelines")
@Tag(name = "Pipelines", description = "Calibre CLI conversions (33 formats), Polish, Kindle EPUB Fixer 2.0, CBR->CBZ & Disk File Organizer")
public class PipelineController {

    private final CalibrePipelineService pipelineService;
    private final KindleEpubFixerService fixerService;
    private final FileOrganizerService organizerService;

    public PipelineController(
            CalibrePipelineService pipelineService,
            KindleEpubFixerService fixerService,
            FileOrganizerService organizerService
    ) {
        this.pipelineService = pipelineService;
        this.fixerService = fixerService;
        this.organizerService = organizerService;
    }

    @GetMapping("/capabilities")
    @Operation(summary = "Inspect available CLI binaries (ebook-convert, ebook-polish, kepubify, bsdtar/7zz) and 33 supported formats")
    public CalibrePipelineService.CapabilitiesView capabilities() {
        return pipelineService.capabilities();
    }

    @GetMapping("/jobs")
    @Operation(summary = "List persistent conversion, polish, fixer and CBR->CBZ pipeline jobs")
    public List<CalibrePipelineService.ConversionJobView> listJobs(
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String batchId,
            @RequestParam(defaultValue = "50") int limit
    ) {
        return pipelineService.listJobs(AuthContext.requireAuthenticated(), status, batchId, limit);
    }

    @GetMapping("/jobs/{jobId}")
    @Operation(summary = "Get detailed status and log output of a pipeline job")
    public CalibrePipelineService.ConversionJobView getJob(@PathVariable String jobId) {
        return pipelineService.getJob(AuthContext.requireAuthenticated(), jobId);
    }

    @PostMapping("/jobs/{jobId}/cancel")
    @Operation(summary = "Cancel a pending or running pipeline job and terminate its active subprocess")
    public CalibrePipelineService.ConversionJobView cancelJob(@PathVariable String jobId) {
        return pipelineService.cancelJob(AuthContext.requireAuthenticated(), jobId);
    }

    @PostMapping("/convert")
    @Operation(summary = "Convert an ebook media file to one of the supported target formats via Calibre CLI / kepubify")
    public CalibrePipelineService.ConversionJobView convert(
            @RequestBody CalibrePipelineService.ConvertRequest request,
            HttpServletRequest http
    ) {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        return pipelineService.queueConversion(principal, request, http.getRemoteAddr(), http.getHeader("User-Agent"));
    }

    @PostMapping("/convert-library")
    @Operation(summary = "Queue a persistent bulk Convert Library batch across eligible works in a library")
    public CalibrePipelineService.ConvertLibraryResult convertLibrary(
            @RequestBody CalibrePipelineService.ConvertLibraryRequest request,
            HttpServletRequest http
    ) {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        return pipelineService.convertLibrary(principal, request, http.getRemoteAddr(), http.getHeader("User-Agent"));
    }

    @PostMapping("/polish")
    @Operation(summary = "Run Calibre ebook-polish (-c -o -U) and/or embed metadata/cover under ADR-03 SAFE_COPY_ON_WRITE")
    public CalibrePipelineService.ConversionJobView polish(
            @RequestBody CalibrePipelineService.PolishRequest request,
            HttpServletRequest http
    ) {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        return pipelineService.polishOrEmbed(principal, request, http.getRemoteAddr(), http.getHeader("User-Agent"));
    }

    @PostMapping("/cbr-to-cbz")
    @Operation(summary = "Convert a CBR/CB7/CBT comic archive into a clean CBZ ZIP archive")
    public CalibrePipelineService.ConversionJobView cbrToCbz(
            @RequestBody CalibrePipelineService.CbrToCbzRequest request,
            HttpServletRequest http
    ) {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        return pipelineService.queueCbrToCbz(principal, request, http.getRemoteAddr(), http.getHeader("User-Agent"));
    }

    @PostMapping("/epub-fixer/{mediaFileId}")
    @Operation(summary = "Run clean-room Kindle EPUB Fixer 2.0 under ADR-03 SAFE_COPY_ON_WRITE preserving partialMD5 history")
    public KindleEpubFixerService.FixResult fixEpub(
            @PathVariable String mediaFileId,
            @RequestBody(required = false) KindleEpubFixerService.FixOptions options,
            HttpServletRequest http
    ) {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        return fixerService.fixMediaFile(principal, mediaFileId, options, http.getRemoteAddr(), http.getHeader("User-Agent"));
    }

    @PostMapping("/organize/preview")
    @Operation(summary = "Preview disk file reorganization & renaming plan (dry-run) for a Work, Author or Library")
    public FileOrganizerService.OrganizePlan previewOrganize(@RequestBody FileOrganizerService.OrganizeRequest request) {
        return organizerService.preview(AuthContext.requireAuthenticated(), request);
    }

    @PostMapping("/organize/apply")
    @Operation(summary = "Atomically apply disk file reorganization & renaming and update SQLite paths")
    public FileOrganizerService.OrganizeApplyResult applyOrganize(
            @RequestBody FileOrganizerService.OrganizeRequest request,
            HttpServletRequest http
    ) {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        return organizerService.apply(principal, request, http.getRemoteAddr(), http.getHeader("User-Agent"));
    }
}
