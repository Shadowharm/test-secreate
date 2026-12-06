package secreate.app.task;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.Instant;
import java.util.UUID;

public record TaskCard(
        long taskId,
        Inputs inputs,
        Status status,
        String statusNote,
        Instant createdAt,
        Instant updatedAt,
        @Schema(nullable = true) Result result,
        @Schema(nullable = true) Failure failure,
        boolean reconciliationRequired
) {
    public record Inputs(String warehouseCode, String batchCode, int expectedQuantity, int actualQuantity) {}

    public record Result(ResultKind kind, int differenceQuantity, Instant executedAt) {}

    public record Failure(String code, String message) {}

    public record ReportRow(long taskId, Result result) {}

    public record OperatorRow(long taskId, UUID operationId, String warehouseCode, String batchCode,
                              Status status, Instant createdAt, Instant updatedAt,
                              @Schema(nullable = true) Result result) {}

    public enum ResultKind {
        MATCHED, SHORTAGE, SURPLUS
    }

    public enum Status {
        AWAITING_SEND, IN_PROGRESS, OPERATOR_ATTENTION, NOT_COMPLETED, COMPLETED
    }
}
