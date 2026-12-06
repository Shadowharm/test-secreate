package secreate.app.task;

import io.swagger.v3.oas.annotations.media.Schema;
import secreate.app.api.ApiException;

import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

public record TaskPage<T>(List<T> items, @Schema(nullable = true) String nextCursor) {
    static <T> TaskPage<T> from(List<T> rows, int limit, Function<T, Cursor> cursorFor) {
        List<T> page = rows.size() > limit ? rows.subList(0, limit) : rows;
        String nextCursor = rows.size() > limit ? cursorFor.apply(page.getLast()).encode() : null;
        return new TaskPage<>(page, nextCursor);
    }

    record Cursor(String view, String ownerId, String filter, Instant time, long taskId) {
        static Cursor decode(String token, String view, String ownerId, String filter) {
            if (token == null) {
                return null;
            }
            if (token.isEmpty() || token.length() > 512) {
                throw invalidCursor();
            }
            try {
                String[] parts = new String(Base64.getUrlDecoder().decode(token), StandardCharsets.UTF_8)
                        .split("\\n", -1);
                if (parts.length == 5 && parts[0].equals(view) && parts[1].equals(ownerId)
                        && parts[2].equals(Objects.toString(filter, ""))) {
                    long taskId = Long.parseLong(parts[4]);
                    Instant time = Instant.parse(parts[3]);
                    int year = time.atOffset(ZoneOffset.UTC).getYear();
                    var cursor = new Cursor(view, ownerId, filter, time, taskId);
                    if (taskId > 0 && year >= 1 && year <= 9999 && cursor.encode().equals(token)) {
                        return cursor;
                    }
                }
            } catch (IllegalArgumentException | DateTimeException exception) {
                throw invalidCursor();
            }
            throw invalidCursor();
        }

        String encode() {
            String value = String.join("\n", view, ownerId, Objects.toString(filter, ""),
                    time.toString(), Long.toString(taskId));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
        }

        private static ApiException invalidCursor() {
            return ApiException.invalidRequest("Курсор не подходит для текущей выборки.");
        }
    }
}
