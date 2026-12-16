package eu.pajonti.yolk.requests;

import eu.pajonti.yolk.security.AuthContext;
import eu.pajonti.yolk.security.YolkPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/requests")
@Tag(name = "User Requests", description = "Book and author request workflow (accessible to cloisonné REQUESTER accounts)")
public class RequestController {

    private final RequestService requestService;

    public RequestController(RequestService requestService) {
        this.requestService = requestService;
    }

    public record ReviewNoteInput(String note) {}

    @GetMapping("/search")
    @PreAuthorize("hasAnyAuthority('PERM_CAN_REQUEST', 'PERM_CAN_MANAGE_REQUESTS')")
    @Operation(summary = "Search books/authors for requesting (safe for cloisonné REQUESTER role)")
    public List<RequestService.RequestSearchItem> search(
            @RequestParam String q,
            @RequestParam(defaultValue = "true") boolean includeExternal
    ) {
        return requestService.searchForRequest(q, includeExternal);
    }

    @GetMapping
    @PreAuthorize("hasAnyAuthority('PERM_CAN_REQUEST', 'PERM_CAN_MANAGE_REQUESTS')")
    @Operation(summary = "List user's own requests (or all requests for moderators)")
    public List<RequestService.RequestView> list(@RequestParam(required = false) String status) {
        YolkPrincipal principal = AuthContext.current().orElseThrow();
        return requestService.listRequests(principal, status);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAnyAuthority('PERM_CAN_REQUEST', 'PERM_CAN_MANAGE_REQUESTS')")
    @Operation(summary = "Create a book or author request (supports auto-approve, UTC daily quota, format widening & forUser)")
    public RequestService.RequestView create(@RequestBody RequestService.CreateRequestInput input) {
        YolkPrincipal principal = AuthContext.current().orElseThrow();
        return requestService.createRequest(principal, input);
    }

    @PostMapping("/{id}/approve")
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_REQUESTS')")
    @Operation(summary = "Approve a pending request")
    public RequestService.RequestView approve(@PathVariable String id, @RequestBody(required = false) ReviewNoteInput input) {
        YolkPrincipal reviewer = AuthContext.current().orElseThrow();
        return requestService.approveRequest(id, reviewer, input == null ? null : input.note());
    }

    @PostMapping("/{id}/decline")
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_REQUESTS')")
    @Operation(summary = "Decline a pending request")
    public RequestService.RequestView decline(@PathVariable String id, @RequestBody(required = false) ReviewNoteInput input) {
        YolkPrincipal reviewer = AuthContext.current().orElseThrow();
        return requestService.declineRequest(id, reviewer, input == null ? null : input.note());
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasAnyAuthority('PERM_CAN_REQUEST', 'PERM_CAN_MANAGE_REQUESTS')")
    @Operation(summary = "Cancel or delete a request")
    public void delete(@PathVariable String id) {
        YolkPrincipal principal = AuthContext.current().orElseThrow();
        requestService.cancelRequest(id, principal);
    }
}
