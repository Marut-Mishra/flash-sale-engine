package dev.marut.flashsale.strategy;

public enum StrategyType {
    /** One conditional UPDATE. No read-modify-write, no retries. */
    ATOMIC,
    /** SELECT ... FOR UPDATE, then decrement. Buyers queue on the row lock. */
    PESSIMISTIC,
    /** Read with @Version, decrement, write; a concurrent writer makes the write fail and the caller retries. */
    OPTIMISTIC
}
