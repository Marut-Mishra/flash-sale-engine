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
| 1 | 20,000 / 200 / 1,000 | ATOMIC | | | | | | | |
| 1 | 20,000 / 200 / 1,000 | PESSIMISTIC | | | | | | | |
| 1 | 20,000 / 200 / 1,000 | OPTIMISTIC | | | | | | | |

## Observations

_Which strategy won, and why? Where did the time go (DB connection waits for PESSIMISTIC, retries for
OPTIMISTIC)? What happens after the sale sells out, when every request is a cheap "sold out"?_
