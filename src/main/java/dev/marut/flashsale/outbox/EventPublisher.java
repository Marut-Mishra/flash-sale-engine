package dev.marut.flashsale.outbox;

/**
 * Where outbox events go. The default implementation logs them; in production this would be a Kafka
 * producer (see the distributed-job-scheduler project for that relay). Must be safe to call twice
 * for the same event: delivery is at-least-once.
 */
public interface EventPublisher {
    void publish(OutboxEvent event) throws Exception;
}
