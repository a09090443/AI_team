/**
 * 監控頁的「可讀化」規則：把程式代碼、欄位名與雜湊值轉成一般人看得懂的文字，並把事件分成三級。
 * 只改顯示，不改資料；原始值一律保留在 title 與「原始資料」中，方便核對。
 * 規則只依固定代碼與資料形狀判斷，不從角色的自然語言推斷結論。
 */

export const STATE_LABEL: Record<string, string> = {
  QUEUED: '排隊中', WAITING_QUOTA: '等額度', RESUME_QUEUED: '續跑排隊', TRIAGE_QUEUED: '分流排隊',
  AWAIT_PR_APPROVAL: '等 PR 核准', AWAIT_HUMAN: '等人處理', PM_TRIAGE_RUNNING: '分流中', DIRECT_RUNNING: '對話中',
  STAGE_RUNNING: '執行中', PUBLISH_RUNNING: '發布中', COMPLETED: '已完成', PR_CREATED: '已開 PR', ABORTED: '已中止', FAILED: '失敗',
};

/** 稽核事件代碼（AuditLog 與各流程的 action 常數）。 */
export const ACTION_LABEL: Record<string, string> = {
  SUPPORT_START: '協作開始', SUPPORT_END: '協作結束', STAGE_START: '階段呼叫開始', STAGE_END: '階段呼叫結束',
  REPORT: '階段回報', RECEIVED: '收到需求', STATE_CHANGE: '狀態變更', RUNTIME_CALL: '呼叫 agent', DISPATCH: '總控派工',
  BUTTON: '按鈕操作', ERROR: '錯誤', REJECTED: '退回', RECOVERY: '恢復', TOOL_DENIED: '工具被拒', OWNER_CLOSE: '負責人結案',
  CONFIG_APPROVE: '核准配置', CONFIG_UPDATE: '更新配置', GRAPH_APPROVE: '核准流程圖', PLAN: '計畫', PUBLISH: '發布',
  RESUME: '續跑', RESTORE: '還原', RECOVER: '恢復', REMEDIATE: '補救', SUPPLEMENT: '真人補充', SUCCESSOR: '後續任務',
  PR_FEEDBACK: 'PR 意見', SCRIPT_PIN: '釘選腳本', SCRIPT_PIN_DIFF: '腳本版本差異', ISSUE_DECISION: '問題裁定',
  BRANCH_DECIDED: '選定分支', BRANCH_LEGACY: '舊版分支', DECISION: '決策', REQUIREMENT: '需求', EXTEND: '延長', STATUS: '狀態',
  LEARNING_CHECK: '經驗檢查',
};

/** 常見列舉值：狀態、結論、看板類型。未列入的值原樣顯示。 */
export const VALUE_LABEL: Record<string, string> = {
  ...STATE_LABEL,
  PASS: '通過', FAIL: '未通過', FAILED: '失敗', ERROR: '錯誤', BLOCKED: '受阻', DONE: '完成', SUCCESS: '成功',
  PENDING: '待處理', PARTIAL: '部分完成', SKIPPED: '略過', TIMEOUT: '逾時', EXHAUSTED: '額度用盡',
  VERIFIED: '已查證', UNVERIFIED: '未查證', NEEDS_EVIDENCE: '要求補查', ALIGNED: '未提出異議', DRIFTING: '要求修正',
  REJECT: '退件', REJECTED: '退件', APPROVED: '已核准', ADVICE: '建議', DISPUTE: '提出異議', TOOL_DENIED: '工具被拒',
  OPEN: '未解決', RESOLVED: '已解決', SUPERSEDED: '已取代', CLOSED: '已關閉',
  DECISION: '決議', ASSUMPTION: '假設', QUESTION: '待答問題', RISK: '風險', NOTE: '備註',
};

/** 決策監督的疑點類型（LiveSupervisor.Concern）。 */
const CONCERN_LABEL: Record<string, string> = {
  ROLE: '角色與交付物可能不符', COVERAGE: '驗收可能缺漏', REPEAT: '可能重複失敗', CONTRACT: '規則或收據可能矛盾',
  ALTERNATIVE: '可能有授權內的替代方案', NEEDS_EVIDENCE: '缺少獨立依據', UNAVAILABLE: '未完成監督', EXHAUSTED: '未取得複核額度', OTHER: '其他',
};

/** 欄位名稱。未列入的欄位顯示原名。 */
export const FIELD_LABEL: Record<string, string> = {
  id: '編號', at: '時間', actor: '執行者', action: '事件', detail: '內容', cost_usd: '費用（美元）',
  kind: '類型', text: '內容', to: '對象', refs: '參照', author: '作者', node: '節點', role: '角色', status: '狀態',
  resolution: '處理結果', supersededBy: '取代者', origin: '來源', source: '來源', reason: '原因', instruction: '指示',
  summary: '摘要', verdict: '結論', result: '結果', state: '狀態', findings: '發現', evidence: '證據', checks: '逐項核對',
  objective: '目標', deliverables: '交付物', completionCriteria: '完成判準', acceptanceIds: '驗收項目', acceptance_ids: '驗收項目',
  issuer: '核發者', rework: '返工', head: '版本', revision: '版本', requested_model: '指定模型', model: '模型', runtime: 'Runtime',
  elapsed_ms: '耗時（毫秒）', call_type: '呼叫類型', execution_status: '執行狀態', recorded_at: '記錄時間', problems: '輸入問題',
  question: '問題', answer: '回答', from: '提問者', reviewer: '審核者', gap: '缺口', createdAt: '建立時間', completedAt: '完成時間',
  changedFiles: '變更檔案', depends_on: '依賴', final_goal: '最終目標', items: '工作項', mode: '模式', gate: '閘門',
  sessionId: 'Session', planRevision: '計畫版本', report: '報告', expected: '預期', actual: '實際',
  changed_files: '變更檔案', updatedAt: '更新時間', requester: '提出者',
  activeNode: '執行中節點', lastBlockReason: '最近阻礙', baselineRevision: '需求版本', comparisonBase: '比對基準',
  requirementReviews: '需求審核', requirementSeal: '需求封存', assignmentHistory: '歷次派工', automaticHandoffs: '自動交接',
  workOrders: '工作單', consultations: '角色諮詢', planApprovals: '計畫核准', issueInventory: '問題清單', issueEvidence: '問題查核',
  blockedFindings: '受阻證據', heads: '各階段版本', verificationHistory: '驗證歷史', independentEvidence: '獨立驗證收據',
  receipts: '各階段留存結果', escalationHistory: '監督與異議', visits: '節點到訪', approvalHead: '核准版本',
  publishedHead: '發布版本', prUrl: 'PR', continuationOf: '承接自', successor: '後續任務', workPlan: '工作計畫',
  documentReviewTrace: '文件審查',
};

/** 顯示成台北時間的欄位。 */
export const TIME_FIELDS = new Set(['at', 'recorded_at', 'createdAt', 'completedAt', 'updatedAt', 'captured', 'created', 'updated']);

/** 顯示用時會翻譯值的欄位。 */
const ENUM_FIELDS = new Set(['status', 'kind', 'verdict', 'result', 'state', 'execution_status', 'action']);

const SLACK_ID = /^[UWB][A-Z0-9]{8,}$/;
export function actorLabel(actor: string | undefined | null): string {
  if (!actor) return '';
  return actor.split(' · ').map(part => part === 'system' ? '系統'
    : SLACK_ID.test(part) ? 'Slack 使用者（…' + part.slice(-4) + '）' : part).join(' · ');
}

/** 40 碼以上的十六進位雜湊（git commit、SHA-256）縮成前 10 碼；完整值仍在原始資料。 */
const HASH = /\b[0-9a-f]{40,64}\b/g;
export const shortenHashes = (text: string) => text.replace(HASH, h => h.slice(0, 10) + '…');

export const fieldLabel = (key: string) => FIELD_LABEL[key] ?? key;
export function valueLabel(key: string, value: string): string {
  return ENUM_FIELDS.has(key) ? (key === 'action' ? ACTION_LABEL[value] : VALUE_LABEL[value]) ?? value : value;
}

/** 稽核事件的一行說明：事件代碼翻成中文，狀態轉換改用中文狀態名。 */
export function auditTitle(action: string | undefined, detail: string | undefined): string {
  const label = action ? ACTION_LABEL[action] ?? action : '';
  let text = detail ?? '';
  const transition = action === 'STATE_CHANGE' && /^([A-Z_]+) → ([A-Z_]+)$/.exec(text);
  if (transition) text = (STATE_LABEL[transition[1]] ?? transition[1]) + ' → ' + (STATE_LABEL[transition[2]] ?? transition[2]);
  // 以下兩種是系統自己寫的固定格式（FlowEngine 派工、決策監督），不是角色文字。
  if (action === 'DISPATCH' && text.startsWith('節點=')) {
    const f = Object.fromEntries(text.split('；').map(p => [p.slice(0, p.indexOf('=')), p.slice(p.indexOf('=') + 1)]));
    if (f['角色']) text = `派給 ${f['角色']} 執行 ${f['節點']}` + (f['原因'] ? '：' + f['原因'] : '')
      + (f['返工'] && f['返工'] !== '首次執行' ? '（返工：' + f['返工'] + '）' : '');
  }
  // 決策監督格式：節點 優先級 結論 疑點 證據（LiveSupervisor）。
  const review = action === 'RECOVERY' && /^決策監督 (\S+) (\S+) (ALIGNED|DRIFTING|NEEDS_EVIDENCE)(?: (\S+))?(?:\s+(.*))?$/s.exec(text);
  if (review) text = `決策監督 ${review[1]}：${VALUE_LABEL[review[3]]}`
    + (review[4] && CONCERN_LABEL[review[4]] ? '（' + CONCERN_LABEL[review[4]] + '）' : review[4] ? ' ' + review[4] : '')
    + (review[5] ? '：' + review[5] : '');
  return shortenHashes([label, text].filter(Boolean).join(' · '));
}

/**
 * 事件分級。
 * alert：異常、退件、受阻（沿用歷程原本的 alert 判斷）。
 * routine：例行系統事件，預設收合。只認固定代碼，不看內文。
 * key：其餘都是重點事件。
 */
export type Level = 'alert' | 'key' | 'routine';
const ROUTINE_ACTIONS = new Set(['RUNTIME_CALL', 'STAGE_START', 'STAGE_END', 'SUPPORT_START', 'SUPPORT_END', 'SCRIPT_PIN', 'LEARNING_CHECK']);
const KEY_STATES = new Set(['AWAIT_HUMAN', 'AWAIT_PR_APPROVAL', 'COMPLETED', 'PR_CREATED', 'ABORTED', 'FAILED']);
export function level(e: { kind: string; alert: boolean; data: Record<string, unknown> }): Level {
  if (e.alert) return 'alert';
  if (e.kind === '輸入' || e.kind === '模型') return 'routine';
  if (e.kind !== '稽核') return 'key';
  const action = String(e.data.action ?? '');
  if (ROUTINE_ACTIONS.has(action)) return 'routine';
  if (action === 'STATE_CHANGE') {
    const to = /→ ([A-Z_]+)$/.exec(String(e.data.detail ?? ''))?.[1];
    return to && KEY_STATES.has(to) ? 'key' : 'routine';
  }
  return 'key';
}

/** 重點模式下把連續的例行事件合併成一組，保留時間順序。 */
export function groupRoutine<T>(items: T[], levelOf: (item: T) => Level): ({ item: T } | { routine: T[] })[] {
  const out: ({ item: T } | { routine: T[] })[] = [];
  for (const item of items) {
    if (levelOf(item) !== 'routine') { out.push({ item }); continue; }
    const last = out[out.length - 1];
    if (last && 'routine' in last) last.routine.push(item);
    else out.push({ routine: [item] });
  }
  return out;
}

/** 結構化顯示時略過的空值。 */
export const isEmpty = (v: unknown) => v === null || v === undefined || v === '' ||
  (Array.isArray(v) && v.length === 0) || (typeof v === 'object' && !Array.isArray(v) && Object.keys(v as object).length === 0);

/** 歷程事件標題：稽核依事件代碼翻譯，其他來源只翻譯完全符合的列舉值片段。 */
export function entryTitle(e: { kind: string; title: string; data: Record<string, unknown> }): string {
  if (e.kind === '稽核' || e.kind === '監督') return auditTitle(e.data.action as string | undefined, e.data.detail as string | undefined);
  return shortenHashes(e.title.split(' · ').map(part => VALUE_LABEL[part] ?? part).join(' · '));
}
