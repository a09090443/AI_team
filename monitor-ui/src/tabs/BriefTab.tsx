import { useApi } from '../api';
import type { Brief, Json } from '../types';
import { Empty, JsonBlock } from '../ui';
import { LongText } from '../ReadableView';
import { actorLabel } from '../readable';

type Obj = { [key: string]: Json };
const isObj = (v: Json | undefined): v is Obj => !!v && typeof v === 'object' && !Array.isArray(v);
const str = (v: Json | undefined) => (v == null ? '' : typeof v === 'string' ? v : JSON.stringify(v));
const list = (v: Json | undefined) => (Array.isArray(v) ? v.map(str) : []);

/** 原始需求 → 已核准的工作計畫 → 各節點工作單。 */
export function BriefTab({ taskId, refresh }: { taskId: string; refresh: number }) {
  const { data, error } = useApi<Brief>(`/tasks/${taskId}/brief`, refresh);
  if (error) return <p className="error">讀取失敗：{error}</p>;
  if (!data) return <p className="muted">載入中…</p>;
  const plan = isObj(data.workPlan) ? data.workPlan : null;
  const items = plan && Array.isArray(plan.items) ? plan.items.filter(isObj) : [];
  const orders = isObj(data.workOrders) ? Object.entries(data.workOrders).filter(([, v]) => isObj(v)) as [string, Obj][] : [];
  const history = Array.isArray(data.assignmentHistory) ? data.assignmentHistory.filter(isObj) : [];

  return (
    <div className="brief">
      <section className="card">
        <h2>原始需求</h2>
        <pre className="text">{data.request}</pre>
        <p className="small muted">
          提出者 <span title={data.requester}>{actorLabel(data.requester)}</span>
          {typeof data.supplements === 'number' && data.supplements > 0 && ` · 真人補充 ${data.supplements} 次（內容見記憶分層的交接紀錄）`}
          {data.baselineRevision ? ` · 需求基準 ${str(data.baselineRevision).slice(0, 12)}` : ''}
        </p>
        {data.issueContext ? <p className="small">{str(data.issueContext)}</p> : null}
      </section>

      <section className="card">
        <h2>工作計畫</h2>
        {!plan && <Empty>此任務沒有動態工作計畫（使用配置的固定流程）。</Empty>}
        {plan && (
          <>
            <p><strong>最終目標：</strong>{str(plan.final_goal)}</p>
            <table className="grid">
              <thead><tr><th>工作項</th><th>角色</th><th>目標</th><th>依賴</th><th>驗收</th></tr></thead>
              <tbody>
                {items.map((item) => (
                  <tr key={str(item.id)}>
                    <td className="mono">{str(item.id)}</td>
                    <td className="mono">{str(item.role)}</td>
                    <td>{str(item.objective)}</td>
                    <td className="mono small">{list(item.depends_on).join(', ')}</td>
                    <td className="mono small">{list(item.acceptance_ids).join(', ')}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </>
        )}
      </section>

      <section className="card">
        <h2>工作單（每節點最新一張）</h2>
        {orders.length === 0 && <Empty>沒有工作單（未啟用集中派工，或尚未核發）。</Empty>}
        <div className="orders">
          {orders.map(([node, o]) => (
            <article key={node} className="order">
              <header>
                <span className="mono strong">{node}</span>
                <span className="mono small">角色 {str(o.role)}</span>
                <span className="small muted">核發 {str(o.issuer)}</span>
                {str(o.rework) && str(o.rework) !== '首次執行' && <span className="tag warn">返工：{str(o.rework)}</span>}
              </header>
              <p>{str(o.objective)}</p>
              {list(o.deliverables).length > 0 && (<><h4>交付物</h4><ul>{list(o.deliverables).map((d, i) => <li key={i}>{d}</li>)}</ul></>)}
              {list(o.completionCriteria).length > 0 && (<><h4>完成判準</h4><ul>{list(o.completionCriteria).map((d, i) => <li key={i}>{d}</li>)}</ul></>)}
              {list(o.acceptanceIds).length > 0 && <p className="small mono">驗收 {list(o.acceptanceIds).join(', ')}</p>}
              <p className="small muted">原因：{str(o.reason)} · HEAD {str(o.head).slice(0, 10) || '—'}</p>
            </article>
          ))}
        </div>
      </section>

      <section className="card">
        <h2>派工紀錄</h2>
        {history.length === 0 && <Empty>沒有派工紀錄。</Empty>}
        <ol className="assignments">
          {history.map((a, i) => (
            <li key={i}>
              <div><span className="mono">{str(a.source)}</span> → <span className="mono strong">{str(a.node)}</span> <span className="tag">{str(a.role)}</span></div>
              <div><span className="muted">派工原因　</span><LongText text={str(a.reason)} limit={160} /></div>
              {a.instruction ? <div className="small"><span className="muted">工作指示　</span><LongText text={str(a.instruction)} limit={120} /></div> : null}
            </li>
          ))}
        </ol>
        <JsonBlock value={data.assignments} summary="目前有效派工" />
      </section>
    </div>
  );
}
