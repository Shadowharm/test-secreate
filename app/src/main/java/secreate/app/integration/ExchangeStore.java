package secreate.app.integration;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.json.JsonMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

@Repository
class ExchangeStore {
    private final JdbcClient jdbc;
    private final JsonMapper json;

    ExchangeStore(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    record Task(long id, UUID operationId, ExternalState.Inputs inputs, String state, Integer version, long revision) {}
    record Delivery(Task task, UUID attemptId) {}
    record Work(Instant nextAttemptAt, boolean stopped, boolean blocked, int series, int attemptsStarted, boolean active) {
        String retryUnavailableReason(Task task) {
            if (blocked) {
                return "Повтор заблокирован. Сверьте операцию с внешним сервисом.";
            }
            if (!task.state().equals("PENDING")) {
                return "Внешнее состояние уже подтверждено. Доступна сверка.";
            }
            if (active) {
                return "Попытка отправки уже выполняется.";
            }
            if (attemptsStarted == 0 && series == 1) {
                return "Первая попытка отправки ещё не завершена.";
            }
            return null;
        }
    }
    record Diagnostic(UUID incidentId, long id) {}

    Delivery claim(Duration lease) {
        Task task = jdbc.sql("""
                SELECT t.*
                FROM task_work w JOIN tasks t USING (task_id)
                WHERE w.next_attempt_at <= now() AND t.confirmed_state = 'PENDING'
                  AND NOT EXISTS (SELECT FROM delivery_attempts a WHERE a.task_id = t.task_id AND a.finished_at IS NULL)
                ORDER BY w.next_attempt_at, t.task_id
                LIMIT 1 FOR UPDATE OF t SKIP LOCKED
                """).query(ExchangeStore::task).optional().orElse(null);
        if (task == null) {
            return null;
        }

        UUID attemptId = UUID.randomUUID();
        int started = jdbc.sql("""
                WITH claimed AS (
                    UPDATE task_work w SET next_attempt_at = NULL, attempts_started = attempts_started + 1
                    WHERE w.task_id = :task AND w.next_attempt_at <= now()
                      AND NOT w.delivery_blocked AND w.series_stopped_at IS NULL AND w.attempts_started < 6
                      AND EXISTS (SELECT FROM tasks t WHERE t.task_id = w.task_id AND t.confirmed_state = 'PENDING')
                      AND NOT EXISTS (SELECT FROM delivery_attempts a WHERE a.task_id = w.task_id AND a.finished_at IS NULL)
                    RETURNING task_id, series_no, attempts_started
                )
                INSERT INTO delivery_attempts (attempt_id, task_id, series_no, attempt_no, recover_after)
                SELECT :attempt, task_id, series_no, attempts_started, now() + :lease * interval '1 millisecond'
                FROM claimed
                """).param("task", task.id()).param("attempt", attemptId).param("lease", lease.toMillis()).update();
        return started == 0 ? null : new Delivery(task, attemptId);
    }

    Task lockTask(long id) {
        return jdbc.sql("SELECT * FROM tasks WHERE task_id = ? FOR UPDATE")
                .param(id).query(ExchangeStore::task).optional().orElse(null);
    }

    Task lockTask(UUID operationId) {
        return jdbc.sql("SELECT * FROM tasks WHERE operation_id = ? FOR UPDATE")
                .param(operationId).query(ExchangeStore::task).optional().orElse(null);
    }

    Task findTask(UUID operationId) {
        return jdbc.sql("SELECT * FROM tasks WHERE operation_id = ?")
                .param(operationId).query(ExchangeStore::task).optional().orElse(null);
    }

    Delivery expiredDelivery() {
        return jdbc.sql("""
                SELECT t.*, a.attempt_id FROM delivery_attempts a JOIN tasks t USING (task_id)
                WHERE a.finished_at IS NULL AND a.recover_after <= now()
                ORDER BY a.recover_after, t.task_id LIMIT 1 FOR UPDATE OF t SKIP LOCKED
                """).query((row, index) -> new Delivery(task(row, index), row.getObject("attempt_id", UUID.class)))
                .optional().orElse(null);
    }

    boolean expired(UUID attemptId) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT FROM delivery_attempts WHERE attempt_id = ?
                    AND finished_at IS NULL AND recover_after <= now())
                """).param(attemptId).query(Boolean.class).single();
    }

    Work work(long taskId) {
        return jdbc.sql("""
                SELECT w.*, EXISTS (SELECT FROM delivery_attempts a WHERE a.task_id = w.task_id
                    AND a.finished_at IS NULL) AS active
                FROM task_work w WHERE w.task_id = ?
                """).param(taskId).query((row, index) -> new Work(time(row, "next_attempt_at"),
                    row.getObject("series_stopped_at") != null, row.getBoolean("delivery_blocked"),
                    row.getInt("series_no"), row.getInt("attempts_started"), row.getBoolean("active"))).single();
    }

    void scheduleNext(long taskId, Duration delay) {
        jdbc.sql("""
                UPDATE task_work SET next_attempt_at = now() + ? * interval '1 millisecond' WHERE task_id = ?
                """).params(delay.toMillis(), taskId).update();
    }

    Instant scheduleManual(long taskId) {
        return jdbc.sql("""
                UPDATE task_work SET next_attempt_at = now(), series_stopped_at = NULL,
                    series_no = series_no + CASE WHEN next_attempt_at IS NULL THEN 1 ELSE 0 END,
                    attempts_started = CASE WHEN next_attempt_at IS NULL THEN 0 ELSE attempts_started END
                WHERE task_id = ? RETURNING next_attempt_at
                """).param(taskId).query((row, index) -> time(row, "next_attempt_at")).single();
    }

    UUID openDeliveryIncident(long taskId, String source, String reason, String message, UUID attemptId) {
        String key = "DELIVERY:" + taskId;
        boolean alreadyOpen = jdbc.sql("SELECT EXISTS (SELECT FROM incidents WHERE problem_key = ? AND status = 'OPEN')")
                .param(key).query(Boolean.class).single();
        UUID id = openIncident(taskId, key, "DELIVERY", source, reason, message);
        if (!alreadyOpen) {
            history(taskId, "INCIDENT_OPENED", source, message, attemptId, id, null, null, reason);
        }
        return id;
    }

    boolean active(UUID attemptId) {
        return jdbc.sql("SELECT EXISTS (SELECT FROM delivery_attempts WHERE attempt_id = ? AND finished_at IS NULL)")
                .param(attemptId).query(Boolean.class).single();
    }

    void finish(UUID attemptId, String outcome, String reason) {
        jdbc.sql("""
                UPDATE delivery_attempts SET finished_at = now(), outcome = ?, reason_code = ?
                WHERE attempt_id = ? AND finished_at IS NULL
                """).params(outcome, reason, attemptId).update();
    }

    ExternalState snapshot(long taskId, int version) {
        return jdbc.sql("SELECT snapshot::text FROM external_states WHERE task_id = ? AND state_version = ?")
                .params(taskId, version)
                .query((row, index) -> ExternalState.read(json.readTree(row.getString(1))))
                .optional().orElse(null);
    }

    void confirm(Task task, ExternalState state, String source) {
        var occurredAt = state.occurredAt().atOffset(ZoneOffset.UTC);
        jdbc.sql("""
                INSERT INTO external_states (task_id, state_version, state, snapshot, source, occurred_at)
                VALUES (?, ?, ?, CAST(? AS jsonb), ?, ?)
                """).params(task.id(), state.stateVersion(), state.state().name(), json.writeValueAsString(state),
                    source, occurredAt).update();
        if (state.result() != null) {
            jdbc.sql("""
                    INSERT INTO task_results (task_id, kind, difference_quantity, executed_at) VALUES (?, ?, ?, ?)
                    """).params(task.id(), state.result().kind(), state.result().differenceQuantity(), occurredAt).update();
        }
        jdbc.sql("""
                UPDATE tasks SET confirmed_state = ?, confirmed_state_version = ?, updated_at = now(),
                    revision = revision + 1 WHERE task_id = ?
                """).params(state.state().name(), state.stateVersion(), task.id()).update();
        jdbc.sql("""
                UPDATE task_work SET next_attempt_at = NULL, series_stopped_at = COALESCE(series_stopped_at, now()),
                    auto_reconcile_at = CASE WHEN ? AND auto_reconcile_started_at IS NULL
                        THEN now() + interval '1 minute' END
                WHERE task_id = ?
                """).params(state.state() == ExternalState.State.ACCEPTED, task.id()).update();
    }

    void touch(long taskId) {
        jdbc.sql("UPDATE tasks SET updated_at = now(), revision = revision + 1 WHERE task_id = ?")
                .param(taskId).update();
    }

    void stopDelivery(long taskId, boolean block) {
        jdbc.sql("""
                UPDATE task_work SET next_attempt_at = NULL, series_stopped_at = COALESCE(series_stopped_at, now()),
                    delivery_blocked = delivery_blocked OR ?
                WHERE task_id = ?
                """).params(block, taskId).update();
    }

    UUID openIncident(Long taskId, String key, String kind, String source, String reason, String message) {
        return jdbc.sql("""
                INSERT INTO incidents (incident_id, task_id, problem_key, kind, source, reason_code, message)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (problem_key) WHERE status = 'OPEN' DO UPDATE SET
                    updated_at = now(), source = EXCLUDED.source, reason_code = EXCLUDED.reason_code,
                    message = EXCLUDED.message
                RETURNING incident_id
                """).params(UUID.randomUUID(), taskId, key, kind, source, reason, message).query(UUID.class).single();
    }

    void closeIncidents(long taskId, boolean terminal, String source, UUID attemptId, int version) {
        var closed = jdbc.sql("""
                UPDATE incidents SET status = 'CLOSED', updated_at = now(), closed_at = now(),
                    closed_by_type = 'SYSTEM', closure_reason = 'Получено достоверное внешнее состояние.'
                WHERE task_id = ? AND status = 'OPEN' AND (kind = 'DELIVERY' OR (? AND kind = 'RESULT_TIMEOUT'))
                RETURNING incident_id
                """).params(taskId, terminal).query(UUID.class).list();
        for (UUID id : closed) {
            history(taskId, "INCIDENT_CLOSED", source, "Инцидент закрыт после внешнего подтверждения.",
                    attemptId, id, null, version, null);
        }
    }

    Diagnostic findDiagnostic(String key) {
        // A defect without a task has no task row to lock. The transaction lock also covers closed incidents.
        jdbc.sql("SELECT 1 FROM pg_advisory_xact_lock(hashtextextended(?, 0))")
                .param(key).query(Integer.class).single();
        return jdbc.sql("SELECT incident_id, diagnostic_id FROM message_diagnostics WHERE defect_key = ?")
                .param(key).query((row, index) -> new Diagnostic(row.getObject(1, UUID.class), row.getLong(2)))
                .optional().orElse(null);
    }

    Diagnostic saveDiagnostic(String key, UUID incidentId, String source, String reason,
                              UUID operationId, Integer version, String details) {
        long id = jdbc.sql("""
                INSERT INTO message_diagnostics (defect_key, incident_id, source, reason_code, operation_id,
                    state_version, details) VALUES (?, ?, ?, ?, ?, ?, CAST(? AS jsonb))
                RETURNING diagnostic_id
                """).params(key, incidentId, source, reason, operationId, version, details).query(Long.class).single();
        return new Diagnostic(incidentId, id);
    }

    void history(long taskId, String type, String source, String message, UUID attemptId, UUID incidentId,
                 Long diagnosticId, Integer version, String reason) {
        history(taskId, type, source, message, attemptId, incidentId, diagnosticId, null, version, reason, null);
    }

    void history(long taskId, String type, String source, String message, UUID attemptId, UUID incidentId,
                 Long diagnosticId, Long reconciliationId, Integer version, String reason, String actorId) {
        jdbc.sql("""
                INSERT INTO operation_history (task_id, type, actor_type, actor_id, source, message, attempt_id,
                    incident_id, diagnostic_id, reconciliation_id, state_version, reason_code)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """).params(taskId, type, actorId == null ? "SYSTEM" : "USER", actorId, source, message, attemptId,
                    incidentId, diagnosticId, reconciliationId, version, reason).update();
    }

    static Task task(ResultSet row, int index) throws SQLException {
        var inputs = new ExternalState.Inputs(row.getString("warehouse_code"), row.getString("batch_code"),
                row.getInt("expected_quantity"), row.getInt("actual_quantity"));
        return new Task(row.getLong("task_id"), row.getObject("operation_id", UUID.class), inputs,
                row.getString("confirmed_state"), row.getObject("confirmed_state_version", Integer.class),
                row.getLong("revision"));
    }

    static Instant time(ResultSet row, String column) throws SQLException {
        var value = row.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }
}
