import { useState } from 'react';
import { formatTime, useApi, useStream } from './api';
import type { TaskRow } from './types';
import { StateBadge } from './ui';

const FILTERS = [
  { value: '', label: '全部' },
  { value: 'STAGE_RUNNING', label: '執行中' },
  { value: 'AWAIT_HUMAN', label: '等人處理' },
  { value: 'AWAIT_PR_APPROVAL', label: '等 PR 核准' },
  { value: 'WAITING_QUOTA', label: '等額度' },
  { value: 'QUEUED', label: '排隊中' },
  { value: 'PR_CREATED', label: '已開 PR' },
  { value: 'COMPLETED', label: '已完成' },
  { value: 'FAILED', label: '失敗' },
  { value: 'ABORTED', label: '已中止' },
];

export function TaskList() {
  const [state, setState] = useState('');
  const [refresh, setRefresh] = useState(0);
  const query = new URLSearchParams({ limit: '100' });
  if (state) query.set('state', state);
  const { data, error, loading } = useApi<TaskRow[]>(`/tasks?${query}`, refresh);
  useStream((e) => e.type === 'audit' || e.type === 'flow', () => setRefresh((n) => n + 1));

  return (
    <section>
      <div className="toolbar">
        <h1>任務</h1>
        <div className="filters">
          {FILTERS.map((f) => (
            <button key={f.value} className={state === f.value ? 'chip active' : 'chip'} onClick={() => setState(f.value)}>
              {f.label}
            </button>
          ))}
        </div>
      </div>
      {error && <p className="error">讀取失敗：{error}</p>}
      {loading && !data && <p className="muted">載入中…</p>}
      {data && data.length === 0 && <p className="muted">沒有符合的任務。</p>}
      {data && data.length > 0 && (
        <table className="tasks">
          <thead>
            <tr>
              <th>編號</th>
              <th>狀態</th>
              <th>目前節點</th>
              <th>需求</th>
              <th>承接</th>
              <th>更新時間（台北）</th>
            </tr>
          </thead>
          <tbody>
            {data.map((t) => (
              <tr key={t.id} onClick={() => (window.location.hash = `#/task/${t.id}`)}>
                <td className="mono">#{t.id}</td>
                <td><StateBadge state={t.state} /></td>
                <td className="mono">
                  {t.activeNode ? <span className="running">▶ {t.activeNode}</span> : t.node ?? <span className="muted">legacy</span>}
                  {t.dialogue && <span className="tag">對話</span>}
                </td>
                <td className="request">{t.request}</td>
                <td className="mono small">
                  {t.continuationOf && <div>← #{t.continuationOf}</div>}
                  {t.successor && <div>→ #{t.successor}</div>}
                </td>
                <td className="small">{formatTime(t.updatedAt)}</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </section>
  );
}
