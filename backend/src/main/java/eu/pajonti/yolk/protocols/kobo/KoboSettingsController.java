package eu.pajonti.yolk.protocols.kobo;

import eu.pajonti.yolk.security.YolkPrincipal;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * BFF management endpoints for a user's Kobo Sync settings and revocable token.
 */
@RestController
@RequestMapping("/api/v1/kobo")
public class KoboSettingsController {

    private final KoboSyncService koboSyncService;

    public KoboSettingsController(KoboSyncService koboSyncService) {
        this.koboSyncService = koboSyncService;
    }

    @GetMapping("/settings")
    public KoboSyncService.KoboSettingsView getSettings(@AuthenticationPrincipal YolkPrincipal principal) {
        return koboSyncService.getOrCreateSettings(principal);
    }

    @PutMapping("/settings")
    public KoboSyncService.KoboSettingsView updateSettings(
            @AuthenticationPrincipal YolkPrincipal principal,
            @RequestBody KoboSyncService.UpdateKoboSettingsInput input
    ) {
        return koboSyncService.updateSettings(principal, input);
    }

    @PostMapping("/token/rotate")
    public KoboSyncService.KoboSettingsView rotateToken(@AuthenticationPrincipal YolkPrincipal principal) {
        return koboSyncService.rotateToken(principal);
    }

    @DeleteMapping("/token")
    public Map<String, Object> revokeToken(@AuthenticationPrincipal YolkPrincipal principal) {
        koboSyncService.revokeToken(principal);
        return Map.of("revoked", true);
    }

    @PostMapping("/force-full-sync")
    public KoboSyncService.KoboSettingsView forceFullSync(@AuthenticationPrincipal YolkPrincipal principal) {
        return koboSyncService.forceFullSync(principal);
    }
}
