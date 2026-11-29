// Without demo graphs (Denis 2026-10-20: «release loretile without demo
// graphs»): a server with [:app :demos false] writes <meta name="loretile-demos"
// content="off"> into index.html and seeds none. With the meta the app renders
// NO demo control — not on the empty map, not in the drawer — and never asks
// for a demo file; a server with demos on offers them.
// Usage: node test/edition-check.js (it starts two servers: test/lib/app.js)
const puppeteer = require('puppeteer-core');
const { startApp } = require('./lib/app');
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
let failures = 0;
const check = (ok, name) => { console.log((ok ? 'PASS' : 'FAIL') + ' ' + name); if (!ok) failures++; };

(async () => {
  const withDemos = await startApp({ demos: true });
  const without = await startApp({ demos: false });
  const browser = await puppeteer.launch({ executablePath: process.env.CHROME_BIN || '/usr/bin/google-chrome', headless: 'new', args: ['--no-sandbox', '--disable-gpu'] });
  const open = async (noDemos) => {
    const page = await browser.newPage();
    page.on('pageerror', (e) => console.log('PAGE ERROR', e.message));
    await page.setViewport({ width: 1280, height: 900 });
    const demoRequests = [];
    page.on('request', (req) => { if (/\/demo\/[^/]+\.edn$/.test(req.url())) demoRequests.push(req.url()); });
    const BASE = (noDemos ? without : withDemos).base;
    await page.goto(BASE, { waitUntil: 'networkidle0' });
    await page.evaluate(() => {
      localStorage.clear(); localStorage.setItem('loretile-locale', 'ru');
      for (const k of ['loretile-tour-done', 'loretile-chat-tour-done', 'loretile-learn-tour-done']) localStorage.setItem(k, '1');
    });
    await page.reload({ waitUntil: 'networkidle0' }); await sleep(500);
    return { page, demoRequests };
  };
  const look = async (page) => {
    const map = await page.evaluate(() => ({ empty: !!document.querySelector('.empty'),
      demos: document.querySelectorAll('.demo-row, .demo-pick, .empty-or').length,
      add: !!document.querySelector('.empty button.primary') }));
    // demos and import live in the Graphs view (2026-11-19); a hash change keeps the served page
    await page.evaluate(() => { location.hash = '#/graphs'; }); await sleep(400);
    const graphs = await page.evaluate(() => ({ demos: !!document.querySelector('.graphs-page .add-demo'),
      import: !!document.querySelector('.graphs-page input[type=file][accept=".edn"]') }));
    return { map, graphs };
  };

  const plain = await open(false);
  const a = await look(plain.page);
  check(a.map.demos >= 3 && a.graphs.demos, 'a server with demos offers the demo graphs (map and Graphs view)');

  const ent = await open(true);
  const b = await look(ent.page);
  check(b.map.empty && b.map.add, 'without demos: the empty map renders, «add a topic» and the assistant stay');
  check(b.map.demos === 0, 'no demo control on the empty map (' + b.map.demos + ')');
  check(!b.graphs.demos && b.graphs.import, 'no demo entry in the Graphs view; import stays');
  check(ent.demoRequests.length === 0, 'no demo file is ever requested (' + ent.demoRequests.join(' ') + ')');

  await browser.close();
  await withDemos.stop();
  await without.stop();
  console.log(failures ? 'EDITION CHECK FAILED' : 'EDITION CHECK OK');
  process.exit(failures ? 1 : 0);
})().catch((e) => { console.error('CHECK CRASHED', e); process.exit(1); });
