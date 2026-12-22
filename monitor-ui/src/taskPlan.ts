import type { Brief, GraphNode, GraphResult, Json } from './types';

function fields(value: Json | undefined): Record<string, Json> {
  return value && typeof value === 'object' && !Array.isArray(value) ? value : {};
}

/** 只從當前位置沿無分支的下一步展開。過去造訪的節點不能用來預測接下來的路線。 */
export function taskPlan(graph: GraphResult, brief: Partial<Brief>, participants?: ReadonlySet<string>): GraphResult {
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

  const nodes: GraphNode[] = [];
  for (const node of graph.nodes) {
    const assigned = fields(assignments[node.id]).role;
    const ordered = fields(node.workOrder).role;
    const role = typeof assigned === 'string' ? assigned : typeof ordered === 'string' ? ordered : node.role;
    const scheduled = planned.has(node.id) || node.workOrder || typeof assigned === 'string' || path.has(node.id);
    const involved = participants?.has(node.id) || node.id === graph.activeNode || node.id === graph.current || node.current || node.visits > 0 || node.hasReceipt
      || node.blocked || node.status === 'RUNNING';
    if (!role || (!scheduled && !involved)) continue;
    // 改派時，原配置角色的名稱、模型與 runtime 不代表這次的執行者。
    nodes.push(role === node.role ? node : { ...node, role, roleName: null, runtime: null, model: null });
  }
  const visible = new Set(nodes.map(n => n.id));
  const edges = graph.edges.filter(e => visible.has(e.from) && visible.has(e.to)
    && e.type !== 'blocked' && !(e.type === 'next' && branches.has(e.from)));
  return { ...graph, nodes, edges, terminals: [], progress: `本次 ${new Set(nodes.map(n => n.role)).size} 個角色 · ${nodes.length} 個步驟` };
}

/** 只有同一任務、同一步驟、同一派工角色的 runtime 呼叫能驅動機器人。 */
export function runningSteps(taskId: string, nodes: GraphNode[],
  calls: readonly { taskId: string; stage: string; role: string }[]) {
  const assigned = new Map(nodes.map(n => [n.id, n.role]));
  return new Set(calls.filter(c => c.taskId === taskId && assigned.get(c.stage) === c.role).map(c => c.stage));
}
