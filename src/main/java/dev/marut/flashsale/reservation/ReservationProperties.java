package dev.marut.flashsale.reservation;

import dev.marut.flashsale.strategy.StrategyType;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

@ConfigurationProperties(prefix = "flashsale")
public record ReservationProperties(StrategyType strategy, Duration holdDuration, int optimisticMaxAttempts,
                                    Boolean redisGate) {
    public ReservationProperties {
        if (redisGate == null) redisGate = true;
        if (strategy == null) strategy = StrategyType.ATOMIC;
        if (holdDuration == null) holdDuration = Duration.ofMinutes(5);
        if (optimisticMaxAttempts <= 0) optimisticMaxAttempts = 10;
    }
}
