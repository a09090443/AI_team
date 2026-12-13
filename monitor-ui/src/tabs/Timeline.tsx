import { useEffect, useRef, useState } from 'react';
import { formatTime, getJson } from '../api';
import type { AuditRow } from '../types';

const ACTION_LABEL: Record<string, string> = {
  RECEIVED: '收到需求',
  STATE_CHANGE: '狀態',
  RUNTIME_CALL: '呼叫 agent',
  DISPATCH: '總控派工',
  BUTTON: '按鈕',
  ERROR: '錯誤',
  REJECTED: '退回',
  RECOVERY: '恢復',
  TOOL_DENIED: '工具被拒',
  OWNER_CLOSE: '負責人結案',
};

const MAX_ROWS = 5000;

/** 以 audit id 為游標：首次讀到底，之後每次事件只追加新的。 */
export function Timeline({ taskId, refresh }: { taskId: string; refresh: number }) {
  const [rows, setRows] = useState<AuditRow[]>([]);
  const [error, setError] = useState<string | null>(null);
  const [hidden, setHidden] = useState<Set<string>>(new Set());
  const cursor = useRef(0);
  const task = useRef(taskId);

  useEffect(() => {
    if (task.current !== taskId) {
      task.current = taskId;
      cursor.current = 0;
      setRows([]);
    }
    let cancelled = false;
    (async () => {
      try {
        const added: AuditRow[] = [];
        for (;;) {
          const page = await getJson<AuditRow[]>(`/tasks/${taskId}/timeline?after=${cursor.current}&limit=500`);
          if (cancelled) return;
          added.push(...page);
          if (page.length) cursor.current = page[page.length - 1].id;
          if (page.length < 500 || added.length >= MAX_ROWS) break;
        }
        if (added.length) setRows((old) => [...old, ...added].slice(-MAX_ROWS));
        setError(null);
      } catch (e) {
        if (!cancelled) setError((e as Error).message);
      }
    })();
    return () => {
      cancelled = true;
    };
  }, [taskId, refresh]);

  const actions = [...new Set(rows.map((r) => r.action))];
  const visible = rows.filter((r) => !hidden.has(r.action));

  return (
    <div>
      {error && <p className="error">讀取失敗：{error}</p>}
      <div className="filters">
        {actions.map((a) => (
          <button
            key={a}
            className={hidden.has(a) ? 'chip' : 'chip active'}
            onClick={() =>
              setHidden((old) => {
                const next = new Set(old);
                if (next.has(a)) next.delete(a);
                else next.add(a);
                return next;
              })
            }
          >
            {ACTION_LABEL[a] ?? a}（{rows.filter((r) => r.action === a).length}）
          </button>
        ))}
      </div>
      {visible.length === 0 && <p className="muted">尚無稽核事件。</p>}
      <ol className="timeline">
        {[...visible].reverse().map((r) => (
          <li key={r.id} className={`event ${r.action.toLowerCase()}`}>
            <div className="event-head">
              <span className="time">{formatTime(r.at)}</span>
              <span className="action">{ACTION_LABEL[r.action] ?? r.action}</span>
              <span className="actor mono">{r.actor}</span>
              {r.costUsd != null && <span className="muted">US${r.costUsd.toFixed(4)}</span>}
              <span className="muted small">#{r.id}</span>
            </div>
            {r.detail && <div className="event-detail">{r.detail}</div>}
          </li>
        ))}
      </ol>
    </div>
  );
}
