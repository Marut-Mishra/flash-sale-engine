# Flash-sale benchmark results

Only numbers from real runs go here. Each run records the machine and the exact command, so anyone can reproduce it.
After every run, the benchmark checks the database itself (`GET /api/v1/inventory/{sku}/stats`) and **fails
the run** if a single unit was oversold or stock is not conserved.

## Environment

| | |
|---|---|
| Machine | _CPU, RAM_ |
| Docker Desktop | _version, memory limit_ |
| Postgres | 16, single node in Docker |
| App | 1 instance, Hikari pool 20, Tomcat 200 threads |

## Runs

Command: `powershell -ExecutionPolicy Bypass -File loadtest\run-all.ps1 -Buyers <B> -Vus <V> -Stock <S>`

| # | Buyers / concurrent / units | Strategy | Held | Sold-out | Contention | Req/s | Hold p50 / p95 / p99 (ms) | Sold out after (ms) | Oversold |
|---|---|---|---|---|---|---|---|---|---|
| 1 | 20,000 / 200 / 1,000 | ATOMIC | 1000 | 19000 | 0 | 685 | 152 / 1399 / 2774 | 12704 | 0 |
| 1 | 20,000 / 200 / 1,000 | PESSIMISTIC | 1000 | 19000 | 0 | 142 | 1344 / 2112 / 3074 | 13564 | 0 |
| 1 | 20,000 / 200 / 1,000 | OPTIMISTIC | 1000 | 18842 | 150 | 331 | 96 / 1296 / 6031 | 20399 | 0 (8 client TCP connect timeouts) |

## Redis gate: before / after

Command: `powershell -ExecutionPolicy Bypass -File loadtest\run-all.ps1 -Compare` (ATOMIC, 20,000 buyers, 200 concurrent, 1,000 units)

| # | Gate | Held | Sold-out | Req/s | Hold p50 / p95 / p99 (ms) | Sold out after (ms) | Oversold |
|---|---|---|---|---|---|---|---|
| 2a | off | 1000 | 19000 | 753 | 145 / 1143 / 2660 | 11621 | 0 (warm-up) |
| 2b | on | 1000 | 19000 | 704 | 161 / 1605 / 2759 | 13321 | 0 (warm-up) |
| 2c | on | 1000 | 19000 | 1152 | 119 / 777 / 1373 | 6534 | 0 |
| 2d | off | 1000 | 19000 | 935 | 151 / 676 / 1305 | 6185 | 0 |
| 2e | off | 1000 | 19000 | 952 | 147 / 635 / 1538 | 6832 | 0 |
| 2f | on | 1000 | 19000 | 988 | 127 / 679 / 1399 | 6355 | 0 |
**Gate verdict: no measurable gain at this scale.** Excluding the warm-up pair: gate off 944 req/s, p95 656 ms;
gate on 1,070 req/s, p95 728 ms. That is within run-to-run noise (about ±15% between identical configs).
With the gate on, 95% of requests never touch Postgres and latency barely moved, so a local Postgres was not the
bottleneck at about 1k req/s. HTTP handling and the k6 → Docker Desktop → Windows network path were. The gate's
value is in protecting a shared or remote database at higher load, which a single laptop cannot reproduce.
The first comparison (without keep-alive) was invalid: Tomcat closed connections every 100 requests, and the second
run in each sequence hit client `dial` timeouts. Fixed with `max-keep-alive-requests: -1`, alternated order, repeats.

## Observations

- **No oversell in any run.** The DB ground truth after each run showed `oversold: false, conserved: true` (60,000 buyers in total).
- **ATOMIC: 4.8x the throughput of PESSIMISTIC** (685 vs 142 req/s). With PESSIMISTIC, about 180 requests waited for one of the
  20 Hikari connections throughout the run, because each buyer holds its connection while queued on the row lock.
- **OPTIMISTIC has a good median (96 ms) and a bad tail (p99 6 s).** On a single hot row, version conflicts peaked at about 80/s;
  150 buyers exhausted 10 retries (`503 CONTENTION`) and sell-out took 60% longer than ATOMIC. The 8 k6 errors were client-side
  TCP connect timeouts through Docker Desktop during the retry storm; DB state was correct.
- **Next bottleneck:** 95% of requests (19,000/20,000) are sold-out answers, yet each still costs 2 DB queries and a pooled
  connection, which pushes even ATOMIC's p95 to 1.4 s. Slice 2 adds a Redis stock pre-check to answer those without Postgres.