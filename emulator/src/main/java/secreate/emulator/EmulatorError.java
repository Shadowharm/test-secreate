package secreate.emulator;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.UUID;

class EmulatorError extends RuntimeException {
    final int status;
    final String code;
    final UUID operationId;

    EmulatorError(int status, String code, String message, UUID operationId) {
        super(message);
        this.status = status;
        this.code = code;
        this.operationId = operationId;
    }

    static EmulatorError notFound(UUID operationId) {
        return new EmulatorError(404, "OPERATION_NOT_FOUND", "Операция не найдена.", operationId);
    }

    static EmulatorError invalidMessage() {
        return new EmulatorError(400, "INVALID_MESSAGE", "Проверьте версию, идентификаторы и вводные.", null);
    }

    static EmulatorError unavailable() {
        return new EmulatorError(503, "SERVICE_UNAVAILABLE", "Эмулятор временно недоступен.", null);
    }
}

@RestControllerAdvice
class EmulatorErrorHandler {
    @ExceptionHandler(EmulatorError.class)
    ResponseEntity<ErrorBody> api(EmulatorError error) {
        var response = ResponseEntity.status(error.status);
        if (error.status == 401) {
            response.header(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
        }
        return response.body(new ErrorBody(error.code, error.getMessage(), error.operationId));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<ErrorBody> unreadable() {
        return api(EmulatorError.invalidMessage());
    }

    @ExceptionHandler({DataAccessResourceFailureException.class, CannotCreateTransactionException.class,
            TransientDataAccessException.class, RecoverableDataAccessException.class, TransactionSystemException.class})
    ResponseEntity<ErrorBody> databaseUnavailable() {
        return api(EmulatorError.unavailable());
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record ErrorBody(String code, String message, UUID operationId) {}
}
