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

const PAGE = 100;

export function TaskList() {
  const [state, setState] = useState('');
  const [history, setHistory] = useState<string[]>([]);
  const [search, setSearch] = useState('');
  const [refresh, setRefresh] = useState(0);
  const query = new URLSearchParams({ limit: String(PAGE + 1) });
  if (history.length) query.set('before', history[history.length - 1]);
  if (state) query.set('state', state);
  const { data, error, loading } = useApi<TaskRow[]>(`/tasks?${query}`, refresh);
  useStream((e) => e.type === 'audit' || e.type === 'flow', () => setRefresh((n) => n + 1));

  const page = data?.slice(0, PAGE) ?? [];
  const term = search.trim().toLowerCase();
  const visible = page.filter(t => !term || [`#${t.id}`, t.request, t.activeNode, t.node]
    .some(value => value?.toLowerCase().includes(term)));
  return (
    <section>
      <div className="toolbar">
        <h1>任務</h1>
        <div className="filters">
          {FILTERS.map((f) => (
            <button key={f.value} aria-pressed={state === f.value} className={state === f.value ? 'chip active' : 'chip'}
              onClick={() => { setState(f.value); setHistory([]); }}>
              {f.label}
            </button>
          ))}
        </div>
      </div>
      <div className="toolbar">
        <input className="search" type="search" aria-label="搜尋本頁任務" placeholder="搜尋本頁編號、需求摘要或節點"
          value={search} onChange={e => setSearch(e.target.value)} />
        <span className="muted" role="status">第 {history.length + 1} 頁 · {visible.length} / {page.length} 筆</span>
        <button className="chip" disabled={!history.length} onClick={() => setHistory(history.slice(0, -1))}>上一頁</button>
        <button className="chip" disabled={!data || data.length <= PAGE}
          onClick={() => setHistory([...history, page[PAGE - 1].id])}>下一頁</button>
        <button className="chip" disabled={loading} onClick={() => setRefresh(n => n + 1)}>重新整理</button>
      </div>
      {error && <p className="error">讀取失敗：{error}</p>}
      {loading && !data && <p className="muted">載入中…</p>}
      {data && !visible.length && <p className="muted">本頁沒有符合的任務。{term &&
        <button className="chip" onClick={() => setSearch('')}>清除搜尋</button>}</p>}
      {visible.length > 0 && (
        <div className="table-scroll">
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
            {visible.map((t) => (
              <tr key={t.id} onClick={() => (window.location.hash = `#/task/${t.id}`)}>
                <td className="mono"><a href={`#/task/${t.id}`} onClick={e => e.stopPropagation()}>#{t.id}</a></td>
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
        </div>
      )}
    </section>
  );
}
