package secreate.app.task;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import secreate.app.task.TaskCard.Failure;
import secreate.app.task.TaskCard.Inputs;
import secreate.app.task.TaskCard.OperatorRow;
import secreate.app.task.TaskCard.ReportRow;
import secreate.app.task.TaskCard.Result;
import secreate.app.task.TaskCard.ResultKind;
import secreate.app.task.TaskCard.Status;
import secreate.app.task.TaskPage.Cursor;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
class TaskRepository {
    private static final String STATUS_PROJECTION = """
            CASE
                WHEN t.confirmed_state = 'COMPLETED' AND r.task_id IS NOT NULL THEN 'COMPLETED'
                WHEN t.confirmed_state IN ('REJECTED', 'FAILED') THEN 'NOT_COMPLETED'
                WHEN EXISTS (
                    SELECT FROM incidents i WHERE i.task_id = t.task_id AND i.status = 'OPEN'
                ) THEN 'OPERATOR_ATTENTION'
                WHEN t.confirmed_state = 'ACCEPTED' THEN 'IN_PROGRESS'
                ELSE 'AWAITING_SEND'
            END AS status
            """;

    private static final String CARD_PROJECTION = """
            SELECT t.task_id, t.warehouse_code, t.batch_code, t.expected_quantity,
                   t.actual_quantity, t.created_at, t.updated_at,
                   r.kind, r.difference_quantity, r.executed_at,
                   es.snapshot -> 'failure' ->> 'code' AS failure_code,
                   es.snapshot -> 'failure' ->> 'message' AS failure_message,
                   EXISTS (
                       SELECT FROM incidents i WHERE i.task_id = t.task_id
                           AND i.status = 'OPEN' AND i.kind = 'DISCREPANCY'
                   ) AS reconciliation_required,
                   w.next_attempt_at IS NOT NULL OR w.auto_reconcile_at IS NOT NULL AS scheduled,
                   EXISTS (
                       SELECT FROM delivery_attempts d WHERE d.task_id = t.task_id AND d.finished_at IS NULL
                   ) OR EXISTS (
                       SELECT FROM reconciliations rc WHERE rc.task_id = t.task_id AND rc.checked_at IS NULL
                   ) AS active,
                   EXISTS (
                       SELECT FROM incidents i WHERE i.task_id = t.task_id AND i.status = 'CLOSED'
                   ) AS closed_incident,
            """ + STATUS_PROJECTION + """
            FROM tasks t
            LEFT JOIN task_results r ON r.task_id = t.task_id
            LEFT JOIN task_work w ON w.task_id = t.task_id
            LEFT JOIN external_states es ON es.task_id = t.task_id AND es.state_version = t.confirmed_state_version
            """;

    private final JdbcClient jdbc;

    TaskRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    Optional<Long> insert(String ownerId, UUID key, Inputs inputs) {
        return jdbc.sql("""
                INSERT INTO tasks (owner_id, idempotency_key, operation_id, warehouse_code, batch_code,
                                   expected_quantity, actual_quantity)
                VALUES (:owner, :key, :operation, :warehouse, :batch, :expected, :actual)
                ON CONFLICT (owner_id, idempotency_key) DO NOTHING
                RETURNING task_id
                """)
                .param("owner", ownerId)
                .param("key", key)
                .param("operation", UUID.randomUUID())
                .param("warehouse", inputs.warehouseCode())
                .param("batch", inputs.batchCode())
                .param("expected", inputs.expectedQuantity())
                .param("actual", inputs.actualQuantity())
                .query(Long.class).optional();
    }

    void scheduleFirstDelivery(long taskId) {
        jdbc.sql("INSERT INTO task_work (task_id, next_attempt_at) VALUES (:id, now())")
                .param("id", taskId).update();
    }

    void recordCreation(long taskId, String ownerId) {
        jdbc.sql("""
                INSERT INTO operation_history (task_id, type, actor_type, actor_id, message)
                VALUES (:id, 'TASK_CREATED', 'USER', :owner, 'Инициатор создал задание.')
                """)
                .param("id", taskId).param("owner", ownerId).update();
    }

    Optional<TaskCard> findByKey(String ownerId, UUID key) {
        return jdbc.sql(CARD_PROJECTION + "WHERE t.owner_id = :owner AND t.idempotency_key = :key")
                .param("owner", ownerId).param("key", key).query(TaskRepository::card).optional();
    }

    Optional<TaskCard> findById(String ownerId, long taskId) {
        return jdbc.sql(CARD_PROJECTION + "WHERE t.owner_id = :owner AND t.task_id = :id")
                .param("owner", ownerId).param("id", taskId).query(TaskRepository::card).optional();
    }

    List<TaskCard> registry(String ownerId, Status status, Cursor cursor, int limit) {
        String filter = status == null ? "" : " AND status = :status";
        String after = cursor == null ? "" : " AND (created_at, task_id) < (:time, :id)";
        var query = jdbc.sql("SELECT * FROM (" + CARD_PROJECTION + """
                WHERE t.owner_id = :owner) AS cards
                WHERE TRUE
                """ + filter + after + " ORDER BY created_at DESC, task_id DESC LIMIT :limit")
                .param("owner", ownerId)
                .param("limit", limit);
        if (status != null) {
            query.param("status", status.name());
        }
        return bindCursor(query, cursor).query(TaskRepository::card).list();
    }

    List<ReportRow> report(String ownerId, Cursor cursor, int limit) {
        String after = cursor == null ? "" : " AND (r.executed_at, t.task_id) < (:time, :id)";
        var query = jdbc.sql("""
                SELECT t.task_id, r.kind, r.difference_quantity, r.executed_at
                FROM task_results r
                JOIN tasks t ON t.task_id = r.task_id
                WHERE t.owner_id = :owner AND t.confirmed_state = 'COMPLETED'
                """ + after + " ORDER BY r.executed_at DESC, t.task_id DESC LIMIT :limit")
                .param("owner", ownerId)
                .param("limit", limit);
        return bindCursor(query, cursor)
                .query((row, number) -> new ReportRow(row.getLong("task_id"), result(row)))
                .list();
    }

    List<OperatorRow> operatorRegistry(Status status, Long taskId, UUID operationId, Cursor cursor, int limit) {
        String filter = status == null ? "" : " AND status = :status";
        String after = cursor == null ? "" : " AND (created_at, task_id) < (:time, :id)";
        String match = taskId != null ? " WHERE t.task_id = :taskId"
                : operationId != null ? " WHERE t.operation_id = :operationId" : "";
        var query = jdbc.sql("""
                SELECT * FROM (
                    SELECT t.task_id, t.operation_id, t.warehouse_code, t.batch_code,
                           t.created_at, t.updated_at, r.kind, r.difference_quantity, r.executed_at,
                """ + STATUS_PROJECTION + """
                    FROM tasks t
                    LEFT JOIN task_results r ON r.task_id = t.task_id
                """ + match + """
                ) AS registry
                WHERE TRUE
                """ + filter + after + " ORDER BY created_at DESC, task_id DESC LIMIT :limit")
                .param("limit", limit);
        if (status != null) {
            query.param("status", status.name());
        }
        if (taskId != null) {
            query.param("taskId", taskId);
        }
        if (operationId != null) {
            query.param("operationId", operationId);
        }
        return bindCursor(query, cursor).query((row, number) -> {
            Status rowStatus = Status.valueOf(row.getString("status"));
            return new OperatorRow(row.getLong("task_id"), row.getObject("operation_id", UUID.class),
                    row.getString("warehouse_code"), row.getString("batch_code"), rowStatus,
                    time(row, "created_at"), time(row, "updated_at"),
                    rowStatus == Status.COMPLETED ? result(row) : null);
        }).list();
    }

    private static JdbcClient.StatementSpec bindCursor(JdbcClient.StatementSpec query, Cursor cursor) {
        if (cursor != null) {
            query.param("time", cursor.time().atOffset(ZoneOffset.UTC)).param("id", cursor.taskId());
        }
        return query;
    }

    private static TaskCard card(ResultSet row, int number) throws SQLException {
        var inputs = new Inputs(row.getString("warehouse_code"), row.getString("batch_code"),
                row.getInt("expected_quantity"), row.getInt("actual_quantity"));
        Status status = Status.valueOf(row.getString("status"));
        String failureCode = row.getString("failure_code");
        Failure failure = failureCode == null ? null : new Failure(failureCode, row.getString("failure_message"));
        return new TaskCard(row.getLong("task_id"), inputs, status, statusNote(status, row, failure),
                time(row, "created_at"), time(row, "updated_at"),
                status == Status.COMPLETED ? result(row) : null, failure,
                status == Status.COMPLETED && row.getBoolean("reconciliation_required"));
    }

    private static String statusNote(Status status, ResultSet row, Failure failure) throws SQLException {
        boolean scheduled = row.getBoolean("scheduled");
        boolean active = row.getBoolean("active");
        if ((status == Status.AWAITING_SEND || status == Status.IN_PROGRESS)
                && row.getBoolean("closed_incident") && !scheduled && !active) {
            return "Результат не подтверждён, автоматические попытки приостановлены";
        }
        return switch (status) {
            case AWAITING_SEND -> "Задание сохранено. Дождитесь подтверждения приёма.";
            case IN_PROGRESS -> "Внешний сервис принял задание. Дождитесь результата.";
            case COMPLETED -> "Результат проверки получен.";
            case NOT_COMPLETED -> failure == null ? "Проверка завершилась ошибкой." : failure.message();
            case OPERATOR_ATTENTION -> {
                if (active) {
                    yield "Обмен с внешним сервисом продолжается.";
                }
                if (scheduled) {
                    yield "Следующее обращение к внешнему сервису запланировано.";
                }
                yield "Ожидается решение оператора.";
            }
        };
    }

    private static Result result(ResultSet row) throws SQLException {
        String kind = row.getString("kind");
        return kind == null ? null : new Result(ResultKind.valueOf(kind),
                row.getInt("difference_quantity"), time(row, "executed_at"));
    }

    private static Instant time(ResultSet row, String column) throws SQLException {
        return row.getObject(column, OffsetDateTime.class).toInstant();
    }
}
