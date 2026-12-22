package dev.marut.flashsale.reservation;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;

@Component
@ConditionalOnProperty(name = "flashsale.expiry.enabled", havingValue = "true", matchIfMissing = true)
public class ExpiryLoop {

    private static final Logger log = LoggerFactory.getLogger(ExpiryLoop.class);
    private final ExpiryService expiry;

    public ExpiryLoop(ExpiryService expiry) {
        this.expiry = expiry;
    }

    @Scheduled(fixedDelayString = "${flashsale.expiry.poll-interval-ms:1000}")
    public void tick() {
        try {
            int n;
            do {
                n = expiry.expireBatch(Instant.now());
                if (n > 0) log.info("Expired {} hold(s), stock returned", n);
            } while (n == ExpiryService.BATCH);
        } catch (Exception e) {
            log.error("Expiry sweep failed; will retry next tick", e);
        }
    }
}
