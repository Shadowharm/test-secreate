package secreate.app.api;

import org.springframework.http.HttpStatus;

import java.util.List;

public final class ApiException extends RuntimeException {
    private final HttpStatus status;
    private final ApiError error;

    public ApiException(HttpStatus status, String code, String message) {
        this(status, new ApiError(code, message));
    }

    public ApiException(HttpStatus status, ApiError error) {
        super(error.message());
        this.status = status;
        this.error = error;
    }

    public static ApiException invalidRequest(String message) {
        return new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", message);
    }

    public static ApiException invalidTask(List<ApiError.FieldError> fields) {
        return new ApiException(HttpStatus.BAD_REQUEST,
                new ApiError("VALIDATION_FAILED", "Проверьте вводные задания.", List.copyOf(fields), null));
    }

    public HttpStatus status() {
        return status;
    }

    public ApiError error() {
        return error;
    }
}
