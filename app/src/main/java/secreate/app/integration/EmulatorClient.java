package secreate.app.integration;

import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Component
class EmulatorClient {
    private final JsonMapper json;
    private final URI emulator;
    private final String token;
    private final Duration timeout;
    private final HttpClient http;

    EmulatorClient(JsonMapper json,
                   @Value("${secreate.integration.emulator-url}") URI emulator,
                   @Value("${secreate.integration.outbound-token}") String token,
                   @Value("${secreate.integration.connect-timeout}") Duration connectTimeout,
                   @Value("${secreate.integration.request-timeout}") Duration timeout,
                   @Value("${secreate.integration.attempt-lease}") Duration lease,
                   @Value("${secreate.integration.delivery-enabled}") boolean workerEnabled) {
        if (lease.compareTo(timeout) <= 0 || (workerEnabled && token.isBlank())) {
            throw new IllegalArgumentException("Для доставки нужен токен и срок попытки больше тайм-аута HTTP.");
        }
        this.json = json;
        this.emulator = emulator;
        this.token = token;
        this.timeout = timeout;
        this.http = HttpClient.newBuilder().connectTimeout(connectTimeout).build();
    }

    private record Submission(int contractVersion, ExternalState.Inputs inputs) {}

    enum Failure { HTTP_TIMEOUT, NETWORK_ERROR, REQUEST_INTERRUPTED }

    record Reply(int status, byte[] body, Failure failure) {
        static Reply failed(Failure failure) {
            return new Reply(0, null, failure);
        }

        boolean interrupted() {
            return failure == Failure.REQUEST_INTERRUPTED;
        }
    }

    Reply put(ExchangeStore.Delivery delivery) {
        var task = delivery.task();
        var request = request(task.operationId())
                .header("Content-Type", "application/json")
                .header("X-Attempt-Id", delivery.attemptId().toString())
                .PUT(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(new Submission(1, task.inputs()))))
                .build();
        return send(request);
    }

    Reply get(UUID operationId) {
        return send(request(operationId).GET().build());
    }

    private HttpRequest.Builder request(UUID operationId) {
        return HttpRequest.newBuilder(emulator.resolve("/api/integration/v1/operations/" + operationId))
                .header("Authorization", "Bearer " + token)
                .timeout(timeout);
    }

    private Reply send(HttpRequest request) {
        var pending = http.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray());
        try {
            var response = pending.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            return new Reply(response.statusCode(), response.body(), null);
        } catch (TimeoutException ex) {
            pending.cancel(true);
            return Reply.failed(Failure.HTTP_TIMEOUT);
        } catch (ExecutionException ex) {
            return Reply.failed(ex.getCause() instanceof HttpTimeoutException ? Failure.HTTP_TIMEOUT : Failure.NETWORK_ERROR);
        } catch (InterruptedException ex) {
            pending.cancel(true);
            return Reply.failed(Failure.REQUEST_INTERRUPTED);
        }
    }

    @PreDestroy
    void close() {
        http.close();
    }
}
