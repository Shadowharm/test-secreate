package secreate.app.integration;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import secreate.app.api.ApiException;
import secreate.app.integration.ExchangeStore.Delivery;
import secreate.app.integration.ExchangeStore.Task;
import secreate.app.integration.ReconciliationStore.Kind;
import secreate.app.integration.ReconciliationStore.Observation;
import secreate.app.integration.ReconciliationStore.Outcome;
import secreate.app.integration.ReconciliationStore.Reconciliation;
import secreate.app.integration.ReconciliationStore.Run;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.DateTimeException;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

@Service
class ExchangeService {
    private static final String RESPONSE = "DELIVERY_RESPONSE";
    private static final String NOTIFICATION = "NOTIFICATION";
    private static final String RECONCILIATION = "RECONCILIATION";
    private static final String CONFIRMED_OPERATION_MISSING = "CONFIRMED_OPERATION_MISSING";
    private static final List<Duration> RETRY_DELAYS = List.of(Duration.ofSeconds(10), Duration.ofSeconds(30),
            Duration.ofMinutes(2), Duration.ofMinutes(5), Duration.ofMinutes(15));

    private final ExchangeStore store;
    private final ReconciliationStore reconciliations;
    private final JsonMapper json;

    ExchangeService(ExchangeStore store, ReconciliationStore reconciliations, JsonMapper json) {
        this.store = store;
        this.reconciliations = reconciliations;
        this.json = json;
    }

    enum Processing {
        APPLIED, DUPLICATE, STALE, INVALID_MESSAGE, OPERATION_NOT_FOUND, STATE_CONFLICT;

        boolean confirmed() {
            return this == APPLIED || this == DUPLICATE || this == STALE;
        }
    }

    enum Failure { TEMPORARY_FAILURE, UNKNOWN }

    private record Incoming(JsonNode body, UUID operationId, Integer version, byte[] raw) {}

    @Transactional
    Delivery claim(Duration lease) {
        Delivery delivery = store.claim(lease);
        if (delivery != null) {
            long taskId = delivery.task().id();
            store.touch(taskId);
            store.history(taskId, "DELIVERY_STARTED", RESPONSE, "Начата отправка задания.",
                    delivery.attemptId(), null, null, null, null);
        }
        return delivery;
    }

    @Transactional
    void finishFailure(Delivery delivery, Failure outcome, String reason) {
        Task task = activeTask(delivery);
        if (task != null) {
            recordFailure(task, delivery.attemptId(), outcome, reason);
        }
    }

    @Transactional
    void recoverDelivery() {
        Delivery delivery = store.expiredDelivery();
        if (delivery != null && store.expired(delivery.attemptId())) {
            recordFailure(store.lockTask(delivery.task().id()), delivery.attemptId(), Failure.UNKNOWN, "DELIVERY_LEASE_EXPIRED");
        }
    }

    @Transactional
    void finishResponse(Delivery delivery, int status, byte[] raw) {
        Task task = activeTask(delivery);
        if (task == null) {
            return;
        }
        UUID attemptId = delivery.attemptId();
        if (status >= 500 && status <= 599) {
            recordFailure(task, attemptId, Failure.TEMPORARY_FAILURE, "HTTP_" + status);
            return;
        }

        Incoming incoming = read(raw);
        Processing processing;
        String reason = null;
        if (status == 200) {
            processing = process(task, RESPONSE, attemptId, incoming);
        } else {
            boolean payloadConflict = status == 409
                    && "OPERATION_PAYLOAD_CONFLICT".equals(incoming.body().path("code").asString())
                    && task.operationId().equals(incoming.operationId());
            processing = payloadConflict ? Processing.STATE_CONFLICT : Processing.INVALID_MESSAGE;
            reason = payloadConflict ? "OPERATION_PAYLOAD_CONFLICT" : "UNEXPECTED_HTTP_STATUS";
            diagnostic(task, RESPONSE, attemptId, incoming, processing, reason, payloadConflict, null, status);
        }

        if (!processing.confirmed()) {
            store.stopDelivery(task.id(), false);
        }
        finish(task.id(), attemptId, processing.confirmed() ? "CONFIRMED" : "PERMANENT_ERROR",
                processing.confirmed() ? null : reason == null ? processing.name() : reason);
    }

    @Transactional
    Processing notification(byte[] body) {
        Incoming incoming = read(body);
        Task task = incoming.operationId() == null ? null : store.lockTask(incoming.operationId());
        return process(task, NOTIFICATION, null, incoming);
    }

    @Transactional
    Run startManualReconciliation(UUID operationId, String actorId, Duration lease) {
        Task task = store.lockTask(operationId);
        if (task == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, "OPERATION_NOT_FOUND", "Операция не найдена.");
        }
        return startReconciliation(task, actorId, lease);
    }

    @Transactional
    Run startAutoReconciliation(Duration lease) {
        Task task = reconciliations.dueTask();
        return task != null && reconciliations.claimAuto(task.id()) ? startReconciliation(task, null, lease) : null;
    }

    private Run startReconciliation(Task task, String actorId, Duration lease) {
        Run run = reconciliations.start(task, actorId, snapshot(task), lease);
        if (actorId == null) {
            store.touch(task.id());
        }
        store.history(task.id(), "RECONCILIATION_STARTED", RECONCILIATION, "Начата сверка операции.",
                null, null, null, run.id(), task.version(), null, actorId);
        return run;
    }

    @Transactional
    void recoverReconciliation() {
        Run run = reconciliations.expired();
        if (run != null && reconciliations.completed(run) == null) {
            unavailable(run, store.lockTask(run.taskId()), "RECONCILIATION_LEASE_EXPIRED");
        }
    }

    @Transactional
    Reconciliation finishReconciliation(Run run, EmulatorClient.Reply reply) {
        Task task = store.lockTask(run.taskId());
        Reconciliation completed = reconciliations.completed(run);
        if (completed != null) {
            return completed;
        }
        if (reply.failure() != null || reply.status() / 100 == 5) {
            return unavailable(run, task, reply.failure() != null ? reply.failure().name() : "HTTP_" + reply.status());
        }

        Incoming incoming = read(reply.body());
        if (reply.status() == 200) {
            Processing processing = process(task, RECONCILIATION, null, incoming);
            if (processing == Processing.INVALID_MESSAGE) {
                return saveReconciliation(run, task, Outcome.INVALID_RESPONSE,
                        new Observation(Kind.INVALID_RESPONSE, null, "INVALID_STATE"), "Сервис вернул некорректное состояние.");
            }
            ExternalState state = state(incoming.body());
            Observation external = new Observation(Kind.STATE, state, null);
            return switch (processing) {
                case APPLIED -> saveReconciliation(run, store.lockTask(task.id()), Outcome.APPLIED, external,
                        "Новое внешнее состояние сохранено.");
                case STATE_CONFLICT -> saveReconciliation(run, task, Outcome.MISMATCH, external,
                        "Внешнее состояние противоречит сохранённым данным.");
                case STALE -> saveReconciliation(run, task, Outcome.STALE, external,
                        "Получено устаревшее внешнее состояние.");
                case DUPLICATE -> saveReconciliation(run, task, Outcome.MATCH, external, "Состояния совпадают.");
                default -> throw new IllegalStateException("Unexpected reconciliation result: " + processing);
            };
        }

        if (reply.status() == 404 && task.operationId().equals(incoming.operationId())
                && "OPERATION_NOT_FOUND".equals(incoming.body().path("code").asString())
                && incoming.body().path("message").isString() && !incoming.body().path("message").asString().isBlank()) {
            Observation external = new Observation(Kind.NOT_FOUND, null, "OPERATION_NOT_FOUND");
            if (run.before() != null) {
                diagnostic(task, RECONCILIATION, null, incoming, Processing.STATE_CONFLICT,
                        CONFIRMED_OPERATION_MISSING, true, null, 404);
                return saveReconciliation(run, task, Outcome.MISMATCH, external,
                        "Ранее подтверждённая операция отсутствует во внешнем сервисе.");
            }
            return task.version() == null
                    ? saveReconciliation(run, task, Outcome.NOT_FOUND, external, "Операция отсутствует во внешнем сервисе.")
                    : saveReconciliation(run, task, Outcome.STALE, external, "Во время сверки получено внешнее подтверждение.");
        }

        diagnostic(task, RECONCILIATION, null, incoming, Processing.INVALID_MESSAGE,
                "UNEXPECTED_HTTP_STATUS", false, null, reply.status());
        return saveReconciliation(run, task, Outcome.INVALID_RESPONSE,
                new Observation(Kind.INVALID_RESPONSE, null, "HTTP_" + reply.status()), "Ответ не соответствует контракту сверки.");
    }

    private Reconciliation unavailable(Run run, Task task, String code) {
        return saveReconciliation(run, task, Outcome.UNAVAILABLE, new Observation(Kind.UNAVAILABLE, null, code),
                "Сверка с внешним сервисом не удалась.");
    }

    private Reconciliation saveReconciliation(Run run, Task task, Outcome outcome, Observation external, String message) {
        Reconciliation result = reconciliations.finish(run, outcome, snapshot(task), external, message);
        UUID incidentId = null;
        if (run.actorId() == null && "ACCEPTED".equals(task.state())
                && (outcome == Outcome.MATCH || outcome == Outcome.UNAVAILABLE)
                && !reconciliations.resultTimeoutClosedSince(run)) {
            String reason = outcome == Outcome.MATCH ? "RESULT_TIMEOUT" : external.code();
            String incidentMessage = "Результат принятого задания пока не подтверждён.";
            incidentId = store.openIncident(task.id(), "RESULT_TIMEOUT:" + task.id(), "RESULT_TIMEOUT",
                    RECONCILIATION, reason, incidentMessage);
            store.touch(task.id());
            store.history(task.id(), "INCIDENT_OPENED", RECONCILIATION, incidentMessage,
                    null, incidentId, null, run.id(), task.version(), reason, null);
        }
        store.history(task.id(), "RECONCILIATION_FINISHED", RECONCILIATION, message,
                null, incidentId, null, run.id(), task.version(), outcome.name(), run.actorId());
        return result;
    }

    private ExternalState snapshot(Task task) {
        return task.version() == null ? null : store.snapshot(task.id(), task.version());
    }

    private Task activeTask(Delivery delivery) {
        Task task = store.lockTask(delivery.task().id());
        return task != null && store.active(delivery.attemptId()) ? task : null;
    }

    private void recordFailure(Task task, UUID attemptId, Failure outcome, String reason) {
        UUID incidentId = null;
        var work = store.work(task.id());
        if (task.version() == null && !work.stopped() && !work.blocked()) {
            incidentId = store.openDeliveryIncident(task.id(), RESPONSE, reason,
                    "Приём задания внешним сервисом не подтверждён.", attemptId);
            int attempt = work.attemptsStarted();
            if (attempt <= RETRY_DELAYS.size()) {
                store.scheduleNext(task.id(), RETRY_DELAYS.get(attempt - 1));
            } else {
                store.stopDelivery(task.id(), false);
            }
        }
        store.finish(attemptId, outcome.name(), reason);
        store.touch(task.id());
        store.history(task.id(), "DELIVERY_FINISHED", RESPONSE, "Попытка доставки завершена.",
                attemptId, incidentId, null, null, reason);
    }

    private void finish(long taskId, UUID attemptId, String outcome, String reason) {
        store.finish(attemptId, outcome, reason);
        store.touch(taskId);
        store.history(taskId, "DELIVERY_FINISHED", RESPONSE, "Попытка доставки завершена.",
                attemptId, null, null, null, reason);
    }

    private Processing process(Task task, String source, UUID attemptId, Incoming incoming) {
        ExternalState state = state(incoming.body());
        if (state == null || (NOTIFICATION.equals(source) && state.state() == ExternalState.State.ACCEPTED)) {
            return diagnostic(task, source, attemptId, incoming, Processing.INVALID_MESSAGE, "INVALID_STATE",
                    false, null, null);
        }
        if (task == null) {
            return diagnostic(null, source, attemptId, incoming, Processing.OPERATION_NOT_FOUND, "OPERATION_NOT_FOUND",
                    false, state, null);
        }
        if (!task.operationId().equals(state.operationId())) {
            return diagnostic(task, source, attemptId, incoming, Processing.STATE_CONFLICT, "OPERATION_ID_MISMATCH",
                    true, state, null);
        }
        if (!task.inputs().equals(state.inputs())) {
            return diagnostic(task, source, attemptId, incoming, Processing.STATE_CONFLICT, "INPUTS_MISMATCH",
                    true, state, null);
        }
        if (state.result() != null && !state.result().equals(task.inputs().expectedResult())) {
            return diagnostic(task, source, attemptId, incoming, Processing.STATE_CONFLICT, "RESULT_MISMATCH",
                    false, state, null);
        }

        ExternalState known = task.version() == null ? null : store.snapshot(task.id(), state.stateVersion());
        if (known != null && !known.equals(state)) {
            return diagnostic(task, source, attemptId, incoming, Processing.STATE_CONFLICT, "STATE_VERSION_CONFLICT",
                    false, state, null);
        }
        if (task.version() != null) {
            if (known != null && state.stateVersion() == task.version()) {
                return note(task, source, attemptId, state, Processing.DUPLICATE, "Получен дубликат внешнего состояния.");
            }
            if (task.state().equals("REJECTED") || state.state() == ExternalState.State.REJECTED
                    || task.version() == state.stateVersion()) {
                return diagnostic(task, source, attemptId, incoming, Processing.STATE_CONFLICT, "STATE_TRANSITION_CONFLICT",
                        false, state, null);
            }
            if (state.stateVersion() < task.version()) {
                return note(task, source, attemptId, state, Processing.STALE, "Получено устаревшее внешнее состояние.");
            }
        }

        store.confirm(task, state, source);
        store.closeIncidents(task.id(), state.stateVersion() == 2, source, attemptId, state.stateVersion());
        if (state.failure() != null) {
            UUID incident = store.openIncident(task.id(), "EXTERNAL_FAILURE:" + task.id(), "EXTERNAL_FAILURE",
                    source, state.failure().code(), state.failure().message());
            store.history(task.id(), "INCIDENT_OPENED", source, state.failure().message(), attemptId, incident, null,
                    state.stateVersion(), state.failure().code());
        }
        return note(task, source, attemptId, state, Processing.APPLIED, "Внешнее состояние сохранено.");
    }

    private Processing note(Task task, String source, UUID attemptId, ExternalState state,
                            Processing processing, String message) {
        store.history(task.id(), "STATE_" + processing.name(), source, message, attemptId, null, null,
                state.stateVersion(), null);
        return processing;
    }

    private Processing diagnostic(Task task, String source, UUID attemptId, Incoming incoming, Processing processing,
                                  String reason, boolean block, ExternalState observed, Integer status) {
        Long taskId = task == null ? null : task.id();
        boolean missing = CONFIRMED_OPERATION_MISSING.equals(reason);
        byte[] evidence = missing ? incoming.operationId().toString().getBytes(StandardCharsets.UTF_8)
                : observed == null ? incoming.raw() : json.writeValueAsBytes(observed);
        String digest = fingerprint(evidence);
        String subject = taskId != null ? taskId.toString()
                : incoming.operationId() != null ? incoming.operationId().toString() : digest;
        String key = source + ":" + reason + ":" + subject + ":" + incoming.version() + ":" + status + ":" + digest;
        var saved = store.findDiagnostic(key);
        String message = switch (processing) {
            case STATE_CONFLICT -> "Внешние данные противоречат сохранённым данным операции.";
            case OPERATION_NOT_FOUND -> "Внешнее сообщение относится к неизвестной операции.";
            default -> "Внешнее сообщение не соответствует контракту.";
        };
        boolean repeated = saved != null;
        if (!repeated) {
            String kind = processing == Processing.STATE_CONFLICT ? "DISCREPANCY" : "INVALID_MESSAGE";
            UUID incidentId = store.openIncident(taskId, kind + ":" + subject + ":" + reason,
                    kind, source, reason, message);
            var details = json.createObjectNode().put("fingerprint", digest);
            if (status != null) {
                details.put("httpStatus", status);
            }
            if (observed != null) {
                details.set("external", json.valueToTree(observed));
            } else if (missing) {
                details.putObject("external").put("kind", "NOT_FOUND").put("code", "OPERATION_NOT_FOUND")
                        .put("operationId", incoming.operationId().toString());
            }
            if (task != null) {
                details.put("expectedOperationId", task.operationId().toString());
                details.set("expectedInputs", json.valueToTree(task.inputs()));
                if (task.version() != null) {
                    if (observed != null) {
                        var known = store.snapshot(task.id(), observed.stateVersion());
                        if (known != null) {
                            details.set("knownVersion", json.valueToTree(known));
                        }
                    }
                    details.set("confirmed", json.valueToTree(store.snapshot(task.id(), task.version())));
                }
                if (block) {
                    store.stopDelivery(task.id(), true);
                }
                store.touch(task.id());
            }
            saved = store.saveDiagnostic(key, incidentId, source, reason, incoming.operationId(),
                    incoming.version(), json.writeValueAsString(details));
        }
        if (taskId != null) {
            store.history(taskId, repeated ? "DIAGNOSTIC_DUPLICATE" : processing.name(), source, message,
                    attemptId, saved.incidentId(), saved.id(), incoming.version(), reason);
        }
        return processing;
    }

    private Incoming read(byte[] raw) {
        JsonNode node;
        try {
            node = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(raw);
        } catch (JacksonException ex) {
            node = json.nullNode();
        }
        if (node == null) {
            node = json.nullNode();
        }
        JsonNode version = node.path("stateVersion");
        return new Incoming(node, ExternalState.operationId(node.path("operationId")),
                version.isIntegralNumber() && version.canConvertToInt() ? version.asInt() : null, raw);
    }

    private static ExternalState state(JsonNode node) {
        try {
            return ExternalState.read(node);
        } catch (IllegalArgumentException | DateTimeException ex) {
            return null;
        }
    }

    private static String fingerprint(byte[] raw) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
