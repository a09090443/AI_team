import { useMemo, useState } from 'react';
import { Background, Controls, MarkerType, ReactFlow, type Edge, type Node } from '@xyflow/react';
import dagre from '@dagrejs/dagre';
import { useApi } from '../api';
import type { GraphEdge, GraphNode, GraphResult } from '../types';
import { JsonBlock } from '../ui';

const STATUS_LABEL: Record<string, string> = { PENDING: '未開始', READY: '可開始', RUNNING: '執行中', DONE: '完成', BLOCKED: '受阻' };
const WIDTH = 190;
const HEIGHT = 74;

/** 只用依賴邊與「下一步」排版，受阻與分支邊可能成環，不參與排版。 */
function layout(graph: GraphResult) {
  const g = new dagre.graphlib.Graph();
  g.setGraph({ rankdir: 'LR', nodesep: 28, ranksep: 70 });
  g.setDefaultEdgeLabel(() => ({}));
  for (const n of graph.nodes) g.setNode(n.id, { width: WIDTH, height: HEIGHT });
  for (const t of graph.terminals) g.setNode(t, { width: 90, height: 40 });
  for (const e of graph.edges) if (e.type === 'depends' || e.type === 'next') g.setEdge(e.from, e.to);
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

export function GraphTab({ taskId, refresh }: { taskId: string; refresh: number }) {
  const [history, setHistory] = useState<number | null>(null);
  const [selected, setSelected] = useState<string | null>(null);
  // 分流節點通常有通往每個節點的分支，預設只畫依賴與下一步，需要時再打開。
  const [showControl, setShowControl] = useState(false);
  const path = `/tasks/${taskId}/graph${history == null ? '' : `?history=${history}`}`;
  const { data, error } = useApi<GraphResult>(path, refresh);

  const flow = useMemo(() => {
    if (!data) return { nodes: [] as Node[], edges: [] as Edge[] };
    const position = layout(data);
    const nodes: Node[] = data.nodes.map((n) => ({
      id: n.id,
      position: position(n.id),
      data: {
        label: (
          <div className="gnode">
            <div className="gnode-id">{n.id}</div>
            <div className="gnode-role">{n.roleName ?? n.kind}</div>
            <div className="gnode-status">
              {STATUS_LABEL[n.status]}
              {n.visits > 0 && ` · ${n.visits}/${n.maxVisits} 次`}
            </div>
          </div>
        ),
      },
      className: `status-${n.status.toLowerCase()}${n.current ? ' current' : ''}${selected === n.id ? ' selected' : ''}`,
      style: { width: WIDTH, height: HEIGHT },
    }));
    for (const t of data.terminals)
      nodes.push({ id: t, position: position(t), data: { label: t === 'end' ? '結束' : t === 'human' ? '等人處理' : t }, className: 'terminal', style: { width: 90, height: 40 } });
    const edges: Edge[] = data.edges
      .filter((e) => showControl || e.type === 'depends' || e.type === 'next')
      .map((e, i) => ({ id: `${e.from}-${e.to}-${e.type}-${i}`, source: e.from, target: e.to, markerEnd: { type: MarkerType.ArrowClosed }, ...edgeStyle(e) }));
    return { nodes, edges };
  }, [data, selected, showControl]);

  const node: GraphNode | undefined = data?.nodes.find((n) => n.id === selected);

  return (
    <div>
      {error && <p className="error">讀取失敗：{error}</p>}
      {data && (
        <div className="toolbar">
          <span className="mono small">{data.progress}</span>
          {data.warning && <span className="error">{data.warning}</span>}
          <label className="small">
            <input type="checkbox" checked={showControl} onChange={(e) => setShowControl(e.target.checked)} /> 顯示受阻與分支邊
          </label>
          {data.history.length > 0 && (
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
      )}
      <div className="graph-layout">
        <div className="graph">
          {data && (
            <ReactFlow key={`${data.revision}-${showControl}`} nodes={flow.nodes} edges={flow.edges} fitView fitViewOptions={{ padding: 0.15 }} minZoom={0.2} nodesDraggable={false} nodesConnectable={false}
              onNodeClick={(_, n) => setSelected(n.id)} proOptions={{ hideAttribution: true }}>
              <Background />
              <Controls showInteractive={false} />
            </ReactFlow>
          )}
        </div>
        <aside className="graph-side">
          {!node && <p className="muted">點選節點看工作單、目標與造訪次數。</p>}
          {node && (
            <div>
              <h3>{node.id}</h3>
              <dl className="kv">
                <dt>狀態</dt><dd>{STATUS_LABEL[node.status]}{node.current ? '（目前節點）' : ''}</dd>
                <dt>角色</dt><dd>{node.roleName ?? '—'} <span className="mono small">{node.role}</span></dd>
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
        </aside>
      </div>
      <p className="legend small">
        <span className="dot status-done" />完成 <span className="dot status-running" />執行中 <span className="dot status-blocked" />受阻
        <span className="dot status-ready" />可開始 <span className="dot status-pending" />未開始 ｜ 虛線＝依賴、實線＝下一步、紅虛線＝受阻去處、藍線＝分支
      </p>
    </div>
  );
}
