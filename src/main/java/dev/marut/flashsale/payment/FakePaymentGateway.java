package dev.marut.flashsale.payment;

import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * In-memory stand-in for a payment provider, with the properties that matter:
 *  - idempotent on paymentRef (the outcome is decided once, on the first call)
 *  - can decline, or "time out": decide an outcome but lose the response (returns UNKNOWN once)
 * Rates come from config for load tests; tests script exact outcomes with {@link #script}.
 */
@Component
public class FakePaymentGateway implements PaymentGateway {

    public enum Scripted { SUCCEED, DECLINE, TIMEOUT_THEN_SUCCEED, TIMEOUT_THEN_DECLINE }

    private record Decision(Status outcome, boolean loseFirstResponse, AtomicBoolean responseLost) { }

    private final PaymentProperties props;
    private final Map<String, Decision> decisions = new ConcurrentHashMap<>();
    private final Set<String> refunds = ConcurrentHashMap.newKeySet();
    private final Queue<Scripted> script = new ConcurrentLinkedQueue<>();
    private final AtomicInteger charges = new AtomicInteger();

    public FakePaymentGateway(PaymentProperties props) {
        this.props = props;
    }

    @Override
    public Status charge(String paymentRef, long amountPaise) {
        sleep(props.latencyMs());
        Decision d = decisions.computeIfAbsent(paymentRef, ref -> {
            charges.incrementAndGet();             // money actually moves exactly once per ref
            return decide();
        });
        if (d.loseFirstResponse() && d.responseLost().compareAndSet(false, true)) return Status.UNKNOWN;
        return d.outcome();
    }

    @Override
    public void refund(String paymentRef) {
        sleep(props.latencyMs());
        if (decisions.containsKey(paymentRef)) refunds.add(paymentRef);
    }

    private Decision decide() {
        Scripted s = script.poll();
        if (s != null) {
            return switch (s) {
                case SUCCEED -> new Decision(Status.SUCCEEDED, false, new AtomicBoolean());
                case DECLINE -> new Decision(Status.DECLINED, false, new AtomicBoolean());
                case TIMEOUT_THEN_SUCCEED -> new Decision(Status.SUCCEEDED, true, new AtomicBoolean());
                case TIMEOUT_THEN_DECLINE -> new Decision(Status.DECLINED, true, new AtomicBoolean());
            };
        }
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        Status outcome = rnd.nextDouble() < props.declineRate() ? Status.DECLINED : Status.SUCCEEDED;
        return new Decision(outcome, rnd.nextDouble() < props.timeoutRate(), new AtomicBoolean());
    }

    private static void sleep(long ms) {
        if (ms <= 0) return;
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    // ---- test hooks ----
    public void script(Scripted... outcomes) { for (Scripted o : outcomes) script.add(o); }
    public int totalCharges() { return charges.get(); }
    public boolean isRefunded(String paymentRef) { return refunds.contains(paymentRef); }
}
