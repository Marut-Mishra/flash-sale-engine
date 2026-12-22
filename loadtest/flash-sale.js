// k6 flash-sale benchmark: BUYERS unique buyers race for STOCK units, VUS at a time.
// Each run creates its own SKU, so runs never interfere. After the burst, teardown reads the
// database's own numbers and FAILS the run if anything was oversold or stock is not conserved.
//
// One strategy:   docker run --rm -i -e STRATEGY=ATOMIC grafana/k6 run - < loadtest/flash-sale.js
// All three:      powershell -File loadtest/run-all.ps1
//
// Env vars (defaults in brackets):
//   BASE_URL [http://host.docker.internal:19080]  STRATEGY [ATOMIC|PESSIMISTIC|OPTIMISTIC]
//   STOCK [1000]  BUYERS [20000]  VUS [200]  CONFIRM_RATE [0.0: share of winners who also pay]
//   GATE [true: Redis stock pre-check on; false: Postgres only, as in slice 1]
//   OUT [unset: path for a JSON summary, e.g. /scripts/results/ATOMIC.json]

import http from 'k6/http';
import { check } from 'k6';
import { Counter, Trend } from 'k6/metrics';

const BASE = __ENV.BASE_URL || 'http://host.docker.internal:19080';
const STRATEGY = (__ENV.STRATEGY || 'ATOMIC').toUpperCase();
const STOCK = parseInt(__ENV.STOCK || '1000');
const BUYERS = parseInt(__ENV.BUYERS || '20000');
const VUS = parseInt(__ENV.VUS || '200');
const CONFIRM_RATE = parseFloat(__ENV.CONFIRM_RATE || '0');
const GATE = (__ENV.GATE || 'true').toLowerCase() === 'true';
const JSON_HEADERS = { 'Content-Type': 'application/json' };

// 409 and 503 are normal answers in a flash sale, not failures.
http.setResponseCallback(http.expectedStatuses(200, 201, 409, 503));

const held = new Counter('outcome_held');
const soldOut = new Counter('outcome_sold_out');
const alreadyReserved = new Counter('outcome_already_reserved');
const contention = new Counter('outcome_contention');
const unexpected = new Counter('outcome_unexpected');
const holdLatency = new Trend('hold_latency', true);          // every hold attempt
const winnerLatency = new Trend('hold_latency_winners', true); // attempts that got a unit
const sellThrough = new Trend('sell_through', true);          // ms from sale start to each sale

export const options = {
  scenarios: {
    flash: { executor: 'shared-iterations', vus: VUS, iterations: BUYERS, maxDuration: '5m' },
  },
  summaryTrendStats: ['avg', 'med', 'p(95)', 'p(99)', 'max'],
  thresholds: {
    'checks{check:no_oversell}': ['rate==1'],
    'checks{check:stock_conserved}': ['rate==1'],
    outcome_unexpected: ['count==0'],
  },
};

export function setup() {
  const sku = `BENCH-${STRATEGY}-${GATE ? 'GATE' : 'DB'}-${Date.now()}`;
  const res = http.post(`${BASE}/api/v1/inventory`,
      JSON.stringify({ sku, name: 'Benchmark sneaker', total: STOCK }), { headers: JSON_HEADERS });
  if (res.status !== 201) throw new Error(`Could not create ${sku}: ${res.status} ${res.body}`);
  console.log(`Sale ${sku}: ${BUYERS} buyers, ${VUS} at a time, ${STOCK} units, strategy ${STRATEGY}, Redis gate ${GATE ? 'ON' : 'OFF'}`);
  return { sku, start: Date.now() };
}

export default function (data) {
  const userId = `u-${__VU}-${__ITER}`;
  const res = http.post(`${BASE}/api/v1/reservations?strategy=${STRATEGY}&gate=${GATE}`,
      JSON.stringify({ sku: data.sku, userId, quantity: 1 }),
      { headers: JSON_HEADERS, tags: { name: 'hold' } });
  holdLatency.add(res.timings.duration);

  if (res.status === 201) {
    held.add(1);
    winnerLatency.add(res.timings.duration);
    sellThrough.add(Date.now() - data.start);
    if (CONFIRM_RATE > 0 && Math.random() < CONFIRM_RATE) {
      http.post(`${BASE}/api/v1/reservations/${res.json('id')}/confirm`, null, { tags: { name: 'confirm' } });
    }
  } else if (res.status === 409) {
    const title = res.json('title');
    if (title === 'SOLD_OUT') soldOut.add(1);
    else if (title === 'ALREADY_RESERVED') alreadyReserved.add(1);
    else unexpected.add(1);
  } else if (res.status === 503) {
    contention.add(1);
  } else {
    unexpected.add(1);
  }
}

export function teardown(data) {
  const stats = http.get(`${BASE}/api/v1/inventory/${data.sku}/stats`).json();
  console.log(`Ground truth: ${JSON.stringify(stats)}`);
  check(stats, { no_oversell: (s) => s.oversold === false }, { check: 'no_oversell' });
  check(stats, { stock_conserved: (s) => s.conserved === true }, { check: 'stock_conserved' });
}

export function handleSummary(data) {
  const m = data.metrics;
  const count = (name) => (m[name] ? m[name].values.count : 0);
  const trend = (name, stat) => (m[name] ? Math.round(m[name].values[stat]) : null);
  const result = {
    strategy: STRATEGY, gate: GATE, stock: STOCK, buyers: BUYERS, vus: VUS,
    held: count('outcome_held'), soldOut: count('outcome_sold_out'),
    alreadyReserved: count('outcome_already_reserved'), contention: count('outcome_contention'),
    unexpected: count('outcome_unexpected'),
    requestsPerSecond: m.iterations ? Math.round(m.iterations.values.rate) : null,
    holdMs: { p50: trend('hold_latency', 'med'), p95: trend('hold_latency', 'p(95)'),
              p99: trend('hold_latency', 'p(99)'), max: trend('hold_latency', 'max') },
    winnerP95Ms: trend('hold_latency_winners', 'p(95)'),
    soldOutAfterMs: trend('sell_through', 'max'),
    passed: Object.values(data.metrics).every((x) => !x.thresholds ||
        Object.values(x.thresholds).every((t) => t.ok)),
  };
  const line = `\n${STRATEGY} (gate ${GATE ? 'on' : 'off'}): held=${result.held} soldOut=${result.soldOut} contention=${result.contention} ` +
      `unexpected=${result.unexpected} | ${result.requestsPerSecond} req/s | hold p50/p95/p99 = ` +
      `${result.holdMs.p50}/${result.holdMs.p95}/${result.holdMs.p99} ms | sold out after ` +
      `${result.soldOutAfterMs} ms | ${result.passed ? 'PASSED' : 'FAILED'}\n`;
  const out = { stdout: line };
  if (__ENV.OUT) out[__ENV.OUT] = JSON.stringify(result, null, 2);
  return out;
}
