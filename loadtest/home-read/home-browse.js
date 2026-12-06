import http from 'k6/http';
import { sleep, check } from 'k6';
import { Trend, Rate } from 'k6/metrics';

const BASE = __ENV.BASE || 'http://127.0.0.1:18081';
const IDS = open('./ids.txt').trim().split(',').map(Number);
const homePage = new Trend('home_page_ms', true);
const detailPage = new Trend('detail_page_ms', true);
const failed = new Rate('failed');

const names = ['list', 'summary', 'ranking_gain', 'ranking_loss', 'source_comparison', 'detail', 'prices'];
const thresholds = {};
for (const n of names) thresholds[`http_req_duration{name:${n}}`] = ['p(95)>=0'];

export const options = {
  vus: Number(__ENV.VUS || 1),
  duration: __ENV.DURATION || '60s',
  summaryTrendStats: ['avg', 'p(50)', 'p(95)', 'p(99)', 'max'],
  thresholds,
  discardResponseBodies: true,
};

function day(d) { return d.toISOString().slice(0, 10); }

export default function () {
  const t0 = Date.now();
  const home = http.batch([
    ['GET', `${BASE}/api/v1/courses?courseType=GOLF&sort=latest&page=0&size=20`, null, { tags: { name: 'list' } }],
    ['GET', `${BASE}/api/v1/courses/summary`, null, { tags: { name: 'summary' } }],
    ['GET', `${BASE}/api/v1/courses/ranking?period=7d&sort=GAIN&page=0&size=20`, null, { tags: { name: 'ranking_gain' } }],
    ['GET', `${BASE}/api/v1/courses/ranking?period=7d&sort=LOSS&page=0&size=20`, null, { tags: { name: 'ranking_loss' } }],
    ['GET', `${BASE}/api/v1/courses/source-comparison?limit=5`, null, { tags: { name: 'source_comparison' } }],
  ]);
  homePage.add(Date.now() - t0);
  for (const r of home) { failed.add(r.status !== 200); if (r.status !== 200) console.warn(`FAIL ${r.status} ${r.request.url}`); }
  sleep(3);

  const id = IDS[Math.floor(Math.random() * IDS.length)];
  const to = new Date(); const from = new Date(to.getTime() - 30 * 86400000);
  const t1 = Date.now();
  const detail = http.batch([
    ['GET', `${BASE}/api/v1/courses/${id}`, null, { tags: { name: 'detail' } }],
    ['GET', `${BASE}/api/v1/courses/${id}/prices?from=${day(from)}&to=${day(to)}&interval=DAY`, null, { tags: { name: 'prices' } }],
  ]);
  detailPage.add(Date.now() - t1);
  for (const r of detail) { failed.add(r.status !== 200); if (r.status !== 200) console.warn(`FAIL ${r.status} ${r.request.url}`); }
  sleep(3);
}

export function handleSummary(data) {
  return { [`${__ENV.OUT || 'summary'}.json`]: JSON.stringify(data) };
}
