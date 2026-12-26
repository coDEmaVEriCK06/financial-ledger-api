// Closed-loop transfers for scripts/latency/measure.py. Each client owns one wallet pair and sends one transfer
// after another. Requests that start before MEASURE_FROM are warm-up; they must succeed but are not timed.
import http from 'k6/http';
import exec from 'k6/execution';
import { Counter, Trend } from 'k6/metrics';

const pairs = JSON.parse(__ENV.PAIRS);
const measureFrom = Number(__ENV.MEASURE_FROM);
const measureUntil = Number(__ENV.MEASURE_UNTIL);

const latency = new Trend('measured_latency', true);
const connections = new Counter('measured_connections');
const posted = pairs.map((_, index) => new Counter(`posted_${index}`));

export const options = {
  scenarios: {
    transfers: {
      executor: 'per-vu-iterations',
      vus: pairs.length,
      iterations: 1,
      maxDuration: '10m',
    },
  },
  summaryTrendStats: ['count', 'avg', 'med', 'p(95)', 'p(99)', 'max'],
};

export function setup() {
  return { started: Date.now() };
}

export default function () {
  const client = exec.vu.idInTest - 1;
  const [source, destination] = pairs[client];
  for (let now = Date.now(); now < measureUntil; now = Date.now()) {
    const response = http.post(
      `${__ENV.BASE_URL}/v1/transfers`,
      JSON.stringify({
        source_wallet_id: source,
        destination_wallet_id: destination,
        amount: Number(__ENV.AMOUNT),
        reference_id: crypto.randomUUID(),
      }),
      { headers: { 'Content-Type': 'application/json', 'Idempotency-Key': crypto.randomUUID() } },
    );
    if (response.status !== 201) {
      exec.test.abort(`client ${client} got ${response.status}, expected 201: ${response.body || response.error}`);
      return;
    }
    posted[client].add(1);
    if (now >= measureFrom) {
      latency.add(response.timings.duration);
      if (response.timings.connecting > 0) {
        connections.add(1);
      }
    }
  }
}

export function handleSummary(data) {
  const count = (name) => (data.metrics[name] ? data.metrics[name].values.count : 0);
  return {
    stdout: JSON.stringify({
      started: data.setup_data.started,
      latency: data.metrics.measured_latency ? data.metrics.measured_latency.values : null,
      connections: count('measured_connections'),
      posted: pairs.map((_, index) => count(`posted_${index}`)),
    }),
  };
}
