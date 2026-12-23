// 與 orchestrator/src/main/java/com/zipe/aiteam/monitor 的回傳型別對應。

export type Json = null | boolean | number | string | Json[] | { [key: string]: Json };

export interface TaskRow {
  blocked: boolean;
  id: string;
  state: string;
  requester: string;
  request: string;
  createdAt: string;
  updatedAt: string;
  node: string | null;
  activeNode: string | null;
  dialogue: boolean;
  continuationOf: string | null;
  successor: string | null;
}

export interface TaskSummary {
  task: {
    id: string;
    state: string;
    channel: string;
    requester: string;
    request: string;
    redoCount: number;
    failureReason: string | null;
    createdAt: string;
    updatedAt: string;
  };
  flow?: {
    revision: string | null;
    project: string | null;
    team: string | null;
    node: string | null;
    activeNode: string | null;
    transitions: number;
    maxTransitions: number;
    lastBlockReason: string | null;
    pendingDispatch: string | null;
    dialogue: boolean;
    continuationOf: string | null;
    successor: string | null;
    prUrl: string | null;
    dynamicPlan: boolean;
  };
}

export interface AuditRow {
  id: number;
  at: string;
  actor: string;
  action: string;
  detail: string | null;
  costUsd: number | null;
  sessionId: string | null;
}

export type NodeStatus = 'PENDING' | 'READY' | 'RUNNING' | 'DONE' | 'BLOCKED';

export interface GraphNode {
  outlook?: '已規劃' | '待確認' | '依條件執行' | '已派工' | '派工失敗' | '等待核准' | '等待處理';
  note?: string;
  proposalId?: number;
  id: string;
  kind: string;
  role: string | null;
  roleName: string | null;
  runtime: string | null;
  model: string | null;
  gate: string | null;
  scope: string | null;
  status: NodeStatus;
  visits: number;
  maxVisits: number;
  current: boolean;
  hasReceipt: boolean;
  blocked: boolean;
  objective: string | null;
  workOrder: Json;
}

export interface GraphEdge {
  from: string;
  to: string;
  type: 'depends' | 'next' | 'blocked' | 'route';
  label: string;
}

export interface GraphResult {
  revision: string;
  entry: string | null;
  current: string | null;
  activeNode: string | null;
  progress: string | null;
  nodes: GraphNode[];
  edges: GraphEdge[];
  terminals: string[];
  history: string[];
  warning: string | null;
}

export interface Brief {
  request: string;
  requester: string;
  createdAt: string;
  workPlan?: Json;
  workOrders?: Json;
  assignments?: Json;
  assignmentHistory?: Json;
  baselineRevision?: Json;
  supplements?: Json;
  issueContext?: Json;
  pendingDispatch?: Json;
}

export interface RolePrompt {
  role: string;
  name: string;
  runtime: string | null;
  model: string | null;
  path: string | null;
  frozen: string | null;
  current: string | null;
  changed: boolean;
}

export interface PromptCall {
  revision: string;
  call: string;
  node: string;
  modifiedAt: string;
  files: string[];
}

export interface Prompts {
  frozen: { revision: string; roles: RolePrompt[]; shared: RolePrompt | null } | null;
  calls: PromptCall[];
}

export interface PromptContent {
  revision: string;
  call: string;
  file: string;
  text: string;
  bytes: number;
  truncated: boolean;
}

export interface MemorySection {
  key: string;
  label: string;
  description: string;
  entries: number;
  chars: number;
  limit: number | null;
  content: Json;
}

export interface Memory {
  shared: MemorySection[];
  sessions: { node: string; role: string | null; runtime: string | null; model: string | null; sessionId: string | null; completedAt: string }[];
  checkpoint: { role: string; runtime: string; model: string; sessionId: string | null; reason: string | null } | null;
  privateNote: string;
}

export interface RoundTrips {
  switches: {
    total: number;
    directed: { from: string; to: string; count: number }[];
    pairs: { a: string; b: string; count: number }[];
    sequence: { auditId: number; at: string; role: string; node: string }[];
    truncated: boolean;
    auxiliaryCalls: number;
  };
  rework: { total: number; byNode: Record<string, number>; automaticHandoffs: number; automaticHandoffLimit: number; reworkOrders: number };
  consult: { used: number; answers: number; limit: number | null };
  dispatch: { count: number; estimated: boolean };
}
