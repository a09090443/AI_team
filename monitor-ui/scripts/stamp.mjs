// 建置產物與原始碼的對應戳記：source.sha256 = 各原始檔（去除 CR）雜湊清單的雜湊。
// deploy/bootstrap/check-source.sh 以 sha256sum 用同樣算法重算，不需要 node；不一致代表改了前端卻沒重建或沒提交產物。
import { createHash } from 'node:crypto';
import { readFileSync, readdirSync, statSync, writeFileSync, existsSync } from 'node:fs';
import { join, relative } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = fileURLToPath(new URL('..', import.meta.url));
const out = join(root, '../orchestrator/src/main/resources/static/monitor/source.sha256');
const entries = ['index.html', 'package.json', 'package-lock.json', 'tsconfig.json', 'vite.config.ts', 'scripts', 'src'];

function walk(path) {
  if (statSync(path).isDirectory()) return readdirSync(path).flatMap((name) => walk(join(path, name)));
  return [path];
}

const files = entries.flatMap((entry) => walk(join(root, entry))).map((file) => relative(root, file).split('\\').join('/'));
files.sort((a, b) => (a < b ? -1 : a > b ? 1 : 0));
const lines = files.map((file) => {
  const content = readFileSync(join(root, file)).toString('binary').replace(/\r/g, '');
  return `${createHash('sha256').update(content, 'binary').digest('hex')}  ${file}\n`;
});
const stamp = createHash('sha256').update(lines.join('')).digest('hex');

if (process.argv.includes('--check')) {
  const recorded = existsSync(out) ? readFileSync(out, 'utf8').trim() : '';
  if (recorded !== stamp) {
    console.error(`監控頁建置產物過期：記錄 ${recorded || '（無）'}，原始碼 ${stamp}。請在 monitor-ui 執行 npm run build 並提交產物。`);
    process.exit(1);
  }
  console.log(`監控頁建置產物與原始碼一致：${stamp}`);
} else {
  writeFileSync(out, `${stamp}\n`);
  console.log(`已寫入 ${relative(root, out)}：${stamp}`);
}
