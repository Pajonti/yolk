package eu.pajonti.yolk.audio.tools;

import eu.pajonti.yolk.security.AuthContext;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/audio")
@Tag(name = "Audio Tools", description = "FFmpeg M4B merger, hardlink-safe metadata/cover/chapter embedder and interactive chapter editor")
public class AudioToolsController {

    private final AudioToolsService toolsService;

    public AudioToolsController(AudioToolsService toolsService) {
        this.toolsService = toolsService;
    }

    @GetMapping("/works/{workId}/chapters")
    @PreAuthorize("hasAnyAuthority('PERM_CAN_LISTEN', 'PERM_CAN_READ', 'PERM_CAN_EDIT_METADATA')")
    @Operation(summary = "Get chapter editor state (chapters, tracks, duration, ASIN)")
    public AudioToolsService.ChapterEditorView getChapters(@PathVariable String workId) {
        return toolsService.getChapters(AuthContext.current().orElseThrow(), workId);
    }

    @PutMapping("/works/{workId}/chapters")
    @PreAuthorize("hasAuthority('PERM_CAN_EDIT_METADATA')")
    @Operation(summary = "Save chapters, apply shift times, bulk pattern rename, regenerate from tracks or re-parse OverDrive markers")
    public AudioToolsService.ChapterEditorView updateChapters(
            @PathVariable String workId,
            @RequestBody AudioToolsService.UpdateChaptersRequest req
    ) {
        return toolsService.updateChapters(AuthContext.current().orElseThrow(), workId, req);
    }

    @PostMapping("/works/{workId}/chapters/lookup")
    @PreAuthorize("hasAuthority('PERM_CAN_EDIT_METADATA')")
    @Operation(summary = "Lookup audiobook chapters from Audnexus / Audible across 10 regions")
    public AudioToolsService.AudnexusLookupResponse lookupChapters(
            @PathVariable String workId,
            @RequestBody AudioToolsService.AudnexusLookupRequest req
    ) {
        return toolsService.lookupAudnexusChapters(AuthContext.current().orElseThrow(), workId, req);
    }

    @GetMapping("/works/{workId}/embed/preview")
    @PreAuthorize("hasAuthority('PERM_CAN_EDIT_METADATA')")
    @Operation(summary = "Preview metadata tags, cover, chapters and hardlink status before embedding")
    public AudioToolsService.EmbedPreviewResponse previewEmbed(@PathVariable String workId) {
        return toolsService.previewEmbed(AuthContext.current().orElseThrow(), workId);
    }

    @PostMapping("/works/{workId}/embed")
    @PreAuthorize("hasAuthority('PERM_CAN_EDIT_METADATA')")
    @Operation(summary = "Embed metadata tags, JPEG cover and chapters via FFmpeg (ADR-03 SAFE_COPY_ON_WRITE)")
    public AudioToolsService.EmbedResult embedMetadata(
            @PathVariable String workId,
            @RequestBody(required = false) AudioToolsService.EmbedRequest req
    ) {
        AudioToolsService.EmbedRequest effective = req == null
                ? new AudioToolsService.EmbedRequest(true, true, true)
                : req;
        return toolsService.embedMetadata(AuthContext.current().orElseThrow(), workId, effective);
    }

    @PostMapping("/works/{workId}/merge-m4b")
    @PreAuthorize("hasAuthority('PERM_CAN_EDIT_METADATA')")
    @Operation(summary = "Merge multi-track audiobook or re-encode single file into chaptered M4B with cover and tags")
    public AudioToolsService.MergeM4bResult mergeToM4b(
            @PathVariable String workId,
            @RequestBody(required = false) AudioToolsService.MergeM4bRequest req
    ) {
        AudioToolsService.MergeM4bRequest effective = req == null
                ? new AudioToolsService.MergeM4bRequest("auto_copy", null, null, true, true, true, true, false)
                : req;
        return toolsService.mergeToM4b(AuthContext.current().orElseThrow(), workId, effective);
    }

    @GetMapping("/tools/jobs")
    @PreAuthorize("hasAuthority('PERM_CAN_EDIT_METADATA')")
    @Operation(summary = "List active FFmpeg audio tool jobs")
    public List<AudioToolsService.ToolJobView> listJobs() {
        return toolsService.listActiveJobs();
    }

    @PostMapping("/tools/jobs/{jobId}/cancel")
    @PreAuthorize("hasAuthority('PERM_CAN_EDIT_METADATA')")
    @Operation(summary = "Cancel a running FFmpeg audio tool job")
    public ResponseEntity<Map<String, Object>> cancelJob(@PathVariable String jobId) {
        boolean cancelled = toolsService.cancelJob(jobId);
        return ResponseEntity.ok(Map.of("jobId", jobId, "cancelled", cancelled));
    }
}
