import type { AuditRow, GraphResult } from './types';

export type Attempt = { id: number; at: string; node: string; report?: { status?: string; verdict?: string; summary?: string } };
export type Frame = {
  id: number; at: string; action: string; actor?: string; detail: string; node?: string;
  result?: string; issue?: string; revision?: string; role?: string;
};

function auditFrame(row: AuditRow): Frame {
  const { id, at, action, actor } = row;
  const detail = row.detail ?? '';
  // Only the engine's structured prefix identifies a graph node. Free text may quote unrelated IDs.
  const call = action === 'RUNTIME_CALL' && /^節點=([^；;（(\s]+)(?:（[^）]*）)?；配置=([^；]+)/.exec(detail);
  const dispatch = action === 'DISPATCH' && /^節點=([^；]+)；角色=([^；]+)/.exec(detail);
  const rework = dispatch && /；返工=([\s\S]*?)；目標=/.exec(detail)?.[1].trim();
  const issue = ({ ERROR: '錯誤', REJECTED: '退回', TOOL_DENIED: '工具被拒' } as Record<string,string>)[action]
    ?? (rework && rework !== '首次執行' ? '返工' : undefined);
  return { id, at, action, actor, detail, issue,
    node: call ? call[1] : dispatch ? dispatch[1] : undefined,
    role: call ? actor : dispatch ? dispatch[2] : undefined,
    revision: call ? call[2] : undefined };
}

function reportFrame({ id, at, node, report }: Attempt): Frame {
  const result = [report?.status, report?.verdict].filter(v => typeof v === 'string').join(' · ');
  const issue = /\bBLOCKED\b/i.test(result) ? '受阻'
    : /\b(FAIL|FAILED|REJECT(?:ED)?|ERROR|CHANGES_REQUESTED|REQUEST_CHANGES)\b/i.test(result) ? '回報未通過' : undefined;
  return { id, at, node, action: 'REPORT', result, issue, detail: String(report?.summary ?? '') };
}

// Reports have independent IDs. Never join by proximity or assume a call implies a pass.
export function frames(rows: AuditRow[], attempts: Attempt[]) {
  const times = (at: string) => Date.parse(at) || 0;
  return [...rows.map(auditFrame), ...attempts.map(reportFrame)].sort((a, b) =>
    times(a.at) - times(b.at) || (a.action === 'REPORT' ? 1 : 0) - (b.action === 'REPORT' ? 1 : 0) || a.id - b.id);
}

export function project(graph: GraphResult, events: Frame[], index: number) {
  const nodes = new Map(graph.nodes.map(n => [n.id, n]));
  const last = new Map<string, Frame>();
  let previous: string | undefined;
  let focus: string | undefined;
  for (let i = 0; i <= index && i < events.length; i++) {
    const e = events[i];
    if (!e.node) continue;
    if (!nodes.has(e.node) || (e.revision ? e.revision !== graph.revision : graph.history.length > 0)) {
      previous = focus = undefined;
      continue;
    }
    if (focus !== e.node) {
      previous = focus;
      focus = e.node;
    }
    last.set(e.node, e);
  }
  if (!events[index]?.node) focus = undefined;
  return { last, focus, previous, node: focus ? nodes.get(focus) : undefined };
}
