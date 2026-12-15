package eu.pajonti.yolk.config;

import eu.pajonti.yolk.security.SessionService;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.shared.RealtimeEventBus;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.server.HandshakeInterceptor;

import java.util.Map;
import java.util.Optional;

@Configuration
@EnableWebSocket
public class WebSocketConfig implements WebSocketConfigurer {

    private final RealtimeEventBus realtimeEventBus;
    private final SessionService sessionService;

    public WebSocketConfig(RealtimeEventBus realtimeEventBus, SessionService sessionService) {
        this.realtimeEventBus = realtimeEventBus;
        this.sessionService = sessionService;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(realtimeEventBus, "/ws")
                .addInterceptors(new CookieAuthHandshakeInterceptor())
                .setAllowedOriginPatterns("*");
    }

    private class CookieAuthHandshakeInterceptor implements HandshakeInterceptor {
        @Override
        public boolean beforeHandshake(
                ServerHttpRequest request,
                ServerHttpResponse response,
                WebSocketHandler wsHandler,
                Map<String, Object> attributes
        ) {
            if (request instanceof ServletServerHttpRequest servletReq) {
                HttpServletRequest httpReq = servletReq.getServletRequest();
                String cookie = SessionService.extractCookie(httpReq, SessionService.COOKIE_SESSION);
                Optional<YolkPrincipal> principal = sessionService.authenticateCookie(cookie);
                if (principal.isPresent()) {
                    attributes.put(RealtimeEventBus.ATTR_PRINCIPAL, principal.get());
                    return true;
                }
            }
            return false;
        }

        @Override
        public void afterHandshake(
                ServerHttpRequest request,
                ServerHttpResponse response,
                WebSocketHandler wsHandler,
                Exception exception
        ) {}
    }
}
