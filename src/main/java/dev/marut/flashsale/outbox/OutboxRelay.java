package dev.marut.flashsale.outbox;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Component
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);
    static final int BATCH = 100;

    private final OutboxRepository outbox;
    private final EventPublisher publisher;

    public OutboxRelay(OutboxRepository outbox, EventPublisher publisher, MeterRegistry metrics) {
        this.outbox = outbox;
        this.publisher = publisher;
        Gauge.builder("flashsale.outbox.pending", outbox, OutboxRepository::countByPublishedAtIsNull).register(metrics);
    }

    /**
     * Publish a batch in order and mark it published. A publish failure aborts the batch; the rows
     * stay unpublished and are retried next tick (at-least-once). SKIP LOCKED makes it safe on N nodes.
     */
    @Transactional
    public int publishBatch() {
        List<OutboxEvent> batch = outbox.lockUnpublished(BATCH);
        for (OutboxEvent e : batch) {
            try {
                publisher.publish(e);
            } catch (Exception ex) {
                throw new IllegalStateException("Publish failed for outbox event " + e.getId(), ex);
            }
            e.markPublished();
        }
        return batch.size();
    }

    @Component
    @ConditionalOnProperty(name = "flashsale.outbox.enabled", havingValue = "true", matchIfMissing = true)
    static class Loop {
        private final OutboxRelay relay;
        Loop(OutboxRelay relay) { this.relay = relay; }

        @Scheduled(fixedDelayString = "${flashsale.outbox.poll-interval-ms:500}")
        public void tick() {
            try {
                while (relay.publishBatch() == BATCH) { /* drain */ }
            } catch (Exception e) {
                log.warn("Outbox relay failed, will retry: {}", e.getMessage());
            }
        }
    }
}
