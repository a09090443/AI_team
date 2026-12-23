﻿import { useEffect, useMemo, useState } from 'react';
import { formatTime, getJson } from '../api';
import { replaySteps, frames, matches, project, type Call, type Attempt, type Frame } from '../replay';
import { taskPlan } from '../taskPlan';
import type { AuditRow, GraphNode, GraphResult } from '../types';
import { ACTION_LABEL } from './Timeline';

type Manifest = { revision: string; bounds: { execution: number; attempt?: number }; evidence?: { receipts?: Record<string, { route?: string }>; visits?: Record<string, number> } };

export async function readStages(taskId: string, signal: AbortSignal) {
  const base = '/tasks/' + taskId + '/history';
  const { bounds, evidence, revision } = await getJson<Manifest>(base);
  const calls: Call[] = [];
  let after = 0;
  while (after < bounds.execution) {
    signal.throwIfAborted();
    const page = await getJson<Call[]>(base + '/execution?after=' + after + '&until=' + bounds.execution);
    if (!page.length) throw new Error('執行紀錄不完整');
    for (const call of page) {
      if (!(call.id > after && call.id <= bounds.execution)) throw new Error('執行紀錄順序異常');
      after = call.id;
      calls.push(call);
    }
  }
  const stages = calls.filter(c => c.call_type === 'STAGE' && c.node);
  stages.sort((a, b) => Date.parse(a.at) - Date.parse(b.at) || a.id - b.id);
  return { stages, calls, bounds, evidence, revision };
}

export function useReplay(taskId: string) {
  const [stages, setStages] = useState<Call[]>([]);
  const [calls, setCalls] = useState<Call[]>([]);
  const [graph, setGraph] = useState<GraphResult | null>(null);
  const [rows, setRows] = useState<AuditRow[]>([]);
  const [attempts, setAttempts] = useState<Attempt[]>([]);
  const [prior, setPrior] = useState<Frame[]>([]);
  const [after, setAfter] = useState(0);
  const [since, setSince] = useState(0);
  const [more, setMore] = useState(false);
  const [error, setError] = useState('');
  const [loading, setLoading] = useState(false);
  const [highlights, setHighlights] = useState(false);
  const [groupSize, setGroupSize] = useState(1);
  const [speed, setSpeed] = useState(1);
  const [index, setIndex] = useState(0);
  const [playing, play] = useState(false);
  const [retry, setRetry] = useState(0);

  useEffect(() => {
    if (!graph) return;
    let cancelled = false;
    const controller = new AbortController();
    const base = `/tasks/${taskId}`;
    setLoading(true);
    setError('');
    (async () => {
      const batch: AuditRow[] = [];
      let cursor = after;
      for (let i = 0; i < 10; i++) {
        const page = await getJson<AuditRow[]>(`${base}/timeline?after=${cursor}&limit=500`);
        if (cancelled) return;
        batch.push(...page);
        if (page.length < 500) break;
        cursor = page[page.length - 1].id;
      }
      const warnings: string[] = [];
      const history = await readStages(taskId, controller.signal).catch(() => {
        warnings.push('執行紀錄讀取失敗，無法標示執行時段。');
        return null;
      });
      if (cancelled) return;
      let reports: Attempt[] = [];
      try {
        const until = history?.bounds.attempt;
        if (until != null) {
          let cursor = 0;
          while (cursor < until) {
            controller.signal.throwIfAborted();
            const page = await getJson<Attempt[]>(base + '/history/attempt?after=' + cursor + '&until=' + until);
            if (!page.length) throw new Error('階段回報不完整');
            for (const { id, node, at, report } of page) {
              if (!(id > cursor && id <= until)) throw new Error('階段回報順序異常');
              cursor = id;
              reports.push({ id, node, at, report: { route: report?.route, handoff: { role: report?.handoff?.role },
                status: report?.status, verdict: report?.verdict, summary: report?.summary } });
            }
          }
        } else reports = (await getJson<{ attempts?: Attempt[] }>(base + '/recovery')).attempts ?? [];
      } catch {
        warnings.push('階段回報讀取失敗。');
      }
      if (cancelled) return;
      const full = batch.length === 5000;
      setError(warnings.join(' '));
      setStages(history?.stages ?? []);
      setCalls(history?.calls.filter(c => c.call_type === 'STAGE' || matches(graph, c.config_revision)) ?? []);
      setMore(full);
      setRows(batch);
      setAttempts(reports.filter(r => (!after || Date.parse(r.at) > since)
        && (!full || Date.parse(r.at) <= Date.parse(batch[batch.length - 1].at))));
    })().catch(e => { if (!cancelled) setError(String(e)); })
      .finally(() => { if (!cancelled) setLoading(false); });
    return () => { cancelled = true; controller.abort(); };
  }, [graph, taskId, after, since, retry]);

  const events = useMemo(() => frames(rows, attempts, calls, after ? since : -Infinity,
    more ? Date.parse(rows[rows.length - 1].at) : Infinity), [rows, attempts, calls, after, since, more]);
  const plan = useMemo(() => graph && taskPlan(graph, {}, undefined, prior.concat(events.slice(0, index + 1)), true),
    [graph, prior, events, index]);
  const issues = useMemo(() => events.flatMap((e, i) => e.issue ? [i] : []), [events]);
  const view = useMemo(() => graph && project(graph, prior.concat(events), prior.length + index, stages), [graph, prior, events, index, stages]);
  const steps = useMemo(() => graph ? replaySteps(graph, events) : [], [graph, events]);
  const step = steps[index];
  const end = events.length - 1;
  const delay = highlights && step?.kind === 'system' ? 700 : 1500;
  useEffect(() => {
    if (!playing) return;
    if (index >= end) { play(false); return; }
    const count = highlights ? steps[index + 1].count : 1;
    const timer = window.setTimeout(() => {
      setGroupSize(count);
      setIndex(index + count);
    }, delay / speed);
    return () => window.clearTimeout(timer);
  }, [playing, index, end, speed, highlights, steps, delay]);

  function seek(i: number) { play(false); setGroupSize(1); setIndex(i); }
  function load(snapshot: GraphResult | null, cursor = 0) {
    seek(0);
    if (!cursor) setPrior([]);
    else if (cursor !== after) setPrior(prior.concat(events.filter(e => e.node || e.support || e.rejectedFrom || e.action === 'STATE_CHANGE')));
    if (!cursor) setSince(0);
    else if (cursor !== after) setSince(Date.parse(rows[rows.length - 1].at));
    setGraph(snapshot);
    setRows([]);
    setAttempts([]);
    setStages([]);
    setCalls([]);
    setAfter(cursor);
    setMore(false);
    setError('');
    setLoading(!!snapshot);
    setRetry(n => n + 1);
  }
  return { prior, highlights, setHighlights, step, groupSize, graph, plan, load, view, events, stages, index, speed, setSpeed, playing, play, seek, end, issues,
    error, loading, more, after, cursor: rows[rows.length - 1]?.id };
}

type Player = ReturnType<typeof useReplay>;

const symbols: Record<string, string> = { wait: '◷', alert: '!', done: '✓', agent: '◆', notice: '◈', system: '◎' };

export function ReplaySignal({ p }: { p: Player }) {
  const { step, index, events, highlights, groupSize } = p;
  if (!step) return null;
  const count = highlights ? groupSize : 1;
  const { action, detail } = events[index];
  const transition = action === 'STATE_CHANGE' && /^[A-Z_]+ → [A-Z_]+$/.test(detail);
  const title = transition ? detail : ACTION_LABEL[action] ?? action;
  return <div className="signal-strip">
    <div key={index} className={'replay-signal ' + step.kind}>
      <b aria-hidden="true">{symbols[step.kind]}</b>
      <strong>{step.label}</strong>
      <span>{count > 1 ? count + ' 筆 · 最後一筆 ' : ''}{title}</span>
      <small>#{index + 1}</small>
    </div>
  </div>;
}

export function ReplayControls({ p }: { p: Player }) {
  const { index, end, seek, playing, play, events, issues } = p;
  const e = events[index];
  const next = issues.find(i => i > index);
  return <section className="replay" aria-label="工作圖重播">
    <div className="toolbar">
      <strong>事件重播</strong>
      {e && <>
        <div className="replay-modes" role="group" aria-label="重播模式">
          {[false, true].map(value => <button key={String(value)} aria-pressed={p.highlights === value}
            onClick={() => p.setHighlights(value)}>{value ? '精華重播' : '完整重播'}</button>)}
        </div>
        <button className="chip" disabled={!index} onClick={() => seek(index - 1)}>上一步</button>
        <button className="chip active" disabled={!end} onClick={() => {
          if (index === end) seek(0);
          play(!playing);
        }}>{playing ? '暫停' : '播放'}</button>
        <button className="chip" disabled={index === end} onClick={() => seek(index + 1)}>下一步</button>
        <button className="chip" disabled={!end} onClick={() => { seek(0); play(true); }}>重新播放</button>
        <select name="replay-speed" aria-label="播放速度" value={p.speed} onChange={ev => p.setSpeed(Number(ev.target.value))}>
          {[0.5, 1, 2, 5, 10].map(v => <option key={v} value={v}>{v}×</option>)}
        </select>
        <button className="chip" disabled={!issues.length} onClick={() => seek(next ?? issues[0])}>下一個異常（{issues.length}）</button>
      </>}
      {p.after > 0 && <button className="chip" onClick={() => p.load(p.graph)}>回第一批</button>}
      {p.more && <button className="chip" onClick={() => p.load(p.graph, p.cursor)}>載入下一批</button>}
      <button className="chip back-live" onClick={() => p.load(null)}>返回即時</button>
    </div>
    {p.error && <div className="error">{p.error} <button className="chip" onClick={() => p.load(p.graph, p.after)}>重試</button></div>}
    {p.loading ? '載入事件中…' : !e ? !p.error && '這一批沒有事件。' :
      <div className="replay-track">
        <span>{index + 1} / {end + 1}</span>
        <input name="replay-position" type="range" aria-label="事件時間軸" min={0} max={end} value={index} onChange={ev => seek(Number(ev.target.value))} />
        <span>{formatTime(e.at)}</span>
      </div>}
  </section>;
}

export function ReplayDetail({ p, filter }: { p: Player; filter?: GraphNode }) {
  if (!p.view) return null;
  const e = filter ? p.view.last.get(filter.id) : p.events[p.index];
  if (!e) return <p>{filter?.id} 截至此刻沒有可定位的事件。</p>;
  const n = filter ?? p.plan?.nodes.find(n => n.id === p.view?.focus);
  const config = n && (!e.role || e.role === n.role) ? n : null;
  return <>
    <div className="small muted">{e.action === 'REPORT' ? '階段回報' : e.action === 'STAGE_START' || e.action === 'STAGE_END' ? '階段呼叫' : '稽核事件'} #{e.id} · {formatTime(e.at)}</div>
    <h3>{ACTION_LABEL[e.action] ?? e.action} {e.issue && <span className="replay-alert">{e.issue}</span>}</h3>
    <dl className="kv">
      <dt>節點</dt><dd>{e.node ?? '未知'}{e.node && !n && '（無法比對版本）'}</dd>
      <dt>紀錄者</dt><dd>{e.actor ?? '未知'}</dd>
      <dt>Agent</dt><dd>{e.role || n?.role || '未知'}</dd>
      <dt>配置 CLI</dt><dd>{config?.runtime || '未知'}</dd>
      <dt>配置模型</dt><dd>{config?.model || (config?.runtime ? 'CLI 預設' : '未知')}</dd>
      <dt>回報結果</dt><dd>{e.result || '未知'}</dd>
    </dl>
    <div className="event-detail">{e.detail || '未記錄內容'}</div>
    <p className="small muted">節點顯示截至這一步的最後紀錄。階段回報不代表獨立驗收通過。</p>
  </>;
}
