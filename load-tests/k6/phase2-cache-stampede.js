import http from 'k6/http';
import { check, sleep } from 'k6';
import { Counter } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://host.docker.internal:8080';
const EVENT_ID = '00000000-0000-0000-0000-000000000001';

const readsOk = new Counter('hotseat_stampede_reads_ok');
const readsErr = new Counter('hotseat_stampede_reads_err');
const flushesSent = new Counter('hotseat_stampede_flushes');

export const options = {
  scenarios: {
    thundering_readers: {
      executor: 'constant-vus',
      exec: 'readHotEvent',
      vus: 200,
      duration: '15s',
    },
    flusher: {
      executor: 'per-vu-iterations',
      exec: 'flushCachePeriodically',
      vus: 1,
      iterations: 1,
      maxDuration: '16s',
    },
  },
};

export function setup() {
  const resetApi = http.post(`${BASE_URL}/api/v1/admin/reset-scenario?flashTierQty=500`);
  check(resetApi, { 'scenario reset 200': (r) => r.status === 200 });

  // Warm the hot event before the storm starts
  const warm = http.get(`${BASE_URL}/api/v1/events/${EVENT_ID}`);
  check(warm, { 'warm event 200': (r) => r.status === 200 });
}

export function readHotEvent() {
  const res = http.get(`${BASE_URL}/api/v1/events/${EVENT_ID}`, { timeout: '5s' });
  if (res.status === 200) {
    readsOk.add(1);
  } else {
    readsErr.add(1);
  }
  sleep(0.02);
}

export function flushCachePeriodically() {
  // Trigger simultaneous hot-key expiry at t=2s, 5s, 8s, 11s
  for (let i = 0; i < 4; i++) {
    sleep(i === 0 ? 2 : 3);
    const flush = http.post(`${BASE_URL}/api/v1/admin/cache/flush`);
    if (flush.status === 200) {
      flushesSent.add(1);
    }
  }
}
