package eu.pajonti.yolk.acquisition.clients;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/acquisition/clients")
@Tag(name = "Download Clients", description = "7 download clients (SABnzbd, NZBGet, qBittorrent, Transmission, Deluge, rTorrent, slskd) and 8-step Path Doctor")
public class DownloadClientController {

    private final DownloadClientService clientService;
    private final PathDoctorService pathDoctorService;

    public DownloadClientController(DownloadClientService clientService, PathDoctorService pathDoctorService) {
        this.clientService = clientService;
        this.pathDoctorService = pathDoctorService;
    }

    @GetMapping
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "List download clients")
    public List<DownloadClientService.DownloadClientView> list() {
        return clientService.listClients();
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "Create download client")
    public DownloadClientService.DownloadClientView create(@RequestBody DownloadClientService.UpsertDownloadClientInput input) {
        return clientService.createClient(input);
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "Update download client")
    public DownloadClientService.DownloadClientView update(@PathVariable String id, @RequestBody DownloadClientService.UpsertDownloadClientInput input) {
        return clientService.updateClient(id, input);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "Delete download client")
    public void delete(@PathVariable String id) {
        clientService.deleteClient(id);
    }

    @PostMapping("/{id}/test")
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "Test download client connection & version")
    public DownloadClientAdapter.ConnectionTestResult test(@PathVariable String id) {
        return clientService.testClient(id);
    }

    @PostMapping("/{id}/path-doctor")
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "Run 8-step Path Doctor diagnostic including real hardlink inode probe")
    public PathDoctorService.PathDoctorReport pathDoctor(
            @PathVariable String id,
            @RequestParam(required = false) String libraryId
    ) {
        return pathDoctorService.runDiagnostic(id, libraryId);
    }
}
