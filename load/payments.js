// Load on the payments API. Run it with scripts/load-test.sh, or by hand:
//
//   docker compose run --rm -e WORKLOAD=on-us -e RATE=100 k6
//
// WORKLOAD  on-us    transfers between random pairs of 200 accounts
//           hot      every transfer is paid from the same account
//           off-us   random accounts pay an account at the simulated bank
// RATE      payments started per second, whether or not earlier ones have finished. Latency is
//           only honest this way: a slow answer does not reduce the load that follows it.
//           0 means as fast as CLIENTS clients can go, each waiting for its answer. That finds
//           the limit, but its latency only says how long the queue was.
// Simulation only: accounts and money are synthetic.
import http from 'k6/http';
import { check } from 'k6';
import encoding from 'k6/encoding';
import exec from 'k6/execution';

const BASE = __ENV.BASE_URL || 'http://localhost:8080';
const WORKLOAD = __ENV.WORKLOAD || 'on-us';
const RATE = Number(__ENV.RATE || 0);
const CLIENTS = Number(__ENV.CLIENTS || 32);
const DURATION = __ENV.DURATION || '30s';
const ACCOUNTS = 200;

const HEADERS = { 'Content-Type': 'application/json' };
if (__ENV.SETTLE_USER) {
  HEADERS.Authorization = `Basic ${encoding.b64encode(`${__ENV.SETTLE_USER}:${__ENV.SETTLE_PASSWORD}`)}`;
}

export const options = {
  discardResponseBodies: false,
  summaryTrendStats: ['med', 'p(95)', 'p(99)', 'max'],
  scenarios: {
    payments: RATE > 0
      ? { executor: 'constant-arrival-rate', rate: RATE, timeUnit: '1s', duration: DURATION,
          preAllocatedVUs: 200, maxVUs: 1000 }
      : { executor: 'constant-vus', vus: CLIENTS, duration: DURATION },
  },
  // Named so that the accounts opened in setup() are not counted.
  thresholds: {
    'http_req_duration{scenario:payments}': ['max>=0'],
    'http_reqs{scenario:payments}': ['count>=0'],
    checks: ['rate==1'],
  },
};

export function setup() {
  const open = [];
  for (let i = 0; i < ACCOUNTS; i++) {
    const account = post('/sim/accounts', { name: `Load ${i}`, currency: 'ZAR' });
    if (account.status !== 201) {
      exec.test.abort(`could not open an account: HTTP ${account.status}`);
    }
    const id = account.json('id');
    post(`/sim/accounts/${id}/deposits`, { amount: '1000000.00' }, { 'Idempotency-Key': `load-deposit-${id}` });
    open.push(id);
  }
  return { accounts: open };
}

export default function (data) {
  const payer = WORKLOAD === 'hot' ? 0 : Math.floor(Math.random() * ACCOUNTS);
  const payment = { payerAccountId: data.accounts[payer], amount: '1.00', currency: 'ZAR' };
  if (WORKLOAD === 'off-us') {
    payment.beneficiary = { bankCode: 'SIMA', accountNumber: 'B-100', name: 'Load test' };
  } else {
    payment.payeeAccountId = data.accounts[(payer + 1 + Math.floor(Math.random() * (ACCOUNTS - 1))) % ACCOUNTS];
  }
  const key = `load-${exec.scenario.startTime}-${exec.vu.idInTest}-${exec.vu.iterationInScenario}`;
  const answer = post('/payments', payment, { 'Idempotency-Key': key });
  check(answer, { 'payment accepted': (r) => r.status === (WORKLOAD === 'off-us' ? 202 : 201) });
}

function post(path, body, extra) {
  return http.post(BASE + path, JSON.stringify(body), { headers: Object.assign({}, HEADERS, extra) });
}

/** One row of the results table. */
export function handleSummary(data) {
  const latency = data.metrics['http_req_duration{scenario:payments}'].values;
  const count = data.metrics['http_reqs{scenario:payments}'].values.count;
  const seconds = parseSeconds(DURATION);
  const failed = data.metrics.checks ? data.metrics.checks.values.fails : 0;
  const dropped = data.metrics.dropped_iterations ? data.metrics.dropped_iterations.values.count : 0;
  const ms = (name) => `${latency[name].toFixed(latency[name] < 10 ? 1 : 0)} ms`;
  const load = RATE > 0 ? `${RATE}/s arriving` : `${CLIENTS} clients, no pause`;
  return {
    stdout: `| ${WORKLOAD} | ${load} | ${(count / seconds).toFixed(0)} | ${ms('med')} | ${ms('p(95)')} | ${ms('p(99)')} `
      + `| ${ms('max')} | ${failed + dropped} |\n`,
  };
}

function parseSeconds(duration) {
  const match = /^(\d+)(s|m)$/.exec(duration);
  return Number(match[1]) * (match[2] === 'm' ? 60 : 1);
}
