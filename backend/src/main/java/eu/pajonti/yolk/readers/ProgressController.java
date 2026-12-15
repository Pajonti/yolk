package eu.pajonti.yolk.readers;

import eu.pajonti.yolk.security.AuthContext;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/v1")
public class ProgressController {

    public record SaveReaderPrefsRequest(String readerKind, String scopeType, String workId, String prefsJson) {}

    private final ProgressService progressService;

    public ProgressController(ProgressService progressService) {
        this.progressService = progressService;
    }

    @GetMapping("/works/{workId}/progress")
    public ProgressService.WorkProgressView getWorkProgress(@PathVariable String workId) {
        return progressService.getWorkProgress(AuthContext.requireAuthenticated(), workId);
    }

    @PutMapping("/works/{workId}/progress")
    public ProgressService.WorkProgressView updateWorkProgress(
            @PathVariable String workId,
            @RequestBody ProgressService.UpdateWorkProgressInput input
    ) {
        return progressService.updateWorkProgress(AuthContext.requireAuthenticated(), workId, input);
    }

    @PutMapping("/files/{fileId}/progress")
    public ProgressService.WorkProgressView updateFileProgress(
            @PathVariable String fileId,
            @RequestBody ProgressService.UpdateFileProgressInput input
    ) {
        return progressService.updateFileProgress(AuthContext.requireAuthenticated(), fileId, input);
    }

    @GetMapping("/reader-preferences")
    public Map<String, Object> getReaderPreferences(
            @RequestParam(defaultValue = "EBOOK") String readerKind,
            @RequestParam(required = false) String workId
    ) {
        return progressService.getReaderPreferences(AuthContext.requireAuthenticated(), readerKind, workId);
    }

    @PutMapping("/reader-preferences")
    public Map<String, Object> saveReaderPreferences(@RequestBody SaveReaderPrefsRequest req) {
        return progressService.saveReaderPreferences(
                AuthContext.requireAuthenticated(), req.readerKind(), req.scopeType(), req.workId(), req.prefsJson()
        );
    }

    @PostMapping("/series/{seriesId}/hide")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void hideSeries(@PathVariable String seriesId) {
        progressService.setSeriesHidden(AuthContext.requireAuthenticated(), seriesId, true);
    }

    @DeleteMapping("/series/{seriesId}/hide")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void unhideSeries(@PathVariable String seriesId) {
        progressService.setSeriesHidden(AuthContext.requireAuthenticated(), seriesId, false);
    }
}
