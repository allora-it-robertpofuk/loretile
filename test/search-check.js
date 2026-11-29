// Search modes (wiki/Graph-Store.md): verbatim — the text as written (a phrase);
// semantic — by meaning (the query's vector against the vectors the server's
// background embedder made); hybrid (default) — words fused with meaning.
// The server's search (api/graphs/<id>/search). Embeddings come from a fake
// gateway here: the join topic's wording («склеивает») and the query
// «соединение данных» → [1,0], everything else → [0,1].
// Usage: node test/search-check.js (it starts the server: test/lib/app.js)
const http = require('http');
const { startApp, demoLog } = require('./lib/app');
let failures = 0;
const check = (ok, name) => { console.log((ok ? 'PASS' : 'FAIL') + ' ' + name); if (!ok) failures++; };
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

(async () => {
  let embedded = 0;
  const gateway = http.createServer((req, res) => {
    let body = '';
    req.on('data', (c) => (body += c));
    req.on('end', () => {
      const input = JSON.parse(body).input;
      embedded += input.length;
      res.writeHead(200, { 'content-type': 'application/json' });
      res.end(JSON.stringify({ data: input.map((t, index) => ({ index, embedding: /склеива|соединение данных/i.test(t) ? [1, 0] : [0, 1] })),
                               usage: { total_tokens: 10 } }));
    });
  });
  await new Promise((ok) => gateway.listen(0, ok));
  const app = await startApp({ shape: 'openai-compat',
    env: { LLM_EMBED_URL: `http://127.0.0.1:${gateway.address().port}/v1/embeddings`, LLM_EMBED_MODEL: 'emb' } });
  try {
    await app.seed('demo', demoLog('sql.ru'));
    // the background embedder fills the vectors (it polls every 5 s)
    for (let i = 0; i < 240 && embedded <= 20; i++) await sleep(250);
    await sleep(2000);
    const s = async (q, mode) => {
      const rows = await fetch(`${app.base}api/graphs/demo/search?q=${encodeURIComponent(q)}${mode ? '&mode=' + mode : ''}`).then((r) => r.json());
      return rows.map(([id, cls, title, short, parent, score]) => ({ id, class: cls, title, short, parent, score }));
    };

    const v1 = await s('склеивает строки двух таблиц', 'verbatim');
    check(v1.length > 0 && v1[0].id === 'join', `verbatim: the phrase as written finds «join» (${v1.map((h) => h.id).join(', ')})`);
    const v2 = await s('таблиц двух строки склеивает', 'verbatim');
    check(!v2.some((h) => h.id === 'join'), `verbatim: the same words out of order are not the phrase (${v2.map((h) => h.id).join(', ') || 'none'})`);
    const sem = await s('соединение данных', 'semantic');
    check(sem.length > 0 && (sem[0].id === 'join' || sem[0].parent === 'join'), `semantic: by meaning — no shared word with the definition — finds a JOIN topic first (${sem.slice(0, 3).map((h) => h.id).join(', ')})`);
    const wordsOnly = await s('соединение данных', 'verbatim');
    check(!wordsOnly.some((h) => h.id === 'join'), 'verbatim does not find what only the meaning holds');
    const hy = await s('соединение данных');
    check(hy.length > 0 && (hy[0].id === 'join' || hy[0].parent === 'join'), `hybrid (the default) finds by meaning too (${hy.slice(0, 3).map((h) => h.id).join(', ')})`);
    const hy2 = await s('GROUP BY');
    check(hy2.some((h) => h.id === 'group-by' || h.parent === 'group-by'), `hybrid finds by words too (${hy2.slice(0, 3).map((h) => h.id).join(', ')})`);
    const calls = embedded;
    await s('соединение данных', 'semantic');
    check(embedded === calls, 'a query asked again is not embedded again');
  } catch (e) {
    console.log('CHECK CRASHED', e); failures++;
  } finally {
    await app.stop();
    gateway.close();
  }
  console.log(failures ? `search: ${failures} FAILED` : 'search: OK');
  process.exit(failures ? 1 : 0);
})();
