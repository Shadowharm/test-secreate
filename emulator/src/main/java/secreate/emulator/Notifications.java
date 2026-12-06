package secreate.emulator;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

@Service
class Notifications {
    private final JdbcClient jdbc;
    private final EmulatorSettings settings;

    Notifications(JdbcClient jdbc, EmulatorSettings settings) {
        this.jdbc = jdbc;
        this.settings = settings;
    }

    void enqueue(UUID operationId, OffsetDateTime finishedAt, boolean delay, boolean repeat) {
        OffsetDateTime sendAt = delay ? finishedAt.plus(settings.notificationDelay()) : finishedAt;
        jdbc.sql("""
                INSERT INTO operation_notifications (operation_id, next_attempt_at, repeat_after_delivery)
                VALUES (?, ?, ?)
                """).params(operationId, sendAt, repeat).update();
    }

    @Transactional
    Optional<Delivery> claim() {
        jdbc.sql("""
                SELECT operation_id, attempts_started, started_at, repeat_after_delivery
                FROM operation_notifications
                WHERE recover_after <= now()
                ORDER BY recover_after, operation_id
                LIMIT 1 FOR UPDATE SKIP LOCKED
                """).query((rs, row) -> delivery(rs)).optional()
                .ifPresent(expired -> finish(expired, Outcome.temporary("DELIVERY_INTERRUPTED")));

        return jdbc.sql("""
                WITH due AS (
                    SELECT operation_id FROM operation_notifications
                    WHERE next_attempt_at <= now()
                    ORDER BY next_attempt_at, operation_id
                    LIMIT 1 FOR UPDATE SKIP LOCKED
                )
                UPDATE operation_notifications n
                SET next_attempt_at = NULL, attempts_started = attempts_started + 1,
                    started_at = clock_timestamp(),
                    recover_after = clock_timestamp() + (:leaseMs * interval '1 millisecond')
                FROM due WHERE n.operation_id = due.operation_id
                RETURNING n.operation_id, attempts_started, started_at, repeat_after_delivery
                """).param("leaseMs", settings.notificationLease().toMillis())
                .query((rs, row) -> delivery(rs)).optional();
    }

    @Transactional
    void finish(Delivery delivery, Outcome outcome) {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        OffsetDateTime nextAttempt = null;
        String stopReason = null;
        int attempts = delivery.attemptsStarted;
        boolean repeat = delivery.repeatAfterDelivery;

        switch (outcome.kind) {
            case DELIVERED -> {
                if (repeat) {
                    nextAttempt = now;
                    attempts = 0;
                } else {
                    stopReason = outcome.code;
                }
                repeat = false;
            }
            case TEMPORARY -> {
                if (attempts < 3) {
                    Duration delay = attempts == 1 ? settings.firstRetryDelay() : settings.secondRetryDelay();
                    nextAttempt = now.plus(delay);
                } else {
                    stopReason = "RETRIES_EXHAUSTED";
                    repeat = false;
                }
            }
            case PERMANENT -> {
                stopReason = outcome.code;
                repeat = false;
            }
        }

        jdbc.sql("""
                UPDATE operation_notifications
                SET started_at = NULL, recover_after = NULL, last_finished_at = :now, last_outcome = :outcome,
                    next_attempt_at = :next, attempts_started = :attempts, stop_reason = :reason,
                    repeat_after_delivery = :repeat
                WHERE operation_id = :id AND started_at = :started
                """).param("now", now).param("outcome", outcome.code).param("next", nextAttempt)
                .param("attempts", attempts).param("reason", stopReason).param("repeat", repeat)
                .param("id", delivery.operationId).param("started", delivery.startedAt).update();
    }

    void replay(UUID operationId) {
        int updated = jdbc.sql("""
                INSERT INTO operation_notifications (operation_id, next_attempt_at) VALUES (?, now())
                ON CONFLICT (operation_id) DO UPDATE SET next_attempt_at = now(), stop_reason = NULL,
                    attempts_started = CASE WHEN operation_notifications.next_attempt_at IS NULL THEN 0
                                            ELSE operation_notifications.attempts_started END
                WHERE operation_notifications.started_at IS NULL
                """).param(operationId).update();
        if (updated == 0) {
            throw new EmulatorError(409, "NOTIFICATION_IN_PROGRESS", "Уведомление уже отправляется.", operationId);
        }
    }

    Details details(UUID operationId) {
        return jdbc.sql("""
                SELECT next_attempt_at, attempts_started, started_at, last_finished_at, last_outcome, stop_reason
                FROM operation_notifications WHERE operation_id = ?
                """).param(operationId).query((rs, row) -> new Details(Operations.instant(rs, "next_attempt_at"),
                rs.getInt("attempts_started"), Operations.instant(rs, "started_at"),
                Operations.instant(rs, "last_finished_at"), rs.getString("last_outcome"),
                rs.getString("stop_reason"))).optional().orElse(null);
    }

    private static Delivery delivery(ResultSet rs) throws SQLException {
        return new Delivery(rs.getObject("operation_id", UUID.class), rs.getInt("attempts_started"),
                rs.getObject("started_at", OffsetDateTime.class), rs.getBoolean("repeat_after_delivery"));
    }

    record Delivery(UUID operationId, int attemptsStarted, OffsetDateTime startedAt, boolean repeatAfterDelivery) {}

    record Details(Instant nextAttemptAt, int attemptsStarted, Instant startedAt, Instant lastFinishedAt,
                   String lastOutcome, String stopReason) {}

    enum OutcomeKind { DELIVERED, TEMPORARY, PERMANENT }

    record Outcome(OutcomeKind kind, String code) {
        static Outcome temporary(String code) {
            return new Outcome(OutcomeKind.TEMPORARY, code);
        }

        static Outcome http(int status) {
            if (status == 204) {
                return new Outcome(OutcomeKind.DELIVERED, "DELIVERED");
            }
            if (status >= 500 && status < 600) {
                return temporary("HTTP_" + status);
            }
            if (status >= 400 && status < 500) {
                return new Outcome(OutcomeKind.PERMANENT, "HTTP_" + status);
            }
            return new Outcome(OutcomeKind.PERMANENT, "UNEXPECTED_HTTP_" + status);
        }
    }
}
