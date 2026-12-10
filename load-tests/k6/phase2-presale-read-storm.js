import http from 'k6/http';
import { check } from 'k6';
import { Counter } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://host.docker.internal:8080';
const PAYMENT_URL = __ENV.PAYMENT_URL || 'http://host.docker.internal:8081';
const EVENT_ID = '00000000-0000-0000-0000-000000000001';
const FLASH_TIER_ID = '10000000-0000-0000-0000-000000000001';

const readsOk = new Counter('hotseat_presale_reads_ok');
const readsErr = new Counter('hotseat_presale_reads_err');
const writesOk = new Counter('hotseat_presale_writes_ok');
const writesErr = new Counter('hotseat_presale_writes_err');

export const options = {
  scenarios: {
    presale_storm: {
      executor: 'ramping-arrival-rate',
      startRate: 200,
      timeUnit: '1s',
      preAllocatedVUs: 150,
      maxVUs: 400,
      stages: [
        { duration: '4s', target: 800 },
        { duration: '4s', target: 1500 },
        { duration: '12s', target: 1500 },
        { duration: '2s', target: 0 },
      ],
    },
  },
};

export function setup() {
  const resetPay = http.post(`${PAYMENT_URL}/admin/reset`);
  check(resetPay, { 'payment gateway reset 200': (r) => r.status === 200 });

  const resetApi = http.post(`${BASE_URL}/api/v1/admin/reset-scenario?flashTierQty=5000`);
  check(resetApi, { 'scenario reset 200': (r) => r.status === 200 });
}

export default function () {
  // 95% reads (50% full 50-event catalog browse + 45% hot event detail), 5% writes (hold ticket)
  const r = Math.random();
  if (r < 0.50) {
    const res = http.get(`${BASE_URL}/api/v1/events`, { timeout: '5s' });
    if (res.status === 200) {
      readsOk.add(1);
    } else {
      readsErr.add(1);
    }
  } else if (r < 0.95) {
    const res = http.get(`${BASE_URL}/api/v1/events/${EVENT_ID}`, { timeout: '5s' });
    if (res.status === 200) {
      readsOk.add(1);
    } else {
      readsErr.add(1);
    }
  } else {
    const res = http.post(
      `${BASE_URL}/api/v1/reservations`,
      JSON.stringify({
        userId: `presale-vu-${__VU}-${__ITER}`,
        tierId: FLASH_TIER_ID,
        quantity: 1,
      }),
      {
        headers: {
          'Content-Type': 'application/json',
          'Idempotency-Key': `presale-${__VU}-${__ITER}`,
        },
        timeout: '5s',
      }
    );
    if (res.status === 201) {
      writesOk.add(1);
    } else {
      writesErr.add(1);
    }
  }
}
