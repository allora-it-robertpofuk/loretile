# Loretile

Learning platform: knowledge graph of small learning objects, per-learner mastery model, AI tutor on top of the graph. Since 2026-10-14 also a graph tool for ANY ontology (a graph = a profile + its log; `learning` is one profile). Named 2026-09-03 (the earlier working name Tessella failed the trademark check). Repo: github.com/smogstate/loretile-private (working repo, has the wiki). Public AGPL copy without `wiki/`: github.com/smogstate/loretile, updated by `make publish` (one squashed snapshot commit per run).

## Where things are

- **Wiki** `wiki/` (start at `wiki/Home.md`) — every decision. Data model: `wiki/Data-Model.md`. Ontologies: `wiki/Profiles.md`; the ontology as its own graph (2026-11-19, in progress): `wiki/Ontology-Graph.md`; one fold for every graph, a property graph: `wiki/Property-Graph.md`; graphs kept by the server (2026-11-20; edits server-first since 2026-11-24): `wiki/Graph-Sync.md`; graphs of 40 000 nodes — event store + SQLite projection on the server (2026-11-28: server only, no browser-only mode; the browser applies the server's rows): `wiki/Graph-Store.md`.
- **How the code is built, area by area** → `wiki/Code.md` (read the section before changing an area; the design page says why; run the area's checks after):

| area | how it is built | decided in | checks (`test/<name>-check.js`) |
|---|---|---|---|
| Toolchain, schema, fold, store | `wiki/Code.md#toolchain-and-the-core` | `wiki/Architecture.md` · `wiki/Data-Model.md` | `npm test` (fold_test), storage, review, then every check |
| Map, editor, layout, removal · the map at scale (ticks write the svg directly) | `wiki/Code.md#the-map-and-the-editor-uicljs` | `wiki/UX.md` | map, editor, edit, scale |
| Intake chat, attachments, intake review | `wiki/Code.md#the-intake-chat-chatcljs-llmcljs` | `wiki/Authoring.md` | intake, split, steps, chat, formats, pdf, tools, locale, marks (+ ontology, interview, gaps, probe: the prompts are profile-aware) |
| Assistant sittings | `wiki/Code.md#assistant-sittings-sessioncljs` | `wiki/Assistant-Design-2026-10-02.md` | session |
| Demo graphs | `wiki/Code.md#demo-graphs` | `wiki/Continuous-Learning.md` | fold_test `demo-log-is-sound`; every browser check loads the SQL demo |
| Several graphs · ONE Graphs view (open, rename, export, archive — a `:archived` graph property, out of the list and back — delete — on the server, for good, `DELETE /api/graphs/<id>` (its id kept: 410 for it afterwards), refused for an ontology another graph uses; the server's list is the truth for titles, archived and which demos are offered; one «new graph» form with an ontology choice; a first visit lands here; the drawer only navigates) | `wiki/Code.md#several-graphs` | `wiki/Continuous-Learning.md` §9 | graphs, archive, catalog, ontology-graph |
| Publish and pin | `wiki/Code.md#publish-and-pin` | `wiki/Data-Model.md` | course, integrity, fold_test |
| Two hats, catalog | `wiki/Code.md#two-hats` | `wiki/Continuous-Learning.md` | catalog, guide |
| Learner loop | `wiki/Code.md#the-learner-loop-learncljs` | `wiki/MVP.md` M1–M4 | learn, integrity, catalog, exercise, marks, links |
| Tours | `wiki/Code.md#walkthroughs-tourcljs` | `wiki/UX.md` | tour |
| Exercises, sandboxing, bench | `wiki/Code.md#exercises-exercisecljs` | `wiki/Exercises.md` · `wiki/Security-Review-2026-10-03.md` | exercise, bench, learn |
| Ontology profiles | `wiki/Code.md#ontology-profiles` | `wiki/Profiles.md` | ontology, fold_test |
| Ontology import from Turtle (Protégé, TopBraid, VocBench → a profile) | `wiki/Code.md#ontology-import-turtle` | `wiki/Profiles.md` § Ontology import | import, fold_test |
| Undo / redo: a reversing change appended, this session's stacks per graph, Ctrl+Z / Ctrl+Shift+Z | `wiki/Code.md#undo-and-redo` | — | undo, fold_test `an-edit-is-reversed-not-erased` |
| The one door: documents → type/relation cards in an ontology graph; a triage card when nothing is open | `wiki/Code.md#the-one-door-documents-into-graphs` | `wiki/Ontology-Graph.md` slice 3 | vocab-intake (+ intake, formats, pdf, split via `passTriage`) |
| The property-graph core (`change` event with ops) · the ontology as an ordinary graph (types = nodes, relations = edges, vocabulary read out of it), node properties and relation words in the popup, data graphs bound by a copy, never-break sync, migration at load | `wiki/Code.md#the-ontology-as-its-own-graph` | `wiki/Ontology-Graph.md` | ontology-graph, fold_test `an-ontology-is-an-ordinary-graph` (+ ontology, interview, probe, graphs) |
| The graph store: delta fold through `fold/Reader`, the server's SQLite projection (`projection.clj`, guarded under the lock), FTS search; the event store `events.clj` behind its `Events` protocol — SQLite, the projection's own file (`[:graphs :url]` sqlite://…). The browser keeps no log and folds nothing: it applies the server's rows | `wiki/Code.md#the-server-optional-backend` | `wiki/Graph-Store.md` | search, server, graphs, genesis (the tool: a projection with no events → a proven genesis log, `clojure -M:genesis`), `make test-server`, fold_test `demo-log-is-sound`; measure: scale40k-server |
| Graphs kept by the server: SERVER-FIRST edits (provisional until confirmed, refusals and an unreachable server take them back, no conflict cards), «На сервере» in the Graphs view | `wiki/Code.md#the-server-optional-backend` | `wiki/Graph-Sync.md` | sync, server, `sync_merge_test` |
| What a model reads: descriptions, owner, inferred links, RDF export | `wiki/Code.md#what-a-model-reads` | `wiki/Profiles.md` § What a model reads | meaning, gaps, fold_test |
| Authors: who added and changed what (`:ev/actor`, `author-named`, Settings name) | `wiki/Code.md#authors` | `wiki/Profiles.md` § What a model reads | author, fold_test |
| Competency questions · interview (the interview door: build by talking → an ontology graph + content cards) · gaps card · probe | `wiki/Code.md#competency-questions` | `wiki/Profiles.md` § Competency questions | ontology, interview, gaps, probe |
| MCP server · the loretile graph | `wiki/Code.md#the-mcp-server` | `wiki/Profiles.md` § Dogfood | `make mcp`, `build.py --check`, fold_test `loretile-graph-is-sound` |
| The four events (answer, promote, split, deprecate) | `wiki/Code.md#the-four-events-nothing-wrote` | `wiki/Data-Model.md` | topic-actions, fold_test `the-four-events-have-guards` |
| Tools, one assistant by screen, guide, actions | `wiki/Code.md#tools--one-assistant-mode-by-screen` | `wiki/Assistant.md` · `wiki/Assistant-Design-2026-10-02.md` | tools, guide, build |
| Links between learning objects | `wiki/Code.md#links-between-learning-objects` | `wiki/Data-Model.md` | links |
| Reader marks | `wiki/Code.md#reader-marks` | — | marks |
| Token budget | `wiki/Code.md#token-budget` | `wiki/Ethics.md` | budget |
| The graph as it stood: a bitemporal cut over the log (`:ev/ts` made, `:ev/recorded` taken in), a clock on the map, editing absent in the past | `wiki/Code.md#the-graph-as-it-stood` | `wiki/Data-Model.md` § Bitemporal | asof, fold_test `the-graph-as-it-stood` |
| Changesets: TEXT that changes a graph, posted to the server with its graph id in the header (`POST /api/changesets`, Bearer token); the graph's pending ones in a badge and the drawer; picked — the assistant reads it against the graph: new topics, edits and removals of existing ones as cards; applied = a source `changeset:<id>` | `wiki/Code.md#changesets` | `wiki/Changesets.md` | changeset (+ sync, tools, intake) |
| Re-upload card (sorted by quote) · staleness on material | `wiki/Code.md#re-upload-card` | `wiki/Decisions-2026-10-02.md` #7 · `wiki/Profiles.md` § Where the graph wins | reupload, version, fold_test `staleness-lives-on-material` `a-new-version-flags-only-what-changed` |
| i18n · locale of new content | `wiki/Code.md#i18n` | `wiki/Decisions-2026-10-02.md` #12 | i18n (in `make test`), lang, locale |
| Concept vectors: from the server's api/embed — its gateway's model ([:llm :embed-url]), else its local model (`server/…/embed.clj`, files from `make model`); the browser loads no model | `wiki/Code.md#concept-vectors-vectorscljs` | `wiki/Vectors.md` | vectors, embed |
| Tests · the image · smoke | `wiki/Code.md#tests` | — | `make smoke`, landing |
| Building without shadow-cljs (no Clojars) | `wiki/Code.md#building-without-shadow-cljs` | — | — |

- **The codebase as a graph** — `.mcp.json` serves `kg/loretile/loretile.edn` as the `loretile` MCP server with `--sources .` (run `make mcp` once; `out/` is gitignored). `describe-ontology`, then `search-nodes` / `open-node` / `list-edges` (modules, features, events, stores, gates, rules, decisions and who depends on, writes or verifies what); `read-source` / `search-sources` open the file behind a node. Ask it before grepping for "who writes this event / keeps this key / checks this feature".

## Code map

CLJS SPA, kintale toolchain: shadow-cljs + reagent + malli. The app needs its server: `make dev` (shadow-cljs watch; `make engines` once first copies PGlite/Pyodide and fetches the server's embedding model into `public/models/`) and, beside it, `make server CONFIG=…` → http://localhost:8080. A page the server did not serve shows only «needs its server».

- `schema.cljc` — the ONE event (`change`) and the class shapes, the one contract · `ops.cljc` — every kind of write, as a `change` · `fold.cljc` — the KG IS a fold over changes, nodes filed by `:is`; guards run before append · `store.cljs` — the graphs this device opened (registry + settings in localStorage), each its server seed plus the queue of unconfirmed edits; export/import log.edn
- `profile.cljc` — ontology profiles (`learning` built in) · `graph_tools.cljc` — the read tools shared by the in-app assistant and `mcp.cljs` (read-only stdio MCP server, `make mcp`) · `agent_md.cljc` — markdown export for an agent
- `ui.cljs` — map, panels, course panel, catalog, `#/ontology`, `#/settings` · `chat.cljs` + `llm.cljs` — the assistant (intake, interview, gaps, probe, build-from-material), every call through the server's api/llm · `session.cljs` — assistant sittings
- `server/` — the Loretile server (Clojure, JDK `HttpServer` on virtual threads): serves `public/`, holds the LLM gateway token and the graphs (event store + projection, one SQLite file) behind `api/`; `config.clj` is the ONE list of settings (EDN file at `LORETILE_CONFIG`, a path or file://, re-read every 10s; every key overridable from env, `[:llm :token-ttl-ms]` → `LLM_TOKEN_TTL_MS`). It writes `<meta name="loretile-backend">` into index.html; `llm/backend` reads it — absent, the app shows only «needs its server». It seeds the demo graphs once into an empty database (`[:app :demos]`, `[:app :demos-locale]`).
- `learn.cljs` — learner loop as a feed · `exercise.cljs` — executed exercises (PGlite, Pyodide workers; `public/js/pyrunner.js`, `pgrunner.js`) · `tools.cljs` / `tool_defs.cljs` / `guide.cljs` — tool registry, tools, learner-mode assistant · `tour.cljs` · `vectors.cljs` · `i18n*.cljs`

## Rules an edit can break

- **Every event is a `change`, built by `ops.cljc`, and passes schema + guard before append**; imported logs are validated event by event. A new kind of write → an `ops` constructor, its rule in `fold/op-problem` (or `change-problem` for the whole change), a class shape in `schema/class-schemas` if it is a new class, a writer in the UI (the loretile graph's `check-cqs` asks «which module makes this kind of write?»). Never write a raw old-style event (`:concept-accepted` …): the schema refuses it, and a seeded log containing one is set aside at load.
- **Every storage write goes through `store/write!`** (localStorage: the registry, settings) — it reports failure into `last-error`; graph switches abort on a failed registry write. Checks read a graph's log through `await window.loretileLog(id?)` (the server's), never raw storage.
- **i18n**: every UI string via `(t :ui/…)` / `(t :chat/…)` with ru+de+en; LLM prompts stay Russian, marked `;; i18n-ignore`; closed vocabularies via `i18n/enum-label`, NEVER `(name kind)` in the DOM. Gate `node test/i18n-check.js` (in `make test`).
- **New content in the graph's language**: stamp `:locale (store/locale-for-new)`; never hardcode "ru" (a course deals only items in its own locale).
- **Absence, never disabled**: a control that cannot act is not rendered (empty-graph rail, learning chrome on a non-learnable profile).
- **New settings are sections of `#/settings`** (`ui/settings-page`), never modals.
- **Learning relation ids are reserved** (`requires`, `generalizes`, `is-confused-with`, `part-of`, `see-also`) — a custom profile cannot use them. Gaps of competency questions are COMPUTED by the fold, never a model's opinion.
- **Intake is two-step**: concepts first, then the model judges engine-proposed pairs (`fold/edge-candidates`) — never free-form edges over a document.
- **Exercise verdicts run in a clean, locked-down worker** (`ex/judged`); never weaken the lockdown in `pyrunner.js` / `pgrunner.js` (wiki/Security-Review-2026-10-03.md).
- **Tools show a model question counts, never stems, options or keys.** The MCP server has no write tool.
- **No browser-only mode**: the app is only what the server serves — the `loretile-backend` meta is ONLY the server's (never in `public/index.html`); no API key, provider or model lives in the browser. The server's settings live only in `server/src/loretile/server/config.clj` `spec` — a setting added or changed there gets its row in `docs/installation.md` (the operator's page) and `server/config.example.edn`.
- **Every model call goes through `llm/admit`** (daily token budget, fails closed).
- **The browser keeps no log and runs no fold**: `store/kg` is the server's rows; `graph-events` / `@events` are only the QUEUE of unconfirmed edits — never fold them; ask the server (`sync/view`, `store/fetch-log`) for what needs history (wiki/Graph-Store.md § Backend mode).
- **A write's answer is read with `store/after!`** (`after-all!` for several): `append!`, `append-to-log!`, `bind!`, `add-to-ontology!`, `migrate!`, `undo!` … return a PROMISE — `(when (nil? (store/append! e)) …)` silently never runs. Fire-and-forget calls need nothing.
- **Generated files — edit the generator, rerun, commit the output**: demo graphs `kg/demo/build*.py` → `kg/demo/*.edn` (served as `public/demo/`) (translations inline, same ids across locales); the codebase graph `python3 kg/loretile/build.py` → `kg/loretile/loretile.edn` — `make test` runs `--check` and FAILS when it no longer matches the code (requires, event writers, storage keys, docstrings, checks). Rerun it after changing any of those.
- **Keep `wiki/Code.md` current**: a new feature or a changed decision gets its paragraph there (and a rule here only if an edit elsewhere can break it).

## Gotchas

- CLJS regex literals have no `u` flag — `\p{L}` matches nothing; use explicit classes / split on spaces and punctuation.
- A controlled input whose value flows through parent props drops fast keystrokes (the map redraws every physics tick) — `grow-textarea`, the palette's `.cmd-input`, the pencil edit forms and the add forms are semi-controlled for that reason.
- Never deref an atom inside a lazy `for` in a render — the component never re-renders; deref once at the top.
- A render reads a node's spot with `ui/pos` (live, off the sim's node), never `(get @positions id)` — past 150 nodes `positions` is only republished when the layout settles.
- The map sim measures `svg.graph`, never the first svg (rail icons are svgs). A ghost/button inside the map needs `:on-pointer-down` stopPropagation or the svg's pointer capture eats the click.
- An orbit chip's hit circle (`ui/orbit-chip`, 44 px) must CLEAR the node (`d − 22 > R`): drawn on top, an overlap turns a tap on the selected topic into a removal (map-check asserts it).
- Release (Closure advanced) drops a `.bind(...)` whose result is unused — it takes it for `Function.prototype.bind`. Use the result (sqlite-wasm's `stmt.bind` returns the statement).
- A `p/let` body awaits EVERY form in it: a background promise started there holds the chain until it settles — start it inside a plain `let`.
- `loretile.export` is a reserved word in JS output — hence `agent_md.cljc`.

## Tests

- `make test` — fold tests (`npm test`), i18n check, the loretile graph's `--check`. `make mcp` builds + checks the MCP server. `make smoke` boots the release bundle headless.
- Browser e2e: every check starts its own server through `test/lib/app.js` (a free port, a fresh SQLite file, `demos: true` to have the demo graphs; it fakes the model in the page at `api/llm` / `api/embed`, seeds graphs with `app.seed`, waits with `app.loaded(page)`). Build `public/` first (`make dev` or `make release`), then `make checks` runs EVERY check (`J=…` at a time, default 8; logs in `out/checks/`) or `node test/<name>-check.js` one (needs /usr/bin/google-chrome; the list is in `wiki/Code.md` § Tests). Every browser check pins `loretile-locale=ru` and the three tour seen-flags in its localStorage setup, or the tour overlay eats its clicks. A check that uploads a non-ASCII-named fixture launches Chromium with `env: {...process.env, LANG: process.env.LANG || 'C.UTF-8'}` — with no LANG (cloud sessions) the upload silently does nothing.
- No Clojars (cloud sessions)? `wiki/Code.md` § Building without shadow-cljs.

## Release and deploy

- The ONE release artifact is the Docker image: `make bundle` builds its `public/` (release main.js, engines, demo logs, the embedding model, the version stamped); `make smoke` boots the release bundle behind the server, with and without demos.
- `.github/workflows/build.yml` (public repo only): every push to master there — i.e. every `make publish` — tags `0.{commits}.{tags already on the commit}` (first build `.0`), runs `make test smoke`, pushes the image to ghcr.io (a failed push fails the build) and makes a GitHub release naming it; a failed build drops its tag.
- `Dockerfile` → the app with its server, `docker run -p 8080:8080 -e LORETILE_CONFIG=… ghcr.io/smogstate/loretile:<version>`; `build.yml` pushes it. Settings: `server/config.example.edn`. `make server CONFIG=…` runs it locally; `node test/server-check.js` (after `make release`) checks backend mode, the token refresh and the env overrides. **ONE server process per SQLite file** — never two containers on the same database, a deploy included (stop, then start): its locks live in one JVM and two processes would race each other's batches (wiki/Graph-Store.md § Events, projection, versions, writers).
- `make deploy-landing` → the landing at https://loretile.com (its buttons lead to running it yourself; there is no hosted app). COMMIT BEFORE DEPLOYING — deploy refuses a dirty tree. No new deps without need.

**This project does not use Loom** — ignore the workspace-level Loom instructions here.
