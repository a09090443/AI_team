﻿﻿import { useEffect, useMemo, useRef, useState } from 'react';
import { formatTime, getJson } from '../api';
import { callStats, eventKey, eventNode, frames, type Attempt, type Call, type Frame } from '../replay';
import type { AuditRow, GraphNode, GraphResult } from '../types';
import { ACTION_LABEL } from './Timeline';

const limit = 5000;

// 即時增量讀取，不為每個通知重載含快照和附件索引的整份歷程。
// 執行紀錄會原地補上結束時間，從尚未結束的第一筆重新讀。
async function tail<T extends { id: number }>(prior: T[], path: string, size: number, signal: AbortSignal,
  compact: (item: T) => T = item => item) {
  let after = prior.at(-1)?.id ?? 0;
  const extra: T[] = [];
  for (let page = 0; page < 10; page++) {
    signal.throwIfAborted();
    const items = await getJson<T[]>(path + '&after=' + after);
    for (const item of items) {
      if (!(item.id > after)) throw new Error('事件游標未推進');
      after = item.id;
      extra.push(compact(item));
    }
    if (items.length < size) break;
  }
  return { values: prior.concat(extra).slice(-limit - 1), more: extra.length === size * 10 };
}

export function useLiveEvents(taskId: string, enabled: boolean, refresh: number, activity: unknown) {
  const cache = useRef({ audit: [] as AuditRow[], calls: [] as Call[], reports: [] as Attempt[] });
  const [error, setError] = useState('');
  const [retry, update] = useState(0);
  const [snapshot, setSnapshot] = useState<typeof cache.current>();
  const [more, setMore] = useState(false);
  useEffect(() => {
    if (!enabled) return;
    const ac = new AbortController();
    const base = '/tasks/' + taskId;
    const { audit, calls, reports } = cache.current;
    const open = calls.findIndex(c => c.status === 'RUNNING' && !c.finished_at);
    // 避免長時間未結束的舊呼叫讓分頁一直停在同一批。
    const resume = open < 0 ? calls.length : Math.max(open, calls.length - 100);
    const history = (source: string) => base + '/history/' + source + '?until=' + Number.MAX_SAFE_INTEGER;
    Promise.allSettled([
      tail(audit, base + '/timeline?limit=500', 500, ac.signal),
      tail(calls.slice(0, resume), history('execution'), 100, ac.signal),
      tail(reports, history('attempt'), 16, ac.signal, ({ id, at, node, report }) => ({
        id, at, node, report: { summary: report?.summary, route: report?.route, handoff: { role: report?.handoff?.role }, status: report?.status, verdict: report?.verdict },
      })),
    ]).then(([a, c, r]) => {
      if (ac.signal.aborted) return;
      cache.current = {
        audit: a.status === 'fulfilled' ? a.value.values : audit,
        calls: c.status === 'fulfilled' ? c.value.values : calls,
        reports: r.status === 'fulfilled' ? r.value.values : reports,
      };
      setSnapshot(cache.current);
      setMore([a, c, r].some(page => page.status === 'fulfilled' && page.value.more));
      const missing = [a, c, r].flatMap((page, i) => page.status === 'rejected' ? [['稽核', '呼叫', '回報'][i]] : []);
      setError(missing.join('、'));
    }).catch(e => { if (!ac.signal.aborted) setError(String(e)); });
    return () => ac.abort();
  }, [taskId, enabled, refresh, activity, retry]);
  const result = useMemo(() => {
    const stages = snapshot?.calls.filter(c => c.call_type === 'STAGE' && c.node) ?? [];
    stages.sort((a, b) => Date.parse(a.at) - Date.parse(b.at) || a.id - b.id);
    const events = frames(snapshot?.audit ?? [], snapshot?.reports ?? [], snapshot?.calls);
    return { events: events.slice(-limit), stages, trimmed: events.length > limit ||
      !!snapshot && Object.values(snapshot).some(rows => rows.length > limit) };
  }, [snapshot]);
  return { ...result, more, error, loading: !snapshot && !error, reload: () => update(n => n + 1) };
}

export function StageStats({ graph, node, role, stages, events, at }: {
  graph: GraphResult; node: GraphNode; role: string; stages: Call[]; events: Frame[]; at?: string;
}) {
  const [, setNow] = useState(0);
  const stats = callStats(stages, graph, node.id, role, at ? Date.parse(at) : Date.now());
  const ticking = !at && stats.last?.status === 'RUNNING';
  useEffect(() => {
    if (!ticking) return;
    const timer = window.setInterval(() => setNow(Date.now()), 1000);
    return () => window.clearInterval(timer);
  }, [ticking]);
  const rework = useMemo(() => events.filter(e => e.issue === '返工' && e.role === role && eventNode(graph, e)?.id === node.id), [events, graph, node.id, role]);
  const { last, covered, finished, tokens, elapsed } = stats;
  return <dl className="kv stage-stats">
    <dt>階段耗時</dt><dd>{last ? (elapsed / 1000).toLocaleString('zh-TW', { maximumFractionDigits: 1 }) + ' 秒' : '—'}</dd>
    <dt>返工派單</dt><dd>{rework.length} 筆（已載入）</dd>
    <dt>Token</dt><dd>{covered ? tokens.toLocaleString('zh-TW') : '—'}（完整回報 {covered}/{finished} 次）</dd>
    {last && <><dt>最近呼叫</dt><dd>{last.runtime || '未知'} · {last.requested_model || 'CLI 預設'}</dd></>}
  </dl>;
}

export function WorkflowEvents({ graph, events, filter, collaborator, selected, onSelect, onClear, live }: {
  graph: GraphResult; events: Frame[]; filter?: GraphNode; collaborator?: string; selected?: Frame;
  onSelect: (event: Frame) => void; onClear: () => void; live?: ReturnType<typeof useLiveEvents>;
}) {
  const list = useRef<HTMLDivElement>(null);
  const [count, expand] = useState(60);
  const visible = useMemo(() => events.filter(e => {
    if (collaborator) return e.support && e.actor === collaborator;
    if (!filter) return true;
    const node = eventNode(graph, e);
    if (e.action === 'REPORT' && filter.proposalId === e.id) return true;
    return node && (node.id === filter.id || (filter.role && (e.role || node.role) === filter.role));
  }).reverse(), [events, graph, filter, collaborator]);
  const key = selected && eventKey(selected);
  const index = selected ? visible.findIndex(e => eventKey(e) === key) : -1;
  useEffect(() => {
    const el = list.current;
    if (!el) return;
    const row = el.querySelector<HTMLElement>('[aria-pressed=true]');
    if (!row || row.offsetTop < el.scrollTop || row.offsetTop + row.offsetHeight > el.scrollTop + el.clientHeight)
      el.scrollTop = Math.max(0, (row?.offsetTop ?? 0) - el.clientHeight / 3);
  }, [key, filter?.id, index]);
  return <section className="workflow-events">
    <div className="toolbar">
      <strong>事件時間序</strong><span className="small muted">{collaborator || (filter ? filter.roleName || filter.role : '全部')} · {visible.length} 筆</span>
      <button className="chip" onClick={onClear}>{live ? '跟隨最新' : '全部事件'}</button>
      {live && <button className="chip" onClick={live.reload}>{live.more ? '載入較新事件' : '重新整理'}</button>}
    </div>
    {live?.error && <p className="error">{live.error}更新失敗，該來源僅保留先前資料。</p>}
    {live?.more && <p>仍有較新事件待載入。</p>}
    {live?.trimmed && <p>只保留最近 {limit} 筆事件，統計限已載入資料。</p>}
    <div ref={list} className="workflow-list">
      {!visible.length && <p>{live?.loading ? '載入中…' : '目前沒有可對應的事件。'}</p>}
      {visible.slice(0, Math.max(count, index + 1)).map(e => {
        const node = eventNode(graph, e);
        const current = key === eventKey(e);
        return <button key={eventKey(e)} aria-pressed={current} onClick={() => onSelect(e)}>
          <time>{formatTime(e.at)}</time>
          <span><b>{e.role || node?.roleName || e.actor || '系統'}</b>　{ACTION_LABEL[e.action] ?? e.action}
            {e.issue && <em className="replay-alert">{e.issue}</em>}
            <small>{e.support?.type ?? node?.id ?? '無法定位節點'} · #{e.id}　{e.result || ''}</small>
            {current && e.detail !== ACTION_LABEL[e.action] && <span className="event-detail">{e.detail}</span>}
          </span>
        </button>;
      })}
      {visible.length > Math.max(count, index + 1) &&
        <button className="chip" onClick={() => expand(Math.max(count, index + 1) + 60)}>更多較早事件</button>}
    </div>
  </section>;
}
