# Installing and configuring Loretile

Loretile is one server that serves the app and its `api/`: it holds the
model gateway and its token, keeps every graph in one SQLite file and judges
every change. The browser holds no key and no data of its own. There is no
login: run it behind your auth proxy.

- [Run it with Docker](#run-it-with-docker)
- [Configuration](#configuration)
- [The model](#the-model)
- [Concept vectors (embeddings)](#concept-vectors-embeddings)
- [Graphs and the database](#graphs-and-the-database)
- [Demo graphs](#demo-graphs)
- [Changesets](#changesets)
- [All settings](#all-settings)
- [Build and run from source](#build-and-run-from-source)

## Run it with Docker

    docker run -p 8080:8080 -v loretile:/var/lib/loretile \
      -e LLM_URL=https://api.deepseek.com/chat/completions \
      -e LLM_MODEL=deepseek-chat \
      -e LLM_TOKEN=sk-... \
      ghcr.io/smogstate/loretile:latest

Open http://localhost:8080/. `GET /api/health` answers `ok` once it is up.

- **Image:** `ghcr.io/smogstate/loretile:<version>` (or `:latest`). Each
  release on GitHub names its image.
- **Data:** the graphs live in `/var/lib/loretile/loretile.sqlite3`. Mount a
  volume there, or every graph is gone with the container.
- **One process per database.** Never run two containers on the same SQLite
  file, a rolling deploy included: stop the old one, then start the new one.
- **Access:** anyone who reaches the server can read, change, archive and
  delete every graph. Put it behind an auth proxy.

## Configuration

Settings come from three places; a later one wins:

1. built-in defaults;
2. an EDN file named by `LORETILE_CONFIG` (`file:///path/config.edn` or a
   plain path) — re-read every 10 seconds, so most changes need no restart
   (the port does);
3. the environment: each setting's path, joined with `_` and upper-cased —
   `[:llm :token-ttl-ms]` is `LLM_TOKEN_TTL_MS`.

A config file, mounted read-only:

    docker run -p 8080:8080 -v loretile:/var/lib/loretile \
      -v /etc/loretile:/etc/loretile:ro \
      -e LORETILE_CONFIG=file:///etc/loretile/config.edn \
      ghcr.io/smogstate/loretile:latest

At start, a file the server cannot read or that does not fit the settings
stops it; later, such a file is reported in the log and the last good config
stays in force.
[server/config.example.edn](../server/config.example.edn) shows every
setting with comments.

## The model

Every model call from the browser goes to the server's `api/llm`, which adds
the token and forwards it to `[:llm :url]`.

```edn
:llm {:url "https://api.deepseek.com/chat/completions"
      :shape :openai-compat        ; or :anthropic for a /v1/messages endpoint
      :model "deepseek-chat"
      :max-output 8192}            ; the longest reply the model allows (optional)
```

- **`:shape`** — `:openai-compat` for any OpenAI-style
  `/chat/completions` (OpenAI, DeepSeek, Yandex, OpenRouter, a local vLLM or
  Ollama…), `:anthropic` for Anthropic's `/v1/messages`.
- **The token**, one of:
  - `:token "…"` (or `LLM_TOKEN`) — a fixed token;
  - `:token-provider-file "file:///etc/loretile/token.clj"` — a Clojure file
    whose last form is a function returning the token
    ([server/token.example.clj](../server/token.example.clj));
  - `:token-provider my.ns/fn` — the same function, on the classpath.

  A provider returns a string, or `{:token … :expires-at …}` /
  `{:token … :expires-in-ms n}`; without an expiry the token is kept for
  `:token-ttl-ms` (an hour). It is refreshed at 80% of its life, and at once
  when the gateway answers 401.
- **The header:** `Authorization: Bearer <token>` by default
  (`:auth-header`, `:auth-prefix` change it).
- **Spend:** each browser counts the day's tokens against its own budget
  (Settings → Tokens per day) and refuses a call that would cross it.

## Concept vectors (embeddings)

Vectors let search and the assistant find topics by meaning, across
languages. The server makes them, from one of two sources:

1. **An embeddings endpoint**, when `[:llm :embed-url]` is set — any
   OpenAI-style `/embeddings`:

   ```edn
   :llm {:embed-url   "https://api.openai.com/v1/embeddings"
         :embed-model "text-embedding-3-small"
         :embed-daily-tokens 1000000}   ; the server's daily cap (≈ chars/4)
   ```

   It is called with the same token as the model. The daily cap fails
   closed: past it nothing is embedded until the next day (UTC), and search
   goes by words.

2. **The built-in local model**, otherwise:
   `Xenova/paraphrase-multilingual-MiniLM-L12-v2` (int8 ONNX, about 118 MB,
   384 dimensions, 50+ languages), run inside the server — no tokens, no
   network. The image carries it.

   - Another sentence-transformers model in ONNX: set
     `[:embed :local-model]` to its id and put its files in
     `<public-dir>/models/<id>/` — `config.json`, `tokenizer.json`,
     `tokenizer_config.json`, `onnx/model_quantized.onnx`. The vector is the
     mean over the tokens, as sentence-transformers models expect.
   - `:embed {:local-model ""}` turns it off: search then goes by words.

Changing the model is safe: vectors are kept per model, so the graphs are
embedded again under the new one.

DeepSeek, for one, has no embeddings endpoint: with DeepSeek as the model,
leave `:embed-url` unset and the local model makes the vectors.

## Graphs and the database

```edn
:graphs {:url "sqlite:///var/lib/loretile/loretile.sqlite3"}
```

- One SQLite file holds every graph: its events (the truth, append only) and
  the projection the server answers reads from. The projection is rebuilt
  from the events when it is lost or the code that writes it changed.
- **Backup:** copy the file while the server is stopped, or use SQLite's
  online backup (`sqlite3 loretile.sqlite3 ".backup backup.sqlite3"`).
- **Default:** `sqlite://data/loretile.sqlite3`, relative to the working
  directory; the image sets `/var/lib/loretile/loretile.sqlite3`.
- In the Graphs view a graph can be **archived** (out of the list, kept
  whole, brought back any time) or **deleted** (from the server, for good;
  refused while another graph uses it as its ontology). A deleted graph's id
  is kept: the server answers `410 Gone` for it, so an edit still on its way
  or another browser cannot bring it back.

## Demo graphs

With `[:app :demos true]` (the default) the server seeds three demo graphs —
SQL for analysts, information security, vineyard basics — once, on its first
start, into an EMPTY database. Everyone shares them.

- `[:app :demos-locale]` — their language: `"ru"` (default), `"de"` or `"en"`.
- `[:app :demos false]` — no demo graphs, and the app offers none.

## Changesets

Text that changes a graph — posted by CI or a tool, with the graph's id in
its front matter — waits in the graph until an author picks it up.

```edn
:changesets {:token "…"}   ; CHANGESETS_TOKEN
```

`POST /api/changesets` with `Authorization: Bearer <token>`; without a token
posting is off.

## All settings

| setting | environment | default | what |
|---|---|---|---|
| `[:server :port]` | `SERVER_PORT` | `8080` | port (read at start) |
| `[:server :public-dir]` | `SERVER_PUBLIC_DIR` | `"public"` | the app's files |
| `[:config :reload-ms]` | `CONFIG_RELOAD_MS` | `10000` | how often the config file is re-read |
| `[:app :demos]` | `APP_DEMOS` | `true` | seed the demo graphs into an empty database |
| `[:app :demos-locale]` | `APP_DEMOS_LOCALE` | `"ru"` | their language |
| `[:llm :url]` | `LLM_URL` | — | the model endpoint |
| `[:llm :shape]` | `LLM_SHAPE` | `:openai-compat` | `:openai-compat` or `:anthropic` |
| `[:llm :model]` | `LLM_MODEL` | — | the model's name |
| `[:llm :max-output]` | `LLM_MAX_OUTPUT` | — | the longest reply the model allows |
| `[:llm :timeout-ms]` | `LLM_TIMEOUT_MS` | `300000` | one call's timeout |
| `[:llm :token]` | `LLM_TOKEN` | — | a fixed token |
| `[:llm :token-provider]` | `LLM_TOKEN_PROVIDER` | — | a function on the classpath returning the token |
| `[:llm :token-provider-file]` | `LLM_TOKEN_PROVIDER_FILE` | — | a Clojure file whose last form is that function |
| `[:llm :token-ttl-ms]` | `LLM_TOKEN_TTL_MS` | `3600000` | a token's life when the provider gives none |
| `[:llm :auth-header]` | `LLM_AUTH_HEADER` | `"Authorization"` | the header the token goes in |
| `[:llm :auth-prefix]` | `LLM_AUTH_PREFIX` | `"Bearer "` | what precedes it |
| `[:llm :embed-url]` | `LLM_EMBED_URL` | — | an OpenAI-style `/embeddings`; unset: the local model |
| `[:llm :embed-model]` | `LLM_EMBED_MODEL` | — | its model's name |
| `[:llm :embed-daily-tokens]` | `LLM_EMBED_DAILY_TOKENS` | `1000000` | the server's daily embedding cap |
| `[:embed :local-model]` | `EMBED_LOCAL_MODEL` | `"Xenova/paraphrase-multilingual-MiniLM-L12-v2"` | the local model; `""` turns it off |
| `[:changesets :token]` | `CHANGESETS_TOKEN` | — | the token to post changesets |
| `[:graphs :url]` | `GRAPHS_URL` | `"sqlite://data/loretile.sqlite3"` | the SQLite file |

## Build and run from source

Needs Node 26, Java 25 and the Clojure CLI.

    make engines                  # once: exercise engines, the local embedding model
    make dev                      # rebuild the app as you edit …
    make server CONFIG=file:///…  # … and serve it with its server (http://localhost:8080)

    make release                  # the release build of the app
    make smoke                    # boot it behind the server, headless
    make docker                   # the image
