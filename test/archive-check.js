// Graphs in the Graphs view, kept by the server: a first visit lands there;
// archive hides a graph from the list (kept whole, listed under «Архив», still
// archived after a reload — it is a graph property in its log) and brings it
// back; delete removes it from the server for good — and it stays deleted (an
// edit still on its way is refused, 410); the server refuses to delete an
// ontology graph another graph uses. The server's list is the truth: a rename
// it never got is taken back with a banner, another device's un-archive shows
// here, only the demos it holds are offered; a graph the server never had is
// deleted all the same, and a new one it cannot get says so.
// Usage: node test/archive-check.js (it starts the server: test/lib/app.js)
const path = require('path');
const puppeteer = require('puppeteer-core');
const G = require('./lib/graphs');
const { startApp } = require('./lib/app');

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
let failures = 0;
const check = (ok, name) => { console.log((ok ? 'PASS' : 'FAIL') + ' ' + name); if (!ok) failures++; };

(async () => {
  const app = await startApp({ demos: true });
  const BASE = app.base;
  const browser = await puppeteer.launch({ executablePath: process.env.CHROME_BIN || '/usr/bin/google-chrome', headless: 'new', args: ['--no-sandbox', '--disable-gpu'] });
  try {
    const page = await browser.newPage();
    page.on('pageerror', (e) => console.log('PAGE ERROR', e.message));
    page.on('dialog', (d) => d.accept());
    await page.setViewport({ width: 1280, height: 900 });

    // a first visit: no registry, the map tour never seen — the Graphs view
    await page.goto(BASE, { waitUntil: 'networkidle0' });
    await page.evaluate(() => { localStorage.clear(); localStorage.setItem('loretile-locale', 'ru'); });
    await page.goto(BASE, { waitUntil: 'networkidle0' });
    await page.waitForSelector('.graphs-page', { timeout: 10000 }).catch(() => null);
    check(await page.evaluate(() => !!document.querySelector('.graphs-page')), 'a first visit opens the Graphs view');
    await page.waitForSelector('.server-row', { timeout: 10000 }).catch(() => null);
    check((await page.$$('.server-graphs .server-row')).length === 3, 'it lists the three demo graphs the server seeded');

    // from here on, the tours seen
    await page.evaluate(() => { for (const k of ['loretile-tour-done', 'loretile-chat-tour-done', 'loretile-learn-tour-done']) localStorage.setItem(k, '1'); });
    const listed = async () => {
      await page.goto(BASE + '#/graphs', { waitUntil: 'networkidle0' }); await sleep(500);
      return page.evaluate(() => ({
        list: [...document.querySelectorAll('.graphs-page > .entity-list .entity-title, .server-graphs .entity-title')].map((e) => e.textContent),
        archived: [...document.querySelectorAll('.archived-graphs .entity-title')].map((e) => e.textContent),
      }));
    };
    const click = (section, title, button) => page.evaluate((section, title, button) => {
      const row = [...document.querySelectorAll(section + ' .entity-row')].find((r) => r.querySelector('.entity-title').textContent === title);
      const b = row && row.querySelector(button);
      if (b) b.click();
      return !!b;
    }, section, title, button);
    const onServer = async () => (await fetch(BASE + 'api/graphs').then((r) => r.text()));

    // archive: out of the list, under «Архив», still there after a reload
    check(await click('.server-graphs', 'Основы виноградарства', 'button.archive'), 'a server graph can be archived from the list');
    await sleep(1500);
    let l = await listed();
    check(!l.list.includes('Основы виноградарства') && l.archived.includes('Основы виноградарства'), 'archived: gone from the list, listed under «Архив» [' + l.archived + ']');
    check(/:id "demo-vineyard"[^}]*:archived true/.test(await onServer()), 'the server lists it archived');
    // back
    check(await click('.archived-graphs', 'Основы виноградарства', 'button.archive'), 'and brought back from the archive');
    await sleep(1500);
    l = await listed();
    check(l.list.includes('Основы виноградарства') && !l.archived.length, 'back in the list [' + l.list + ']');

    // delete: from the server, for good
    check(await click('.server-graphs', 'Информационная безопасность', 'button.delete'), 'a graph can be deleted');
    await sleep(1500);
    l = await listed();
    check(!l.list.includes('Информационная безопасность') && !l.archived.includes('Информационная безопасность'), 'gone from the Graphs view');
    check(!/demo-infosec/.test(await onServer()), 'gone from the server');
    const r = await fetch(BASE + 'api/graphs/demo-infosec/rows');
    check(r.status !== 200 || !/"head":[1-9]/.test(await r.text()), 'its projection too');

    // an ontology graph a graph uses as its ontology: the server keeps it
    await page.goto(BASE, { waitUntil: 'networkidle0' }); await app.loaded(page);
    check(await G.graphFromOntologyFile(page, path.join(__dirname, '..', 'kg', 'ontologies', 'business.edn'), 'Магазин'), 'a graph bound to an ontology graph');
    await sleep(1500);
    const oid = await page.evaluate(() => cljs.core.get(cljs.core.first(loretile.store.ontology_graphs()), cljs.core.keyword('id')));
    const del = await fetch(BASE + 'api/graphs/' + oid, { method: 'DELETE' });
    check(del.status === 409, 'the server refuses to delete an ontology graph another graph uses (' + del.status + ')');
    check(new RegExp(':id "' + oid + '"').test(await onServer()), 'and it stays');

    const lastError = (p) => p.evaluate(() => cljs.core.pr_str(cljs.core.deref(loretile.store.last_error)));
    const clearError = (p) => p.evaluate(() => cljs.core.reset_BANG_(loretile.store.last_error, null));
    const registry = (p) => p.evaluate(() => cljs.core.pr_str(cljs.core.deref(loretile.store.graphs)));
    const offline = (p, on) => p.evaluate((on) => {
      if (on) { window.__f = window.fetch; window.fetch = (u, o) => String(u).includes('api/') ? Promise.reject(new TypeError('offline')) : window.__f(u, o); }
      else window.fetch = window.__f;
    }, on);

    // a graph the server never had (the first visit's empty one) is deleted all the same
    check(/:id "demo"/.test(await registry(page)) && !/:id "demo"/.test(await onServer()), 'the first visit\'s empty graph is not on the server');
    await page.evaluate(() => loretile.sync.delete_graph_BANG_('demo')); await sleep(800);
    check(!/:id "demo"/.test(await registry(page)) && /nil/.test(await lastError(page)), 'it is deleted from this device, with no error');

    // a rename the server cannot take: the list keeps the old name, and says why
    await page.evaluate(() => loretile.sync.open_server_graph_BANG_(cljs.reader.read_string('{:id "demo-vineyard"}'))); await sleep(1500);
    await offline(page, true);
    await page.evaluate(() => loretile.store.rename_graph_BANG_('demo-vineyard', 'НЕ ДОЙДЁТ')); await sleep(1500);
    await offline(page, false);
    check(!/НЕ ДОЙДЁТ/.test(await registry(page)), 'a rename the server never got is taken back');
    check(/server-unreachable/.test(await lastError(page)), 'and the banner says the server was out of reach');
    await clearError(page);

    // archived here, brought back on another device: the server's word wins
    await page.evaluate(() => loretile.store.archive_graph_BANG_('demo-vineyard', true)); await sleep(1500);
    const other = await (await browser.createBrowserContext()).newPage();
    await other.goto(BASE, { waitUntil: 'networkidle0' });
    await other.evaluate(() => { localStorage.setItem('loretile-locale', 'ru'); for (const k of ['loretile-tour-done', 'loretile-chat-tour-done', 'loretile-learn-tour-done']) localStorage.setItem(k, '1'); });
    await other.reload({ waitUntil: 'networkidle0' });
    await other.evaluate(() => loretile.sync.open_server_graph_BANG_(cljs.reader.read_string('{:id "demo-vineyard"}'))); await sleep(1500);
    await other.evaluate(() => loretile.store.archive_graph_BANG_('demo-vineyard', false)); await sleep(1500);
    l = await listed();
    check(l.list.includes('Основы виноградарства') && !l.archived.includes('Основы виноградарства'), 'un-archived elsewhere: back in this device\'s list');

    // only the demos the server holds are offered (infosec was deleted above)
    await page.goto(BASE + '#/graphs', { waitUntil: 'networkidle0' }); await sleep(800);
    await page.click('.graphs-page .add-demo'); await sleep(400);
    const offered = await page.$$eval('.demo-row', (rs) => rs.map((r) => r.querySelector('b').textContent));
    check(offered.length === 2 && !offered.includes('Информационная безопасность'), 'the demo picker offers only the demos the server holds [' + offered + ']');
    await page.keyboard.press('Escape');

    // a new graph while the server is out of reach: the author is told
    await page.goto(BASE + '#/', { waitUntil: 'networkidle0' }); await app.loaded(page);
    await clearError(page);
    await offline(page, true);
    await page.evaluate(() => { loretile.store.new_graph_BANG_('Без сервера'); }); await sleep(2000);
    check(/server-unreachable/.test(await lastError(page)), 'a new graph the server cannot get: the banner says so');
    await offline(page, false);
    await clearError(page);

    // a deleted graph stays deleted: an edit still on its way does not bring it back
    await page.evaluate(() => loretile.sync.open_server_graph_BANG_(cljs.reader.read_string('{:id "demo-sql"}'))); await sleep(1500);
    await page.evaluate(() => { window.__f = window.fetch; window.__held = [];
      window.fetch = (u, o) => (o && o.method === 'POST' && String(u).includes('api/graphs')) ? new Promise((ok, no) => window.__held.push(() => window.__f(u, o).then(ok, no))) : window.__f(u, o); });
    await page.evaluate(() => { loretile.store.append_BANG_(loretile.ops.accept_node(cljs.reader.read_string('{:id "t7" :title "Правка в пути" :definition "x"}'))); });
    await sleep(500);
    check((await fetch(BASE + 'api/graphs/demo-sql', { method: 'DELETE' })).status === 200, 'deleted while an edit is on its way');
    await page.evaluate(() => { window.fetch = window.__f; window.__held.forEach((go) => go()); }); await sleep(2500);
    check(!/demo-sql/.test(await onServer()), 'the edit that lands after does not bring it back');
    check((await fetch(BASE + 'api/graphs/demo-sql/events', { method: 'POST', headers: { 'content-type': 'application/edn' },
      body: '{:after 0 :events [{:ev/id "late" :ev/ns "demo-sql" :ev/actor "a" :ev/ts 1 :ev/type :change :ops [[:graph-set {:title "x"}]]}]}' })).status === 410,
      'any later write to it is refused: 410');
    check(/graph-deleted/.test(await lastError(page)) && !/demo-sql/.test(await registry(page)), 'the page that sent it is told, and lets the graph go');
  } finally {
    await browser.close();
    await app.stop();
  }
  console.log(failures === 0 ? 'ARCHIVE CHECK OK' : 'ARCHIVE CHECK FAILED: ' + failures);
  process.exit(failures === 0 ? 0 : 1);
})().catch((e) => { console.error('CHECK CRASHED', e); process.exit(2); });
