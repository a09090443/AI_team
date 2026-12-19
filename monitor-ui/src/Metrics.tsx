import {useEffect,useState} from 'react';
import {useApi,formatTime} from './api';

type Call = {
 sessionKey?:string; pricingNote?:string;
 estimate?:number; pricing?:string; taskStart?:string; taskEnd?:string; id:string; task:string; node:string; role:string; kind:string; runtime:string; model:string; actual:string;
 effort:string; revision:string; status:string; at:string; gate:string; event:string; category:string; head:string;
 inp:number|null; outp:number|null; ms:number|null; cost:number|null; cacheRead:number|null; cacheWrite:number|null;
 reasoning:number|null; state:string; audit:number; independent:number; firstAccepted?:boolean; lastAccepted?:boolean;
 qualityRework?:boolean; judged?:boolean; repairOf?:string; finding?:string; subject?:string; verified?:string;
 finalVerified?:boolean; next?:string; reportSha?:string; resumed?:number;
}
type Data={calls:Call[];changes:Call[];epoch:string[];truncated:boolean}
const n=(v:number|null|undefined)=>v==null?'—':v.toLocaleString('zh-TW',{maximumFractionDigits:4});
const pct=(a:number,b:number)=> b?(100*a/b).toFixed(1)+'%':'—';
const time=(v:number|null|undefined)=>v==null?'—':(v/1000).toFixed(1)+' 秒';
const known=(c:Call)=>c.inp!=null&&c.outp!=null;
const usage=(c:Call)=>known(c)?Number(c.inp)+Number(c.outp):0;
const model=(c:Pick<Call,'runtime'|'model'|'kind'|'effort'>)=>[c.runtime,c.model||(c.kind==='HISTORY'?'未知':'CLI 預設'),c.effort].filter(Boolean).join(' · ');
const dollars=(v:number|null|undefined)=>v==null?'—':v>0&&v<0.000001?'< 0.000001':v.toLocaleString('zh-TW',{maximumFractionDigits:6});
function amount(sum:number|null,count:number,total:number){
 return <td>{count?dollars(sum):'—'}{count>0&&count<total&&<><br/><small>部分 · {count}/{total} 筆</small></>}</td>
}
function group(rows:Call[],key:(c:Call)=>string){
 const map=new Map<string,Call[]>();
 for(const r of rows){const k=key(r);if(!map.has(k))map.set(k,[]);map.get(k)!.push(r)}
 return Array.from(map.entries());
}
function Sessions({rows}:{rows:Call[]}){
 const known=rows.filter(r=>r.sessionKey);
 const sessions=group([...known].reverse(),r=>r.sessionKey!);
 const [limit,setLimit]=useState(50);
 const unique=(items:(string|undefined)[])=>[...new Set(items.filter(Boolean))].join('、');
 function money(calls:Call[],field:'estimate'|'cost'){
  const values=calls.flatMap(c=>c[field]==null?[]:[c[field]!]);
  const sum=values.reduce((a,b)=>a+b,0);
  return <td><strong>{!values.length?'—':sum>0&&sum<0.000001?'< 0.000001':sum.toFixed(6)}</strong>
   <br/><small>{values.length===calls.length?'完整':'部分或缺漏'} · {values.length}/{calls.length} 筆</small></td>
 }
 return <>
  <h3>Session 成本 · {sessions.length} 組</h3>
  <p>僅加總篩選範圍內的呼叫，含續跑與失敗。缺少識別的 {rows.length-known.length} 筆未歸組。CLI 回報金額不代表帳單扣款。</p>
  {!!sessions.length&&<div className="m-scroll"><table><thead><tr>
   {['Session 指紋 / CLI','任務 / 角色','模型','呼叫','預估 API 等值成本 (USD)','CLI 回報金額 (USD)','估算依據 / 費率版'].map(h=><th key={h}>{h}</th>)}
  </tr></thead><tbody>{sessions.slice(0,limit).map(([key,calls])=>
   <tr key={key}><td><code title={key}>{key.slice(0,12)}</code><br/>{calls[0].runtime}</td>
    <td>{unique(calls.map(c=>'#'+c.task))}<br/>{unique(calls.map(c=>c.role))}</td>
    <td>{unique(calls.map(c=>c.actual||c.model||'未知'))}</td><td>{calls.length}</td>
    {money(calls,'estimate')}{money(calls,'cost')}
    <td>{unique(calls.map(c=>c.pricingNote))||'—'}<br/>{unique(calls.map(c=>c.pricing))}</td>
   </tr>)}</tbody></table></div>}
  {sessions.length>limit&&<button onClick={()=>setLimit(limit+50)}>再顯示 50 組</button>}
 </>
}
function stats(rows:Call[]){
 const done=rows.filter(c=>['OK','ERROR','TIMEOUT','CANCELLED','INTERRUPTED'].includes(c.status));
 const duration=rows.flatMap(c=>c.ms==null?[]:[c.ms]).sort((a,b)=>a-b);
 const total=duration.reduce((a,b)=>a+b,0);
 const quant=(p:number)=>duration[Math.ceil(p*duration.length)-1];
 const tokens=rows.filter(known),costs=rows.filter(c=>c.cost!=null),priced=rows.filter(c=>c.estimate!=null);
 const judged=rows.filter(c=>c.judged),first=rows.filter(c=>c.firstAccepted!=null);
 const repairs=rows.filter(c=>c.repairOf);
 const count=new Set(rows.map(r=>r.task)).size;
 const sum=tokens.reduce((a,c)=>a+usage(c),0);
 const ok=done.filter(c=>c.status==='OK').length;
 const accepted=first.filter(c=>c.firstAccepted).length;
 const rework=judged.filter(c=>c.qualityRework).length;
 return {count,done:done.length,ok,accepted,first:first.length,rework,judged:judged.length,
   final:judged.filter(c=>c.finalVerified).length, tokens:tokens.length?sum:null,
   coverage:pct(tokens.length,rows.length),costCoverage:pct(costs.length,rows.length),
   reported:costs.length,estimated:priced.length,estimateUsd:priced.length?priced.reduce((a,r)=>a+Number(r.estimate),0):null,
   usd:costs.length?costs.reduce((a,c)=>a+Number(c.cost),0):null,
   total:duration.length?total:null,mean:duration.length?total/duration.length:null,p50:quant(.5),p95:quant(.95),
   perTask:tokens.length===rows.length&&count?sum/count:null,
   repairTokens:repairs.some(known)?repairs.reduce((a,c)=>a+usage(c),0):null,
   repairMs:repairs.length?repairs.reduce((a,c)=>a+Number(c.ms),0):null};
}
function Cards({rows}:{rows:Call[]}){
 const s=stats(rows);
 const delivered=group(rows,c=>c.task).filter(([,r])=>['PR_CREATED','COMPLETED'].includes(r[0].state));
 const spans=delivered.map(([,r])=>Date.parse(r[0].taskEnd||'')-Date.parse(r[0].taskStart||'')).filter(t=>t>=0);

 return <div className="m-cards">{[
 ['模型呼叫',n(rows.length),n(s.count)+' 個獨立任務'],
 ['輸入＋輸出',n(s.tokens),'Token 涵蓋 '+s.coverage],
 ['CLI 回報 USD',dollars(s.usd),'金額涵蓋 '+s.costCoverage],
 ['平均耗時',time(s.mean),'P95 '+time(s.p95)],
 ['執行成功率',pct(s.ok,s.done),s.ok+' / '+s.done+' 次已結束'],
 ['首次契約通過',pct(s.accepted,s.first),s.accepted+' / '+s.first+' 個工作項'],
 ['累計耗時',time(s.total),'各呼叫加總，含工具'],
 ['交付任務',n(delivered.length),'結案或已建立 PR'],
 ['平均交付時間',time(spans.length?spans.reduce((a,b)=>a+b,0)/spans.length:null),'含等待，至任務末次更新'],
 ['每交付 Token',n(delivered.length&&rows.every(known)&&rows.every(c=>['PR_CREATED','COMPLETED','FAILED','ABORTED'].includes(c.state))&&s.tokens!=null?s.tokens/delivered.length:null),'篩選內全部消耗 / 交付數'],
 ['預估 API USD',dollars(s.estimateUsd),'估價涵蓋 '+pct(s.estimated,rows.length)],
 ['品質返工率',pct(s.rework,s.judged),s.rework+' / '+s.judged+' 個有判定實作'],
 ].map(([label,value,sub])=><article key={label}><span>{label}</span><strong>{value}</strong><small>{sub}</small></article>)}</div>
}
function Summary({groups}:{groups:[string,Call[]][]}){
 return <div className="m-scroll"><table><thead><tr>{['角色 / 模型','任務','呼叫','Token','涵蓋','CLI 回報 USD','預估 API USD','平均','P50','P95','執行成功','首次通過','返工','最終重驗通過'].map(x=><th key={x}>{x}</th>)}</tr></thead>
 <tbody>{groups.map(([key,r])=>{const s=stats(r);return <tr key={key}><td>{key}</td><td>{s.count}</td><td>{r.length}</td><td>{n(s.tokens)}</td><td>{s.coverage}</td>{amount(s.usd,s.reported,r.length)}{amount(s.estimateUsd,s.estimated,r.length)}<td>{time(s.mean)}</td><td>{time(s.p50)}</td><td>{time(s.p95)}</td><td>{pct(s.ok,s.done)}</td><td>{pct(s.accepted,s.first)}</td><td>{pct(s.rework,s.judged)}</td><td>{pct(s.final,s.judged)}</td></tr>})}</tbody></table></div>
}
function Details({rows}:{rows:Call[]}){
 const [limit,setLimit]=useState(50);
 return <><h3>逐次呼叫 · 最新在前</h3><div className="m-scroll"><table><thead><tr>{['時間 / 任務','角色 / 節點','指定模型','回報模型','輸入','輸出','CLI 回報 USD','預估 API USD','耗時','執行 / 契約','追溯'].map(x=><th key={x}>{x}</th>)}</tr></thead>
 <tbody>{rows.slice(-limit).reverse().map(c=><tr key={c.id}>
 <td><a href={'#/task/'+c.task+'/usage'}>#{c.task}</a> {formatTime(c.at)}</td><td>{c.role} / {c.node}</td>
 <td>{model(c)}</td><td>{c.actual||'未知'}</td><td>{n(c.inp)}</td><td>{n(c.outp)}</td><td>{dollars(c.cost)}</td><td>{dollars(c.estimate)}</td><td>{time(c.ms)}</td>
 <td>{c.status} · {c.event||'—'} {c.repairOf?'修復':''}</td>
 <td><details><summary>證據</summary><div className="m-evidence">
 {c.kind} {c.resumed?'續跑':''} · {c.gate}<br/>呼叫 {c.id}<br/>配置 {c.revision||'未知'}<br/>HEAD {c.head||'—'}<br/>報告 SHA {c.reportSha||'—'}<br/>
 估算 USD {n(c.estimate)} · 費率版 {c.pricing||'—'}<br/>快取讀 / 寫 {n(c.cacheRead)} / {n(c.cacheWrite)} · 推理 {n(c.reasoning)}<br/>
 {c.runtime==='codex' && c.inp!=null && c.cacheRead!=null && c.cacheRead>=0 && c.inp>=c.cacheRead &&
   <>非快取輸入 {n(c.inp-c.cacheRead)} · 輸入快取占比 {pct(c.cacheRead,c.inp)}<br/></>}
 {c.audit&&<>歷史稽核 #{c.audit}<br/></>}{c.finding&&<>發現 {c.finding}<br/></>}{c.subject&&<>對應成果 {c.subject}<br/></>}
 {c.repairOf&&<>修復來源 {c.repairOf}<br/></>}{c.verified&&<>重驗 {c.verified}<br/></>}
 <a href={'#/task/'+c.task+'/timeline'}>時間軸</a> · <a href={'#/task/'+c.task+'/graph'}>工作圖</a> · <a href={'#/task/'+c.task+'/acceptance'}>驗收</a>
 </div></details></td></tr>)}</tbody></table></div>{rows.length>limit&&<button onClick={()=>setLimit(limit+50)}>再顯示 50 筆</button>}</>
}
function Bars({rows}:{rows:Call[]}){
 const days=group(rows,c=>c.at.slice(0,10)).sort(([a],[b])=>a.localeCompare(b)).slice(-14);
 const max=Math.max(1,...days.map(([,r])=>stats(r).tokens||0));
 return <div className="m-block"><h3>每日 Token · 最近 14 個有紀錄的 UTC 日期</h3><div className="m-bars">
 {days.map(([d,r])=>{const s=stats(r);return <div key={d}><small>{n(s.tokens)}</small><div style={{height:Math.max(1,(s.tokens||0)*90/max)}}/><small>{d.slice(5)}</small></div>})}</div></div>
}
export function Metrics({taskId,refresh=0}:{taskId?:string;refresh?:number}){
 const [tick,setTick]=useState(0);
 useEffect(()=>{const id=setInterval(()=>{if(!document.hidden)setTick(t=>t+1)},60000);return ()=>clearInterval(id)},[]);
 const {data,error}=useApi<Data>('/metrics'+(taskId?'?task='+taskId:''),tick+refresh);
 const [view,setView]=useState('總覽');
 const [filters,setFilters]=useState<Record<string,string>>({});
 const [days,setDays]=useState('30');
 const all=data?.calls||[];
 const fields:[string,(r:Call)=>string][]=[['角色',r=>r.role],['節點',r=>r.node],['Runtime',r=>r.runtime||'未知'],['模型',model],['呼叫類型',r=>r.kind],['工作契約',r=>r.gate||'未知'],['配置',r=>r.revision||'未知']];
 const rows=all.filter(r=>(taskId||!+days||Date.parse(r.at)>=Date.now()-Number(days)*86400000)&&fields.every(([k,f])=>!filters[k]||filters[k]===f(r)));
 const s=stats(rows);
 return <section className="metrics"><div className="m-title"><h2>{taskId?'模型用量':'Agent 效能分析'}</h2>
 <button onClick={()=>setTick(t=>t+1)}>重新整理</button></div>
 {error&&<p className="error">{error}</p>}
 {data&&<><p className="muted">{data.epoch.length?'開始收集 '+formatTime(data.epoch[0]):'此實例尚未啟用統計'} · 每分鐘更新 · 未回報顯示 — {data.truncated&&' · 僅最近 5,000 筆，跨界工作項可能不完整'}</p>
 {!taskId&&<nav className="tabs">{['總覽','Session 成本','Agent 分析','模型與配置比較','返工分析','跨專案'].map(v=><button className={'tab '+(view===v?'active':'')} key={v} onClick={()=>setView(v)}>{v}</button>)}</nav>}
 {view==='跨專案'?<Projects tick={tick}/>:<><div className="m-filters">{!taskId&&<label>期間<select value={days} onChange={e=>setDays(e.target.value)}>{[7,30,90,0].map(d=><option key={d} value={d}>{d?'近 '+d+' 天':'全部'}</option>)}</select></label>}
 {fields.map(([k,f])=><label key={k}>{k}<select value={filters[k]||''} onChange={e=>setFilters({...filters,[k]:e.target.value})}><option value="">全部</option>
 {Array.from(new Set(all.map(f))).sort().map(v=><option key={v} value={v}>{v}</option>)}</select></label>)}
 <button onClick={()=>setFilters({})}>清除篩選</button></div>
 {view==='模型與配置比較'?<Compare rows={rows} changes={data.changes||[]}/>:!rows.length?<p>沒有符合條件的紀錄。</p>:<>
 {view==='Session 成本'?<Sessions rows={rows}/>:<>
 <Cards rows={rows}/>
 <details className="m-note"><summary>如何判讀指標？</summary>
 歷史回補只代表曾有稽核。執行成功指 CLI 正常結束。首次通過是節點第一次送審即通過流程契約，無法代表產品品質。品質返工只計可連回唯一實作版本、發現問題後修改版本的工作項，分母另含有獨立驗證紀錄的通過項。缺證據不歸責。輸入與輸出合計不另加快取及推理，CLI 回報和 API 估價各自加總已知金額，部分表示有缺漏，兩欄不可相加，也不代表訂閱帳單。</details>
 {view==='總覽'&&!taskId&&<Bars rows={rows}/>}
 {view==='返工分析'?<><h3>返工追溯</h3><p>修復呼叫已知用量 {n(s.repairTokens)} Token · 耗時 {time(s.repairMs)} · 發現問題 {rows.filter(r=>r.category==='FINDING').length} 次</p>
 <Summary groups={group(rows.filter(r=>r.judged),r=>r.role+' / '+r.node)}/>
 <p>已知修復 Token 占比 {s.tokens&&s.repairTokens!=null?pct(s.repairTokens,s.tokens):'—'} · 已知修復時間占比 {s.total&&s.repairMs!=null?pct(s.repairMs,s.total):'—'}</p>
 <Details rows={rows.filter(r=>r.category==='FINDING'||r.repairOf||r.finding||r.verified)}/></>:<>
 <Summary groups={group(rows,r=>r.role+' / '+(view==='Agent 分析'?r.node+' / ':'')+model(r))}/>
 <Details rows={rows}/></>}
 </>}
 </>}</>}</>}
 </section>
}

function Compare({rows,changes}:{rows:Call[];changes:Call[]}){
 const [dimension,setDimension]=useState('指定模型');
 const [a,setA]=useState(''),[b,setB]=useState('');
 const [cap,setCap]=useState(false);
 const [cut,setCut]=useState(''),[span,setSpan]=useState('7');
 const live=rows.filter(r=>r.kind!=='HISTORY');
 const scope=group(live,r=>[r.role,r.node,r.kind,r.gate].join(' / '));
 const [key,setKey]=useState('');
 const current=scope.find(x=>x[0]===key)||scope[0];
 const sample=current?.[1]||[];
 const groups=group(sample,r=>dimension==='配置版本'?r.revision||'未知':model(r));
 const when=Date.parse(cut),width=Number(span)*86400000;
 const byDate=dimension==='切換日期';
 const around=(after:boolean)=>sample.filter(c=>{const diff=Date.parse(c.at)-when;return after?diff>=0&&diff<width:diff<0&&diff>=-width});
 const first=groups.find(g=>g[0]===a)||groups[0],second=groups.find(g=>g[0]===b)||groups[1];
 const trim=(set:Call[])=>{
   if(!cap)return set;
   const ids=new Set(Array.from(new Set(set.map(c=>c.task))).slice(-30));
   return set.filter(c=>ids.has(c.task));
 };
 const left=trim(byDate?around(false):first?.[1]||[]), right=trim(byDate?around(true):second?.[1]||[]);
 const x=stats(left),y=stats(right);
 const min=Math.min(x.count,y.count);
 const reset=()=>{setA('');setB('')};
 const available=min>0&&(byDate||first!==second);
 const measures:[string,number|null,number|null,boolean?][]=[
 ['每任務 Token（完整資料）',x.perTask,y.perTask],['平均耗時 ms',x.mean,y.mean],['P95 ms',x.p95,y.p95],
 ['執行成功率',x.done?x.ok/x.done:null,y.done?y.ok/y.done:null,true],
 ['首次通過率',x.first?x.accepted/x.first:null,y.first?y.accepted/y.first:null,true],
 ['品質返工率',x.judged?x.rework/x.judged:null,y.judged?y.rework/y.judged:null,true]];
 return <><div className="m-filters"><label>相同角色 / 節點 / 類型 / 契約<select value={current?.[0]||''} onChange={e=>{setKey(e.target.value);reset()}}>{scope.map(([k])=><option key={k}>{k}</option>)}</select></label>
 <label>比較依據<select value={dimension} onChange={e=>{setDimension(e.target.value);reset()}}>{['指定模型','配置版本','切換日期'].map(v=><option key={v}>{v}</option>)}</select></label>
 {byDate?<><label>分界（本地時間）<input type="datetime-local" value={cut} onChange={e=>setCut(e.target.value)}/></label>
 <label>各取天數<input type="number" min="1" max="365" value={span} onChange={e=>setSpan(e.target.value)}/></label></>:
 [first,second].map((v,i)=><label key={i}>{i?'B':'A'} 組<select value={v?.[0]||''} onChange={e=>(i?setB:setA)(e.target.value)}>{groups.map(([g])=><option key={g}>{g}</option>)}</select></label>)}</div>
 <label><input type="checkbox" checked={cap} onChange={e=>setCap(e.target.checked)}/> 每組最多取最近 30 個任務</label>
 {available?<><p>每組獨立任務 {x.count} / {y.count} · {min<10?'樣本不足':min<30?'初步觀察':min<100?'可比較趨勢':'樣本較充足'}。比較受上方篩選限制，任務難度與其他配置可能不同，無法據此推論因果。</p>
 <Summary groups={[[ 'A · '+group(left,model).map(g=>g[0]).join(', '),left],['B · '+group(right,model).map(g=>g[0]).join(', '),right]]}/>
 <div className="m-scroll"><table><thead><tr><th>指標</th><th>A</th><th>B</th><th>B 相對 A</th></tr></thead><tbody>{measures.map(([k,l,r,ratio])=><tr key={k}><td>{k}</td>
 <td>{ratio&&l!=null?pct(l,1):n(l)}</td><td>{ratio&&r!=null?pct(r,1):n(r)}</td>
 <td>{l==null||r==null?'—':ratio?((r-l)*100).toFixed(1)+' 個百分點':l?pct(r-l,l):'—'}</td></tr>)}</tbody></table></div></>:<p>請選兩個不同且都有紀錄的群組，或調整時間範圍。歷史回補不參與模型比較。</p>}
 {available&&<p>同時出現在兩組的任務 {new Set(left.filter(l=>right.some(r=>r.task===l.task)).map(r=>r.task)).size} 筆。資料不完整時不計每任務平均用量。</p>}
 <h3>服務啟動時觀測的配置 · 首筆是基準</h3>
 <div className="m-scroll"><table><thead><tr><th>觀測時間</th><th>角色</th><th>節點</th><th>指定模型</th><th>版本</th></tr></thead><tbody>
 {changes.map((c,i)=><tr key={i}><td>{formatTime(c.at)}</td><td>{c.role}</td><td>{c.node||'角色預設'}</td><td>{model(c)}</td><td title={c.revision}>{c.revision.slice(0,12)}</td></tr>)}</tbody></table></div></>
}

type Total={key:Pick<Call,'role'|'node'|'runtime'|'model'|'effort'|'kind'>;calls:number;ended:number;ok:number;known:number;tokens:number;timed:number;ms:number;priced:number;usd:number;estimated:number;estimateUsd:number;items:number;first:number;judged:number;rework:number};
type Project={name:string;summary:{truncated:boolean;rows:Total[]}|null};
function Projects({tick}:{tick:number}){
 const [days,setDays]=useState('30'),[selected,setSelected]=useState(''),[role,setRole]=useState('');
 const {data,error}=useApi<Project[]>('/metrics/projects?days='+days,tick);
 if(error)return <p className="error">{error}</p>;
 if(!data)return <p>正在讀取各專案的彙總資料…</p>;
 const projects=data.filter(p=>!selected||p.name===selected);
 const roles=Array.from(new Set(data.flatMap(p=>p.summary?.rows.map(r=>r.key.role)||[]))).sort();
 return <><div className="m-filters"><label>專案<select value={selected} onChange={e=>setSelected(e.target.value)}><option value="">全部</option>{data.map(p=><option key={p.name}>{p.name}</option>)}</select></label>
 <label>角色<select value={role} onChange={e=>setRole(e.target.value)}><option value="">全部</option>{roles.map(r=><option key={r}>{r}</option>)}</select></label>
 <label>期間<select value={days} onChange={e=>setDays(e.target.value)}>{[7,30,90,0].map(d=><option key={d} value={d}>{d?'近 '+d+' 天':'全部'}</option>)}</select></label></div>
 <p className="muted">每個來源只傳分組統計。專案使用各自的驗收標準，不合併排名。</p>
 {projects.map(p=>{
 const rows=p.summary?.rows.filter(r=>!role||role===r.key.role)||[];
 return <section key={p.name}><h3>{p.name} · {p.summary?rows.reduce((s,r)=>s+r.calls,0)+' 次呼叫':'來源無法使用'} {p.summary?.truncated?'僅最近 5,000 筆':''}</h3>
 {!rows.length?<p>{p.summary?'沒有符合條件的紀錄。':'請檢查授權與服務連線，未計入統計。'}</p>:<div className="m-scroll"><table><thead><tr>{['角色 / 節點','類型','模型','呼叫','Token','涵蓋','CLI 回報 USD','預估 API USD','平均耗時','執行成功','首次通過','品質返工'].map(k=><th key={k}>{k}</th>)}</tr></thead>
 <tbody>{rows.map((r,i)=><tr key={i}><td>{r.key.role} / {r.key.node}</td><td>{r.key.kind}</td><td>{model(r.key)}</td><td>{r.calls}</td><td>{r.known?n(r.tokens):'—'}</td><td>{pct(r.known,r.calls)}</td>{amount(r.usd,r.priced,r.calls)}{amount(r.estimateUsd,r.estimated,r.calls)}<td>{r.timed?time(r.ms/r.timed):'—'}</td><td>{pct(r.ok,r.ended)}</td><td>{pct(r.first,r.items)}</td><td>{pct(r.rework,r.judged)}</td></tr>)}</tbody></table></div>}
 </section>})}</>
}
