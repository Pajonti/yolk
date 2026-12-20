package eu.pajonti.yolk.metadata.manager;

import eu.pajonti.yolk.security.AuthContext;
import eu.pajonti.yolk.security.YolkPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/v1/metadata-manager")
@Tag(name = "Metadata Manager", description = "8-axis catalog hygiene: Merge, Rename, Split, Delete, Select Similar & Author Relink")
public class MetadataManagerController {

    private final MetadataManagerService service;

    public MetadataManagerController(MetadataManagerService service) {
        this.service = service;
    }

    @GetMapping("/{axis}")
    @Operation(summary = "List metadata entities on one of the 8 axes (AUTHORS, NARRATORS, SERIES, CATEGORIES, TAGS, MOODS, PUBLISHERS, LANGUAGES)")
    public List<MetadataManagerService.EntityItemView> list(
            @PathVariable String axis,
            @RequestParam(required = false) String q
    ) {
        return service.listEntities(AuthContext.requireAuthenticated(), axis, q);
    }

    @GetMapping("/{axis}/similar")
    @Operation(summary = "Select Similar: find fuzzy Levenshtein & diacritic-folded duplicate entity clusters")
    public List<MetadataManagerService.SimilarClusterView> findSimilar(
            @PathVariable String axis,
            @RequestParam(defaultValue = "0.78") double threshold
    ) {
        return service.findSimilar(AuthContext.requireAuthenticated(), axis, threshold);
    }

    @PostMapping("/{axis}/merge")
    @Operation(summary = "Merge multiple metadata entities into a target entity and refresh FTS5")
    public MetadataManagerService.MutationResult merge(
            @PathVariable String axis,
            @RequestBody MetadataManagerService.MergeRequest req,
            HttpServletRequest http
    ) {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        return service.merge(principal, axis, req, http.getRemoteAddr(), http.getHeader("User-Agent"));
    }

    @PostMapping("/{axis}/rename")
    @Operation(summary = "Rename a metadata entity (automatically merging if normalized name collides)")
    public MetadataManagerService.MutationResult rename(
            @PathVariable String axis,
            @RequestBody MetadataManagerService.RenameRequest req,
            HttpServletRequest http
    ) {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        return service.rename(principal, axis, req, http.getRemoteAddr(), http.getHeader("User-Agent"));
    }

    @PostMapping("/{axis}/split")
    @Operation(summary = "Split a combined metadata entity (e.g. 'A & B') into distinct entities across all linked works")
    public MetadataManagerService.MutationResult split(
            @PathVariable String axis,
            @RequestBody MetadataManagerService.SplitRequest req,
            HttpServletRequest http
    ) {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        return service.split(principal, axis, req, http.getRemoteAddr(), http.getHeader("User-Agent"));
    }

    @DeleteMapping("/{axis}/{id}")
    @Operation(summary = "Delete a metadata entity or clear scalar publisher/language values")
    public MetadataManagerService.MutationResult delete(
            @PathVariable String axis,
            @PathVariable String id,
            HttpServletRequest http
    ) {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        return service.deleteEntity(principal, axis, id, http.getRemoteAddr(), http.getHeader("User-Agent"));
    }

    @PostMapping("/authors/{contributorId}/relink")
    @Operation(summary = "Relink works from an author to another existing or newly created author")
    public MetadataManagerService.MutationResult relinkAuthor(
            @PathVariable String contributorId,
            @RequestBody MetadataManagerService.RelinkAuthorRequest req,
            HttpServletRequest http
    ) {
        YolkPrincipal principal = AuthContext.requireAuthenticated();
        return service.relinkAuthor(principal, contributorId, req, http.getRemoteAddr(), http.getHeader("User-Agent"));
    }
}
