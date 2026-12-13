import { formatTime, useApi } from '../api';
import type { Memory } from '../types';
import { Empty, JsonBlock } from '../ui';

/** 共同記憶（flow_run 快照，唯一交接面）與角色私有記憶（各 CLI session，只列中繼資料）。 */
export function MemoryTab({ taskId, refresh }: { taskId: string; refresh: number }) {
  const { data, error } = useApi<Memory>(`/tasks/${taskId}/memory`, refresh);
  if (error) return <p className="error">讀取失敗：{error}</p>;
  if (!data) return <p className="muted">載入中…</p>;

  return (
    <div className="memory">
      <section className="card">
        <h2>共同記憶 <span className="small muted">跨 CLI／角色／session 保存，由協調器組裝進下一輪提示</span></h2>
        {data.shared.length === 0 && <Empty>legacy 任務沒有流程快照。</Empty>}
        <div className="memory-grid">
          {data.shared.map((s) => (
            <article key={s.key} className="memory-card">
              <header>
                <strong>{s.label}</strong>
                <span className="mono small muted">{s.key}</span>
              </header>
              <p className="small muted">{s.description}</p>
              <p className="small">
                {s.entries} 筆 · {s.chars.toLocaleString()} 字元
                {s.limit != null && `／上限 ${s.limit.toLocaleString()}`}
              </p>
              {s.limit != null && (
                <div className="bar" title={`${Math.round((s.chars / s.limit) * 100)}%`}>
                  <div style={{ width: `${Math.min(100, (s.chars / s.limit) * 100)}%` }} className={s.chars / s.limit > 0.9 ? 'bad' : ''} />
                </div>
              )}
              {s.entries > 0 && <JsonBlock value={s.content} summary="查看內容" />}
            </article>
          ))}
        </div>
      </section>

      <section className="card">
        <h2>角色私有記憶</h2>
        <p className="note">{data.privateNote}</p>
        {data.checkpoint && (
          <p className="small">
            中斷現場：角色 <span className="mono">{data.checkpoint.role}</span>，{data.checkpoint.runtime} {data.checkpoint.model}，session{' '}
            <span className="mono">{data.checkpoint.sessionId ?? '—'}</span>
            {data.checkpoint.reason && `，原因：${data.checkpoint.reason}`}
          </p>
        )}
        {data.sessions.length === 0 && <Empty>沒有已保存的階段產出。</Empty>}
        {data.sessions.length > 0 && (
          <table className="grid">
            <thead><tr><th>完成時間</th><th>節點</th><th>角色</th><th>Runtime／模型</th><th>Session</th></tr></thead>
            <tbody>
              {data.sessions.map((s, i) => (
                <tr key={i}>
                  <td className="small">{formatTime(s.completedAt)}</td>
                  <td className="mono">{s.node}</td>
                  <td className="mono">{s.role ?? '—'}</td>
                  <td className="mono small">{s.runtime ?? '—'} {s.model ?? ''}</td>
                  <td className="mono small">{s.sessionId ?? '—'}</td>
                </tr>
              ))}
            </tbody>
          </table>
        )}
      </section>
    </div>
  );
}
