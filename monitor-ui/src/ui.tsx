import type { ReactNode } from 'react';
import type { Json } from './types';

const STATE_LABEL: Record<string, string> = {
  QUEUED: '排隊中',
  WAITING_QUOTA: '等額度',
  RESUME_QUEUED: '續跑排隊',
  TRIAGE_QUEUED: '分流排隊',
  AWAIT_PR_APPROVAL: '等 PR 核准',
  AWAIT_HUMAN: '等人處理',
  PM_TRIAGE_RUNNING: '分流中',
  DIRECT_RUNNING: '對話中',
  STAGE_RUNNING: '執行中',
  PUBLISH_RUNNING: '發布中',
  COMPLETED: '已完成',
  PR_CREATED: '已開 PR',
  ABORTED: '已中止',
  FAILED: '失敗',
};

function stateTone(state: string) {
  if (state.endsWith('_RUNNING')) return 'running';
  if (state.startsWith('AWAIT') || state.includes('QUEUED') || state === 'WAITING_QUOTA' || state === 'QUEUED') return 'waiting';
  if (state === 'FAILED') return 'bad';
  if (state === 'ABORTED') return 'muted';
  return 'good';
}

export function StateBadge({ state }: { state: string }) {
  return (
    <span className={`badge ${stateTone(state)}`} title={state}>
      {STATE_LABEL[state] ?? state}
    </span>
  );
}

export function Stat({ label, value, hint, tone }: { label: string; value: ReactNode; hint?: ReactNode; tone?: string }) {
  return (
    <div className={`stat ${tone ?? ''}`}>
      <div className="stat-label">{label}</div>
      <div className="stat-value">{value}</div>
      {hint && <div className="stat-hint">{hint}</div>}
    </div>
  );
}

export function JsonBlock({ value, open = false, summary }: { value: Json | undefined; open?: boolean; summary?: string }) {
  if (value === undefined || value === null) return <span className="muted">（無）</span>;
  const text = typeof value === 'string' ? value : JSON.stringify(value, null, 2);
  return (
    <details open={open} className="json">
      <summary>{summary ?? (typeof value === 'string' ? `${value.length} 字` : Array.isArray(value) ? `${value.length} 筆` : '展開')}</summary>
      <pre>{text}</pre>
    </details>
  );
}

export type Suggestion = {
  id: string; source: string; type: string; priority: string;
  description: string; recommendation: string; check_when: string[]; affected_roles: string[];
};

export function Suggestions({items}: {items?: Suggestion[]}) {
  return <>{items?.map(item => <div className="question" key={item.id}>
    <strong>{item.id} · {item.source} · {item.type} · {item.priority}</strong>
    <div>{item.description}
      <div>建議　{item.recommendation}</div>
      <small>{[item.check_when.join('、'), item.affected_roles.join('、')].filter(Boolean).join(' · ')}</small>
    </div>
  </div>)}</>;
}

export function Empty({ children }: { children: ReactNode }) {
  return <p className="muted">{children}</p>;
}
