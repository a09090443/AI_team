import { useEffect, useRef, useState } from 'react';

const BASE = '/monitor/api';

export class ApiError extends Error {
  constructor(public status: number, message: string) {
    super(message);
  }
}

export async function getJson<T>(path: string): Promise<T> {
  const response = await fetch(BASE + path, { headers: { Accept: 'application/json' } });
  if (!response.ok) {
    let message = `HTTP ${response.status}`;
    try {
      const body = await response.json();
      if (body?.error) message = body.error;
    } catch {
      /* 非 JSON 錯誤 */
    }
    throw new ApiError(response.status, message);
  }
  return response.json() as Promise<T>;
}

/** 依 path 載入資料；refreshKey 改變時重新載入但保留舊資料，避免畫面閃爍。 */
export function useApi<T>(path: string | null, refreshKey = 0) {
  const [data, setData] = useState<T | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [loading, setLoading] = useState(false);
  const lastPath = useRef<string | null>(null);

  useEffect(() => {
    // 暫停查詢（例如進入重播）後不可沿用舊呼叫，返回即時時重新取樣。
    if (!path) {
      lastPath.current = null;
      setData(null);
      setError(null);
      setLoading(false);
      return;
    }
    let cancelled = false;
    if (lastPath.current !== path) {
      setData(null);
      lastPath.current = path;
    }
    setLoading(true);
    getJson<T>(path)
      .then((value) => {
        if (!cancelled) {
          setData(value);
          setError(null);
        }
      })
      .catch((e: Error) => !cancelled && setError(e.message))
      .finally(() => !cancelled && setLoading(false));
    return () => {
      cancelled = true;
    };
  }, [path, refreshKey]);

  return { data, error, loading };
}

export interface StreamEvent {
  type: 'audit' | 'flow';
  taskId: string;
  action?: string;
}

type Listener = (event: StreamEvent) => void;
const listeners = new Set<Listener>();
let source: EventSource | null = null;
/** null＝首次連線中；false＝連線失敗或中斷。 */
let connected: boolean | null = null;
const statusListeners = new Set<(connected: boolean | null) => void>();

function setConnected(value: boolean) {
  connected = value;
  statusListeners.forEach((l) => l(value));
}

function ensureSource() {
  if (source) return;
  source = new EventSource(BASE + '/stream');
  source.onopen = () => setConnected(true);
  source.onerror = () => setConnected(false);
  for (const type of ['audit', 'flow'] as const) {
    source.addEventListener(type, (message) => {
      try {
        const data = JSON.parse((message as MessageEvent).data);
        listeners.forEach((l) => l({ type, taskId: data.taskId, action: data.action }));
      } catch {
        /* 忽略格式錯誤 */
      }
    });
  }
}

/** 訂閱即時事件；回呼以 400ms 合併，連續事件只觸發一次重新載入。 */
export function useStream(filter: (event: StreamEvent) => boolean, onEvent: () => void) {
  const filterRef = useRef(filter);
  const callbackRef = useRef(onEvent);
  filterRef.current = filter;
  callbackRef.current = onEvent;
  useEffect(() => {
    ensureSource();
    let timer: number | undefined;
    const listener: Listener = (event) => {
      if (!filterRef.current(event)) return;
      window.clearTimeout(timer);
      timer = window.setTimeout(() => callbackRef.current(), 400);
    };
    listeners.add(listener);
    const onStatus = (online: boolean | null) => {
      if (online) {
        window.clearTimeout(timer);
        callbackRef.current();
      }
    };
    statusListeners.add(onStatus);
    return () => {
      statusListeners.delete(onStatus);
      listeners.delete(listener);
      window.clearTimeout(timer);
    };
  }, []);
}

export function useStreamStatus() {
  const [value, setValue] = useState<boolean | null>(connected);
  useEffect(() => {
    ensureSource();
    statusListeners.add(setValue);
    return () => {
      statusListeners.delete(setValue);
    };
  }, []);
  return value;
}

const taipei = new Intl.DateTimeFormat('zh-TW', {
  timeZone: 'Asia/Taipei',
  month: '2-digit',
  day: '2-digit',
  hour: '2-digit',
  minute: '2-digit',
  second: '2-digit',
  hour12: false,
});

/** DB 時間是 UTC，一律以台北時間顯示。 */
export function formatTime(iso: string | null | undefined) {
  if (!iso) return '';
  const date = new Date(iso);
  return Number.isNaN(date.getTime()) ? iso : taipei.format(date);
}

type Engine = { runtime: string; model: string | null };
type Roster = {
  project: string | null;
  roles: (Engine & { id: string; name: string })[];
  active: (Engine & { taskId: string; role: string; stage: string; startedAt: string })[];
};

export function useRoster(refresh: number, enabled = true) {
  const [tick, setTick] = useState(0);
  const roster = useApi<Roster>(enabled ? '/agents' : null, tick + refresh);
  useEffect(() => {
    if (!enabled) return;
    const update = () => { if (!document.hidden) setTick(n => n + 1); };
    const timer = window.setInterval(update, 5000);
    document.addEventListener('visibilitychange', update);
    return () => {
      window.clearInterval(timer);
      document.removeEventListener('visibilitychange', update);
    };
  }, [enabled]);
  return roster;
}
