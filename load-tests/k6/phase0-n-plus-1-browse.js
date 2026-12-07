import http from 'k6/http';
import { check } from 'k6';

const BASE_URL = __ENV.BASE_URL || 'http://host.docker.internal:8080';

export const options = {
  scenarios: {
    n_plus_1_browse: {
      executor: 'constant-arrival-rate',
      rate: 100,
      timeUnit: '1s',
      duration: '20s',
      preAllocatedVUs: 50,
      maxVUs: 150,
    },
  },
};

export default function () {
  const res = http.get(`${BASE_URL}/api/v1/events`);
  check(res, {
    'status is 200': (r) => r.status === 200,
    'returns 50 events': (r) => {
      if (r.status !== 200) return false;
      const body = r.json();
      return Array.isArray(body) && body.length === 50;
    },
  });
}
