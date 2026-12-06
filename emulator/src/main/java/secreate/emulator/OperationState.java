package secreate.emulator;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.UUID;

@JsonInclude(JsonInclude.Include.NON_NULL)
record OperationState(int contractVersion, UUID operationId, int stateVersion, State state, Instant occurredAt,
                      Inputs inputs, Result result, Failure failure) {
    enum State { ACCEPTED, COMPLETED, REJECTED, FAILED }

    record Inputs(String warehouseCode, String batchCode, int expectedQuantity, int actualQuantity) {
        boolean isKnownWarehouse() {
            return warehouseCode.equals("WH-01") || warehouseCode.equals("WH-02");
        }

        Result checkCompleteness() {
            int difference = actualQuantity - expectedQuantity;
            if (difference < 0) {
                return new Result("SHORTAGE", -difference);
            }
            if (difference > 0) {
                return new Result("SURPLUS", difference);
            }
            return new Result("MATCHED", 0);
        }
    }

    record Result(String kind, int differenceQuantity) {}

    record Failure(String code, String message) {}
}
