import http from 'k6/http';
import { check } from 'k6';
import { Counter } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://host.docker.internal:8080';

const expected404 = new Counter('hotseat_penetration_404');
const unexpectedStatus = new Counter('hotseat_penetration_other');

const BOGUS_IDS = [];
for (let i = 1; i <= 20; i++) {
  BOGUS_IDS.push(`99999999-0000-0000-0000-${String(i).padStart(12, '0')}`);
}

export const options = {
  scenarios: {
    bogus_id_attack: {
      executor: 'constant-arrival-rate',
      rate: 400,
      timeUnit: '1s',
      duration: '15s',
      preAllocatedVUs: 60,
      maxVUs: 150,
    },
  },
};

export function setup() {
  http.post(`${BASE_URL}/api/v1/admin/cache/flush`);
}

export default function () {
  const idx = Math.floor(Math.random() * BOGUS_IDS.length);
  const bogusId = BOGUS_IDS[idx];
  const res = http.get(`${BASE_URL}/api/v1/events/${bogusId}`, { timeout: '5s' });

  const is404 = check(res, {
    'status is 404': (r) => r.status === 404,
  });

  if (is404) {
    expected404.add(1);
  } else {
    unexpectedStatus.add(1);
  }
}
