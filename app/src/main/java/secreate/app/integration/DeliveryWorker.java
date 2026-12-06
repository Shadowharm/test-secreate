package secreate.app.integration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;

@Component
@ConditionalOnProperty(name = "secreate.integration.delivery-enabled", havingValue = "true")
class DeliveryWorker {
    private final ExchangeService exchange;
    private final ReconciliationService reconciliation;
    private final EmulatorClient emulator;
    private final Duration lease;

    DeliveryWorker(ExchangeService exchange, ReconciliationService reconciliation, EmulatorClient emulator,
                   @Value("${secreate.integration.attempt-lease}") Duration lease) {
        this.exchange = exchange;
        this.reconciliation = reconciliation;
        this.emulator = emulator;
        this.lease = lease;
    }

    @Scheduled(fixedDelayString = "${secreate.integration.poll}")
    void poll() {
        exchange.recoverDelivery();
        exchange.recoverReconciliation();
        deliverNext();
        if (!Thread.currentThread().isInterrupted()) {
            reconciliation.automatic();
        }
    }

    private void deliverNext() {
        var delivery = exchange.claim(lease);
        if (delivery == null) {
            return;
        }
        var reply = emulator.put(delivery);
        try {
            if (reply.failure() == null) {
                exchange.finishResponse(delivery, reply.status(), reply.body());
            } else {
                var outcome = reply.failure() == EmulatorClient.Failure.NETWORK_ERROR
                        ? ExchangeService.Failure.TEMPORARY_FAILURE : ExchangeService.Failure.UNKNOWN;
                String reason = reply.interrupted() ? "DELIVERY_INTERRUPTED" : reply.failure().name();
                exchange.finishFailure(delivery, outcome, reason);
            }
        } finally {
            if (reply.interrupted()) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
