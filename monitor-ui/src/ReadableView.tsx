import { useState } from 'react';
import { formatTime } from './api';
import { TIME_FIELDS, actorLabel, fieldLabel, isEmpty, shortenHashes, valueLabel } from './readable';

const LONG = 280;
const MAX_DEPTH = 4;

/** 長文字預設只顯示開頭，按鈕展開全文；雜湊值縮短顯示。 */
export function LongText({ text, limit = LONG }: { text: string; limit?: number }) {
  const [open, setOpen] = useState(false);
  const shown = shortenHashes(text);
  if (shown.length <= limit) return <span className="rd-text">{shown}</span>;
  return <span className="rd-text">
    {open ? shown : shown.slice(0, limit) + '…'}{' '}
    <button type="button" className="link" onClick={() => setOpen(!open)}>{open ? '收合' : `展開全文（${shown.length} 字）`}</button>
  </span>;
}

const isObj = (v: unknown): v is Record<string, unknown> => !!v && typeof v === 'object' && !Array.isArray(v);

/** 以編號為鍵的物件（例如看板 {B-1:{…}}）當成清單顯示。 */
function asCards(v: Record<string, unknown>) {
  const values = Object.values(v);
  return values.length > 1 && values.every(isObj) ? Object.entries(v) : null;
}

function Scalar({ field, value }: { field: string; value: unknown }) {
  if (typeof value === 'string') {
    if (TIME_FIELDS.has(field) && formatTime(value)) return <time title={value}>{formatTime(value)}</time>;
    if (field === 'actor' || field === 'requester') return <span title={value}>{actorLabel(value)}</span>;
    const label = valueLabel(field, value);
    return label !== value ? <span className="rd-enum" title={value}>{label}</span> : <LongText text={value} />;
  }
  if (typeof value === 'boolean') return <span>{value ? '是' : '否'}</span>;
  return <span>{String(value)}</span>;
}

function Card({ title, value, depth }: { title: string; value: Record<string, unknown>; depth: number }) {
  const tags = ['kind', 'status', 'verdict', 'result'].filter(k => typeof value[k] === 'string');
  const body = Object.fromEntries(Object.entries(value).filter(([k]) => !tags.includes(k) && k !== 'id'));
  return <div className="rd-card">
    <div className="rd-card-head"><strong title={title}>{title}</strong>
      {tags.map(k => <span key={k} className="tag" title={fieldLabel(k) + '：' + String(value[k])}>{valueLabel(k, String(value[k]))}</span>)}
    </div>
    <Structured value={body} depth={depth + 1} />
  </div>;
}

/**
 * 通用結構化顯示：物件顯示成「中文欄位：值」，略過空值；陣列顯示成清單；長文字可展開。
 * 超過深度上限時退回 JSON，避免巢狀過深難以閱讀。
 */
export function Structured({ value, field = '', depth = 0 }: { value: unknown; field?: string; depth?: number }) {
  if (isEmpty(value)) return <span className="muted">（無）</span>;
  if (!isObj(value) && !Array.isArray(value)) return <Scalar field={field} value={value} />;
  if (depth >= MAX_DEPTH) return <pre className="rd-raw">{JSON.stringify(value, null, 2)}</pre>;
  if (Array.isArray(value)) {
    if (value.every(v => isObj(v)))
      return <div className="rd-cards">{value.map((v, i) => <Card key={i} depth={depth}
        title={String((v as Record<string, unknown>).id ?? `第 ${i + 1} 筆`)} value={v as Record<string, unknown>} />)}</div>;
    return <ul className="rd-list">{value.map((v, i) => <li key={i}><Structured value={v} field={field} depth={depth + 1} /></li>)}</ul>;
  }
  const cards = asCards(value);
  if (cards) return <div className="rd-cards">{cards.map(([k, v]) => <Card key={k} title={k} value={v as Record<string, unknown>} depth={depth} />)}</div>;
  const rows = Object.entries(value).filter(([, v]) => !isEmpty(v));
  if (!rows.length) return <span className="muted">（無）</span>;
  return <dl className="rd-fields">{rows.map(([k, v]) => <div key={k}>
    <dt title={k}>{fieldLabel(k)}</dt><dd><Structured value={v} field={k} depth={depth + 1} /></dd>
  </div>)}</dl>;
}

/** 結構化內容加上可展開的原始 JSON，供核對與複製。 */
export function ReadableBlock({ value }: { value: unknown }) {
  const [raw, setRaw] = useState(false);
  return <div className="rd">
    <Structured value={value} />
    {typeof value !== 'string' && <details className="rd-rawbox" onToggle={e => setRaw(e.currentTarget.open)}>
      <summary>原始資料（JSON）</summary>{raw && <pre className="rd-raw">{JSON.stringify(value, null, 2)}</pre>}
    </details>}
  </div>;
}
