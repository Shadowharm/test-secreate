package secreate.app.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record ApiError(
        @Schema(example = "VALIDATION_FAILED") String code,
        @Schema(example = "Проверьте вводные задания.") String message,
        List<FieldError> fieldErrors,
        @Schema(description = "Номер исходного задания при конфликте ключа", example = "1042") Long taskId
) {
    public ApiError(String code, String message) {
        this(code, message, null, null);
    }

    public record FieldError(
            @Schema(example = "actualQuantity") String field,
            @Schema(example = "INTEGER_REQUIRED") String code,
            @Schema(example = "Укажите целое число.") String message
    ) {}
}
