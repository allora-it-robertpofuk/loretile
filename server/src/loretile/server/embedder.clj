(ns loretile.server.embedder
  "The server's embedder (wiki/Graph-Store.md § Embeddings): texts of the
   projection with no vector for [:llm :embed-model] → the gateway's
   OpenAI-shaped /embeddings ([:llm :embed-url], with its token) — or, with
   no gateway for embeddings, the local model (loretile.server.embed) → the
   `vectors` table. Every gateway call, the search query's too, passes a DAILY
   token cap ([:llm :embed-daily-tokens], tokens ≈ chars/4, kept in the
   projection's `spend` table so a restart does not reopen it) that fails
   CLOSED: past it nothing is embedded until the next UTC day. A failed
   embedding never fails a write; the node stays pending and is retried.

   Runs after every stored batch (`nudge!`, from the events POST) and every
   5 s as catch-up (a rebuild, a restart, texts a failed call left)."
  (:require [clojure.data.json :as json]
            [loretile.server.config :as config]
            [loretile.server.embed :as local]
            [loretile.server.log :refer [log]]
            [loretile.server.projection :as proj]
            [loretile.server.token :as token])
  (:import (java.net URI)
           (java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers HttpResponse HttpResponse$BodyHandlers)
           (java.time Duration LocalDate ZoneOffset)
           (java.util.concurrent LinkedBlockingQueue TimeUnit)))

(defn- gateway-model
  ([] (gateway-model @config/current))
  ([cfg] (let [{:keys [embed-url embed-model]} (:llm cfg)]
           (when (and (seq embed-url) (seq embed-model)) embed-model))))

(defn model
  "The vectors' model key: the gateway's, else the local model when its
   files are there (loretile.server.embed), else nil."
  ([] (model @config/current))
  ([cfg] (or (gateway-model cfg)
             (when (local/available? cfg) (get-in cfg [:embed :local-model])))))

(defn- tokens [texts] (reduce + (map #(quot (+ (count %) 3) 4) texts)))
(defn- today [] (str (LocalDate/now ZoneOffset/UTC)))

(defonce ^:private closed-day (atom nil))
(def ^:private cap-lock (Object.))

(defn- admit!
  "Count `texts` against today's cap; false (and nothing counted) when they
   do not fit."
  [db texts]
  (locking cap-lock
    (let [cap (config/get-in-config [:llm :embed-daily-tokens])
          day (today)
          n (tokens texts)]
      (if (> (+ (proj/spent db day) n) cap)
        (do (when-not (= day @closed-day)
              (reset! closed-day day)
              (log "embedding cap reached:" cap "tokens on" day "(UTC) — nothing more is embedded until tomorrow"))
            false)
        (do (proj/spend! db day n) true)))))

(def ^:private http (delay (-> (HttpClient/newBuilder) (.connectTimeout (Duration/ofSeconds 20)) .build)))

(defn- post!
  "texts → vectors from the gateway; a 401 gets one retry with a new token
   (as main.clj's proxy)."
  [texts]
  (let [{:keys [embed-url embed-model auth-header auth-prefix timeout-ms]} (config/get-in-config [:llm])
        body (json/write-str {:model embed-model :input texts})
        send (fn [tok]
               (let [b (-> (HttpRequest/newBuilder (URI. embed-url))
                           (.timeout (Duration/ofMillis timeout-ms))
                           (.header "Content-Type" "application/json")
                           (.POST (HttpRequest$BodyPublishers/ofString body)))]
                 (when tok (.header b auth-header (str auth-prefix (:token tok))))
                 (.send ^HttpClient @http (.build b) (HttpResponse$BodyHandlers/ofString))))
        ;; a pooled connection the gateway closed while idle answers nothing
        ;; («header parser received no bytes»): the request was never read —
        ;; sent once more on a fresh connection (it stayed counted, and the
        ;; retry spent the day's cap on one blip — make checks 2026-11-26)
        ;; Not a timeout: that request may have been read, and billed.
        send (fn [tok] (try (send tok)
                            (catch java.net.http.HttpTimeoutException e (throw e))
                            (catch java.io.IOException _ (send tok))))
        tok (token/current)
        ^HttpResponse r (send tok)
        ^HttpResponse r (if (and tok (= 401 (.statusCode r)))
                          (do (token/invalidate! (:gen tok)) (send (token/current)))
                          r)]
    (when-not (= 200 (.statusCode r))
      (throw (ex-info (str "the gateway answered " (.statusCode r)) {:status (.statusCode r)})))
    (->> (get (json/read-str (.body r)) "data") (sort-by #(get % "index")) (mapv #(get % "embedding")))))

(defn- gateway-embed! [db texts]
  (when (admit! db texts)
    ;; the gateway answered and refused (a status, no vectors): nothing was
    ;; embedded — the tokens go back, or a gateway down for minutes, or one
    ;; text it always refuses, spent the day's cap on retries. A call that
    ;; failed on the way (no status) stays counted: it may have been billed.
    (try (post! texts)
         (catch clojure.lang.ExceptionInfo e
           (when (:status (ex-data e)) (proj/spend! db (today) (- (tokens texts))))
           (throw e)))))

(defn embed!
  "texts → vectors, or nil when no model is configured or the cap refuses.
   The local model costs no tokens, so it is outside the cap."
  [db texts]
  (cond
    (empty? texts) nil
    (gateway-model) (gateway-embed! db texts)
    (model) (mapv :vec (local/embed texts))))

(defn- run-once!
  "Embed pending texts batch by batch until none are left or the cap stops it."
  [db]
  (when-let [m (model)]
    (loop []
      (let [p (proj/pending db m 64)]
        (when (seq p)
          (when-let [vs (embed! db (map second p))]
            ;; fewer vectors than texts left some pending, and the loop asked
            ;; for them again at once — the cap gone in seconds
            (when (not= (count vs) (count p))
              (throw (ex-info (str "the gateway returned " (count vs) " vectors for " (count p) " texts") {})))
            (proj/put-vectors! db m (map vector (map first p) vs))
            (recur)))))))

(defonce ^:private nudges (LinkedBlockingQueue.))

(defn nudge!
  "New texts were stored: embed them now rather than at the next poll."
  []
  (.offer nudges :go))

(defn start!
  "The background embedder over the projection `@db`."
  [db]
  (Thread/startVirtualThread
   (fn []
     ;; every 5 s or at a nudge; after a failure the wait doubles, up to 10
     ;; minutes, and nudges wait too — each edit must not retry a gateway
     ;; that is down
     (loop [wait 5000]
       (let [ok? (try (when (model) (run-once! @db)) true
                      (catch Exception e (log "embedding failed, retried in" (quot (min 600000 (* 2 wait)) 1000) "s:" (ex-message e)) false))
             wait (if ok? 5000 (min 600000 (* 2 wait)))]
         (if ok?
           (do (.poll nudges wait TimeUnit/MILLISECONDS) (.clear nudges))
           (do (Thread/sleep wait) (.clear nudges)))
         (recur wait))))))
