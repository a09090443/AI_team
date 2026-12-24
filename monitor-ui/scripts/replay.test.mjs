import assert from 'node:assert/strict';
import test from 'node:test';
import { taskPlan } from '../src/taskPlan.ts';
import { assistedSteps, supportLabel, collaborators, replaySteps, callStats, eventKey, eventNode, frames, participants, project } from '../src/replay.ts';

const graph = { revision: 'v2', history: [], nodes: [{id:'compile'}, {id:'check'}] };
const at = i => new Date(i * 1000).toISOString();
const audit = (id, action, detail) => ({ id, at: at(id), actor: 'worker', action, detail });
const call = audit(2, 'RUNTIME_CALL', '節點=compile；配置=v2；輸入紀錄=manifest');
const report = { id: 1, at: at(3), node: 'check', report: { verdict: 'FAIL' } };

test('empty and backwards seeks do not inherit later findings', () => {
  assert.equal(project(graph, [], 0).last.size, 0);
  const events = frames([call, audit(4, 'ERROR', '節點=compile')], [report]);
  assert.equal(project(graph, events, 1).previous, 'compile');
  assert.equal(project(graph, events, 1).last.get('check').issue, '回報未通過');
  assert.equal(project(graph, events, 2).focus, undefined);
  assert.equal(project(graph, events, 0).last.has('check'), false);
  assert.equal(events[0].result, undefined);
});

test('migrated graphs only project matching revisions', () => {
  const events = frames([call, audit(4, 'RUNTIME_CALL', '節點=compile；配置=v1')], [report]);
  const snapshot = project({ ...graph, history: ['v1'] }, events, 2);
  assert.equal(snapshot.focus, undefined);
  assert.equal(snapshot.last.size, 1);
  assert.equal(snapshot.last.get('compile').id, 2);
});

test('first dispatch is not rework and blocked reports are independent events', () => {
  const order = reason => '節點=compile；角色=dev；原因=依計畫；返工=' + reason + '；目標=通過';
  const events = frames([audit(1,'DISPATCH',order('首次執行')), audit(4,'DISPATCH',order('補測'))],
    [{ ...report, report: { status: 'BLOCKED' } }]);
  assert.deepEqual(events.map(e => e.issue), [undefined, '受阻', '返工']);
  assert.equal(events[0].role, 'dev');
  assert.equal(project(graph, events, 2).previous, 'check');
});

const stage = (id, node, start, end, status = 'OK', config_revision = 'v2') => ({
  id, node, actor: node + '-agent', at: at(start), finished_at: end ? at(end) : null, status, config_revision
});

test('重播依起訖重建同時執行、返工和倒退，派工與單獨回報不會閃爍', () => {
  const stages = [stage(1, 'compile', 2, 5), stage(2, 'check', 4, 6), stage(3, 'compile', 7, null, 'RUNNING')];
  const events = frames([audit(1, 'DISPATCH', '節點=compile；角色=dev'), audit(8, 'STATE_CHANGE', '')], [report], stages);
  const active = i => [...project(graph, events, i, stages).running.keys()];
  assert.deepEqual(active(0), []);
  assert.deepEqual(active(2), ['compile']);
  assert.deepEqual(active(3), ['compile', 'check']);
  assert.deepEqual(active(4), ['check']);
  assert.deepEqual(active(5), []);
  assert.deepEqual(active(7), ['compile']);
  assert.deepEqual(active(1), ['compile']);
  assert.deepEqual(active(0), []);
});

test('歷史版本不借用其他版本的角色，跨批次可還原已開始的呼叫', () => {
  const stages = [stage(1, 'compile', 1, 5), stage(2, 'check', 2, 6, 'OK', 'v1')];
  const events = frames([audit(4, 'STATE_CHANGE', '')], [], stages, 3000, 5000);
  assert.deepEqual(events.map(e => e.action), ['STATE_CHANGE', 'STAGE_END']);
  const old = { ...graph, history: ['v1'], edges: [], nodes: graph.nodes.map(n => ({...n, role:n.id})) };
  const plan = taskPlan(old, {}, participants(old, events, stages));
  assert.deepEqual(plan.nodes.map(n => n.id), ['compile']);
  assert.equal(project(plan, events, 0, stages).running.get('compile'), 'compile-agent');
  assert.equal(project(plan, events, 1, stages).running.size, 0);
});

test('中斷缺少結束時間與不同版本的呼叫不會持續閃爍', () => {
  const stages = [stage(1, 'compile', 1, null, 'INTERRUPTED'), stage(2, 'check', 1, 8, 'OK', 'v1')];
  assert.equal(project(graph, frames([call], [], stages), 2, stages).running.size, 0);
});

test('事件定位只採用同版本節點，呼叫開始、結束和同號回報可分別選取', () => {
  const events = frames([], [report], [{ id: 1, actor: 'worker', node: 'check', config_revision: 'v2',
    at: at(1), finished_at: at(3), status: 'OK' }]);
  assert.equal(new Set(events.map(eventKey)).size, 3);
  assert.equal(eventNode(graph, events[0]).id, 'check');
  assert.equal(eventNode({ ...graph, revision: 'v3' }, events[0]), undefined);
  assert.equal(eventNode({ ...graph, history: ['v1'] }, events[2]), undefined);
  assert.equal(eventNode(graph, { actor: 'worker', detail: 'check' }), undefined);
});

test('倒退重播不帶入稍後完成的耗時、Token、其他角色與版本', () => {
  const first = { actor: 'packer', node: 'compile', config_revision: 'v2', at: at(1),
    finished_at: at(4), elapsed_ms: 2800, usage: [{input: 30, output: 12, read: 7}] };
  const calls = [first, { ...first, actor: 'audit' }, { ...first, config_revision: 'v1' },
    { ...first, at: at(5), finished_at: at(8), usage: [{ input: 81 }] }];
  const stats = i => callStats(calls, graph, 'compile', 'packer', Date.parse(at(i)));
  assert.equal(stats(8).finished, 2);
  assert.equal(stats(8).covered, 1);
  assert.equal(stats(8).tokens, 42);
  assert.equal(stats(4).elapsed, 2800);
  assert.equal(stats(2).elapsed, 1000);
  assert.equal(stats(2).tokens, 0);
  assert.equal(stats(0).last, undefined);
});

test('highlights group only ordinary events and preserve the full cursor', () => {
  const state = (id, to) => audit(id, 'STATE_CHANGE', 'STAGE_RUNNING → ' + to);
  const events = frames([audit(0,'RECOVERY',''), audit(1,'RECOVERY',''), call,
    state(3,'WAITING_QUOTA'), state(4,'AWAIT_PR_APPROVAL'), audit(5,'REJECTED',''),
    audit(6,'RECOVERY',''),state(7,'STAGE_RUNNING'),state(8,'COMPLETED')], []);
  const steps = replaySteps(graph, events);
  assert.deepEqual(steps.map(s => s.kind), ['system','system','agent','wait','wait','alert','system','system','done']);
  assert.deepEqual(steps.map(s => s.count), [2,1,1,1,1,1,2,1,1]);
  assert.equal(events.length, 9);
  assert.equal(project(graph, events, 1).focus, undefined);
  assert.equal(project(graph, events, 2).focus, 'compile');
});
test('failed calls and unmapped revisions are separate stops', () => {
  const events = frames([], [], [{id:1, node:'compile', actor:'dev', at:at(1), finished_at:at(2),
    config_revision:'v1', status:'ERROR'}]);
  assert.deepEqual(replaySteps(graph, events).map(s => s.kind), ['notice','alert']);
  assert.equal(project(graph,events,0).running.size,0);
});

test('協作依同版呼叫起訖並行、倒帶，不能覆寫主角色的工作狀態', () => {
  const support = { node:'compile', actor:'advisor', call_type:'CONSULT', config_revision:'v2',status:'OK' };
  const events = frames([], [], [{...support,id:1,at:at(1),finished_at:at(3)},
    {...support,id:2,at:at(2),finished_at:at(4)}]);
  assert.equal(collaborators(events).at(0).running,false);
  assert.equal(collaborators(events.slice(0,3)).at(0).event.id,2);
  assert.equal(collaborators(events.slice(0,3)).at(0).running,true);
  assert.equal(project(graph,events,1).last.size,0);
  assert.deepEqual(replaySteps(graph,events).map(x=>x.count),[1,1,1,1]);
  assert.equal(collaborators([]).length,0);
});
test('補證等協作呼叫只在進行中掛回所協助的步驟，標籤與 Slack 用語一致', () => {
  const evidence = { node:'implementation', actor:'tester', call_type:'EVIDENCE', config_revision:'v2', status:'OK' };
  const events = frames([], [], [{...evidence,id:1,at:at(1),finished_at:at(3)},
    {...evidence,id:2,actor:'rules',call_type:'UNKNOWN_KIND',node:'plan',at:at(2),finished_at:at(4)}]);
  const running = assistedSteps(collaborators(events.slice(0,2)));
  assert.deepEqual([...running], [['implementation',['獨立補證 · tester']],['plan',['UNKNOWN_KIND · rules']]]);
  assert.equal(assistedSteps(collaborators(events)).size,0);
  assert.deepEqual(['EVIDENCE','OBSERVER','RULES'].map(supportLabel),['獨立補證','獨立核對','實作前準備']);
});
test('派工失敗限系統固定前綴，不從 PM 摘要猜測派工', () => {
  const events = frames([audit(1,'REJECTED','節點 compile：自主派工未通過：檢核未通過'),
    audit(2,'REJECTED','摘要 節點 compile：自主派工未通過：舊紀錄')],
    [{...report,report:{route:'code',handoff:{role:'compiler'}}}]);
  assert.equal(events[0].rejectedFrom,'compile');
  assert.equal(events[1].rejectedFrom,undefined);
  assert.equal(events[2].proposed,'compiler');
  assert.equal(events[2].route,'code');
});
