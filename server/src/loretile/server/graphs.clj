(ns loretile.server.graphs
  "Graphs kept by the server (wiki/Graph-Store.md): a graph is its log,
   stored as BATCHES — one per accepted POST, numbered: the seq every
   browser agrees on — in the event store (loretile.server.events), the same
   SQLite file as the projection ([:graphs :url], sqlite:///…).

   The server JUDGES: under the per-graph lock a batch is guarded event by
   event against the SQLite projection (loretile.server.projection) as the
   batch's earlier events left it, and projected in the same transaction —
   one refusal stores nothing, and the batch is written in that
   transaction too. An event whose :ev/id it already has is skipped (a
   resend is harmless). The projection answers the reads (structure, node,
   search, changes) and is rebuilt from the events when it lags them or
   another fold wrote it.

   ponytail: one server process — the per-graph lock and the cache of known
   ids live in memory."
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [loretile.server.config :as config]
            [loretile.server.embedder :as embedder]
            [loretile.server.events :as events]
            [loretile.server.log :refer [log]]
            [loretile.fold :as fold]
            [loretile.graph-store :as gs]
            [loretile.server.projection :as proj]))

(def ^:private id-re #"[A-Za-z0-9][A-Za-z0-9._-]{0,127}")

(defn valid-id?
  "A graph id the store accepts — no path, no traversal."
  [id]
  (boolean (and (string? id) (re-matches id-re id))))

(defn- db-path
  "The SQLite file [:graphs :url] names (sqlite:///path), or nil."
  [u]
  (cond
    (str/blank? u) nil
    (str/starts-with? u "sqlite://") (subs u (count "sqlite://"))
    :else (throw (ex-info (str "graphs url must be sqlite:///path, got " u) {}))))

(defn configured? [] (some? (db-path (config/get-in-config [:graphs :url]))))

(defonce db (delay (let [p (db-path (config/get-in-config [:graphs :url]))] (log "graphs in" p) (proj/open p))))

(defonce ^:private store (delay (events/sqlite @db)))

(defn event-store "The event store: the `events` table beside the projection." [] @store)

;; --- what the server knows of a graph -----------------------------------------------

(defn- meta-of
  "What the list shows, read off the events: the title, ontology and
   archived flag a graph-set last gave, how many events, the last one's time."
  [m events]
  (reduce (fn [m e]
            (let [sets (for [[op a] (:ops e) :when (= :graph-set op)] a)
                  last-set (fn [k] (some #(when (contains? % k) [k (get % k)]) (reverse sets)))]
              (cond-> (-> m (update :events (fnil inc 0)) (update :updated #(max (or % 0) (or (:ev/ts e) 0))))
                (last-set :title) (assoc :title (second (last-set :title)))
                (last-set :ontology) (assoc :ontology (second (last-set :ontology)))
                (last-set :archived) (assoc :archived (boolean (second (last-set :archived)))))))
          m events))

(defonce ^:private graphs (atom {}))   ; gid -> {:seq :ids #{} :meta {} :batches [[seq events] …]}
(defonce ^:private locks (atom {}))

(defn- lock-of [gid] (or (get @locks gid) (get (swap! locks update gid #(or % (Object.))) gid)))

(defn- loaded
  "The graph as stored, loaded once per process."
  [st gid]
  (or (get @graphs gid)
      (let [batches (events/batches st gid)
            all (mapcat second batches)
            g {:seq (or (first (last batches)) 0)
               :ids (set (keep :ev/id all))
               :meta (meta-of {:id gid} all)
               :batches batches}]
        (swap! graphs assoc gid g)
        g)))

;; --- the projection ------------------------------------------------------------------

(defn- event-count [g] (get-in g [:meta :events] 0))

(defn- projected
  "The projection, caught up with graph `g` (rebuilt when it lags the
   batches or another fold wrote it). Call under the graph's lock."
  [gid g]
  (when-let [ms (proj/ensure! @db gid (event-count g) #(vec (mapcat second (:batches g))))]
    (log "projection of" gid "rebuilt:" (event-count g) "events in" ms "ms"))
  @db)

(defn- read-graph [gid f]
  (let [st (event-store)]
    (locking (lock-of gid)
      (let [g (loaded st gid)]
        (f (projected gid g) g)))))

(defn structure "[head json]" [gid] (read-graph gid (fn [db g] [(event-count g) (proj/structure db gid)])))
(defn node [gid id] (read-graph gid (fn [db _] (proj/node db gid id))))
(defn rows-json
  "Every current row as one JSON string (proj/dump-json), with the batch
   seq it stands at — a browser seeded from it pulls from exactly there."
  [gid]
  (read-graph gid (fn [db g] (let [j (proj/dump-json db gid)] (str "{\"seq\":" (:seq g) "," (subs j 1))))))

;; --- graphs folded from a filtered log (wiki/Graph-Store.md § Backend mode, step 2) ---
;; The browser keeps no log in backend mode; what still needs one asks here.
;; ponytail: folded in memory on every new head (the JVM folds a 40k-topic
;; log in seconds); one entry per graph — an LRU when several views matter.

(defonce ^:private head-kgs (atom {}))    ; gid → [event count, the graph as it stands]
(defonce ^:private views (atom {}))       ; gid → [[event count params] JSON]

(defn- head-kg [gid n evs]
  (let [[k v] (get @head-kgs gid)]
    (if (= k n) v (let [v (fold/kg evs)] (swap! head-kgs assoc gid [n v]) v))))

(defn view
  "The graph folded from a filtered log, in `rows-json`'s shape plus \"cut\"
   and \"changes\". `course` (and `pin`): what a learner pinned at that
   publication sees (`fold/events-at`; a pin missing from the log → the
   newest publication), with how many events since it change the course
   (`fold/course-changes`, on the graph as it stands). `valid` / `recorded`
   (ms): the graph as it stood (`fold/events-as-of`)."
  [gid {:keys [course pin valid recorded] :as params}]
  (let [st (event-store)]
    (locking (lock-of gid)
      (let [g (loaded st gid)
            n (event-count g)
            [k v] (get @views gid)]
        (if (= k [n params])
          v
          (let [evs (vec (mapcat second (:batches g)))
                newest (when course (fold/publication-cut evs course))
                cut (when course (if (and pin (some #(= pin (:ev/id %)) evs)) pin newest))
                shown (cond course (fold/events-at evs cut)
                            (or valid recorded) (fold/events-as-of evs (cond-> {} valid (assoc :valid valid) recorded (assoc :recorded recorded)))
                            :else evs)
                changes (when (and course newest) (fold/course-changes (head-kg gid n evs) evs newest (get-in (head-kg gid n evs) [:courses course])))
                v (proj/kg->dump-json (fold/kg shown) {"head" n "lastId" (:ev/id (peek evs)) "cut" cut "newest" newest "changes" changes})]
            (swap! views assoc gid [[n params] v])
            v))))))

(defn changes-since [gid n] (read-graph gid (fn [db _] (proj/changes-since db gid n))))

(defonce ^:private query-vecs (atom {}))   ; [model text] → vector — a query asked again costs nothing

(defn- query-vec
  "The query's vector from the embedding provider (inside the daily cap), or
   nil: no model, or the provider refused or failed — the search then goes
   by words."
  [model text]
  (or (get @query-vecs [model text])
      (try (when-let [v (first (embedder/embed! @db [text]))]   ; outside any lock: a gateway call
             ;; ponytail: forget all past 256 queries — an LRU when it matters
             (swap! query-vecs #(assoc (if (> (count %) 256) {} %) [model text] v))
             v)
           (catch Exception e (log "query embedding failed, words only:" (ex-message e)) nil))))

(defn search
  "Search graph `gid` (wiki/Graph-Store.md): the query's vector is made HERE,
   by the embedding provider — the store's search (`proj/search`) takes it
   and calls nothing. `mode`: hybrid (default), semantic, verbatim."
  [gid text limit & [mode]]
  (let [mode (or mode "hybrid")
        model (embedder/model)
        v (when (and model (not= "verbatim" mode) (not (str/blank? text))) (query-vec model text))]
    (read-graph gid (fn [db _] (proj/search db gid {:text text :vec v :model model :mode mode :limit limit})))))

;; --- the API -----------------------------------------------------------------------

(defn list-graphs
  "Every stored graph: {:id :title :ontology :archived :events :updated :seq}."
  []
  (let [st (event-store)]
    (vec (for [gid (events/graph-ids st)
               :let [g (locking (lock-of gid) (loaded st gid))]]
           (assoc (:meta g) :seq (:seq g))))))

;; --- changesets (wiki/Changesets.md) ---------------------------------------------
;; TEXT that changes a graph, posted by CI or a tool with the graph's id in its
;; front matter; kept by the event store beside the graphs. Pending = not yet
;; a source `changeset:<id>` in its graph — picking one up registers that source.

(def changeset-max (* 200 1024))

(defn- unquote-value [v]
  (let [v (str/trim v)]
    (if-let [[_ q] (or (re-matches #"\"(.*)\"" v) (re-matches #"'(.*)'" v))]
      q
      (str/trim (str/replace v #"\s+#.*$" "")))))   ; a YAML comment, unless quoted

(defn front-matter
  "Markdown opening with a `---` front matter → [{:field value} body], or nil."
  [text]
  (when-let [[_ head body] (re-matches #"(?s)\A\uFEFF?---\r?\n(.*?)\r?\n---[ \t]*(?:\r?\n(.*))?\z" (str text))]
    [(into {} (keep (fn [line] (when-let [[_ k v] (re-matches #"\s*([A-Za-z][A-Za-z0-9_-]*)\s*:(.*)" line)]
                                 (let [v (unquote-value v)] (when (seq v) [(keyword (str/lower-case k)) v])))))
           (str/split-lines head))
     (or body "")]))

(defn- cs-header [id text]
  (let [[fm body] (front-matter text)]
    {:id id :graph (:graph fm) :source (:source fm)
     :title (or (:title fm) (some->> (re-find #"(?m)^#{1,3}\s+(.+)$" body) second str/trim) id)}))

(defonce ^:private cs-headers (atom nil))   ; id → header, read once per process, kept by `post-changeset!`

(defn- headers [st]
  (or @cs-headers
      (reset! cs-headers (into {} (keep (fn [id] (some->> (events/changeset st id) (cs-header id) (vector id))))
                               (events/changeset-ids st)))))

(defn post-changeset!
  "Store a changeset (markdown text): {:id :graph :title} or {:error … :status n}
   — no front matter or no `graph` (400), a graph the server does not hold (400),
   a bad or taken id (400 / 409), too big (413)."
  [text]
  (let [st (event-store)
        [fm _] (front-matter text)
        gid (:graph fm)
        id (or (:id fm) (str "cs-" (Long/toString (System/currentTimeMillis) 36)))]
    (cond
      (> (count (.getBytes ^String text "UTF-8")) changeset-max) {:status 413 :error "a changeset is at most 200 KB"}
      (nil? fm) {:status 400 :error "a changeset opens with a --- front matter naming its graph"}
      (nil? gid) {:status 400 :error "the front matter must name the graph: graph: <id>"}
      (not (some #{gid} (events/graph-ids st))) {:status 400 :error (str "no graph " gid " on this server")}
      (not (valid-id? id)) {:status 400 :error (str "bad changeset id: " id)}
      (contains? (headers st) id) {:status 409 :error (str "changeset " id " exists")}
      :else
      (do (events/put-changeset! st id text)
          (let [h (cs-header id text)]
            (swap! cs-headers assoc id h)
            (select-keys h [:id :graph :title]))))))

(defn pending-changesets
  "The changesets of graph `gid` not yet applied (no source `changeset:<id>`
   in it): [{:id :title :source}], in id order."
  [gid]
  (let [st (event-store)
        mine (sort-by :id (filter #(= gid (:graph %)) (vals (headers st))))]
    (read-graph gid (fn [db _]
                      (vec (for [h mine :when (nil? (proj/node db gid (str "changeset:" (:id h))))]
                             (select-keys h [:id :title :source])))))))

(defn changeset
  "One changeset: {:id :graph :title :source :text} (the text without its front matter), or nil."
  [id]
  (when (valid-id? id)
    (when-let [text (events/changeset (event-store) id)]
      (assoc (cs-header id text) :text (second (front-matter text))))))

(defn events-after
  "{:seq :events} — every event stored after batch `after` (0: the whole
   graph); with `since` (an event count) also :rows, what changed in the
   projection after it (`proj/delta-since`) — what a browser in backend
   mode applies instead of folding."
  ([gid after] (events-after gid after nil))
  ([gid after since]
   (let [st (event-store)]
     (locking (lock-of gid)
       (let [g (loaded st gid)]
         (cond-> {:seq (:seq g)
                  :events (vec (mapcat second (filter #(> (first %) (or after 0)) (:batches g))))}
           since (assoc :rows (proj/delta-since (projected gid g) gid since))))))))

(defn deleted?
  "Was graph `gid` deleted? Its id is never stored again: an edit still on its
   way, or another browser that still lists it, would bring it back."
  [gid]
  (contains? (events/deleted-ids (event-store)) gid))

(defn delete!
  "Graph `gid` gone for good: its events, its projection rows and its
   changesets (the vectors stay — keyed by text, other graphs may share them);
   its id is kept as deleted. Refused while another graph has it as its
   ontology. → {:deleted gid} or {:status n :error …}."
  [gid]
  (let [st (event-store)
        users (keep #(when (and (= gid (:ontology %)) (not= gid (:id %))) (:id %)) (list-graphs))]
    (cond
      (not (some #{gid} (events/graph-ids st))) {:status 404 :error (str "no graph " gid)}
      (seq users) {:status 409 :error (str "graphs use " gid " as their ontology: " (str/join ", " users))}
      :else
      (locking (lock-of gid)
        (events/delete-graph! st gid (keep #(when (= gid (:graph %)) (:id %)) (vals (headers st))))
        (proj/clear! @db gid)
        (swap! graphs dissoc gid)
        (swap! views dissoc gid)
        (swap! head-kgs dissoc gid)
        (reset! cs-headers nil)
        {:deleted gid}))))

(defn events-after-json
  "`events-after` as JSON: the events tagged like the browser's IndexedDB
   (graph-store/encode) — parsed natively there, ~2.5× faster than EDN."
  [gid after]
  (let [{s :seq evs :events} (events-after gid after)]
    (str "{\"seq\":" s ",\"events\":" (json/write-str (mapv gs/encode evs)) "}")))

(defn append!
  "Judge, project and store the events of a POST as one batch (those already
   known skipped) and answer {:seq :stored :events :head}: the new batch
   seq, how many were stored, every OTHER event after the client's batch
   `after` — what it has not seen — and the graph's event count. The first
   refused event stores nothing: {:error … :event id}."
  [gid events after & [since]]
  (let [st (event-store)]
    (locking (lock-of gid)
      (let [g (loaded st gid)
            fresh (vec (distinct (filter #(and (map? %) (string? (:ev/id %)) (not ((:ids g) (:ev/id %)))) events)))
            n (inc (:seq g))
            refused (when (seq fresh)
                      (proj/append! (projected gid g) gid (event-count g) fresh #(events/write-batch! st gid n fresh)))]
        (or refused
            (let [g (if (seq fresh)
                      (-> g
                          (assoc :seq n)
                          (update :ids into (map :ev/id fresh))
                          (update :meta meta-of fresh)
                          (update :batches conj [n fresh]))
                      g)
                  sent (set (keep :ev/id events))]
              (swap! graphs assoc gid g)
              (cond-> {:seq (:seq g)
                       :stored (count fresh)
                       :events (vec (remove #(sent (:ev/id %)) (mapcat second (filter #(> (first %) (or after 0)) (:batches g)))))
                       :head (event-count g)}
                ;; the rows the client applies instead of folding (backend mode, step 3)
                since (assoc :rows (proj/delta-since (projected gid g) gid since)))))))))
