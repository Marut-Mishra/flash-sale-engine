# Flash-Sale Reservation Engine

Sell a fixed number of units to many buyers at once, **without ever overselling**. Java 21 / Spring Boot 3 / PostgreSQL.

> Status: **slice 1 of 4**: reservation core, three stock-locking strategies, hold expiry, concurrency tests.
> Next: Redis pre-check, k6 flash-sale benchmark, observability.

## The problem

At 10:00:00, 100 limited sneakers go on sale and 10,000 people press **Buy**. The naive approach
(`read stock → if > 0 → write stock − 1`) lets two buyers read `1` at the same moment, and both get the last pair.
This project is about the ways to make that impossible, and what each one costs.

## Flow

```
 POST /reservations ─▶ take stock + insert HELD reservation   (one transaction)
                          │
          ┌───────────────┼──────────────────────┐
          ▼               ▼                      ▼
   POST …/confirm    POST …/cancel        hold deadline passes
   (payment ok)      (buyer gives up)     (sweeper, every 1s)
          │               │                      │
      CONFIRMED       CANCELLED               EXPIRED
                      stock returned          stock returned
```

## Three locking strategies, one interface

| Strategy | How it takes stock | Cost under contention |
|---|---|---|
| `ATOMIC` | `UPDATE inventory SET available = available - :q WHERE sku = :s AND available >= :q`, then check `rows == 1` | One statement; row lock held only for the UPDATE. No retries. |
| `PESSIMISTIC` | `SELECT … FOR UPDATE`, check, decrement | Buyers queue on the row lock and each one holds a DB connection while waiting |
| `OPTIMISTIC` | Read with `@Version`, decrement, `UPDATE … WHERE version = :v` | No waiting, but losers retry (bounded, with jitter); under heavy contention some give up with `503 CONTENTION` |

Choose one with `STOCK_STRATEGY`, or per request with `?strategy=…` so a benchmark can compare them on one deployment.

## Correctness, layer by layer

| Guarantee | Enforced by |
|---|---|
| Never oversell | Each strategy, **and** `CHECK (available >= 0)` as a database backstop |
| Taking stock and creating the reservation are all-or-nothing | One transaction; any failure rolls the decrement back |
| One live reservation per user per SKU (bots, double-clicks) | Partial unique index `(sku, user_id) WHERE status IN ('HELD','CONFIRMED')` |
| A retried request doesn't take stock twice | `Idempotency-Key` header with a unique column; a concurrent duplicate gets the winner's reservation |
| A buyer can't pay after their hold expired | `confirm` is `UPDATE … WHERE status='HELD' AND expires_at > now()`; it re-checks after the sweeper's lock is released |
| Abandoned holds return to stock | Expiry sweeper with `FOR UPDATE SKIP LOCKED`, safe to run on every node |
| Stock is conserved | Tests assert `available + held + confirmed == total` after every scenario |

## API

```
POST /api/v1/inventory                      {"sku","name","total"}
GET  /api/v1/inventory/{sku}
POST /api/v1/reservations[?strategy=…]      {"sku","userId","quantity"}   + optional Idempotency-Key header
       201 held · 200 idempotent replay · 409 SOLD_OUT / ALREADY_RESERVED · 503 CONTENTION (Retry-After: 1)
GET  /api/v1/reservations/{id}
POST /api/v1/reservations/{id}/confirm      409 if expired or not HELD
POST /api/v1/reservations/{id}/cancel
```

## Run locally

```bash
docker compose up -d
mvn spring-boot:run                 # http://localhost:19080
```
```bash
curl -X POST localhost:19080/api/v1/inventory -H 'Content-Type: application/json' \
  -d '{"sku":"SNEAKER-01","name":"Limited sneaker","total":100}'
curl -X POST localhost:19080/api/v1/reservations -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: checkout-42' -d '{"sku":"SNEAKER-01","userId":"alice","quantity":1}'
```

## Tests

`mvn test` (needs Docker; uses Testcontainers):

- **400 buyers on 32 threads race for 100 units, run once per strategy.** No oversell, ever. `ATOMIC` and
  `PESSIMISTIC` sell out exactly; `OPTIMISTIC` reports any give-ups as `CONTENTION`. Timings print per strategy.
- A duplicate user is rejected and the rolled-back unit goes back to stock.
- An idempotent retry returns the original hold and charges stock once.
- Confirm inside the window; double confirm rejected; confirm after expiry rejected.
- Cancel returns stock immediately.
- **Expiry racing 200 new buyers:** stock is still conserved.

## Roadmap

- [x] **Slice 1**: reservation core, 3 locking strategies, idempotency, per-user limit, expiry, concurrency tests
- [ ] **Slice 2**: Redis pre-check (reject sold-out buyers without touching Postgres), with a reconciliation job
- [ ] **Slice 3**: k6 flash-sale benchmark comparing strategies; Prometheus/Grafana; results in `loadtest/RESULTS.md`
- [ ] **Slice 4**: payment saga (hold → pay → confirm, with a compensating cancel) and an outbox for order events
