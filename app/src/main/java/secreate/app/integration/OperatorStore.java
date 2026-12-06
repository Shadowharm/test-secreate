package secreate.app.integration;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static secreate.app.integration.ExchangeStore.time;

@Repository
class OperatorStore {
    private static final String INCIDENTS = """
            SELECT i.*, t.operation_id FROM incidents i LEFT JOIN tasks t USING (task_id)
            """;

    private final JdbcClient jdbc;
    private final JsonMapper json;

    OperatorStore(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    enum Status { OPEN, CLOSED }

    record Closure(Instant closedAt, String actorType, @Schema(nullable = true) String actorId, String reason) {}

    record Incident(UUID incidentId, @Schema(nullable = true) Long taskId, @Schema(nullable = true) UUID operationId,
                    String kind, Status status, String reasonCode, String message, String source,
                    Instant openedAt, Instant updatedAt, @Schema(nullable = true) Closure closure) {}

    record Diagnostic(long diagnosticId, String source, String reasonCode, @Schema(nullable = true) UUID operationId,
                      @Schema(nullable = true) Integer stateVersion, Instant observedAt, JsonNode details) {}

    record IncidentDetail(@JsonUnwrapped Incident incident, List<Diagnostic> diagnostics) {}

    record Attempt(UUID attemptId, Instant startedAt, @Schema(nullable = true) Instant finishedAt,
                   @Schema(nullable = true) String outcome) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record History(long sequence, String type, Instant occurredAt, String actorType,
                   @JsonInclude(JsonInclude.Include.ALWAYS) @Schema(nullable = true) String actorId,
                   String source, String message,
                   UUID attemptId, UUID incidentId, Long diagnosticId, Long reconciliationId,
                   Integer stateVersion, String reasonCode) {}

    record IncidentFilter(Status status, Long taskId, UUID operationId) {}
    record Cursor(Instant at, UUID id) {}

    List<Incident> incidents(IncidentFilter filter, Cursor cursor, int limit) {
        String sql = INCIDENTS + "WHERE i.status = :status";
        if (filter.taskId() != null) {
            sql += " AND i.task_id = :task";
        } else if (filter.operationId() != null) {
            sql += " AND t.operation_id = :operation";
        }
        if (cursor != null) {
            sql += " AND (i.opened_at, i.incident_id) < (:at, :id)";
        }
        var query = jdbc.sql(sql + " ORDER BY i.opened_at DESC, i.incident_id DESC LIMIT :limit")
                .param("status", filter.status().name()).param("limit", limit);
        if (filter.taskId() != null) {
            query = query.param("task", filter.taskId());
        } else if (filter.operationId() != null) {
            query = query.param("operation", filter.operationId());
        }
        if (cursor != null) {
            query = query.param("at", cursor.at().atOffset(ZoneOffset.UTC)).param("id", cursor.id());
        }
        return query.query(OperatorStore::incident).list();
    }

    Incident incident(UUID id) {
        return jdbc.sql(INCIDENTS + "WHERE i.incident_id = ?").param(id)
                .query(OperatorStore::incident).optional().orElse(null);
    }

    List<Incident> incidents(long taskId) {
        return jdbc.sql(INCIDENTS + "WHERE i.task_id = ? ORDER BY i.opened_at DESC, i.incident_id DESC")
                .param(taskId).query(OperatorStore::incident).list();
    }

    List<Diagnostic> diagnostics(UUID id) {
        return jdbc.sql("""
                SELECT * FROM message_diagnostics WHERE incident_id = ? ORDER BY diagnostic_id
                """).param(id).query((row, index) -> new Diagnostic(row.getLong("diagnostic_id"),
                    row.getString("source"), row.getString("reason_code"), row.getObject("operation_id", UUID.class),
                    row.getObject("state_version", Integer.class), time(row, "observed_at"),
                    json.readTree(row.getString("details")))).list();
    }

    boolean close(UUID id, String actor, String reason) {
        return jdbc.sql("""
                UPDATE incidents SET status = 'CLOSED', updated_at = clock_timestamp(), closed_at = clock_timestamp(),
                    closed_by_type = 'USER', closed_by_id = ?, closure_reason = ?
                WHERE incident_id = ? AND status = 'OPEN'
                """).params(actor, reason, id).update() == 1;
    }

    void cancelAutoReconciliation(long taskId) {
        jdbc.sql("UPDATE task_work SET auto_reconcile_at = NULL WHERE task_id = ?").param(taskId).update();
    }

    List<Attempt> attempts(long taskId) {
        return jdbc.sql("""
                SELECT * FROM delivery_attempts WHERE task_id = ? ORDER BY series_no, attempt_no
                """).param(taskId).query((row, index) -> new Attempt(row.getObject("attempt_id", UUID.class),
                    time(row, "started_at"), time(row, "finished_at"), row.getString("outcome"))).list();
    }

    List<History> history(long taskId) {
        return jdbc.sql("""
                SELECT * FROM operation_history WHERE task_id = ? ORDER BY sequence
                """).param(taskId).query((row, index) -> new History(row.getLong("sequence"),
                    row.getString("type"), time(row, "occurred_at"), row.getString("actor_type"),
                    row.getString("actor_id"), row.getString("source"), row.getString("message"),
                    row.getObject("attempt_id", UUID.class),
                    row.getObject("incident_id", UUID.class), row.getObject("diagnostic_id", Long.class),
                    row.getObject("reconciliation_id", Long.class), row.getObject("state_version", Integer.class),
                    row.getString("reason_code"))).list();
    }

    private static Incident incident(ResultSet row, int index) throws SQLException {
        Instant closedAt = time(row, "closed_at");
        Closure closure = closedAt == null ? null : new Closure(closedAt, row.getString("closed_by_type"),
                row.getString("closed_by_id"), row.getString("closure_reason"));
        return new Incident(row.getObject("incident_id", UUID.class), row.getObject("task_id", Long.class),
                row.getObject("operation_id", UUID.class), row.getString("kind"), Status.valueOf(row.getString("status")),
                row.getString("reason_code"), row.getString("message"), row.getString("source"),
                time(row, "opened_at"), time(row, "updated_at"), closure);
    }
}
