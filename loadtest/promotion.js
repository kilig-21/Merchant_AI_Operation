import http from 'k6/http';
import { sleep } from 'k6';
import exec from 'k6/execution';
import { SharedArray } from 'k6/data';
import { Counter, Rate, Trend } from 'k6/metrics';

const file = __ENV.FIXTURE_FILE;
if (!file) throw new Error('FIXTURE_FILE is required; use manage.py run');
const fixture = JSON.parse(open(file));
// Keep credentials in SharedArray only; copying 10,000 tokens into each VU wastes memory.
const users = new SharedArray('consumer identities', () => JSON.parse(open(__ENV.USERS_FILE)));
const count = users.length;
const windowSeconds = Number(__ENV.WINDOW_SECONDS || 10);
const poll = __ENV.POLL === 'true';
const retries = __ENV.RETRY === 'true';
const attempts = Number(__ENV.POLL_ATTEMPTS || 10);
const initialVUs = Number(__ENV.VUS || (poll ? count : Math.min(count, 1000)));
const base = 'http://server:8080';
const sent = new Counter('reserve_sent');
const boundary = new Counter('scheduler_boundary_iterations');
const accepted = new Counter('reserve_accepted');
const soldOut = new Counter('reserve_sold_out');
const failures = new Rate('business_or_transport_failure');
const dispatch = new Trend('dispatch_offset_ms', true);
const admission = new Trend('admission_ms', true);
const soldOutLatency = new Trend('sold_out_ms', true);
const orderWait = new Trend('observed_order_wait_ms', true);
const pollErrors = new Rate('poll_failure');
const pollComplete = new Rate('order_seen_within_poll_window');
const retryErrors = new Rate('retry_failure');
const limitErrors = new Rate('limit_failure');
const allowed = http.expectedStatuses(200, 409);

export const options = {
  scenarios: {
    reservations: {
      executor: 'constant-arrival-rate',
      rate: count,
      timeUnit: `${windowSeconds}s`,
      duration: `${windowSeconds}s`,
      // k6 can start a final boundary iteration. Give it one spare VU and cap actual HTTP identities below.
      preAllocatedVUs: initialVUs + 1,
      maxVUs: count + 1,
      gracefulStop: `${Math.max(60, attempts * 2 + 30)}s`,
    },
  },
  summaryTrendStats: ['min', 'avg', 'med', 'max', 'p(95)', 'p(99)'],
  thresholds: {
    dropped_iterations: ['count==0'],
    scheduler_boundary_iterations: ['count<=1'],
    reserve_sent: [`count==${count}`],
    dispatch_offset_ms: [`max<=${windowSeconds * 1000 + 250}`],
    reserve_accepted: [`count==${Math.min(count, fixture.stock)}`],
    business_or_transport_failure: ['rate<0.001'],
    admission_ms: ['p(95)<=500', 'p(99)<=1000'],
    sold_out_ms: ['p(95)<=500', 'p(99)<=1000'],
    ...(poll ? { poll_failure: ['rate==0'], order_seen_within_poll_window: ['rate==1'] } : {}),
    ...(retries ? { retry_failure: ['rate==0'], limit_failure: ['rate==0'] } : {}),
  },
};

function parse(response) {
  try { return response.json(); } catch (_) { return null; }
}

export function setup() {
  if (Date.now() >= fixture.tokenExpiresAt - 60000) throw new Error('Tokens expired; prepare again');
  const delay = fixture.startAtEpochMs + 250 - Date.now();
  if (delay > 0) sleep(delay / 1000);
  if (Date.now() >= fixture.endAtEpochMs) throw new Error('Activity expired; prepare again');
}

export default function () {
  const index = exec.scenario.iterationInTest;
  if (index >= count) { boundary.add(1); return; }
  const user = users[index];
  const key = `${fixture.runId}-${index}`;
  const params = {
    headers: { Authorization: `Bearer ${user.token}`, 'Content-Type': 'application/json' },
    timeout: '10s',
    responseCallback: allowed,
    tags: { endpoint: 'reserve', name: 'POST /api/promotions/reservations' },
  };
  const payload = JSON.stringify({ activityItemId: fixture.itemId, quantity: 1, requestKey: key });
  dispatch.add(Date.now() - exec.scenario.startTime);
  sent.add(1);
  const started = Date.now();
  const response = http.post(`${base}/api/promotions/reservations`, payload, params);
  const body = parse(response);
  const success = response.status === 200 && body?.code === 0 && body.data?.code === 1 && !!body.data.reservationId;
  const expectedSoldOut = response.status === 409 && body?.code === 409 && body.message === '活动库存不足或已售罄';
  failures.add(!success && !expectedSoldOut);
  if (expectedSoldOut) { soldOut.add(1); soldOutLatency.add(response.timings.duration); return; }
  if (!success) return;
  accepted.add(1);
  admission.add(response.timings.duration);
  const reservationId = body.data.reservationId;

  if (retries) {
    const duplicate = http.post(`${base}/api/promotions/reservations`, payload,
      { ...params, tags: { endpoint: 'retry', name: 'POST same requestKey' } });
    const duplicateBody = parse(duplicate);
    retryErrors.add(!(duplicate.status === 200 && duplicateBody?.code === 0 &&
      duplicateBody.data?.code === 2 && duplicateBody.data.reservationId === reservationId));
    const anotherKey = JSON.stringify({ activityItemId: fixture.itemId, quantity: 1, requestKey: `${key}-another` });
    const limited = http.post(`${base}/api/promotions/reservations`, anotherKey,
      { ...params, tags: { endpoint: 'limit', name: 'POST new requestKey same consumer' } });
    const limitedBody = parse(limited);
    limitErrors.add(!(limited.status === 409 && limitedBody?.code === 409 && limitedBody.message === '超过单用户限购'));
  }

  if (poll) {
    let completed = false;
    for (let attempt = 0; attempt < attempts; attempt++) {
      if (attempt) sleep(2);
      const result = http.get(`${base}/api/promotions/reservations/${reservationId}`,
        { ...params, tags: { endpoint: 'poll', name: 'GET /api/promotions/reservations/:id' } });
      const detail = parse(result);
      const valid = result.status === 200 && detail?.code === 0 && detail.data?.reservationId === reservationId;
      pollErrors.add(!valid);
      if (!valid) continue;
      const status = detail.data.reservationStatus;
      if (status === 'ORDER_CREATED') {
        completed = !!detail.data.orderId;
        if (completed) orderWait.add(Date.now() - started);
        break;
      }
      if (status === 'FAILED' || status === 'COMPENSATED') break;
    }
    pollComplete.add(completed);
  }
}

export function handleSummary(data) {
  return { [`/results/${fixture.runId}/k6-summary.json`]: JSON.stringify(data, null, 2) };
}
