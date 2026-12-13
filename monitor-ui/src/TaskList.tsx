import { useEffect, useState } from 'react';
import { formatTime, useApi, useStream } from './api';
import type { TaskRow } from './types';
import { Stat, StateBadge } from './ui';

const FILTERS = [
  { value: '', label: '全部' },
  { value: 'STAGE_RUNNING', label: '階段執行中' },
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

type Engine = { runtime: string; model: string | null };
type Roster = {
  project: string | null;
  roles: (Engine & { id: string; name: string })[];
  active: (Engine & { taskId: string; role: string; stage: string; startedAt: string })[];
};

function Agents({ refresh }: { refresh: number }) {
  const [tick, setTick] = useState(0);
  const { data, error } = useApi<Roster>('/agents', tick + refresh);
  useEffect(() => {
    const update = () => { if (!document.hidden) setTick(n => n + 1); };
    const timer = window.setInterval(update, 5000);
    document.addEventListener('visibilitychange', update);
    return () => {
      window.clearInterval(timer);
      document.removeEventListener('visibilitychange', update);
    };
  }, []);
  if (error) return <p className="error">Agent 狀態讀取失敗：{error}</p>;
  if (!data) return <p className="muted">載入 Agent 狀態中…</p>;
  const running = new Set(data.active.map(a => a.role));
  return <section className="card">
    <div className="toolbar">
      <strong>{data.project ?? '未啟用配置式團隊'} · Agent</strong>
      <span className={running.size ? 'badge running' : 'badge muted'}>執行中 {running.size}</span>
      <span className="small muted">共配置 {data.roles.length} 個角色 · 每 5 秒更新</span>
    </div>
    {data.active.length > 0 && <div className="table-scroll"><table>
      <thead><tr><th>執行中角色</th><th>任務與階段</th><th>CLI</th><th>本次指定模型</th><th>開始時間（台北）</th></tr></thead>
      <tbody>{data.active.map((a,i) => <tr key={i}>
        <td>{a.role}</td><td><a href={`#/task/${a.taskId}`}>#{a.taskId}</a> · {a.stage}</td>
        <td>{a.runtime}</td><td>{a.model?.trim() || 'CLI 預設'}</td><td>{formatTime(a.startedAt)}</td>
      </tr>)}</tbody>
    </table></div>}
    <div className="agent-grid">{data.roles.map(r => <article key={r.id}>
      <span className={running.has(r.id) ? 'badge running' : 'badge muted'}>{running.has(r.id) ? '執行中' : '閒置'}</span>
      <strong>{r.name}</strong> <small className="muted">{r.id}</small>
      <div className="mono small">CLI {r.runtime} · 模型 {r.model?.trim() || 'CLI 預設'}</div>
    </article>)}</div>
    <div className="small muted">角色卡顯示現行配置。執行中以配置式團隊的 runtime 呼叫為準，舊任務可能使用不同模型。</div>
  </section>;
}

export function TaskList() {
  const [state, setState] = useState('');
  const [history, setHistory] = useState<string[]>([]);
  const [search, setSearch] = useState('');
  const [blocked, setBlocked] = useState(false);
  const [refresh, setRefresh] = useState(0);
  const query = new URLSearchParams({ limit: String(PAGE + 1) });
  if (history.length) query.set('before', history[history.length - 1]);
  if (state) query.set('state', state);
  const { data, error, loading } = useApi<TaskRow[]>(`/tasks?${query}`, refresh);
  const overview = useApi<{state: string; count: number}[]>('/overview', refresh);
  useStream((e) => e.type === 'audit' || e.type === 'flow', () => setRefresh((n) => n + 1));

  const page = data?.slice(0, PAGE) ?? [];
  const term = search.trim().toLowerCase();
  const visible = page.filter(t => (!blocked || t.blocked) && (!term || [`#${t.id}`, t.request, t.activeNode, t.node]
    .some(value => value?.toLowerCase().includes(term))));
  const states = overview.data ?? [];
  const total = states.reduce((sum, s) => sum + s.count, 0);
  const count = (key: string) => key ? states.find(s => s.state === key)?.count ?? 0 : total;
  const filters = [...FILTERS, ...states.filter(s => !FILTERS.some(f => f.value === s.state))
    .map(s => ({value: s.state, label: s.state}))];
  return (
    <section>
      <div className="toolbar"><h1>監控總覽</h1><span className="muted">本實例全部任務 · 不受下方篩選影響</span></div>
      {overview.error && <p className="error">統計讀取失敗：{overview.error}</p>}
      {overview.data && <div className="stats overview">
        <Stat label="任務總數" value={total} />
        <Stat label="執行中" value={states.reduce((n,s) => n + (s.state.endsWith('_RUNNING') ? s.count : 0), 0)} />
        <Stat label="等人處理" value={count('AWAIT_HUMAN')} tone="warn" />
        <Stat label="等 PR 核准" value={count('AWAIT_PR_APPROVAL')} tone="warn" />
        <Stat label="失敗" value={count('FAILED')} tone="bad" />
        <Stat label="已完成" value={count('COMPLETED')} />
      </div>}
      <Agents refresh={refresh} />
      <div className="toolbar">
        <h2>任務列表</h2>
        <div className="filters">
          {filters.map((f) => (
            <button key={f.value} aria-pressed={state === f.value} className={state === f.value ? 'chip active' : 'chip'}
              onClick={() => { setState(f.value); setHistory([]); }}>
              {f.label}{overview.data && ` · ${count(f.value)}`}
            </button>
          ))}
        </div>
      </div>
      <div className="toolbar">
        <input className="search" type="search" aria-label="搜尋本頁任務" placeholder="搜尋本頁編號、需求摘要或節點"
          value={search} onChange={e => setSearch(e.target.value)} />
        <span className="muted" role="status">第 {history.length + 1} 頁 · {visible.length} / {page.length} 筆</span>
        <button className={blocked ? 'chip active' : 'chip'} aria-pressed={blocked}
          onClick={() => setBlocked(!blocked)}>本頁有受阻紀錄 · {page.filter(t => t.blocked).length}</button>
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
                <td><StateBadge state={t.state} />
                  {(t.blocked || t.state === 'FAILED') && <a className="tag warn" href={`#/task/${t.id}/recovery`}
                    onClick={e => e.stopPropagation()}>{t.blocked ? '受阻紀錄' : '排錯'}</a>}
                </td>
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
