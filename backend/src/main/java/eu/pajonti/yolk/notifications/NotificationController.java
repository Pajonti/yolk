package eu.pajonti.yolk.notifications;

import eu.pajonti.yolk.security.AuthContext;
import eu.pajonti.yolk.security.Permission;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.users.AuditAction;
import eu.pajonti.yolk.users.AuditService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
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

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/notifications")
public class NotificationController {

    private final NotificationOutboxService outboxService;
    private final AuditService auditService;

    public NotificationController(NotificationOutboxService outboxService, AuditService auditService) {
        this.outboxService = outboxService;
        this.auditService = auditService;
    }

    @GetMapping("/channels")
    public List<NotificationOutboxService.ChannelView> listChannels() {
        AuthContext.requirePermission(Permission.CAN_MANAGE_GLOBAL_SETTINGS);
        return outboxService.listChannels();
    }

    @PostMapping("/channels")
    @ResponseStatus(HttpStatus.CREATED)
    public NotificationOutboxService.ChannelView createChannel(
            @RequestBody NotificationOutboxService.UpsertChannelInput input,
            HttpServletRequest req
    ) {
        YolkPrincipal actor = AuthContext.requirePermission(Permission.CAN_MANAGE_GLOBAL_SETTINGS);
        var created = outboxService.createChannel(input);
        auditService.record(AuditAction.NOTIFICATION_CHANNEL_UPDATED, "INFO", actor, "NOTIFICATION_CHANNEL", created.id(),
                req.getRemoteAddr(), req.getHeader("User-Agent"), Map.of("action", "CREATE", "type", created.channelType()));
        return created;
    }

    @PatchMapping("/channels/{id}")
    public NotificationOutboxService.ChannelView updateChannel(
            @PathVariable String id,
            @RequestBody NotificationOutboxService.UpsertChannelInput input,
            HttpServletRequest req
    ) {
        YolkPrincipal actor = AuthContext.requirePermission(Permission.CAN_MANAGE_GLOBAL_SETTINGS);
        var updated = outboxService.updateChannel(id, input);
        auditService.record(AuditAction.NOTIFICATION_CHANNEL_UPDATED, "INFO", actor, "NOTIFICATION_CHANNEL", id,
                req.getRemoteAddr(), req.getHeader("User-Agent"), Map.of("action", "UPDATE"));
        return updated;
    }

    @DeleteMapping("/channels/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteChannel(@PathVariable String id, HttpServletRequest req) {
        YolkPrincipal actor = AuthContext.requirePermission(Permission.CAN_MANAGE_GLOBAL_SETTINGS);
        outboxService.deleteChannel(id);
        auditService.record(AuditAction.NOTIFICATION_CHANNEL_UPDATED, "WARN", actor, "NOTIFICATION_CHANNEL", id,
                req.getRemoteAddr(), req.getHeader("User-Agent"), Map.of("action", "DELETE"));
    }

    @PostMapping("/channels/{id}/test")
    public NotificationOutboxService.DeliveryView testChannel(@PathVariable String id) {
        AuthContext.requirePermission(Permission.CAN_MANAGE_GLOBAL_SETTINGS);
        return outboxService.enqueueTestForChannel(id);
    }

    @GetMapping("/deliveries")
    public List<NotificationOutboxService.DeliveryView> listDeliveries(
            @RequestParam(required = false) String channelId,
            @RequestParam(defaultValue = "50") int limit
    ) {
        AuthContext.requirePermission(Permission.CAN_MANAGE_GLOBAL_SETTINGS);
        return outboxService.listDeliveries(channelId, limit);
    }

    @PostMapping("/deliveries/{id}/retry")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void retryDelivery(@PathVariable String id) {
        AuthContext.requirePermission(Permission.CAN_MANAGE_GLOBAL_SETTINGS);
        outboxService.retryDelivery(id);
    }
}
