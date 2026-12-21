/** 一次讀取的資料邊界。索引只在原來源內唯一，不拿時間近似值配對。 */
type Source = 'audit' | 'attempt' | 'execution';
type Fields = Record<string, unknown>;
export interface Manifest {
  id: string; state: string; request: string; failure?: string; project?: string; revision?: string;
  created: string; updated: string; captured: string; bounds: Record<Source,number>;
  evidence: Fields; gaps: string[];
  calls?: {call: string; revision: string; node: string; modifiedAt: string; files: string[]}[];
}
interface Row extends Fields {
  id: number; at?: string; actor?: string; node?: string; action?: string; detail?: string;
  report?: Fields; status?: string; gap?: string;
}
interface Input {files: Record<string,Fields|string>; gaps: string[]}
export interface Entry {
  key: string; at: string; kind: string; actor: string; title: string; alert: boolean; data: Fields;
}
export interface History {version: 1; task: Manifest; entries: Entry[]; gaps: string[]}
const limit = 64 * 1024 * 1024;
const warning = new Set(['ERROR','FAILED','FAIL','REJECT','REJECTED','BLOCKED','TOOL_DENIED','NEEDS_EVIDENCE','DRIFTING']);
function entry(source: Source, row: Row): Entry {
  const report = row.report ?? {};
  const state = String(report.execution_status ?? report.status ?? report.verdict ?? row.status ?? '');
  const label = [row.node, row.actor].filter(Boolean).join(' · ');
  const decision = row.actor === 'system' && row.action === 'RECOVERY' && row.detail?.startsWith('決策監督 ');
  const title = source === 'attempt' ? [state,report.summary ?? report.reason ?? row.gap ?? '階段回報'].filter(Boolean).join(' · ')
    : source === 'execution' ? [row.call_type,state,row.runtime,row.requested_model,row.elapsed_ms == null ? null : row.elapsed_ms+' ms'].filter(Boolean).join(' · ')
    : [row.action,row.detail].filter(Boolean).join(' · ');
  return {key:source+' #'+row.id,at:row.at ?? '',actor:label,title, data:row,
    kind:source==='attempt'?'回報':source==='execution'?'模型':decision?'監督':'稽核',
    alert:!!row.gap || warning.has(state) || warning.has(row.action ?? '') ||
      !!(decision && /^決策監督 \S+ \S+ (DRIFTING|NEEDS_EVIDENCE)\b/.test(row.detail ?? ''))};
}
export async function loadHistory(id:string, read:<T>(path:string)=>Promise<T>, cache:Map<string,Input>):Promise<History> {
  const base='/tasks/'+id+'/history';
  const task=await read<Manifest>(base);
  const gaps=[...task.gaps];
  const entries:Entry[]=[];
  let remaining=limit - new TextEncoder().encode(JSON.stringify(task)).length;
  function add(item:Entry) {
    remaining-=new TextEncoder().encode(JSON.stringify(item)).length;
    if (remaining<0) throw new Error('本次歷程超過 64 MiB，已停止載入，未產生不完整報告。');
    entries.push(item);
  }
  for(const source of ['audit','attempt','execution'] as const){
    let after=0;
    const until=task.bounds[source];
    if(!until) gaps.push(source+' 沒有留存紀錄');
    while(after<until){
      const rows:Row[]=await read(base+'/'+source+'?after='+after+'&until='+until);
      if(!rows.length) {gaps.push(source+' 未讀到上界 '+until); break;}
      for(const row of rows){
        if(!(row.id>after && row.id<=until)) throw new Error('歷程游標不一致，請重新整理');
        after=row.id;
        const item=entry(source,row);
        if(row.gap) gaps.push(item.key+' '+row.gap);
        add(item);
      }
    }
  }
  for(const [index,review] of ((task.evidence.requirementReviews ?? []) as Fields[]).entries()){
    add({key:'review #'+(index+1),at:String(review.at ?? ''),actor:String(review.reviewer ?? ''),
      kind:'審核',title:[review.result === 'ADVICE' ? '五問建議' : review.result,review.reason || '五問審核'].join(' · '),
      alert:warning.has(String(review.result)),data:review});
  }
  for(const [name,approval] of Object.entries((task.evidence.planApprovals??{}) as Record<string,Fields>)){
    if(approval?.at) add({key:'planApprovals/'+name,at:String(approval.at),actor:name,kind:'核准',
      title:'計畫核准 · '+String(approval.planRevision??''),alert:false,data:approval});
  }
  const proof=task.evidence.independentEvidence as Fields|undefined;
  if(proof?.completedAt) add({key:'independentEvidence',at:String(proof.completedAt),actor:'system',kind:'收據',
    title:'現存獨立驗證 · '+String(proof.head??''),alert:false,data:proof});
  const live=new Set<string>();
  for(const call of task.calls ?? []){
    const path=base+'/input/'+encodeURIComponent(call.revision)+'/'+encodeURIComponent(call.call);
    const key=path+'@'+call.modifiedAt;
    live.add(key);
    let input=cache.get(key);
    if(!input){
      try { input=await read<Input>(path); }
      catch { gaps.push(call.call+' 輸入讀取失敗'); continue; }
      if(!input.gaps.length) cache.set(key,input);
    }
    for(const gap of input.gaps) gaps.push(call.call+' '+gap);
    for(const name of call.files.filter(f=>f.endsWith('-handoff-reports.json') && !(f in input.files)))
      gaps.push(call.call+' '+name+' 交接檔未收錄');
    const meta=input.files['input.json'] as Fields | undefined;
    const problems=Array.isArray(meta?.problems)?meta.problems:[];
    const name=String(meta?.role ?? '');
    const at=String(meta?.recorded_at ?? '');
    if(!at) gaps.push(call.call+' 缺執行時間，改列檔案修改時間');
    add({key:call.call,at:at||call.modifiedAt,actor:[call.node,name].filter(Boolean).join(' · '),kind:'輸入',
      title:[meta?.mode,meta?.gate,meta?.status,problems.length?JSON.stringify(problems):'派工內容',at?'':'檔案修改時間'].filter(Boolean).join(' · '),
      alert:problems.length>0 || warning.has(String(meta?.status)),data:input.files});
  }
  for(const k of cache.keys()) if(!live.has(k)) cache.delete(k);
  entries.sort((a,b)=>(Date.parse(a.at)||Infinity)-(Date.parse(b.at)||Infinity));
  if (task.bounds.execution && !entries.some(e=>e.kind==='模型' && e.data.audit_id!=null))
    gaps.push('模型紀錄沒有稽核關聯編號，請依時間及原始輸入比對，不能推定一一對應。');
  return {version:1,task,entries,gaps};
}

export const sections:Record<string,string>={
  node:'目前節點',activeNode:'執行中節點',lastBlockReason:'最近阻礙',baselineRevision:'需求版本',comparisonBase:'比對基準',
  requirementReviews:'需求審核',requirementSeal:'需求封存',assignmentHistory:'歷次派工',automaticHandoffs:'自動交接',
  workOrders:'工作單',consultations:'角色諮詢',planApprovals:'計畫核准',issueInventory:'問題清單',issueEvidence:'問題查核',
  blockedFindings:'受阻證據',heads:'各階段版本',verificationHistory:'驗證歷史',independentEvidence:'獨立驗證收據',
  receipts:'各階段留存結果',escalationHistory:'監督與異議',visits:'節點到訪',approvalHead:'核准版本',
  publishedHead:'發布版本',prUrl:'PR',continuationOf:'承接自',successor:'後續任務',workPlan:'工作計畫',documentReviewTrace:'文件審查'
};
export const note='依各來源時間排序。未標時間的派工、諮詢和收據另列於快照。僅含系統留存及允許查閱的內容，不含 CLI 私人對話、逐次工具輸出或未保存的推理。資料已套用遮蔽，分享前仍須檢查。';
export const pretty=(value:unknown)=>typeof value==='string'?value:JSON.stringify(value,null,2);
const esc=(value:unknown)=>String(value??'').replaceAll('&','&amp;').replaceAll('<','&lt;').replaceAll('>','&gt;');
export function htmlReport(history:History){
  const {task,entries,gaps}=history;
  const block=(title:string,data:unknown)=>'<details><summary>'+esc(title)+'</summary><pre>'+esc(pretty(data))+'</pre></details>';
  return '<!doctype html><html lang="zh-Hant"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">'+
    '<meta http-equiv="Content-Security-Policy" content="default-src \'none\';style-src \'unsafe-inline\';base-uri \'none\';form-action \'none\'">'+
    '<title>任務 #'+esc(task.id)+' 執行歷程</title><style>body{font:16px/1.65 system-ui;max-width:980px;margin:auto;padding:24px;color:#192e43;overflow-wrap:anywhere}summary{cursor:pointer;color:#175580}article,details{border-top:1px solid #d7dee5;padding:10px 0}pre{white-space:pre-wrap;background:#f4f7fa;padding:12px}small{color:#526371}.warn{color:#9d3510}</style>'+
    '<h1>任務 #'+esc(task.id)+' · '+esc(task.state)+'</h1><p>'+esc(task.request)+'</p><small>'+esc(task.project)+' · 讀取時間 '+esc(task.captured)+' · '+entries.length+' 筆</small><p>'+esc(note)+'</p>'+
    '<pre class="warn">'+esc(gaps.join('\n')||'本次未偵測到讀取缺口')+'</pre>'+block('任務與讀取範圍',{...task,evidence:undefined})+
    '<h2>快照與驗收依據</h2>'+Object.entries(task.evidence).map(([k,v])=>block(sections[k]??k,v)).join('')+
    '<h2>執行順序（UTC）</h2>'+entries.map(e=>'<article><small>'+esc([e.at,e.key,e.actor].join(' · '))+'</small><div class="'+(e.alert?'warn':'')+'">'+esc(e.kind+' ｜ '+e.title)+'</div>'+(e.kind==='輸入'?Object.entries(e.data).map(([k,v])=>block(k,v)).join(''):block('查看來源',e.data))+'</article>').join('')+'</html>';
}
