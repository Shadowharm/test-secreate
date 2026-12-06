package secreate.emulator;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import secreate.emulator.DemoModes.Modes;
import secreate.emulator.OperationState.Failure;
import secreate.emulator.OperationState.Inputs;
import secreate.emulator.OperationState.Result;
import secreate.emulator.OperationState.State;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

@Service
class Operations {
    private static final Failure UNKNOWN_WAREHOUSE = new Failure("UNKNOWN_WAREHOUSE", "Код склада не найден.");
    private static final Failure EXECUTION_FAILED = new Failure("EXECUTION_FAILED",
            "Проверка комплектности завершилась ошибкой.");
    private static final String SNAPSHOTS = """
            SELECT o.*, e.result_kind, e.difference_quantity, e.failure_code, e.failure_message
            FROM operations o LEFT JOIN operation_executions e USING (operation_id)
            """;

    private final JdbcClient jdbc;
    private final EmulatorSettings settings;
    private final Notifications notifications;

    Operations(JdbcClient jdbc, EmulatorSettings settings, Notifications notifications) {
        this.jdbc = jdbc;
        this.settings = settings;
        this.notifications = notifications;
    }

    @Transactional
    Receipt accept(UUID operationId, UUID attemptId, Inputs inputs, Modes modes) {
        boolean knownWarehouse = inputs.isKnownWarehouse();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        boolean created = jdbc.sql("""
                INSERT INTO operations (operation_id, warehouse_code, batch_code, expected_quantity, actual_quantity,
                    state, state_version, occurred_at, accepted_at, execute_at, rejection_code, rejection_message,
                    demo_fail_execution, delay_notification, repeat_notification)
                VALUES (:id, :warehouse, :batch, :expected, :actual, :state, :version, :now, :accepted, :execute,
                    :rejectionCode, :rejectionMessage, :fail, :delay, :repeat)
                ON CONFLICT DO NOTHING
                """)
                .param("id", operationId)
                .param("warehouse", inputs.warehouseCode()).param("batch", inputs.batchCode())
                .param("expected", inputs.expectedQuantity()).param("actual", inputs.actualQuantity())
                .param("state", knownWarehouse ? "ACCEPTED" : "REJECTED").param("version", knownWarehouse ? 1 : 2)
                .param("now", now).param("accepted", knownWarehouse ? now : null)
                .param("execute", knownWarehouse ? now.plus(settings.executionDelay()) : null)
                .param("rejectionCode", knownWarehouse ? null : UNKNOWN_WAREHOUSE.code())
                .param("rejectionMessage", knownWarehouse ? null : UNKNOWN_WAREHOUSE.message())
                .param("fail", modes.failExecution()).param("delay", modes.delayNotification())
                .param("repeat", modes.repeatNotification())
                .update() == 1;

        if (!created) {
            lock(operationId);
        }

        OperationState snapshot = find(operationId);
        boolean conflict = !snapshot.inputs().equals(inputs);
        String outcome = created ? snapshot.state().name() : conflict ? "PAYLOAD_CONFLICT" : "REPLAY";
        jdbc.sql("""
                INSERT INTO operation_receipts (operation_id, attempt_id, outcome, received_at)
                VALUES (?, ?, ?, ?)
                """).params(operationId, attemptId, outcome, now).update();
        if (created && !knownWarehouse) {
            notifications.enqueue(operationId, now, modes.delayNotification(), modes.repeatNotification());
        }
        return new Receipt(snapshot, conflict, created && knownWarehouse && modes.loseResponse());
    }

    @Transactional
    boolean executeNext() {
        var due = jdbc.sql("""
                SELECT * FROM operations
                WHERE execute_at <= now()
                ORDER BY execute_at, operation_id
                LIMIT 1 FOR UPDATE SKIP LOCKED
                """).query((rs, row) -> new DueOperation(rs.getObject("operation_id", UUID.class), inputs(rs),
                        rs.getBoolean("demo_fail_execution"), rs.getBoolean("delay_notification"),
                        rs.getBoolean("repeat_notification"))).optional();
        if (due.isEmpty()) {
            return false;
        }

        DueOperation operation = due.get();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        State state = operation.failExecution ? State.FAILED : State.COMPLETED;
        Result result = operation.failExecution ? null : operation.inputs.checkCompleteness();
        jdbc.sql("""
                UPDATE operations SET state = ?, state_version = 2, occurred_at = ?, execute_at = NULL
                WHERE operation_id = ?
                """).params(state.name(), now, operation.id).update();
        jdbc.sql("""
                INSERT INTO operation_executions
                    (operation_id, outcome, executed_at, result_kind, difference_quantity, failure_code, failure_message)
                VALUES (:id, :state, :now, :kind, :difference, :code, :message)
                """).param("id", operation.id).param("state", state.name()).param("now", now)
                .param("kind", result == null ? null : result.kind())
                .param("difference", result == null ? null : result.differenceQuantity())
                .param("code", operation.failExecution ? EXECUTION_FAILED.code() : null)
                .param("message", operation.failExecution ? EXECUTION_FAILED.message() : null)
                .update();
        notifications.enqueue(operation.id, now, operation.delayNotification, operation.repeatNotification);
        return true;
    }

    @Transactional
    void replay(UUID operationId) {
        if (lock(operationId) == State.ACCEPTED) {
            throw new EmulatorError(409, "OPERATION_IN_PROGRESS", "Результат ещё не готов.", operationId);
        }
        notifications.replay(operationId);
    }

    OperationState find(UUID operationId) {
        return jdbc.sql(SNAPSHOTS + "WHERE o.operation_id = ?").param(operationId)
                .query((rs, row) -> snapshot(rs)).optional().orElseThrow(() -> EmulatorError.notFound(operationId));
    }

    List<OperationState> recent() {
        return jdbc.sql(SNAPSHOTS + "ORDER BY o.occurred_at DESC, o.operation_id DESC LIMIT 50")
                .query((rs, row) -> snapshot(rs)).list();
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Details details(UUID operationId) {
        OperationState snapshot = find(operationId);
        var receipts = jdbc.sql("""
                SELECT attempt_id, received_at, outcome
                FROM operation_receipts WHERE operation_id = ? ORDER BY receipt_id
                """).param(operationId).query((rs, row) -> new RequestReceipt(rs.getObject("attempt_id", UUID.class),
                instant(rs, "received_at"), rs.getString("outcome"))).list();
        var execution = jdbc.sql("SELECT executed_at FROM operation_executions WHERE operation_id = ?")
                .param(operationId).query((rs, row) -> instant(rs, "executed_at")).optional();
        return new Details(snapshot, execution.isPresent() ? 1 : 0, execution.orElse(null), receipts,
                notifications.details(operationId));
    }

    private State lock(UUID operationId) {
        return jdbc.sql("SELECT state FROM operations WHERE operation_id = ? FOR UPDATE").param(operationId)
                .query(State.class).optional().orElseThrow(() -> EmulatorError.notFound(operationId));
    }

    private static OperationState snapshot(ResultSet rs) throws SQLException {
        State state = State.valueOf(rs.getString("state"));
        Result result = state == State.COMPLETED
                ? new Result(rs.getString("result_kind"), rs.getInt("difference_quantity")) : null;
        Failure failure = switch (state) {
            case REJECTED -> new Failure(rs.getString("rejection_code"), rs.getString("rejection_message"));
            case FAILED -> new Failure(rs.getString("failure_code"), rs.getString("failure_message"));
            default -> null;
        };
        return new OperationState(rs.getInt("contract_version"), rs.getObject("operation_id", UUID.class),
                rs.getInt("state_version"), state, instant(rs, "occurred_at"), inputs(rs), result, failure);
    }

    private static Inputs inputs(ResultSet rs) throws SQLException {
        return new Inputs(rs.getString("warehouse_code"), rs.getString("batch_code"),
                rs.getInt("expected_quantity"), rs.getInt("actual_quantity"));
    }

    static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime timestamp = rs.getObject(column, OffsetDateTime.class);
        return timestamp == null ? null : timestamp.toInstant();
    }

    record Receipt(OperationState snapshot, boolean conflict, boolean loseResponse) {}

    record Details(OperationState snapshot, int executionCount, Instant executedAt, List<RequestReceipt> receipts,
                   Notifications.Details notification) {}

    record RequestReceipt(UUID attemptId, Instant receivedAt, String outcome) {}

    private record DueOperation(UUID id, Inputs inputs, boolean failExecution, boolean delayNotification,
                                boolean repeatNotification) {}
}
