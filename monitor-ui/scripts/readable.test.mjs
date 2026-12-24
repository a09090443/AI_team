import test from 'node:test';
import assert from 'node:assert/strict';
import {actorLabel, auditTitle, entryTitle, groupRoutine, level, shortenHashes, valueLabel} from '../src/readable.ts';

test('translate codes, Slack ids and hashes for display only', () => {
  assert.equal(actorLabel('U0BTYUL820H'), 'Slack 使用者（…820H）');
  assert.equal(actorLabel('build · system'), 'build · 系統');
  assert.equal(actorLabel('builder'), 'builder');
  const sha = '094d9f9bfeb906f37ebaca387c3a951600d2cf51d3f8826ac1c8e30b0faee88d';
  assert.equal(shortenHashes('固定配置版本 ' + sha), '固定配置版本 094d9f9bfe…');
  assert.equal(auditTitle('STATE_CHANGE', 'STAGE_RUNNING → AWAIT_HUMAN'), '狀態變更 · 執行中 → 等人處理');
  assert.equal(auditTitle('NEW_ACTION', 'x'), 'NEW_ACTION · x');
  assert.equal(valueLabel('kind', 'RISK'), '風險');
  assert.equal(valueLabel('text', 'RISK'), 'RISK');
  assert.equal(entryTitle({kind:'回報', title:'BLOCKED · 缺收據', data:{}}), '受阻 · 缺收據');
});

test('classify events by fixed codes and group consecutive routine ones', () => {
  const audit = (action, detail = '') => ({kind:'稽核', alert:false, data:{action, detail}});
  assert.equal(level({...audit('ERROR'), alert:true}), 'alert');
  assert.equal(level(audit('STATE_CHANGE', '固定配置版本 abc')), 'routine');
  assert.equal(level(audit('STATE_CHANGE', 'STAGE_RUNNING → AWAIT_HUMAN')), 'key');
  assert.equal(level(audit('RUNTIME_CALL')), 'routine');
  assert.equal(level(audit('RECEIVED')), 'key');
  assert.equal(level({kind:'模型', alert:false, data:{}}), 'routine');
  assert.equal(level({kind:'審核', alert:false, data:{}}), 'key');
  const groups = groupRoutine(['k1','r1','r2','k2','r3'], s => s[0] === 'r' ? 'routine' : 'key');
  assert.deepEqual(groups, [{item:'k1'}, {routine:['r1','r2']}, {item:'k2'}, {routine:['r3']}]);
});

test('rewrite fixed system formats only', () => {
  assert.equal(auditTitle('DISPATCH', '節點=build；角色=builder；原因=A2 退件；返工=第 2 次；目標=修正'), '總控派工 · 派給 builder 執行 build：A2 退件（返工：第 2 次）');
  assert.equal(auditTitle('RECOVERY', '決策監督 plan DISPATCH NEEDS_EVIDENCE NEEDS_EVIDENCE 請核對入口'), '恢復 · 決策監督 plan：要求補查（缺少獨立依據）：請核對入口');
  assert.equal(auditTitle('RECOVERY', '其他恢復說明'), '恢復 · 其他恢復說明');
});
