import http from 'k6/http';
import { check, sleep } from 'k6';
import { Counter } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://host.docker.internal:8080';
const PAYMENT_URL = __ENV.PAYMENT_URL || 'http://host.docker.internal:8081';
const EVENT_ID = '00000000-0000-0000-0000-000000000001';
const TIER_ID = '10000000-0000-0000-0000-000000000001';

const browseSuccess = new Counter('hotseat_browse_200');
const browsePoolFailure = new Counter('hotseat_browse_5xx');
const checkoutSuccess = new Counter('hotseat_checkout_200');
const checkoutFailure = new Counter('hotseat_checkout_err');

export const options = {
  scenarios: {
    slow_checkouts: {
      executor: 'constant-vus',
      exec: 'runSlowCheckout',
      vus: 20,
      duration: '25s',
    },
    unrelated_browse: {
      executor: 'constant-vus',
      exec: 'runBrowse',
      vus: 10,
      startTime: '2s',
      duration: '23s',
    },
  },
};

export function setup() {
  http.post(`${PAYMENT_URL}/admin/reset`);
  http.post(`${BASE_URL}/api/v1/admin/reset-scenario?flashTierQty=500`);

  const chaosRes = http.post(
    `${PAYMENT_URL}/admin/chaos`,
    JSON.stringify({
      minLatencyMs: 3000,
      maxLatencyMs: 3200,
    }),
    { headers: { 'Content-Type': 'application/json' } }
  );
  check(chaosRes, { 'chaos 3000ms enabled': (r) => r.status === 200 });
}

export function runSlowCheckout() {
  const headers = { 'Content-Type': 'application/json' };
  const holdRes = http.post(
    `${BASE_URL}/api/v1/reservations`,
    JSON.stringify({
      userId: `slow-buyer-${__VU}-${__ITER}`,
      tierId: TIER_ID,
      quantity: 1,
    }),
    { headers }
  );

  if (holdRes.status !== 201) {
    checkoutFailure.add(1);
    sleep(0.2);
    return;
  }

  const reservationId = holdRes.json().id;
  const payRes = http.post(
    `${BASE_URL}/api/v1/reservations/${reservationId}/checkout`,
    null,
    { headers, timeout: '12s' }
  );

  if (payRes.status === 200) {
    checkoutSuccess.add(1);
  } else {
    checkoutFailure.add(1);
  }
}

export function runBrowse() {
  const res = http.get(`${BASE_URL}/api/v1/events/${EVENT_ID}`, { timeout: '8s' });
  if (res.status === 200) {
    browseSuccess.add(1);
  } else {
    browsePoolFailure.add(1);
  }
  sleep(0.1);
}

export function teardown() {
  // Restore healthy latency without clearing recorded charges so post-run invariant audit can verify conservation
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
