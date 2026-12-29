// 用法：k6 run -e PROFILE=load -e RATE=5 loadtest/law.js
// 需要 APP_USER_PASSWORD；BASE_URL 預設 http://localhost:8080。先匯入法規，且只能對測試環境執行。
import http from 'k6/http';
import encoding from 'k6/encoding';
import { check, sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';
import exec from 'k6/execution';
import { arrivals, stop, summary } from './profiles.js';

const BASE = __ENV.BASE_URL || 'http://localhost:8080', RULES = open('../samples/work-rules-sample.txt');
const done = new Counter('agent_done'), failed = new Counter('agent_failed'), seconds = new Trend('agent_seconds');
const AGENT_SHARE = Number(__ENV.AGENT_SHARE || 0.02), LAW = __ENV.LAW || '勞工請假規則';

export const options = {
  summaryTrendStats: ['med', 'p(95)', 'p(99)', 'max'],
  scenarios: { read: arrivals('read', 1 - AGENT_SHARE), ...(AGENT_SHARE > 0 ? { agent: { ...arrivals('agent', AGENT_SHARE, 600), gracefulStop: '300s' } } : {}) },
  thresholds: {
    'http_req_duration{name:list}': stop('p(95)<300'), 'http_req_duration{name:law}': stop('p(95)<400'), 'http_req_duration{name:view}': stop('p(95)<500'), 'http_req_duration{name:poll}': ['p(95)<500'],
    http_req_failed: stop('rate<0.001'), dropped_iterations: ['count<1'], checks: ['rate>0.999'], agent_failed: ['count<1'], agent_seconds: ['p(95)<300'],
  },
};
const auth = 'Basic ' + encoding.b64encode(`legal:${__ENV.APP_USER_PASSWORD}`);
const get = (name, path) => http.get(BASE + path, { headers: { Authorization: auth }, tags: { name } });
const post = (name, path, body) => http.post(BASE + path, body, { headers: { Authorization: auth, ...(typeof body === 'string' ? { 'Content-Type': 'application/json' } : {}) }, tags: { name } });
const book = name => post('upload', '/api/rulebooks', { name, effectiveOn: '2026-01-01', file: http.file(RULES, 'rules.txt') }).json('rulebookId');

function assess(amendment, name) {
  const start = Date.now(), r = post('submit', '/api/assessments', JSON.stringify({ amendmentId: amendment, rulebookId: book(name) }));
  if (!check(r, { '評估 202': x => x.status === 202 })) return null;
  const id = r.json('id');
  while (Date.now() - start < 290000) {
    sleep(2);
    const v = get('poll', `/api/assessments/${id}`).json();
    if (v.status === 'REVIEW' || v.jobError) return { id, ok: v.status === 'REVIEW' && v.engine === 'AGENT', took: (Date.now() - start) / 1000 };
  }
  return { id, ok: false, took: 290 };
}
export function setup() {
  const amendments = get('setup', '/api/amendments').json(), a = amendments.find(x => x.lawName === LAW);
  if (!a) throw new Error(`找不到「${LAW}」的修正，請先匯入法規`);
  const run = Date.now().toString(36);
  return { run, amendment: a.id, amendments: amendments.map(x => x.id), view: assess(a.id, `壓測 ${run}`).id };
}
export function read(data) {
  const n = exec.scenario.iterationInTest;
  check(get('list', '/api/assessments'), { '清單 200': r => r.status === 200 });
  check(get('law', '/api/amendments/' + data.amendments[n % data.amendments.length]), { '法條 200': r => r.status === 200 });
  check(get('view', '/api/assessments/' + data.view), { '評估 200': r => r.status === 200 });
}
export function agent(data) {
  const r = assess(data.amendment, `壓測 ${data.run}-${exec.scenario.iterationInTest}`);
  if (!r) return failed.add(1);
  seconds.add(r.took);
  (r.ok ? done : failed).add(1);
}
export const handleSummary = summary('法規');
