package eu.pajonti.yolk.acquisition.search;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/acquisition/profiles")
@Tag(name = "Acquisition Profiles", description = "Quality, Metadata and Delay profile management")
public class ProfilesController {

    private final ProfilesService profilesService;

    public ProfilesController(ProfilesService profilesService) {
        this.profilesService = profilesService;
    }

    @GetMapping("/quality")
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "List quality profiles")
    public List<ProfilesService.QualityProfileView> listQuality() {
        return profilesService.listQualityProfiles();
    }

    @PostMapping("/quality")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "Create quality profile")
    public ProfilesService.QualityProfileView createQuality(@RequestBody ProfilesService.UpsertQualityProfileInput input) {
        return profilesService.createQualityProfile(input);
    }

    @PutMapping("/quality/{id}")
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "Update quality profile")
    public ProfilesService.QualityProfileView updateQuality(@PathVariable String id, @RequestBody ProfilesService.UpsertQualityProfileInput input) {
        return profilesService.updateQualityProfile(id, input);
    }

    @DeleteMapping("/quality/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "Delete quality profile")
    public void deleteQuality(@PathVariable String id) {
        profilesService.deleteQualityProfile(id);
    }

    @GetMapping("/metadata")
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "List metadata profiles")
    public List<ProfilesService.MetadataProfileView> listMetadata() {
        return profilesService.listMetadataProfiles();
    }

    @PostMapping("/metadata")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "Create metadata profile")
    public ProfilesService.MetadataProfileView createMetadata(@RequestBody ProfilesService.UpsertMetadataProfileInput input) {
        return profilesService.createMetadataProfile(input);
    }

    @PutMapping("/metadata/{id}")
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "Update metadata profile")
    public ProfilesService.MetadataProfileView updateMetadata(@PathVariable String id, @RequestBody ProfilesService.UpsertMetadataProfileInput input) {
        return profilesService.updateMetadataProfile(id, input);
    }

    @DeleteMapping("/metadata/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "Delete metadata profile")
    public void deleteMetadata(@PathVariable String id) {
        profilesService.deleteMetadataProfile(id);
    }

    @GetMapping("/delay")
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "List delay profiles")
    public List<ProfilesService.DelayProfileView> listDelay() {
        return profilesService.listDelayProfiles();
    }

    @PostMapping("/delay")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "Create delay profile")
    public ProfilesService.DelayProfileView createDelay(@RequestBody ProfilesService.UpsertDelayProfileInput input) {
        return profilesService.createDelayProfile(input);
    }

    @PutMapping("/delay/{id}")
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "Update delay profile")
    public ProfilesService.DelayProfileView updateDelay(@PathVariable String id, @RequestBody ProfilesService.UpsertDelayProfileInput input) {
        return profilesService.updateDelayProfile(id, input);
    }

    @DeleteMapping("/delay/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasAuthority('PERM_CAN_MANAGE_ACQUISITION')")
    @Operation(summary = "Delete delay profile")
    public void deleteDelay(@PathVariable String id) {
        profilesService.deleteDelayProfile(id);
    }
}
