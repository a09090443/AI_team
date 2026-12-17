import { useEffect, useMemo, useRef, useState } from 'react';
import { formatTime, getJson } from '../api';
import { htmlReport, loadHistory, note, pretty, sections, type History } from '../history';

function download(history:History, format:'html'|'json') {
  const file = new Blob([format==='html'?htmlReport(history):JSON.stringify(history,null,2)],
    {type:(format==='html'?'text/html':'application/json')+';charset=utf-8'});
  const a=document.createElement('a');
  a.download='task-'+history.task.id+'-'+history.task.captured.replace(/[^0-9]/g,'').slice(0,14)+'Z.'+format;
  a.href=URL.createObjectURL(file);
  a.click();
  setTimeout(()=>URL.revokeObjectURL(a.href),30000);
}
function Details({data}:{data:unknown}){
  const [open,setOpen]=useState(false);
  return <details onToggle={e=>setOpen(e.currentTarget.open)}><summary>查看原始紀錄</summary>
    {open && <pre>{pretty(data)}</pre>}</details>;
}
export function HistoryTab({taskId,refresh}:{taskId:string;refresh:number}){
  const [history,setHistory]=useState<History>();
  const [error,setError]=useState('');
  const [reload,setReload]=useState(0);
  const [loading,setLoading]=useState(true);
  const [query,setQuery]=useState('');
  const [kind,setKind]=useState('');
  const [alerts,setAlerts]=useState(false);
  const [count,setCount]=useState(60);
  const [panel,setPanel]=useState('');
  const cache=useRef<Parameters<typeof loadHistory>[2]>(new Map());
  useEffect(()=>{
    let cancelled=false;
    const run=async()=>{
      setLoading(true);
      try {
        const result=await loadHistory(taskId,<T,>(url:string)=>{
          if(cancelled) throw new Error('已取消');
          return getJson<T>(url);
        },cache.current);
        if(!cancelled) {setHistory(result);setError('');}
      }catch(e){if(!cancelled)setError(String(e));}
      finally{if(!cancelled)setLoading(false);}
    };
    const timer=setTimeout(run,150);
    return ()=>{cancelled=true;clearTimeout(timer);};
  },[taskId,refresh,reload]);
  const visible=useMemo(()=>{
    const q=query.trim().toLowerCase();
    return history?.entries.filter(e=>(!kind||kind===e.kind)&&(!alerts||e.alert)&&
      (!q||[e.key,e.title,e.actor,e.kind,pretty(e.data)].join(' ').toLowerCase().includes(q)))??[];
  },[history,query,kind,alerts]);
  const task=history?.task;
  const issues=history?.entries.filter(e=>e.alert).length;
  return <section className="history">
    <div className="toolbar">
      <strong>執行歷程</strong>
      <span className="muted small" role="status">{loading?'讀取中…':task?'讀取於 '+formatTime(task.captured)+'（台北）':''}</span>
      <button className="chip" onClick={()=>{cache.current.clear();setReload(r=>r+1);}}>重新讀取</button>
      {history && <div className="hist-export">
        <button onClick={()=>download(history,'html')}>匯出 HTML 報告</button>
        <button onClick={()=>download(history,'json')}>匯出 JSON</button>
      </div>}
    </div>
    {error && <p className="error">讀取失敗，請重試。{history?'目前顯示及匯出上次成功讀取的資料。':''}{error}</p>}
    {history && task && <>
      <div className="hist-stats">
        <span>歷程 <b>{history.entries.length}</b> 筆</span>
        <span>模型呼叫 <b>{history.entries.filter(e=>e.kind==='模型').length}</b></span>
        <span>階段回報 <b>{history.entries.filter(e=>e.kind==='回報').length}</b></span>
        <span>異常與退件 <b>{issues}</b></span>
      </div>
      <p className="muted small">匯出包含本次讀取的全部紀錄與提示詞，不受篩選影響。{note}</p>
      {history.gaps.length>0 && <details className="hist-gaps"><summary>資料缺口 · {history.gaps.length} 項</summary>
        <pre>{history.gaps.join('\n')}</pre></details>}
      <div className="toolbar">
        <label>快照與驗收依據　<select value={panel} onChange={e=>setPanel(e.target.value)}>
          <option value="">選擇紀錄</option>
          {Object.keys(task.evidence).map(k=><option key={k} value={k}>{sections[k]??k}</option>)}
        </select></label>
        {task.evidence.prUrl!=null && <span className="mono">{String(task.evidence.prUrl)}</span>}
      </div>
      {panel && <pre>{pretty(task.evidence[panel])}</pre>}
      <div className="toolbar">
        <input type="search" className="search" aria-label="搜尋執行歷程" placeholder="角色、節點、錯誤、收據或編號" value={query}
          onChange={e=>{setCount(60);setQuery(e.target.value);}}/>
        <select aria-label="紀錄來源" value={kind} onChange={e=>{setCount(60);setKind(e.target.value);}}>
          <option value="">全部來源</option>{[...new Set(history.entries.map(e=>e.kind))].map(k=><option key={k}>{k}</option>)}
        </select>
        <button className={alerts?'chip active':'chip'} aria-pressed={alerts} onClick={()=>setAlerts(!alerts)}>只看異常與退件</button>
        <button className="chip" onClick={()=>{setAlerts(false);setKind('');setQuery('');setCount(60);}}>清除篩選</button>
        <span className="muted small">{visible.length} 筆符合</span>
      </div>
      <ol className="hist-list">
        {visible.slice(0,count).map(e=><li key={e.key} className={e.alert?'attention':''}>
          <div className="hist-time"><time title={e.at}>{formatTime(e.at)||'時間未知'}</time><span>{e.kind}</span></div>
          <div><strong>{e.actor}</strong> <small className="muted mono">{e.key}</small>
            <p>{e.title.length>260?e.title.slice(0,260)+'…':e.title}</p>{e.kind==='輸入'?Object.entries(e.data).map(([k,v])=><details key={k}><summary>{k}</summary><pre>{pretty(v)}</pre></details>):<Details data={e.data}/>}</div>
        </li>)}
      </ol>
      {!visible.length && <p>沒有符合條件的紀錄。</p>}
      {visible.length>count && <button className="chip" onClick={()=>setCount(n=>n+60)}>再顯示 60 筆</button>}
    </>}
  </section>;
}
