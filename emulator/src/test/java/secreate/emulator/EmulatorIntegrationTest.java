package secreate.emulator;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;

@SpringBootTest(webEnvironment = RANDOM_PORT, properties = {
        "secreate.emulator.inbound-token=test-inbound",
        "secreate.emulator.events-token=test-events",
        "secreate.emulator.demo-enabled=true",
        "secreate.emulator.execution-delay=1s",
        "secreate.emulator.execution-poll=40ms",
        "secreate.emulator.notification-poll=40ms",
        "secreate.emulator.notification-delay=30s",
        "secreate.emulator.first-retry-delay=70ms",
        "secreate.emulator.second-retry-delay=120ms"
})
@DirtiesContext
@Import(EmulatorIntegrationTest.TestServices.class)
class EmulatorIntegrationTest {
    private static final String OPERATIONS = "/api/integration/v1/operations/";
    private static final String DEMO = "/demo/api/";
    private static final String TOKEN = "Bearer test-inbound";
    private static final String INPUT = """
            {"contractVersion":1,"inputs":{"warehouseCode":" WH-01 ","batchCode":" lot-42 ",
            "expectedQuantity":100,"actualQuantity":96}}
            """;
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17.12-bookworm");
    private static final JsonMapper STUB_JSON = JsonMapper.builder().build();
    private static final ConcurrentHashMap<UUID, Queue<Integer>> RESPONSES = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<UUID, Queue<Event>> EVENTS = new ConcurrentHashMap<>();
    private static HttpServer stub;

    @DynamicPropertySource
    static void services(DynamicPropertyRegistry registry) throws IOException {
        POSTGRES.start();
        stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/api/integration/v1/events", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            UUID id = UUID.fromString(STUB_JSON.readTree(body).path("operationId").asString());
            Queue<Integer> scripted = RESPONSES.get(id);
            Integer status = scripted == null ? null : scripted.poll();
            EVENTS.computeIfAbsent(id, ignored -> new ConcurrentLinkedQueue<>()).add(
                    new Event(body, exchange.getRequestHeaders().getFirst("Authorization")));
            exchange.sendResponseHeaders(status == null ? 204 : status, -1);
            exchange.close();
        });
        stub.start();
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("secreate.emulator.events-url",
                () -> "http://127.0.0.1:" + stub.getAddress().getPort() + "/api/integration/v1/events");
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TestServices {
        @Bean
        AutoCloseable stopTestServices() {
            return () -> {
                stub.stop(0);
                POSTGRES.stop();
            };
        }
    }

    @LocalServerPort
    int port;

    @Autowired
    JsonMapper json;

    @Test
    void checksRequestsAndRecordsExecutionOrRefusal() throws Exception {
        UUID id = UUID.randomUUID();
        try (var http = HttpClient.newHttpClient()) {
            assertThat(body(http.send(request(OPERATIONS + id).GET().build(), HttpResponse.BodyHandlers.ofString()), 401)
                    .path("code").asString()).isEqualTo("INVALID_SERVICE_TOKEN");
            assertThat(body(send(http, "GET", OPERATIONS + id, ""), 404).path("operationId").asString())
                    .isEqualTo(id.toString());
            assertThat(body(put(http, id, INPUT.replace("100", "100.0")), 400).path("code").asString())
                    .isEqualTo("INVALID_MESSAGE");
            assertThat(body(put(http, id, INPUT.replace("\"contractVersion\":1", "\"contractVersion\":2")), 400)
                    .path("code").asString()).isEqualTo("INVALID_MESSAGE");
            assertThat(body(put(http, id, INPUT + "{}"), 400).path("code").asString()).isEqualTo("INVALID_MESSAGE");

            JsonNode accepted = body(put(http, id, INPUT), 200);
            assertThat(accepted.path("state").asString()).isEqualTo("ACCEPTED");
            assertThat(accepted.path("stateVersion").asInt()).isEqualTo(1);
            assertThat(accepted.path("inputs").path("batchCode").asString()).isEqualTo("LOT-42");
            assertThat(accepted.has("result")).isFalse();

            UUID matched = UUID.randomUUID();
            UUID surplus = UUID.randomUUID();
            UUID rejected = UUID.randomUUID();
            body(put(http, matched, INPUT.replace("96", "100")), 200);
            body(put(http, surplus, INPUT.replace("96", "102")), 200);
            JsonNode refusal = body(put(http, rejected, INPUT.replace("WH-01", "WH-99")), 200);
            assertThat(refusal.path("state").asString()).isEqualTo("REJECTED");
            assertThat(refusal.path("failure").path("code").asString()).isEqualTo("UNKNOWN_WAREHOUSE");
            assertThat(details(http, rejected).path("executionCount").asInt()).isZero();

            assertResult(http, id, "SHORTAGE", 4);
            assertResult(http, matched, "MATCHED", 0);
            assertResult(http, surplus, "SURPLUS", 2);
            assertThat(details(http, id).path("executionCount").asInt()).isEqualTo(1);
            await().untilAsserted(() -> assertThat(EVENTS.get(rejected)).isNotEmpty());
            assertThat(json.readTree(EVENTS.get(rejected).element().body())).isEqualTo(refusal);
        }
    }

    @Test
    void logsConcurrentReceiptsAndConflictWithoutRepeatingExecution() throws Exception {
        UUID id = UUID.randomUUID();
        try (var http = HttpClient.newHttpClient()) {
            List<CompletableFuture<HttpResponse<String>>> pending = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                pending.add(http.sendAsync(putRequest(id, UUID.randomUUID(), INPUT), HttpResponse.BodyHandlers.ofString()));
            }
            for (var response : pending) {
                body(response.join(), 200);
            }

            JsonNode completed = assertResult(http, id, "SHORTAGE", 4);
            JsonNode replay = body(put(http, id, INPUT.replace(" lot-42 ", "LOT-42")), 200);
            assertThat(replay).isEqualTo(completed);
            JsonNode conflict = body(put(http, id, INPUT.replace("96", "97")), 409);
            assertThat(conflict.path("code").asString()).isEqualTo("OPERATION_PAYLOAD_CONFLICT");
            assertThat(conflict.path("operationId").asString()).isEqualTo(id.toString());
            JsonNode card = details(http, id);
            assertThat(card.path("snapshot")).isEqualTo(completed);
            assertThat(card.path("executionCount").asInt()).isEqualTo(1);
            assertThat(card.path("receipts").valueStream().map(receipt -> receipt.path("outcome").asString()).toList())
                    .containsExactly("ACCEPTED", "REPLAY", "REPLAY", "REPLAY", "REPLAY", "PAYLOAD_CONFLICT");
            assertThat(card.path("receipts").valueStream().map(receipt -> receipt.path("attemptId").asString()).toList())
                    .doesNotHaveDuplicates();
        }
    }

    @Test
    void retriesTemporaryFailuresAndStopsOnPermanentRejection() throws Exception {
        UUID delivered = UUID.randomUUID();
        UUID stopped = UUID.randomUUID();
        RESPONSES.put(delivered, new ConcurrentLinkedQueue<>(List.of(503, 502, 204)));
        RESPONSES.put(stopped, new ConcurrentLinkedQueue<>(List.of(409)));
        try (var http = HttpClient.newHttpClient()) {
            body(put(http, delivered, INPUT), 200);
            body(put(http, stopped, INPUT), 200);
            assertDelivery(http, delivered, "DELIVERED", 3);
            assertDelivery(http, stopped, "HTTP_409", 1);

            assertThat(EVENTS.get(delivered)).hasSize(3).allSatisfy(event -> {
                assertThat(event.authorization()).isEqualTo("Bearer test-events");
                assertThat(json.readTree(event.body())).isEqualTo(details(http, delivered).path("snapshot"));
            });
            assertThat(EVENTS.get(stopped)).hasSize(1);
        }
    }

    @Test
    void replaysDelayedEventAndUsesPersistedDemoSettings() throws Exception {
        UUID id = UUID.randomUUID();
        try (var http = HttpClient.newHttpClient()) {
            modes(http, new DemoModes.Modes(false, false, true, true, true));
            try {
                body(put(http, id, INPUT), 200);
                assertThat(send(http, "POST", DEMO + "operations/" + id + "/replay", "").statusCode()).isEqualTo(409);
                modes(http, new DemoModes.Modes(false, false, false, false, false));

                await().untilAsserted(() -> assertThat(details(http, id).path("snapshot").path("state").asString())
                        .isEqualTo("FAILED"));
                JsonNode card = details(http, id);
                assertThat(card.path("snapshot").path("failure").path("code").asString()).isEqualTo("EXECUTION_FAILED");
                assertThat(card.path("executionCount").asInt()).isEqualTo(1);
                assertThat(EVENTS.get(id)).isNull();
                assertThat(send(http, "POST", DEMO + "operations/" + id + "/replay", "").statusCode()).isEqualTo(204);
                await().untilAsserted(() -> assertThat(EVENTS.get(id)).hasSize(2));
                assertDelivery(http, id, "DELIVERED", 1);
                assertThat(EVENTS.get(id)).allSatisfy(event ->
                        assertThat(json.readTree(event.body())).isEqualTo(card.path("snapshot")));
                assertThat(details(http, id).path("executionCount").asInt()).isEqualTo(1);
            } finally {
                modes(http, new DemoModes.Modes(false, false, false, false, false));
            }
        }
    }

    private JsonNode assertResult(HttpClient http, UUID id, String kind, int difference) {
        return await().until(() -> body(send(http, "GET", OPERATIONS + id, ""), 200), snapshot ->
                snapshot.path("state").asString().equals("COMPLETED")
                        && snapshot.path("stateVersion").asInt() == 2
                        && snapshot.path("result").path("kind").asString().equals(kind)
                        && snapshot.path("result").path("differenceQuantity").asInt() == difference);
    }

    private void assertDelivery(HttpClient http, UUID id, String outcome, int attempts) {
        await().untilAsserted(() -> {
            JsonNode state = details(http, id).path("notification");
            assertThat(state.path("stopReason").asString()).isEqualTo(outcome);
            assertThat(state.path("attemptsStarted").asInt()).isEqualTo(attempts);
        });
    }

    private void modes(HttpClient http, DemoModes.Modes modes) throws Exception {
        assertThat(send(http, "PUT", DEMO + "modes", json.writeValueAsString(modes)).statusCode()).isEqualTo(204);
    }

    private JsonNode details(HttpClient http, UUID id) throws Exception {
        return body(send(http, "GET", DEMO + "operations/" + id, ""), 200);
    }

    private JsonNode body(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).as("HTTP response: %s", response.body()).isEqualTo(status);
        return json.readTree(response.body());
    }

    private HttpResponse<String> put(HttpClient http, UUID id, String input) throws Exception {
        return http.send(putRequest(id, UUID.randomUUID(), input), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest putRequest(UUID id, UUID attempt, String input) {
        return request(OPERATIONS + id).header("Authorization", TOKEN).header("X-Attempt-Id", attempt.toString())
                .PUT(HttpRequest.BodyPublishers.ofString(input)).build();
    }

    private HttpResponse<String> send(HttpClient http, String method, String path, String input) throws Exception {
        HttpRequest request = request(path).header("Authorization", TOKEN).header("X-Emulator-Demo", "1")
                .method(method, HttpRequest.BodyPublishers.ofString(input)).build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json");
    }

    private record Event(String body, String authorization) {}
}
