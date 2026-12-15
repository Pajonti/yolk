package eu.pajonti.yolk.readers;

import eu.pajonti.yolk.security.AuthContext;
import eu.pajonti.yolk.security.YolkPrincipal;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.List;

@RestController
@RequestMapping("/api/v1/notebook")
public class NotebookController {

    private final NotebookService notebookService;
    private final ObjectMapper objectMapper;

    public NotebookController(NotebookService notebookService, ObjectMapper objectMapper) {
        this.notebookService = notebookService;
        this.objectMapper = objectMapper;
    }

    @GetMapping
    public List<NotebookService.NotebookEntryView> list(
            @RequestParam(required = false) String workId,
            @RequestParam(required = false) String entryType,
            @RequestParam(required = false) String q
    ) {
        return notebookService.listEntries(AuthContext.requireAuthenticated(), workId, entryType, q);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public NotebookService.NotebookEntryView create(@RequestBody NotebookService.CreateNotebookEntryInput input) {
        return notebookService.create(AuthContext.requireAuthenticated(), input);
    }

    @PatchMapping("/{id}")
    public NotebookService.NotebookEntryView update(
            @PathVariable String id,
            @RequestBody NotebookService.UpdateNotebookEntryInput input
    ) {
        return notebookService.update(AuthContext.requireAuthenticated(), id, input);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable String id) {
        notebookService.delete(AuthContext.requireAuthenticated(), id);
    }

    @GetMapping("/export")
    public ResponseEntity<byte[]> export(
            @RequestParam(defaultValue = "markdown") String format,
            @RequestParam(required = false) String workId
    ) throws Exception {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        if ("json".equalsIgnoreCase(format)) {
            List<NotebookService.NotebookEntryView> entries = notebookService.listEntries(principal, workId, null, null);
            byte[] json = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(entries);
            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_JSON)
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"yolk-notebook.json\"")
                    .body(json);
        }
        String md = notebookService.exportMarkdown(principal, workId);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("text/markdown; charset=utf-8"))
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"yolk-notebook.md\"")
                .body(md.getBytes(StandardCharsets.UTF_8));
    }
}
