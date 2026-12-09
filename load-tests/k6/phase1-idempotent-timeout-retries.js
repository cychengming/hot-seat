import http from 'k6/http';
import { check, sleep } from 'k6';
import { Counter } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://host.docker.internal:8080';
const PAYMENT_URL = __ENV.PAYMENT_URL || 'http://host.docker.internal:8081';
const FLASH_TIER_ID = '10000000-0000-0000-0000-000000000001';

const idempotentReserveReplays = new Counter('hotseat_reserve_replays_matched');
const checkoutRetries = new Counter('hotseat_checkout_retries');
const checkoutsConfirmed = new Counter('hotseat_checkouts_confirmed');
const checkoutFailedAfterRetries = new Counter('hotseat_checkout_failed_final');

export const options = {
  scenarios: {
    idempotent_retries: {
      executor: 'per-vu-iterations',
      vus: 40,
      iterations: 1,
      maxDuration: '60s',
    },
  },
};

export function setup() {
  http.post(`${PAYMENT_URL}/admin/reset`);
  http.post(`${BASE_URL}/api/v1/admin/reset-scenario?flashTierQty=100`);

  // 25% of charges succeed internally on the gateway, then sleep & throw 504!
  const chaosRes = http.post(
    `${PAYMENT_URL}/admin/chaos`,
    JSON.stringify({
      minLatencyMs: 25,
      maxLatencyMs: 60,
      timeoutRate: 0.25,
      timeoutSleepMs: 600,
    }),
    { headers: { 'Content-Type': 'application/json' } }
  );
  check(chaosRes, { 'chaos 25% timeout enabled': (r) => r.status === 200 });
}

export default function () {
  const userId = `idem-user-${__VU}`;
  const reserveKey = `idem-res-key-${__VU}`;
  const reserveBody = JSON.stringify({
    userId,
    tierId: FLASH_TIER_ID,
    quantity: 1,
  });

  // 1. Reserve ticket + immediately send duplicate retry with the SAME Idempotency-Key
  const r1 = http.post(`${BASE_URL}/api/v1/reservations`, reserveBody, {
    headers: { 'Content-Type': 'application/json', 'Idempotency-Key': reserveKey },
  });
  check(r1, { 'first reserve 201': (r) => r.status === 201 });
  if (r1.status !== 201) return;

  const firstId = r1.json().id;
  const r2 = http.post(`${BASE_URL}/api/v1/reservations`, reserveBody, {
    headers: { 'Content-Type': 'application/json', 'Idempotency-Key': reserveKey },
  });
  if (r2.status === 201 && r2.json().id === firstId) {
    idempotentReserveReplays.add(1);
  }

  // 2. Checkout with retries on 502/504 using the SAME Idempotency-Key -> 0 double charges!
  const payKey = `idem-pay-key-${__VU}`;
  let confirmed = false;
  for (let attempt = 1; attempt <= 6; attempt++) {
    const payRes = http.post(`${BASE_URL}/api/v1/reservations/${firstId}/checkout`, null, {
      headers: { 'Content-Type': 'application/json', 'Idempotency-Key': payKey },
      timeout: '10s',
    });

    if (payRes.status === 200 && payRes.json().status === 'CONFIRMED') {
      checkoutsConfirmed.add(1);
      confirmed = true;
      break;
    }

    checkoutRetries.add(1);
    sleep(0.15);
  }

  if (!confirmed) {
    checkoutFailedAfterRetries.add(1);
  }
}

export function teardown() {
  // Restore healthy chaos settings while preserving recorded charges for the post-run invariant audit
  http.post(
    `${PAYMENT_URL}/admin/chaos`,
    JSON.stringify({
      minLatencyMs: 20,
      maxLatencyMs: 50,
      p99SpikeMs: 0,
      timeoutRate: 0.0,
      error5xxRate: 0.0,
      webhookDelayMs: 0,
      duplicateWebhookRate: 0.0,
      failAfterChargeBeforeResponse: false,
    }),
    { headers: { 'Content-Type': 'application/json' } }
  );
}
