// Pre-release smoke gate: the RELEASE bundle (public/ after `make release`)
// behind the server, booted headless twice — with the demo graphs (the server
// seeds them; picking the SQL one opens it, the map draws its topics) and
// without (`:app :demos false`: no demo control on the empty map or in the
// Graphs view, no demo file asked for). Nothing may error. Exits non-zero.
// The release build has no readable internals: it waits on the page itself.
// Usage: node test/smoke.js

const puppeteer = require('puppeteer-core');
const { startApp } = require('./lib/app');

const CHROME = process.env.CHROME_BIN || '/usr/bin/google-chrome';
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

async function boot(browser, base) {
  const page = await browser.newPage();
  // headless may not fire rAF; reagent batches renders on it
  await page.evaluateOnNewDocument(() => {
    window.requestAnimationFrame = (cb) => setTimeout(() => cb(performance.now()), 16);
    window.cancelAnimationFrame = (h) => clearTimeout(h);
  });
  const errors = [];
  page.on('pageerror', (e) => errors.push('pageerror: ' + e.message));
  page.on('console', (m) => { if (m.type() === 'error') errors.push('console: ' + m.text()); });
  const demoRequests = [];
  page.on('request', (r) => { if (/\/demo\/[^/]+\.edn$/.test(r.url())) demoRequests.push(r.url()); });
  await page.goto(base, { waitUntil: 'networkidle2', timeout: 30000 });
  await page.evaluate(() => { localStorage.clear(); localStorage.setItem('loretile-locale', 'ru'); for (const k of ['loretile-tour-done', 'loretile-chat-tour-done', 'loretile-learn-tour-done']) localStorage.setItem(k, '1'); });
  await page.reload({ waitUntil: 'networkidle2' });
  const ok = await page.waitForSelector('header h1', { timeout: 15000 }).then(() => true, () => false);
  if (!ok) errors.push('the header never rendered');
  return { page, errors, demoRequests };
}

async function withDemos(browser) {
  const app = await startApp({ demos: true });
  try {
    const { page, errors } = await boot(browser, app.base);
    await page.waitForSelector('.load-demo', { timeout: 15000 }).then((b) => b.click(), () => errors.push('no demo control on the empty map'));
    const drawn = await page.waitForFunction(() => document.querySelectorAll('svg.graph .node').length > 0, { timeout: 30000 }).then(() => true, () => false);
    if (!drawn) errors.push('the SQL demo opened, but the map drew no topic');
    await page.close();
    return errors;
  } finally { await app.stop(); }
}

async function withoutDemos(browser) {
  const app = await startApp({ demos: false });
  try {
    const { page, errors, demoRequests } = await boot(browser, app.base);
    await sleep(500);
    const onMap = await page.evaluate(() => ({ empty: !!document.querySelector('.empty'), demos: document.querySelectorAll('.demo-row, .demo-pick, .empty-or, .load-demo').length }));
    await page.evaluate(() => { location.hash = '#/graphs'; }); await sleep(400);
    const inGraphs = await page.evaluate(() => !!document.querySelector('.graphs-page') && !document.querySelector('.graphs-page .add-demo'));
    if (!onMap.empty) errors.push('no demos: the empty map did not render');
    if (onMap.demos) errors.push('no demos: the empty map offers demo graphs (' + onMap.demos + ' controls)');
    if (!inGraphs) errors.push('no demos: the Graphs view offers demo graphs (or did not open)');
    if (demoRequests.length) errors.push('no demos: demo files requested: ' + demoRequests.join(', '));
    await page.close();
    return errors;
  } finally { await app.stop(); }
}

(async () => {
  const browser = await puppeteer.launch({ executablePath: CHROME, headless: 'new', args: ['--no-sandbox', '--disable-gpu', '--lang=ru'] });
  try {
    const errors = [...await withDemos(browser), ...await withoutDemos(browser)];
    if (errors.length) { console.error('SMOKE FAILED:\n' + errors.join('\n')); process.exit(1); }
    console.log('smoke OK (with and without demos)');
  } finally { await browser.close(); }
})().catch((e) => { console.error('SMOKE FAILED: ' + e.message); process.exit(1); });
