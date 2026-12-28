import http from 'k6/http';
import { check, sleep } from 'k6';
import { Counter, Rate } from 'k6/metrics';

/**
 * Mixed payment load against the edge gateway.
 *
 * Env:
 *   TARGET_URL — default http://localhost:18080/v1/payments
 */

const TARGET_URL = __ENV.TARGET_URL || 'http://localhost:18080/v1/payments';
const ACCOUNTS = ['acc_001', 'acc_002', 'acc_003', 'acc_004', 'acc_005'];

const http5xxRate = new Rate('http_5xx_rate');
const duplicateStatusOk = new Rate('duplicate_status_ok');
const duplicateAttempts = new Counter('duplicate_attempts');

const statusCounters = {
  200: new Counter('http_status_200'),
  202: new Counter('http_status_202'),
  400: new Counter('http_status_400'),
  409: new Counter('http_status_409'),
  429: new Counter('http_status_429'),
  500: new Counter('http_status_500'),
  502: new Counter('http_status_502'),
  503: new Counter('http_status_503'),
  other: new Counter('http_status_other'),
};

export const options = {
  scenarios: {
    payment_mix: {
      executor: 'ramping-vus',
      startVUs: 0,
      stages: [
        { duration: '15s', target: 100 },
        { duration: '30s', target: 100 },
        { duration: '10s', target: 0 },
      ],
      gracefulRampDown: '5s',
    },
  },
  thresholds: {
    http_req_duration: ['p(95)<100'],
    http_5xx_rate: ['rate<0.001'],
    duplicate_status_ok: ['rate>0.99'],
  },
};

function pickOtherAccount(from) {
  const choices = ACCOUNTS.filter((id) => id !== from);
  return choices[Math.floor(Math.random() * choices.length)];
}

function randomAmount() {
  return 100 + Math.floor(Math.random() * (5000 - 100 + 1));
}

/** Shared duplicate pool so many VUs collide on the same keys (retries). */
function sharedDuplicateKey() {
  const poolSize = 256;
  const slot = Math.floor(Math.random() * poolSize);
  return `load-dup-${slot}`;
}

function recordStatus(code) {
  const counter = statusCounters[code] || statusCounters.other;
  counter.add(1);
}

function postPayment(idemKey, body, scenario) {
  const payload = JSON.stringify(body);
  const res = http.post(TARGET_URL, payload, {
    headers: {
      'Content-Type': 'application/json',
      'Idempotency-Key': idemKey,
    },
    tags: { scenario },
  });

  recordStatus(res.status);
  const is5xx = res.status >= 500;
  http5xxRate.add(is5xx);

  return res;
}

export default function paymentLoad() {
  const roll = Math.random();

  if (roll < 0.8) {
    const from = ACCOUNTS[Math.floor(Math.random() * ACCOUNTS.length)];
    const to = pickOtherAccount(from);
    const idemKey = `load-valid-${__VU}-${__ITER}-${Date.now()}`;
    const res = postPayment(
      idemKey,
      {
        from_account_id: from,
        to_account_id: to,
        amount_minor: randomAmount(),
        currency: 'THB',
      },
      'valid',
    );

    check(res, {
      'valid accepted (202)': (r) => r.status === 202,
      'valid never 5xx': (r) => r.status < 500,
    });
  } else if (roll < 0.9) {
    duplicateAttempts.add(1);
    const idemKey = sharedDuplicateKey();
    const from = ACCOUNTS[Math.floor(Math.random() * ACCOUNTS.length)];
    const to = pickOtherAccount(from);
    const res = postPayment(
      idemKey,
      {
        from_account_id: from,
        to_account_id: to,
        amount_minor: randomAmount(),
        currency: 'THB',
      },
      'duplicate',
    );

    const ok = res.status === 202 || res.status === 409;
    duplicateStatusOk.add(ok);

    check(res, {
      'duplicate 202 or 409': (r) => r.status === 202 || r.status === 409,
      'duplicate never 5xx': (r) => r.status < 500,
    });
  } else {
    const invalidInsufficient = Math.random() < 0.5;
    const idemKey = `load-invalid-${__VU}-${__ITER}-${Date.now()}`;
    const body = invalidInsufficient
      ? {
          from_account_id: 'acc_001',
          to_account_id: 'acc_002',
          amount_minor: 99_000_000,
          currency: 'THB',
        }
      : {
          from_account_id: 'acc_001',
          to_account_id: 'acc_unknown',
          amount_minor: 500,
          currency: 'THB',
        };

    const res = postPayment(
      idemKey,
      body,
      invalidInsufficient ? 'invalid_funds' : 'invalid_account',
    );

    check(res, {
      'invalid shape accepted at edge (202)': (r) => r.status === 202,
      'invalid never 5xx': (r) => r.status < 500,
    });
  }

  sleep(Math.random() * 0.05);
}

function metricCount(data, name) {
  return data.metrics[name]?.values?.count ?? 0;
}

export function handleSummary(data) {
  const lines = [
    '',
    'HTTP status distribution (POST /v1/payments):',
    `  200 OK:           ${metricCount(data, 'http_status_200')}`,
    `  202 Accepted:     ${metricCount(data, 'http_status_202')}`,
    `  400 Bad Request:  ${metricCount(data, 'http_status_400')}`,
    `  409 Conflict:     ${metricCount(data, 'http_status_409')}`,
    `  429 Too Many Req: ${metricCount(data, 'http_status_429')}`,
    `  5xx server error: ${
      metricCount(data, 'http_status_500') +
      metricCount(data, 'http_status_502') +
      metricCount(data, 'http_status_503')
    }`,
    `  other status:     ${metricCount(data, 'http_status_other')}`,
    '',
    'Failed checks often correlate with 429 when RATE_LIMIT_RPS (default 100) < offered load.',
    '',
  ];
  return {
    stdout: lines.join('\n'),
  };
}