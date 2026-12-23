import type { Frame } from './replay';
import type { Brief, GraphNode, GraphResult, Json } from './types';

// 受控節點每次刷新都會重建。只設 CSS 尺寸會清掉 React Flow 的量測值與連線端點，
// 而尺寸沒變時不一定會再收到 ResizeObserver 通知。
export function fixedNodeSize(width: number, height: number) {
  return { width, height, measured: { width, height } };
}

function fields(value: Json | undefined): Record<string, Json> {
  return value && typeof value === 'object' && !Array.isArray(value) ? value : {};
}

/** 以有效工作單為準，沿結構化回報與配置補上尚未派工的預計路線。 */
export function taskPlan(graph: GraphResult, brief: Partial<Brief>, participants?: ReadonlySet<string>, events: Frame[] = [], replay = false): GraphResult {
  // 舊快照的派工與工作單沒有生效時間，重播只採用當時已出現的證據。
  const known = new Map(graph.nodes.map(n => [n.id, n]));
  const reports = new Map<string, Frame>();
  const seen = new Set<string>();
  const failures = new Map<string, string>();
  const assignedAt = new Map<string, string>();
  let waiting: GraphNode['outlook'];
  let lastStage: string | undefined;
  for (const e of events) {
    if (e.revision ? e.revision !== graph.revision : graph.history?.length) continue;
    if (e.rejectedFrom) failures.set(e.rejectedFrom, e.detail);
    if (e.action === 'STATE_CHANGE' && /^[A-Z_]+ → [A-Z_]+$/.test(e.detail)) {
      const state = e.detail.split(' → ')[1];
      waiting = state.startsWith('AWAIT_') ? (state.includes('APPROVAL') ? '等待核准' : '等待處理') : undefined;
    }
    if (!e.node || !known.has(e.node)) continue;
    if (e.action === 'REPORT') reports.set(e.node, e);
    if (e.action === 'STAGE_START' || e.action === 'REPORT') failures.delete(e.node);
    if (e.action === 'DISPATCH' && e.role) assignedAt.set(e.node, e.role);
    else {
      seen.add(e.node);
      lastStage = e.node;
      if (e.action === 'STAGE_START' && e.role) assignedAt.set(e.node, e.role);
    }
  }
  if (replay) {
    brief = {};
    graph = { ...graph, current: graph.entry ?? lastStage ?? graph.current, activeNode: null,
      nodes: graph.nodes.map(n => ({ ...n, current: false, blocked: false, visits: 0,
        status: 'PENDING', hasReceipt: false, workOrder: null, objective: null })) };
  }
  const items = fields(brief.workPlan).items;
  const planned = new Set(Array.isArray(items) ? items.map(item => fields(item).id) : []);
  const assignments = fields(brief.assignments);
  const branches = new Set(graph.edges.filter(e => e.type === 'route').map(e => e.from));
  const next = new Map(graph.edges.filter(e => e.type === 'next').map(e => [e.from, e.to]));
  const path = new Set<string>();
  let id = graph.activeNode ?? graph.current;
  while (!planned.size && id && !path.has(id)) {
    path.add(id);
    if (branches.has(id)) break;
    id = next.get(id) ?? null;
  }

  // 只能依結構化選路展開。後續若有多個可繼續的分支，不替角色選路。
  const forecast = new Map<string, { role?: string; source: string; direct: boolean }>();
  for (const [source, report] of reports) {
    if (planned.size || !report.route) continue;
    const choices = graph.edges.filter(e => e.from === source && e.type === 'route' && e.label === report.route);
    if (choices.length !== 1) continue;
    let target: string | undefined = choices[0].to;
    const visited = new Set([source]);
    while (target && known.get(target)?.role && !visited.has(target)) {
      const direct = visited.size === 1;
      const role = direct && typeof report.proposed === 'string' && report.proposed.trim() ? report.proposed : undefined;
      if (direct || !forecast.has(target)) forecast.set(target, { role, direct, source });
      visited.add(target);
      if (reports.get(target)?.route) break;
      const routes = graph.edges.filter(e => e.from === target && e.type === 'route');
      const onward = new Set(routes.map(e => e.to).filter(to => known.get(to)?.role));
      target = routes.length ? (onward.size === 1 ? [...onward][0] : undefined) : next.get(target);
    }
  }
  const nodes: GraphNode[] = [];
  for (const node of graph.nodes) {
    const prediction = forecast.get(node.id);
    const assigned = replay ? assignedAt.get(node.id) : fields(assignments[node.id]).role;
    const ordered = fields(node.workOrder).role;
    const role = typeof assigned === 'string' ? assigned : typeof ordered === 'string' ? ordered : (!seen.has(node.id) && !node.visits && !node.hasReceipt && prediction?.role) || node.role;
    const scheduled = prediction || planned.has(node.id) || node.workOrder || typeof assigned === 'string' || path.has(node.id);
    const involved = seen.has(node.id) || participants?.has(node.id) || node.id === graph.activeNode || node.id === graph.current || node.current || node.visits > 0 || node.hasReceipt
      || node.blocked || node.status === 'RUNNING';
    if (!role || (!scheduled && !involved)) continue;
    // 改派時，原配置角色的名稱、模型與 runtime 不代表這次的執行者。
    const selected = role === node.role ? node : { ...node, role, roleName: null, runtime: null, model: null };
    const started = seen.has(node.id) || node.visits > 0 || node.hasReceipt || node.status === 'RUNNING' || node.blocked;
    const note = prediction?.direct ? failures.get(prediction.source) : undefined;
    const outlook: GraphNode['outlook'] = waiting && node.id === (replay ? lastStage : graph.current) ? waiting
      : started ? undefined : assigned || node.workOrder ? '已派工'
      : note ? '派工失敗' : prediction && !prediction.direct && node.gate === 'SERVICE' ? '依條件執行'
      : prediction?.direct || planned.has(node.id) ? '已規劃' : prediction || path.has(node.id) && node.id !== graph.current ? '待確認' : undefined;
    nodes.push({ ...selected, outlook, proposalId: prediction && reports.get(prediction.source)?.id, note: outlook === '派工失敗' ? note : undefined });
  }
  const visible = new Set(nodes.map(n => n.id));
  const edges = graph.edges.filter(e => visible.has(e.from) && visible.has(e.to)
    && e.type !== 'blocked' && !(e.type === 'next' && branches.has(e.from)));
  const primary = nodes.filter(n => n.outlook !== '依條件執行');
  const extra = nodes.length - primary.length;
  const progress = '本次 ' + new Set(primary.map(n => n.role)).size + ' 個角色 · ' + primary.length + ' 個步驟'
    + (extra ? ' · 另有 ' + extra + ' 個條件步驟' : '');
  return { ...graph, nodes, edges, terminals: [], progress };
}

/** 只有同一任務、同一步驟、同一派工角色的 runtime 呼叫能驅動機器人。 */
export function runningSteps(taskId: string, nodes: GraphNode[],
  calls: readonly { taskId: string; stage: string; role: string }[]) {
  const assigned = new Map(nodes.map(n => [n.id, n.role]));
  return new Set(calls.filter(c => c.taskId === taskId && assigned.get(c.stage) === c.role).map(c => c.stage));
}
