import { useState } from 'react';
import { formatTime, useApi } from '../api';
import type { AuditRow, Json } from '../types';
import { Suggestions, type Suggestion, Empty, JsonBlock, Stat } from '../ui';

type Props = { taskId: string; refresh: number };
type Issue = { description: string; scope: string; source_node?: string; requirement_ids?: string[]; evidence?: Json; reason?: string };
type Order = { role: string; objective: string; rework: string; acceptanceIds?: string[]; deliverables?: string[] };
type Shared = {
  issueInventory?: Record<string, Issue>;
  workOrders?: Record<string, Order>;
  heads?: Record<string, string>;
};
type Review = {
  draft: string; at: string; model: string; reviewer: string; result: string; reason: string; elapsedMs: number;
  adjudication?: { suggestions?: Suggestion[] };
  answers: Record<string,string>; verdicts: Record<string,string>; evidence: Record<string,string>;
};
type DispatchIncident = {
  source: string; target: string; producer: string; kind: string; field: string; actual: string;
  eligible: string[]; state: string; note: string; action?: string; owner?: string;
  evidence?: string; verify?: string; selected?: string;
};
const repairStates: Record<string,string> = {
  DETECTED:'已發現', DIAGNOSED:'已判定', ASSIGNED:'已指派，待收據', RETURNED:'已回覆',
  VERIFYING:'重驗中', VERIFIED:'派工重驗通過', BLOCKED:'仍受阻',
};
type RecoveryData = Shared & {
  supervisionBudget?: {limit?:number;used?:number;remaining?:number};
  routeChecks?: Record<string,Record<string,{pending:string[];roles:string[];required:string[];reason:string}>>;
  proofPlans?: Record<string,{criterion:string;proof:{source:string;alternative:string;producer:string;verifier:string;required_at:string}}>;
  evidenceWork?: Record<string,{node:string;owner:string;inspector:string;gap:string;state:string;findings:string}>;
  evidenceReviews?: Record<string,{node:string;round:number;state:string;verdict:string;evidence:string;source:string;checks:Json}>;
  operationHistory?: Record<string,Json>;
  dispatchIncidents?: Record<string,DispatchIncident>;
  requirementReviews?: Review[];
  requirementSeal?: {baseline: string; draft: string};
  attempts: {id: number; node: string; at: string; report?: {summary?: string; status?: string; verdict?: string;
    findings?: Json[]; resolution?: Record<string, string>[]}}[];
  events: AuditRow[];
  lastBlockReason?: string;
  blockedFindings?: Record<string, Json>;
  issueEvidence?: Record<string, Json>;
  consultations?: Json[];
  automaticHandoffs?: number;
  executionRecovery?: boolean;
  consultUsed?: number;
  automaticHandoffHops?: number;
  assignmentHistory?: { source: string; node: string; role: string; reason: string; instruction: string }[];
  reports?: Record<string, {summary?: string; status?: string; verdict?: string; owner_waiver?: Json}>;
  visits?: Record<string, number>;
};
const labels: Record<string, string> = {
  ERROR: '錯誤', TOOL_DENIED: '工具被拒', REJECTED: '退回', DISPATCH: '派工', RECOVERY: '恢復', STATE_CHANGE: '狀態變更',
};

export function Recovery({ taskId, refresh }: Props) {
  const {data, error} = useApi<RecoveryData>(`/tasks/${taskId}/recovery`, refresh);
  const [recoveryOnly, setRecoveryOnly] = useState(false);
  if (error) return <p className="error">排錯紀錄讀取失敗：{error}</p>;
  if (!data) return <Empty>載入排錯紀錄中…</Empty>;
  const budget=data.supervisionBudget;
  const plans=Object.entries(data.proofPlans??{});
  const reviews=Object.entries(data.evidenceReviews??{}).reverse();
  const routes=Object.entries(data.routeChecks??{}).reverse();
  const work=Object.entries(data.evidenceWork??{}).reverse();
  const incidents = Object.entries(data.dispatchIncidents ?? {}).reverse();
  const events = recoveryOnly ? data.events.filter(e => ['RECOVERY','REJECTED','DISPATCH'].includes(e.action)) : data.events;
  const blocks = Object.entries(data.blockedFindings ?? {});
  const issues = Object.entries(data.issueInventory ?? {});
  const orders = data.workOrders ?? {};
  const reports = data.reports ?? {};
  const nodes = new Set([...Object.keys(orders), ...Object.keys(reports), ...Object.keys(data.visits ?? {})]);
  return <div className="trace">
    {data.reports ? <div className="stats">
      <Stat label="保留的受阻發現" value={blocks.length} tone={blocks.length ? 'bad' : ''} />
      <Stat label="問題清單" value={issues.length} hint="含待決、排除及觀察項目" />
      <Stat label="自動交接" value={data.automaticHandoffs ?? '—'} hint={data.automaticHandoffHops != null ? `本事件已用 ${data.automaticHandoffHops} 步` : undefined} />
      {data.executionRecovery && <Stat label="已用諮詢題數" value={data.consultUsed ?? '—'} hint="含共用額度的需求回問" />}
      <Stat label="派工紀錄" value={data.assignmentHistory?.length ?? 0} />
    </div> : <Empty>沒有流程快照，僅列出可用的歷史紀錄。</Empty>}
    {(plans.length+reviews.length+routes.length+work.length>0 || budget?.limit!=null) && <section className="card questions evidence-cycle">
      <h2>驗收證據與派工</h2>
      {budget?.limit!=null && <p>監督額度　已用 <strong>{budget.used} / {budget.limit}</strong>　剩餘 {budget.remaining} 次
        <span className="muted">　全任務共用，保留與拒絕原因見下方恢復事件。</span></p>}
      {reviews.map(([key,r],i)=><details key={key} open={i===0}>
        <summary>{r.node} · 第 {r.round} 輪　模型 {r.verdict}　核對 {r.state}</summary>
        <p>{r.evidence}</p><small>來源識別　{r.source}</small><JsonBlock summary="逐項依據與反證" value={r.checks}/>
      </details>)}
      {work.map(([key,w])=><details key={key}>
        <summary>補證 · {w.node}　{w.owner} → {w.inspector}　{w.state}</summary>
        <p>{w.gap}</p><p>回覆僅供查證，尚須獨立核對。</p><JsonBlock value={w.findings} summary="補證回覆"/>
      </details>)}
      {routes.map(([key,options],i)=><details key={key} open={i===0}>
        <summary>派工前檢查 · {key}</summary>
        {Object.entries(options).map(([id,r])=><div className="question" key={id}>
          <strong>{id} · {r.roles.join('、')}</strong><div>相依　{r.required.join('、')||'無'}<small>{r.reason || '未發現待補驗前置，執行前仍須檢查授權。'}</small></div>
        </div>)}
      </details>)}
      {plans.map(([key,p])=><details key={key}>
        <summary>計畫 · {key}　{p.criterion}</summary>
        <p>{p.proof.producer} → {p.proof.verifier}　最遲於 {p.proof.required_at} 查核</p>
        <p>依據　{p.proof.source}</p><p>替代方式　{p.proof.alternative}</p>
      </details>)}
      {Object.entries(data.operationHistory??{}).map(([id,refs])=><JsonBlock key={id} value={refs} summary={id+' · 操作收據索引（須重驗版本）'}/>)}
    </section>}
    {incidents.length > 0 && <section className="card questions">
      <h2>派工異常 · {incidents.length} 筆</h2>
      <p className="muted">最新事件在上方。重驗只核對派工決策，實際接手與執行請查對應的派工紀錄。</p>
      {incidents.map(([id,item],index) => <details key={id} open={index===0}>
        <summary>{item.source} → {item.target}　<span className={item.state==='BLOCKED'?'warn':''}>{repairStates[item.state] ?? item.state}</span>　{id.slice(0,12)}</summary>
        <div className="question"><strong>原始問題 · {item.producer} / {item.field} · {item.kind}</strong>
          <div>{item.actual}<small>合格候選　{item.eligible?.join('、') || '無'}</small></div>
        </div>
        {item.action && <div className="question"><strong>監督決策 · {item.action}　{item.owner || '未指派'}</strong>
          <div>{item.evidence}<small>重驗方式　{item.verify}</small></div>
        </div>}
        <div className="question"><strong>處理結果{item.selected && ' · 回覆人選 '+item.selected}</strong><div>{item.note}</div></div>
      </details>)}
    </section>}
    {!!data.requirementReviews?.length && <section className="card questions">
      <h2>五問紀錄 · {data.requirementReviews.length} 筆</h2>
      <p className="muted">{data.requirementSeal ? '已採納基準 ' + data.requirementSeal.baseline.slice(0,12) : '尚無採納收據'} · 最近的審核列在上方</p>
      {data.requirementReviews.map((r,i,all) => <details key={r.at + i} open={i === all.length-1}>
        <summary>第 {i+1} 筆 · {r.result === 'ADVICE' ? '五問建議' : r.result} · {r.draft.slice(0,12)}　{formatTime(r.at)}</summary>
        <p className="muted">{r.reviewer} · {r.model} · {(r.elapsedMs/1000).toFixed(1)} 秒</p>
        {r.reason && <p>{r.reason}</p>}
        {r.result === 'ADVICE' ? <>
          <Suggestions items={r.adjudication?.suggestions} />
          <details>
            <summary>查看需求角色的五問回答</summary>
            {['需求範圍','現況與分級','執行路線','驗收證據','反證與重估'].map((title,n) => {
              const q = 'Q'+(n+1);
              return <div className="question" key={q}><strong>{q} {title}</strong>
                <div>{r.answers?.[q] || '未提供'}</div></div>;
            })}
          </details>
        </> : ['目標','範圍','執行方式','驗收證據','重估條件'].map((title,n) => {
          const q='Q'+(n+1), old=all[i-1]?.answers[q];
          return <div className="question" key={q}>
            <strong>{q} {title}　<span className={r.verdicts[q]==='PASS'?'':'warn'}>{r.verdicts[q] ?? '未審'}</span></strong>
            <div>{old && old!==r.answers[q] && <del>{old}</del>}
              <div>{r.answers[q] || '未提供'}</div>
              {r.evidence[q] && <small>審核依據　{r.evidence[q]}</small>}
            </div>
          </div>;
        })}
      </details>).reverse()}
    </section>}
    {data.lastBlockReason && <section className="card"><h2>最近一次受阻原因</h2>{data.lastBlockReason}</section>}
    {blocks.length > 0 && <section className="card"><h2>受阻發現</h2>
      {blocks.map(([node, finding]) => <JsonBlock key={node} value={finding} summary={node} />)}
    </section>}
    {issues.length > 0 && <section className="card">
      <h2>問題與處理證據</h2>
      <p className="muted">依問題 ID 對照，承接的歷史證據不能單獨證明本次驗收通過。</p>
      {issues.map(([id, issue]) => <article key={id}>
        <h3>{id} · {issue.scope} · {issue.source_node} {issue.description}</h3>
        {issue.reason && <p>{issue.reason}</p>}
        {issue.requirement_ids?.length ? <a href={`#/task/${taskId}/acceptance`}>相關需求 {issue.requirement_ids.join('、')}</a> : null}
        <JsonBlock value={issue.evidence} summary="發現依據" />
        {data.issueEvidence?.[id] ? <JsonBlock value={data.issueEvidence[id]} summary="查看處理結果、證據與版本" /> : <Empty>尚無逐項處理證據</Empty>}
      </article>)}
    </section>}
    <div className="trace-columns">
      <section className="card">
        <h2>排錯與狀態紀錄</h2>
        <p className="muted">最新 100 筆相關事件 · 台北時間 · <a href={`#/task/${taskId}/timeline`}>完整時間軸</a></p>
        <label><input type="checkbox" checked={recoveryOnly} onChange={e => setRecoveryOnly(e.target.checked)} /> 只看退回、派工與恢復{recoveryOnly && `（${events.length} 筆）`}</label>
        {!events.length && <Empty>尚無符合條件的稽核事件。</Empty>}
        <ol className="timeline">{events.map(e => <li key={e.id} className={`event ${e.action.toLowerCase()}`}>
          <div className="event-head"><span>{formatTime(e.at)}</span><strong>{labels[e.action] ?? e.action}</strong>
            <span>{e.actor}</span><span className="muted">#{e.id}</span></div>
          <div className="event-detail">{e.detail}</div>
        </li>)}</ol>
      </section>
      <div>
        <section className="card"><h2>處理與重驗歷程 · 最近 50 次</h2>
          <p className="muted">依執行時間由新到舊。歷次角色回報可能已失效，請對照現存收據。</p>
          {!data.attempts.length && <Empty>尚無已保存的階段報告。</Empty>}
          {data.attempts.map(({id, node, at, report}) => <article key={id}>
            <h3>{formatTime(at)} · {node} · {report?.verdict ?? report?.status}</h3>
            <p>{report?.summary || '未記錄摘要'}</p>
            {!!report?.findings?.length && <JsonBlock value={report.findings} summary="檢視發現" />}
            {Array.isArray(report?.resolution) && report.resolution.map((r,i) => <dl key={i}>
              {Object.entries({problem:'問題', attempt:'已嘗試', alternative:'替代方案', collaboration:'協作',
                evidence:'依據', owner_reason:'需真人決定的原因', recommendation:'建議'}).map(([key,label]) =>
                <div key={key}><dt className="muted">{label}</dt><dd>{String(r?.[key] ?? '未記錄')}</dd></div>)}
            </dl>)}
          </article>)}
        </section>
        <section className="card"><h2>諮詢與改派依據</h2>
          {data.consultations?.length ? <JsonBlock value={data.consultations} summary="查看諮詢紀錄" /> : null}
          {!data.assignmentHistory?.length && <Empty>尚無角色派工紀錄。</Empty>}
          {data.assignmentHistory?.map((a,i) => <article key={i}><strong>{i+1}. {a.source} → {a.node} · {a.role}</strong>
            <p>{a.reason}</p><JsonBlock value={a.instruction} summary="派工指示" /></article>)}
        </section>
        <section className="card"><h2>工作單與現存收據</h2>
          {!nodes.size && <Empty>尚無節點資料。</Empty>}
          {[...nodes].map(node => {
            const order = orders[node], report = reports[node];
            return <article key={node}><h3>{node} {order?.role} · 執行 {data.visits?.[node] ?? '—'} 次</h3>
              {order && <p>{order.objective} · {order.rework}</p>}
              {report ? <><p>{report.verdict ?? report.status} {report.summary || '已保存收據'}</p>
                {report.owner_waiver && <JsonBlock value={report.owner_waiver} summary="負責人放行紀錄" />}</> : <Empty>尚無現存收據</Empty>}
              <small className="mono">{data.heads?.[node]}</small>
            </article>;
          })}
          <a href={`#/task/${taskId}/acceptance`}>核對驗收證據 →</a>
        </section>
      </div>
    </div>
  </div>;
}

type Scenario = {id: string; criterion: string; expected_result: string; requirement_ids?: string[]; acceptance_ids?: string[]};
type Result = {scenario_id: string; status: string; actual_result: string; evidence: string; command: string};
type AcceptanceData = Shared & {
  baseline?: string;
  requirements?: {id: string; description: string; acceptance: string; source: string; acceptance_items?: {id: string; criterion: string}[]}[];
  plans?: Record<string, Scenario[]>;
  checks?: {node: string; plan: string; results?: Result[]}[];
  independent?: {taskId?: string; baseline?: string; head?: string; completedAt?: string; changedFiles?: string[]};
};

export function Acceptance({ taskId, refresh }: Props) {
  const {data, error} = useApi<AcceptanceData>(`/tasks/${taskId}/acceptance`, refresh);
  const [gaps, setGaps] = useState(false);
  if (error) return <p className="error">驗收資料讀取失敗：{error}</p>;
  if (!data) return <Empty>載入驗收資料中…</Empty>;
  if (!data.requirements?.length) return <Empty>尚無結構化需求基準，無法判定驗收覆蓋範圍。</Empty>;
  const checks = data.checks ?? [];
  const scenarios = Object.entries(data.plans ?? {}).flatMap(([plan, rows]) => rows.map(s => ({
    ...s, plan, results: checks.filter(c => c.plan === plan).flatMap(c =>
      (c.results ?? []).filter(r => r.scenario_id === s.id).map(r => ({...r, node: c.node}))),
  })));
  const requirements = data.requirements.map(req => {
    const items = req.acceptance_items?.length ? req.acceptance_items : [{id: '', criterion: req.acceptance}];
    return {...req, items: items.map(item => {
      const matches = scenarios.filter(s => s.requirement_ids?.includes(req.id) && (!item.id || s.acceptance_ids?.includes(item.id)));
      const orders = Object.entries(data.workOrders ?? {}).filter(([,o]) => item.id && o.acceptanceIds?.includes(item.id));
      const complete = matches.length > 0 && matches.every(s => s.results.length > 0 &&
        s.results.every(r => r.status === 'PASS' && r.evidence?.trim() && r.actual_result?.trim() && r.command?.trim()));
      return {...item, matches, orders, complete};
    })};
  });
  const items = requirements.flatMap(r => r.items);
  const missing = items.filter(i => !i.complete).length;
  const independent = data.independent;
  return <div className="trace">
    <div className="stats">
      <Stat label="需求" value={requirements.length} />
      <Stat label="驗收項目" value={items.length} hint="舊版以每項需求計算" />
      <Stat label="有測試情境" value={items.filter(i => i.matches.length).length} />
      <Stat label="缺證據或未通過" value={missing} tone={missing ? 'warn' : ''} />
    </div>
    <div className="toolbar">
      <button className={gaps ? 'chip active' : 'chip'} aria-pressed={gaps} onClick={() => setGaps(!gaps)}>只看缺口</button>
      <a href={`#/task/${taskId}/recovery`}>查看排錯紀錄</a>
      <span className="muted mono">需求基準 {data.baseline ?? '未記錄'}</span>
    </div>
    <p className="muted">逐項列出版本相符的情境報告。報告結果不能取代獨立重驗或發布核准。</p>
    {checks.filter(c => !c.results).map(c => <p key={c.node} className="error">{c.node} 版本不符或缺少結果，未列入情境證據。</p>)}
    {gaps && !missing && <Empty>目前沒有缺少證據或未通過的項目。</Empty>}
    {requirements.map(req => {
      const shown = req.items.filter(i => !gaps || !i.complete);
      if (!shown.length) return null;
      const issues = Object.entries(data.issueInventory ?? {}).filter(([,i]) => i.requirement_ids?.includes(req.id));
      return <section className="card" key={req.id}>
        <h2>{req.id} · {req.description}</h2>
        <p className="muted">來源 {req.source} · {req.acceptance}</p>
        {issues.map(([id,i]) => <p key={id}><a href={`#/task/${taskId}/recovery`}>{id} · {i.scope}</a> {i.description}</p>)}
        {shown.map(item => <article key={item.id}>
          <h3><span className={item.complete ? 'badge good' : 'badge waiting'}>
            {!item.matches.length ? '缺測試情境' : item.complete ? '情境報告 PASS' : '缺證據或未通過'}
          </span> {item.id} {item.criterion}</h3>
          {item.orders.map(([node,o]) => <p key={node}>工作單 · {node} / {o.role} · {o.objective} · {o.deliverables?.join('、')}</p>)}
          {item.matches.map(s => <div key={s.plan + '/' + s.id} className="scenario">
            <strong>{s.plan} / {s.id} · {s.criterion}</strong>
            <p>預期　{s.expected_result}</p>
            {!s.results.length && <Empty>尚無版本相符的情境結果</Empty>}
            {s.results.map(r => <details key={r.node}>
              <summary>{r.node} · {r.status} · {r.actual_result || '缺實際結果'}</summary>
              <pre>指令　{r.command || '未記錄'}{'\n'}證據　{r.evidence || '未記錄'}{'\n'}版本　{data.heads?.[r.node] ?? '未記錄'}</pre>
            </details>)}
          </div>)}
        </article>)}
      </section>;
    })}
    <section className="card"><h2>任務層級獨立重驗</h2>
      {independent ? <>
        {(!data.baseline || independent.baseline !== data.baseline || independent.taskId !== taskId) &&
          <p className="error">任務或基準無法對應，僅供歷史參考。</p>}
        <p>{formatTime(independent.completedAt)} · HEAD {independent.head ?? '未記錄'}</p>
        <JsonBlock value={independent.changedFiles} summary="變更檔案（全任務）" />
      </> : <Empty>未記錄獨立重驗收據。</Empty>}
    </section>
  </div>;
}
