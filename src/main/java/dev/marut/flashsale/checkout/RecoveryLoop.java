package dev.marut.flashsale.checkout;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;

@Component
@ConditionalOnProperty(name = "flashsale.payment.recovery-enabled", havingValue = "true", matchIfMissing = true)
public class RecoveryLoop {

    private static final Logger log = LoggerFactory.getLogger(RecoveryLoop.class);
    private final CheckoutService checkout;

    public RecoveryLoop(CheckoutService checkout) {
        this.checkout = checkout;
    }

    @Scheduled(fixedDelayString = "${flashsale.payment.recovery-interval-ms:2000}")
    public void tick() {
        try {
            int n = checkout.recoverBatch(Instant.now());
            if (n > 0) log.info("Recovery looked at {} unsettled order(s)", n);
        } catch (Exception e) {
            log.warn("Payment recovery failed, will retry: {}", e.getMessage());
        }
    }
}
