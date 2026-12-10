package com.foodrescue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The shop dashboard's live updates over a real WebSocket, against the running server: a socket
 * client, a separate HTTP client acting as the customer, and messages crossing between them.
 */
// A database of its own: a server on a real port is a separate application, whose demo data would
// clash with the shared test database.
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "foodrescue.geocoding.enabled=false",
        "spring.datasource.url=jdbc:h2:mem:live;DB_CLOSE_DELAY=-1;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH"})
class LiveUpdatesIntegrationTest {

    @LocalServerPort int port;
    @Autowired ObjectMapper json;
    private final HttpClient http = HttpClient.newHttpClient();

    /** Collects what the server sends on one socket. */
    static class Listener implements WebSocket.Listener {
        final BlockingQueue<String> messages = new LinkedBlockingQueue<>();
        final StringBuilder part = new StringBuilder();
        volatile boolean closed;

        @Override
        public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            part.append(data);
            if (last) { messages.add(part.toString()); part.setLength(0); }
            ws.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket ws, int status, String reason) {
            closed = true;
            return null;
        }
    }

    private JsonNode api(String method, String path, String token, Object body) throws Exception {
        HttpRequest.Builder r = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        if (token != null) r.header("Authorization", "Bearer " + token);
        String text = http.send(r.build(), HttpResponse.BodyHandlers.ofString()).body();
        return text.isEmpty() ? null : json.readTree(text);
    }

    private String login(String email) throws Exception {
        return api("POST", "/api/v1/auth/login", null, Map.of("email", email, "password", "demo1234")).get("token").asText();
    }

    private Listener open(String token, long storeId) throws Exception {
        Listener listener = new Listener();
        WebSocket ws = http.newWebSocketBuilder().buildAsync(URI.create("ws://localhost:" + port + "/ws/store"), listener).get(5, TimeUnit.SECONDS);
        ws.sendText(json.writeValueAsString(Map.of("type", "auth", "token", token, "storeId", storeId)), true).get(5, TimeUnit.SECONDS);
        return listener;
    }

    private JsonNode next(Listener l) throws Exception {
        String m = l.messages.poll(5, TimeUnit.SECONDS);
        assertThat(m).as("no message within 5 seconds").isNotNull();
        return json.readTree(m);
    }

    private long bakeryId(String ownerToken) throws Exception {
        for (JsonNode s : api("GET", "/api/v1/stores/mine", ownerToken, null)) {
            if (s.get("name").asText().equals("Corner Bakery")) return s.get("id").asLong();
        }
        throw new AssertionError("no Corner Bakery");
    }

    @Test
    void theDashboardHearsAboutReservationsAndCancellationsAtOnce() throws Exception {
        String owner = login("owner@example.com");
        long bakery = bakeryId(owner);
        Listener dashboard = open(owner, bakery);
        assertThat(next(dashboard).get("type").asText()).isEqualTo("ready");

        String customer = login("beneficiary@example.com");
        long itemId = -1;
        for (JsonNode i : api("GET", "/api/v1/food-items/nearby?lat=45.7537&lng=21.2257&radiusKm=1", null, null)) {
            if (i.get("storeId").asLong() == bakery) itemId = i.get("id").asLong();
        }
        long orderId = api("POST", "/api/v1/food-items/" + itemId + "/reservations", customer, Map.of("quantity", 1)).get("orderId").asLong();
        JsonNode reserved = next(dashboard);
        assertThat(reserved.get("type").asText()).isEqualTo("changed");
        assertThat(reserved.get("reason").asText()).isEqualTo("RESERVED");

        api("POST", "/api/v1/orders/" + orderId + "/cancel", customer, null);
        assertThat(next(dashboard).get("reason").asText()).isEqualTo("CANCELLED");
    }

    @Test
    void onlyTheStoresOwnSignedInOwnerMayListen() throws Exception {
        String owner = login("owner@example.com");
        long bakery = bakeryId(owner);

        Listener badToken = open("not-a-token", bakery);
        assertThat(next(badToken).get("message").asText()).isEqualTo("Please sign in");

        Listener customer = open(login("student@example.com"), bakery);
        assertThat(next(customer).get("message").asText()).isEqualTo("Only shop owners get live updates");

        String otherOwner = api("POST", "/api/v1/users", null, Map.of("fullName", "Other Owner",
                "email", "other-" + UUID.randomUUID() + "@test.ro", "password", "demo1234", "role", "STORE_OWNER", "acceptTerms", true))
                .get("token").asText();
        Listener stranger = open(otherOwner, bakery);
        assertThat(next(stranger).get("message").asText()).isEqualTo("You do not manage this store");

        Thread.sleep(300);
        assertThat(badToken.closed && customer.closed && stranger.closed).as("refused sockets are closed").isTrue();
    }
}
