package secreate.app.task;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import secreate.app.api.ApiError;
import secreate.app.api.ApiException;
import secreate.app.task.TaskCard.OperatorRow;
import secreate.app.task.TaskCard.ReportRow;
import secreate.app.task.TaskCard.Status;
import secreate.app.task.TaskPage.Cursor;

import java.util.Objects;
import java.util.UUID;

@Service
class TaskService {
    private static final String REGISTRY = "tasks";
    private static final String REPORT = "completed-tasks";
    private static final String OPERATOR_REGISTRY = "operator-tasks";

    private final TaskRepository tasks;

    TaskService(TaskRepository tasks) {
        this.tasks = tasks;
    }

    @Transactional
    public Creation create(String ownerId, TaskSubmission.Validated submission) {
        var insertedId = tasks.insert(ownerId, submission.key(), submission.inputs());
        if (insertedId.isPresent()) {
            long taskId = insertedId.get();
            tasks.scheduleFirstDelivery(taskId);
            tasks.recordCreation(taskId, ownerId);
            return new Creation(card(ownerId, taskId), true);
        }

        // A separate READ COMMITTED statement can see the row inserted by the winning transaction.
        TaskCard existing = tasks.findByKey(ownerId, submission.key()).orElseThrow();
        if (!existing.inputs().equals(submission.inputs())) {
            throw new ApiException(HttpStatus.CONFLICT, new ApiError("IDEMPOTENCY_CONFLICT",
                    "С этой отправкой уже связано задание с другими вводными.", null, existing.taskId()));
        }
        return new Creation(existing, false);
    }

    TaskCard card(String ownerId, long taskId) {
        if (taskId <= 0) {
            throw ApiException.invalidRequest("Укажите положительный номер задания.");
        }
        return tasks.findById(ownerId, taskId).orElseThrow(() ->
                new ApiException(HttpStatus.NOT_FOUND, "TASK_NOT_FOUND", "Задание не найдено."));
    }

    TaskPage<TaskCard> registry(String ownerId, Status status, String token, int limit) {
        validateLimit(limit);
        String filter = status == null ? null : status.name();
        Cursor cursor = Cursor.decode(token, REGISTRY, ownerId, filter);
        return TaskPage.from(tasks.registry(ownerId, status, cursor, limit + 1), limit,
                item -> new Cursor(REGISTRY, ownerId, filter, item.createdAt(), item.taskId()));
    }

    TaskPage<ReportRow> report(String ownerId, String token, int limit) {
        validateLimit(limit);
        Cursor cursor = Cursor.decode(token, REPORT, ownerId, null);
        return TaskPage.from(tasks.report(ownerId, cursor, limit + 1), limit,
                item -> new Cursor(REPORT, ownerId, null, item.result().executedAt(), item.taskId()));
    }

    TaskPage<OperatorRow> operatorRegistry(String operatorId, Status status, Long taskId,
                                          UUID operationId, String token, int limit) {
        validateLimit(limit);
        if (taskId != null && (taskId <= 0 || operationId != null)) {
            throw ApiException.invalidRequest("Укажите положительный номер задания или UUID операции.");
        }
        String filter = String.join(":", Objects.toString(status, ""),
                Objects.toString(taskId, ""), Objects.toString(operationId, ""));
        Cursor cursor = Cursor.decode(token, OPERATOR_REGISTRY, operatorId, filter);
        return TaskPage.from(tasks.operatorRegistry(status, taskId, operationId, cursor, limit + 1), limit,
                item -> new Cursor(OPERATOR_REGISTRY, operatorId, filter, item.createdAt(), item.taskId()));
    }

    private static void validateLimit(int limit) {
        if (limit < 1 || limit > 100) {
            throw ApiException.invalidRequest("Размер страницы должен быть от 1 до 100.");
        }
    }

    record Creation(TaskCard card, boolean created) {}
}
