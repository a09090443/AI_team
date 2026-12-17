// Pinned, offline Playwright interpreter. SOURCE is data, never JS or a command.
'use strict';
const fs = require('node:fs');
const path = require('node:path');
const { chromium } = require('./playwright-core');
const site = require('./site.json');
const origin = 'http://127.0.0.1:3100';
const check = (ok, reason) => { if (!ok) throw Error(reason); };
async function run() {
  const { source, input } = JSON.parse(fs.readFileSync(0, 'utf8'));
  const steps = JSON.parse(source);
  check(Array.isArray(steps) && steps.length > 0 && steps.length <= 32, 'steps');
  const value = v => {
    const s = typeof v === 'string' && v.startsWith('$') ? input[v.slice(1)] : v;
    check(typeof s === 'string' && s.length > 0 && s.length <= 256, typeof v==='string' && /^\$[a-zA-Z0-9_-]+$/.test(v) ? 'input.'+v.slice(1) : 'argument');
    return s;
  };
  const browser = await chromium.launch({executablePath: path.join(__dirname, 'browser/chrome-headless-shell')});
  try {
    const page = await browser.newPage({locale:'zh-TW',serviceWorkers:'block',viewport:{width:1280,height:720}});
    page.setDefaultTimeout(5000);
    await page.route('**/*', async route => {
      const url = new URL(route.request().url());
      if (url.origin !== origin) return route.abort();
      if (Object.hasOwn(site.responses, url.pathname)) return route.fulfill({json:site.responses[url.pathname]});
      const name = url.pathname.endsWith('/') ? url.pathname+'index.html' : url.pathname;
      const file = path.resolve(__dirname, 'public', '.'+name);
      if (!file.startsWith(path.join(__dirname,'public')+'/') || !fs.existsSync(file) || !fs.statSync(file).isFile())
        return route.fulfill({status:404,body:''});
      return route.fulfill({path:file});
    });
    const files = Object.create(null);
    for (const [op, arg] of steps) {
      const s = value(arg);
      switch (op) {
        case 'open':
          check(site.pages.includes(s) && new URL(s,origin).origin === origin,'page');
          check((await page.goto(origin+s)).ok(),'navigation');
          break;
        case 'visible': await page.locator(s).first().waitFor({state:'visible'}); break;
        case 'button': await page.getByRole('button',{name:s,exact:true}).click(); break;
        case 'ready':
          await page.locator(s).waitFor({state:'visible'});
          await page.waitForFunction(sel => getComputedStyle(document.querySelector(sel)).opacity==='1',s);
          break;
        case 'save':
          check(/^[a-zA-Z0-9_-]{1,64}\.png$/.test(s) && !files[s] && Object.keys(files).length<8,'output');
          files[s]=(await page.screenshot({animations:'disabled'})).toString('base64');
          break;
        default: throw Error('operation');
      }
    }
    check(Object.keys(files).length>0,'empty');
    process.stdout.write(JSON.stringify({result:Object.keys(files),files}));
  } finally { await browser.close(); }
}
run().catch(e=>{
  const error = /^[A-Za-z0-9_.-]{1,80}$/.test(e.message) ? e.message : 'operation_failed';
  process.stdout.write(JSON.stringify({error}));
});
