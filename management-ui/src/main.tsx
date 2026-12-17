import React,{useState,useEffect,useMemo} from 'react'
import {createRoot} from 'react-dom/client'
import './style.css'

type Instance={host:string,id:string,name:string,generation:string,state:string,mode:string,engine:string,
 size_bytes:number,last_seen:number,actions:string[],service:string,version:string}
type Job={id:string,instance_id:string,actor:string,action:string,status:string,updated:number,receipt:string}
type View={role:string,user:string,time:number,instances:Instance[],jobs:Job[]}
const titles:Record<string,string>={check:'完整性檢查',backup:'立即備份',verify:'驗證最新備份',restore:'隔離還原最新備份',restart:'重啟服務'}
const labels:Record<string,string>={ONLINE:'已連線',STALE:'回報延遲',OFFLINE:'離線',STOPPED:'已停止',RUNNING:'執行中',UNKNOWN:'待查核',QUEUED:'排隊中',OFFERED:'等待確認',STARTED:'執行中',CANCELLED:'已取消',EXPIRED:'已過期',OK:'已完成',FAILED:'失敗'}
const clock=(t:number)=>new Date(t*1000).toLocaleString('zh-TW',{hour12:false})
const size=(n:number)=>n<0?'無資料':n<1048576?(n/1024).toFixed(1)+' KiB':(n/1048576).toFixed(1)+' MiB'
function Badge({value}:{value:string}){return <span className={'badge '+value}>{labels[value]||value}</span>}
function App(){
 const [key,login]=useState(''),[view,show]=useState<View>(),[error,fail]=useState(''),[tab,change]=useState(0)
 const [filter,search]=useState(''),[host,setHost]=useState(''),[state,setState]=useState('')
 const [action,setAction]=useState('check'),[chosen,choose]=useState<Record<string,string>>({})
 const [busy,wait]=useState(false),[online,connected]=useState(false),[notice,report]=useState('')
 async function api(path:string,body?:object,token=key,signal?:AbortSignal){
  const res=await fetch('/api/'+path,{signal,method:body?'POST':'GET',headers:{Authorization:'Bearer '+token,'Content-Type':'application/json'},body:body?JSON.stringify(body):undefined})
  if(res.status===403){if(token===key){login('');show(undefined)}throw Error('授權無效或操作範圍已變更，請重新登入。')}
  if(!res.ok)throw Error('管理中心無法完成請求，請查看維運紀錄。')
  return res
 }
 async function refresh(token=key,signal?:AbortSignal){
  const next:View=await (await api('overview',undefined,token,signal)).json()
  if(signal?.aborted)return
  show(next);connected(true);fail('')
  choose(old=>Object.fromEntries(next.instances.filter(i=>old[i.id]===i.generation).map(i=>[i.id,i.generation])))
 }
 useEffect(()=>{
  if(!key)return
  const ctrl=new AbortController()
  async function stream(){
   while(!ctrl.signal.aborted){
    try{
     const reader=(await api('events',undefined,key,ctrl.signal)).body!.getReader()
     while(!(await reader.read()).done)await refresh(key,ctrl.signal)
    }catch(e){if(!ctrl.signal.aborted){connected(false);fail('連線中斷，顯示上次讀取結果。正在重新連線。')}}
    await new Promise(r=>setTimeout(r,1500))
   }
  }
  stream()
  return ()=>ctrl.abort()
 },[key])
 const rows=view?.instances||[],hosts=Array.from(new Set(rows.map(i=>i.host))).sort()
 const shown=rows.filter(i=>(!host||i.host===host)&&(!state||i.state===state)&&
  (i.name+' '+i.id+' '+i.host).toLowerCase().includes(filter.trim().toLowerCase()))
 const eligible=shown.filter(i=>i.actions.includes(action))
 const selected=eligible.filter(i=>chosen[i.id]===i.generation)
 const targets=Object.fromEntries(selected.map(i=>[i.id,i.generation]))
 const requestId=useMemo(()=>crypto.randomUUID(),[action,JSON.stringify(targets),notice])
 async function submit(i?:Instance){
  if(!online||busy)return
  const msg=i?'解除 '+i.host+' / '+i.name+' 的納管並撤銷憑證？不會刪除任務。':
      titles[action]+' · '+selected.map(x=>x.host+' / '+x.name+' ('+x.id+')').join('、')+'？'
  if(!confirm(msg))return
  wait(true)
  try{
   await api(i?'revoke':'jobs',i?{id:i.id,generation:i.generation}:{action,requestId,targets})
   report(i?'已解除納管，舊憑證已撤銷。':'已送出 '+selected.length+' 筆工作，請查看維運紀錄。')
   choose({});await refresh()
   if(!i)change(1)
  }catch(e){fail((e as Error).message)}finally{wait(false)}
 }
 if(!view||!key)return <main className="login"><form onSubmit={async e=>{
  e.preventDefault();const token=String(new FormData(e.currentTarget).get('token')).trim()
  try{await refresh(token);login(token)}catch(e){fail((e as Error).message)}
 }}><strong className="mark">AI</strong><h1>統一管理中心</h1><p>登入後查看已授權的主機與實例。</p><label>個人管理金鑰<input name="token" type="password" autoComplete="off" required/></label><button className="primary">登入</button><p role="alert">{error}</p></form></main>
 const up=rows.filter(i=>i.state==='ONLINE').length
 return <>
 <header><div><strong className="mark">AI</strong><b>Team</b><span>統一管理中心</span><small className="right">{view.user} ・ {view.role}</small><button onClick={()=>location.reload()}>登出</button></div></header>
 <main>
 <nav>{['實例總覽','維運紀錄'].map((label,n)=><button key={n} className={tab===n?'active':''} onClick={()=>{change(n);report('')}}>{label}</button>)}
 <small className="right">{online?'● 已同步':'○ 已離線'}　{clock(view.time)}</small></nav>
 {error&&<p role="alert">{error}</p>}{notice&&<p role="status">{notice}</p>}
 {tab===0?<><h1>實例總覽</h1>
 <section>{[['主機',hosts.length],['可見實例',rows.length],['Agent 已連線',up],['僅限監控',rows.filter(i=>i.mode==='monitor').length]].map(([s,n])=><article key={s}><small>{s}</small><strong>{n}</strong></article>)}</section>
 <div className="tools"><input aria-label="搜尋" placeholder="搜尋主機、實例名稱或 ID" value={filter} onChange={e=>search(e.target.value)}/>
 <select aria-label="主機" value={host} onChange={e=>setHost(e.target.value)}><option value="">全部主機</option>{hosts.map(h=><option key={h}>{h}</option>)}</select>
 <select aria-label="連線狀態" value={state} onChange={e=>setState(e.target.value)}><option value="">所有狀態</option>{['ONLINE','STALE','OFFLINE','STOPPED'].map(s=><option key={s} value={s}>{labels[s]}</option>)}</select></div>
 {view.role!=='viewer'&&<div className="tools batch">
 <select aria-label="操作" value={action} onChange={e=>{setAction(e.target.value);choose({})}}>{Object.entries(titles).map(([k,v])=><option key={k} value={k}>{v}</option>)}</select>
 <button disabled={!eligible.length} onClick={()=>choose(selected.length===eligible.length?{}:Object.fromEntries(eligible.map(i=>[i.id,i.generation])))}>{selected.length&&selected.length===eligible.length?'清除選取':'選取可操作實例'}</button>
 <button className="primary right" disabled={busy||!online||!selected.length} onClick={()=>submit()}>執行所選工作（{selected.length}）</button></div>}
 {!shown.length&&<article>沒有符合條件的實例。請確認 Agent 已完成登錄及目前的授權範圍。</article>}
 {hosts.map(h=>{
 const group=shown.filter(i=>i.host===h)
 return group.length?<article className="group" key={h}><h2>{h}<small>{group.length} 個實例</small></h2>{group.map(i=>
 <div className="item" key={i.id}>
 <label><input aria-label={'選取 '+i.id} type="checkbox" checked={selected.includes(i)} disabled={!eligible.includes(i)||!online}
 onChange={e=>choose({...chosen,[i.id]:e.target.checked?i.generation:''})}/><span><b>{i.name}</b><small>{i.id}</small></span></label>
 <div><Badge value={i.state}/><small>{i.mode==='monitor'?'僅限監控':'集中管理'}</small></div>
 <div>{i.engine==='postgresql'?'PostgreSQL':i.engine==='sqlite'?'SQLite':'未知'}<small>{size(i.size_bytes)}</small></div>
 <div>服務 {labels[i.service]}<small>版本 {i.version==='unknown'?'未知':i.version.slice(0,8)}</small></div>
 <div><small>最後回報</small>{clock(i.last_seen)}</div>
 {view.role==='admin'&&<button className="danger" disabled={busy||!online} onClick={()=>submit(i)}>解除納管</button>}
 </div>)}</article>:null})}</>:<>
 <h1>維運紀錄</h1><p>每個實例最近 30 筆，合計最多 100 筆。待查核的工作不會自動重做。</p>
 <article className="group">{!view.jobs.length&&<p>目前沒有維運工作。</p>}{view.jobs.map(j=><div className="job" key={j.id}>
 <div><b>{titles[j.action]}</b><small>{j.instance_id} ・ {j.actor}</small></div><Badge value={j.status}/><div>{clock(j.updated)}</div>
 <div><small>{j.id}</small><code>{j.receipt||'等待執行收據'}</code></div></div>)}</article></>}
 </main></>
}
createRoot(document.getElementById('root')!).render(<React.StrictMode><App/></React.StrictMode>)
