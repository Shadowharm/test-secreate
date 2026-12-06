package secreate.app.integration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import secreate.app.api.ApiException;

import java.time.Duration;
import java.util.UUID;

@Service
class ReconciliationService {
    private static final Logger log = LoggerFactory.getLogger(ReconciliationService.class);
    private final ExchangeService exchange;
    private final EmulatorClient emulator;
    private final Duration lease;

    ReconciliationService(ExchangeService exchange, EmulatorClient emulator,
                          @Value("${secreate.integration.attempt-lease}") Duration lease) {
        this.exchange = exchange;
        this.emulator = emulator;
        this.lease = lease;
    }

    ReconciliationStore.Reconciliation manual(UUID operationId, String actorId) {
        try {
            return reconcile(exchange.startManualReconciliation(operationId, actorId, lease));
        } catch (DataAccessException | TransactionException ex) {
            log.warn("Не удалось сохранить сверку операции {}", operationId, ex);
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE",
                    "Не удалось сохранить сверку. Повторите запрос позже.");
        }
    }

    void automatic() {
        var run = exchange.startAutoReconciliation(lease);
        if (run != null) {
            reconcile(run);
        }
    }

    private ReconciliationStore.Reconciliation reconcile(ReconciliationStore.Run run) {
        var reply = emulator.get(run.operationId());
        try {
            return exchange.finishReconciliation(run, reply);
        } finally {
            if (reply.interrupted()) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
