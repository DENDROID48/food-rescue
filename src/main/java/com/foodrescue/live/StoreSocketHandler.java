package com.foodrescue.live;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.foodrescue.service.StoreService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.io.IOException;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Live updates for a shop's Today dashboard over a WebSocket ({@code /ws/store}).
 *
 * <p>The page opens the socket and sends its login first:
 * {@code {"type": "auth", "token": "<login token>", "storeId": 1}}. (Browsers cannot add an
 * Authorization header to a WebSocket, and a token in the address would end up in server logs.)
 * The token is checked like any API call, including signed-out and blocked accounts, and the
 * store must be the owner's own. Only then does the socket receive
 * {@code {"type": "changed", "reason": "CANCELLED"}} whenever a reservation is made, cancelled,
 * collected or not collected at that store, right after the change is saved.</p>
 *
 * <p>Many shops and devices are served at once: each socket is wrapped so that messages from
 * different threads (web requests, the expiry job) never interleave.</p>
 */
@Component
@Slf4j
public class StoreSocketHandler extends TextWebSocketHandler {

    /** Open, signed-in sockets per store. */
    private final Map<Long, Set<WebSocketSession>> byStore = new ConcurrentHashMap<>();
    /** Which store each socket listens to, to remove it again. */
    private final Map<String, Long> storeOf = new ConcurrentHashMap<>();

    private final JwtDecoder jwtDecoder;
    private final StoreService storeService;
    private final ObjectMapper json;

    public StoreSocketHandler(JwtDecoder jwtDecoder, StoreService storeService, ObjectMapper json) {
        this.jwtDecoder = jwtDecoder;
        this.storeService = storeService;
        this.json = json;
    }

    @Override
    protected void handleTextMessage(WebSocketSession raw, TextMessage message) throws IOException {
        JsonNode msg;
        try {
            msg = json.readTree(message.getPayload());
        } catch (IOException e) {
            refuse(raw, "Not JSON");
            return;
        }
        if (!"auth".equals(msg.path("type").asText())) return; // nothing else is expected from the page
        long storeId = msg.path("storeId").asLong(0);
        Long ownerId;
        try {
            Jwt jwt = jwtDecoder.decode(msg.path("token").asText(""));
            if (!"STORE_OWNER".equals(jwt.getClaimAsString("role"))) {
                refuse(raw, "Only shop owners get live updates");
                return;
            }
            ownerId = Long.valueOf(jwt.getSubject());
            storeService.requireOwnedStore(ownerId, storeId);
        } catch (JwtException e) {
            refuse(raw, "Please sign in");
            return;
        } catch (RuntimeException e) {
            refuse(raw, "You do not manage this store");
            return;
        }
        forget(raw.getId());
        WebSocketSession session = new ConcurrentWebSocketSessionDecorator(raw, 5_000, 64 * 1024);
        byStore.computeIfAbsent(storeId, id -> ConcurrentHashMap.newKeySet()).add(session);
        storeOf.put(raw.getId(), storeId);
        send(session, Map.of("type", "ready", "storeId", storeId));
        log.debug("Owner {} listens to store {} live", ownerId, storeId);
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        forget(session.getId());
    }

    /** After the change is saved: tell every dashboard of that store. */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onStoreChanged(StoreChanged event) {
        Set<WebSocketSession> sessions = byStore.get(event.storeId());
        if (sessions == null) return;
        Map<String, Object> payload = Map.of("type", "changed", "reason", event.reason());
        for (WebSocketSession s : sessions) {
            if (s.isOpen()) send(s, payload);
            else sessions.remove(s);
        }
    }

    /** How many dashboards listen to a store (for tests and logging). */
    public int listeners(Long storeId) {
        Set<WebSocketSession> s = byStore.get(storeId);
        return s == null ? 0 : (int) s.stream().filter(WebSocketSession::isOpen).count();
    }

    private void send(WebSocketSession session, Map<String, Object> payload) {
        try {
            session.sendMessage(new TextMessage(json.writeValueAsString(payload)));
        } catch (IOException | IllegalStateException e) {
            log.debug("Could not send to socket {}: {}", session.getId(), e.getMessage());
        }
    }

    private void refuse(WebSocketSession session, String reason) throws IOException {
        if (session.isOpen()) {
            session.sendMessage(new TextMessage(json.writeValueAsString(Map.of("type", "error", "message", reason))));
            session.close(CloseStatus.POLICY_VIOLATION.withReason(reason));
        }
    }

    private void forget(String sessionId) {
        Long storeId = storeOf.remove(sessionId);
        if (storeId == null) return;
        Set<WebSocketSession> sessions = byStore.get(storeId);
        if (sessions != null) sessions.removeIf(s -> s.getId().equals(sessionId));
    }
}
