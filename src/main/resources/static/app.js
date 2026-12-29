// 法條與工作規則都是外部文字，一律以 textContent 寫入。
const root = document.getElementById('app'), notice = document.getElementById('notice');
let auth = null, me = null, token = 0; // 帳密只留在記憶體
const drafts = new Map(); // 尚未送出的編輯內容，切換條文時不會遺失
const present = k => k.flat(9).filter(x => x !== null && x !== undefined && x !== false);
function h(tag, props = {}, ...kids) {
  const e = document.createElement(tag);
  for (const [k, v] of Object.entries(props)) {
    if (v === null || v === undefined || v === false) continue;
    if (k.startsWith('on')) e.addEventListener(k.slice(2), v); else if (k === 'value') e.value = v; else e.setAttribute(k, v === true ? '' : v);
  }
  e.append(...present(kids));
  return e;
}
const can = r => me.roles.includes(r);
const ISSUE = { BELOW_STANDARD: '低於新標準', CONFLICT: '牴觸新規定', OUTDATED_WORDING: '用語過時', INCOMPLETE: '需要補充', MISSING: '缺少條文', CHECK: '需要人工判斷' };
const SOURCE = { AGENT: 'AI 判斷', RULE: '程式掃描', BOTH: 'AI 與程式都指出' };
const STATE = { RUNNING: '評估中', REVIEW: '審閱中', PUBLISHED: '已發布', CANCELLED: '已取消' };
const EVENT = { ASSESSMENT_STARTED: '開始評估', ITEM_ACCEPTED: '採用修改', ITEM_DISMISSED: '決定不修改', PUBLISHED: '核准發布', CANCELLED: '取消評估' };
const when = t => ({ NOW: `已於 ${t.on} 施行，應立即修正`, BEFORE: `${t.on} 前要完成修正`, PREPARE: '施行日未定，先準備草案', CONFIRM_DATE: '施行日待人工確認' })[t.code];
const effective = e => e.status === 'DATED' ? `${e.on} 施行` : e.status === 'PENDING' ? '已公布，施行日未定' : '施行日待人工確認';

let timer;
function say(t, bad) { clearTimeout(timer); notice.replaceChildren(h('p', { class: bad ? 'bad' : null }, t)); timer = setTimeout(() => notice.replaceChildren(), bad ? 9000 : 4000); }
async function api(method, path, body) {
  const form = body instanceof FormData;
  const r = await fetch('/api' + path, { method, body: form || !body ? body : JSON.stringify(body), headers: { Authorization: auth, ...(body && !form ? { 'Content-Type': 'application/json' } : {}) } });
  if (r.status === 401 && me) { signOut(); throw new Error('登入已失效，請重新登入'); }
  const type = r.headers.get('content-type') || '', data = r.status === 204 ? null : type.includes('json') ? await r.json() : await r.blob();
  if (!r.ok) throw Object.assign(new Error(data?.detail || `操作失敗（${r.status}）`), { status: r.status });
  return data;
}
const act = fn => async ev => { ev.preventDefault(); const b = ev.submitter || ev.currentTarget; b.disabled = true; try { await fn(ev); } catch (e) { say(e.message, true); } finally { b.disabled = false; } };

function svg(tag, attrs, ...kids) {
  const e = document.createElementNS('http://www.w3.org/2000/svg', tag);
  for (const [k, v] of Object.entries(attrs)) e.setAttribute(k, v);
  e.append(...present(kids));
  return e;
}
const logo = () => h('div', { class: 'brand' }, h('img', { class: 'mark', src: 'icon.svg', alt: '', width: 28, height: 28 }), h('span', { translate: 'no' }, 'lawshift'));
function signOut() { auth = me = null; token++; drafts.clear(); login(); }
function login() {
  document.title = '登入｜法規影響評估';
  const u = h('input', { name: 'user', autocomplete: 'username', spellcheck: 'false', required: true }), p = h('input', { type: 'password', autocomplete: 'current-password', required: true });
  root.replaceChildren(h('main', { class: 'login' }, h('img', { src: 'icon.svg', alt: '' }), h('div', {}, h('div', { class: 'stack' }, h('p', { class: 'brand', translate: 'no' }, 'lawshift'), h('h1', {}, '法規影響評估')), h('form', { onsubmit: act(async () => {
    auth = 'Basic ' + btoa(String.fromCharCode(...new TextEncoder().encode(u.value + ':' + p.value)));
    try { me = await api('GET', '/me'); } catch (e) { throw new Error(e.status === 401 ? '帳號或密碼錯誤' : e.message); }
    await runs();
  }) }, h('label', {}, '帳號', u), h('label', {}, '密碼', p), h('button', { class: 'main' }, '登入')))));
  u.focus();
}
function page(tab, title, ...kids) {
  document.title = title + '｜法規影響評估';
  const link = (k, t, fn) => h('button', { 'aria-current': tab === k ? 'page' : null, onclick: act(fn) }, t);
  root.replaceChildren(h('header', { class: 'bar' }, logo(), h('nav', { 'aria-label': '主選單' }, link('runs', '評估', runs), link('laws', '法規修正', laws), can('LEGAL') && link('import', '匯入資料', imports)),
    h('button', { onclick: signOut }, `登出 ${me.name}`)), h('main', { class: 'page' }, ...present(kids)));
  scrollTo(0, 0);
}
const table = (heads, rows) => h('div', { class: 'scroll' }, h('table', { class: 'cards' }, h('thead', {}, h('tr', {}, heads.map(t => h('th', {}, t)))), h('tbody', {}, rows)));

async function runs() {
  const my = ++token, list = await api('GET', '/assessments');
  if (my !== token) return;
  page('runs', '評估', h('h1', {}, '評估'), list.length ? table(['法規', '工作規則', '狀態'], list.map(r => h('tr', {},
    h('td', {}, h('button', { class: 'link', onclick: act(() => open(r.id)) }, r.lawName), h('div', { class: 'small soft' }, `${r.modifiedOn} 修正`)),
    h('td', {}, `${r.rulebook} 第 ${r.versionNo} 版`),
    h('td', {}, h('span', {}, STATE[r.status] + (r.status === 'REVIEW' ? (r.open ? `，${r.open} 項待決定` : '，待發布') : ''))))))
    : h('div', { class: 'start' }, h('p', {}, '還沒有評估。先選一次修法，再和公司的工作規則比對。'), h('button', { class: 'main', onclick: act(laws) }, '查看法規修正')));
}
async function laws() {
  const my = ++token, [amends, books] = await Promise.all([api('GET', '/amendments'), api('GET', '/rulebooks')]);
  if (my !== token) return;
  const go = can('LEGAL') && books.length > 0, book = h('select', {}, books.map(b => h('option', { value: b.id }, `${b.name}（第 ${b.versionNo} 版，${b.articles} 條）`)));
  page('laws', '法規修正', h('div', { class: 'top' }, h('h1', {}, '法規修正'), go && h('label', {}, '比對的工作規則', book)),
    can('LEGAL') && !books.length && amends.length > 0 && h('div', { class: 'note' }, h('b', {}, '還沒有工作規則'), h('p', {}, '到「匯入資料」上傳後，才能評估影響。')),
    amends.length ? table(['法規', '施行', '修正條文', ''], amends.map(a => h('tr', {},
      h('td', {}, h('button', { class: 'link', onclick: act(() => amendment(a)) }, a.lawName), h('div', { class: 'small soft' }, `${a.modifiedOn} 修正`)),
      h('td', {}, a.unknown ? h('span', { class: 'late' }, '施行日待人工確認') : a.pending ? h('b', {}, '已公布，施行日未定') : `${a.effectiveOn} 施行`),
      h('td', {}, `${a.changes} 條`),
      h('td', { class: 'go' }, go && h('button', { onclick: act(async () => { const { id } = await api('POST', '/assessments', { amendmentId: a.id, rulebookId: book.value }); await open(id); }) }, '評估影響')))))
      : h('div', { class: 'start' }, h('p', {}, '還沒有修法紀錄。同一部法規要先後匯入舊版與新版，才能比對。'), can('LEGAL') && h('button', { class: 'main', onclick: act(imports) }, '匯入資料')));
}
async function imports() {
  token++;
  const n = h('input', { required: true, maxlength: 100, autocomplete: 'off' }), d = h('input', { type: 'date', required: true }), f = h('input', { type: 'file', accept: '.txt,.docx', required: true });
  const law = h('input', { type: 'file', accept: '.json', multiple: true, onchange: async ev => {
    const files = [...ev.target.files], failed = []; let made = 0; ev.target.disabled = true;
    for (const x of files) { const b = new FormData(); b.append('file', x); try { if ((await api('POST', '/laws', b)).outcome === 'AMENDED') made++; } catch (e) { failed.push(`${x.name}：${e.message}`); } }
    ev.target.disabled = false; ev.target.value = '';
    say(failed.length ? failed.join('；') : `已匯入 ${files.length} 個檔案，發現 ${made} 次修正`, failed.length > 0);
  } });
  page('import', '匯入資料', h('h1', {}, '匯入資料'),
    h('form', { class: 'form', onsubmit: act(async () => { const b = new FormData(); b.append('name', n.value); b.append('effectiveOn', d.value); b.append('file', f.files[0]); await api('POST', '/rulebooks', b); await laws(); say('已匯入工作規則'); }) },
      h('h2', {}, '工作規則'), h('label', {}, '工作規則名稱', n), h('label', {}, '現行版本施行日', d), h('label', {}, '檔案（.txt 或 .docx）', f), h('button', { class: 'main' }, '匯入工作規則')),
    h('section', { class: 'form' }, h('h2', {}, '法規'), h('label', {}, '法規 JSON（可一次選多個，請依時間先後匯入）', law), h('p', { class: 'small soft' }, '大量匯入請用 tools/import_laws.py。')));
}

const marks = segs => segs.map(s => s.op === '=' ? s.text : h(s.op === '+' ? 'ins' : 'del', {}, s.text));
async function amendment(a) {
  const my = ++token, cs = await api('GET', `/amendments/${a.id}`);
  if (my !== token) return;
  page('laws', a.lawName, h('div', {}, h('h1', {}, a.lawName), h('p', { class: 'soft' }, `${a.modifiedOn} 修正，共 ${cs.length} 條`)), cs.map(c => {
    const on = h('input', { type: 'date', required: true }), why = h('input', { required: true, maxlength: 300 });
    return h('section', { class: 'article' }, h('div', {}, h('h2', {}, `第 ${c.articleNo} 條`), h('p', { class: 'small' }, effective(c.effective))), h('div', {},
      h('p', { class: 'law' }, marks(c.diff)), h('p', { class: 'small soft' }, `施行日依據：${c.effective.basis}`),
      c.effective.status === 'UNKNOWN' && can('LEGAL') && h('form', { class: 'row', onsubmit: act(async () => { await api('POST', `/amendments/${a.id}/articles/${c.articleNo}/effective-date`, { on: on.value, basis: why.value }); await amendment(a); say('已確認施行日'); }) },
        h('label', {}, '施行日', on), h('label', { class: 'wide' }, '依據（公報或公告文號）', why), h('button', {}, '確認施行日'))));
  }));
}

async function open(id, at) {
  const my = ++token;
  let v = await api('GET', `/assessments/${id}`);
  if (v.status === 'RUNNING' && !v.jobError) page('runs', '評估中', h('div', {}, h('h1', {}, v.lawName), h('p', { class: 'soft' }, `${v.modifiedOn} 修正，比對 ${v.rulebook}`)),
    h('div', { class: 'note', role: 'status' }, h('b', {}, '正在逐條比對…'), h('p', {}, `${v.changes.length} 條修正，${v.rules.length} 條工作規則。可以先離開，完成後會列在「評估」。`)),
    can('LEGAL') && h('div', {}, h('button', { onclick: act(async () => { await api('POST', `/assessments/${id}/cancel`); await runs(); }) }, '取消評估')));
  while (v.status === 'RUNNING' && !v.jobError) {
    await new Promise(r => setTimeout(r, 1000));
    if (my !== token) return;
    v = await api('GET', `/assessments/${id}`);
  }
  const trail = await api('GET', `/assessments/${id}/audit`);
  if (my === token) assessment(v, trail, at);
}
function assessment(v, trail, at) {
  const left = v.items.filter(i => i.status === 'OPEN').length, review = v.status === 'REVIEW', took = v.items.filter(i => i.status === 'ACCEPTED');
  const by = new Map(v.changes.map(c => [c.seq, c])), undated = s => v.changes.some(c => c.effective.status === s);
  const waiting = took.some(i => i.changeNos.some(n => by.get(n)?.effective.status !== 'DATED'));
  const dates = [...new Set(v.changes.filter(c => c.effective.on).map(c => c.effective.on))].sort();
  const effect = undated('UNKNOWN') ? '施行日待人工確認' : undated('PENDING') ? '已公布，施行日未定' : `${dates.join('、')} 施行`;
  const hint = undated('UNKNOWN') ? '有條文的施行日需要人工確認。到「法規修正」開啟這次修法，填入日期與依據後才能發布。' : undated('PENDING') ? '目前仍適用舊規定。可以先審閱並保存草案，施行日確定後才能發布。' : null;
  const late = v.status === 'REVIEW' && v.items.some(i => i.timing.code === 'NOW');
  const next = !review ? null : left ? `還有 ${left} 項待決定` : !took.length ? '沒有採用任何修改，不需要發布' : waiting ? '全部決定完成，等施行日確定後才能發布' : can('APPROVER') ? '全部決定完成，可以發布' : '全部決定完成，等核准者發布';
  const name = i => { const r = v.rules.find(x => x.no === i.ruleNo); return r ? [`第 ${r.no} 條`, r.title] : ['新增條文', `因應第 ${by.get(i.changeNos[0])?.articleNo} 條`]; };
  const index = h('ol', { class: 'index', 'aria-label': '受影響的條文' }), stage = h('div', { class: 'clause' }), side = h('aside', { class: 'why', 'aria-label': '判斷依據' });
  const go = i => {
    index.replaceChildren(...v.items.map(x => { const [a, b] = name(x), st = { OPEN: '待決定', ACCEPTED: '已採用', DISMISSED: '不修改' }[x.status]; return h('li', {}, h('button', { class: x.status, 'aria-current': String(x === i), 'aria-label': `${a} ${b || ''}，${st}`, title: st, onclick: () => go(x) }, a, h('span', { class: 't' }, b))); }));
    clause(v, i, name(i), stage, side, review && can('LEGAL'));
  };
  page('runs', v.lawName, h('div', { class: 'top' }, h('h1', {}, v.lawName),
    h('div', { class: 'row' },
      took.length > 0 && h('button', { onclick: act(async () => { const url = URL.createObjectURL(await api('GET', `/assessments/${v.id}/comparison.docx`)); h('a', { href: url, download: '修正條文對照表.docx' }).click(); setTimeout(() => URL.revokeObjectURL(url), 1000); }) }, '下載修正條文對照表'),
      review && can('APPROVER') && h('button', { class: 'main', disabled: left > 0 || !took.length || waiting, onclick: act(async () => { await api('POST', `/assessments/${v.id}/publish`); await open(v.id); say('已發布新版工作規則'); }) }, '核准並發布'))),
    h('dl', { class: 'facts' }, [['修正', v.modifiedOn], ['施行', effect, late && 'late'], ['比對', `${v.rulebook} 第 ${v.rulebookVersion} 版`], ['進度', next || STATE[v.status]]].map(([a, b, c]) => h('div', { class: c }, h('dt', {}, a), h('dd', { role: a === '進度' ? 'status' : null }, b)))),
    v.jobError && h('p', { class: 'note bad' }, `評估失敗：${v.jobError}。請取消後重新開始。`),
    hint && v.status === 'REVIEW' && h('p', { class: 'note' }, hint), v.notices.map(n => h('p', { class: 'note' }, n)),
    v.items.length > 0 ? h('div', { class: 'review' }, index, stage, side) : v.status !== 'RUNNING' && h('p', {}, '沒有找到需要處理的條文。'),
    h('details', {}, h('summary', {}, '評估過程與紀錄'), h('div', { class: 'small stack' }, h('p', {}, v.engine === 'AGENT' ? `模型 ${v.model}，呼叫 ${v.llmCalls} 次，${Number(v.tokens).toLocaleString('zh-TW')} tokens，${(v.durationMs / 1000).toFixed(1)} 秒` : '只使用程式掃描'),
      h('ul', {}, trail.map(t => h('li', {}, `${new Date(t.at).toLocaleString('zh-TW')}　${t.actor}　${EVENT[t.action] || t.action}`))),
      (review || v.jobError) && can('LEGAL') && h('div', {}, h('button', { class: 'danger', onclick: act(async () => { await api('POST', `/assessments/${v.id}/cancel`); await runs(); say('已取消'); }) }, '取消評估')))));
  if (v.items.length) go(v.items.find(i => i.id === at) || v.items.find(i => i.status === 'OPEN') || v.items[0]);
}
/** 逐字比對；中間只隔一兩個相同字時併成一段，免得修訂標記太碎。 */
function compare(a, b) {
  if (a.length * b.length > 4e6) return [{ op: '-', text: a }, { op: '+', text: b }];
  const w = b.length + 1, t = new Uint16Array((a.length + 1) * w);
  for (let i = a.length - 1; i >= 0; i--) for (let j = b.length - 1; j >= 0; j--) t[i * w + j] = a[i] === b[j] ? t[(i + 1) * w + j + 1] + 1 : Math.max(t[(i + 1) * w + j], t[i * w + j + 1]);
  const raw = [], put = (op, c) => { const l = raw.at(-1); if (l?.op === op) l.text += c; else raw.push({ op, text: c }); };
  let i = 0, j = 0;
  while (i < a.length || j < b.length) {
    if (i < a.length && j < b.length && a[i] === b[j]) { put('=', a[i++]); j++; }
    else if (j === b.length || (i < a.length && t[(i + 1) * w + j] >= t[i * w + j + 1])) put('-', a[i++]); else put('+', b[j++]);
  }
  const out = []; let del = '', add = '';
  const flush = () => { if (del) out.push({ op: '-', text: del }); if (add) out.push({ op: '+', text: add }); del = add = ''; };
  raw.forEach((s, n) => {
    if (s.op === '-') del += s.text; else if (s.op === '+') add += s.text;
    else if (s.text.length < 3 && (del || add) && n < raw.length - 1) { del += s.text; add += s.text; } else { flush(); out.push(s); }
  });
  flush();
  return out;
}
/** 從條文取出數量，例如「十四星期」→ {n: 14, unit: '星期'}。只用來畫圖，查核由後端負責。 */
function amounts(t) {
  const D = '零一二三四五六七八九', num = z => /^\d+$/.test(z) ? +z : [...z.replace('兩', '二')].reduce(([sum, cur], c) => c === '百' ? [sum + (cur || 1) * 100, 0] : c === '十' ? [sum + (cur || 1) * 10, 0] : [sum, D.indexOf(c)], [0, 0]).reduce((a, b) => a + b);
  return [...t.matchAll(/([0-9]+|[零一二兩三四五六七八九十百]+)(星期|週|個月|日|天|歲|年|小時|次)/g)].map(m => ({ n: num(m[1]), unit: { 週: '星期', 天: '日' }[m[2]] || m[2], at: m.index, end: m.index + m[0].length }));
}
/** 依修訂標記的位置，找出同一處被改掉的數量，例如「八星期」→「十四星期」。 */
function shifts(segs) {
  const from = amounts(segs.filter(s => s.op !== '+').map(s => s.text).join('')), to = amounts(segs.filter(s => s.op !== '-').map(s => s.text).join('')), out = [];
  let o = 0, n = 0;
  for (let k = 0; k < segs.length; k++) {
    if (segs[k].op === '=') { o += segs[k].text.length; n += segs[k].text.length; continue; }
    let oe = o, ne = n;
    for (; k < segs.length && segs[k].op !== '='; k++) segs[k].op === '-' ? oe += segs[k].text.length : ne += segs[k].text.length;
    k--;
    const a = from.find(q => q.at <= oe && q.end > o), b = to.find(q => q.at <= ne && q.end > n);
    if (a && b && a.unit === b.unit && a.n !== b.n) out.push({ from: a.n, to: b.n, unit: a.unit });
    o = oe; n = ne;
  }
  return out;
}
/** 標準線圖。草稿的新數量必須和法條同一處修正的新數量相同才畫，對不上就不畫。 */
function level(old, text, changes) {
  const drafts = shifts(compare(old, text)), laws = changes.flatMap(c => shifts(c.diff));
  const draft = drafts.find(d => laws.some(l => l.unit === d.unit && l.to === d.to));
  if (!draft) return null;
  const same = laws.filter(l => l.unit === draft.unit && l.to === draft.to), law = same.find(l => l.from === draft.from) || same[0];
  const vals = [law.from, law.to, draft.from], lo = Math.min(...vals), hi = Math.max(...vals), y = n => 168 - (n - lo) / (hi - lo) * 92;
  const a = y(law.from), top = y(law.to), mine = y(draft.from) + (law.from === draft.from ? 7 : 0), T = (x, yy, c, t, end) => svg('text', { x, y: yy, class: c, 'text-anchor': end ? 'end' : 'start' }, t);
  return h('figure', { class: 'level' }, svg('svg', { viewBox: '0 14 700 192', role: 'img', 'aria-label': `公司現行 ${draft.from} ${draft.unit}，法定標準由 ${law.from} 改為 ${law.to} ${law.unit}` },
    svg('path', { d: `M0 ${a}H330V${top}H700` }), svg('path', { class: 'rule', d: `M0 ${mine}H430` }), svg('path', { class: 'rule ok', d: `M430 ${mine}V${top + 7}H700` }),
    T(0, mine - 20, 'n r', String(draft.from)), T(0, mine + 25, 'r', `公司現行，${draft.unit}`), T(698, top - 14, 'n', String(law.to), true), T(698, top + 32, '', `法定新標準，${law.unit}`, true),
    T(322, a + (law.from === draft.from ? 32 : 24), 's', `法定原標準 ${law.from}`, true), T(442, (top + mine) / 2 + 12, 'r', `差 ${Math.abs(law.to - draft.from)} ${draft.unit}`)));
}
function clause(v, i, [no, title], stage, side, editable) {
  const rule = v.rules.find(r => r.no === i.ruleNo), changes = v.changes.filter(c => i.changeNos.includes(c.seq)), old = rule?.text ?? '', done = i.status !== 'OPEN';
  const saved = drafts.get(i.id) || {}, first = i.finalText ?? i.proposedText ?? old;
  const text = h('textarea', { value: saved.text ?? first }), art = h('input', { value: saved.no ?? i.finalNo ?? '', placeholder: '例如 13-1…', size: 9, autocomplete: 'off' }), why = h('input', { maxlength: 500, value: saved.why ?? i.reason ?? '', autocomplete: 'off' });
  const red = h('p', { class: 'redline' }), chart = h('div', {}), draw = () => { red.replaceChildren(...present(text.value === old ? [old] : marks(compare(old, text.value)))); chart.replaceChildren(...present([i.status !== 'DISMISSED' && level(old, text.value, changes)])); };
  const keep = () => drafts.set(i.id, { text: text.value, no: art.value, why: why.value });
  text.addEventListener('input', () => { keep(); draw(); }); art.addEventListener('input', keep); why.addEventListener('input', keep);
  draw();
  const send = accept => act(async () => {
    await api('POST', `/assessments/${v.id}/items/${i.id}`, { accept, text: accept ? text.value : null, articleNo: rule ? null : art.value.trim(), reason: why.value.trim() || null });
    drafts.delete(i.id);
    const rest = v.items.filter(x => x.status === 'OPEN' && x !== i), after = rest.find(x => v.items.indexOf(x) > v.items.indexOf(i)) || rest[0] || i, y = scrollY; // 直接帶到下一個待決定的條文
    await open(v.id, after.id); scrollTo(0, y); say(accept ? '已採用修改' : '已決定不修改');
  });
  const label = i.status === 'DISMISSED' ? `不修改（${i.decidedBy}）：${i.reason}` : done ? `修正後條文（${i.decidedBy} 採用）` : i.proposedText ? 'AI 草稿，請核對後再決定' : '目前條文，請判斷是否要修改';
  stage.replaceChildren(...present([h('header', {}, h('h2', {}, rule && title ? `${title}` : no), rule && title && h('span', { class: 'soft' }, `工作規則${no}`), h('p', {}, `${ISSUE[i.issue]}。${when(i.timing)}。`)), chart,
    h('div', { class: 'stack' }, h('h3', {}, label), i.status === 'DISMISSED' ? h('p', { class: 'redline' }, old || '沒有新增條文。') : red),
    editable && [h('details', { open: !i.proposedText && !done ? true : null }, h('summary', {}, '編輯條文文字'), h('label', {}, '修正後條文', text)),
      h('div', { class: 'row' }, !rule && h('label', {}, '新條號', art), h('label', { class: 'wide' }, '說明（不修改時必填）', why)),
      h('div', { class: 'row' }, h('button', { class: 'main', onclick: send(true) }, '採用修改'), h('button', { onclick: send(false) }, '不修改'))]]));
  side.replaceChildren(h('div', {}, h('h3', {}, SOURCE[i.source]), h('p', {}, i.note || '沒有補充說明。'), i.quote && h('p', { class: 'small soft' }, `工作規則原文「${i.quote}」`)),
    ...changes.map(c => h('div', {}, h('h3', {}, `${v.lawName}第 ${c.articleNo} 條，${effective(c.effective)}`), h('p', { class: 'law' }, marks(c.diff)))));
}
login();
