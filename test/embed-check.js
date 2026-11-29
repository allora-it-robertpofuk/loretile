// Concept vectors come from the server, two ways, each through the course
// intake over a namespace larger than the candidate cap:
//   1. no [:llm :embed-url] → api/embed runs the server's local model
//      (loretile.server.embed); the browser loads no model;
//   2. [:llm :embed-url] set → api/embed forwards to the gateway.
// Usage: `make engines` (the model in public/models/), then
//   node test/embed-check.js (it starts the server: test/lib/app.js)
const http = require('http');
const puppeteer = require('puppeteer-core');
const { startApp } = require('./lib/app');

const CHROME = process.env.CHROME_BIN || '/usr/bin/google-chrome';
const LOCAL = 'Xenova/paraphrase-multilingual-MiniLM-L12-v2';
let failures = 0;
const check = (ok, name) => { console.log((ok ? 'PASS' : 'FAIL') + ' ' + name); if (!ok) failures++; };

const ev = (n, body) => `{:ev/id "e${n}" :ev/ns "demo" :ev/actor "t" :ev/ts ${n} ${body}}`;
const events = [];
for (let i = 1; i <= 69; i++) events.push(ev(i, `:ev/type :change :ops [[:node-set "c${i}" {:title "Тема ${i}" :definition "наполнитель ${i}" :status :accepted}]]`));
events.push(ev(70, ':ev/type :change :ops [[:node-set "group-by" {:title "GROUP BY" :definition "складывает строки в корзины" :status :accepted}]]'));
const SEED = '[' + events.join(' ') + ']';

// the gateway the server forwards embeddings to (case 2)
const gatewaySeen = [];
const gateway = http.createServer((req, res) => {
  let body = '';
  req.on('data', (c) => (body += c));
  req.on('end', () => {
    gatewaySeen.push(req.url);
    const input = JSON.parse(body || '{}').input || [];
    res.writeHead(200, { 'content-type': 'application/json' });
    res.end(JSON.stringify({ data: input.map((t, index) => ({ index, embedding: /group|групп/i.test(t) ? [1, 0] : [0, 1] })), usage: { total_tokens: input.length } }));
  });
});

// the course intake once; what the page fetched and cached
async function intake(browser, app) {
  const page = await browser.newPage();
  const fetched = [];
  page.on('request', (r) => fetched.push(r.url()));
  await page.evaluateOnNewDocument(() => {
    window.requestAnimationFrame = (cb) => setTimeout(() => cb(performance.now()), 16);
    const orig = window.fetch.bind(window);
    window.fetch = (u, o) => String(u).endsWith('api/llm')
      ? Promise.resolve(new Response(JSON.stringify({ content: [{ type: 'text', text: JSON.stringify({ targets: [{ id: 'group-by', level: 'apprentice', why: 'ok' }], unmatched: [], note: 'ok' }) }], usage: { input_tokens: 1, output_tokens: 1 } }), { status: 200 }))
      : orig(u, o);
  });
  await page.goto(app.base, { waitUntil: 'networkidle0' });
  await page.evaluate(() => {
    localStorage.clear();
    localStorage.setItem('loretile-locale', 'ru');
    for (const k of ['loretile-tour-done', 'loretile-chat-tour-done', 'loretile-learn-tour-done']) localStorage.setItem(k, '1');
  });
  await page.goto(app.base + '#/course/new', { waitUntil: 'networkidle0' });
  await page.reload({ waitUntil: 'networkidle0' });
  await app.loaded(page);
  await page.type('.course-intake textarea', 'группировка строк');
  await page.click('.course-intake button.primary');
  await page.waitForSelector('.course-intake .card', { timeout: 120000 }).catch(() => null);
  const cached = await page.evaluate(() => JSON.parse(localStorage.getItem('loretile-vectors') || '{}'));
  const meta = await page.$eval('meta[name=loretile-backend]', (m) => m.content).catch(() => null);
  await page.close();
  const model = fetched.filter((u) => /\/models\/|transformers/.test(u));
  return { fetched, model, cached, meta, vecs: Object.values(cached.vecs || {}) };
}

(async () => {
  await new Promise((ok) => gateway.listen(0, ok));
  const gw = `http://127.0.0.1:${gateway.address().port}/v1/embeddings`;
  const browser = await puppeteer.launch({ executablePath: CHROME, headless: 'new', args: ['--no-sandbox', '--disable-gpu'] });
  try {
    // 1. the server's own model
    let app = await startApp({ localModel: true });
    await app.seed('demo', SEED);
    const a = await intake(browser, app);
    check(a.meta && a.meta.includes(`:embed-model "${LOCAL}"`), '1. the server names its local model in the meta');
    check(a.fetched.some((u) => u.endsWith('/api/embed')), '1. the browser asks api/embed');
    check(a.model.length === 0, '1. the browser loads no model [' + a.model.join(' ') + ']');
    check(a.cached.model === LOCAL && a.vecs.length === 70 && a.vecs.every((v) => v.length === 384),
      `1. 70 vectors of 384 from the server [${a.cached.model} ${a.vecs.length}]`);
    await app.stop();

    // 2. the gateway's model
    app = await startApp({ env: { LLM_EMBED_URL: gw, LLM_EMBED_MODEL: 'gw-emb' } });
    await app.seed('demo', SEED);
    const b = await intake(browser, app);
    check(b.meta && b.meta.includes(':embed-model "gw-emb"'), '2. the meta names the gateway model');
    check(b.model.length === 0, '2. the browser loads no model');
    check(gatewaySeen.length >= 2, '2. the gateway embeds');
    check(b.cached.model === 'gw-emb' && b.vecs.length === 70, `2. 70 vectors cached under gw-emb [${b.cached.model} ${b.vecs.length}]`);
    await app.stop();
  } finally {
    await browser.close();
    gateway.close();
  }
  console.log(failures === 0 ? 'EMBED CHECK OK' : 'EMBED CHECK FAILED: ' + failures);
  process.exit(failures === 0 ? 0 : 1);
})().catch((e) => { console.error('CHECK CRASHED', e); process.exit(2); });
