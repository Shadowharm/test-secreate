package secreate.app.integration;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.UUID;

@JsonInclude(JsonInclude.Include.NON_NULL)
record ExternalState(int contractVersion, UUID operationId, int stateVersion, State state, Instant occurredAt,
                     Inputs inputs, Result result, Failure failure) {
    enum State { ACCEPTED, COMPLETED, REJECTED, FAILED }

    @Schema(name = "ExternalInputs")
    record Inputs(String warehouseCode, String batchCode, int expectedQuantity, int actualQuantity) {
        Result expectedResult() {
            int difference = actualQuantity - expectedQuantity;
            String kind = difference == 0 ? "MATCHED" : difference < 0 ? "SHORTAGE" : "SURPLUS";
            return new Result(kind, Math.abs(difference));
        }
    }

    @Schema(name = "ExternalResult")
    record Result(String kind, int differenceQuantity) {}

    @Schema(name = "ExternalFailure")
    record Failure(String code, String message) {}

    static ExternalState read(JsonNode body) {
        int contract = integer(body.path("contractVersion"), 1, 1);
        UUID operation = operationId(body.path("operationId"));
        require(operation != null);
        State state = State.valueOf(string(body.path("state")));
        int version = integer(body.path("stateVersion"), 1, 2);
        require(version == (state == State.ACCEPTED ? 1 : 2));
        Instant occurredAt = Instant.parse(string(body.path("occurredAt")));

        JsonNode input = body.path("inputs");
        String warehouse = string(input.path("warehouseCode"));
        String batch = string(input.path("batchCode"));
        require(warehouse.matches("WH-[0-9]{2}") && batch.matches("[A-Z0-9-]{3,20}"));
        var inputs = new Inputs(warehouse, batch, integer(input.path("expectedQuantity"), 1, 1_000_000),
                integer(input.path("actualQuantity"), 0, 1_000_000));

        JsonNode result = body.path("result");
        JsonNode failure = body.path("failure");
        require(state == State.COMPLETED || result.isMissingNode() || result.isNull());
        require(state == State.REJECTED || state == State.FAILED || failure.isMissingNode() || failure.isNull());
        return new ExternalState(contract, operation, version, state, occurredAt, inputs,
                state == State.COMPLETED ? readResult(result) : null, readFailure(state, failure));
    }

    static UUID operationId(JsonNode node) {
        if (!node.isString() || node.asString().length() != 36) {
            return null;
        }
        try {
            return UUID.fromString(node.asString());
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static Result readResult(JsonNode result) {
        String kind = string(result.path("kind"));
        require(kind.equals("MATCHED") || kind.equals("SHORTAGE") || kind.equals("SURPLUS"));
        return new Result(kind, integer(result.path("differenceQuantity"), 0, 1_000_000));
    }

    private static Failure readFailure(State state, JsonNode failure) {
        if (state != State.REJECTED && state != State.FAILED) {
            return null;
        }
        String code = string(failure.path("code"));
        require(code.equals(state == State.REJECTED ? "UNKNOWN_WAREHOUSE" : "EXECUTION_FAILED"));
        return new Failure(code, string(failure.path("message")));
    }

    private static String string(JsonNode value) {
        require(value.isString());
        String text = value.asString();
        require(!text.isBlank() && text.indexOf(0) == -1 && java.nio.charset.StandardCharsets.UTF_8.newEncoder().canEncode(text));
        return text;
    }

    private static int integer(JsonNode value, int min, int max) {
        require(value.isIntegralNumber() && value.canConvertToInt());
        int number = value.asInt();
        require(number >= min && number <= max);
        return number;
    }

    private static void require(boolean valid) {
        if (!valid) {
            throw new IllegalArgumentException("Invalid external state");
        }
    }
}
