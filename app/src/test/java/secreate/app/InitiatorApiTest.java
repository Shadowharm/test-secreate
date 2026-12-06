package secreate.app;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;

@SpringBootTest(webEnvironment = RANDOM_PORT, properties = {
        "secreate.demo.password=secreate-test",
        "secreate.integration.delivery-enabled=false",
        "secreate.integration.events-token=secreate-test-service",
        "secreate.integration.outbound-token=secreate-test-outbound"
})
class InitiatorApiTest {
    private static final String TASKS = "/api/v1/tasks";
    private static final String REPORT = "/api/v1/reports/completed-tasks";
    private static final String SESSION = "/api/v1/session";
    private static final String EVENTS = "/api/integration/v1/events";
    private static final String EVENTS_TOKEN = "secreate-test-service";
    private static final String OPERATOR = "/api/v1/operator";
    private static final String INCIDENTS = OPERATOR + "/incidents";
    private static final String OPERATIONS = OPERATOR + "/operations";
    private static final String INPUTS = """
            {"warehouseCode":"WH-99","batchCode":"  lot-42  ","expectedQuantity":100,"actualQuantity":96}
            """;
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17.12-bookworm");
    private static final AtomicReference<EmulatorReply> EMULATOR_REPLY = new AtomicReference<>();
    private static HttpServer emulator;

    private record EmulatorReply(int status, String body, CountDownLatch started, CountDownLatch release) {
        EmulatorReply(int status, String body) {
            this(status, body, null, null);
        }
    }

    @DynamicPropertySource
    static void services(DynamicPropertyRegistry registry) throws IOException {
        POSTGRES.start();
        emulator = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        emulator.createContext("/api/integration/v1/operations/", exchange -> {
            try (exchange) {
                if (!"GET".equals(exchange.getRequestMethod())
                        || !"Bearer secreate-test-outbound".equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    exchange.sendResponseHeaders(401, -1);
                    return;
                }
                var response = EMULATOR_REPLY.get();
                if (response.started() != null) {
                    response.started().countDown();
                    if (!response.release().await(5, TimeUnit.SECONDS)) {
                        exchange.sendResponseHeaders(504, -1);
                        return;
                    }
                }
                byte[] body = response.body().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(response.status(), body.length);
                exchange.getResponseBody().write(body);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        });
        emulator.start();
        registry.add("secreate.integration.emulator-url", () -> "http://127.0.0.1:" + emulator.getAddress().getPort());
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @AfterAll
    static void stopDatabase() {
        if (emulator != null) {
            emulator.stop(0);
        }
        POSTGRES.stop();
    }

    @LocalServerPort
    int port;

    @Autowired
    JsonMapper json;

    @Autowired
    JdbcClient jdbc;

    @BeforeEach
    void clearTasks() {
        jdbc.sql("TRUNCATE tasks RESTART IDENTITY CASCADE").update();
    }

    @Test
    void rotatesSessionAndCsrfAndEnforcesRoles() throws Exception {
        try (var browser = browser()) {
            assertError(browser.get(SESSION), 401, "AUTH_REQUIRED");
            var bootstrap = browser.get("/api/v1/csrf");
            String beforeLogin = body(bootstrap, 200).path("csrfToken").asString();
            assertThat(bootstrap.headers().firstValue("Set-Cookie").orElseThrow()).contains("HttpOnly", "SameSite=Lax");
            String anonymousId = browser.sessionId();

            assertError(browser.login("initiator-1", "wrong", beforeLogin), 401, "INVALID_CREDENTIALS");
            assertError(browser.login("unknown", "wrong", beforeLogin), 401, "INVALID_CREDENTIALS");
            assertError(browser.login("initiator-1", "secreate-test", null), 403, "CSRF_INVALID");
            assertThat(body(browser.login("initiator-1", "secreate-test", beforeLogin), 200)
                    .path("role").asString()).isEqualTo("INITIATOR");
            assertThat(browser.sessionId()).isNotEqualTo(anonymousId);
            assertThat(body(browser.get(SESSION), 200).path("userId").asString()).isEqualTo("initiator-1");
            assertError(browser.get("/api/v1/operator/incidents"), 403, "FORBIDDEN");
            assertError(browser.send("POST", TASKS, INPUTS, beforeLogin, UUID.randomUUID()), 403, "CSRF_INVALID");
            String afterLogin = browser.csrf();
            assertError(browser.send("DELETE", SESSION, null, "invalid", null), 403, "CSRF_INVALID");
            assertThat(browser.send("DELETE", SESSION, null, afterLogin, null).statusCode()).isEqualTo(204);
            assertError(browser.get(SESSION), 401, "AUTH_REQUIRED");
            assertError(browser.send("POST", TASKS, INPUTS, null, UUID.randomUUID()), 401, "AUTH_REQUIRED");
            assertError(browser.send("DELETE", SESSION, null, null, null), 401, "AUTH_REQUIRED");

            assertThat(body(browser.login("operator", "secreate-test", browser.csrf()), 200)
                    .path("role").asString()).isEqualTo("OPERATOR");
            assertError(browser.get(TASKS), 403, "FORBIDDEN");
            assertError(browser.get(REPORT), 403, "FORBIDDEN");
        }
    }

    @Test
    void createsOnceInParallelAndValidatesNormalizedReplays() throws Exception {
        try (var first = signedIn("initiator-1"); var second = signedIn("initiator-2")) {
            UUID key = UUID.randomUUID();
            String csrf = first.csrf();
            var request = first.request("POST", TASKS, INPUTS, csrf, key);
            var call1 = first.client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
            var call2 = first.client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
            var response1 = call1.get();
            var response2 = call2.get();
            assertThat(new int[]{response1.statusCode(), response2.statusCode()}).containsExactlyInAnyOrder(200, 201);
            var created = response1.statusCode() == 201 ? response1 : response2;
            var repeated = response1.statusCode() == 200 ? response1 : response2;
            JsonNode task = body(created, 201);
            long taskId = task.path("taskId").asLong();
            assertThat(body(repeated, 200)).isEqualTo(task);
            assertThat(task.path("inputs").path("batchCode").asString()).isEqualTo("LOT-42");
            assertThat(task.path("status").asString()).isEqualTo("AWAITING_SEND");
            assertThat(task.path("result").isNull()).isTrue();
            assertThat(created.headers().firstValue("Location")).contains(TASKS + "/" + taskId);
            assertThat(body(first.get(TASKS + "/" + taskId), 200)).isEqualTo(task);
            assertThat(count("tasks")).isEqualTo(1);
            assertThat(count("task_work WHERE next_attempt_at IS NOT NULL")).isEqualTo(1);
            assertThat(count("operation_history WHERE type = 'TASK_CREATED' AND actor_id = 'initiator-1'"))
                    .isEqualTo(1);

            JsonNode normalizedReplay = body(first.send("POST", TASKS,
                    INPUTS.replace("  lot-42  ", "LOT-42"), csrf, key), 200);
            assertThat(normalizedReplay).isEqualTo(task);
            JsonNode conflict = assertError(first.send("POST", TASKS, INPUTS.replace("96", "97"), csrf, key),
                    409, "IDEMPOTENCY_CONFLICT");
            assertThat(conflict.path("taskId").asLong()).isEqualTo(taskId);

            var invalid = assertError(first.send("POST", TASKS,
                    INPUTS.replace("96", "96.5").replace("100", "\"100\""), csrf, null),
                    400, "VALIDATION_FAILED");
            assertThat(invalid.path("fieldErrors").size()).isEqualTo(3);
            assertError(first.send("POST", TASKS, "{", csrf, key), 400, "INVALID_REQUEST");
            assertThat(count("tasks")).isEqualTo(1);

            long independent = body(first.send("POST", TASKS, INPUTS, csrf, UUID.randomUUID()), 201)
                    .path("taskId").asLong();
            long otherOwner = body(second.send("POST", TASKS, INPUTS, second.csrf(), key), 201)
                    .path("taskId").asLong();
            assertThat(new long[]{taskId, independent, otherOwner}).doesNotHaveDuplicates();
            assertThat(assertError(second.get(TASKS + "/" + taskId), 404, "TASK_NOT_FOUND"))
                    .isEqualTo(assertError(second.get(TASKS + "/999999"), 404, "TASK_NOT_FOUND"));
            assertThat(body(second.get(TASKS), 200).path("items").size()).isEqualTo(1);
            assertThat(body(first.get(TASKS), 200).path("items").size()).isEqualTo(2);
        }
    }

    @Test
    void rollsBackTaskAndScheduleWhenHistoryFails() throws Exception {
        jdbc.sql("""
                CREATE FUNCTION fail_history() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    RAISE EXCEPTION 'Test serialization failure' USING ERRCODE = '40001';
                END;
                $$
                """).update();
        jdbc.sql("""
                CREATE TRIGGER fail_history BEFORE INSERT ON operation_history
                FOR EACH ROW EXECUTE FUNCTION fail_history()
                """).update();

        try (var browser = signedIn("initiator-1")) {
            UUID key = UUID.randomUUID();
            String csrf = browser.csrf();
            try {
                assertError(browser.send("POST", TASKS, INPUTS, csrf, key), 503, "SERVICE_UNAVAILABLE");
                assertThat(count("tasks")).isZero();
                assertThat(count("task_work")).isZero();
                assertThat(count("operation_history")).isZero();
            } finally {
                jdbc.sql("DROP TRIGGER fail_history ON operation_history").update();
                jdbc.sql("DROP FUNCTION fail_history()").update();
            }
            assertThat(browser.send("POST", TASKS, INPUTS, csrf, key).statusCode()).isEqualTo(201);
        }
    }

    @Test
    void paginatesRegistryAndReportsOnlyConfirmedResultsOfCurrentOwner() throws Exception {
        long pending = fixture("initiator-1", "PENDING", null, 0);
        long inProgress = fixture("initiator-1", "ACCEPTED", null, 0);
        long matched = fixture("initiator-1", "COMPLETED", "MATCHED", 0);
        long shortage = fixture("initiator-1", "COMPLETED", "SHORTAGE", 4);
        long surplus = fixture("initiator-1", "COMPLETED", "SURPLUS", 3);
        long other = fixture("initiator-2", "COMPLETED", "MATCHED", 0);

        try (var first = signedIn("initiator-1"); var second = signedIn("initiator-2")) {
            assertThat(body(first.get(TASKS + "?status=AWAITING_SEND"), 200).path("items").get(0)
                    .path("taskId").asLong()).isEqualTo(pending);
            assertThat(body(first.get(TASKS + "?status=IN_PROGRESS"), 200).path("items").get(0)
                    .path("taskId").asLong()).isEqualTo(inProgress);

            String filter = "?status=COMPLETED&limit=2";
            JsonNode registry = body(first.get(TASKS + filter), 200);
            assertIds(registry, surplus, shortage);
            String cursor = registry.path("nextCursor").asString();
            assertIds(body(first.get(TASKS + filter + "&cursor=" + cursor), 200), matched);
            assertError(first.get(TASKS + "?status=IN_PROGRESS&cursor=" + cursor), 400, "INVALID_REQUEST");
            assertError(second.get(TASKS + filter + "&cursor=" + cursor), 400, "INVALID_REQUEST");
            assertError(first.get(REPORT + "?cursor=" + cursor), 400, "INVALID_REQUEST");
            assertError(first.get(TASKS + "?cursor=bad"), 400, "INVALID_REQUEST");
            assertError(first.get(TASKS + "?limit=0"), 400, "INVALID_REQUEST");
            assertError(first.get(TASKS + "?status=UNKNOWN"), 400, "INVALID_REQUEST");

            JsonNode report = body(first.get(REPORT + "?limit=2"), 200);
            assertIds(report, surplus, shortage);
            assertThat(report.path("items").get(0).path("result").path("kind").asString()).isEqualTo("SURPLUS");
            assertThat(report.path("items").get(1).path("result").path("kind").asString()).isEqualTo("SHORTAGE");
            JsonNode finalPage = body(first.get(REPORT + "?limit=2&cursor=" + report.path("nextCursor").asString()), 200);
            assertIds(finalPage, matched);
            assertThat(finalPage.path("nextCursor").isNull()).isTrue();
            assertThat(finalPage.path("items").get(0).path("result").path("kind").asString()).isEqualTo("MATCHED");
            assertIds(body(second.get(REPORT), 200), other);
        }
    }

    @Test
    void documentsPublicContracts() throws Exception {
        try (var browser = browser()) {
            var redirect = browser.get("/swagger-ui.html");
            assertThat(redirect.statusCode()).isEqualTo(302);
            String location = redirect.headers().firstValue("Location").orElseThrow();
            assertThat(browser.get(URI.create(location).getPath()).statusCode()).isEqualTo(200);

            JsonNode spec = body(browser.get("/v3/api-docs"), 200);
            JsonNode paths = spec.path("paths");
            assertThat(paths.propertyNames()).containsExactlyInAnyOrder(
                    "/api/v1/csrf", SESSION, TASKS, TASKS + "/{taskId}", REPORT, EVENTS,
                    OPERATOR + "/tasks", INCIDENTS, INCIDENTS + "/{incidentId}", INCIDENTS + "/{incidentId}/close",
                    OPERATIONS + "/{operationId}", OPERATIONS + "/{operationId}/retry",
                    OPERATIONS + "/{operationId}/reconcile");
            var retry = paths.path(OPERATIONS + "/{operationId}/retry").path("post");
            assertThat(retry.path("responses").propertyNames()).contains("202", "400", "401", "403", "404", "409", "503");
            assertThat(retry.path("security").get(0).has("session")).isTrue();
            assertThat(retry.path("parameters").valueStream().map(node -> node.path("name").asString()))
                    .contains("operationId", "X-CSRF-Token");
            assertThat(paths.path("/api/v1/csrf").propertyNames()).containsExactly("get");
            assertThat(paths.path(SESSION).propertyNames()).containsExactlyInAnyOrder("get", "post", "delete");
            assertThat(paths.path(TASKS).propertyNames()).containsExactlyInAnyOrder("get", "post");
            assertThat(paths.path(TASKS + "/{taskId}").propertyNames()).containsExactly("get");
            assertThat(paths.path(REPORT).propertyNames()).containsExactly("get");
            JsonNode events = paths.path(EVENTS).path("post");
            assertThat(events.path("responses").propertyNames()).contains("204", "400", "401", "404", "409", "503");
            assertThat(events.path("security").get(0).has("integrationBearer")).isTrue();
            assertThat(spec.at("/components/securitySchemes/integrationBearer/scheme").asString()).isEqualTo("bearer");
            JsonNode create = paths.path(TASKS).path("post");
            assertThat(create.path("responses").propertyNames()).contains("200", "201", "400", "401", "403", "409", "503");
            assertThat(create.path("responses").path("201").path("headers").has("Location")).isTrue();
            assertThat(create.path("security").get(0).has("session")).isTrue();
            assertThat(create.path("parameters").valueStream().map(node -> node.path("name").asString()))
                    .contains("Idempotency-Key", "X-CSRF-Token");
            assertThat(spec.at("/components/securitySchemes/session/in").asString()).isEqualTo("cookie");
            var submission = spec.at("/components/schemas/TaskSubmission/properties");
            assertThat(submission.at("/expectedQuantity/type").asString()).isEqualTo("integer");
            assertThat(submission.at("/actualQuantity/type").asString()).isEqualTo("integer");
            var card = spec.at("/components/schemas/TaskCard/properties");
            assertThat(card.at("/result/anyOf/0/$ref").asString()).isEqualTo("#/components/schemas/Result");
            assertThat(card.at("/failure/anyOf/0/$ref").asString()).isEqualTo("#/components/schemas/Failure");
            assertThat(card.at("/result/anyOf/1/type").asString()).isEqualTo("null");
            assertThat(card.at("/failure/anyOf/1/type").asString()).isEqualTo("null");
        }
    }

    @Test
    void savesEarlyResultOnceAndKeepsItAfterAConflictingMessage() throws Exception {
        try (var browser = signedIn("initiator-1"); var operator = signedIn("operator")) {
            long task = createForExchange(browser, "WH-01");
            UUID operation = operationId(task);
            String snapshot = completed(operation);

            var first = browser.client.sendAsync(notification(snapshot, EVENTS_TOKEN), HttpResponse.BodyHandlers.ofString());
            var second = browser.client.sendAsync(notification(snapshot, EVENTS_TOKEN), HttpResponse.BodyHandlers.ofString());
            assertThat(first.get().statusCode()).isEqualTo(204);
            assertThat(second.get().statusCode()).isEqualTo(204);

            EMULATOR_REPLY.set(new EmulatorReply(200, accepted(operation)));
            var reconciliation = body(operator.send("POST", OPERATIONS + "/" + operation + "/reconcile",
                    null, operator.csrf(), null), 200);
            assertThat(reconciliation.path("outcome").asString()).isEqualTo("STALE");

            assertThat(count("external_states WHERE state_version = 1")).isZero();
            assertThat(count("task_work WHERE next_attempt_at IS NOT NULL OR auto_reconcile_at IS NOT NULL")).isZero();
            assertThat(count("operation_history WHERE type = 'STATE_DUPLICATE'")).isEqualTo(1);
            assertThat(count("operation_history WHERE type = 'STATE_STALE'")).isEqualTo(1);

            String conflict = snapshot.replace("09:00:02Z", "09:00:03Z");
            assertError(browser.notify(conflict, EVENTS_TOKEN), 409, "STATE_CONFLICT");
            assertThat(count("message_diagnostics WHERE jsonb_exists(details, 'confirmed') AND jsonb_exists(details, 'external')"))
                    .isEqualTo(1);
            jdbc.sql("""
                    UPDATE incidents SET status = 'CLOSED', closed_at = now(), closed_by_type = 'USER',
                        closed_by_id = 'operator', closure_reason = 'Проверено'
                    WHERE kind = 'DISCREPANCY'
                    """).update();
            assertError(browser.notify(conflict, EVENTS_TOKEN), 409, "STATE_CONFLICT");
            assertThat(count("incidents WHERE status = 'OPEN'")).isZero();
            assertThat(count("message_diagnostics")).isEqualTo(1);
            assertThat(count("operation_history WHERE type = 'DIAGNOSTIC_DUPLICATE'")).isEqualTo(1);

            var card = body(browser.get(TASKS + "/" + task), 200);
            assertThat(card.path("status").asString()).isEqualTo("COMPLETED");
            assertThat(card.at("/result/executedAt").asString()).isEqualTo("2026-12-05T09:00:02Z");
            assertThat(card.at("/result/differenceQuantity").asInt()).isEqualTo(4);
            var report = body(browser.get(REPORT), 200);
            assertThat(report.path("items").size()).isEqualTo(1);
            assertThat(report.at("/items/0/taskId").asLong()).isEqualTo(task);
        }
    }

    @Test
    void treatsPreviouslyConfirmedAcceptanceAsStaleAfterCompletion() throws Exception {
        try (var initiator = signedIn("initiator-1"); var operator = signedIn("operator")) {
            long task = createForExchange(initiator, "WH-01");
            UUID operation = operationId(task);
            String path = OPERATIONS + "/" + operation + "/reconcile";
            String csrf = operator.csrf();
            EMULATOR_REPLY.set(new EmulatorReply(200, accepted(operation)));
            assertThat(body(operator.send("POST", path, null, csrf, null), 200).path("outcome").asString())
                    .isEqualTo("APPLIED");
            assertThat(initiator.notify(completed(operation), EVENTS_TOKEN).statusCode()).isEqualTo(204);

            var stale = body(operator.send("POST", path, null, csrf, null), 200);
            assertThat(stale.path("outcome").asString()).isEqualTo("STALE");
            assertThat(count("operation_history WHERE type = 'STATE_STALE' AND state_version = 1")).isEqualTo(1);

            EMULATOR_REPLY.set(new EmulatorReply(200, accepted(operation).replace("09:00:00Z", "09:00:01Z")));
            assertThat(body(operator.send("POST", path, null, csrf, null), 200).path("outcome").asString())
                    .isEqualTo("MISMATCH");
            assertThat(count("message_diagnostics WHERE reason_code = 'STATE_VERSION_CONFLICT'")).isEqualTo(1);
            assertThat(body(initiator.get(TASKS + "/" + task), 200).path("status").asString()).isEqualTo("COMPLETED");
            assertThat(body(initiator.get(REPORT), 200).at("/items/0/taskId").asLong()).isEqualTo(task);
        }
    }

    @Test
    void recordsTrustedMessageDefectsAndExternalRejection() throws Exception {
        try (var browser = signedIn("initiator-1")) {
            assertError(browser.notify("{", "wrong-token"), 401, "INVALID_SERVICE_TOKEN");
            assertThat(count("message_diagnostics")).isZero();

            assertError(browser.notify("{", EVENTS_TOKEN), 400, "INVALID_MESSAGE");
            assertError(browser.notify("{", EVENTS_TOKEN), 400, "INVALID_MESSAGE");
            assertError(browser.notify(completed(UUID.randomUUID()), EVENTS_TOKEN), 404, "OPERATION_NOT_FOUND");
            assertThat(count("message_diagnostics")).isEqualTo(2);
            assertThat(count("incidents WHERE task_id IS NULL AND kind = 'INVALID_MESSAGE'")).isEqualTo(2);

            long task = createForExchange(browser, "WH-99");
            String rejected = """
                    {"contractVersion":1,"operationId":"%s","stateVersion":2,"state":"REJECTED",
                     "occurredAt":"2026-12-05T09:00:02Z",
                     "inputs":{"warehouseCode":"WH-99","batchCode":"LOT-42","expectedQuantity":100,"actualQuantity":96},
                     "failure":{"code":"UNKNOWN_WAREHOUSE","message":"Неизвестный склад."}}
                    """.formatted(operationId(task));
            assertThat(browser.notify(rejected, EVENTS_TOKEN).statusCode()).isEqualTo(204);
            var card = body(browser.get(TASKS + "/" + task), 200);
            assertThat(card.path("status").asString()).isEqualTo("NOT_COMPLETED");
            assertThat(card.at("/failure/code").asString()).isEqualTo("UNKNOWN_WAREHOUSE");
            assertThat(count("incidents WHERE kind = 'EXTERNAL_FAILURE'")).isEqualTo(1);
            assertThat(count("task_work WHERE next_attempt_at IS NOT NULL")).isZero();
            assertThat(body(browser.get(REPORT), 200).path("items").size()).isZero();
        }
    }

    @Test
    void rollsBackAnUncommittedResultAndAllowsTheNotificationToBeRetried() throws Exception {
        try (var browser = signedIn("initiator-1")) {
            long task = createForExchange(browser, "WH-01");
            String snapshot = completed(operationId(task));
            jdbc.sql("ALTER TABLE task_results ADD CONSTRAINT reject_shortage CHECK (kind <> 'SHORTAGE')").update();
            try {
                assertError(browser.notify(snapshot, EVENTS_TOKEN), 503, "SERVICE_UNAVAILABLE");
                assertThat(count("external_states")).isZero();
                assertThat(count("task_results")).isZero();
                assertThat(count("task_work WHERE next_attempt_at IS NOT NULL")).isEqualTo(1);
            } finally {
                jdbc.sql("ALTER TABLE task_results DROP CONSTRAINT reject_shortage").update();
            }
            assertThat(browser.notify(snapshot, EVENTS_TOKEN).statusCode()).isEqualTo(204);
            assertThat(count("task_results")).isEqualTo(1);
        }
    }

    @Test
    void operatorRegistryIncludesBothOwnersAndCompletedTasksWithoutIncidents() throws Exception {
        String registry = OPERATOR + "/tasks";
        try (var operator = signedIn("operator"); var first = signedIn("initiator-1");
             var second = signedIn("initiator-2"); var anonymous = browser()) {
            long completedTask = createForExchange(first, "WH-01");
            long awaitingTask = createForExchange(second, "WH-01");
            UUID operation = operationId(completedTask);
            assertThat(first.notify(completed(operation), EVENTS_TOKEN).statusCode()).isEqualTo(204);

            assertError(anonymous.get(registry), 401, "AUTH_REQUIRED");
            assertError(first.get(registry), 403, "FORBIDDEN");
            assertError(second.get(OPERATIONS + "/" + operation), 403, "FORBIDDEN");
            assertError(operator.get(TASKS), 403, "FORBIDDEN");
            assertIds(body(first.get(TASKS), 200), completedTask);

            JsonNode page = body(operator.get(registry + "?limit=1"), 200);
            assertIds(page, awaitingTask);
            String cursor = page.path("nextCursor").asString();
            assertThat(cursor).isNotBlank();
            assertIds(body(operator.get(registry + "?limit=1&cursor=" + cursor), 200), completedTask);
            assertError(operator.get(registry + "?status=COMPLETED&cursor=" + cursor), 400, "INVALID_REQUEST");
            assertError(first.get(TASKS + "?cursor=" + cursor), 400, "INVALID_REQUEST");

            JsonNode filtered = body(operator.get(registry + "?status=COMPLETED"), 200);
            assertIds(filtered, completedTask);
            assertThat(filtered.at("/items/0/operationId").asString()).isEqualTo(operation.toString());
            assertThat(filtered.at("/items/0/result/kind").asString()).isEqualTo("SHORTAGE");
            assertIds(body(operator.get(registry + "?taskId=" + completedTask), 200), completedTask);
            assertIds(body(operator.get(registry + "?operationId=" + operation), 200), completedTask);
            assertError(operator.get(registry + "?taskId=" + completedTask + "&operationId=" + operation),
                    400, "INVALID_REQUEST");
            assertThat(body(operator.get(OPERATIONS + "/" + operation), 200).path("incidents").isEmpty()).isTrue();
        }
    }

    @Test
    void operatorFiltersIncidentsAndKeepsFirstClosureWhenResultArrives() throws Exception {
        try (var operator = signedIn("operator"); var initiator = signedIn("initiator-1"); var anonymous = browser()) {
            long task = createForExchange(initiator, "WH-01");
            UUID operation = operationId(task);
            UUID delivery = jdbc.sql("""
                    INSERT INTO incidents (incident_id, task_id, problem_key, kind, source, reason_code, message)
                    VALUES (gen_random_uuid(), ?, 'DELIVERY:fixture', 'DELIVERY', 'DELIVERY_RESPONSE', 'HTTP_TIMEOUT', 'Сбой')
                    RETURNING incident_id
                    """).param(task).query(UUID.class).single();
            assertError(anonymous.get(INCIDENTS), 401, "AUTH_REQUIRED");
            assertError(initiator.get(INCIDENTS), 403, "FORBIDDEN");
            assertError(operator.send("POST", INCIDENTS + "/" + delivery + "/close", "{}", null, null), 403, "CSRF_INVALID");
            assertError(operator.get(INCIDENTS + "?status=INVALID"), 400, "INVALID_REQUEST");
            assertError(operator.get(INCIDENTS + "?query=WH-01"), 400, "INVALID_REQUEST");
            assertError(initiator.notify("{ broken", EVENTS_TOKEN), 400, "INVALID_MESSAGE");

            var first = body(operator.get(INCIDENTS + "?limit=1"), 200);
            String cursor = first.path("nextCursor").asString();
            assertThat(cursor).isNotBlank();
            assertThat(body(operator.get(INCIDENTS + "?limit=1&cursor=" + cursor), 200).at("/items/0/incidentId").asString())
                    .isEqualTo(delivery.toString());
            assertError(operator.get(INCIDENTS + "?status=CLOSED&cursor=" + cursor), 400, "INVALID_REQUEST");
            for (String query : new String[]{Long.toString(task), operation.toString()}) {
                assertThat(body(operator.get(INCIDENTS + "?query=" + query), 200).at("/items/0/incidentId").asString())
                        .isEqualTo(delivery.toString());
            }
            String orphan = first.at("/items/0/incidentId").asString();
            var orphanDetail = body(operator.get(INCIDENTS + "/" + orphan), 200);
            assertThat(orphanDetail.path("incidentId").asString()).isEqualTo(orphan);
            assertThat(orphanDetail.path("taskId").isNull()).isTrue();
            assertThat(orphanDetail.at("/diagnostics/0/reasonCode").asString()).isEqualTo("INVALID_STATE");

            String path = INCIDENTS + "/" + delivery + "/close";
            String csrf = operator.csrf();
            assertError(operator.send("POST", path, "{\"reason\":\"  \"}", csrf, null), 400, "INVALID_REQUEST");
            var closing = operator.client.sendAsync(operator.request("POST", path,
                    "{\"reason\":\"  Проверено вручную.  \"}", csrf, null), HttpResponse.BodyHandlers.ofString());
            var notification = initiator.client.sendAsync(notification(completed(operation), EVENTS_TOKEN),
                    HttpResponse.BodyHandlers.ofString());
            var closure = body(closing.get(5, TimeUnit.SECONDS), 200).path("closure");
            assertThat(notification.get(5, TimeUnit.SECONDS).statusCode()).isEqualTo(204);
            assertThat(closure.path("reason").asString())
                    .isIn("Проверено вручную.", "Получено достоверное внешнее состояние.");
            assertThat(body(operator.send("POST", path, "{\"reason\":\"Другая причина.\"}", csrf, null), 200).path("closure"))
                    .isEqualTo(closure);
            assertThat(body(operator.get(INCIDENTS + "?status=CLOSED&query=" + operation), 200).path("items").size()).isEqualTo(1);
            assertThat(body(initiator.get(REPORT), 200).path("items").size()).isEqualTo(1);
            var card = body(operator.get(OPERATIONS + "/" + operation), 200);
            assertThat(card.at("/confirmedState/state").asString()).isEqualTo("COMPLETED");
            assertThat(card.path("history").valueStream().map(row -> row.path("type").asString()))
                    .contains("INCIDENT_CLOSED", "STATE_APPLIED");
        }
    }

    @Test
    void acceptsOneConcurrentManualRetryAndStartsANewSeries() throws Exception {
        try (var operator = signedIn("operator"); var initiator = signedIn("initiator-1")) {
            long task = createForExchange(initiator, "WH-01");
            UUID operation = operationId(task);
            String path = OPERATIONS + "/" + operation;
            String csrf = operator.csrf();
            long initialRevision = body(operator.get(path), 200).path("revision").asLong();
            assertError(operator.send("POST", path + "/retry", "{\"expectedRevision\":" + initialRevision + "}", csrf, null),
                    409, "RETRY_UNAVAILABLE");
            jdbc.sql("""
                    UPDATE task_work SET next_attempt_at = NULL, attempts_started = 6, series_stopped_at = now()
                    WHERE task_id = ?
                    """).param(task).update();
            var request = operator.request("POST", path + "/retry", "{\"expectedRevision\":" + initialRevision + "}", csrf, null);
            var first = operator.client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
            var second = operator.client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
            var one = first.get(5, TimeUnit.SECONDS);
            var two = second.get(5, TimeUnit.SECONDS);
            assertThat(new int[]{one.statusCode(), two.statusCode()}).containsExactlyInAnyOrder(202, 409);
            var conflict = assertError(one.statusCode() == 409 ? one : two, 409, "REVISION_CONFLICT");
            assertThat(conflict.at("/operation/revision").asLong()).isEqualTo(initialRevision + 1);
            assertThat(count("task_work WHERE series_no = 2 AND attempts_started = 0 AND next_attempt_at IS NOT NULL"))
                    .isEqualTo(1);
            assertThat(count("operation_history WHERE type = 'RETRY_SCHEDULED' AND actor_id = 'operator'")).isEqualTo(1);
        }
    }

    @Test
    void reconcilesSavedResultsAndClassifiesLateOrMissingOperations() throws Exception {
        try (var operator = signedIn("operator"); var initiator = signedIn("initiator-1")) {
            UUID lost = operationId(createForExchange(initiator, "WH-01"));
            UUID racing = operationId(createForExchange(initiator, "WH-01"));
            String csrf = operator.csrf();
            EMULATOR_REPLY.set(new EmulatorReply(200, completed(lost)));
            var found = body(operator.send("POST", OPERATIONS + "/" + lost + "/reconcile", null, csrf, null), 200);
            assertThat(found.path("outcome").asString()).isEqualTo("APPLIED");
            assertThat(found.path("before").isNull()).isTrue();
            assertThat(found.at("/after/state").asString()).isEqualTo("COMPLETED");
            assertThat(body(operator.get(OPERATIONS + "/" + lost), 200).path("lastReconciliation")).isEqualTo(found);

            String missing = "{\"code\":\"OPERATION_NOT_FOUND\",\"message\":\"missing\",\"operationId\":\"" + racing + "\"}";
            var started = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            String url = OPERATIONS + "/" + racing;
            EMULATOR_REPLY.set(new EmulatorReply(404, missing, started, release));
            var response = operator.client.sendAsync(operator.request("POST", url + "/reconcile", null, csrf, null),
                    HttpResponse.BodyHandlers.ofString());
            try {
                assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(initiator.notify(completed(racing), EVENTS_TOKEN).statusCode()).isEqualTo(204);
            } finally {
                release.countDown();
            }
            var stale = body(response.get(5, TimeUnit.SECONDS), 200);
            assertThat(stale.path("outcome").asString()).isEqualTo("STALE");
            assertThat(stale.at("/external/kind").asString()).isEqualTo("NOT_FOUND");
            assertThat(stale.at("/after/state").asString()).isEqualTo("COMPLETED");

            EMULATOR_REPLY.set(new EmulatorReply(404, missing));
            var mismatch = body(operator.send("POST", url + "/reconcile", null, csrf, null), 200);
            assertThat(mismatch.path("outcome").asString()).isEqualTo("MISMATCH");
            assertThat(body(operator.get(url), 200).path("deliveryBlocked").asBoolean()).isTrue();
            String incident = body(operator.get(INCIDENTS + "?query=" + racing), 200).at("/items/0/incidentId").asString();
            var detail = body(operator.get(INCIDENTS + "/" + incident), 200);
            assertThat(detail.at("/diagnostics/0/details/external/kind").asString()).isEqualTo("NOT_FOUND");
            assertThat(detail.at("/diagnostics/0/details/confirmed/state").asString()).isEqualTo("COMPLETED");
            body(operator.send("POST", INCIDENTS + "/" + incident + "/close", "{\"reason\":\"Согласовано.\"}", csrf, null), 200);
            EMULATOR_REPLY.set(new EmulatorReply(404, missing.replace("missing", "no operation")));
            body(operator.send("POST", url + "/reconcile", null, csrf, null), 200);
            assertThat(body(operator.get(INCIDENTS + "?query=" + racing), 200).path("items").size()).isZero();
            assertThat(body(operator.get(url), 200).path("deliveryBlocked").asBoolean()).isTrue();
            EMULATOR_REPLY.set(new EmulatorReply(503, "{}"));
            var unavailable = body(operator.send("POST", url + "/reconcile", null, csrf, null), 200);
            assertThat(unavailable.path("outcome").asString()).isEqualTo("UNAVAILABLE");
            assertThat(unavailable.path("after")).isEqualTo(mismatch.path("before"));
            assertThat(body(initiator.get(REPORT), 200).path("items").size()).isEqualTo(2);

            jdbc.sql("""
                    CREATE FUNCTION fail_reconciliation() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        RAISE EXCEPTION 'Test write failure' USING ERRCODE = '23514';
                    END
                    $$
                    """).update();
            try {
                jdbc.sql("""
                        CREATE TRIGGER fail_reconciliation BEFORE UPDATE ON reconciliations
                        FOR EACH ROW EXECUTE FUNCTION fail_reconciliation()
                        """).update();
                assertError(operator.send("POST", url + "/reconcile", null, csrf, null), 503, "SERVICE_UNAVAILABLE");
                assertThat(body(operator.get(url), 200).path("lastReconciliation")).isEqualTo(unavailable);
            } finally {
                jdbc.sql("DROP FUNCTION fail_reconciliation() CASCADE").update();
            }
        }
    }

    private long createForExchange(Browser browser, String warehouse) throws Exception {
        return body(browser.send("POST", TASKS, INPUTS.replace("WH-99", warehouse), browser.csrf(),
                UUID.randomUUID()), 201).path("taskId").asLong();
    }

    private UUID operationId(long task) {
        return jdbc.sql("SELECT operation_id FROM tasks WHERE task_id = ?").param(task).query(UUID.class).single();
    }

    private static String accepted(UUID operationId) {
        return """
                {"contractVersion":1,"operationId":"%s","stateVersion":1,"state":"ACCEPTED",
                 "occurredAt":"2026-12-05T09:00:00Z",
                 "inputs":{"warehouseCode":"WH-01","batchCode":"LOT-42","expectedQuantity":100,"actualQuantity":96}}
                """.formatted(operationId);
    }

    private static String completed(UUID operationId) {
        return """
                {"contractVersion":1,"operationId":"%s","stateVersion":2,"state":"COMPLETED",
                 "occurredAt":"2026-12-05T09:00:02Z",
                 "inputs":{"warehouseCode":"WH-01","batchCode":"LOT-42","expectedQuantity":100,"actualQuantity":96},
                 "result":{"kind":"SHORTAGE","differenceQuantity":4}}
                """.formatted(operationId);
    }

    private HttpRequest notification(String content, String token) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + EVENTS))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.ofString(content)).build();
    }

    private long fixture(String owner, String state, String kind, int difference) {
        long taskId = jdbc.sql("""
                INSERT INTO tasks (owner_id, idempotency_key, operation_id, warehouse_code, batch_code,
                                   expected_quantity, actual_quantity, confirmed_state, confirmed_state_version, created_at)
                VALUES (:owner, gen_random_uuid(), gen_random_uuid(), 'WH-01', 'LOT-42', 100, :actual, :state,
                        CASE :state WHEN 'PENDING' THEN NULL WHEN 'ACCEPTED' THEN 1 ELSE 2 END,
                        '2026-12-05 13:00:00+00')
                RETURNING task_id
                """)
                .param("owner", owner)
                .param("state", state)
                .param("actual", "SURPLUS".equals(kind) ? 100 + difference : 100 - difference)
                .query(Long.class).single();
        if (kind != null) {
            jdbc.sql("""
                    INSERT INTO task_results (task_id, kind, difference_quantity, executed_at)
                    VALUES (:id, :kind, :difference, '2026-12-05 13:02:00+00')
                    """)
                    .param("id", taskId).param("kind", kind).param("difference", difference).update();
        }
        return taskId;
    }

    private int count(String tableAndFilter) {
        return jdbc.sql("SELECT count(*) FROM " + tableAndFilter).query(Integer.class).single();
    }

    private void assertIds(JsonNode page, long... ids) {
        assertThat(page.path("items").valueStream().map(row -> row.path("taskId").asLong()))
                .containsExactly(java.util.Arrays.stream(ids).boxed().toArray(Long[]::new));
    }

    private JsonNode assertError(HttpResponse<String> response, int status, String code) {
        JsonNode error = body(response, status);
        assertThat(error.path("code").asString()).isEqualTo(code);
        return error;
    }

    private JsonNode body(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).as("HTTP response: %s", response.body()).isEqualTo(status);
        return json.readTree(response.body());
    }

    private Browser browser() {
        return new Browser();
    }

    private Browser signedIn(String username) throws Exception {
        Browser browser = browser();
        body(browser.login(username, "secreate-test", browser.csrf()), 200);
        return browser;
    }

    private final class Browser implements AutoCloseable {
        private final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        private final HttpClient client = HttpClient.newBuilder().cookieHandler(cookies).build();
        String csrf() throws Exception {
            return body(get("/api/v1/csrf"), 200).path("csrfToken").asString();
        }

        String sessionId() {
            return cookies.getCookieStore().getCookies().stream()
                    .filter(cookie -> cookie.getName().equals("JSESSIONID")).findFirst().orElseThrow().getValue();
        }

        HttpResponse<String> login(String username, String password, String csrf) throws Exception {
            return send("POST", SESSION, """
                    {"username":"%s","password":"%s"}
                    """.formatted(username, password), csrf, null);
        }

        HttpResponse<String> get(String path) throws Exception {
            return send("GET", path, null, null, null);
        }

        HttpResponse<String> notify(String content, String token) throws Exception {
            return client.send(notification(content, token), HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<String> send(String method, String path, String content, String csrf, UUID key) throws Exception {
            return client.send(request(method, path, content, csrf, key), HttpResponse.BodyHandlers.ofString());
        }

        HttpRequest request(String method, String path, String content, String csrf, UUID key) {
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
            if (csrf != null) {
                request.header("X-CSRF-Token", csrf);
            }
            if (key != null) {
                request.header("Idempotency-Key", key.toString());
            }
            if (content == null) {
                return request.method(method, HttpRequest.BodyPublishers.noBody()).build();
            }
            return request.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(content)).build();
        }

        @Override
        public void close() {
            client.close();
        }
    }
}
