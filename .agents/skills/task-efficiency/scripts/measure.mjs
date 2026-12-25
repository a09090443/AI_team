import { readFileSync } from 'node:fs';
import assert from 'node:assert/strict';

function instant(s) {
  assert(typeof s === 'string' && /(Z|[+-]\d\d:\d\d)$/.test(s) && Number.isFinite(Date.parse(s)), '需要含時區的 ISO 時間');
  return Date.parse(s);
}

function union(intervals) {
  let end = -Infinity, total = 0;
  for (const [a, b] of intervals.slice().sort((x,y) => x[0]-y[0])) {
    total += Math.max(0, b - Math.max(a, end));
    end = Math.max(end, b);
  }
  return total;
}

// One transition may have several audit records. Count the transition once.
function countReturns(returns) {
  if (returns == null) return {count:null, complete:false};
  const {complete, events} = returns;
  assert(typeof complete === 'boolean' && Array.isArray(events));
  const unique = new Map(), bySource = Object.create(null), byDestination = Object.create(null);
  for (const {key, source, destination, evidence} of events) {
    assert([key, source, destination, evidence].every(v => typeof v === 'string' && v.trim()),
      '退回需附轉移識別、來源、去向與稽核依據');
    const prior = unique.get(key);
    if (prior) {
      assert(prior.source === source && prior.destination === destination, '同次退回的路徑矛盾');
      if (!prior.evidence.includes(evidence)) prior.evidence.push(evidence);
      continue;
    }
    unique.set(key, {key, source, destination, evidence:[evidence]});
    bySource[source] = (bySource[source] ?? 0) + 1;
    byDestination[destination] = (byDestination[destination] ?? 0) + 1;
  }
  return {count:unique.size, complete, bySource, byDestination, events:[...unique.values()]};
}

// Use verified execution IDs, not every call that happens to overlap a return.
function reworkCosts(errorReturns, rounds, calls, waiting, range) {
  const index = new Map(calls.map(c => [c[0],c]));
  const used = new Set(), rows = [], periods = [], reruns = [];
  const keys = new Set(errorReturns.events?.map(e => e.key));
  assert(Array.isArray(rounds));
  const active = intervals => union([...waiting,...intervals]) - union(waiting);
  function cost(intervals, ids) {
    const elapsedMs = union(intervals), activeMs = active(intervals);
    const selected = ids.map(id => index.get(id));
    const missing = selected.filter(c => c[4] === null).length;
    const knownTokens = selected.reduce((sum,c) => sum + (c[4] ?? 0),0);
    return {elapsedMs, activeMs, waitMs:elapsedMs-activeMs, knownTokens, missing,
      tokens:missing ? null : knownTokens, calls:ids.length};
  }
  const rerunIds = [];
  for (const {key,at,restart,until,outcome,callIds} of rounds) {
    assert(keys.delete(key), '返工缺少對應退回或重複歸屬');
    assert(typeof outcome === 'string' && outcome.trim() && Array.isArray(callIds));
    const interval = range(at,until), [a,b] = interval;
    const split = restart === null ? b : range(restart,until)[0];
    assert(a <= split, '重跑早於退回');
    const before = [], after = [];
    for (const id of callIds) {
      assert(index.has(id) && !used.has(id), '返工呼叫不存在或重複計費');
      used.add(id);
      const [,,start,end] = index.get(id);
      const x = instant(start), y = instant(end);
      assert(a <= x && y <= b && !(x < split && y > split), '呼叫跨越返工邊界，請核對原始收據');
      (restart === null || x < split ? before : after).push(id);
    }
    periods.push(interval);
    if (restart !== null) reruns.push([split,b]);
    rerunIds.push(...after);
    rows.push({key,at,restart,until,outcome,callIds,
      routing:cost([[a,split]],before), rerun:restart === null ? null : cost([[split,b]],after),
      total:cost([interval],callIds)});
  }
  rows.sort((x,y) => instant(x.at)-instant(y.at));
  const complete = errorReturns.complete && !keys.size;
  const measured = rows.length || complete;
  return {complete, unmeasured:[...keys], rows,
    rerunCount:measured ? reruns.length : null,
    rerun:measured ? cost(reruns,rerunIds) : null,
    total:measured ? cost(periods,[...used]) : null};
}

function measure({id, returns, rounds = [], start, end, waits, calls, stages, snapshots, qa = 'verification'}) {
  const first = instant(start), last = instant(end);
  assert(last >= first && stages.length && new Set(stages).size === stages.length && snapshots.length);
  function range(a,b) {
    const x = instant(a), y = instant(b);
    assert(first <= x && x <= y && y <= last, '時間區間超出觀測範圍');
    return [x,y];
  }
  const waiting = waits.map(pair => range(...pair));
  const waitMs = union(waiting), elapsedMs = last-first, activeMs = elapsedMs-waitMs;
  const spans = [], seen = new Set(), nodes = Object.create(null);
  let tokens = 0, missing = 0;
  for (const [key,node,a,b,count] of calls) {
    assert(key && node && !seen.has(key), '呼叫缺識別或重複');
    seen.add(key);
    const [x,y] = range(a,b);
    spans.push([x,y]);
    const row = nodes[node] ??= {calls:0, tokens:0, missing:0, callMs:0};
    row.calls++;
    row.callMs += y-x;
    if (count === null) { row.missing++; missing++; }
    else {
      assert(Number.isSafeInteger(count) && count >= 0);
      tokens += count;
      row.tokens += count;
    }
  }
  const progress = snapshots.map(({valid,pass,total}) => {
    assert(new Set(valid).size === valid.length && valid.every(s => stages.includes(s)));
    let fraction = 0;
    if (pass != null || total != null) {
      assert(stages.includes(qa) && !valid.includes(qa) && Number.isInteger(pass) &&
        Number.isInteger(total) && total>0 && pass>=0 && pass<=total);
      fraction = pass/total;
    }
    return {effective:100*valid.length/stages.length, estimated:100*(valid.length+fraction)/stages.length};
  });
  const peak = Math.max(...progress.map(s => s.effective));
  const estimatedPeak = Math.max(...progress.map(s => s.estimated));
  const agentMs = union(spans);
  const otherMs = elapsedMs - union([...spans,...waiting]);
  const errorReturns = countReturns(returns);
  const rework = reworkCosts(errorReturns, rounds, calls, waiting, range);
  return {id, errorReturns, rework, elapsedMs, activeMs, waitMs, agentMs, otherMs, agentDuringWaitMs:agentMs+otherMs-activeMs,
    tokens, missing, nodes, progress, peak, estimatedPeak, current:progress.at(-1).effective,
    tokensPerPoint:estimatedPeak ? tokens/estimatedPeak : null,
    secondsPerPoint:estimatedPeak ? activeMs/1000/estimatedPeak : null,
    tokensPerMinute:activeMs ? tokens*60000/activeMs : null};
}

const input = JSON.parse(readFileSync(process.argv[2] ?? 0, 'utf8').replace(/^\uFEFF/, ''));
console.log(JSON.stringify(input.map(measure), null, 2));
