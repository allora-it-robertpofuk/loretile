(ns loretile.core
  (:require [reagent.dom.client :as rdc]
            [loretile.i18n :as i18n]
            [loretile.llm :as llm]
            [loretile.chat :as chat]
            [loretile.changesets :as cs]
            [loretile.store :as store]
            [loretile.sync :as sync]
            [loretile.tool-defs]                ; registers the assistant's read tools
            [loretile.ui :as ui]
            [loretile.vectors :as vectors]))

(defonce root (atom nil))

(defn ^:export init []
  ;; clickjacking (security review 2026-10-03): frame-ancestors can't be set in
  ;; a meta tag and this host sends no headers, so refuse to run framed — a
  ;; hostile page can't trick taps on «Принять» or delete through an iframe
  (cond
    (not (identical? js/window.top js/window.self))
    (set! (.. js/document -body -textContent) "Loretile cannot run inside a frame.")
    ;; the app has no browser-only mode: a page the Loretile server did not
    ;; serve (no <meta name="loretile-backend">) says so, and nothing else
    (nil? llm/backend)
    (set! (.. js/document -body -textContent) (i18n/t :ui/needs-server))
    :else
    (.then (store/load!) (fn []
  (sync/start!)                     ; graphs kept by the server, edits server-first (wiki/Graph-Store.md)
  ;; every graph waits (≤ 4 s) for the server's rows — the page's graph is
  ;; the server's projection (wiki/Graph-Store.md § Backend mode) — and for
  ;; its list of graphs (titles, archived, which demos exist)
  (.then (js/Promise.race #js [(js/Promise.all #js [(sync/boot-kg!) (sync/refresh-list!)])
                               (js/Promise. (fn [ok] (js/setTimeout ok 4000)))])
         (fn []
  (vectors/load!)
  (chat/restore!)
  (cs/refresh!)                     ; changesets the server holds for it (wiki/Changesets.md)
  (ui/apply-theme!)
  (store/watch-other-tabs!)
  (set! (.-lang js/document.documentElement) (name @i18n/locale))
  (ui/read-route!)
  ;; a first visit lands on the Graphs view — the server's graphs (the demos) to
  ;; pick from; the address stays as it is, so a reload is the map again
  (when (and @store/first-visit? (nil? (js/localStorage.getItem "loretile-tour-done"))
             (contains? #{"" "#" "#/"} js/location.hash))
    (reset! ui/route {:view :graphs}))
  (js/window.addEventListener "hashchange" ui/read-route!)
  (ui/global-keys!)
  (reset! root (rdc/create-root (js/document.getElementById "app")))
  (rdc/render @root [ui/app])))))))
