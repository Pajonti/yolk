package eu.pajonti.yolk.acquisition.search;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/acquisition")
@Tag(name = "Acquisition Indexers", description = "Newznab/Torznab indexers and Prowlarr synchronization")
public class IndexerController {

    private final IndexerService indexerService;

    public IndexerController(IndexerService indexerService) {
        this.indexerService = indexerService;
    }

    @GetMapping("/indexers")
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "List configured Newznab/Torznab indexers")
    public List<IndexerService.IndexerView> listIndexers() {
        return indexerService.listIndexers();
    }

    @PostMapping("/indexers")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "Create a Newznab/Torznab indexer")
    public IndexerService.IndexerView createIndexer(@RequestBody IndexerService.UpsertIndexerInput input) {
        return indexerService.createIndexer(input);
    }

    @PutMapping("/indexers/{id}")
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "Update a Newznab/Torznab indexer")
    public IndexerService.IndexerView updateIndexer(@PathVariable String id, @RequestBody IndexerService.UpsertIndexerInput input) {
        return indexerService.updateIndexer(id, input);
    }

    @DeleteMapping("/indexers/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "Delete an indexer")
    public void deleteIndexer(@PathVariable String id) {
        indexerService.deleteIndexer(id);
    }

    @PostMapping("/indexers/{id}/test")
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "Test indexer capabilities (?t=caps)")
    public IndexerService.CapsTestResult testIndexer(@PathVariable String id) {
        return indexerService.testIndexerCaps(id);
    }

    @PostMapping("/indexers/{id}/reset-cooldown")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "Clear exponential cooldown on an indexer")
    public void resetCooldown(@PathVariable String id) {
        indexerService.resetCooldown(id);
    }

    @GetMapping("/prowlarr")
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "List Prowlarr instances")
    public List<IndexerService.ProwlarrView> listProwlarr() {
        return indexerService.listProwlarrInstances();
    }

    @PostMapping("/prowlarr")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "Register a Prowlarr instance")
    public IndexerService.ProwlarrView createProwlarr(@RequestBody IndexerService.UpsertProwlarrInput input) {
        return indexerService.createProwlarrInstance(input);
    }

    @DeleteMapping("/prowlarr/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "Delete a Prowlarr instance")
    public void deleteProwlarr(@PathVariable String id) {
        indexerService.deleteProwlarrInstance(id);
    }

    @PostMapping("/prowlarr/{id}/sync")
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "Synchronize indexers from Prowlarr (with 100xxx categories and anti-wipe guard)")
    public IndexerService.ProwlarrSyncResult syncProwlarr(@PathVariable String id) {
        return indexerService.syncProwlarr(id);
    }
}
