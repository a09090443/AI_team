import { formatTime, useApi } from '../api';
import type { RoundTrips } from '../types';
import { Empty, Stat } from '../ui';

/** 三種來回指標，定義見 docs-site/docs/monitor-dashboard.md。 */
export function RoundTripsTab({ taskId, refresh }: { taskId: string; refresh: number }) {
  const { data, error } = useApi<RoundTrips>(`/tasks/${taskId}/roundtrips`, refresh);
  if (error) return <p className="error">讀取失敗：{error}</p>;
  if (!data) return <p className="muted">載入中…</p>;
  const { switches, rework, consult, dispatch } = data;
  const roles = [...new Set(switches.directed.flatMap((e) => [e.from, e.to]))].sort();
  const count = (from: string, to: string) => switches.directed.find((e) => e.from === from && e.to === to)?.count ?? 0;
  const handoffTone = rework.automaticHandoffs >= rework.automaticHandoffLimit ? 'bad' : rework.automaticHandoffs >= rework.automaticHandoffLimit - 1 ? 'warn' : '';
  const maxRework = Math.max(1, ...Object.values(rework.byNode));

  return (
    <div className="roundtrips">
      <div className="stats">
        <Stat label="角色切換" value={switches.total} hint={`${switches.sequence.length} 次一般執行；另有 ${switches.auxiliaryCalls} 次輔助呼叫不計`} />
        <Stat label="返工" value={rework.total} hint={`節點重跑合計；返工工作單 ${rework.reworkOrders} 張`} />
        <Stat label="自動受阻交接" value={`${rework.automaticHandoffs}／${rework.automaticHandoffLimit}`} hint="達上限後停下等人" tone={handoffTone} />
        <Stat label="諮詢" value={consult.limit != null ? `${consult.used}／${consult.limit}` : consult.used} hint={`已答覆 ${consult.answers} 題`} />
        <Stat label="總控派工" value={dispatch.count} hint={dispatch.estimated ? '推估：舊任務沒有 DISPATCH 稽核，以派工紀錄筆數代替' : '依 DISPATCH 稽核'} tone={dispatch.estimated ? 'warn' : ''} />
      </div>

      <section className="card">
        <h2>角色交接矩陣 <span className="small muted">列＝交出、欄＝接手</span></h2>
        {roles.length === 0 && <Empty>尚無角色間交接。</Empty>}
        {roles.length > 0 && (
          <table className="matrix">
            <thead>
              <tr><th />{roles.map((r) => <th key={r} className="mono">{r}</th>)}</tr>
            </thead>
            <tbody>
              {roles.map((from) => (
                <tr key={from}>
                  <th className="mono">{from}</th>
                  {roles.map((to) => {
                    const n = count(from, to);
                    return <td key={to} className={n ? 'hot' : 'muted'} style={n ? { opacity: 0.45 + Math.min(0.55, n / 10) } : undefined}>{from === to ? '—' : n || ''}</td>;
                  })}
                </tr>
              ))}
            </tbody>
          </table>
        )}
        {switches.pairs.length > 0 && (
          <p className="small">
            來回最多：{switches.pairs.slice(0, 5).map((p) => `${p.a} ⇄ ${p.b} ${p.count} 次`).join('、')}
          </p>
        )}
      </section>

      <section className="card">
        <h2>各節點返工</h2>
        {Object.keys(rework.byNode).length === 0 && <Empty>沒有節點被重跑。</Empty>}
        <ul className="bars">
          {Object.entries(rework.byNode).sort((a, b) => b[1] - a[1]).map(([node, n]) => (
            <li key={node}>
              <span className="mono">{node}</span>
              <div className="bar"><div style={{ width: `${(n / maxRework) * 100}%` }} /></div>
              <span>{n}</span>
            </li>
          ))}
        </ul>
      </section>

      <section className="card">
        <h2>執行序列{switches.truncated && <span className="small muted">（只顯示最近 500 次）</span>}</h2>
        {switches.sequence.length === 0 && <Empty>尚無一般執行。</Empty>}
        <ol className="sequence">
          {switches.sequence.map((c, i) => {
            const changed = i > 0 && switches.sequence[i - 1].role !== c.role;
            return (
              <li key={c.auditId} className={changed ? 'switch' : ''} title={formatTime(c.at)}>
                <span className="mono">{c.role}</span>
                <span className="small muted">{c.node}</span>
              </li>
            );
          })}
        </ol>
      </section>
    </div>
  );
}
