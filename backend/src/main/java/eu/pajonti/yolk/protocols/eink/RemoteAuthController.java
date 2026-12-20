package eu.pajonti.yolk.protocols.eink;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import eu.pajonti.yolk.security.SessionService;
import eu.pajonti.yolk.security.YolkPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Magic Link / QR Code Remote Login REST API (/api/v1/auth/remote/**).
 */
@RestController
@RequestMapping("/api/v1/auth/remote")
public class RemoteAuthController {

    public record InitRequest(String deviceLabel) {}
    public record ApproveRequest(String code) {}
    public record PollRequest(String code, String pollSecret) {}

    public record PollResponse(
            String status,
            boolean authenticated,
            String username
    ) {}

    private static final int MAX_POLLS_PER_MINUTE = 60;

    private final RemoteAuthService remoteAuthService;
    private final SessionService sessionService;
    private final Cache<String, AtomicInteger> pollRateLimit = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofMinutes(1))
            .maximumSize(10_000)
            .build();

    public RemoteAuthController(RemoteAuthService remoteAuthService, SessionService sessionService) {
        this.remoteAuthService = remoteAuthService;
        this.sessionService = sessionService;
    }

    @PostMapping("/init")
    @ResponseStatus(HttpStatus.CREATED)
    public RemoteAuthService.RemoteInitResponse init(
            @RequestBody(required = false) InitRequest req,
            HttpServletRequest httpReq
    ) {
        String baseUrl = ServletUriComponentsBuilder.fromRequestUri(httpReq).replacePath("").replaceQuery(null).build().toUriString();
        String label = (req != null && req.deviceLabel() != null && !req.deviceLabel().isBlank())
                ? req.deviceLabel() : detectEinkDeviceLabel(httpReq.getHeader("User-Agent"));
        return remoteAuthService.init(baseUrl, label, httpReq.getRemoteAddr());
    }

    @PostMapping("/approve")
    public RemoteAuthService.RemoteApproveResponse approve(
            @AuthenticationPrincipal YolkPrincipal principal,
            @RequestBody ApproveRequest req
    ) {
        if (principal == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Authentication required to approve remote login");
        }
        return remoteAuthService.approve(principal, req != null ? req.code() : null);
    }

    @PostMapping("/poll")
    public PollResponse poll(
            @RequestBody PollRequest req,
            HttpServletRequest httpReq,
            HttpServletResponse httpResp
    ) {
        String ip = httpReq.getRemoteAddr() == null ? "unknown" : httpReq.getRemoteAddr();
        int count = pollRateLimit.get(ip, k -> new AtomicInteger(0)).incrementAndGet();
        if (count > MAX_POLLS_PER_MINUTE) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Remote login poll rate limit exceeded");
        }
        var outcome = remoteAuthService.poll(
                req != null ? req.code() : null,
                req != null ? req.pollSecret() : null,
                httpReq.getRemoteAddr(),
                httpReq.getHeader("User-Agent")
        );
        if (outcome.authenticated() && outcome.issuedSession() != null) {
            sessionService.writeAuthCookies(httpReq, httpResp, outcome.issuedSession());
        }
        return new PollResponse(outcome.status(), outcome.authenticated(), outcome.username());
    }

    @GetMapping("/detect")
    public Map<String, Object> detectEink(HttpServletRequest req) {
        String ua = req.getHeader("User-Agent");
        boolean eink = isEinkUserAgent(ua);
        return Map.of("einkDetected", eink, "deviceLabel", detectEinkDeviceLabel(ua), "litePath", "/lite");
    }

    public static boolean isEinkUserAgent(String ua) {
        if (ua == null) return false;
        String lower = ua.toLowerCase();
        return lower.contains("kindle") || lower.contains("kobo") || lower.contains("tolino")
                || lower.contains("boox") || lower.contains("onyx") || lower.contains("pocketbook")
                || lower.contains("remarkable") || lower.contains("e-ink") || lower.contains("silk");
    }

    public static String detectEinkDeviceLabel(String ua) {
        if (ua == null) return "E-Ink Reader";
        String lower = ua.toLowerCase();
        if (lower.contains("kindle")) return "Kindle Browser";
        if (lower.contains("kobo")) return "Kobo Browser";
        if (lower.contains("tolino")) return "Tolino Browser";
        if (lower.contains("boox") || lower.contains("onyx")) return "Boox E-Ink";
        if (lower.contains("pocketbook")) return "PocketBook Browser";
        return "E-Ink Reader";
    }
}
