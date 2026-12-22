package dev.marut.flashsale.strategy;

/**
 * One way of taking units from a SKU under contention. Always runs inside the caller's transaction,
 * so the decrement and the reservation insert commit or roll back together.
 */
public interface StockStrategy {

    enum Take { TAKEN, SOLD_OUT, NOT_FOUND }

    StrategyType type();

    Take take(String sku, int quantity);
}
