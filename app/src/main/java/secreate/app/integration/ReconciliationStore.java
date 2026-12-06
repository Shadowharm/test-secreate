package secreate.app.integration;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.json.JsonMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

@Repository
class ReconciliationStore {
    private final JdbcClient jdbc;
    private final JsonMapper json;

    ReconciliationStore(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    enum Outcome { MATCH, APPLIED, NOT_FOUND, STALE, MISMATCH, UNAVAILABLE, INVALID_RESPONSE }
    enum Kind { STATE, NOT_FOUND, UNAVAILABLE, INVALID_RESPONSE }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Observation(Kind kind, ExternalState snapshot, String code) {}

    record Reconciliation(UUID operationId, Instant startedAt, Instant checkedAt, Outcome outcome,
                          @Schema(nullable = true) ExternalState before, @Schema(nullable = true) ExternalState after,
                          Observation external, String message) {}

    record Run(long id, long taskId, UUID operationId, String actorId, Instant startedAt, ExternalState before) {}

    ExchangeStore.Task dueTask() {
        return jdbc.sql("""
                SELECT t.* FROM task_work w JOIN tasks t USING (task_id)
                WHERE w.auto_reconcile_at <= now() AND t.confirmed_state = 'ACCEPTED'
                ORDER BY w.auto_reconcile_at, t.task_id LIMIT 1 FOR UPDATE OF t SKIP LOCKED
                """).query(ExchangeStore::task).optional().orElse(null);
    }

    boolean claimAuto(long taskId) {
        return jdbc.sql("""
                UPDATE task_work SET auto_reconcile_at = NULL, auto_reconcile_started_at = now()
                WHERE task_id = ? AND auto_reconcile_at <= now() AND auto_reconcile_started_at IS NULL
                """).param(taskId).update() == 1;
    }

    Run start(ExchangeStore.Task task, String actorId, ExternalState before, Duration lease) {
        return jdbc.sql("""
                INSERT INTO reconciliations (task_id, trigger_type, actor_id, recover_after, before_state)
                VALUES (?, ?, ?, now() + ? * interval '1 millisecond', CAST(? AS jsonb))
                RETURNING reconciliation_id, started_at
                """).params(task.id(), actorId == null ? "AUTO" : "MANUAL", actorId, lease.toMillis(), snapshotJson(before))
                .query((row, index) -> new Run(row.getLong("reconciliation_id"), task.id(), task.operationId(),
                        actorId, ExchangeStore.time(row, "started_at"), before)).single();
    }

    Run expired() {
        return jdbc.sql("""
                SELECT r.*, t.operation_id FROM reconciliations r JOIN tasks t USING (task_id)
                WHERE r.checked_at IS NULL AND r.recover_after <= now()
                ORDER BY r.recover_after, r.reconciliation_id LIMIT 1 FOR UPDATE OF t SKIP LOCKED
                """).query((row, index) -> new Run(row.getLong("reconciliation_id"), row.getLong("task_id"),
                        row.getObject("operation_id", UUID.class), row.getString("actor_id"),
                        ExchangeStore.time(row, "started_at"), snapshot(row, "before_state"))).optional().orElse(null);
    }

    Reconciliation completed(Run run) {
        return jdbc.sql("SELECT * FROM reconciliations WHERE reconciliation_id = ? AND checked_at IS NOT NULL")
                .param(run.id()).query((row, index) -> result(row, run.operationId())).optional().orElse(null);
    }

    boolean resultTimeoutClosedSince(Run run) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT FROM incidents WHERE task_id = ? AND kind = 'RESULT_TIMEOUT'
                    AND closed_by_type = 'USER' AND closed_at >= ?)
                """).params(run.taskId(), run.startedAt().atOffset(ZoneOffset.UTC)).query(Boolean.class).single();
    }

    Reconciliation finish(Run run, Outcome outcome, ExternalState after, Observation external, String message) {
        return jdbc.sql("""
                UPDATE reconciliations SET checked_at = now(), outcome = ?, after_state = CAST(? AS jsonb),
                    external = CAST(? AS jsonb), message = ? WHERE reconciliation_id = ? AND checked_at IS NULL
                RETURNING *
                """).params(outcome.name(), snapshotJson(after), json.writeValueAsString(external), message, run.id())
                .query((row, index) -> result(row, run.operationId())).single();
    }

    Reconciliation latest(ExchangeStore.Task task) {
        return jdbc.sql("""
                SELECT * FROM reconciliations WHERE task_id = ? AND checked_at IS NOT NULL
                ORDER BY checked_at DESC, reconciliation_id DESC LIMIT 1
                """).param(task.id()).query((row, index) -> result(row, task.operationId())).optional().orElse(null);
    }

    private Reconciliation result(ResultSet row, UUID operationId) throws SQLException {
        var external = json.readTree(row.getString("external"));
        return new Reconciliation(operationId, ExchangeStore.time(row, "started_at"),
                ExchangeStore.time(row, "checked_at"), Outcome.valueOf(row.getString("outcome")),
                snapshot(row, "before_state"), snapshot(row, "after_state"),
                new Observation(Kind.valueOf(external.path("kind").asString()),
                        external.has("snapshot") ? ExternalState.read(external.path("snapshot")) : null,
                        external.has("code") ? external.path("code").asString() : null), row.getString("message"));
    }

    private ExternalState snapshot(ResultSet row, String column) throws SQLException {
        String value = row.getString(column);
        return value == null ? null : ExternalState.read(json.readTree(value));
    }

    private String snapshotJson(ExternalState state) {
        return state == null ? null : json.writeValueAsString(state);
    }
}
