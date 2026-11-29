.PHONY: install engines model test-server dev release test checks mcp server docker smoke bundle check-landing clean-tree deploy-landing cert-status publish

# loretile.com — Object Storage website bucket behind Yandex Cloud DNS
# (zone loretile-com: ANAME apex → bucket, _acme-challenge CNAMEs → managed
# cert loretile-com covering apex + www). www.loretile.com is a second
# bucket whose only job is a 301 to the apex — deploy ONLY here.
# The landing only: the app needs its server (the Docker image).
BUCKET := loretile.com
ENDPOINT := https://storage.yandexcloud.net/$(BUCKET)

# Version stamp = git short hash: what the landing and the bundle say they
# are — so a deploy must BE that commit: clean-tree refuses a dirty tree.
GIT_COMMIT := $(shell git log -1 --format='%h' 2>/dev/null || echo "dev")

clean-tree:
	@git diff --quiet HEAD -- . || \
		(echo "Deploy refused — uncommitted changes; commit first:" && git status --short -- . && exit 1)

install:
	npm install

# Exercise runtimes (wiki/Exercises.md), served from js/ like pdf.js but
# copied from node_modules rather than committed (~30 MB of wasm):
# PGlite (real Postgres) finds its .wasm/.data next to index.js; Pyodide
# (Python) is loaded by the committed worker js/pyrunner.js from js/pyodide/.
PGLITE := node_modules/@electric-sql/pglite/dist
PYODIDE := node_modules/pyodide
# The server's embedding model (concept vectors with no embeddings gateway
# configured: server/src/loretile/server/embed.clj). Fetched once from Hugging
# Face at a pinned revision into public/models/, not committed (~118 MB).
EMBED_MODEL := Xenova/paraphrase-multilingual-MiniLM-L12-v2
EMBED_REV := 2c4055b12046f11709e9df2c122e59ffbdc2f900
EMBED_DIR := public/models/$(EMBED_MODEL)
EMBED_FILES := config.json tokenizer.json tokenizer_config.json onnx/model_quantized.onnx
engines: install
	@mkdir -p public/js/pglite public/js/pyodide
	@cp $(PGLITE)/*.js $(PGLITE)/*.wasm $(PGLITE)/pglite.data public/js/pglite/
	@cp $(PYODIDE)/pyodide.mjs $(PYODIDE)/pyodide.asm.mjs $(PYODIDE)/pyodide.asm.wasm \
	    $(PYODIDE)/python_stdlib.zip $(PYODIDE)/pyodide-lock.json public/js/pyodide/
	@$(MAKE) --no-print-directory model

model:
	@for f in $(EMBED_FILES); do \
	  [ -s $(EMBED_DIR)/$$f ] && continue; \
	  mkdir -p $$(dirname $(EMBED_DIR)/$$f); echo "fetching $(EMBED_MODEL) $$f"; \
	  curl -sfL -o $(EMBED_DIR)/$$f.part https://huggingface.co/$(EMBED_MODEL)/resolve/$(EMBED_REV)/$$f \
	    && mv $(EMBED_DIR)/$$f.part $(EMBED_DIR)/$$f || { rm -f $(EMBED_DIR)/$$f.part; exit 1; }; \
	done

dev: engines
	npx shadow-cljs watch app

release: engines
	npx shadow-cljs release app

test:
	npx shadow-cljs compile test && node out/test.js
	@node test/i18n-check.js
	@python3 kg/loretile/build.py --check

# every browser check, J at a time; each starts its own server (test/lib/app.js)
# over public/ — build it first (`npm run dev` or `make release`). One log per
# check in out/checks/, the summary in out/checks/summary.txt
J ?= 8
# the server's tests (projection, event store)
test-server:
	cd server && clojure -M:test

checks:
	@mkdir -p out/checks
	@ls test/*-check.js | grep -v -e i18n-check -e mcp-check -e landing-check -e scale40k-server-check \
	  | xargs -P $(J) -I{} sh -c 'n=$$(basename {} -check.js); if CLJ_CONFIG=$$(mktemp -d) timeout 600 node {} > out/checks/$$n.log 2>&1; then echo "OK   $$n"; else echo "FAIL $$n"; fi' \
	  | tee out/checks/summary.txt
	@! grep -q FAIL out/checks/summary.txt

# the MCP server over a log.edn — `claude mcp add loretile -- node $(PWD)/out/mcp.js /path/to/log.edn`
mcp:
	npx shadow-cljs release mcp
	@node test/mcp-check.js

# The Loretile server (server/, wiki: CLAUDE.md § Release and deploy) over
# public/ as it stands — beside `make dev`, or after `make release`.
# CONFIG=file:///path/config.edn; settings also from env
server:
	cd server && SERVER_PUBLIC_DIR=$(CURDIR)/public LORETILE_CONFIG=$(CONFIG) clojure -J--enable-native-access=ALL-UNNAMED -M -m loretile.server.main

# The same as one image: the app with its server, run with a config
docker:
	docker build -t loretile:$(VERSION) .

# The app as the server serves it (the Docker image's public/): the release
# main.js, pdf.js, both exercise runners and their engines, the demo logs the
# server seeds from, the server's embedding model, index.html stamped with the
# version. There is no browser-only bundle: the app needs its server.
VERSION ?= $(GIT_COMMIT)
BUNDLE := dist/loretile-app
DEMOS := sql infosec vineyard
LOCALES := ru de en
bundle: release
	@rm -rf $(BUNDLE) && mkdir -p $(BUNDLE)/css $(BUNDLE)/js $(BUNDLE)/demo $(BUNDLE)/models
	@cp public/icon.svg $(BUNDLE)/
	@cp public/css/app.css public/css/driver.css $(BUNDLE)/css/
	@cp public/js/main.js public/js/pdf.min.mjs public/js/pdf.worker.min.mjs \
	    public/js/pyrunner.js public/js/pgrunner.js $(BUNDLE)/js/
	@cp -R public/js/pglite public/js/pyodide $(BUNDLE)/js/
	@cp -R public/models/. $(BUNDLE)/models/
	@# the version the drawer shows (ui/app-version): without it every release said «v dev»
	@sed 's|<meta charset="utf-8">|<meta charset="utf-8">\n<meta name="loretile-version" content="$(VERSION)">|' public/index.html > $(BUNDLE)/index.html
	@grep -q '<meta name="loretile-version" content="$(VERSION)">' $(BUNDLE)/index.html || { echo "index.html: the version was not written"; exit 1; }
	@for d in $(DEMOS); do for l in $(LOCALES); do cp kg/demo/$$d.$$l.edn $(BUNDLE)/demo/ || exit 1; done; done
	@echo "$(BUNDLE) ($$(du -sh $(BUNDLE) | cut -f1))"

# boot the release bundle behind the server, headless: it renders, nothing
# errors; with demos off it offers no demo and never asks for one
smoke: release
	@node test/smoke.js

# put FILE KEY CONTENT-TYPE CACHE
define put
curl -sf -X PUT -H "Authorization: Bearer $$IAM_TOKEN" \
	-H "Content-Type: $(3)" -H "Cache-Control: $(4)" \
	--data-binary @$(1) "$(ENDPOINT)/$(2)" >/dev/null
endef

# The landing is written entirely by its inline script — a runtime error
# is a blank page, so the gate boots it in a browser (kintale lesson).
check-landing:
	@node test/landing-check.js

deploy-landing: clean-tree check-landing
	@command -v yc >/dev/null || (echo "Error: yc CLI not installed" && exit 1)
	@IAM_TOKEN=$$(yc iam create-token) && \
	echo "Deploying landing to $(ENDPOINT) (v=$(GIT_COMMIT))..." && \
	sed 's|@VERSION@|$(GIT_COMMIT)|' landing/index.html > .landing.html && \
	$(call put,.landing.html,index.html,text/html; charset=utf-8,no-cache) && \
	$(call put,public/icon.svg,icon.svg,image/svg+xml,max-age=86400) && \
	rm -f .landing.html && \
	echo "Deployed: https://loretile.com (v $(GIT_COMMIT))"

cert-status:
	@yc certificate-manager certificate get --name loretile-com --format json | \
		python3 -c "import sys,json; c=json.load(sys.stdin); print('loretile.com:', c['status'])"

# Public AGPL copy: one squashed "Snapshot <hash>" commit per publish, wiki/
# left out (design notes stay private). This repo stays the working one.
PUBLIC_REPO ?= https://github.com/smogstate/loretile.git
publish: clean-tree
	@rm -rf .publish && git clone -q $(PUBLIC_REPO) .publish && \
	find .publish -mindepth 1 -maxdepth 1 ! -name .git -exec rm -rf {} + && \
	git archive HEAD -- . ':(exclude)wiki' | tar -x -C .publish && \
	cd .publish && git add -A && \
	if git diff --cached --quiet; then echo "Nothing new to publish"; else \
		git commit -qm "Snapshot $(GIT_COMMIT)" && git push -q origin HEAD:master && \
		echo "Published $(GIT_COMMIT) to $(PUBLIC_REPO)"; fi && \
	cd .. && rm -rf .publish
