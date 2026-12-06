package secreate.app.integration;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.security.SecurityScheme;
import io.swagger.v3.oas.annotations.enums.SecuritySchemeType;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import secreate.app.api.ApiError;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

@RestController
@SecurityScheme(name = "integrationBearer", type = SecuritySchemeType.HTTP, scheme = "bearer")
public class IntegrationEvents {
    public static final String PATH = "/api/integration/v1/events";

    private static final Logger LOG = LoggerFactory.getLogger(IntegrationEvents.class);
    private static final String BEARER = "Bearer ";

    private final ExchangeService exchange;
    private final byte[] token;

    IntegrationEvents(ExchangeService exchange, @Value("${secreate.integration.events-token}") String token) {
        this.exchange = exchange;
        this.token = token.isBlank() ? new byte[0] : token.getBytes(StandardCharsets.UTF_8);
    }

    @Operation(summary = "Принять конечное состояние операции", security = @SecurityRequirement(name = "integrationBearer"),
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
                    content = @Content(mediaType = "application/json", schema = @Schema(implementation = ExternalState.class))),
            responses = {
                    @ApiResponse(responseCode = "204", description = "Состояние принято, дублируется или устарело"),
                    @ApiResponse(responseCode = "400", description = "INVALID_MESSAGE"),
                    @ApiResponse(responseCode = "401", description = "INVALID_SERVICE_TOKEN"),
                    @ApiResponse(responseCode = "404", description = "OPERATION_NOT_FOUND"),
                    @ApiResponse(responseCode = "409", description = "STATE_CONFLICT"),
                    @ApiResponse(responseCode = "503", description = "SERVICE_UNAVAILABLE")
            })
    @PostMapping(PATH)
    ResponseEntity<ApiError> accept(@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false)
                                    String authorization, HttpServletRequest request) throws IOException {
        if (token.length == 0 || authorization == null
                || !authorization.regionMatches(true, 0, BEARER, 0, BEARER.length())
                || !MessageDigest.isEqual(token, authorization.substring(BEARER.length()).getBytes(StandardCharsets.UTF_8))) {
            LOG.warn("Отклонено уведомление с неверным токеном сервиса.");
            return ResponseEntity.status(401).header(HttpHeaders.WWW_AUTHENTICATE, "Bearer")
                    .body(new ApiError("INVALID_SERVICE_TOKEN", "Неверный токен сервиса."));
        }

        byte[] body = request.getInputStream().readAllBytes();
        try {
            return switch (exchange.notification(body)) {
                case APPLIED, DUPLICATE, STALE -> ResponseEntity.noContent().build();
                case INVALID_MESSAGE -> error(400, "INVALID_MESSAGE", "Сообщение не соответствует контракту.");
                case OPERATION_NOT_FOUND -> error(404, "OPERATION_NOT_FOUND", "Операция не найдена.");
                case STATE_CONFLICT -> error(409, "STATE_CONFLICT", "Состояние противоречит данным операции.");
            };
        } catch (DataAccessException | TransactionException ex) {
            LOG.warn("Сбой записи уведомления в PostgreSQL ({})", ex.getClass().getSimpleName());
            return error(503, "SERVICE_UNAVAILABLE", "Не удалось сохранить уведомление. Повторите запрос позже.");
        }
    }

    private static ResponseEntity<ApiError> error(int status, String code, String message) {
        return ResponseEntity.status(status).body(new ApiError(code, message));
    }
}
