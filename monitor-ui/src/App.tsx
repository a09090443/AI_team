import { Metrics } from './Metrics';
import { useEffect, useState } from 'react';
import { useStreamStatus } from './api';
import { TaskList } from './TaskList';
import { TaskDetail, TABS, type TabId } from './TaskDetail';

/** 以 hash 路由（#/、#/task/1001/graph），伺服器只需送出 index.html。 */
function parse(hash: string): { taskId: string | null; tab: TabId } {
  const match = hash.match(/^#\/task\/(\d{1,12})(?:\/([a-z]+))?/);
  if (!match) return { taskId: null, tab: 'timeline' };
  const tab = TABS.some((t) => t.id === match[2]) ? (match[2] as TabId) : 'timeline';
  return { taskId: match[1], tab };
}

export function App() {
  const [route, setRoute] = useState(() => parse(window.location.hash));
  const live = useStreamStatus();

  useEffect(() => {
    const onChange = () => setRoute(parse(window.location.hash));
    window.addEventListener('hashchange', onChange);
    return () => window.removeEventListener('hashchange', onChange);
  }, []);

  return (
    <div className="app">
      <header className="topbar">
        <a href="#/" className="brand">AI Team 監控</a>
        <a href="#/metrics">Agent 效能分析</a>
        <span className="readonly">唯讀</span>
        <span className={live ? 'live on' : live === null ? 'live' : 'live off'} title="即時事件連線">
          {live ? '● 即時更新中' : live === null ? '○ 連線中…' : '○ 即時連線中斷，重新連線中'}
        </span>
      </header>
      <main>{window.location.hash === '#/metrics' ? <Metrics /> : route.taskId ? <TaskDetail key={route.taskId} taskId={route.taskId} tab={route.tab} /> : <TaskList />}</main>
    </div>
  );
}
