package dev.marut.flashsale.payment;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

@ConfigurationProperties(prefix = "flashsale.payment")
public record PaymentProperties(double declineRate, double timeoutRate, long latencyMs, Duration pendingGrace) {
    public PaymentProperties {
        if (pendingGrace == null) pendingGrace = Duration.ofSeconds(10);
    }
}
