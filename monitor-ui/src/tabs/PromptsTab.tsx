import { useMemo, useState } from 'react';
import { formatTime, useApi } from '../api';
import { lineDiff } from '../lineDiff';
import type { PromptContent, PromptCall, Prompts, RolePrompt } from '../types';
import { Empty } from '../ui';

type View = 'frozen' | 'current' | 'diff';

function RoleView({ prompt }: { prompt: RolePrompt }) {
  const [view, setView] = useState<View>('frozen');
  const diff = useMemo(() => (view === 'diff' ? lineDiff(prompt.frozen ?? '', prompt.current ?? '') : []), [view, prompt]);
  return (
    <div>
      <div className="toolbar">
        <span className="mono small">{prompt.path}</span>
        <span className="mono small">{prompt.runtime ?? ''} {prompt.model ?? ''}</span>
        {prompt.changed ? <span className="tag warn">現行配置已改過</span> : <span className="tag">與現行一致</span>}
        <div className="filters">
          <button className={view === 'frozen' ? 'chip active' : 'chip'} onClick={() => setView('frozen')}>任務凍結版</button>
          <button className={view === 'current' ? 'chip active' : 'chip'} onClick={() => setView('current')} disabled={prompt.current == null}>現行版</button>
          <button className={view === 'diff' ? 'chip active' : 'chip'} onClick={() => setView('diff')} disabled={!prompt.changed}>差異</button>
        </div>
      </div>
      {view === 'frozen' && <pre className="text prompt">{prompt.frozen ?? '（快照沒有這份提示）'}</pre>}
      {view === 'current' && <pre className="text prompt">{prompt.current ?? '（服務目前未載入這份提示）'}</pre>}
      {view === 'diff' && (
        <pre className="text prompt diff">
          {diff.map((line, i) => (
            <div key={i} className={line.type}>
              {line.type === 'add' ? '+ ' : line.type === 'del' ? '- ' : '  '}
              {line.text}
            </div>
          ))}
        </pre>
      )}
    </div>
  );
}

function CallFile({ taskId, call, file }: { taskId: string; call: PromptCall; file: string }) {
  const { data, error } = useApi<PromptContent>(`/tasks/${taskId}/prompts/${encodeURIComponent(call.revision)}/${encodeURIComponent(call.call)}/${encodeURIComponent(file)}`);
  if (error) return <p className="error">讀取失敗：{error}</p>;
  if (!data) return <p className="muted">載入中…</p>;
  let text = data.text;
  if (file.endsWith('.json')) {
    try {
      text = JSON.stringify(JSON.parse(text), null, 2);
    } catch {
      /* 截斷或非 JSON 時原樣顯示 */
    }
  }
  return (
    <div>
      {data.truncated && <p className="warn small">檔案 {data.bytes} bytes，只顯示前 256 KB。</p>}
      <pre className="text prompt">{text}</pre>
    </div>
  );
}

const FILE_LABEL: Record<string, string> = {
  'system.md': '系統提示（角色＋共用規則）',
  'prompt.md': '本輪任務提示',
  'schema.json': '輸出 schema',
  'input.json': '派工輸入核對',
  'rejected.json': '派工被拒原因',
};

/** 每個 agent 的提示詞：任務凍結版、現行版差異，以及每次實際送出的檔案。 */
export function PromptsTab({ taskId, refresh }: { taskId: string; refresh: number }) {
  const { data, error } = useApi<Prompts>(`/tasks/${taskId}/prompts`, refresh);
  const [role, setRole] = useState<string | null>(null);
  const [selected, setSelected] = useState<{ call: PromptCall; file: string } | null>(null);
  if (error) return <p className="error">讀取失敗：{error}</p>;
  if (!data) return <p className="muted">載入中…</p>;
  const roles = data.frozen ? [...data.frozen.roles, ...(data.frozen.shared ? [data.frozen.shared] : [])] : [];
  const active = roles.find((r) => r.role === role) ?? roles[0];

  return (
    <div className="prompts">
      <section className="card">
        <h2>角色提示（配置 {data.frozen?.revision.slice(0, 12) ?? '—'}）</h2>
        {roles.length === 0 && <Empty>legacy 任務沒有配置快照。</Empty>}
        <div className="filters">
          {roles.map((r) => (
            <button key={r.role} className={active?.role === r.role ? 'chip active' : 'chip'} onClick={() => setRole(r.role)}>
              {r.name}
              {r.changed && ' *'}
            </button>
          ))}
        </div>
        {active && <RoleView key={active.role} prompt={active} />}
      </section>

      <section className="card">
        <h2>實際送出（{data.calls.length} 次呼叫）</h2>
        {data.calls.length === 0 && <Empty>沒有保存的呼叫輸入（舊任務或尚未呼叫 agent）。</Empty>}
        <div className="calls-layout">
          <ul className="calls">
            {data.calls.map((c) => (
              <li key={c.revision + c.call}>
                <div>
                  <span className="mono strong">{c.node}</span> <span className="small muted">{formatTime(c.modifiedAt)}</span>
                </div>
                <div className="filters">
                  {c.files.map((f) => (
                    <button key={f} className={selected?.call === c && selected.file === f ? 'chip active' : 'chip'} onClick={() => setSelected({ call: c, file: f })}
                      title={FILE_LABEL[f] ?? f}>
                      {f}
                    </button>
                  ))}
                </div>
              </li>
            ))}
          </ul>
          <div className="call-file">
            {!selected && <p className="muted">選一個檔案查看內容（已遮蔽常見 token 樣式）。</p>}
            {selected && (
              <>
                <h3>
                  {selected.call.node} · {FILE_LABEL[selected.file] ?? selected.file}
                </h3>
                <CallFile taskId={taskId} call={selected.call} file={selected.file} />
              </>
            )}
          </div>
        </div>
      </section>
    </div>
  );
}
