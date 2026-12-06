package secreate.app.task;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import secreate.app.api.ApiError;

import java.util.UUID;

@RestController
@Tag(name = "Оператор")
@SecurityRequirement(name = "session")
class OperatorTaskController {
    private final TaskService tasks;

    OperatorTaskController(TaskService tasks) {
        this.tasks = tasks;
    }

    @GetMapping(value = "/api/v1/operator/tasks", produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(summary = "Получить реестр заданий для оператора",
            description = "Задания всех инициаторов, включая выполненные. Поиск по номеру или ID операции.")
    @ApiResponse(responseCode = "200", description = "Страница заданий", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "400", description = "Некорректный фильтр, курсор или размер страницы",
            content = @Content(schema = @Schema(implementation = ApiError.class)))
    @ApiResponse(responseCode = "401", description = "AUTH_REQUIRED",
            content = @Content(schema = @Schema(implementation = ApiError.class)))
    @ApiResponse(responseCode = "403", description = "FORBIDDEN",
            content = @Content(schema = @Schema(implementation = ApiError.class)))
    @ApiResponse(responseCode = "503", description = "SERVICE_UNAVAILABLE",
            content = @Content(schema = @Schema(implementation = ApiError.class)))
    TaskPage<TaskCard.OperatorRow> registry(
            @Parameter(hidden = true) Authentication authentication,
            @RequestParam(required = false) TaskCard.Status status,
            @Parameter(description = "Полный номер задания", schema = @Schema(minimum = "1"))
            @RequestParam(required = false) Long taskId,
            @Parameter(description = "ID операции. Используется без taskId.")
            @RequestParam(required = false) UUID operationId,
            @Parameter(description = "Курсор предыдущей страницы с теми же фильтрами")
            @RequestParam(required = false) String cursor,
            @Parameter(schema = @Schema(minimum = "1", maximum = "100", defaultValue = "50"))
            @RequestParam(defaultValue = "50") int limit) {
        return tasks.operatorRegistry(authentication.getName(), status, taskId, operationId, cursor, limit);
    }
}
