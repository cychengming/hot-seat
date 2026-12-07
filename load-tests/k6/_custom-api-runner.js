import http from 'k6/http';
import { check } from 'k6';

const BASE_URL = __ENV.BASE_URL || 'http://host.docker.internal:8080';
const METHOD = (__ENV.CUSTOM_METHOD || 'GET').toUpperCase();
const PATH = __ENV.CUSTOM_PATH || '/api/v1/events';
const BODY_TEMPLATE = __ENV.CUSTOM_BODY || '';
const IDEM_TEMPLATE = __ENV.CUSTOM_IDEMPOTENCY_KEY || '';
const VUS = Number(__ENV.CUSTOM_VUS || 10);
const DURATION_SEC = Number(__ENV.CUSTOM_DURATION_SEC || 10);
const TARGET_RPS = Number(__ENV.CUSTOM_TARGET_RPS || 0);

export const options = TARGET_RPS > 0
  ? {
      scenarios: {
        custom_api_rps: {
          executor: 'constant-arrival-rate',
          rate: TARGET_RPS,
          timeUnit: '1s',
          duration: `${DURATION_SEC}s`,
          preAllocatedVUs: Math.min(VUS, 200),
          maxVUs: Math.max(VUS, 50),
        },
      },
    }
  : {
      scenarios: {
        custom_api_vus: {
          executor: 'constant-vus',
          vus: VUS,
          duration: `${DURATION_SEC}s`,
        },
      },
    };

function pseudoUuid() {
  return 'xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx'.replace(/[xy]/g, (c) => {
    const r = (Math.random() * 16) | 0;
    const v = c === 'x' ? r : (r & 0x3) | 0x8;
    return v.toString(16);
  });
}

function renderTemplate(str) {
  if (!str) return str;
  return str
    .replace(/\{\{vu\}\}/g, String(__VU))
    .replace(/\{\{iter\}\}/g, String(__ITER))
    .replace(/\{\{ts\}\}/g, String(Date.now()))
    .replace(/\{\{uuid\}\}/g, () => pseudoUuid());
}

export default function () {
  const renderedPath = renderTemplate(PATH);
  const url = renderedPath.startsWith('http')
    ? renderedPath
    : `${BASE_URL}${renderedPath.startsWith('/') ? '' : '/'}${renderedPath}`;

  const headers = {};
  let body = null;

  if (METHOD !== 'GET' && METHOD !== 'HEAD' && BODY_TEMPLATE.trim().length > 0) {
    headers['Content-Type'] = 'application/json';
    body = renderTemplate(BODY_TEMPLATE);
  }
  if (IDEM_TEMPLATE.trim().length > 0) {
    headers['Idempotency-Key'] = renderTemplate(IDEM_TEMPLATE);
  }

  const res = http.request(METHOD, url, body, { headers, timeout: '15s' });
  check(res, {
    'status < 500': (r) => r.status >= 200 && r.status < 500,
    'status 2xx': (r) => r.status >= 200 && r.status < 300,
  });
}
