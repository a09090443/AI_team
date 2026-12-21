import { useState } from 'react';
import { formatTime, useApi } from '../api';
import { Suggestions, type Suggestion, Empty } from '../ui';

interface Source {
  id: string; kind: string; path: string; finding: string;
  requirements: string[]; depends_on: string[];
}
interface Proof { id: string; matched: boolean; line?: number; digest?: string }
interface Attempt {
  id: number; node: string; at: string;
  knowledge: {
    discovery: string; conflicts: string; gaps: string; sources: Source[];
    entry?: string; fallback?: string;
    checks?: { head?: string; proofs?: Proof[]; candidates?: number; edges?: number };
  };
}
interface Review {
  at: string; result: string; draft: string; elapsedMs: number;
  evidence: Record<string, string>; verdicts: Record<string, string>;
  reason?: string;
  adjudication?: {
    suggestions?: Suggestion[];
    verified?: boolean;
    clauses?: { id: string; locator: string; acceptance: string; expected: string; counterexample: string; verification: string }[];
    findings?: { id: string; status?: string; questions: string[]; claim: string; location: string; recheck: string; acceptances: string[] }[];
    rulings?: { finding: string; decision: string; proof: string; replacement: string }[];
  };
}
interface Understanding {
  role:string; kind:string; stage:string; at:string; head:string; status:string; problem?:string;
  purpose?:string; scope?:string; recheck?:string; input:string; output:string;
  sources?:{path:string;line:number;finding:string;digest:string}[];
}
interface Knowledge { attempts: Attempt[]; reviews?: Review[]; baseline?: string; understanding?:Understanding[] }

function UnderstandingHistory({rows}:{rows:Understanding[]}) {
  const [role,setRole]=useState('');
  if (!rows.length) return null;
  const roles=Array.from(new Set(rows.map(r=>r.role)));
  const selected=rows.filter(r=>!role||r.role===role).reverse();
  return <section className="card">
    <div className="summary-head"><h2>Q0 專案理解</h2>
      <select aria-label="篩選查證角色" value={role} onChange={e=>setRole(e.target.value)}>
        <option value="">全部角色</option>{roles.map(r=><option key={r}>{r}</option>)}
      </select>
    </div>
    <p className="meta">共 {selected.length} 次查證 · 引文命中 {selected.filter(r=>r.status==='CITED').length} 次。命中只表示原文存在，請另核對判斷與五問結果。</p>
    {selected.map(r=><details key={r.at+r.input}>
      <summary>{r.role} · {r.stage} · {r.kind}　{r.status==='CITED'?'引文命中':'待補查'}　{formatTime(r.at)}</summary>
      {r.problem&&<p className="error">{r.problem}</p>}
      <p>專案用途　{r.purpose || '未提供'}<br/>負責範圍　{r.scope || '未提供'}<br/>反證與重查　{r.recheck || '未提供'}</p>
      {r.sources?.map((s,i)=><p key={i}><code>{s.path} · L{s.line}</code>　{s.finding}　<small>內容 {s.digest.slice(0,12)}</small></p>)}
      <p className="meta">版本 {r.head?.slice(0,12)}　輸入 {r.input.slice(0,12)}　輸出 {r.output.slice(0,12)}</p>
    </details>)}
  </section>;
}

export function KnowledgeTab({ taskId, refresh }: { taskId: string; refresh: number }) {
  const { data, error } = useApi<Knowledge>(`/tasks/${taskId}/knowledge`, refresh);
  const [chosen, choose] = useState<number>();
  if (error) return <p className="error">讀取失敗：{error}</p>;
  if (!data) return <Empty>載入中…</Empty>;
  const attempt = data.attempts.find(a => a.id === chosen) ?? data.attempts[0];
  const history=<UnderstandingHistory rows={data.understanding ?? []}/>;
  if (!attempt) return <div className="knowledge">{history}<Empty>尚無專案知識草稿。未啟用探索的舊任務不會回填。</Empty></div>;
  const k = attempt.knowledge;
  const sources = Array.isArray(k.sources) ? k.sources : [];
  const proofs = k.checks?.proofs ?? [];
  const reviews = data.reviews ?? [];
  const matched = sources.filter((s,i) => proofs[i]?.matched && proofs[i].id === s.id);
  const covered = new Set(matched.flatMap(s => s.requirements));
  return <div className="knowledge">
    {history}
    <div className="card">
      <div className="summary-head">
        <h2>知識來源</h2>
        <select aria-label="切換需求草稿" value={attempt.id} onChange={e => choose(Number(e.target.value))}>
          {data.attempts.map(a => <option key={a.id} value={a.id}>草稿 #{a.id} · {a.node} · {formatTime(a.at)}</option>)}
        </select>
      </div>
      <div className="meta">
        <span>專案版本 <code>{k.checks?.head?.slice(0,12) || '未確認'}</code></span>
        {k.checks?.candidates != null && <span>候選入口 {k.checks.candidates} 個 · 文件連結 {k.checks.edges} 條</span>}
        <span>引用命中 {matched.length} / {sources.length}</span>
        <span>對應需求 {covered.size} 項</span>
        <span>待查證 {sources.length - matched.length} 筆</span>
      </div>
      <p>{k.discovery}</p>
      {k.fallback && <p><strong>替代入口　</strong>{k.fallback}</p>}
      {k.conflicts && <p><strong>矛盾與查證　</strong>{k.conflicts}</p>}
      {k.gaps && <p><strong>缺口與替代方案　</strong>{k.gaps}</p>}
      <div className="knowledge-scroll"><table>
        <thead><tr><th>來源與版本核對</th><th>判斷依據</th><th>需求與相依來源</th></tr></thead>
        <tbody>{sources.map((s,i) => {
          const proof = proofs[i];
          const ok = proof?.matched && proof.id === s.id;
          return <tr key={i}>
            <td><strong>{s.id} · {s.kind}{s.id === k.entry && ' · 入口'}</strong><br/><code>{s.path}{ok && ':' + proof.line}</code><br/>
              <span style={{ color: ok ? 'var(--good)' : 'var(--warn)' }}>{ok ? '片段命中' : '待查證'}</span>
              {ok && <details><summary>內容摘要碼</summary><code>{proof.digest}</code></details>}
            </td>
            <td>{s.finding}</td>
            <td>{s.requirements?.join('、') || '背景資料'}<br/>{s.depends_on?.length > 0 && '依據 ' + s.depends_on.join('、')}</td>
          </tr>;
        })}</tbody>
      </table></div>
      <p className="muted">片段命中表示該版本含有引用文字。請另查五問審核，確認結論與驗收方式。</p>
    </div>
    <div className="card"><h2>任務歷次五問紀錄</h2>
      <p>共 {reviews.length} 次 · 審核累計 {Math.round(reviews.reduce((n,r) => n + r.elapsedMs, 0)/1000)} 秒 · {data.baseline ? '已建立需求基準' : '尚未建立需求基準'}</p>
      {reviews.map((r,i) => <details key={i}>
        <summary>{formatTime(r.at)}　{r.result === 'ADVICE' ? '五問建議' : r.result}　草稿摘要碼 {r.draft.slice(0,12)}</summary>
        <p className="muted">耗時 {Math.round(r.elapsedMs/1000)} 秒　{r.result === 'ERROR' && '尚未裁定，以下為待查意見'} {r.reason}</p>
        {r.result === 'ADVICE' && <Suggestions items={r.adjudication?.suggestions} />}
        {r.adjudication?.rulings?.map((v,j) => <p key={'r'+j}>
          <strong>{r.adjudication?.verified ? ({WITHDRAWN:'撤銷誤判',FIXED:'已補正',UPHELD:'維持退件'} as Record<string,string>)[v.decision] || '未決' : '未決'}</strong>
          {' '}<code>{v.finding}</code> {v.replacement !== '-' && ' → '+v.replacement}　{v.proof}
        </p>)}
        {r.adjudication?.findings?.map((v,j) => <p key={'f'+j}>
          <strong>{r.adjudication?.verified && v.status === 'VERIFIED' ? '有效缺口' : '待查證'} {v.id} · {v.questions?.join('、')}</strong>　{v.claim}
          <br/>{v.acceptances?.join('、')}　{v.location}　重驗方式　{v.recheck}
        </p>)}
        {!!r.adjudication?.clauses?.length && <details><summary>來源條款與驗收（{r.adjudication.clauses.length}）</summary>
          {r.adjudication.clauses.map((c,j) => <p key={j}><strong>{c.id} · {c.locator} → {c.acceptance}</strong>　{c.expected}
            <br/>反例　{c.counterexample}<br/>驗證　{c.verification}</p>)}
        </details>}
        {Object.entries(r.verdicts ?? {}).map(([q,v]) => <p key={q}><strong>{q} · {v}</strong>　{r.evidence[q]}</p>)}
      </details>)}
    </div>
  </div>;
}
