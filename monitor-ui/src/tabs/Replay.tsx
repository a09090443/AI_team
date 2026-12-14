import { useEffect, useMemo, useState } from 'react';
import { formatTime, getJson } from '../api';
import { frames, project, type Attempt } from '../replay';
import type { AuditRow, GraphResult } from '../types';
import { ACTION_LABEL } from './Timeline';

export function useReplay(taskId: string) {
  const [graph, setGraph] = useState<GraphResult | null>(null);
  const [rows, setRows] = useState<AuditRow[]>([]);
  const [attempts, setAttempts] = useState<Attempt[]>([]);
  const [after, setAfter] = useState(0);
  const [since, setSince] = useState(0);
  const [more, setMore] = useState(false);
  const [error, setError] = useState('');
  const [loading, setLoading] = useState(false);
  const [speed, setSpeed] = useState(1);
  const [index, setIndex] = useState(0);
  const [playing, play] = useState(false);
  const [retry, setRetry] = useState(0);

  useEffect(() => {
    if (!graph) return;
    let cancelled = false;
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
      let reports: Attempt[] = [];
      try {
        reports = (await getJson<{ attempts?: Attempt[] }>(base + '/recovery')).attempts ?? [];
      } catch {
        if (!cancelled) setError('階段回報讀取失敗，目前只顯示稽核事件。');
      }
      if (cancelled) return;
      const full = batch.length === 5000;
      setMore(full);
      setRows(batch);
      setAttempts(reports.filter(r => (!after || Date.parse(r.at) > since)
        && (!full || Date.parse(r.at) <= Date.parse(batch[batch.length - 1].at))));
    })().catch(e => { if (!cancelled) setError(String(e)); })
      .finally(() => { if (!cancelled) setLoading(false); });
    return () => { cancelled = true; };
  }, [graph, taskId, after, since, retry]);

  const events = useMemo(() => frames(rows, attempts), [rows, attempts]);
  const issues = useMemo(() => events.flatMap((e, i) => e.issue ? [i] : []), [events]);
  const view = useMemo(() => graph && project(graph, events, index), [graph, events, index]);
  const end = events.length - 1;
  useEffect(() => {
    if (!playing) return;
    if (index >= end) { play(false); return; }
    const timer = window.setTimeout(() => setIndex(index + 1), 1500 / speed);
    return () => window.clearTimeout(timer);
  }, [playing, index, end, speed]);

  function seek(i: number) { play(false); setIndex(i); }
  function load(snapshot: GraphResult | null, cursor = 0) {
    seek(0);
    if (!cursor) setSince(0);
    else if (cursor !== after) setSince(Date.parse(rows[rows.length - 1].at));
    setGraph(snapshot);
    setRows([]);
    setAttempts([]);
    setAfter(cursor);
    setMore(false);
    setError('');
    setLoading(!!snapshot);
    setRetry(n => n + 1);
  }
  return { graph, load, view, events, index, speed, setSpeed, playing, play, seek, end, issues,
    error, loading, more, after, cursor: rows[rows.length - 1]?.id };
}

type Player = ReturnType<typeof useReplay>;

export function ReplayControls({ p }: { p: Player }) {
  const { index, end, seek, playing, play, events, issues } = p;
  const e = events[index];
  const next = issues.find(i => i > index);
  return <section className="replay" aria-label="工作圖重播">
    <div className="toolbar">
      <strong>事件重播</strong>
      {e && <>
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

export function ReplayDetail({ p }: { p: Player }) {
  const e = p.events[p.index];
  if (!e || !p.view) return null;
  const n = p.view.node;
  const config = n && (!e.role || e.role === n.role) ? n : null;
  return <>
    <div className="small muted">{e.action === 'REPORT' ? '階段回報' : '稽核事件'} #{e.id} · {formatTime(e.at)}</div>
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
