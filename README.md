# Loretile

A learning platform built on a knowledge graph: small learning objects, a
per-learner mastery model, and an AI tutor that works on top of the graph.
It also works as a graph tool for any ontology. It runs behind its own
server: the server holds the LLM gateway and its token for everyone, keeps
the graphs in one SQLite file and judges every change.

Live: https://loretile.com

## Quick start

### Docker

    docker run -p 8080:8080 -v loretile:/var/lib/loretile \
      -e LLM_URL=https://api.deepseek.com/chat/completions \
      -e LLM_MODEL=deepseek-chat \
      -e LLM_TOKEN=sk-... \
      ghcr.io/smogstate/loretile:latest

Open http://localhost:8080/. The browser calls the server's `api/`, which
adds the token; users never see a key. There is no login: run it behind
your auth proxy.

For more than a few settings, put them in one EDN file and point
`LORETILE_CONFIG` at it, as `file:///…` (mount it into the container). It
is re-read every 10 seconds. Every key in it can be overridden from the
environment: `[:llm :token-ttl-ms]` is `LLM_TOKEN_TTL_MS`. Graphs live in
one SQLite file (`GRAPHS_URL=sqlite:///var/lib/loretile/loretile.sqlite3`;
mount a volume there). All settings, including a token provider function,
are in [server/config.example.edn](server/config.example.edn); installation
and every setting, explained: [docs/installation.md](docs/installation.md).

    docker run -p 8080:8080 -v loretile:/var/lib/loretile \
      -v /etc/loretile:/etc/loretile:ro \
      -e LORETILE_CONFIG=file:///etc/loretile/config.edn \
      ghcr.io/smogstate/loretile:latest

## Build

Needs Node 26 and Java 25 (shadow-cljs and the server).

    make dev                      # rebuild the app as you edit (shadow-cljs watch) …
    make server CONFIG=file:///…  # … and, in a second terminal, serve it behind its server
    make test                     # unit tests + codebase-graph check
    make test-server              # the server's tests
    make checks                   # every browser check (each starts a server)
    make docker                   # the Docker image

Comments in the code cite `wiki/*.md` pages. Those design notes are not
published.

## Licence

Copyright © 2026 smogstate. Licensed under the GNU Affero General Public
License v3.0 or later — see [LICENSE](LICENSE). Third-party files are listed
in [THIRD_PARTY.md](THIRD_PARTY.md).

Additional permission under GNU AGPL version 3 section 7: if you modify this
Program, or any covered work, by linking or combining it with ClojureScript,
malli, or any other library licensed under the Eclipse Public License 1.0 or
2.0 (or a modified version of such a library), containing parts covered by
the terms of the Eclipse Public License, the licensors of this Program grant
you additional permission to convey the resulting work. Corresponding Source
for a non-source form of such a combination shall include the source code for
the parts of those libraries used as well as that of the covered work.
