import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';

// 建置輸出直接進 orchestrator 的 classpath 靜態資源並提交：VM 只跑 mvn package，不需要 node 或下載套件。
// 開發時 `npm run dev` 會把 /monitor/api 轉給本機監控服務（預設 8787）。
export default defineConfig({
  base: '/monitor/',
  plugins: [react()],
  build: {
    outDir: '../orchestrator/src/main/resources/static/monitor',
    emptyOutDir: true,
    chunkSizeWarningLimit: 1500,
  },
  server: {
    proxy: { '/monitor/api': `http://127.0.0.1:${process.env.AI_TEAM_MONITOR_PORT ?? '8787'}` },
  },
});
