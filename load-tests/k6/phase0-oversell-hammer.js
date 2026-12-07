import http from 'k6/http';
import { check } from 'k6';
import { Counter } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://host.docker.internal:8080';
const PAYMENT_URL = __ENV.PAYMENT_URL || 'http://host.docker.internal:8081';
const FLASH_TIER_ID = '10000000-0000-0000-0000-000000000001';
const FLASH_TIER_QTY = Number(__ENV.FLASH_TIER_QTY || 50);

const reservationsCreated = new Counter('hotseat_reservations_created');
const reservationsSoldOut = new Counter('hotseat_reservations_sold_out');
const checkoutsConfirmed = new Counter('hotseat_checkouts_confirmed');
const unexpectedErrors = new Counter('hotseat_unexpected_errors');

export const options = {
  scenarios: {
    oversell_hammer: {
      executor: 'per-vu-iterations',
      vus: 200,
      iterations: 1,
      maxDuration: '60s',
    },
  },
};

export function setup() {
  const resetPay = http.post(`${PAYMENT_URL}/admin/reset`);
  check(resetPay, { 'payment gateway reset 200': (r) => r.status === 200 });

  const resetApi = http.post(`${BASE_URL}/api/v1/admin/reset-scenario?flashTierQty=${FLASH_TIER_QTY}`);
  check(resetApi, { 'scenario reset 200': (r) => r.status === 200 });
}

export default function () {
  const userId = `vu-user-${__VU}-${__ITER}`;
  const headers = { 'Content-Type': 'application/json' };

  const res = http.post(
    `${BASE_URL}/api/v1/reservations`,
    JSON.stringify({
      userId,
      tierId: FLASH_TIER_ID,
      quantity: 1,
    }),
    { headers }
  );

  if (res.status === 201) {
    reservationsCreated.add(1);
    const body = res.json();
    const checkoutRes = http.post(
      `${BASE_URL}/api/v1/reservations/${body.id}/checkout`,
      null,
      { headers }
    );
    if (checkoutRes.status === 200) {
      checkoutsConfirmed.add(1);
    } else {
      unexpectedErrors.add(1);
    }
  } else if (res.status === 409) {
    reservationsSoldOut.add(1);
  } else {
    unexpectedErrors.add(1);
  }
}
