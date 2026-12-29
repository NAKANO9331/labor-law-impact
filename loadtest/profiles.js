// 開放式負載模型：請求按固定速率到達，不會因為系統變慢就少送，才量得出真正的延遲。
// 每種負載回答一個問題；倍數相對於 RATE（每秒幾次「平常尖峰」）。
export const RATE = Number(__ENV.RATE || 5);
const s = (target, duration) => ({ target, duration });
const PROFILES = {
  smoke: [s(0.2, '20s')],                                                   // 腳本與環境是否正常
  load: [s(1, '30s'), s(1, __ENV.HOLD || '5m'), s(0, '10s')],               // 平常尖峰是否達標
  stress: [s(1, '30s'), s(2, '1m'), s(3, '1m'), s(4, '1m'), s(0, '30s')],   // 超過預期時如何變差
  spike: [s(1, '30s'), s(8, '5s'), s(8, '30s'), s(1, '5s'), s(1, '1m')],    // 突增後能否恢復
  soak: [s(1, '1m'), s(1, __ENV.HOLD || '2h'), s(0, '1m')],                 // 長時間是否洩漏
  breakpoint: [s(__ENV.MAX_X ? Number(__ENV.MAX_X) : 20, __ENV.HOLD || '5m')], // 上限在哪裡，超標就停
};
export const PROFILE = __ENV.PROFILE || 'smoke';
/** 依比例分配到達率。share 是這個情境占總流量的比例。 */
export function arrivals(exec, share, maxVUs = 300) {
  const per = 60; // 以分鐘計，才能表示每秒不到一次的情境
  return { executor: 'ramping-arrival-rate', exec, timeUnit: '1m', startRate: Math.max(1, Math.round(RATE * share * per * (PROFILE === 'breakpoint' ? 1 : 0.2))),
    preAllocatedVUs: 20, maxVUs, stages: PROFILES[PROFILE].map(x => ({ target: Math.max(x.target ? 1 : 0, Math.round(RATE * share * per * x.target)), duration: x.duration })) };
}
export const stop = t => PROFILE === 'breakpoint' ? [{ threshold: t, abortOnFail: true, delayAbortEval: '20s' }] : [t];
export function summary(name) {
  return data => {
    const m = data.metrics, v = (k, f) => m[k]?.values?.[f], ms = x => x === undefined ? '-' : `${Math.round(x)} ms`;
    const rows = Object.keys(m).filter(k => k.startsWith('http_req_duration{name:')).sort().map(k => `  ${k.slice(23, -1).padEnd(10)} p50 ${ms(v(k, 'med'))}　p95 ${ms(v(k, 'p(95)'))}　p99 ${ms(v(k, 'p(99)'))}`);
    const bad = Object.entries(m).flatMap(([k, x]) => Object.entries(x.thresholds || {}).filter(([, t]) => !t.ok).map(([t]) => `  ✗ ${k} ${t}`));
    const ran = v('checks', 'passes') > 0; // 沒有真正跑起來時，門檻會因為沒有資料而「通過」
    const text = [`${name}｜${PROFILE}｜RATE=${RATE}`, `  請求 ${v('http_reqs', 'count')} 次，${v('http_reqs', 'rate').toFixed(1)} 次/秒；錯誤 ${(v('http_req_failed', 'rate') * 100).toFixed(2)}%；來不及送出 ${v('dropped_iterations', 'count') || 0}`, ...rows,
      m.agent_seconds ? `  Agent 完成 ${v('agent_done', 'count') || 0} 件，排隊加執行 p50 ${v('agent_seconds', 'med').toFixed(1)} 秒　p95 ${v('agent_seconds', 'p(95)').toFixed(1)} 秒；逾時或失敗 ${v('agent_failed', 'count') || 0}` : '',
      !ran ? '✗ 測試沒有執行到正式階段，結果無效' : bad.length ? '未達標：\n' + bad.join('\n') : '全部達標', ''].join('\n');
    return { stdout: text, [`${__ENV.OUT || 'loadtest/results'}-${PROFILE}.json`]: JSON.stringify(data, null, 1) };
  };
}
