'use strict';

// ---------- 공통 도구 ----------
const $ = (s, r = document) => r.querySelector(s);

function el(tag, attrs, ...kids) {
  const e = document.createElement(tag);
  if (attrs) for (const [k, v] of Object.entries(attrs)) {
    if (v == null || v === false) continue;
    if (k === 'class') e.className = v;
    else if (k === 'text') e.textContent = v;
    else if (k.startsWith('on')) e.addEventListener(k.slice(2), v);
    else if (k === 'value') e.value = v;
    else if (k === 'checked' || k === 'disabled' || k === 'open' || k === 'selected') e[k] = !!v;
    else e.setAttribute(k, v);
  }
  for (const k of kids.flat()) if (k != null && k !== false) e.append(k.nodeType ? k : document.createTextNode(String(k)));
  return e;
}

const put = (node, ...kids) => node.replaceChildren(...kids.flat().filter(k => k != null && k !== false));
const fmt = n => (n == null || n === '') ? '–' : Number(n).toLocaleString('ko-KR');
const clip = (s, n) => s == null ? '' : (String(s).length > n ? String(s).slice(0, n) + '…' : String(s));

async function api(method, path, body) {
  const res = await fetch('/api/' + path, { method, headers: { 'Content-Type': 'application/json' }, body: body ? JSON.stringify(body) : undefined });
  let data = null;
  try { data = await res.json(); } catch (e) { /* 본문 없음 */ }
  if (!res.ok) throw new Error((data && data.error) || ('요청 실패 (' + res.status + ')'));
  return data;
}

function toast(msg, bad) {
  const d = el('div', { class: bad ? 'bad' : '', text: msg });
  $('#toast').append(d);
  setTimeout(() => d.remove(), bad ? 7000 : 2600);
}
const fail = e => toast(e.message || String(e), true);

function confirmBox(title, msg, okLabel, danger) {
  return new Promise(resolve => {
    const m = $('#modal');
    const done = v => { m.hidden = true; m.replaceChildren(); resolve(v); };
    const ok = el('button', { class: danger ? 'danger' : 'primary', text: okLabel, onclick: () => done(true) });
    m.replaceChildren(el('div', { class: 'box', role: 'dialog', 'aria-modal': 'true' },
      el('h2', { text: title }), el('p', { text: msg }),
      el('div', { class: 'row' }, el('button', { text: '취소', onclick: () => done(false) }), ok)));
    m.hidden = false;
    ok.focus();
  });
}

const STATUS = {
  DONE: ['완료', 'ok'], RUNNING: ['실행 중', 'run'], PLANNING: ['구간 계획 중', 'run'], FAILED: ['실패 있음', 'bad'],
  CANCELLED: ['중단됨', 'warn'], INTERRUPTED: ['비정상 종료', 'warn'], READY: ['대기', 'idle']
};
const KIND = { SCAN: '구조 수집', PROFILE: '프로파일링', FULL: '전체 적재', INCR: '증분 동기화', VERIFY: '검증', POST: '후처리' };
const pill = (text, cls) => el('span', { class: 'pill ' + cls, text });
const statusPill = s => { const v = STATUS[s] || [s || '–', 'idle']; return pill(v[0], v[1]); };

const S = { meta: null, pid: null, view: 'home', arg: null, ov: null, timers: [] };
function every(ms, fn) { S.timers.push(setInterval(fn, ms)); }
function clearTimers() { S.timers.forEach(clearInterval); S.timers = []; }
const go = h => { location.hash = h; };
const P = v => '#/p/' + S.pid + '/' + v;

// ---------- 단계 정의 ----------
const STEPS = [
  { key: 'tables', name: '구조 수집·매핑' }, { key: 'profile', name: '프로파일링' }, { key: 'ddl', name: '타깃 테이블 생성' },
  { key: 'load', name: '전체 적재' }, { key: 'rejects', name: '격리 행' }, { key: 'verify', name: '검증' },
  { key: 'incr', name: '증분 동기화' }, { key: 'post', name: '후처리' }
];

function runState(r) {
  if (!r) return null;
  if (r.status === 'RUNNING' || r.status === 'PLANNING') return 'run';
  if (r.status === 'DONE') return 'done';
  return r.status === 'FAILED' ? 'fail' : 'warn';
}

function stepState(key, o) {
  const L = o.last || {};
  switch (key) {
    case 'tables':
      if (runState(L.SCAN) === 'run') return ['run', '소스 구조를 읽는 중'];
      return o.tables ? ['done', `테이블 ${fmt(o.selected)}개 선택 (전체 ${fmt(o.tables)}개)`] : ['', '소스 구조를 아직 읽지 않았습니다'];
    case 'profile':
      if (runState(L.PROFILE) === 'run') return ['run', '실제 값을 조사하는 중'];
      if (!o.profiled) return ['', '실제 값 분포를 조사합니다'];
      return [o.warns ? 'warn' : 'done', o.warns ? `확인할 항목 ${fmt(o.warns)}건` : `테이블 ${fmt(o.profiled)}개 조사 완료`];
    case 'ddl':
      if (o.ddl_error) return ['fail', `생성 실패 ${fmt(o.ddl_error)}개`];
      if (o.selected && o.ddl_created >= o.selected) return ['done', `테이블 ${fmt(o.ddl_created)}개 준비됨`];
      return ['', o.ddl_created ? `${fmt(o.ddl_created)} / ${fmt(o.selected)}개 준비됨` : '타깃에 테이블을 만듭니다'];
    case 'load': {
      const st = runState(L.FULL);
      if (!st) return ['', '아직 적재하지 않았습니다'];
      if (st === 'run') return ['run', `${fmt(o.loaded_rows)}건 적재됨`];
      return [st, st === 'done' ? `${fmt(o.loaded_rows)}건 적재` : `미완료 구간 ${fmt((o.chunks || 0) - (o.chunks_done || 0))}개`];
    }
    case 'rejects':
      if (!L.FULL) return ['', '적재 후 확인합니다'];
      return o.reject_rows ? ['warn', `처리할 행 ${fmt(o.reject_rows)}건`] : ['done', '격리된 행 없음'];
    case 'verify': {
      const st = runState(L.VERIFY);
      if (!st) return ['', '소스와 타깃을 대조합니다'];
      if (st === 'run') return ['run', '대조하는 중'];
      if (o.verify_fail) return ['fail', `불일치 테이블 ${fmt(o.verify_fail)}개`];
      return o.verify_reject ? ['warn', `격리분 차이 테이블 ${fmt(o.verify_reject)}개`] : ['done', `테이블 ${fmt(o.verify_pass)}개 일치`];
    }
    case 'incr': {
      const st = runState(L.INCR);
      if (st === 'run') return ['run', '변경분을 반영하는 중'];
      if (!o.incr_tables) return ['', '선택 단계: 대상 테이블 없음'];
      return [st || '', st ? (L.INCR.note || '') : `대상 테이블 ${fmt(o.incr_tables)}개`];
    }
    case 'post': {
      const st = runState(L.POST);
      if (!st) return ['', 'PK, 인덱스, 체크 제약, FK, 시퀀스'];
      return [st, st === 'run' ? '실행 중' : (L.POST.note || '')];
    }
  }
  return ['', ''];
}

// ---------- 틀 ----------
function drawRail() {
  const rail = $('#rail');
  const kids = [el('a', { class: 'brand', href: '#/' }, 'MigStudio', el('small', { text: '이기종 DB 마이그레이션' })),
    el('a', { class: 'nav' + (S.view === 'home' ? ' on' : ''), href: '#/', text: '연결과 프로젝트' })];
  if (S.pid && S.ov) {
    kids.push(el('div', { class: 'sep' }), el('a', { class: 'nav' + (S.view === 'overview' ? ' on' : ''), href: P('overview'), text: '개요' }));
    kids.push(el('ol', { class: 'steps' }, STEPS.map((s, i) => {
      const [cls, text] = stepState(s.key, S.ov);
      return el('li', null, el('a', { class: 'step' + (S.view === s.key ? ' on' : ''), href: P(s.key) },
        el('i', { class: 'dot ' + cls, text: cls === 'done' ? '✓' : cls === 'fail' ? '!' : String(i + 1) }),
        el('div', null, el('b', { text: s.name }), el('span', { text: text }))));
    })));
    kids.push(el('div', { class: 'sep' }), el('a', { class: 'nav' + (S.view === 'settings' ? ' on' : ''), href: P('settings'), text: '프로젝트 설정' }));
  }
  rail.replaceChildren(...kids);
}

function drawRoute() {
  const r = $('#route');
  if (!S.pid || !S.ov) { r.replaceChildren(el('div', { class: 'title', text: '연결과 프로젝트' })); return; }
  const p = S.ov.project, run = S.ov.running;
  r.replaceChildren(
    el('div', { class: 'title', text: p.name }),
    el('div', { class: 'plaque src', title: p.src_url }, el('b', { text: S.ov.src_label }), el('span', { text: p.src_name + ', 스키마 ' + p.src_schema })),
    el('div', { class: 'flow' + (run ? ' live' : ''), 'aria-hidden': 'true' }),
    el('div', { class: 'plaque tgt', title: p.tgt_url }, el('b', { text: S.ov.tgt_label }), el('span', { text: p.tgt_name + (p.tgt_schema ? ', 스키마 ' + p.tgt_schema : '') })),
    el('div', { class: 'runstate', text: run ? (KIND[run.kind] || run.kind) + ' 실행 중' : '' }));
}

async function refreshFrame() {
  if (!S.pid) return;
  try { S.ov = await api('GET', 'projects/' + S.pid); drawRail(); drawRoute(); } catch (e) { /* 다음 주기에 다시 시도 */ }
}

async function render() {
  clearTimers();
  const m = location.hash.match(/^#\/p\/(\d+)\/(\w+)(?:\/(\d+))?/);
  S.pid = m ? +m[1] : null;
  S.view = m ? m[2] : 'home';
  S.arg = m && m[3] ? +m[3] : null;
  const main = $('#main');
  try {
    if (!S.meta) S.meta = await api('GET', 'meta');
    S.ov = S.pid ? await api('GET', 'projects/' + S.pid) : null;
  } catch (e) {
    S.pid = null; S.ov = null; S.view = 'home';
    fail(e);
  }
  drawRail();
  drawRoute();
  main.replaceChildren();
  if (S.pid) every(3000, refreshFrame);
  try { await (VIEWS[S.view] || VIEWS.home)(main); } catch (e) { main.append(el('div', { class: 'panel' }, el('div', { class: 'empty' }, el('b', { text: '화면을 불러오지 못했습니다' }), e.message))); }
}
window.addEventListener('hashchange', render);

function head(title, lead, ...acts) {
  return el('div', { class: 'head' }, el('div', null, el('h1', { text: title }), lead && el('p', { class: 'lead', text: lead })), el('div', { class: 'acts' }, acts));
}
function panel(title, body, acts, flush) {
  return el('section', { class: 'panel' }, title && el('div', { class: 'ph' }, typeof title === 'string' ? el('h2', { text: title }) : title, acts && el('div', { class: 'acts' }, acts)),
    el('div', { class: 'pb' + (flush ? ' flush' : '') }, body));
}
function table(cols, rows, opts) {
  return el('table', null, el('thead', null, el('tr', null, cols.map(c => el('th', { class: c.num ? 'num' : '', text: c.t })))),
    el('tbody', null, rows.map(r => {
      const tr = el('tr', opts && opts.onrow ? { class: 'pick', onclick: () => opts.onrow(r) } : null, cols.map(c => {
        const v = c.f(r);
        return el('td', { class: (c.num ? 'num ' : '') + (c.cls || '') }, v);
      }));
      if (opts && opts.cls) { const c = opts.cls(r); if (c) tr.classList.add(c); }
      return tr;
    })));
}
const field = (label, input, hint) => el('label', { class: 'f' }, el('span', { text: label }), input, hint && el('em', { text: hint }));

// ---------- 실행 모니터 ----------
function monitor(host, runId, onDone, fresh) {
  let lastLog = 0, samples = [], speeds = [], sawLive = !!fresh, stopped = false, n = 0, idle = false;
  if (host._stop) host._stop();
  host._stop = () => { stopped = true; };
  const title = el('h2'), badge = el('span'), acts = el('div', { class: 'acts' });
  const big = el('div', { class: 'big' }), barIn = el('i'), kv = el('div', { class: 'kv' });
  const spV = el('div', { class: 'v' }), spark = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
  spark.setAttribute('class', 'spark'); spark.setAttribute('viewBox', '0 0 300 54'); spark.setAttribute('preserveAspectRatio', 'none');
  const top = el('div', { class: 'top' }, el('div', { class: 'gauge' }, big, el('div', { class: 'bar' }, barIn), kv),
    el('div', { class: 'speed' }, el('div', { class: 'muted', text: '처리 속도' }), spV, spark));
  const tables = el('div'), log = el('div', { class: 'log' });
  const legend = el('div', { class: 'legend' }, el('span', null, el('i', { class: 'D' }), '완료'), el('span', null, el('i', { class: 'R' }), '실행 중'),
    el('span', null, el('i', { class: 'F' }), '실패'), el('span', null, el('i'), '대기'));
  const box = el('section', { class: 'panel mon' }, el('div', { class: 'ph' }, title, badge, acts), top, tables, log);
  host.replaceChildren(box);

  async function tick() {
    if (stopped || !host.isConnected && n > 0) return;
    if (idle && (n++ % 5)) return;   // 끝난 실행은 가끔만 다시 확인한다
    n++;
    let d;
    try { d = await api('GET', `runs/${runId}?after=${lastLog}`); } catch (e) { return; }
    const live = d.status === 'RUNNING' || d.status === 'PLANNING';
    title.textContent = `${KIND[d.kind] || d.kind} #${d.id}`;
    badge.replaceChildren(statusPill(d.status));
    const loadKind = d.kind === 'FULL' || d.kind === 'INCR' || d.kind === 'VERIFY';
    top.hidden = !loadKind;
    top.classList.toggle('solo', d.kind === 'VERIFY' || !live && speeds.length < 2);
    acts.replaceChildren();
    if (live) acts.append(el('button', { class: 'danger small', text: '중단', onclick: async () => { try { await api('POST', `runs/${runId}/cancel`); toast('중단을 요청했습니다'); } catch (e) { fail(e); } } }));
    if (!live && d.kind === 'FULL' && d.status !== 'DONE')
      acts.append(el('button', { class: 'primary small', text: '미완료 구간만 다시 실행', onclick: async () => { try { await api('POST', `runs/${runId}/retry`); idle = false; sawLive = true; samples = []; toast('미완료 구간을 다시 실행합니다'); refreshFrame(); } catch (e) { fail(e); } } }));

    if (loadKind) {
      const total = d.total || 0, pct = total ? Math.min(100, d.rows * 100 / total) : (d.status === 'DONE' ? 100 : 0);
      const unit = d.kind === 'VERIFY' ? '건 대조' : d.kind === 'INCR' ? '건 반영' : '건 적재';
      big.replaceChildren(fmt(d.rows), el('small', { text: d.kind === 'INCR' ? unit : `/ ${fmt(total)}${unit}` }));
      barIn.style.width = (d.kind === 'INCR' ? (live ? 50 : 100) : pct) + '%';
      const now = d.now, started = Date.parse(d.started.replace(' ', 'T')), ended = d.ended ? Date.parse(d.ended.replace(' ', 'T')) : now;
      const elapsed = Math.max(0, (ended - started) / 1000);
      samples.push({ t: now, r: d.rows });
      if (samples.length > 6) samples.shift();
      let speed = 0;
      if (live && samples.length > 1) {
        const a = samples[0], b = samples[samples.length - 1];
        speed = b.t > a.t ? Math.max(0, (b.r - a.r) * 1000 / (b.t - a.t)) : 0;
        speeds.push(speed);
        if (speeds.length > 90) speeds.shift();
      } else if (!live && elapsed > 0) speed = d.rows / elapsed;
      spV.replaceChildren(fmt(Math.round(speed)), el('small', { text: live ? '건/초' : '건/초 (평균)' }));
      drawSpark(spark, speeds);
      const chunks = d.tables.reduce((a, t) => a + t.chunks, 0), cdone = d.tables.reduce((a, t) => a + t.done, 0), cfail = d.tables.reduce((a, t) => a + t.failed, 0);
      const eta = live && speed > 0 && total > d.rows ? dur((total - d.rows) / speed) : null;
      put(kv,
        el('span', null, '경과', el('b', { text: dur(elapsed) })),
        eta && el('span', null, '남은 시간', el('b', { text: '약 ' + eta })),
        d.kind === 'FULL' && el('span', null, '구간', el('b', { text: `${fmt(cdone)} / ${fmt(chunks)}` })),
        cfail > 0 && el('span', null, '실패', el('b', { text: fmt(cfail), style: 'color:var(--bad)' })),
        d.kind !== 'VERIFY' && el('span', null, '격리', el('b', { text: fmt(d.rejects), style: d.rejects ? 'color:var(--warn)' : '' })));
      put(tables, d.kind === 'VERIFY' ? null : d.kind === 'FULL' ? el('div', { class: 'tl', style: 'padding-top:10px;padding-bottom:10px' }, el('div', { class: 'muted', text: `테이블 ${fmt(d.tables.length)}개` }), el('div'), legend) : null,
        d.kind === 'VERIFY' ? null : d.tables.map(t => {
          const tp = t.total ? Math.min(100, t.rows * 100 / t.total) : (t.done === t.chunks ? 100 : 0);
          const grid = el('div', { class: 'grid', role: 'img', 'aria-label': `구간 ${t.chunks}개 중 ${t.done}개 완료, ${t.failed}개 실패` });
          const g = t.grid.length > 600 ? compress(t.grid, 600) : t.grid;
          for (const ch of g) grid.append(el('i', { class: ch }));
          return el('div', { class: 'tl' },
            el('div', { class: 't' }, el('b', { text: t.src_table }), el('span', { text: '→ ' + t.tgt_table })),
            el('div', { class: 'n' }, fmt(t.rows), el('span', { text: d.kind === 'INCR' ? '변경 반영' : `${tp.toFixed(tp < 100 && tp > 0 ? 1 : 0)}%` + (t.rejects ? `, 격리 ${fmt(t.rejects)}` : '') })),
            grid,
            t.err && el('div', { class: 'err note bad', text: clip(t.err, 400) }));
        }));
    } else tables.replaceChildren();

    for (const l of d.logs) {
      lastLog = Math.max(lastLog, l.id);
      const atEnd = log.scrollTop + log.clientHeight >= log.scrollHeight - 30;
      log.append(el('div', { class: l.lvl }, el('span', { class: 'ts', text: (l.ts || '').slice(11) }), l.msg));
      if (atEnd) log.scrollTop = log.scrollHeight;
    }
    log.hidden = !log.childElementCount;
    idle = !live;
    if (live) sawLive = true;
    else if (sawLive) { sawLive = false; refreshFrame(); if (onDone) onDone(d); }
  }
  tick();
  every(1000, tick);
}

function compress(grid, n) {
  // 구간이 아주 많으면 묶어서 표시한다. 묶음 안에 실패가 하나라도 있으면 실패로 보인다.
  const k = Math.ceil(grid.length / n);
  let out = '';
  for (let i = 0; i < grid.length; i += k) {
    const s = grid.slice(i, i + k);
    out += s.includes('F') ? 'F' : s.includes('R') ? 'R' : s.includes('W') ? 'W' : 'D';
  }
  return out;
}

function drawSpark(svg, v) {
  svg.replaceChildren();
  if (v.length < 2) return;
  const max = Math.max(...v, 1), n = v.length;
  const pts = v.map((y, i) => `${(i * 300 / (n - 1)).toFixed(1)},${(50 - y * 46 / max).toFixed(1)}`).join(' ');
  const mk = (tag, a) => { const e = document.createElementNS('http://www.w3.org/2000/svg', tag); for (const k in a) e.setAttribute(k, a[k]); return e; };
  svg.append(mk('polygon', { points: `0,54 ${pts} 300,54`, fill: '#E2F3F0' }), mk('polyline', { points: pts, fill: 'none', stroke: '#0C7C6E', 'stroke-width': '1.6', 'vector-effect': 'non-scaling-stroke' }));
}

function dur(s) {
  s = Math.round(s);
  if (s < 60) return s + '초';
  if (s < 3600) return Math.floor(s / 60) + '분 ' + (s % 60) + '초';
  return Math.floor(s / 3600) + '시간 ' + Math.floor(s % 3600 / 60) + '분';
}

/** 실행 버튼과 최근 실행 모니터를 묶은 영역. */
function runArea(main, kind, label, onDone, confirmMsg, quietWhenDone) {
  const host = el('div');
  const btn = el('button', { class: 'primary', text: label, onclick: async () => {
    if (confirmMsg && !(await confirmBox(label, confirmMsg, label))) return;
    try {
      const r = await api('POST', `projects/${S.pid}/runs`, { kind });
      host.hidden = false;
      monitor(host, r.id, onDone, true);
      refreshFrame();
    } catch (e) { fail(e); }
  } });
  const last = S.ov.last && S.ov.last[kind];
  if (last && quietWhenDone && last.status === 'DONE') host.hidden = true;
  else if (last) monitor(host, last.id, onDone, false);
  return { btn, host };
}

// ---------- 화면: 연결과 프로젝트 ----------
const VIEWS = {};

VIEWS.home = async main => {
  const [conns, projects] = await Promise.all([api('GET', 'connections'), api('GET', 'projects')]);
  const dialect = id => (S.meta.dialects.find(d => d.id === id) || { label: id });
  main.append(head('연결과 프로젝트', 'DB 연결을 등록하고, 소스와 타깃을 골라 이관 프로젝트를 만듭니다.',
    el('button', { text: '견본 프로젝트 만들기', title: 'DB 없이 전체 흐름을 확인할 수 있는 인사·급여 견본 데이터를 만듭니다', onclick: async e => {
      e.target.disabled = true;
      try { const r = await api('POST', 'demo'); toast('견본 데이터 42만 건을 만들었습니다'); go(`#/p/${r.project_id}/overview`); } catch (x) { fail(x); e.target.disabled = false; }
    } })));

  const projHost = el('div'), connHost = el('div');
  const projBody = projects.length ? table([
    { t: '프로젝트', f: p => el('a', { href: `#/p/${p.id}/overview`, text: p.name }) },
    { t: '소스', f: p => el('span', null, pill(dialect(p.src_dialect).label, 'src'), ' ', p.src_name + ' / ' + p.src_schema) },
    { t: '타깃', f: p => el('span', null, pill(dialect(p.tgt_dialect).label, 'tgt'), ' ', p.tgt_name + (p.tgt_schema ? ' / ' + p.tgt_schema : '')) },
    { t: '만든 날', f: p => (p.created || '').slice(0, 10) }
  ], projects) : el('div', { class: 'empty' }, el('b', { text: '프로젝트가 없습니다' }), conns.length >= 2 ? '소스와 타깃 연결을 골라 프로젝트를 만드십시오.' : '먼저 아래에서 소스와 타깃 연결을 등록하십시오. 바로 살펴보려면 견본 프로젝트를 만들면 됩니다.');
  main.append(panel('프로젝트', [projBody, projHost], el('button', { class: 'small', text: '새 프로젝트', disabled: conns.length < 2, onclick: () => projHost.replaceChildren(projectForm(null, conns, r => go(`#/p/${r.id}/tables`))) }), true));

  const connBody = conns.length ? table([
    { t: '이름', f: c => c.name },
    { t: 'DB 종류', f: c => dialect(c.dialect).label },
    { t: '접속 URL', f: c => clip(c.url, 70), cls: 'name' },
    { t: '계정', f: c => c.uname },
    { t: '', f: c => el('div', { class: 'row', style: 'justify-content:flex-end' },
      el('button', { class: 'small', text: '수정', onclick: () => connHost.replaceChildren(connForm(c)) }),
      el('button', { class: 'small danger', text: '삭제', onclick: async () => {
        if (!(await confirmBox('연결 삭제', `"${c.name}" 연결 정보를 지웁니다. DB 자체에는 영향이 없습니다.`, '연결 삭제', true))) return;
        try { await api('DELETE', 'connections/' + c.id); render(); } catch (e) { fail(e); }
      } })) }
  ], conns) : el('div', { class: 'empty' }, el('b', { text: '등록된 연결이 없습니다' }), 'Oracle, PostgreSQL, DB2 for i, MySQL, SQL Server를 소스나 타깃으로 등록할 수 있습니다.');
  main.append(panel('DB 연결', [connBody, connHost], el('button', { class: 'small', text: '새 연결', onclick: () => connHost.replaceChildren(connForm(null)) }), true));

  main.append(panel('JDBC 드라이버', table([
    { t: 'DB 종류', f: d => d.label },
    { t: '상태', f: d => d.driver_ok ? pill('사용 가능', 'ok') : pill('드라이버 없음', 'warn') },
    { t: '필요한 파일', f: d => d.driver_ok ? d.driver_hint : `프로그램 폴더의 drivers 폴더에 ${d.driver_hint} 파일을 넣으면 바로 인식합니다` }
  ], S.meta.dialects), null, true));
};

function connForm(c) {
  c = c || { dialect: 'oracle' };
  const name = el('input', { type: 'text', value: c.name || '' }), url = el('input', { type: 'text', value: c.url || '' });
  const uname = el('input', { type: 'text', value: c.uname || '', autocomplete: 'off' }), pwd = el('input', { type: 'password', autocomplete: 'new-password', placeholder: c.id ? '바꿀 때만 입력' : '' });
  const hint = el('em');
  const dia = el('select', { onchange: () => setHint() }, S.meta.dialects.map(d => el('option', { value: d.id, text: d.label, selected: d.id === c.dialect })));
  function setHint() {
    const d = S.meta.dialects.find(x => x.id === dia.value);
    hint.textContent = '형식: ' + d.url_hint + (d.driver_ok ? '' : '  (드라이버 없음: drivers 폴더에 ' + d.driver_hint + ' 필요)');
  }
  setHint();
  const result = el('span', { class: 'muted' });
  const body = () => ({ id: c.id, name: name.value, dialect: dia.value, url: url.value, uname: uname.value, pwd: pwd.value });
  return el('div', { class: 'pb', style: 'border-top:1px solid var(--line-soft);padding:16px' },
    el('div', { class: 'form' },
      field('연결 이름', name), field('DB 종류', dia),
      el('label', { class: 'f wide' }, el('span', { text: '접속 URL' }), url, hint),
      field('계정', uname), field('비밀번호', pwd, '암호화해서 이 PC의 data 폴더에만 저장합니다')),
    el('div', { class: 'row', style: 'margin-top:14px' },
      el('button', { class: 'primary', text: '연결 저장', onclick: async () => { try { await api('POST', 'connections', body()); toast('연결을 저장했습니다'); S.meta = null; render(); } catch (e) { fail(e); } } }),
      el('button', { text: '접속 시험', onclick: async e => {
        e.target.disabled = true; result.textContent = '접속하는 중…';
        try { const r = await api('POST', 'connections/test', body()); result.textContent = r.ok ? `접속 성공: ${r.product} (${r.ms}ms)` : '접속 실패: ' + r.error; result.style.color = r.ok ? 'var(--ok)' : 'var(--bad)'; }
        catch (x) { result.textContent = x.message; result.style.color = 'var(--bad)'; }
        e.target.disabled = false;
      } }), result));
}

function projectForm(p, conns, onSaved) {
  const isNew = !p;
  p = p || { chunk_rows: 50000, par_n: 4, batch_rows: 2000, fetch_rows: 5000, reject_limit: 1000 };
  const opt = sel => conns.map(c => el('option', { value: c.id, text: `${c.name} (${(S.meta.dialects.find(d => d.id === c.dialect) || {}).label || c.dialect})`, selected: c.id === sel }));
  const name = el('input', { type: 'text', value: p.name || '' });
  const src = el('select', null, opt(p.src_conn)), tgt = el('select', null, opt(p.tgt_conn || (conns[1] && conns[1].id)));
  const sList = el('datalist', { id: 'dl-src' }), tList = el('datalist', { id: 'dl-tgt' });
  const sSch = el('input', { type: 'text', value: p.src_schema || '', list: 'dl-src' }), tSch = el('input', { type: 'text', value: p.tgt_schema || '', list: 'dl-tgt' });
  const filt = el('input', { type: 'text', value: p.table_filter || '', placeholder: '예: HR_%' });
  const nc = el('select', null, [['', '타깃 DB 관례에 맞춤'], ['LOWER', '소문자'], ['UPPER', '대문자'], ['KEEP', '소스 그대로']].map(([v, t]) => el('option', { value: v, text: t, selected: (p.name_case || '') === v && !isNew })));
  const numIn = (k) => el('input', { type: 'number', value: p[k] });
  const chunk = numIn('chunk_rows'), par = numIn('par_n'), batch = numIn('batch_rows'), fetchN = numIn('fetch_rows'), rej = numIn('reject_limit');
  const copy = el('select', null, el('option', { value: '1', text: 'COPY (기본)', selected: p.use_copy !== false }), el('option', { value: '0', text: '배치 INSERT', selected: p.use_copy === false }));
  const load = (sel, list) => async () => {
    try { const s = await api('GET', `connections/${sel.value}/schemas`); list.replaceChildren(...s.map(x => el('option', { value: x }))); toast(`스키마 ${s.length}개를 불러왔습니다. 입력란에서 고르십시오.`); } catch (e) { fail(e); }
  };
  return el('div', { class: 'pb', style: isNew ? 'border-top:1px solid var(--line-soft);padding:16px' : '' }, sList, tList,
    el('div', { class: 'form' },
      el('label', { class: 'f wide' }, el('span', { text: '프로젝트 이름' }), name),
      field('소스 연결', src), field('타깃 연결', tgt),
      field('소스 스키마', el('div', { class: 'row', style: 'flex-wrap:nowrap' }, sSch, el('button', { class: 'small', text: '불러오기', onclick: load(src, sList) }))),
      field('타깃 스키마', el('div', { class: 'row', style: 'flex-wrap:nowrap' }, tSch, el('button', { class: 'small', text: '불러오기', onclick: load(tgt, tList) })), 'PostgreSQL은 없으면 새로 만듭니다'),
      field('테이블 이름 조건', filt, '비워 두면 스키마의 모든 테이블'), field('타깃 이름 대소문자', nc),
      field('구간 크기(행)', chunk, '한 구간이 재시작 단위입니다'), field('병렬 수', par, '소스·타깃 동시 접속 수'),
      field('배치 크기(행)', batch), field('한 번에 읽는 행 수', fetchN), field('테이블당 격리 한도', rej, '넘으면 그 구간을 실패로 처리'),
      field('PostgreSQL 타깃 적재 방식', copy, 'COPY가 거부한 구간은 자동으로 배치 INSERT로 다시 넣습니다')),
    el('div', { class: 'row', style: 'margin-top:14px' },
      el('button', { class: 'primary', text: isNew ? '프로젝트 만들기' : '설정 저장', onclick: async () => {
        try {
          const r = await api('POST', 'projects', { id: p.id, name: name.value, src_conn: +src.value, tgt_conn: +tgt.value, src_schema: sSch.value, tgt_schema: tSch.value,
            table_filter: filt.value, name_case: nc.value, chunk_rows: +chunk.value, par_n: +par.value, batch_rows: +batch.value, fetch_rows: +fetchN.value, reject_limit: +rej.value, use_copy: copy.value === '1' });
          toast(isNew ? '프로젝트를 만들었습니다' : '설정을 저장했습니다');
          onSaved(r);
        } catch (e) { fail(e); }
      } })));
}

VIEWS.settings = async main => {
  const conns = await api('GET', 'connections');
  main.append(head('프로젝트 설정', '연결이나 스키마를 바꾼 뒤에는 구조를 다시 수집해야 합니다.'));
  main.append(panel(null, projectForm(S.ov.project, conns, () => render())));
  main.append(panel('프로젝트 삭제', el('div', { class: 'row' }, el('span', { class: 'muted', text: '매핑, 실행 이력, 검증 결과가 함께 지워집니다. 소스와 타깃 DB의 데이터는 건드리지 않습니다.' }),
    el('button', { class: 'danger', text: '프로젝트 삭제', onclick: async () => {
      if (!(await confirmBox('프로젝트 삭제', `"${S.ov.project.name}" 프로젝트와 이력을 모두 지웁니다. 되돌릴 수 없습니다.`, '프로젝트 삭제', true))) return;
      try { await api('DELETE', 'projects/' + S.pid); go('#/'); } catch (e) { fail(e); }
    } }))));
};

// ---------- 화면: 개요 ----------
VIEWS.overview = async main => {
  const o = S.ov;
  main.append(head(o.project.name, `${o.src_label}에서 ${o.tgt_label}(으)로 옮기는 작업의 현재 위치입니다. 단계를 누르면 해당 화면으로 갑니다.`));
  const pct = o.src_rows ? Math.min(100, (o.loaded_rows || 0) * 100 / o.src_rows) : 0;
  main.append(el('section', { class: 'panel' }, el('div', { class: 'figs' },
    el('div', { class: 'fig' }, el('span', { text: '이관 대상 테이블' }), el('b', null, fmt(o.selected), el('small', { text: `개, 컬럼 ${fmt(o.columns)}개` }))),
    el('div', { class: 'fig' }, el('span', { text: '소스 행 수' }), el('b', null, o.src_rows ? fmt(o.src_rows) : '–', el('small', { text: o.src_rows ? '건' : '프로파일링 후 표시' }))),
    el('div', { class: 'fig' }, el('span', { text: '적재된 행' }), el('b', null, fmt(o.loaded_rows || 0), el('small', { text: o.src_rows ? `건, ${pct.toFixed(1)}%` : '건' })), el('div', { class: 'bar thin' }, el('i', { style: `width:${pct}%` }))),
    el('div', { class: 'fig' }, el('span', { text: '격리된 행' }), el('b', { style: o.reject_rows ? 'color:var(--warn)' : '' }, fmt(o.reject_rows || 0), el('small', { text: '건' }))),
    el('div', { class: 'fig' }, el('span', { text: '검증' }), el('b', { style: o.verify_fail ? 'color:var(--bad)' : '' }, o.last.VERIFY ? fmt(o.verify_pass || 0) : '–', el('small', { text: o.last.VERIFY ? `개 일치, ${fmt(o.verify_fail || 0)}개 불일치` + (o.verify_reject ? `, ${fmt(o.verify_reject)}개 격리분 차이` : '') : '아직 안 함' }))))));
  main.append(el('section', { class: 'panel' }, el('div', { class: 'linemap' }, STEPS.map((s, i) => {
    const [cls, text] = stepState(s.key, o);
    return el('a', { class: 'stop ' + cls, href: P(s.key) }, el('div', { class: 'no' }, el('i'), `${i + 1}단계`), el('b', { text: s.name }), el('p', { text }));
  }))));
  const runs = await api('GET', `projects/${S.pid}/runs`);
  main.append(panel('실행 이력', runs.length ? el('div', { class: 'scroll', style: 'max-height:360px' }, table([
    { t: '번호', f: r => '#' + r.id }, { t: '작업', f: r => KIND[r.kind] || r.kind }, { t: '상태', f: r => statusPill(r.status) },
    { t: '시작', f: r => r.started }, { t: '종료', f: r => r.ended || '–' }, { t: '결과', f: r => r.note || '' }
  ], runs, { onrow: r => go(P('run') + '/' + r.id) })) : el('div', { class: 'empty', text: '아직 실행한 작업이 없습니다. 1단계부터 차례로 진행하십시오.' }), null, true));
};

VIEWS.run = async main => {
  main.append(head('실행 상세', null, el('button', { text: '개요로', onclick: () => go(P('overview')) })));
  const host = el('div');
  main.append(host);
  monitor(host, S.arg);
};

// ---------- 화면: 구조 수집·매핑 ----------
VIEWS.tables = async main => {
  const reload = () => render();
  const scan = runArea(main, 'SCAN', S.ov.tables ? '구조 다시 수집' : '소스 구조 수집', reload,
    S.ov.tables ? '소스 구조를 다시 읽으면 지금까지 고친 매핑(타깃 이름, 타입, 변환 규칙)이 초기화됩니다.' : null, true);
  main.append(head('구조 수집·매핑', '소스의 테이블과 컬럼을 읽어 타깃 타입으로 옮긴 결과입니다. 타깃 이름, 타입, 변환 규칙은 여기서 고칩니다.', scan.btn));
  main.append(scan.host);

  const [tables, rules] = await Promise.all([api('GET', `projects/${S.pid}/tables`), api('GET', `projects/${S.pid}/rules`)]);
  main.append(rulesPanel(rules, reload));
  if (!tables.length) {
    main.append(el('section', { class: 'panel' }, el('div', { class: 'empty' }, el('b', { text: '아직 소스 구조를 읽지 않았습니다' }), '위의 "소스 구조 수집"을 누르면 테이블, 컬럼, PK, 인덱스, FK를 읽어 옵니다.')));
    return;
  }
  const detail = el('div');
  let current = S.arg || tables[0].id;
  const list = el('div', { class: 'scroll' });
  function drawList() {
    list.replaceChildren(table([
      { t: '', cls: 'tight', f: t => el('input', { type: 'checkbox', checked: t.selected, 'aria-label': t.src_table + ' 이관 대상', onclick: async e => {
        e.stopPropagation(); t.selected = e.target.checked;
        try { await api('POST', 'tables/' + t.id, { selected: t.selected }); refreshFrame(); } catch (x) { fail(x); }
      } }) },
      { t: '소스 테이블', cls: 'name', f: t => t.src_table },
      { t: '행 수', num: true, f: t => t.src_rows == null ? '–' : fmt(t.src_rows) },
      { t: '주의', num: true, f: t => t.warns ? pill(fmt(t.warns), 'warn') : '' }
    ], tables, { onrow: t => { current = t.id; drawList(); showTable(detail, t.id); }, cls: t => t.id === current ? 'sel' : '' }));
  }
  drawList();
  const all = v => async () => { try { await api('POST', `projects/${S.pid}/tables/select`, { selected: v }); render(); } catch (e) { fail(e); } };
  main.append(el('div', { class: 'split' },
    el('section', { class: 'panel' }, el('div', { class: 'ph' }, el('h2', { text: `테이블 ${fmt(tables.length)}개` }),
      el('div', { class: 'acts' }, el('button', { class: 'small', text: '전체 선택', onclick: all(true) }), el('button', { class: 'small', text: '전체 해제', onclick: all(false) }))), list),
    detail));
  showTable(detail, current);
};

function rulesPanel(rules, reload) {
  const tp = el('input', { type: 'text', placeholder: '예: NUMBER(8)' }), cp = el('input', { type: 'text', placeholder: '예: *_YMD' });
  const tt = el('input', { type: 'text', placeholder: '예: date' }), tr = el('input', { type: 'text', placeholder: '예: NUM8_TO_DATE', list: 'dl-tr' });
  const body = el('div', null,
    el('p', { class: 'muted', style: 'padding:12px 16px 0', text: '소스 타입이나 컬럼 이름이 패턴에 맞으면 기본 타입 변환 대신 이 규칙을 씁니다. *는 임의 문자열이고, 위에 있는 규칙이 먼저 적용됩니다.' }),
    rules.length ? table([
      { t: '소스 타입 패턴', cls: 'name', f: r => r.type_pat || '(모든 타입)' }, { t: '컬럼명 패턴', cls: 'name', f: r => r.col_pat || '(모든 컬럼)' },
      { t: '타깃 타입', cls: 'name', f: r => r.tgt_type || '(기본 변환)' }, { t: '변환 규칙', cls: 'name', f: r => r.transform || '없음' },
      { t: '', f: r => el('button', { class: 'small danger', text: '삭제', onclick: async () => { try { await api('DELETE', 'rules/' + r.id); reload(); } catch (e) { fail(e); } } }) }
    ], rules) : null,
    el('div', { class: 'row', style: 'padding:12px 16px;flex-wrap:nowrap;align-items:flex-end' },
      field('소스 타입 패턴', tp), field('컬럼명 패턴', cp), field('타깃 타입', tt), field('변환 규칙', tr),
      el('button', { text: '규칙 추가', onclick: async () => {
        try { await api('POST', `projects/${S.pid}/rules`, { type_pat: tp.value, col_pat: cp.value, tgt_type: tt.value, transform: tr.value }); reload(); } catch (e) { fail(e); }
      } }),
      el('button', { class: 'primary', text: '전체 컬럼에 다시 적용', onclick: async () => {
        if (!(await confirmBox('규칙 다시 적용', '모든 컬럼의 타깃 타입과 변환 규칙을 규칙 기준으로 다시 계산합니다. 손으로 고친 타입은 덮어씁니다.', '다시 적용'))) return;
        try { const r = await api('POST', `projects/${S.pid}/rules/apply`); toast(`컬럼 ${r.changed}개가 바뀌었습니다`); reload(); } catch (e) { fail(e); }
      } })));
  return el('details', { class: 'panel', open: rules.length > 0 && rules.length < 6 },
    el('summary', { class: 'ph' }, el('h2', { text: `타입·변환 규칙 ${rules.length}개` })),
    el('datalist', { id: 'dl-tr' }, S.meta.transforms.map(t => el('option', { value: t }))), body);
}

async function showTable(host, id) {
  let t;
  try { t = await api('GET', 'tables/' + id); } catch (e) { fail(e); return; }
  const pk = (t.pk_cols || '').split(',').filter(Boolean);
  const save = (path, body, after) => async () => { try { await api('POST', path, body()); toast('저장했습니다'); if (after) after(); } catch (e) { fail(e); showTable(host, id); } };
  const tgtName = el('input', { type: 'text', value: t.tgt_table });
  tgtName.onchange = save('tables/' + id, () => ({ tgt_table: tgtName.value }));
  const kinds = c => c.canon.split(':');
  const intLike = c => { const k = kinds(c); return ['SMALLINT', 'INT', 'BIGINT'].includes(k[0]) || (k[0] === 'NUMERIC' && +k[1] > 0 && +k[2] === 0); };
  const markable = c => ['TIMESTAMP', 'TIMESTAMPTZ', 'DATE'].includes(kinds(c)[0]) || intLike(c);
  const key = el('select', null, el('option', { value: '', text: '없음 (한 구간으로 적재)' }), t.columns.filter(intLike).map(c => el('option', { value: c.src_col, text: c.src_col, selected: c.src_col === t.key_col })));
  key.onchange = save('tables/' + id, () => ({ key_col: key.value }));
  const incr = el('select', null, el('option', { value: '', text: '증분 동기화 안 함' }), t.columns.filter(markable).map(c => el('option', { value: c.src_col, text: c.src_col, selected: c.src_col === t.incr_col })));
  incr.onchange = save('tables/' + id, () => ({ incr_col: incr.value }), refreshFrame);
  const where = el('input', { type: 'text', value: t.where_clause || '', placeholder: "예: PAY_YM >= '202401'" });
  where.onchange = save('tables/' + id, () => ({ where_clause: where.value }));

  const cols = table([
    { t: '이관', cls: 'tight', f: c => el('input', { type: 'checkbox', checked: c.included, 'aria-label': c.src_col + ' 이관', onchange: e => save('columns/' + c.id, () => ({ included: e.target.checked }))() }) },
    { t: '소스 컬럼', cls: 'name', f: c => el('span', null, c.src_col, pk.includes(c.src_col) && el('span', { class: 'pill src', style: 'margin-left:6px', text: 'PK' }), c.autoinc && el('span', { class: 'pill idle', style: 'margin-left:6px', text: '자동 증가' })) },
    { t: '소스 타입', cls: 'name', f: c => c.src_type + (c.nullable ? '' : ' NOT NULL') },
    { t: '', cls: 'arrow', f: () => '→' },
    { t: '타깃 컬럼', cls: 'tight', f: c => { const i = el('input', { class: 'cell', type: 'text', value: c.tgt_col, 'aria-label': '타깃 컬럼 이름' }); i.onchange = save('columns/' + c.id, () => ({ tgt_col: i.value })); return i; } },
    { t: '타깃 타입', cls: 'tight', f: c => { const i = el('input', { class: 'cell', type: 'text', value: c.tgt_type, 'aria-label': '타깃 타입' }); i.onchange = save('columns/' + c.id, () => ({ tgt_type: i.value })); return i; } },
    { t: '변환 규칙', cls: 'tight', f: c => { const i = el('input', { class: 'cell', type: 'text', value: c.transform === 'NONE' ? '' : c.transform, placeholder: '없음', list: 'dl-tr', 'aria-label': '변환 규칙' }); i.onchange = save('columns/' + c.id, () => ({ transform: i.value })); return i; } },
    { t: '실제 값', f: c => c.total == null ? el('span', { class: 'stat', text: '프로파일링 전' }) : el('div', null,
      el('div', { class: 'stat', text: `NULL ${c.total ? (c.nulls * 100 / c.total).toFixed(c.nulls ? 1 : 0) : 0}%` + (c.distincts != null ? `, 고유값 ${fmt(c.distincts)}` : '') + (c.maxlen != null ? `, 최대 ${c.maxlen}자` : '') }),
      c.minv != null && el('div', { class: 'stat', text: clip(c.minv, 24) + ' ~ ' + clip(c.maxv, 24) }),
      c.warn && c.warn.split(' | ').map(w => el('div', { class: 'note', text: w }))) }
  ], t.columns);

  host.replaceChildren(el('section', { class: 'panel' },
    el('div', { class: 'ph' }, el('h2', { class: 'name', style: 'font-size:15px', text: t.src_table }), el('span', { class: 'muted', text: `컬럼 ${t.columns.length}개, 인덱스 ${t.indexes.length}개, 체크 제약 ${t.checks.length}개, FK ${t.fks.length}개` + (t.src_rows != null ? `, ${fmt(t.src_rows)}행` : '') })),
    el('div', { class: 'pb' }, el('div', { class: 'form' },
      field('타깃 테이블 이름', tgtName),
      field('구간 분할 키', key, '정수형 컬럼. 이 값의 범위로 나눠 병렬 적재하고 구간 단위로 재시작합니다'),
      field('변경 기준 컬럼', incr, t.incr_last ? '마지막 동기화 지점: ' + t.incr_last : '수정 일시나 증가하는 번호. 증분 동기화에 씁니다'),
      field('행 조건 (WHERE)', where, '소스 SQL 문법. 비우면 전체 행'))),
    el('div', { class: 'scroll', style: 'border-top:1px solid var(--line-soft)' }, cols)));
}

// ---------- 화면: 프로파일링 ----------
VIEWS.profile = async main => {
  const result = el('div');
  const draw = async () => {
    const rows = await api('GET', `projects/${S.pid}/profile`);
    if (!rows.length) {
      result.replaceChildren(el('section', { class: 'panel' }, el('div', { class: 'empty' }, S.ov.profiled ? el('b', { text: '확인할 항목이 없습니다' }) : el('b', { text: '아직 프로파일링하지 않았습니다' }),
        S.ov.profiled ? '조사한 컬럼에서 타입이나 변환 규칙을 다시 볼 만한 징후가 나오지 않았습니다.' : '컬럼마다 NULL 비율, 고유값 수, 최소·최대값, 최대 길이, 공백과 NUL 문자를 조사합니다. 큰 테이블은 시간이 걸립니다.')));
      return;
    }
    const by = {};
    rows.forEach(r => (by[r.src_table] = by[r.src_table] || []).push(r));
    result.replaceChildren(panel(`확인할 항목 ${fmt(rows.length)}건`, el('div', { class: 'scroll' }, table([
      { t: '테이블', cls: 'name', f: r => r.src_table }, { t: '컬럼', cls: 'name', f: r => r.col },
      { t: 'NULL', num: true, f: r => r.total ? (r.nulls * 100 / r.total).toFixed(1) + '%' : '–' },
      { t: '고유값', num: true, f: r => fmt(r.distincts) },
      { t: '범위', f: r => r.minv == null ? '' : el('span', { class: 'stat', text: clip(r.minv, 22) + ' ~ ' + clip(r.maxv, 22) }) },
      { t: '발견한 내용과 권고', f: r => el('div', null, r.warn.split(' | ').map(w => el('div', { class: 'note', text: w }))) }
    ], rows)), el('span', { class: 'muted', text: `테이블 ${Object.keys(by).length}개에서 발견. 조치는 매핑 화면에서 합니다.` }), true));
  };
  const area = runArea(main, 'PROFILE', '프로파일링 실행', draw, null, true);
  main.append(head('프로파일링', '카탈로그 정의가 아니라 실제 값을 조사합니다. 여기서 나온 징후가 타입과 변환 규칙을 정하는 근거입니다.', area.btn), area.host, result);
  await draw();
};

// ---------- 화면: DDL ----------
VIEWS.ddl = async main => {
  const list = el('div');
  const draw = async () => {
    const d = await api('GET', `projects/${S.pid}/ddl`);
    if (!d.length) { list.replaceChildren(el('section', { class: 'panel' }, el('div', { class: 'empty' }, el('b', { text: '이관 대상 테이블이 없습니다' }), '1단계에서 소스 구조를 수집하고 테이블을 선택하십시오.'))); return; }
    const script = d.map(t => t.create + ';\n\n' + t.post.concat(t.chk, t.fk).map(s => s + ';').join('\n')).join('\n\n');
    list.replaceChildren(el('div', { class: 'row', style: 'margin-bottom:10px' }, el('span', { class: 'muted', text: `테이블 ${d.length}개. PK, 인덱스, 체크 제약, FK는 적재가 끝난 뒤 후처리 단계에서 만듭니다.` }),
      el('button', { class: 'small', text: '전체 SQL 복사', onclick: async () => { try { await navigator.clipboard.writeText(script); toast('클립보드에 복사했습니다'); } catch (e) { fail(new Error('브라우저가 복사를 허용하지 않았습니다')); } } })),
      ...d.map(t => {
        const st = t.ddl_state || '';
        const bad = st.startsWith('ERROR');
        return el('details', { class: 'panel', open: bad || d.length <= 6 },
          el('summary', { class: 'ph' }, el('h2', { class: 'name', text: t.tgt_table }), el('span', { class: 'muted', text: '← ' + t.src_table }),
            st === 'CREATED' ? pill('생성됨', 'ok') : st === 'EXISTS' ? pill('기존 테이블 유지', 'ok') : bad ? pill('생성 실패', 'bad') : pill('아직 안 만듦', 'idle'),
            t.warn.length ? pill(`참고 ${t.warn.length}건`, 'warn') : null),
          bad && el('div', { class: 'pb note bad', text: st }),
          el('pre', { class: 'sql', text: t.create + ';' }),
          (t.post.length || t.chk.length || t.fk.length) ? el('pre', { class: 'sql', style: 'border-top:1px solid var(--line-soft);color:var(--sub)', text: '-- 적재 후 실행\n' + t.post.concat(t.chk, t.fk).map(s => s + ';').join('\n') }) : null,
          t.warn.length ? el('div', { class: 'pb' }, t.warn.map(w => el('div', { class: 'note', text: w }))) : null);
      }));
  };
  const exec = drop => async e => {
    if (drop && !(await confirmBox('지우고 다시 만들기', '타깃 스키마에서 이관 대상 테이블을 DROP한 뒤 다시 만듭니다. 타깃에 이미 적재한 데이터가 모두 사라집니다.', '지우고 다시 만들기', true))) return;
    e.target.disabled = true;
    try {
      const r = await api('POST', `projects/${S.pid}/ddl/execute`, { drop });
      const bad = r.filter(x => x.state.startsWith('ERROR')).length;
      toast(bad ? `${r.length - bad}개 준비, ${bad}개 실패` : `테이블 ${r.length}개가 준비됐습니다`, bad > 0);
      await refreshFrame(); await draw();
    } catch (x) { fail(x); }
    e.target.disabled = false;
  };
  main.append(head('타깃 테이블 생성', '매핑 결과로 만든 DDL입니다. 적재 속도를 위해 테이블 본체만 먼저 만들고 제약과 인덱스는 뒤로 미룹니다.',
    el('button', { class: 'danger', text: '지우고 다시 만들기', onclick: exec(true) }), el('button', { class: 'primary', text: '타깃에 테이블 만들기', onclick: exec(false) })), list);
  await draw();
};

// ---------- 화면: 전체 적재 ----------
VIEWS.load = async main => {
  const area = runArea(main, 'FULL', '전체 적재 시작', null,
    S.ov.last.FULL ? '새 실행은 모든 테이블을 처음부터 다시 적재합니다. 실패한 구간만 이어서 하려면 아래 실행의 "미완료 구간만 다시 실행"을 쓰십시오.' : null);
  main.append(head('전체 적재', '테이블을 키 범위 구간으로 나눠 병렬로 옮깁니다. 구간은 각각 한 트랜잭션이고, 다시 돌리면 해당 범위를 지운 뒤 적재하므로 몇 번 실행해도 결과가 같습니다.', area.btn));
  if (S.ov.selected && S.ov.ddl_created < S.ov.selected)
    main.append(el('section', { class: 'panel' }, el('div', { class: 'pb note', text: `타깃 테이블 ${fmt(S.ov.selected - S.ov.ddl_created)}개가 아직 준비되지 않았습니다. 3단계에서 먼저 만드십시오.` })));
  main.append(area.host);
  if (!S.ov.last.FULL) area.host.append(el('section', { class: 'panel' }, el('div', { class: 'empty' }, el('b', { text: '아직 적재하지 않았습니다' }), '시작하면 테이블별 진행률, 구간 상태, 처리 속도가 이 자리에 표시됩니다.')));
};

// ---------- 화면: 격리 행 ----------
VIEWS.rejects = async main => {
  const d = await api('GET', `projects/${S.pid}/rejects`);
  main.append(head('격리 행', '적재하지 못한 행입니다. 불량 한 건 때문에 전체가 멈추지 않도록 따로 빼 두었습니다. 원인별로 규칙을 고칠지 소스를 정제할지 정하십시오.'));
  if (!d.total) { main.append(el('section', { class: 'panel' }, el('div', { class: 'empty' }, el('b', { text: '격리된 행이 없습니다' }), S.ov.last.FULL ? '가장 최근 적재에서 모든 행이 들어갔습니다.' : '전체 적재를 실행하면 결과가 표시됩니다.'))); return; }
  main.append(panel(`원인별 집계 (실행 #${d.run_id}, 총 ${fmt(d.total)}건)`, table([
    { t: '테이블', cls: 'name', f: r => r.src_table }, { t: '원인', f: r => r.err }, { t: '건수', num: true, f: r => fmt(r.cnt) }
  ], d.summary), null, true));
  main.append(panel(d.total > d.rows.length ? `행 목록 (앞 ${d.rows.length}건)` : '행 목록', el('div', { class: 'scroll' }, table([
    { t: '테이블', cls: 'name', f: r => r.src_table }, { t: '구간', num: true, f: r => r.chunk_no }, { t: 'PK', cls: 'name', f: r => r.key_val || '–' },
    { t: '원인', f: r => el('span', { class: 'note bad', text: clip(r.err, 140) }) },
    { t: '행 내용', f: r => {
      let o = {}; try { o = JSON.parse(r.row_json); } catch (e) { /* 그대로 둔다 */ }
      return el('details', { class: 'inl' }, el('summary', { text: '값 보기' }), el('pre', { class: 'sql', style: 'padding:6px 0;background:none', text: Object.entries(o).map(([k, v]) => `${k} = ${v === null ? 'NULL' : v}`).join('\n') }));
    } }
  ], d.rows)), null, true));
};

// ---------- 화면: 검증 ----------
VIEWS.verify = async main => {
  const result = el('div');
  const VS = { PASS: ['일치', 'ok'], FAIL: ['불일치', 'bad'], SKIP: ['생략', 'idle'], REJECT: ['격리분 차이', 'warn'] };
  const draw = async () => {
    const d = await api('GET', `projects/${S.pid}/verify`);
    if (!d.rows.length) { result.replaceChildren(el('section', { class: 'panel' }, el('div', { class: 'empty' }, el('b', { text: '아직 검증하지 않았습니다' }), '건수, 숫자 컬럼 합계, 행 단위 해시의 세 단계로 소스와 타깃을 대조합니다.'))); return; }
    const by = new Map();
    d.rows.forEach(r => { if (!by.has(r.src_table)) by.set(r.src_table, { src_table: r.src_table, tgt_table: r.tgt_table }); by.get(r.src_table)[r.lvl] = r; });
    const cell = lvl => t => {
      const r = t[lvl];
      if (!r) return '–';
      const v = VS[r.status] || [r.status, 'idle'];
      return el('div', null, pill(v[0], v[1]), ' ', el('span', { class: 'stat', text: lvl === 'COUNT' ? `${fmt(r.src_val)} → ${fmt(r.tgt_val)}` : [r.src_val, r.tgt_val].filter(Boolean).join(', ') }),
        r.detail && el('details', { class: 'inl' }, el('summary', { text: '자세히' }), el('pre', { class: 'sql', style: 'padding:6px 0;background:none', text: r.detail })));
    };
    result.replaceChildren(panel(`검증 결과 (실행 #${d.run.id}, ${d.run.started})`, el('div', { class: 'scroll' }, table([
      { t: '테이블', cls: 'name', f: t => t.src_table }, { t: '건수 (소스 → 타깃)', f: cell('COUNT') }, { t: '숫자 컬럼 합계', f: cell('AGG') }, { t: '행 단위 해시', f: cell('HASH') }
    ], [...by.values()])), null, true));
  };
  const area = runArea(main, 'VERIFY', '검증 실행', draw);
  main.append(head('검증', '행 해시는 DB 함수가 아니라 이 프로그램 안에서 계산합니다. 양쪽 값을 같은 규칙으로 정규화하므로 후행 공백, 소수 자릿수, 빈 문자열과 NULL의 차이는 불일치로 보지 않습니다.', area.btn), area.host, result);
  await draw();
};

// ---------- 화면: 증분 동기화 ----------
VIEWS.incr = async main => {
  const tables = (await api('GET', `projects/${S.pid}/tables`)).filter(t => t.selected);
  const on = tables.filter(t => t.incr_col);
  const area = runArea(main, 'INCR', '증분 동기화 실행', () => render());
  const demo = (S.ov.project.src_url || '').includes('demo_source');
  main.append(head('증분 동기화', '전체 적재 뒤에 바뀐 행만 다시 옮깁니다. 변경 기준 컬럼 값이 마지막 동기화 지점보다 큰 행을 읽어 PK 기준으로 지우고 넣습니다. 소스에서 삭제된 행은 잡지 못합니다.',
    demo && el('button', { text: '견본 소스에 변경 만들기', onclick: async () => { try { const r = await api('POST', 'demo/touch'); toast(r.message); } catch (e) { fail(e); } } }), area.btn));
  main.append(panel(`대상 테이블 ${on.length}개`, on.length ? table([
    { t: '테이블', cls: 'name', f: t => t.src_table }, { t: '변경 기준 컬럼', cls: 'name', f: t => t.incr_col },
    { t: '마지막 동기화 지점', f: t => t.incr_last || el('span', { class: 'note', text: '전체 적재를 먼저 실행해야 정해집니다' }) },
    { t: 'PK', f: t => t.pk_cols ? el('span', { class: 'name', text: t.pk_cols }) : el('span', { class: 'note bad', text: 'PK 없음: 증분 불가' }) }
  ], on) : el('div', { class: 'empty' }, el('b', { text: '증분 대상으로 지정한 테이블이 없습니다' }), '매핑 화면에서 테이블마다 변경 기준 컬럼(수정 일시나 증가하는 번호)을 고르면 대상이 됩니다. 중단 시간을 충분히 확보할 수 있다면 이 단계는 건너뛰어도 됩니다.'),
    el('button', { class: 'small', text: '매핑에서 지정', onclick: () => go(P('tables')) }), true));
  main.append(area.host);
};

// ---------- 화면: 후처리 ----------
VIEWS.post = async main => {
  const area = runArea(main, 'POST', '후처리 실행', null);
  main.append(head('후처리', '적재가 끝난 뒤 한 번 실행합니다. 이미 있는 객체는 건너뛰므로 다시 실행해도 됩니다.', area.btn));
  main.append(panel('수행하는 작업', el('ol', { style: 'margin:0;padding-left:20px;line-height:1.9' },
    el('li', { text: 'PK와 인덱스 생성. 적재 중에는 없던 것을 이때 만듭니다.' }),
    el('li', { text: '체크 제약 생성. 조건에 어긋나는 데이터가 있으면 실패로 드러납니다.' }),
    el('li', { text: 'FK 생성. 격리된 행 때문에 참조가 깨져 있으면 여기서 실패로 드러납니다.' }),
    el('li', { text: '자동 증가 컬럼을 실제 최대값 다음으로 재설정. 빠뜨리면 첫 신규 등록에서 PK 중복이 납니다.' }),
    el('li', { text: '소스 시퀀스를 현재 값으로 타깃에 생성.' }),
    el('li', { text: '통계 수집. 빠뜨리면 옵티마이저가 빈 테이블 기준으로 실행 계획을 세웁니다.' }))));
  main.append(area.host);
};

render();
