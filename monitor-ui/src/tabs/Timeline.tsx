import { useEffect, useRef, useState } from 'react';
import { formatTime, getJson } from '../api';
import type { AuditRow } from '../types';

export const ACTION_LABEL: Record<string, string> = {
  SUPPORT_START: '協作開始',
  SUPPORT_END: '協作結束',
  STAGE_START: '階段呼叫開始',
  STAGE_END: '階段呼叫結束',
  REPORT: '階段回報',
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

// 僅分類系統稽核的固定前綴。其他事件保留原文，不從角色的自然語言推斷成效。
const decisions = { ALIGNED: '未提出異議', DRIFTING: '要求修正', NEEDS_EVIDENCE: '要求補查' };
function decision(row: AuditRow) {
  if (row.action !== 'RECOVERY' || row.actor !== 'system') return;
  const match = /^決策監督 \S+ \S+ (ALIGNED|DRIFTING|NEEDS_EVIDENCE)(?:\s|$)/.exec(row.detail ?? '');
  return match?.[1] as keyof typeof decisions | undefined;
}

const MAX_ROWS = 5000;

/** 每頁成功後才推進游標，單輪最多讀 MAX_ROWS 筆。 */
export function Timeline({ taskId, refresh }: { taskId: string; refresh: number }) {
  const [rows, setRows] = useState<AuditRow[]>([]);
  const [error, setError] = useState<string | null>(null);
  const [hidden, setHidden] = useState<Set<string>>(new Set());
  const cursor = useRef(0);
  const [search, setSearch] = useState('');
  const [onlyDecisions, setOnlyDecisions] = useState(false);
  const [retry, setRetry] = useState(0);
  const [loading, setLoading] = useState(true);
  const [more, setMore] = useState(false);

  useEffect(() => {
    setLoading(true);
    let cancelled = false;
    (async () => {
      try {
        for (let count = 0; count < MAX_ROWS; count += 500) {
          const page = await getJson<AuditRow[]>(`/tasks/${taskId}/timeline?after=${cursor.current}&limit=500`);
          if (cancelled) return;
          if (page.length) {
            setRows(old => [...old, ...page].slice(-MAX_ROWS - 1));
            cursor.current = page[page.length - 1].id;
          }
          setMore(page.length === 500);
          if (page.length < 500) break;
        }
        setError(null);
      } catch (e) {
        if (!cancelled) setError((e as Error).message);
      } finally {
        if (!cancelled) setLoading(false);
      }
    })();
    return () => {
      cancelled = true;
    };
  }, [taskId, refresh, retry]);

  const windowRows = rows.slice(-MAX_ROWS);
  const outcomes = windowRows.map(decision).filter(Boolean);
  const counts = new Map<string, number>();
  const term = search.trim().toLowerCase();
  const visible = windowRows.filter(r => {
    counts.set(r.action, (counts.get(r.action) ?? 0) + 1);
    return (!onlyDecisions || decision(r)) && !hidden.has(r.action) && (!term || [r.actor, r.detail, r.action, ACTION_LABEL[r.action], `#${r.id}`]
      .some(value => value?.toLowerCase().includes(term)));
  });

  return (
    <div>
      {error && <p className="error">讀取失敗：{error}</p>}
      {!!(outcomes.length || onlyDecisions) && (
        <div className="filters">
          <button className={onlyDecisions ? 'chip active' : 'chip'} aria-pressed={onlyDecisions}
            onClick={() => setOnlyDecisions(v => !v)}>只看決策監督（{outcomes.length}）</button>
          {Object.entries(decisions).map(([key, label]) => (
            <span key={key} className="tag">{label} {outcomes.filter(d => d === key).length}</span>
          ))}
          <span className="muted small">已載入的裁定，實際成效請對照後續收據</span>
        </div>
      )}
      <div className="toolbar">
        <input type="search" className="search" aria-label="搜尋事件" placeholder="搜尋角色、事件、編號或內容"
          value={search} onChange={e => setSearch(e.target.value)} />
        <span role="status" className="muted">{visible.length} / {windowRows.length} 筆{loading && ' · 載入中…'}</span>
        <button className="chip" disabled={!search && !hidden.size && !onlyDecisions}
          onClick={() => { setSearch(''); setHidden(new Set()); setOnlyDecisions(false); }}>清除篩選</button>
        <button className="chip" disabled={loading} onClick={() => setRetry(n => n + 1)}>
          {error ? '重試' : more ? '繼續讀取較新事件' : '重新整理'}
        </button>
      </div>
      {rows.length > MAX_ROWS && <p className="muted">僅顯示已讀取事件中的最後 {MAX_ROWS} 筆。</p>}
      <div className="filters">
        {[...counts].map(([a, count]) => (
          <button
            key={a}
            aria-pressed={!hidden.has(a)}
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
            {ACTION_LABEL[a] ?? a}（{count}）
          </button>
        ))}
      </div>
      {!loading && !error && !visible.length && <p className="muted">{rows.length ? '沒有符合篩選條件的事件。' : '尚無稽核事件。'}</p>}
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
