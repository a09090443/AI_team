import type { AuditRow, GraphResult } from './types';

export type Call = {
  runtime?: string; requested_model?: string; elapsed_ms?: number;
  usage?: { input?: number; output?: number }[];
  id: number; at: string; finished_at?: string | null; node: string; visit: number; actor: string; call_type: string; status: string; config_revision: string;
};
export type Attempt = { id: number; at: string; node: string; report?: { route?: string; handoff?: { role?: string }; status?: string; verdict?: string; summary?: string } };
export type Frame = {
  id: number; at: string; action: string; actor?: string; detail: string; node?: string;
  route?: string; proposed?: string; rejectedFrom?: string;
  support?: { type: string; stage: string; runtime?: string; model?: string };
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
  const rejectedFrom = action === 'REJECTED' ? /^節點 ([^：]+)：自主派工未通過：/.exec(detail)?.[1] : undefined;
  return { id, at, action, actor, detail, issue, rejectedFrom,
    node: call ? call[1] : dispatch ? dispatch[1] : undefined,
    role: call ? actor : dispatch ? dispatch[2] : undefined,
    revision: call ? call[2] : undefined };
}

function reportFrame({ id, at, node, report }: Attempt): Frame {
  const result = [report?.status, report?.verdict].filter(v => typeof v === 'string').join(' · ');
  const issue = /\bBLOCKED\b/i.test(result) ? '受阻'
    : /\b(FAIL|FAILED|REJECT(?:ED)?|ERROR|CHANGES_REQUESTED|REQUEST_CHANGES)\b/i.test(result) ? '回報未通過' : undefined;
  return { id, at, node, action: 'REPORT', route: report?.route, proposed: report?.handoff?.role, result, issue, detail: String(report?.summary ?? '') };
}

export function matches(graph: GraphResult, revision?: string) {
  return revision ? revision === graph.revision : graph.history.length === 0;
}

export function participants(graph: GraphResult, events: Frame[], stages: Call[]) {
  const ids = new Set<string>();
  for (const e of events) if (e.node && matches(graph, e.revision)) ids.add(e.node);
  for (const c of stages) if (matches(graph, c.config_revision)) ids.add(c.node);
  return ids;
}

// Reports have independent IDs. Never join by proximity or assume a call implies a pass.
export function frames(rows: AuditRow[], attempts: Attempt[], stages: Call[] = [], since = -Infinity, until = Infinity) {
  const times = (at: string) => Date.parse(at) || 0;
  const boundaries: Frame[] = [];
  for (const c of stages) {
    const support = c.call_type && c.call_type !== 'STAGE'
      ? { type: c.call_type, stage: c.node, runtime: c.runtime, model: c.requested_model } : undefined;
    const base = { id: c.id, node: support ? undefined : c.node, support, role: c.actor, actor: c.actor, revision: c.config_revision };
    const start = Date.parse(c.at);
    const finish = Date.parse(c.finished_at ?? '');
    if (start > since && start <= until && (!support || finish >= start || c.status === 'RUNNING')) boundaries.push({ ...base, at: c.at, action: support ? 'SUPPORT_START' : 'STAGE_START', detail: support ? supportLabel(support.type) + ' 開始' : '階段呼叫開始' });
    if (c.finished_at && finish >= start && finish > since && finish <= until)
      boundaries.push({ ...base, at: c.finished_at, action: support ? 'SUPPORT_END' : 'STAGE_END', detail: support ? supportLabel(support.type) + ' 結束' : '階段呼叫結束', result: c.status,
        issue: ['ERROR', 'FAILED', 'FAIL', 'BLOCKED'].includes(c.status) ? '呼叫異常' : undefined });
  }
  return [...boundaries, ...rows.map(auditFrame), ...attempts.map(reportFrame)].sort((a, b) =>
    times(a.at) - times(b.at) || (a.action === 'REPORT' ? 1 : 0) - (b.action === 'REPORT' ? 1 : 0) || a.id - b.id);
}

export function project(graph: GraphResult, events: Frame[], index: number, stages: Call[] = []) {
  const nodes = new Map(graph.nodes.map(n => [n.id, n]));
  const last = new Map<string, Frame>();
  let previous: string | undefined;
  let focus: string | undefined;
  for (let i = 0; i <= index && i < events.length; i++) {
    const e = events[i];
    if (!e.node) continue;
    if (!nodes.has(e.node) || !matches(graph, e.revision)) {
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
  // 用半開區間重算，跳步、倒退和跨批次時都不沿用後一刻的狀態。
  const running = new Map<string, string>();
  const time = Date.parse(events[index]?.at ?? '');
  for (const c of stages) {
    if (!nodes.has(c.node) || !matches(graph, c.config_revision)) continue;
    if (Date.parse(c.at) <= time && (c.finished_at ? time < Date.parse(c.finished_at) : c.status === 'RUNNING'))
      running.set(c.node, c.actor);
  }
  return { running, last, focus, previous, node: focus ? nodes.get(focus) : undefined };
}

/** 三種來源的流水號互不相干，開始與結束也會共用同一呼叫編號。 */
export function eventKey(e: Frame) {
  return JSON.stringify([e.action, e.id, e.at]);
}

export function eventNode(graph: GraphResult, e: Frame) {
  if (!matches(graph, e.revision)) return undefined;
  if (e.rejectedFrom) return graph.nodes.find(n => n.note === e.detail);
  return e.node ? graph.nodes.find(n => n.id === e.node) : undefined;
}

export function callStats(calls: Call[], graph: GraphResult, node: string, role: string, at: number) {
  const callsHere = calls.filter(c => c.node === node && c.actor === role && matches(graph, c.config_revision)
    && Date.parse(c.at) <= at);
  const last = callsHere.at(-1);
  let tokens = 0, covered = 0, finished = 0, elapsed = 0;
  for (const c of callsHere) {
    const start = Date.parse(c.at);
    const end = Date.parse(c.finished_at ?? '');
    if (!(end >= start && end <= at)) {
      if (end > at || c.status === 'RUNNING') elapsed += at - start;
      continue;
    }
    elapsed += c.elapsed_ms ?? end - start;
    finished++;
    if (Array.isArray(c.usage) && c.usage.length && c.usage.every(u => Number.isSafeInteger(u?.input) && Number.isSafeInteger(u?.output))) {
      covered++;
      for (const u of c.usage) tokens += u.input! + u.output!;
    }
  }
  return { last, covered, finished, tokens, elapsed };
}

export function replaySignal(graph: GraphResult, e: Frame) {
  if (e.issue) return { kind: 'alert', label: e.issue };
  if (e.support) return { kind: 'agent', label: supportLabel(e.support.type) };
  const state = e.action === 'STATE_CHANGE' && /^[A-Z_]+ → ([A-Z_]+)$/.exec(e.detail)?.[1];
  if (state === 'COMPLETED') return { kind: 'done', label: '任務完成' };
  if (state === 'FAILED') return { kind: 'alert', label: '任務失敗' };
  if (state && /^(AWAIT_|WAITING_)/.test(state)) {
    const label = state === 'WAITING_QUOTA' ? '等待額度' : state.includes('APPROVAL') ? '等待核准' : '等待處理';
    return { kind: 'wait', label };
  }
  const node = eventNode(graph, e);
  if (node) return { kind: 'agent', label: node.id };
  if (e.node || e.action === 'BUTTON' || e.action === 'RECEIVED' || e.action === 'OWNER_CLOSE')
    return { kind: 'notice', label: e.node ? '未對應節點' : '任務事件' };
  return { kind: 'system', label: '系統事件' };
}

// 只壓縮自動播放的停靠點，所有索引仍指向原始事件。
export function replaySteps(graph: GraphResult, events: Frame[]) {
  const steps = events.map(e => ({ ...replaySignal(graph, e), count: 1 }));
  for (let i = steps.length - 2; i >= 0; i--) {
    if (steps[i].kind === 'system' && steps[i + 1].kind === 'system')
      steps[i].count += steps[i + 1].count;
  }
  return steps;
}

export function supportLabel(type: string) {
  // 與 Slack 進度（RoleProgress）用語一致；未列出的類型保留原代碼，方便回查 agent_execution.call_type。
  const labels: Record<string,string> = { LIVE_REVIEW: '獨立查核', DISPATCH: '總控選角', EXPLAIN: '任務說明',
    CONSULT: '角色諮詢', SUPERVISION: '執行監督', EVIDENCE: '獨立補證', OBSERVER: '獨立核對', RULES: '實作前準備',
    SUPPORT: '協作查證', DISPATCH_RECOVERY: '派工修正', DIALOGUE: '角色對話' };
  return labels[type] ?? type;
}

/** 把仍在進行的協作呼叫掛回它協助的步驟；只依呼叫紀錄的 node，不從自由文字猜。 */
export function assistedSteps(team: ReturnType<typeof collaborators>) {
  const map = new Map<string, string[]>();
  for (const { actor, event, running } of team) {
    const stage = event.support?.stage;
    if (running && stage) map.set(stage, [...(map.get(stage) ?? []), `${supportLabel(event.support!.type)} · ${actor}`]);
  }
  return map;
}

// 按呼叫 ID 追蹤，平行呼叫的結束事件不應熄滅另一個尚在執行的工作。
export function collaborators(events: Frame[]) {
  const roles = new Map<string, { last: Frame; open: Map<number, Frame> }>();
  for (const e of events) {
    if (!e.support || !e.actor) continue;
    const item = roles.get(e.actor) ?? { last: e, open: new Map<number, Frame>() };
    if (e.action === 'SUPPORT_START') item.open.set(e.id, e);
    else item.open.delete(e.id);
    item.last = e;
    roles.set(e.actor, item);
  }
  return Array.from(roles, ([actor, { last, open }]) => ({
    actor, event: Array.from(open.values()).at(-1) ?? last, running: open.size > 0,
  }));
}
