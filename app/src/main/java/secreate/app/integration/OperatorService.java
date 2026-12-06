package secreate.app.integration;

import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import secreate.app.api.ApiException;
import secreate.app.task.TaskPage;

import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import static secreate.app.integration.OperatorStore.*;

@Service
class OperatorService {
    private final ExchangeStore exchange;
    private final OperatorStore operator;
    private final ReconciliationStore reconciliations;

    OperatorService(ExchangeStore exchange, OperatorStore operator, ReconciliationStore reconciliations) {
        this.exchange = exchange;
        this.operator = operator;
        this.reconciliations = reconciliations;
    }

    record Actions(boolean canRetry, boolean canReconcile, @Schema(nullable = true) String retryUnavailableReason) {}

    record Operation(long taskId, UUID operationId, ExternalState.Inputs inputs,
                     @Schema(nullable = true) ExternalState confirmedState, long revision, boolean deliveryBlocked,
                     @Schema(nullable = true) Instant nextAttemptAt, List<Attempt> attempts,
                     List<Incident> incidents, List<History> history,
                     @Schema(nullable = true) ReconciliationStore.Reconciliation lastReconciliation, Actions actions) {}

    sealed interface RetryResult permits RetryScheduled, RetryConflict {}
    record RetryScheduled(UUID operationId, long revision, Instant scheduledAt) implements RetryResult {}
    record RetryConflict(String code, String message, Operation operation) implements RetryResult {}

    TaskPage<Incident> incidents(String status, String query, String rawCursor, int limit) {
        if (limit < 1 || limit > 100) {
            throw ApiException.invalidRequest("Размер страницы должен быть от 1 до 100.");
        }
        IncidentFilter filter = filter(status, query);
        Cursor cursor = decode(rawCursor, filter);
        List<Incident> rows = operator.incidents(filter, cursor, limit + 1);
        if (rows.size() <= limit) {
            return new TaskPage<>(rows, null);
        }
        List<Incident> page = rows.subList(0, limit);
        Incident last = page.getLast();
        return new TaskPage<>(page, encode(filter, new Cursor(last.openedAt(), last.incidentId())));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    IncidentDetail incident(UUID id) {
        return detail(requireIncident(id));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Operation operation(UUID id) {
        return operation(requireTask(exchange.findTask(id)));
    }

    @Transactional
    RetryResult retry(UUID id, long revision, String actor) {
        var task = requireTask(exchange.lockTask(id));
        if (revision != task.revision()) {
            return new RetryConflict("REVISION_CONFLICT", "Карточка операции изменилась.", operation(task));
        }
        String unavailable = exchange.work(task.id()).retryUnavailableReason(task);
        if (unavailable != null) {
            return new RetryConflict("RETRY_UNAVAILABLE", unavailable, operation(task));
        }

        Instant scheduledAt = exchange.scheduleManual(task.id());
        exchange.touch(task.id());
        exchange.history(task.id(), "RETRY_SCHEDULED", "OPERATOR", "Оператор поставил отправку в очередь.",
                null, null, null, null, null, null, actor);
        return new RetryScheduled(id, task.revision() + 1, scheduledAt);
    }

    @Transactional
    IncidentDetail close(UUID id, String reason, String actor) {
        Incident incident = requireIncident(id);
        Long taskId = incident.taskId();
        if (taskId != null) {
            exchange.lockTask(taskId);
        }

        if (operator.close(id, actor, reason) && taskId != null) {
            switch (incident.kind()) {
                case "DELIVERY" -> exchange.stopDelivery(taskId, false);
                case "RESULT_TIMEOUT" -> operator.cancelAutoReconciliation(taskId);
            }
            exchange.touch(taskId);
            exchange.history(taskId, "INCIDENT_CLOSED", "OPERATOR", reason, null, id, null,
                    null, null, null, actor);
        }
        return detail(requireIncident(id));
    }

    private IncidentDetail detail(Incident incident) {
        return new IncidentDetail(incident, operator.diagnostics(incident.incidentId()));
    }

    private Operation operation(ExchangeStore.Task task) {
        var work = exchange.work(task.id());
        String reason = work.retryUnavailableReason(task);
        ExternalState confirmed = task.version() == null ? null : exchange.snapshot(task.id(), task.version());
        return new Operation(task.id(), task.operationId(), task.inputs(), confirmed, task.revision(), work.blocked(),
                work.nextAttemptAt(), operator.attempts(task.id()), operator.incidents(task.id()), operator.history(task.id()),
                reconciliations.latest(task), new Actions(reason == null, true, reason));
    }

    private Incident requireIncident(UUID id) {
        Incident incident = operator.incident(id);
        if (incident == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, "INCIDENT_NOT_FOUND", "Инцидент не найден.");
        }
        return incident;
    }

    private static ExchangeStore.Task requireTask(ExchangeStore.Task task) {
        if (task == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, "OPERATION_NOT_FOUND", "Операция не найдена.");
        }
        return task;
    }

    static UUID uuid(String value) {
        if (value.length() == 36) {
            try {
                UUID parsed = UUID.fromString(value);
                if (parsed.toString().equalsIgnoreCase(value)) {
                    return parsed;
                }
            } catch (IllegalArgumentException ignored) {
                // Invalid UUIDs use the same response as other invalid parameters.
            }
        }
        throw ApiException.invalidRequest("Укажите UUID целиком.");
    }

    private static IncidentFilter filter(String value, String query) {
        Status status;
        try {
            status = value == null ? Status.OPEN : Status.valueOf(value);
        } catch (IllegalArgumentException exception) {
            throw ApiException.invalidRequest("Укажите статус OPEN или CLOSED.");
        }
        if (query == null) {
            return new IncidentFilter(status, null, null);
        }
        if (query.matches("[0-9]{1,19}")) {
            try {
                long taskId = Long.parseLong(query);
                if (taskId > 0) {
                    return new IncidentFilter(status, taskId, null);
                }
            } catch (NumberFormatException ignored) {
                // Outside the range of task IDs.
            }
            throw ApiException.invalidRequest("Укажите положительный номер задания.");
        }
        return new IncidentFilter(status, null, uuid(query));
    }

    private static String encode(IncidentFilter filter, Cursor cursor) {
        String value = String.join("\n", filter.status().name(), Objects.toString(filter.taskId(), ""),
                Objects.toString(filter.operationId(), ""), cursor.at().toString(), cursor.id().toString());
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private static Cursor decode(String raw, IncidentFilter filter) {
        if (raw == null) {
            return null;
        }
        if (!raw.isEmpty() && raw.length() <= 512) {
            try {
                String[] parts = new String(Base64.getUrlDecoder().decode(raw), StandardCharsets.UTF_8).split("\n", -1);
                if (parts.length == 5) {
                    var cursor = new Cursor(Instant.parse(parts[3]), UUID.fromString(parts[4]));
                    int year = cursor.at().atOffset(ZoneOffset.UTC).getYear();
                    if (year >= 1 && year <= 9999 && encode(filter, cursor).equals(raw)) {
                        return cursor;
                    }
                }
            } catch (DateTimeException | IllegalArgumentException ignored) {
                // Malformed cursors are reported with the same error as mismatched filters.
            }
        }
        throw ApiException.invalidRequest("Курсор не подходит для текущей выборки.");
    }
}
