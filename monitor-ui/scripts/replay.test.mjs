import assert from 'node:assert/strict';
import test from 'node:test';
import { frames, project } from '../src/replay.ts';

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
