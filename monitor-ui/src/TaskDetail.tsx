import { Robot } from './Robot';
import { Metrics } from './Metrics';
import { useState } from 'react';
import { formatTime, useApi, useRoster, useStream } from './api';
import type { TaskSummary } from './types';
import { StateBadge } from './ui';
import { HistoryTab } from './tabs/HistoryTab';
import { Timeline } from './tabs/Timeline';
import { Recovery, Acceptance } from './tabs/Trace';
import { GraphTab } from './tabs/GraphTab';
import { BriefTab } from './tabs/BriefTab';
import { PromptsTab } from './tabs/PromptsTab';
import { KnowledgeTab } from './tabs/KnowledgeTab';
import { MemoryTab } from './tabs/MemoryTab';
import { RoundTripsTab } from './tabs/RoundTripsTab';

export const TABS = [
  { id: 'timeline', label: '動態流程' },
  { id: 'history', label: '執行歷程' },
  { id: 'recovery', label: '自主排錯' },
  { id: 'acceptance', label: '需求驗收' },
  { id: 'graph', label: '工作圖' },
  { id: 'brief', label: '任務內容' },
  { id: 'prompts', label: '提示詞' },
  { id: 'memory', label: '記憶分層' },
  { id: 'knowledge', label: '專案知識' },
  { id: 'usage', label: '模型用量' },
  { id: 'roundtrips', label: '來回次數' },
] as const;
export type TabId = (typeof TABS)[number]['id'];

function ActiveAgents({ taskId, refresh }: { taskId: string; refresh: number }) {
  const { data, error } = useRoster(refresh);
  const calls = !error && data?.active.filter(call => call.taskId === taskId);
  return <div className="robot-strip">
    <a href={`#/task/${taskId}/graph`}>查看機器人工作圖 →</a>
    {error ? <span className="error">無法確認執行中的 Agent</span> : !calls ? '讀取呼叫中…'
      : calls.length === 0 ? '目前沒有執行中的配置式呼叫' : calls.map((call, index) =>
        <div key={index}>
          <Robot role={call.role} working />
          <span><strong>{call.role}</strong> · 執行中<br />{call.stage} · {call.runtime}</span>
        </div>)}
  </div>;
}

export function TaskDetail({ taskId, tab }: { taskId: string; tab: TabId }) {
  const [refresh, setRefresh] = useState(0);
  useStream((e) => e.taskId === taskId, () => setRefresh((n) => n + 1));
  const { data, error } = useApi<TaskSummary>(`/tasks/${taskId}`, refresh);
  const flow = data?.flow;

  return (
    <section>
      <a href="#/" className="back">← 任務列表</a>
      {error && <p className="error">讀取失敗：{error}</p>}
      {data && (
        <div className="summary">
          <div className="summary-head">
            <h1>#{data.task.id}</h1>
            <StateBadge state={data.task.state} />
            {flow?.activeNode && <span className="running">▶ 執行中：{flow.activeNode}</span>}
            {!flow?.activeNode && flow?.node && <span className="muted">目前節點：{flow.node}</span>}
            {flow?.dynamicPlan && <span className="tag">動態工作圖</span>}
            {flow?.dialogue && <span className="tag">對話</span>}
          </div>
          <p className="request-line">{data.task.request}</p>
          <div className="meta">
            {flow?.project && <span>專案 {flow.project}</span>}
            {flow?.revision && <span className="mono">配置 {flow.revision.slice(0, 12)}</span>}
            {flow && <span>轉換 {flow.transitions}／{flow.maxTransitions}</span>}
            <span>建立 {formatTime(data.task.createdAt)}</span>
            <span>更新 {formatTime(data.task.updatedAt)}</span>
            {flow?.continuationOf && <a href={`#/task/${flow.continuationOf}`}>承接自 #{flow.continuationOf}</a>}
            {flow?.successor && <a href={`#/task/${flow.successor}`}>已承接為 #{flow.successor}</a>}
            {flow?.prUrl && <a href={flow.prUrl} target="_blank" rel="noreferrer">PR</a>}
          </div>
          {flow?.lastBlockReason && data.task.state === 'AWAIT_HUMAN' && (
            <details className="block-reason">
              <summary>停下原因</summary>
              <pre>{flow.lastBlockReason}</pre>
            </details>
          )}
          {data.task.failureReason && <p className="error">失敗原因：{data.task.failureReason}</p>}
        </div>
      )}
      <nav className="tabs">
        {TABS.map((t) => (
          <a key={t.id} href={`#/task/${taskId}/${t.id}`} className={t.id === tab ? 'tab active' : 'tab'}>
            {t.label}
          </a>
        ))}
      </nav>
      <div className="tab-body">
        {tab === 'history' && <HistoryTab key={taskId} taskId={taskId} refresh={refresh} />}
        {tab === 'recovery' && <Recovery taskId={taskId} refresh={refresh} />}
        {tab === 'acceptance' && <Acceptance taskId={taskId} refresh={refresh} />}
        {tab === 'timeline' && flow && <ActiveAgents taskId={taskId} refresh={refresh} />}
        {tab === 'timeline' && <Timeline taskId={taskId} refresh={refresh} />}
        {tab === 'graph' && <GraphTab key={taskId} taskId={taskId} refresh={refresh} />}
        {tab === 'brief' && <BriefTab taskId={taskId} refresh={refresh} />}
        {tab === 'prompts' && <PromptsTab taskId={taskId} refresh={refresh} />}
        {tab === 'knowledge' && <KnowledgeTab key={taskId} taskId={taskId} refresh={refresh} />}
        {tab === 'memory' && <MemoryTab taskId={taskId} refresh={refresh} />}
        {tab === 'usage' && <Metrics key={taskId} taskId={taskId} refresh={refresh} />}
        {tab === 'roundtrips' && <RoundTripsTab taskId={taskId} refresh={refresh} />}
      </div>
    </section>
  );
}
