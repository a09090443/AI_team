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

function measure({id, start, end, waits, calls, stages, snapshots, qa = 'verification'}) {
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
  return {id, elapsedMs, activeMs, waitMs, agentMs, otherMs, agentDuringWaitMs:agentMs+otherMs-activeMs,
    tokens, missing, nodes, progress, peak, estimatedPeak, current:progress.at(-1).effective,
    tokensPerPoint:estimatedPeak ? tokens/estimatedPeak : null,
    secondsPerPoint:estimatedPeak ? activeMs/1000/estimatedPeak : null,
    tokensPerMinute:activeMs ? tokens*60000/activeMs : null};
}

const input = JSON.parse(readFileSync(process.argv[2] ?? 0, 'utf8').replace(/^\uFEFF/, ''));
console.log(JSON.stringify(input.map(measure), null, 2));
