package eu.pajonti.yolk.shared;

import eu.pajonti.yolk.security.Permission;
import eu.pajonti.yolk.security.YolkPrincipal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * Native Spring WebSocket hub (ADR-07) pushing realtime events targeted by userId, permission or admin role.
 */
@Component
public class RealtimeEventBus extends TextWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(RealtimeEventBus.class);
    public static final String ATTR_PRINCIPAL = "yolk.principal";

    private final ObjectMapper objectMapper;
    private final Set<WebSocketSession> sessions = ConcurrentHashMap.newKeySet();

    public RealtimeEventBus(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        Object principal = session.getAttributes().get(ATTR_PRINCIPAL);
        if (!(principal instanceof YolkPrincipal yp)) {
            try {
                session.close(CloseStatus.POLICY_VIOLATION);
            } catch (IOException ignored) {
                // Ignore close failure
            }
            return;
        }
        sessions.add(session);
        sendDirect(session, "CONNECTED", Map.of("userId", yp.userId(), "username", yp.username()));
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        sessions.remove(session);
    }

    public void sendToUser(String userId, String type, Object payload) {
        broadcastMatching(yp -> yp.userId().equals(userId), type, payload);
    }

    public void sendToAdmins(String type, Object payload) {
        broadcastMatching(YolkPrincipal::isAdmin, type, payload);
    }

    public void sendToPermission(Permission permission, String type, Object payload) {
        broadcastMatching(yp -> yp.has(permission), type, payload);
    }

    public int activeConnectionCount() {
        return sessions.size();
    }

    private void broadcastMatching(Predicate<YolkPrincipal> filter, String type, Object payload) {
        if (sessions.isEmpty()) {
            return;
        }
        String json = serializeEvent(type, payload);
        if (json == null) {
            return;
        }
        TextMessage message = new TextMessage(json);
        for (WebSocketSession session : sessions) {
            if (!session.isOpen()) {
                sessions.remove(session);
                continue;
            }
            if (session.getAttributes().get(ATTR_PRINCIPAL) instanceof YolkPrincipal yp && filter.test(yp)) {
                try {
                    synchronized (session) {
                        if (session.isOpen()) {
                            session.sendMessage(message);
                        }
                    }
                } catch (IOException e) {
                    log.debug("Closing broken WebSocket session {}: {}", session.getId(), e.getMessage());
                    sessions.remove(session);
                }
            }
        }
    }

    private void sendDirect(WebSocketSession session, String type, Object payload) {
        String json = serializeEvent(type, payload);
        if (json == null) {
            return;
        }
        try {
            synchronized (session) {
                if (session.isOpen()) {
                    session.sendMessage(new TextMessage(json));
                }
            }
        } catch (IOException ignored) {
            sessions.remove(session);
        }
    }

    private String serializeEvent(String type, Object payload) {
        try {
            return objectMapper.writeValueAsString(Map.of(
                    "type", type,
                    "timestamp", Instant.now().toString(),
                    "payload", payload == null ? Map.of() : payload
            ));
        } catch (Exception e) {
            log.warn("Failed to serialize WebSocket event {}: {}", type, e.getMessage());
            return null;
        }
    }
}
