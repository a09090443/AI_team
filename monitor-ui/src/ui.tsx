import type { ReactNode } from 'react';
import type { Json } from './types';
import { STATE_LABEL } from './readable';
import { ReadableBlock } from './ReadableView';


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
  return (
    <details open={open} className="json">
      <summary>{summary ?? (typeof value === 'string' ? `${value.length} 字` : Array.isArray(value) ? `${value.length} 筆` : '展開')}</summary>
      {typeof value === 'string' ? <pre>{value}</pre> : <ReadableBlock value={value} />}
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
