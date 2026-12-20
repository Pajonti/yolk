package eu.pajonti.yolk.protocols.email;

import eu.pajonti.yolk.security.YolkPrincipal;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * BFF REST controller for Send-to-eReader providers, e-reader devices, 1-click send, and delayed Auto-Send queue.
 */
@RestController
@RequestMapping("/api/v1/email")
public class EmailEreaderController {

    public record ScheduleAutoSendRequest(String deviceId, String workId, Integer delayMinutes) {}

    private final EmailProviderService providerService;
    private final SendToEreaderService sendService;

    public EmailEreaderController(EmailProviderService providerService, SendToEreaderService sendService) {
        this.providerService = providerService;
        this.sendService = sendService;
    }

    @GetMapping("/providers")
    public List<EmailProviderService.EmailProviderView> listProviders(@AuthenticationPrincipal YolkPrincipal principal) {
        return providerService.listProviders(principal);
    }

    @PostMapping("/providers")
    @ResponseStatus(HttpStatus.CREATED)
    public EmailProviderService.EmailProviderView createProvider(
            @AuthenticationPrincipal YolkPrincipal principal,
            @RequestBody EmailProviderService.UpsertEmailProviderRequest req
    ) {
        return providerService.createProvider(principal, req);
    }

    @PutMapping("/providers/{id}")
    public EmailProviderService.EmailProviderView updateProvider(
            @AuthenticationPrincipal YolkPrincipal principal,
            @PathVariable String id,
            @RequestBody EmailProviderService.UpsertEmailProviderRequest req
    ) {
        return providerService.updateProvider(principal, id, req);
    }

    @DeleteMapping("/providers/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteProvider(@AuthenticationPrincipal YolkPrincipal principal, @PathVariable String id) {
        providerService.deleteProvider(principal, id);
    }

    @GetMapping("/devices")
    public List<EmailProviderService.EreaderDeviceView> listDevices(@AuthenticationPrincipal YolkPrincipal principal) {
        return providerService.listDevices(principal);
    }

    @PostMapping("/devices")
    @ResponseStatus(HttpStatus.CREATED)
    public EmailProviderService.EreaderDeviceView createDevice(
            @AuthenticationPrincipal YolkPrincipal principal,
            @RequestBody EmailProviderService.UpsertEreaderDeviceRequest req
    ) {
        return providerService.createDevice(principal, req);
    }

    @PutMapping("/devices/{id}")
    public EmailProviderService.EreaderDeviceView updateDevice(
            @AuthenticationPrincipal YolkPrincipal principal,
            @PathVariable String id,
            @RequestBody EmailProviderService.UpsertEreaderDeviceRequest req
    ) {
        return providerService.updateDevice(principal, id, req);
    }

    @DeleteMapping("/devices/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteDevice(@AuthenticationPrincipal YolkPrincipal principal, @PathVariable String id) {
        providerService.deleteDevice(principal, id);
    }

    @PostMapping("/send")
    public SendToEreaderService.SendEmailResult sendWork(
            @AuthenticationPrincipal YolkPrincipal principal,
            @RequestBody SendToEreaderService.SendEmailRequest req
    ) {
        return sendService.sendWork(principal, req);
    }

    @GetMapping("/auto-sends")
    public List<SendToEreaderService.ScheduledAutoSendView> listAutoSends(@AuthenticationPrincipal YolkPrincipal principal) {
        return sendService.listAutoSends(principal);
    }

    @PostMapping("/auto-sends")
    @ResponseStatus(HttpStatus.CREATED)
    public SendToEreaderService.ScheduledAutoSendView scheduleAutoSend(
            @AuthenticationPrincipal YolkPrincipal principal,
            @RequestBody ScheduleAutoSendRequest req
    ) {
        return sendService.scheduleAutoSend(principal, req.deviceId(), req.workId(), req.delayMinutes());
    }

    @DeleteMapping("/auto-sends/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void cancelAutoSend(@AuthenticationPrincipal YolkPrincipal principal, @PathVariable String id) {
        sendService.cancelAutoSend(principal, id);
    }

    @GetMapping("/capabilities")
    public Map<String, Object> capabilities() {
        return Map.of("calibreConvertAvailable", sendService.isCalibreConvertAvailable());
    }
}
