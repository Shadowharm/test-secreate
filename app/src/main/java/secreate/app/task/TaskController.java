package secreate.app.task;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.ExampleObject;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import secreate.app.api.ApiError;

import java.net.URI;

@RestController
@RequestMapping(value = "/api/v1", produces = MediaType.APPLICATION_JSON_VALUE)
@SecurityRequirement(name = "session")
@Tag(name = "Инициатор", description = "Операции доступны роли INITIATOR для собственных заданий.")
@ApiResponse(responseCode = "401", description = "AUTH_REQUIRED",
        content = @Content(schema = @Schema(implementation = ApiError.class)))
@ApiResponse(responseCode = "403", description = "FORBIDDEN",
        content = @Content(schema = @Schema(implementation = ApiError.class)))
@ApiResponse(responseCode = "503", description = "SERVICE_UNAVAILABLE",
        content = @Content(schema = @Schema(implementation = ApiError.class)))
public class TaskController {
    private final TaskService tasks;

    TaskController(TaskService tasks) {
        this.tasks = tasks;
    }

    @PostMapping(value = "/tasks", consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(summary = "Создать задание или получить ранее созданное",
            description = "Для восстановления после сбоя отправьте прежний ключ и те же вводные. "
                    + "Для самостоятельного поручения используйте новый ключ.",
            parameters = @Parameter(name = "X-CSRF-Token", in = ParameterIn.HEADER, required = true, schema = @Schema(type = "string"),
                    description = "Токен из GET /api/v1/csrf для текущей сессии"))
    @ApiResponse(responseCode = "201", description = "Задание сохранено",
            headers = @Header(name = "Location", description = "Путь к карточке",
                    schema = @Schema(type = "string", example = "/api/v1/tasks/1042")),
            content = @Content(schema = @Schema(implementation = TaskCard.class)))
    @ApiResponse(responseCode = "200", description = "Задание уже было создано. Возвращена актуальная карточка.",
            content = @Content(schema = @Schema(implementation = TaskCard.class)))
    @ApiResponse(responseCode = "400", description = "INVALID_REQUEST или VALIDATION_FAILED",
            content = @Content(schema = @Schema(implementation = ApiError.class),
                    examples = @ExampleObject(value = """
                            {"code":"VALIDATION_FAILED","message":"Проверьте вводные задания.",
                             "fieldErrors":[{"field":"actualQuantity","code":"INTEGER_REQUIRED",
                                             "message":"Укажите целое число."}]}
                            """)))
    @ApiResponse(responseCode = "403", description = "FORBIDDEN или CSRF_INVALID",
            content = @Content(schema = @Schema(implementation = ApiError.class)))
    @ApiResponse(responseCode = "409", description = "Под этим ключом уже сохранены другие вводные",
            content = @Content(schema = @Schema(implementation = ApiError.class),
                    examples = @ExampleObject(value = """
                            {"code":"IDEMPOTENCY_CONFLICT",
                             "message":"С этой отправкой уже связано задание с другими вводными.","taskId":1042}
                            """)))
    ResponseEntity<TaskCard> create(
            @Parameter(hidden = true) Authentication authentication,
            @Parameter(required = true, description = "UUID отправки",
                    schema = @Schema(type = "string", format = "uuid",
                            example = "10000000-0000-4000-8000-000000000001"))
            @RequestHeader(name = "Idempotency-Key", required = false) String key,
            @RequestBody TaskSubmission submission) {
        TaskService.Creation creation = tasks.create(authentication.getName(), submission.validate(key));
        if (creation.created()) {
            return ResponseEntity.created(URI.create("/api/v1/tasks/" + creation.card().taskId())).body(creation.card());
        }
        return ResponseEntity.ok(creation.card());
    }

    @GetMapping("/tasks")
    @Operation(summary = "Получить реестр своих заданий")
    @ApiResponse(responseCode = "200", description = "Страница заданий", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "400", description = "Некорректный фильтр, курсор или размер страницы",
            content = @Content(schema = @Schema(implementation = ApiError.class)))
    TaskPage<TaskCard> registry(
            @Parameter(hidden = true) Authentication authentication,
            @RequestParam(required = false) TaskCard.Status status,
            @Parameter(description = "Курсор предыдущей страницы с тем же фильтром")
            @RequestParam(required = false) String cursor,
            @Parameter(schema = @Schema(minimum = "1", maximum = "100", defaultValue = "50"))
            @RequestParam(defaultValue = "50") int limit) {
        return tasks.registry(authentication.getName(), status, cursor, limit);
    }

    @GetMapping("/tasks/{taskId}")
    @Operation(summary = "Получить карточку своего задания")
    @ApiResponse(responseCode = "200", description = "Карточка задания", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "400", description = "Некорректный номер задания",
            content = @Content(schema = @Schema(implementation = ApiError.class)))
    @ApiResponse(responseCode = "404", description = "TASK_NOT_FOUND",
            content = @Content(schema = @Schema(implementation = ApiError.class)))
    TaskCard card(@Parameter(hidden = true) Authentication authentication,
                  @Parameter(schema = @Schema(minimum = "1")) @PathVariable long taskId) {
        return tasks.card(authentication.getName(), taskId);
    }

    @GetMapping("/reports/completed-tasks")
    @Operation(summary = "Получить отчёт по выполненным заданиям")
    @ApiResponse(responseCode = "200", description = "Страница подтверждённых результатов", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "400", description = "Некорректный курсор или размер страницы",
            content = @Content(schema = @Schema(implementation = ApiError.class)))
    TaskPage<TaskCard.ReportRow> report(
            @Parameter(hidden = true) Authentication authentication,
            @Parameter(description = "Курсор предыдущей страницы отчёта")
            @RequestParam(required = false) String cursor,
            @Parameter(schema = @Schema(minimum = "1", maximum = "100", defaultValue = "50"))
            @RequestParam(defaultValue = "50") int limit) {
        return tasks.report(authentication.getName(), cursor, limit);
    }
}
