package eu.pajonti.yolk.metadata;

import eu.pajonti.yolk.security.AuthContext;
import eu.pajonti.yolk.security.Permission;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.users.AuditAction;
import eu.pajonti.yolk.users.AuditService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.Map;
import java.util.Set;

@RestController
@RequestMapping("/api/v1")
public class MetadataController {

    public record ApplyMetadataRequest(
            MetadataCandidate candidate,
            MetadataAggregatorService.ApplyMode applyMode,
            Set<String> selectedFields
    ) {}

    public record ResolveReviewRequest(
            boolean approve,
            int candidateIndex,
            Set<String> selectedFields
    ) {}

    public record BulkIsbnImportRequest(
            String libraryId,
            String rawText,
            boolean enrichOnline
    ) {}

    private final MetadataAggregatorService aggregatorService;
    private final CustomOpenApiProviderService customProviderService;
    private final PhysicalBookAndIsbnService physicalBookService;
    private final AuditService auditService;

    public MetadataController(
            MetadataAggregatorService aggregatorService,
            CustomOpenApiProviderService customProviderService,
            PhysicalBookAndIsbnService physicalBookService,
            AuditService auditService
    ) {
        this.aggregatorService = aggregatorService;
        this.customProviderService = customProviderService;
        this.physicalBookService = physicalBookService;
        this.auditService = auditService;
    }

    @GetMapping("/metadata/providers")
    public List<MetadataAggregatorService.ProviderInfo> listProviders() {
        AuthContext.requireAuthenticated();
        return aggregatorService.listProviders();
    }

    @GetMapping("/metadata/search")
    public List<MetadataCandidate> searchMetadata(
            @RequestParam(required = false) String title,
            @RequestParam(required = false) String author,
            @RequestParam(required = false) String isbn,
            @RequestParam(required = false) String asin,
            @RequestParam(required = false) String mediaType,
            @RequestParam(required = false) String language,
            @RequestParam(required = false) Double durationSeconds,
            @RequestParam(required = false) List<String> providers
    ) {
        AuthContext.requirePermission(Permission.CAN_EDIT_METADATA);
        return aggregatorService.searchAll(
                new MetadataQuery(title, author, isbn, asin, mediaType, language, durationSeconds),
                providers
        );
    }

    @GetMapping(value = "/metadata/search/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamMetadataSearch(
            @RequestParam(required = false) String title,
            @RequestParam(required = false) String author,
            @RequestParam(required = false) String isbn,
            @RequestParam(required = false) String asin,
            @RequestParam(required = false) String mediaType,
            @RequestParam(required = false) List<String> providers
    ) {
        AuthContext.requirePermission(Permission.CAN_EDIT_METADATA);
        return aggregatorService.streamSearch(
                new MetadataQuery(title, author, isbn, asin, mediaType, null, null),
                providers
        );
    }

    @PostMapping("/works/{workId}/metadata/apply")
    public Map<String, Object> applyMetadata(
            @PathVariable String workId,
            @RequestBody ApplyMetadataRequest req,
            HttpServletRequest httpReq
    ) {
        YolkPrincipal actor = AuthContext.requirePermission(Permission.CAN_EDIT_METADATA);
        Map<String, Object> result = aggregatorService.applyCandidateToWork(
                workId, req.candidate(), req.applyMode(), req.selectedFields()
        );
        auditService.record(AuditAction.METADATA_APPLIED, "INFO", actor, "WORK", workId,
                httpReq.getRemoteAddr(), httpReq.getHeader("User-Agent"),
                Map.of("provider", req.candidate().provider()));
        return result;
    }

    @GetMapping("/metadata/review-queue")
    public List<MetadataAggregatorService.ReviewProposalView> listReviewQueue(
            @RequestParam(defaultValue = "PENDING") String status
    ) {
        AuthContext.requirePermission(Permission.CAN_EDIT_METADATA);
        return aggregatorService.listReviewQueue(status);
    }

    @PostMapping("/metadata/review-queue/{id}/resolve")
    public Map<String, Object> resolveReview(
            @PathVariable String id,
            @RequestBody ResolveReviewRequest req
    ) {
        AuthContext.requirePermission(Permission.CAN_EDIT_METADATA);
        return aggregatorService.resolveReviewProposal(id, req.approve(), req.candidateIndex(), req.selectedFields());
    }

    @GetMapping("/metadata/custom-providers")
    public List<CustomOpenApiProviderService.CustomProviderView> listCustomProviders() {
        AuthContext.requirePermission(Permission.CAN_MANAGE_METADATA_CONFIG);
        return customProviderService.listAll();
    }

    @PostMapping("/metadata/custom-providers")
    @ResponseStatus(HttpStatus.CREATED)
    public CustomOpenApiProviderService.CustomProviderView createCustomProvider(
            @RequestBody CustomOpenApiProviderService.UpsertCustomProviderInput input
    ) {
        AuthContext.requirePermission(Permission.CAN_MANAGE_METADATA_CONFIG);
        return customProviderService.create(input);
    }

    @DeleteMapping("/metadata/custom-providers/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteCustomProvider(@PathVariable String id) {
        AuthContext.requirePermission(Permission.CAN_MANAGE_METADATA_CONFIG);
        customProviderService.delete(id);
    }

    @PostMapping("/works/physical")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> createPhysicalBook(
            @RequestBody PhysicalBookAndIsbnService.CreatePhysicalBookInput input,
            HttpServletRequest httpReq
    ) {
        YolkPrincipal actor = AuthContext.requirePermission(Permission.CAN_EDIT_METADATA);
        String id = physicalBookService.createPhysicalBook(input);
        auditService.record(AuditAction.WORK_CREATED, "INFO", actor, "WORK", id,
                httpReq.getRemoteAddr(), httpReq.getHeader("User-Agent"), Map.of("physical", true));
        return Map.of("id", id);
    }

    @PostMapping("/works/import-isbn")
    public PhysicalBookAndIsbnService.IsbnImportReport importIsbns(@RequestBody BulkIsbnImportRequest req) {
        AuthContext.requirePermission(Permission.CAN_EDIT_METADATA);
        return physicalBookService.importBulkIsbns(req.libraryId(), req.rawText(), req.enrichOnline());
    }
}
