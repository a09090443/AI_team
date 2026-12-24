﻿﻿﻿import { useEffect, useMemo, useRef, useState } from 'react';
import { Background, Controls, MarkerType, Position, ReactFlow, type Edge, type Node, type ReactFlowInstance } from '@xyflow/react';
import dagre from '@dagrejs/dagre';
import { Robot } from '../Robot';
import { formatTime, useApi, useRoster } from '../api';
import { assistedSteps, collaborators, matches, supportLabel, eventKey, eventNode, type Call, type Frame } from '../replay';
import { StageStats, useLiveEvents, WorkflowEvents } from './WorkflowEvents';
import type { Brief, GraphEdge, GraphResult } from '../types';
import { fixedNodeSize, runningSteps, taskPlan } from '../taskPlan';
import { JsonBlock } from '../ui';
import { readStages, ReplaySignal, ReplayControls, ReplayDetail, useReplay } from './Replay';
import { ACTION_LABEL } from './Timeline';

const STATUS_LABEL: Record<string, string> = { PENDING: '未開始', READY: '可開始', RUNNING: '執行中', DONE: '完成', BLOCKED: '受阻' };
const WIDTH = 190;
const HEIGHT = 74;

/** 本次規劃保留角色之間的分支排版，完整配置圖與重播只依賴「依賴」與「下一步」。 */
function layout(graph: GraphResult, planning: boolean, height: number) {
  const g = new dagre.graphlib.Graph();
  g.setGraph({ rankdir: 'LR', nodesep: 28, ranksep: 70 });
  g.setDefaultEdgeLabel(() => ({}));
  for (const n of graph.nodes) g.setNode(n.id, { width: WIDTH, height });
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

type Visit = { first: Call; calls: Call[]; route?: string };
async function readVisits(taskId: string, signal: AbortSignal) {
  const { stages, evidence, revision } = await readStages(taskId, signal);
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
  const [robots, setRobots] = useState(true);
  const workshop = robots && (planning || !!view);
  const height = workshop ? 200 : HEIGHT;
  const roster = useRoster(refresh, workshop && planning);
  const active = workshop && planning && !roster.error ? roster.data?.active : undefined;
  const brief = useApi<Brief>(planning ? `/tasks/${taskId}/brief` : null, refresh);
  const error = !view && (live.error || (planning && brief.error));
  const feed = useLiveEvents(taskId, planning, refresh, roster.data);
  const data = useMemo(() => {
    if (!planning) return replay.plan ?? live.data;
    if (!live.data || !brief.data || error) return null;
    return taskPlan(live.data, brief.data, undefined, feed.events);
  }, [planning, replay.plan, live.data, brief.data, error, feed.events]);
  const running = useMemo(() => active && data ? runningSteps(taskId, data.nodes, active) : undefined,
    [taskId, data, active]);
  const [pinned, pin] = useState<string>();
  const [support, selectSupport] = useState<string>();
  const [filter, setFilter] = useState<string>();
  const [atFrame, setAtFrame] = useState<Frame>();
  const events = useMemo(() => view ? replay.events.slice(0, replay.index + 1) : feed.events,
    [view, replay.events, replay.index, feed.events]);
  const currentFrame = events.at(-1);
  useEffect(() => {
    if (atFrame && currentFrame !== atFrame) {
      selectSupport(undefined);
      setAtFrame(undefined);
      setFilter(undefined);
    }
  }, [atFrame, currentFrame]);
  const filtered = data?.nodes.find(n => n.id === filter && (view ? atFrame === currentFrame : !atFrame));
  const team = useMemo(() => collaborators((view ? replay.prior.concat(events) : events).filter(e => e.support && data && matches(data, e.revision))),
    [events, data, view, replay.prior]);
  const chosen = !view || atFrame === currentFrame ? support : undefined;
  const event = chosen ? team.find(item => item.actor === chosen)?.event : pinned && !view ? events.find(e => eventKey(e) === pinned)
    : filtered && data ? [...events].reverse().find(e => eventNode(data, e)?.id === filtered.id) : currentFrame;
  const assisting = event?.support && data && matches(data, event.revision) ? event : undefined;
  const linked = event && data ? eventNode(data, event) : undefined;
  // 只列仍在進行的協作呼叫；即時模式資料不完整時不顯示，避免把已結束的呼叫畫成正在協助。
  const helping = useMemo(() => workshop && (view || (!feed.error && !feed.more)) ? assistedSteps(team) : new Map<string, string[]>(),
    [workshop, team, view, feed.error, feed.more]);
  const focus = !workshop ? selected : assisting ? data?.nodes.find(n => n.id === assisting.support?.stage)?.id : view ? filtered?.id ?? linked?.id ?? view.focus : pinned ? linked?.id :
    filtered?.id ?? (linked && running?.has(linked.id) ? linked.id : running?.values().next().value) ?? data?.activeNode ?? linked?.id ?? data?.current;
  const node = data?.nodes.find(n => n.id === focus);
  const replayNode = filtered ?? linked ?? data?.nodes.find(n => n.id === view?.focus);
  const currentCall = active?.find(c => c.taskId === taskId && c.stage === node?.id && c.role === node.role);
  const canvas = useRef<ReactFlowInstance | null>(null);

  const board = useRef<HTMLDivElement>(null);
  const autoStart = useRef(window.location.hash === '#/task/' + taskId + '/graph/highlights');
  useEffect(() => {
    if (!autoStart.current) return;
    if (!replay.graph) {
      if (!live.data || live.loading || error) return;
      replay.setHighlights(true);
      replay.load(live.data);
      return;
    }
    if (replay.loading) return;
    autoStart.current = false;
    if (replay.end > 0) {
      replay.play(true);
      board.current?.parentElement?.scrollIntoView({ block: 'start' });
    }
  }, [live.data, live.loading, error, replay.graph, replay.loading, replay.end]);
  useEffect(() => {
    const instance = canvas.current;
    const pos = focus && instance?.getNode(focus)?.position;
    if (!workshop || !pos || !instance || !board.current) return;
    const { x, y, zoom } = instance.getViewport();
    const { clientWidth, clientHeight } = board.current;
    if (x + pos.x * zoom < 0 || y + pos.y * zoom < 0 ||
        x + (pos.x + WIDTH) * zoom > clientWidth || y + (pos.y + height) * zoom > clientHeight)
      void instance.setCenter(pos.x + WIDTH / 2, pos.y + height / 2, { zoom });
  }, [focus, height, workshop]);

  function follow() {
    selectSupport(undefined);
    setFilter(undefined);
    setAtFrame(undefined);
    pin(undefined);
  }

  function pickEvent(e: Frame) {
    if (!data) return;
    follow();
    if (view) replay.seek(replay.events.indexOf(e));
    else pin(eventKey(e));
  }

  const showGraph = mode !== 'order' || !!view;
  const position = useMemo(() => data && showGraph && layout(data, planning || !!replay.plan, height), [data, showGraph, planning, replay.plan, height]);

  const flow = useMemo(() => {
    if (!data || !position) return { nodes: [] as Node[], edges: [] as Edge[] };
    const nodes: Node[] = data.nodes.map((n) => {
      const event = view?.last.get(n.id);
      const actor = view?.running.get(n.id);
      const role = actor || event?.role;
      const working = view ? !!actor : !!running?.has(n.id);
      let status = working ? 'running' : view ? event?.issue ? 'blocked' : event ? 'ready' : 'pending' : n.status.toLowerCase();
      let label: string = STATUS_LABEL[n.status];
      if (view) label = event ? event.issue || event.result || ACTION_LABEL[event.action] : '未知';
      else if (workshop && n.status === 'RUNNING') label = '步驟執行中';
      if (view && event?.action === 'RUNTIME_CALL') label = '已有呼叫紀錄';
      if (view && event?.action === 'STAGE_END' && event.result === 'OK') {
        label = '呼叫完成';
        status = 'done';
      }
      if (n.outlook && !working) {
        label = n.outlook;
        status = n.note ? 'blocked' : label.startsWith('等待') ? 'waiting' : label === '已派工' ? 'ready' : 'forecast';
      }
      if (working) label = workshop ? '呼叫執行中' : '執行中';
      const current = view ? view.focus === n.id : n.current;
      const helpers = helping.get(n.id);
      return {
        id: n.id,
        position: position(n.id),
        sourcePosition: planning || view ? Position.Right : Position.Bottom,
        targetPosition: planning || view ? Position.Left : Position.Top,
        data: {
          label: (
            <div className="gnode" title={n.note || `${n.id} · ${role || n.roleName || n.role || n.kind}`
              + (helpers ? `\n協作中：${helpers.join('、')}` : '')}>
              {helpers && <div className="gnode-support">協作中 · {helpers.join('、')}</div>}
              {workshop && <Robot role={role || n.role || n.kind} working={working} blocked={status === 'blocked'} />}
              <div className="gnode-id">{n.id}</div>
              <div className="gnode-role">{role && role !== n.role ? role : n.roleName ?? n.role ?? n.kind}</div>
              <div className="gnode-status">
                {status === 'waiting' ? '◷ ' : n.note ? '⚠ ' : ''}{label}
                {!view && n.visits > 0 && ` · ${n.visits}/${n.maxVisits} 次`}
              </div>
            </div>
          ),
        },
        className: `status-${status}${current ? ' current' : ''}${focus === n.id && (!view || workshop) ? ' selected' : ''}`,
        ...fixedNodeSize(WIDTH, height),
      };
    });
    for (const t of data.terminals)
      nodes.push({ id: t, position: position(t), data: { label: t === 'end' ? '結束' : t === 'human' ? '等人處理' : t }, className: 'terminal', ...fixedNodeSize(90, 40) });
    const edges: Edge[] = data.edges
      .filter((e) => planning || showControl || e.type === 'depends' || e.type === 'next')
      .map((e, i) => ({ animated: e.type === 'depends' && running?.has(e.to), id: `${e.from}-${e.to}-${e.type}-${i}`, source: e.from, target: e.to, markerEnd: { type: MarkerType.ArrowClosed }, ...edgeStyle(e) }));
    if (view?.focus && view.previous) {
      edges.push({ id: 'replay-path', className: 'replay-packet', source: view.previous, target: view.focus, animated: true,
        type: 'smoothstep', style: { stroke: 'var(--running)', strokeWidth: 3 },
        markerEnd: { type: MarkerType.ArrowClosed, color: 'var(--running)' } });
    }
    return { nodes, edges };
  }, [data, position, focus, showControl, view, planning, workshop, running, height, helping]);

  const graphKey = planning || view ? JSON.stringify(data?.nodes.map(n => n.id)) : mode;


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
        {!view && live.data && <button className="chip active" disabled={live.loading || !!error} onClick={() => { follow(); replay.load(live.data); }}>重播工作圖</button>}
        {(planning || view) && <label className="small">
          <input type="checkbox" checked={robots} onChange={e => { follow(); setRobots(e.target.checked); }} /> 機器人
        </label>}
        {showGraph && data && <span className="mono small">{data.progress}{view && ' · 配置 ' + data.revision.slice(0, 10)}</span>}
        {data?.warning && <span className="error">{data.warning}</span>}
        {(view || configured) && <label className="small">
          <input type="checkbox" checked={showControl} onChange={(e) => setShowControl(e.target.checked)} /> {view ? '顯示分支邊' : '顯示受阻與分支邊'}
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
      {workshop && planning && <p className="small muted">
        {roster.error ? '無法確認 Agent 呼叫，已停止工作動畫。' :
          '工作動畫依本任務的步驟與角色比對目前呼叫，每 5 秒更新。流動虛線標示該步驟的依賴，非交接紀錄。'}
      </p>}
      {view && !workshop && <ReplayControls p={replay} />}
      {!showGraph ? data && <ExecutionPath taskId={taskId} refresh={refresh} graph={data} /> : planning && !data ? (
        !error && <p>讀取本次規劃中…</p>
      ) : (planning || (view && !replay.loading)) && !data?.nodes.length && !workshop ? (
        <p>目前沒有可確認的 Agent 步驟。</p>
      ) : <>
      <div className={workshop ? 'workshop-layout' : view ? 'graph-layout replay-layout' : 'graph-layout'}>
        {workshop && <section className="support-team" aria-label="系統協作角色">
          <strong>系統協作 <small>{team.length}</small></strong>
          {!team.length && <span className="muted small">尚無協作呼叫</span>}
          {team.map(({ actor, event: call, running: open }) => {
            const working = open && (!!view || (!feed.error && !feed.more));
            return <button key={actor} aria-pressed={assisting?.actor === actor} className={working ? 'busy' : ''}
              onClick={() => {
                follow();
                selectSupport(actor);
                if (view) { replay.play(false); setAtFrame(currentFrame); }
              }}>
              <Robot role={actor} working={working} blocked={!!call.issue} />
              <span><b>{supportLabel(call.support!.type)}</b><small>{actor}</small></span>
              <em>{working ? '執行中' : open ? '待更新' : call.issue || (call.result === 'OK' ? '呼叫完成' : call.result || '已結束')}</em>
            </button>;
          })}
        </section>}
        {workshop && data?.nodes.some(n => n.note) && <div className="dispatch-note">
          {data.nodes.filter(n => n.note).map(n => <div key={n.id}><b>{n.roleName || n.role} · 派工失敗</b>　{n.note}</div>)}
        </div>}
        <div ref={board} className={(workshop ? 'graph workshop' : 'graph') + (view ? ' replay-board' : '')}>
          {view && <ReplaySignal p={replay} />}
          {!data?.nodes.length && !replay.loading && <p>目前沒有可確認的 Agent 步驟。</p>}
          {!!data?.nodes.length && (
            <ReactFlow key={`${height}-${graphKey}-${data.revision}-${showControl}-${!!view}`} nodes={flow.nodes} edges={flow.edges} fitView fitViewOptions={{ padding: workshop ? 0.18 : planning ? 0.3 : 0.15 }} minZoom={0.2} nodesDraggable={false} nodesConnectable={false}
              onInit={instance => { canvas.current = instance; }}
              onNodeClick={(_, n) => {
                if (workshop) {
                  follow();
                  setFilter(n.id);
                  setAtFrame(view ? currentFrame : undefined);
                  if (view) replay.play(false);
                  return;
                }
                if (!view) setSelected(n.id);
                else {
                  const event = view.last.get(n.id);
                  if (event) replay.seek(replay.events.indexOf(event));
                }
              }} proOptions={{ hideAttribution: true }}>
              {!workshop && <Background />}
              <Controls showInteractive={false} />
            </ReactFlow>
          )}
        </div>
        {view && workshop && <ReplayControls p={replay} />}
        <div className={workshop ? 'workshop-panels' : 'graph-details'}>
        {workshop && assisting?.support ? <aside className="graph-side">
          <h3>系統協作 · {supportLabel(assisting.support.type)}</h3>
          <dl className="kv">
            <dt>角色</dt><dd>{assisting.actor}</dd>
            <dt>呼叫</dt><dd>#{assisting.id} · {assisting.support.type}</dd>
            <dt>關聯步驟</dt><dd>{assisting.support.stage || '—'}</dd>
            <dt>選取事件</dt><dd>{formatTime(assisting.at)} · {ACTION_LABEL[assisting.action]} {assisting.result}</dd>
            <dt>執行環境</dt><dd>{assisting.support.runtime} · {assisting.support.model || '預設'}</dd>
          </dl>
          <p className="small muted">呼叫完成只表示這次協作已結束，派工與驗收結果請看後續紀錄。</p>
        </aside> : view ? <aside className="graph-side" key={replay.index}>
          {workshop && <h3>角色資訊 · {event?.role || replayNode?.roleName || replayNode?.role || '事件'}</h3>}
          {replayNode?.outlook && <p>{replayNode.outlook}　{replayNode.note}</p>}
          {filtered?.proposalId && <p className="small">規劃依據 · 階段回報 #{filtered.proposalId} 與配置路線</p>}
          <ReplayDetail p={replay} filter={workshop ? filtered : undefined} />
          {workshop && data && replayNode && currentFrame &&
            <StageStats graph={data} node={replayNode}
              role={event?.role || replayNode.role || ''}
              stages={replay.stages} events={events} at={currentFrame.at} />}
        </aside> : <aside className="graph-side">
          {!node && <p className="muted">{pinned ? "此事件無法定位到目前版本的節點。" : "點選節點看工作單、目標與造訪次數。"}</p>}
          {node && (
            <div>
              <h3>{workshop && '角色資訊 · '}{node.id}</h3>
              <dl className="kv">
                {workshop && <><dt>呼叫</dt><dd>{!running ? '未知' : running?.has(node.id) ? '執行中' : '無執行中呼叫'}</dd></>}
                <dt>狀態</dt><dd>{node.outlook || STATUS_LABEL[node.status]}{node.current ? '（目前節點）' : ''}</dd>
                <dt>角色</dt><dd>{node.roleName ?? (node.role ? '' : node.kind)} <span className="mono small">{node.role}</span></dd>
                <dt>{currentCall ? '執行環境' : '配置環境'}</dt>
                <dd className="mono">{currentCall ? `${currentCall.runtime} · ${currentCall.model || 'CLI 預設'}`
                  : `${node.runtime ?? '—'} ${node.model ?? ''}`}</dd>
                <dt>契約／權限</dt><dd className="mono">{node.gate ?? '—'} / {node.scope ?? '—'}</dd>
                <dt>造訪</dt><dd>{node.visits}／{node.maxVisits}</dd>
                <dt>收據</dt><dd>{node.hasReceipt ? '有' : '無'}{node.blocked ? '，有未解受阻' : ''}</dd>
              </dl>
              {workshop && data && !feed.error && !feed.loading && <StageStats key={node.id} graph={data} node={node} role={node.role || ''}
                stages={feed.stages} events={events} />}
              {node.proposalId && <p className="small">規劃依據 · 階段回報 #{node.proposalId} 與配置路線</p>}
              {node.note && <p className="error">{node.note}</p>}
              {node.objective && (<><h4>目標</h4><p>{node.objective}</p></>)}
              <h4>工作單</h4>
              <JsonBlock value={node.workOrder} open />
            </div>
          )}
        </aside>}
        {workshop && data && <WorkflowEvents graph={data} events={events} filter={filtered} collaborator={chosen} selected={event}
          onSelect={pickEvent} onClear={() => { follow(); void canvas.current?.fitView({ padding: 0.18 }); }}
          live={view ? undefined : feed} />}
        </div>
      </div>
      {view ? <p className="legend small">「執行中」＝當時正在呼叫，紫框標示本步或執行中的節點，紫線＝相鄰不同節點的紀錄順序，紅色＝異常。{workshop ? '點機器人篩選事件，點事件定位並回到該時刻。' : '點節點回到最近紀錄。'}上方任務摘要仍為即時資料。</p> : <p className="legend small">
        <span className="dot status-done" />完成 <span className="dot status-running" />執行中 <span className="dot status-blocked" />受阻
        <span className="dot status-ready" />可開始 <span className="dot status-pending" />未開始 ｜ 虛線＝依賴、實線＝下一步{!planning && '、紅虛線＝受阻去處'}、藍線＝分支
      </p>}
      </>}
    </div>
  );
}
