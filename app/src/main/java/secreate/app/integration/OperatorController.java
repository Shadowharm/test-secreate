package secreate.app.integration;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import secreate.app.api.ApiError;
import secreate.app.api.ApiException;
import secreate.app.task.TaskPage;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;

@RestController
@RequestMapping(value = "/api/v1/operator", produces = MediaType.APPLICATION_JSON_VALUE)
@SecurityRequirement(name = "session")
@Tag(name = "Оператор", description = "Реестр заданий, инциденты и восстановление обмена. Доступно роли OPERATOR.")
@ApiResponse(responseCode = "400", description = "INVALID_REQUEST",
        content = @Content(schema = @Schema(implementation = ApiError.class)))
@ApiResponse(responseCode = "401", description = "AUTH_REQUIRED",
        content = @Content(schema = @Schema(implementation = ApiError.class)))
@ApiResponse(responseCode = "403", description = "FORBIDDEN или CSRF_INVALID",
        content = @Content(schema = @Schema(implementation = ApiError.class)))
@ApiResponse(responseCode = "503", description = "SERVICE_UNAVAILABLE",
        content = @Content(schema = @Schema(implementation = ApiError.class)))
class OperatorController {
    private static final String CSRF = "X-CSRF-Token";
    private static final String CSRF_DESCRIPTION = "Токен из GET /api/v1/csrf для текущей сессии";

    private final OperatorService operator;
    private final ReconciliationService reconciliation;

    OperatorController(OperatorService operator, ReconciliationService reconciliation) {
        this.operator = operator;
        this.reconciliation = reconciliation;
    }

    record RetryBody(@Schema(type = "integer", format = "int64", minimum = "1", example = "7",
            requiredMode = Schema.RequiredMode.REQUIRED) JsonNode expectedRevision) {}

    record CloseBody(@Schema(type = "string", example = "Проверено с владельцем внешнего сервиса.",
            requiredMode = Schema.RequiredMode.REQUIRED) JsonNode reason) {}

    @GetMapping("/incidents")
    @Operation(summary = "Получить очередь инцидентов",
            description = "По умолчанию возвращает открытые инциденты. Курсор используется с теми же условиями поиска.")
    @ApiResponse(responseCode = "200", description = "Страница инцидентов", useReturnTypeSchema = true)
    TaskPage<OperatorStore.Incident> incidents(
            @Parameter(schema = @Schema(allowableValues = {"OPEN", "CLOSED"}, defaultValue = "OPEN"))
            @RequestParam(required = false) String status,
            @Parameter(description = "Полный номер задания или UUID операции")
            @RequestParam(required = false) String query,
            @Parameter(description = "Курсор предыдущей страницы с теми же фильтрами")
            @RequestParam(required = false) String cursor,
            @Parameter(schema = @Schema(minimum = "1", maximum = "100", defaultValue = "50"))
            @RequestParam(defaultValue = "50") int limit) {
        return operator.incidents(status, query, cursor, limit);
    }

    @GetMapping("/incidents/{incidentId}")
    @Operation(summary = "Получить инцидент и диагностику",
            description = "Возвращает данные первого закрытия и связанные диагностические записи.")
    @ApiResponse(responseCode = "200", description = "Карточка инцидента", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "404", description = "INCIDENT_NOT_FOUND",
            content = @Content(schema = @Schema(implementation = ApiError.class)))
    OperatorStore.IncidentDetail incident(@Parameter(schema = @Schema(format = "uuid")) @PathVariable String incidentId) {
        return operator.incident(OperatorService.uuid(incidentId));
    }

    @GetMapping("/operations/{operationId}")
    @Operation(summary = "Получить карточку обмена",
            description = "Возвращает попытки, последнюю сверку, историю и доступность действий на текущей версии карточки.")
    @ApiResponse(responseCode = "200", description = "Карточка обмена", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "404", description = "OPERATION_NOT_FOUND",
            content = @Content(schema = @Schema(implementation = ApiError.class)))
    OperatorService.Operation operation(@Parameter(schema = @Schema(format = "uuid")) @PathVariable String operationId) {
        return operator.operation(OperatorService.uuid(operationId));
    }

    @PostMapping(value = "/operations/{operationId}/retry", consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(summary = "Поставить отправку в очередь",
            description = "Переносит назначенную попытку на сейчас или начинает новую серию с тем же ID операции.",
            parameters = @Parameter(name = CSRF, in = ParameterIn.HEADER, required = true, description = CSRF_DESCRIPTION))
    @ApiResponse(responseCode = "202", description = "Отправка запланирована",
            content = @Content(schema = @Schema(implementation = OperatorService.RetryScheduled.class)))
    @ApiResponse(responseCode = "404", description = "OPERATION_NOT_FOUND",
            content = @Content(schema = @Schema(implementation = ApiError.class)))
    @ApiResponse(responseCode = "409", description = "REVISION_CONFLICT или RETRY_UNAVAILABLE",
            content = @Content(schema = @Schema(implementation = OperatorService.RetryConflict.class)))
    ResponseEntity<?> retry(@Parameter(schema = @Schema(format = "uuid")) @PathVariable String operationId,
                            @RequestBody RetryBody body, @Parameter(hidden = true) Authentication authentication) {
        JsonNode revision = body.expectedRevision();
        if (revision == null || !revision.isIntegralNumber() || !revision.canConvertToLong() || revision.asLong() < 1) {
            throw ApiException.invalidRequest("Укажите положительный целый expectedRevision.");
        }
        var result = operator.retry(OperatorService.uuid(operationId), revision.asLong(), authentication.getName());
        return ResponseEntity.status(result instanceof OperatorService.RetryScheduled ? HttpStatus.ACCEPTED : HttpStatus.CONFLICT)
                .body(result);
    }

    @PostMapping("/operations/{operationId}/reconcile")
    @Operation(summary = "Сверить операцию с эмулятором",
            description = "Запрашивает сохранённое внешнее состояние и применяет новый подтверждённый итог.",
            parameters = @Parameter(name = CSRF, in = ParameterIn.HEADER, required = true, description = CSRF_DESCRIPTION))
    @ApiResponse(responseCode = "200", description = "Сохранённый исход сверки", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "404", description = "OPERATION_NOT_FOUND",
            content = @Content(schema = @Schema(implementation = ApiError.class)))
    ReconciliationStore.Reconciliation reconcile(@Parameter(schema = @Schema(format = "uuid")) @PathVariable String operationId,
                                                  @Parameter(hidden = true) Authentication authentication) {
        return reconciliation.manual(OperatorService.uuid(operationId), authentication.getName());
    }

    @PostMapping(value = "/incidents/{incidentId}/close", consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(summary = "Закрыть инцидент с причиной",
            description = "Останавливает запланированную работу по инциденту и сохраняет первое закрытие.",
            parameters = @Parameter(name = CSRF, in = ParameterIn.HEADER, required = true, description = CSRF_DESCRIPTION))
    @ApiResponse(responseCode = "200", description = "Данные первого закрытия", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "404", description = "INCIDENT_NOT_FOUND",
            content = @Content(schema = @Schema(implementation = ApiError.class)))
    OperatorStore.IncidentDetail close(@Parameter(schema = @Schema(format = "uuid")) @PathVariable String incidentId,
                                       @RequestBody CloseBody body, @Parameter(hidden = true) Authentication authentication) {
        String reason = body.reason() != null && body.reason().isString() ? body.reason().asString().strip() : "";
        if (reason.isEmpty() || reason.indexOf(0) >= 0 || !StandardCharsets.UTF_8.newEncoder().canEncode(reason)) {
            throw ApiException.invalidRequest("Укажите причину закрытия.");
        }
        return operator.close(OperatorService.uuid(incidentId), reason, authentication.getName());
    }
}
