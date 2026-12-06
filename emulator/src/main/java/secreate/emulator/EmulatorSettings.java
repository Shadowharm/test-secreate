package secreate.emulator;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.net.URI;
import java.time.Duration;

@ConfigurationProperties("secreate.emulator")
record EmulatorSettings(
        String inboundToken,
        URI eventsUrl,
        String eventsToken,
        Duration executionDelay,
        Duration lostResponseTimeout,
        Duration notificationDelay,
        Duration connectTimeout,
        Duration requestTimeout,
        Duration notificationLease,
        Duration firstRetryDelay,
        Duration secondRetryDelay
) {}
