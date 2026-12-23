# Flash-Sale Reservation Engine

Sell a fixed number of units to many buyers at once, **without ever overselling**. Java 21 / Spring Boot 3 / PostgreSQL.

> Status: **complete (4/4 slices)**: reservation core, three stock-locking strategies, hold expiry, a Redis stock
> gate, a k6 flash-sale benchmark with Prometheus/Grafana, and checkout as a payment saga with a transactional outbox.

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

## Redis stock gate

In a flash sale almost every request is a "sold out" answer: in the slice-1 benchmark, 19,000 of 20,000 requests were.
Without a gate, each of those still costs two Postgres queries and a pooled connection.

```
 buyer ─▶ Redis Lua: GET stock:{sku}; if < qty → SOLD OUT (no DB)   ◀─ most traffic ends here
                     else DECRBY
                │
                ▼
          Postgres (strategy + reservation insert) ── refuses? ──▶ INCRBY back to Redis
```

**Postgres stays the source of truth; Redis is only an admission filter.**

| Failure | Effect | Why it's safe |
|---|---|---|
| Counter too **high** | Extra buyers reach Postgres | Postgres rejects them, so never an oversell |
| Counter too **low** (lost release, race) | Temporary undersell | A reconciler copies `available` from Postgres every 5 s |
| Redis **down** or key missing | Fail open: every request goes to Postgres | Same behaviour as slice 1, just slower (200 ms Redis timeout) |
| Hold cancelled or expired | Units return to Redis **after** the DB commit | `TransactionSynchronization.afterCommit`, so Redis never runs ahead of Postgres |

Switch it per request with `?gate=false`, or globally with `REDIS_GATE=false`.

## Checkout saga

Paying is a call to a third party, so it can't sit inside a database transaction. Holding row locks and a pooled
connection open while a provider responds is how a slow payment API takes the whole database down with it.
Checkout is therefore three local steps, with compensation when a later step fails:

```
 1. tx   lock reservation → create order PAYMENT_PENDING (one per reservation) → outbox: OrderCreated
 2. ──   charge provider with the order's paymentRef            (idempotent: same ref never charges twice)
 3. tx   settle ──┬── SUCCEEDED + hold still HELD  → confirm hold, order PAID          → OrderPaid
                  ├── SUCCEEDED + hold already ended → REFUND_REQUIRED → refund → REFUNDED → OrderRefunded
                  ├── DECLINED                     → order FAILED, cancel hold (stock back) → OrderFailed
                  └── UNKNOWN (timeout)            → stays PAYMENT_PENDING; recovery re-asks the provider
```

| Failure | What happens |
|---|---|
| Double-clicked "Pay" (10 concurrent checkouts) | One order (unique `reservation_id`), **one charge**, all ten callers get the same order |
| Provider times out | Order stays `PAYMENT_PENDING`; recovery re-sends the **same paymentRef** every 2 s, so the provider returns the first outcome instead of charging again |
| Process crashes between steps 1 and 3 | Same as a timeout: recovery finishes it |
| Payment declined | Compensation: the hold is cancelled and the unit goes back on sale (Postgres and the Redis gate) |
| Charged, but the hold expired meanwhile | The unit was already resold, so **refund**; never confirm a hold that has ended |
| Duplicate or late provider answers | `settle` only acts on a `PAYMENT_PENDING` order (row lock and status guard) |

Order events (`OrderCreated`, `OrderPaid`, `OrderFailed`, `OrderRefundRequired`, `OrderRefunded`) are written to an
**outbox table in the same transaction** as the order change, then relayed with `SKIP LOCKED` (at-least-once; logged
here, Kafka in production). The payment provider is simulated: `PAYMENT_DECLINE_RATE`, `PAYMENT_TIMEOUT_RATE` and
`PAYMENT_LATENCY_MS` exercise every path.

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
GET  /api/v1/inventory/{sku}/stats          available / held / confirmed, plus oversold and conserved flags
POST /api/v1/reservations[?strategy=…&gate=…] {"sku","userId","quantity"}   + optional Idempotency-Key header
       201 held · 200 idempotent replay · 409 SOLD_OUT / ALREADY_RESERVED · 503 CONTENTION (Retry-After: 1)
GET  /api/v1/reservations/{id}
POST /api/v1/reservations/{id}/confirm      409 if expired or not HELD
POST /api/v1/reservations/{id}/cancel
POST /api/v1/reservations/{id}/checkout     200 PAID · 202 PAYMENT_PENDING (poll) · 402 FAILED   (idempotent)
GET  /api/v1/orders/{id}
GET  /api/v1/orders/{id}/events             the order's outbox history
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

## Benchmark

`docker compose up -d` also starts **Prometheus** (`:9091`) and **Grafana** (`:3001`, no login), with a provisioned
*Flash-Sale Reservation Engine* dashboard: outcomes and p95/p99 latency per strategy, optimistic-conflict rate, and
DB connections waiting.

```powershell
mvn spring-boot:run                                              # terminal 1
powershell -ExecutionPolicy Bypass -File loadtest\run-all.ps1              # all three strategies, gate on
powershell -ExecutionPolicy Bypass -File loadtest\run-all.ps1 -Compare     # ATOMIC with the gate off vs on
```

Each run creates its own SKU, so 20,000 buyers (200 at a time) race for 1,000 units. Afterwards the script reads the
database's own numbers and **fails the run if anything was oversold or stock isn't conserved**. It then prints one
comparison table across the three strategies. Results go in [`loadtest/RESULTS.md`](loadtest/RESULTS.md).

## Tests

`mvn test` (needs Docker; uses Testcontainers):

- **400 buyers on 32 threads race for 100 units, run once per strategy.** No oversell, ever. `ATOMIC` and
  `PESSIMISTIC` sell out exactly; `OPTIMISTIC` reports any give-ups as `CONTENTION`. Timings print per strategy.
- A duplicate user is rejected and the rolled-back unit goes back to stock.
- An idempotent retry returns the original hold and charges stock once.
- Confirm inside the window; double confirm rejected; confirm after expiry rejected.
- Cancel returns stock immediately.
- **Expiry racing 200 new buyers:** stock is still conserved.
- **Gate:** with 10 units and 100 buyers, exactly 90 are rejected by Redis without reaching Postgres; the Redis counter equals
  Postgres `available` after every concurrency test; units return to Redis when Postgres refuses a buyer, on cancel and
  on expiry; a missing counter fails open; the reconciler heals drift; the gate can be bypassed per request.
- **Saga:** happy path; a decline releases the hold; a lost response is settled by recovery without re-charging;
  a lost decline is compensated; **charged after the hold expired leads to a refund and the unit is not sold twice**;
  checkout is idempotent; 10 concurrent checkouts of one hold produce one order and one charge; ended holds can't
  be checked out; the outbox relay publishes every event exactly once.

## Roadmap

- [x] **Slice 1**: reservation core, 3 locking strategies, idempotency, per-user limit, expiry, concurrency tests
- [x] **Slice 2**: Redis stock gate (Lua check-and-decrement), fail-open, release on refusal/cancel/expiry, reconciler
- [x] **Slice 3**: k6 flash-sale benchmark comparing strategies, with an oversell check from the DB; Prometheus/Grafana dashboard
- [x] **Slice 4**: checkout saga (payment outside transactions, compensation, refunds, recovery) and transactional outbox
