package dev.marut.flashsale.gate;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;

/**
 * A Redis counter per SKU that turns sold-out buyers away before they reach Postgres.
 *
 * Postgres stays the source of truth; Redis is only an admission filter:
 *  - Redis lets too many through (counter too high)  → Postgres rejects the extras. Never an oversell.
 *  - Redis lets too few through (counter too low)    → temporary undersell, fixed by the reconciler.
 *  - Redis is down or the key is missing             → fail open: every request goes to Postgres.
 */
@Component
public class StockGate {

    public enum Decision {
        RESERVED,  // counter decremented; must be released if the DB doesn't take the stock
        UNGATED,   // no counter (cold key) or Redis unavailable; DB decides alone
        REJECTED   // counter says sold out; DB never touched
    }

    private static final Logger log = LoggerFactory.getLogger(StockGate.class);

    /** Check-and-decrement in one atomic step: Redis runs Lua scripts single-threaded. */
    private static final DefaultRedisScript<Long> TRY_TAKE = new DefaultRedisScript<>("""
            local v = redis.call('GET', KEYS[1])
            if not v then return -2 end
            if tonumber(v) < tonumber(ARGV[1]) then return -1 end
            return redis.call('DECRBY', KEYS[1], ARGV[1])
            """, Long.class);

    private final StringRedisTemplate redis;
    private final MeterRegistry metrics;

    public StockGate(StringRedisTemplate redis, MeterRegistry metrics) {
        this.redis = redis;
        this.metrics = metrics;
    }

    static String key(String sku) { return "stock:" + sku; }

    public Decision tryTake(String sku, int quantity) {
        try {
            Long r = redis.execute(TRY_TAKE, List.of(key(sku)), String.valueOf(quantity));
            Decision d = r == null || r == -2 ? Decision.UNGATED : r == -1 ? Decision.REJECTED : Decision.RESERVED;
            metrics.counter("flashsale.gate", "decision", d.name().toLowerCase()).increment();
            return d;
        } catch (DataAccessException e) {
            metrics.counter("flashsale.gate", "decision", "redis_error").increment();
            log.warn("Redis gate unavailable, failing open: {}", e.getMessage());
            return Decision.UNGATED;
        }
    }

    /** Give units back to the counter (DB didn't take them, or a hold ended). Best effort. */
    public void release(String sku, int quantity) {
        try {
            if (Boolean.TRUE.equals(redis.hasKey(key(sku)))) {
                redis.opsForValue().increment(key(sku), quantity);
            }
        } catch (DataAccessException e) {
            log.warn("Redis release failed for {} (reconciler will correct it): {}", sku, e.getMessage());
        }
    }

    /** Release only once the DB transaction that returned the stock has committed. */
    public void releaseAfterCommit(String sku, int quantity) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { release(sku, quantity); }
            });
        } else {
            release(sku, quantity);
        }
    }

    /** Overwrite the counter with the DB's value (new SKU, or reconciliation). */
    public void set(String sku, int available) {
        try {
            redis.opsForValue().set(key(sku), String.valueOf(available));
        } catch (DataAccessException e) {
            log.warn("Redis set failed for {}: {}", sku, e.getMessage());
        }
    }

    public Integer peek(String sku) {
        String v = redis.opsForValue().get(key(sku));
        return v == null ? null : Integer.valueOf(v);
    }
}
