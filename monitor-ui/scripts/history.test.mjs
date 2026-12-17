import test from 'node:test';
import assert from 'node:assert/strict';
import {loadHistory, htmlReport} from '../src/history.ts';

const malicious='<img src=x onerror=alert(1)></pre><script>alert(1)</script>';
const task={id:'42',request:malicious,state:'COMPLETED',gaps:[],evidence:{receipts:{qa:malicious}},
  bounds:{audit:5011,attempt:70,execution:0},calls:[{call:'check-call-1',revision:'v1',node:'check',files:['input.json']}]};
test('only follow bounded cursors, keep retries and escape the offline report',async()=>{
  const data=await loadHistory('42',async path=>{
    if(path.endsWith('history'))return task;
    if(path.includes('/input/'))return {files:{'input.json':{recorded_at:'2026-01-01T05:00:00Z',problems:['missing']}},gaps:['prompt.md 缺少']};
    const url=new URL(path,'http://localhost');
    const n=Number(url.searchParams.get('until')),start=Number(url.searchParams.get('after'));
    return Array.from({length:Math.min(n-start,200)},(_,i)=>({id:start+i+1,detail:malicious,at:'2026-01-01T06:00:00Z'}));
  },new Map());
  assert.equal(data.entries.length,5082);
  assert.equal(data.entries[0].key,'check-call-1');
  assert.equal(data.entries[0].alert,true);
  assert.ok(data.gaps.some(s=>s.includes('prompt.md')));
  assert.equal(data.entries.filter(e=>e.kind==='回報').length,70);
  const html=htmlReport(data);
  assert.ok(html.includes('audit #5011') && html.includes('attempt #70'));
  assert.ok(!html.includes('<script>')&&!html.includes('<img')&&html.includes('&lt;script&gt;'));
});
test('reject non-advancing cursors; label unavailable sources',async()=>{
  await assert.rejects(loadHistory('42',async p=>p.endsWith('history')?task:[{id:0}],new Map()),/游標/);
  const h=await loadHistory('42',async p=>p.endsWith('history')?{...task,calls:[]}:[],new Map());
  assert.ok(h.gaps.includes('audit 未讀到上界 5011'));
});
