package secreate.app.task;

import io.swagger.v3.oas.annotations.media.Schema;
import secreate.app.api.ApiError.FieldError;
import secreate.app.api.ApiException;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

import static io.swagger.v3.oas.annotations.media.Schema.RequiredMode.REQUIRED;

record TaskSubmission(
        @Schema(type = "string", requiredMode = REQUIRED, example = "WH-01",
                description = "После удаления крайних пробелов формат WH- и две цифры") JsonNode warehouseCode,
        @Schema(type = "string", requiredMode = REQUIRED, example = "lot-42",
                description = "После удаления крайних пробелов от 3 до 20 латинских букв, цифр или дефисов") JsonNode batchCode,
        @Schema(implementation = Integer.class, format = "int32", requiredMode = REQUIRED, minimum = "1", maximum = "1000000",
                example = "100") JsonNode expectedQuantity,
        @Schema(implementation = Integer.class, format = "int32", requiredMode = REQUIRED, minimum = "0", maximum = "1000000",
                example = "96") JsonNode actualQuantity
) {
    private static final Pattern WAREHOUSE = Pattern.compile("WH-[0-9]{2}");
    private static final Pattern BATCH = Pattern.compile("[A-Za-z0-9-]{3,20}");
    private static final Pattern UUID_FORMAT = Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    private static final int MAX_QUANTITY = 1_000_000;

    Validated validate(String key) {
        var errors = new ArrayList<FieldError>();
        if (key == null || !UUID_FORMAT.matcher(key).matches()) {
            errors.add(new FieldError("Idempotency-Key", "INVALID_FORMAT", "Укажите UUID отправки."));
        }
        String warehouse = code(warehouseCode, WAREHOUSE, "warehouseCode", "Укажите код склада в формате WH-01.", errors);
        String batch = code(batchCode, BATCH, "batchCode", "Укажите от 3 до 20 латинских букв, цифр или дефисов.", errors);
        int expected = quantity(expectedQuantity, 1, "expectedQuantity", errors);
        int actual = quantity(actualQuantity, 0, "actualQuantity", errors);

        if (!errors.isEmpty()) {
            throw ApiException.invalidTask(errors);
        }
        return new Validated(UUID.fromString(key),
                new TaskCard.Inputs(warehouse, batch.toUpperCase(Locale.ROOT), expected, actual));
    }

    private static String code(JsonNode node, Pattern pattern, String field, String message, List<FieldError> errors) {
        String value = node != null && node.isString() ? node.asString().strip() : "";
        if (!pattern.matcher(value).matches()) {
            errors.add(new FieldError(field, "INVALID_FORMAT", message));
        }
        return value;
    }

    private static int quantity(JsonNode node, int minimum, String field, List<FieldError> errors) {
        if (node == null || !node.isIntegralNumber()) {
            errors.add(new FieldError(field, "INTEGER_REQUIRED", "Укажите целое число."));
            return 0;
        }
        if (!node.canConvertToInt() || node.intValue() < minimum || node.intValue() > MAX_QUANTITY) {
            errors.add(new FieldError(field, "OUT_OF_RANGE", "Укажите число от " + minimum + " до " + MAX_QUANTITY + "."));
            return 0;
        }
        return node.intValue();
    }

    record Validated(UUID key, TaskCard.Inputs inputs) {}
}
