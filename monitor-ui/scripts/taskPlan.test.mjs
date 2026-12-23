import test from 'node:test';
import assert from 'node:assert/strict';
import { adoptUserNodes, nodeHasDimensions } from '@xyflow/system';
import { fixedNodeSize, runningSteps, taskPlan } from '../src/taskPlan.ts';

test('固定尺寸節點在狀態刷新後仍可見並保留首次量測的連線端點', () => {
  for (const [width, height] of [[190, 200], [190, 74], [90, 40]]) {
    const lookup = new Map();
    const refresh = label => adoptUserNodes([{
      id: 'task', position: { x: 0, y: 0 }, data: { label }, ...fixedNodeSize(width, height),
    }], lookup, new Map());
    refresh('待確認');
    const bounds = { source: [{ x: width, y: height / 2 }], target: [] };
    lookup.get('task').internals.handleBounds = bounds;
    refresh('執行中');
    const node = lookup.get('task');
    assert.ok(nodeHasDimensions(node));
    assert.deepEqual(node.measured, { width, height });
    assert.deepEqual(node.internals.handleBounds, bounds);
  }
});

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

test('呼叫依任務、步驟與改派後角色比對，支援平行與舊收據上的返工', () => {
  const graph = { nodes: [step('build', { status: 'DONE', hasReceipt: true }),
    step('check', { status: 'RUNNING' }), step('other', { role: 'audit' })], edges: [] };
  const { nodes } = taskPlan(graph, { assignments: { build: { role: 'packer' }, other: { role: 'audit' } } });
  const call = (stage, role, taskId = '1') => ({ taskId, stage, role });
  assert.deepEqual([...runningSteps('1', nodes, [call('check', 'check', '2'), call('build', 'build'),
    call('check', 'audit'), call('unknown', 'packer')])], []);
  assert.deepEqual([...runningSteps('1', nodes, [call('build', 'packer'), call('other', 'audit')])], ['build', 'other']);
  assert.equal(runningSteps('1', nodes, []).size, 0);
});

test('依結構化提案展開，失敗、重送、改派與倒帶互不污染', () => {
  const graph = { entry:'collect', current:'collect', revision:'a', history:[],
    nodes:[step('collect'),step('outline'),step('write'),step('edit'),step('publish'),step('other')],
    edges:[{...edge('collect','outline','route'), label:'article'}, {...edge('collect','other','route'),label:'skip'},
      {...edge('outline','write','route'),label:'ok'}, edge('outline','human','route'), edge('write','edit'),
      edge('edit','publish','route'), edge('edit','other','route')] };
  const report = { id:1, action:'REPORT', node:'collect', proposed:'author', route:'article' };
  const failed = { action:'REJECTED', rejectedFrom:'collect', detail:'拒絕' };
  const brief = { assignments:{ outline:{role:'editor'} } };
  const play = (...events) => taskPlan(graph, brief, undefined, events, true);
  assert.deepEqual(ids(play()), ['collect']);
  assert.deepEqual(ids(play(report)), ['collect','outline','write','edit']);
  assert.equal(play(report).nodes[1].role,'author');
  assert.equal(play(report,failed).nodes[1].outlook,'派工失敗');
  assert.equal(play(report,failed,{action:'STAGE_START',node:'collect'}).nodes[1].outlook,'已規劃');
  assert.equal(play(report,failed,{action:'DISPATCH',node:'outline',role:'editor'}).nodes[1].outlook,'已派工');
  assert.equal(taskPlan(graph,brief,undefined,[report,failed]).nodes[1].role,'editor');
  assert.deepEqual(ids(play({...report,route:'skip'})),['collect','other']);
  assert.deepEqual(ids(play({...report,revision:'other'})),['collect']);
  assert.deepEqual(ids(play({...report,route:undefined,detail:'article → outline'})),['collect']);
  assert.equal(play(report,{action:'STATE_CHANGE',detail:'STAGE_RUNNING → AWAIT_PR_APPROVAL'}).nodes[0].outlook,'等待核准');
});
