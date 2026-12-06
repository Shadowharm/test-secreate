package secreate.emulator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import secreate.emulator.Notifications.Outcome;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;

@Component
class EmulatorWorkers {
    private static final Logger LOG = LoggerFactory.getLogger(EmulatorWorkers.class);
    private final EmulatorSettings settings;
    private final Operations operations;
    private final Notifications notifications;
    private final JsonMapper json;
    private final HttpClient http;

    EmulatorWorkers(EmulatorSettings settings, Operations operations, Notifications notifications, JsonMapper json) {
        this.settings = settings;
        this.operations = operations;
        this.notifications = notifications;
        this.json = json;
        this.http = HttpClient.newBuilder().connectTimeout(settings.connectTimeout()).build();
    }

    @Scheduled(fixedDelayString = "${secreate.emulator.execution-poll}")
    void execute() {
        for (int count = 0; count < 20; count++) {
            if (!operations.executeNext()) {
                return;
            }
        }
    }

    @Scheduled(fixedDelayString = "${secreate.emulator.notification-poll}")
    void notifyRecipient() {
        var pending = notifications.claim();
        if (pending.isEmpty()) {
            return;
        }

        var delivery = pending.get();
        OperationState state = operations.find(delivery.operationId());
        Outcome outcome = send(state);
        notifications.finish(delivery, outcome);
        LOG.info("Notification operationId={} attempt={} outcome={}",
                delivery.operationId(), delivery.attemptsStarted(), outcome.code());
    }

    private Outcome send(OperationState state) {
        var request = HttpRequest.newBuilder(settings.eventsUrl())
                .timeout(settings.requestTimeout())
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + settings.eventsToken())
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(state)))
                .build();

        try {
            var response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (var body = response.body()) {
                return Outcome.http(response.statusCode());
            }
        } catch (HttpTimeoutException exception) {
            return Outcome.temporary("HTTP_TIMEOUT");
        } catch (IOException exception) {
            return Outcome.temporary("NETWORK_ERROR");
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return Outcome.temporary("DELIVERY_INTERRUPTED");
        }
    }
}
