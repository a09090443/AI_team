import test from 'node:test';
import assert from 'node:assert/strict';
import { taskPlan } from '../src/taskPlan.ts';

const step = (id, fields = {}) => ({ id, role: id, status: 'READY', ...fields });
const edge = (from, to, type = 'next') => ({ from, to, type });
const ids = graph => graph.nodes.map(node => node.id);

test('固定流程只沿目前的確定路線展開，保留已執行與尚未開始的角色', () => {
  const graph = {
    current: 'build', activeNode: 'build',
    nodes: [step('plan', { visits: 1 }), step('design'), step('build', { status: 'RUNNING' }),
      step('verify'), step('triage'), step('approval', { role: null })],
    edges: [edge('plan', 'design', 'route'), edge('plan', 'build', 'route'), edge('build', 'verify'),
      edge('build', 'triage', 'blocked'), edge('verify', 'approval'), edge('approval', 'end')],
    terminals: ['end'],
  };
  const plan = taskPlan(graph, {});
  assert.deepEqual(ids(plan), ['plan', 'build', 'verify']);
  assert.deepEqual(plan.edges, [graph.edges[1], graph.edges[2]]);
  assert.deepEqual(plan.terminals, []);
  assert.equal(graph.nodes.length, 6);
  assert.deepEqual(ids(taskPlan({ ...graph, current: 'plan', activeNode: null,
    nodes: [step('plan'), step('build'), step('design')] }, {})), ['plan']);
});

test('動態計畫只納入本次工作項、有效派工與工作單，改派不沿用原角色模型', () => {
  const graph = { current: 'survey', nodes: [step('survey'), step('unused'), step('report'),
    step('check', { model: 'old', runtime: 'old' }), step('edit', { workOrder: { role: 'editor' } })],
    edges: [edge('survey', 'unused'), edge('survey', 'report', 'depends')] };
  const plan = taskPlan(graph, { workPlan: { items: [{ id: 'report' }] }, assignments: { check: { role: 'reviewer' } } });
  assert.deepEqual(plan.nodes.map(n => n.role), ['survey', 'report', 'reviewer', 'editor']);
  assert.equal(plan.nodes[2].model, null);
  assert.equal(plan.nodes[2].runtime, null);
  assert.deepEqual(plan.edges, [graph.edges[1]]);
});
