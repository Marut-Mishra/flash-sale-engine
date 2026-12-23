package dev.marut.flashsale.outbox;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public class LoggingEventPublisher implements EventPublisher {

    private static final Logger log = LoggerFactory.getLogger("order-events");

    @Override
    public void publish(OutboxEvent e) {
        log.info("{} {} {}", e.getType(), e.getAggregateId(), e.getPayload());
    }
}
