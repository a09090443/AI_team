import { useEffect, useMemo, useState } from 'react';
import { Background, Controls, MarkerType, Position, ReactFlow, type Edge, type Node } from '@xyflow/react';
import dagre from '@dagrejs/dagre';
import { formatTime, getJson, useApi } from '../api';
import type { Brief, GraphEdge, GraphNode, GraphResult } from '../types';
import { taskPlan } from '../taskPlan';
import { JsonBlock } from '../ui';
import { ReplayControls, ReplayDetail, useReplay } from './Replay';
import { ACTION_LABEL } from './Timeline';

const STATUS_LABEL: Record<string, string> = { PENDING: '未開始', READY: '可開始', RUNNING: '執行中', DONE: '完成', BLOCKED: '受阻' };
const WIDTH = 190;
const HEIGHT = 74;

/** 本次規劃保留角色之間的分支排版，完整配置圖與重播只依賴「依賴」與「下一步」。 */
function layout(graph: GraphResult, planning: boolean) {
  const g = new dagre.graphlib.Graph();
  g.setGraph({ rankdir: 'LR', nodesep: 28, ranksep: 70 });
  g.setDefaultEdgeLabel(() => ({}));
  for (const n of graph.nodes) g.setNode(n.id, { width: WIDTH, height: HEIGHT });
  for (const t of graph.terminals) g.setNode(t, { width: 90, height: 40 });
  for (const e of graph.edges) if (e.type === 'depends' || e.type === 'next' || (planning && e.type === 'route')) g.setEdge(e.from, e.to);
  dagre.layout(g);
  return (id: string) => {
    const p = g.node(id);
    return p ? { x: p.x - p.width / 2, y: p.y - p.height / 2 } : { x: 0, y: 0 };
  };
}

function edgeStyle(e: GraphEdge): Partial<Edge> {
  switch (e.type) {
    case 'depends':
      return { style: { stroke: 'var(--muted)', strokeDasharray: '4 4' } };
    case 'blocked':
      return { style: { stroke: 'var(--bad)', strokeDasharray: '6 3' }, label: '受阻' };
    case 'route':
      return { style: { stroke: 'var(--accent)' }, label: e.label };
    default:
      return { style: { stroke: 'var(--fg)' } };
  }
}

type Call = { id: number; at: string; node: string; visit: number; actor: string; call_type: string; status: string; config_revision: string };
type Visit = { first: Call; calls: Call[]; route?: string };
type Manifest = { revision: string; bounds: { execution: number }; evidence?: { receipts?: Record<string, { route?: string }>; visits?: Record<string, number> } };

async function readVisits(taskId: string, signal: AbortSignal) {
  const base = '/tasks/' + taskId + '/history';
  const { bounds, evidence, revision } = await getJson<Manifest>(base);
  const stages: Call[] = [];
  let after = 0;
  while (after < bounds.execution) {
    signal.throwIfAborted();
    const page = await getJson<Call[]>(base + '/execution?after=' + after + '&until=' + bounds.execution);
    if (!page.length) throw new Error('執行紀錄不完整');
    for (const call of page) {
      if (!(call.id > after && call.id <= bounds.execution)) throw new Error('執行紀錄順序異常');
      after = call.id;
      if (call.call_type === 'STAGE' && call.node) stages.push(call);
    }
  }
  stages.sort((a, b) => Date.parse(a.at) - Date.parse(b.at) || a.id - b.id);
  const visits: Visit[] = [];
  for (const call of stages) {
    const prev = visits[visits.length - 1];
    const first = prev?.first;
    if (first && call.visit > 0 && first.visit === call.visit && first.node === call.node
      && first.actor === call.actor && first.config_revision === call.config_revision) prev.calls.push(call);
    else visits.push({ first: call, calls: [call] });
  }
  // 現存收據只代表最後一次造訪，不回填到先前的返工輪次。
  const seen = new Set<string>();
  for (let i = visits.length - 1; i >= 0; i--) {
    const { node, visit } = visits[i].first;
    if (!seen.has(node) && revision && visits[i].first.config_revision === revision && evidence?.visits?.[node] === visit) {
      const route = evidence?.receipts?.[node]?.route;
      if (typeof route === 'string') visits[i].route = route;
    }
    seen.add(node);
  }
  return visits;
}

function ExecutionPath({ taskId, refresh, graph }: { taskId: string; refresh: number; graph: GraphResult }) {
  const [visits, setVisits] = useState<Visit[]>();
  const [error, setError] = useState('');
  const [selected, select] = useState<number>();
  useEffect(() => {
    const controller = new AbortController();
    readVisits(taskId, controller.signal).then(result => {
      if (!controller.signal.aborted) { setVisits(result); setError(''); }
    }).catch(e => { if (!controller.signal.aborted) setError(String(e)); });
    return () => controller.abort();
  }, [taskId, refresh]);
  if (error) return <p className="error">無法確認執行順序，請重新整理。{error}</p>;
  if (!visits) return <p>讀取執行紀錄中…</p>;
  const active = visits.find(v => v.first.id === selected) ?? visits[visits.length - 1];
  if (!active) return <p>尚無階段執行紀錄。可切換至完整配置圖查看可能路徑。</p>;
  const roles = new Map(graph.nodes.map(n => [n.role, n.roleName]));
  return <>
    <p className="muted small">依階段呼叫開始時間排列，僅列有紀錄的步驟。箭頭表示先後順序，呼叫成功不代表驗收通過。</p>
    <div className="graph-layout">
      <ol className="execution-path">
        {visits.map((v, i) => {
          const { first, calls } = v;
          const last = calls[calls.length - 1];
          const role = first.config_revision === graph.revision && roles.get(first.actor);
          return <li key={first.id}>
            <button className={last.status === 'RUNNING' ? 'status-running' : undefined}
              aria-pressed={active === v} onClick={() => select(first.id)}>
              <b>{i + 1}</b>
              <span><strong className="mono">{first.node}</strong> · 第 {first.visit} 次<br />
                {role || first.actor}{v.route && <em>選路 {v.route}</em>}</span>
              <span className="small">{formatTime(first.at)}<br />{calls.length} 次呼叫 · <strong>{last.status}</strong></span>
            </button>
          </li>;
        })}
      </ol>
      <aside className="graph-side">
        <h3>{active.first.node} · 第 {active.first.visit} 次</h3>
        <p>執行角色　{active.first.actor}</p>
        {active.route && <p>收據選路　{active.route}</p>}
        <h4>呼叫紀錄</h4>
        {active.calls.map(c => <p key={c.id}>#{c.id} · {c.status}<br />{formatTime(c.at)}</p>)}
      </aside>
    </div>
  </>;
}

export function GraphTab({ taskId, refresh }: { taskId: string; refresh: number }) {
  const [history, setHistory] = useState<number | null>(null);
  const [selected, setSelected] = useState<string | null>(null);
  const [mode, setMode] = useState<'plan' | 'order' | 'full'>('plan');
  const configured = mode === 'full';
  const [showControl, setShowControl] = useState(true);
  const path = `/tasks/${taskId}/graph${history == null ? '' : `?history=${history}`}`;
  const replay = useReplay(taskId);
  const { view } = replay;
  const live = useApi<GraphResult>(replay.graph ? null : path, refresh);
  const planning = mode === 'plan' && !view;
  const brief = useApi<Brief>(planning ? `/tasks/${taskId}/brief` : null, refresh);
  const error = !view && (live.error || (planning && brief.error));
  const data = useMemo(() => {
    if (!planning) return replay.graph ?? live.data;
    if (!live.data || !brief.data || error) return null;
    return taskPlan(live.data, brief.data);
  }, [planning, replay.graph, live.data, brief.data, error]);
  const showGraph = mode !== 'order' || !!view;
  const position = useMemo(() => data && showGraph && layout(data, planning), [data, showGraph, planning]);

  const flow = useMemo(() => {
    if (!data || !position) return { nodes: [] as Node[], edges: [] as Edge[] };
    const nodes: Node[] = data.nodes.map((n) => {
      const event = view?.last.get(n.id);
      const status = view ? event?.issue ? 'blocked' : event ? 'ready' : 'pending' : n.status.toLowerCase();
      const current = view ? view.focus === n.id : n.current;
      return {
        id: n.id,
        position: position(n.id),
        sourcePosition: planning ? Position.Right : Position.Bottom,
        targetPosition: planning ? Position.Left : Position.Top,
        data: {
          label: (
            <div className="gnode">
              <div className="gnode-id">{n.id}</div>
              <div className="gnode-role">{n.roleName ?? n.role ?? n.kind}</div>
              <div className="gnode-status">
                {view ? event ? event.issue || event.result || ACTION_LABEL[event.action] : '未知' : STATUS_LABEL[n.status]}
                {!view && n.visits > 0 && ` · ${n.visits}/${n.maxVisits} 次`}
              </div>
            </div>
          ),
        },
        className: `status-${status}${current ? ' current' : ''}${!view && selected === n.id ? ' selected' : ''}`,
        style: { width: WIDTH, height: HEIGHT },
      };
    });
    for (const t of data.terminals)
      nodes.push({ id: t, position: position(t), data: { label: t === 'end' ? '結束' : t === 'human' ? '等人處理' : t }, className: 'terminal', style: { width: 90, height: 40 } });
    const edges: Edge[] = data.edges
      .filter((e) => planning || showControl || e.type === 'depends' || e.type === 'next')
      .map((e, i) => ({ id: `${e.from}-${e.to}-${e.type}-${i}`, source: e.from, target: e.to, markerEnd: { type: MarkerType.ArrowClosed }, ...edgeStyle(e) }));
    if (view?.focus && view.previous) {
      edges.push({ id: 'replay-path', source: view.previous, target: view.focus, animated: true,
        type: 'smoothstep', style: { stroke: 'var(--running)', strokeWidth: 3 },
        markerEnd: { type: MarkerType.ArrowClosed, color: 'var(--running)' } });
    }
    return { nodes, edges };
  }, [data, position, selected, showControl, view, planning]);

  const graphKey = planning ? JSON.stringify(data?.nodes.map(n => n.id)) : mode;
  const node: GraphNode | undefined = data?.nodes.find((n) => n.id === selected);

  return (
    <div>
      {error && <p className="error">讀取失敗：{error}</p>}
      <div className="toolbar">
        {!view && <>
          <button className={planning ? 'chip active' : 'chip'} aria-pressed={planning}
            onClick={() => { setHistory(null); setMode('plan'); }}>本次規劃</button>
          <button className={mode === 'order' ? 'chip active' : 'chip'} aria-pressed={mode === 'order'}
            onClick={() => { setHistory(null); setMode('order'); }}>實際執行順序</button>
          <button className={configured ? 'chip active' : 'chip'} aria-pressed={configured}
            onClick={() => setMode('full')}>完整配置圖</button>
        </>}
        {!view && live.data && <button className="chip active" disabled={live.loading || !!error} onClick={() => replay.load(live.data)}>重播工作圖</button>}
        {showGraph && data && <span className="mono small">{view ? '配置 ' + data.revision.slice(0, 10) : data.progress}</span>}
        {data?.warning && <span className="error">{data.warning}</span>}
        {(view || configured) && <label className="small">
          <input type="checkbox" checked={showControl} onChange={(e) => setShowControl(e.target.checked)} /> 顯示受阻與分支邊
        </label>}
        {!view && configured && data && data.history.length > 0 && (
          <select value={history ?? ''} onChange={(e) => setHistory(e.target.value === '' ? null : Number(e.target.value))}>
            <option value="">目前配置 {data.revision.slice(0, 10)}</option>
            {data.history.map((rev, i) => (
              <option key={i} value={i}>
                遷移前 #{i + 1} {rev.slice(0, 10)}
              </option>
            ))}
          </select>
        )}
      </div>
      {view && <ReplayControls p={replay} />}
      {!showGraph ? data && <ExecutionPath taskId={taskId} refresh={refresh} graph={data} /> : planning && !data ? (
        !error && <p>讀取本次規劃中…</p>
      ) : planning && !data?.nodes.length ? (
        <p>目前沒有可確認的 Agent 步驟。</p>
      ) : <>
      <div className={view ? 'graph-layout replay-layout' : 'graph-layout'}>
        <div className="graph">
          {data && (
            <ReactFlow key={`${graphKey}-${data.revision}-${showControl}-${!!view}`} nodes={flow.nodes} edges={flow.edges} fitView fitViewOptions={{ padding: planning ? 0.3 : 0.15 }} minZoom={0.2} nodesDraggable={false} nodesConnectable={false}
              onNodeClick={(_, n) => {
                if (!view) setSelected(n.id);
                else {
                  const event = view.last.get(n.id);
                  if (event) replay.seek(replay.events.indexOf(event));
                }
              }} proOptions={{ hideAttribution: true }}>
              <Background />
              <Controls showInteractive={false} />
            </ReactFlow>
          )}
        </div>
        {view ? <aside className="graph-side" key={replay.index}><ReplayDetail p={replay} /></aside> : <aside className="graph-side">
          {!node && <p className="muted">點選節點看工作單、目標與造訪次數。</p>}
          {node && (
            <div>
              <h3>{node.id}</h3>
              <dl className="kv">
                <dt>狀態</dt><dd>{STATUS_LABEL[node.status]}{node.current ? '（目前節點）' : ''}</dd>
                <dt>角色</dt><dd>{node.roleName ?? (node.role ? '' : node.kind)} <span className="mono small">{node.role}</span></dd>
                <dt>Runtime</dt><dd className="mono">{node.runtime ?? '—'} {node.model ?? ''}</dd>
                <dt>契約／權限</dt><dd className="mono">{node.gate ?? '—'} / {node.scope ?? '—'}</dd>
                <dt>造訪</dt><dd>{node.visits}／{node.maxVisits}</dd>
                <dt>收據</dt><dd>{node.hasReceipt ? '有' : '無'}{node.blocked ? '，有未解受阻' : ''}</dd>
              </dl>
              {node.objective && (<><h4>目標</h4><p>{node.objective}</p></>)}
              <h4>工作單</h4>
              <JsonBlock value={node.workOrder} open />
            </div>
          )}
        </aside>}
      </div>
      {view ? <p className="legend small">紫框＝本步節點，紫線＝相鄰不同節點的紀錄順序，紅色＝異常。點節點回到最近紀錄。上方任務摘要仍為即時資料。</p> : <p className="legend small">
        <span className="dot status-done" />完成 <span className="dot status-running" />執行中 <span className="dot status-blocked" />受阻
        <span className="dot status-ready" />可開始 <span className="dot status-pending" />未開始 ｜ 虛線＝依賴、實線＝下一步{!planning && '、紅虛線＝受阻去處'}、藍線＝分支
      </p>}
      </>}
    </div>
  );
}
