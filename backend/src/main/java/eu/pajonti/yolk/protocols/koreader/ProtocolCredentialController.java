package eu.pajonti.yolk.protocols.koreader;

import eu.pajonti.yolk.security.AuthContext;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/protocols/credentials")
@Tag(name = "Protocol Credentials", description = "Dedicated credentials for OPDS 1.2, Komga API and KOReader Sync")
public class ProtocolCredentialController {

    private final ProtocolCredentialService credentialService;

    public ProtocolCredentialController(ProtocolCredentialService credentialService) {
        this.credentialService = credentialService;
    }

    @GetMapping
    @PreAuthorize("isAuthenticated()")
    @Operation(summary = "List the current user's dedicated protocol credentials")
    public List<ProtocolCredentialService.CredentialView> list() {
        return credentialService.listForUser(AuthContext.current().orElseThrow());
    }

    @GetMapping("/opds-options")
    @PreAuthorize("isAuthenticated()")
    @Operation(summary = "List available OPDS sort orders and root menu entries")
    public Map<String, Object> opdsOptions() {
        return Map.of(
                "sortOrders", ProtocolCredentialService.VALID_OPDS_SORTS,
                "defaultMenu", ProtocolCredentialService.DEFAULT_OPDS_MENU
        );
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("isAuthenticated()")
    @Operation(summary = "Create or update a dedicated OPDS, Komga or KOReader credential")
    public ProtocolCredentialService.CredentialView upsert(
            @RequestBody ProtocolCredentialService.UpsertCredentialRequest req
    ) {
        return credentialService.createOrUpdate(AuthContext.current().orElseThrow(), req);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("isAuthenticated()")
    @Operation(summary = "Revoke a dedicated protocol credential")
    public void delete(@PathVariable String id) {
        credentialService.deleteCredential(AuthContext.current().orElseThrow(), id);
    }
}
