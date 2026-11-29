(ns loretile.store
  "Client state. The server holds every graph (wiki/Graph-Store.md § Backend
   mode): a graph here is its SEED — the server's rows at its head — plus the
   edits not yet confirmed. Nothing is folded or stored here but the registry
   of graphs this device opened and small settings (localStorage);
   export/import moves log.edn in and out of the git repo (wiki/Authoring.md)."
  (:require [cljs.reader :as reader]
            [clojure.string :as str]
            [reagent.core :as r]
            [promesa.core :as p]
            [loretile.agent-md :as export]
            [loretile.fold :as fold]
            [loretile.graph-rows :as graph-rows]
            [loretile.ops :as ops]
            [loretile.profile :as profile]
            [loretile.rdf :as rdf]
            [loretile.schema :as schema]
            [loretile.turtle :as turtle]
            [loretile.i18n :as i18n]))

;; SEVERAL GRAPHS (wiki/Continuous-Learning.md §9): `events` is the open
;; graph's queue — its edits the server has not confirmed yet — and `shelf`
;; every other graph's.
(def ^:private graphs-key "loretile-graphs")     ; [{:id :title}]
(def ^:private current-key "loretile-graph")     ; id of the open graph

(defonce events (r/atom []))
(defonce ^:private shelf (atom {}))   ; graph id -> its queue, every graph but the open one
(defonce graphs (r/atom []))
(defonce current (r/atom "demo"))
(defonce last-error (r/atom nil))
;; called with [graph-id event] after every event stored HERE (an edit, an
;; undo, a copy into another graph) — loretile.sync notes it as pending
(defonce on-append (atom nil))
;; while a unit of work runs (`as-one!`): the graphs it appended to — they
;; are announced once it ends, so its events reach the server as ONE batch
(defonce ^:private held (atom nil))
(defn- appended! [gid e] (if @held (swap! held conj gid) (some-> @on-append (apply [gid e]))))
(declare import-edn! read-log sync-bound! load-registry! kg-of)

;; AS-OF VIEW (2026-10-31): {:valid ms :recorded ms} or nil. While set, EVERY
;; reader of `kg` sees the graph as it stood then (the server folds it) and
;; `append!` refuses — the past is for looking at. Never persisted.
(defonce as-of (r/atom nil))

;; THE SERVER'S GRAPHS (wiki/Graph-Store.md § Backend mode): a graph here is a
;; SEED — the graph as the server's rows give it at its head — plus its queue
;; in `events` / `shelf`. Server-first: unconfirmed is unsaved.
(defonce seeds (r/atom {}))       ; gid → {:kg :head :last-id} — the server's graph at its head
(defonce views (r/atom {}))       ; [gid as-of] → the graph as it stood, folded by the server
;; hooks loretile.sync fills (it requires this namespace, not the other way):
(defonce fetch-seed (atom nil))   ; gid → fetch its seed (the server's rows)
(defonce fetch-log (atom nil))    ; gid → promise of its whole log, from the server

(defn after!
  "`f` on a write's answer `r`: at once for a value (a refusal at the door),
   when it resolves for a promise (the server answers). What `f` returns, or
   a promise of it."
  [r f]
  (if (p/promise? r) (p/then r f) (f r)))

(defn after-all!
  "`f` on the answers `rs` of several writes (in order): at once when every
   one is a value, when all resolve when any is a promise."
  [rs f]
  (let [rs (vec rs)]
    (if (some p/promise? rs) (p/then (p/all rs) f) (f rs))))

;; this session's stored edits with the graph just before each — what undo reads:
;; {:graph id :by [[event kg-before] …]}, the last 50
(defonce ^:private befores (atom nil))

(defn kg
  "The open graph: its seed — the server's rows, kept up to date by the rows
   the server sends back (`apply-rows!`). Nothing is folded here
   (wiki/Graph-Store.md § Backend mode, step 3): an edit shows once the
   server stored it. Empty while the seed is on its way (`loading?`); the
   past view is the server's fold of it (`views`), HEAD until that arrives."
  []
  (let [gid @current at @as-of
        head (or (:kg (get @seeds gid)) fold/empty-kg)]
    (if at (or (get @views [gid at]) head) head)))

(defn loading?
  "Is the open graph's seed still on its way?"
  []
  (nil? (get @seeds @current)))

(defn view-pending?
  "Is the past view asked of the server and not yet here?"
  []
  (boolean (and @as-of (nil? (get @views [@current @as-of])))))

(defn locale-for-new
  "The locale new content in the open graph is stamped with: the graph's own
   content language, else the interface language (an empty graph)."
  []
  (or (fold/content-locale (kg)) (name @i18n/locale)))

(defn- read-ls [k default]
  (try (or (some-> (.getItem js/localStorage k) reader/read-string) default)
       (catch :default _ default)))

;; Every write REPORTS. Swallowing a failed setItem is how a full quota
;; used to destroy a graph in silence: the shelf write failed, the working
;; copy was then replaced by the graph being switched to, and the drawer
;; still listed a graph whose log no longer existed anywhere.
(defn write!
  "true on success; false and a visible error when storage refuses."
  [k v]
  (try (js/localStorage.setItem k v) true
       (catch :default _
         (reset! last-error {:error :storage-full :detail k})
         false)))

(defn- persist-registry! []
  (and (write! graphs-key (pr-str @graphs))
       (write! current-key (pr-str @current))))

(defn- shelve! [id evs]
  (swap! shelf assoc id evs)
  true)

(defn graph-events
  "Any graph's QUEUE, open or shelved: the edits not yet stored by the
   server, which holds everything else."
  [id]
  (if (= id @current) @events (get @shelf id [])))

(defn seed!
  "Graph `gid` as the server's rows give it at event `head`.
   Rows are state, not events: a later `apply-rows!` over it changes nothing twice."
  [gid g head last-id]
  (swap! seeds assoc gid {:kg g :head head :last-id last-id})
  true)

(defn- seed-new!
  "A graph made here, not yet on the server — empty, at head 0."
  [gid]
  (swap! seeds assoc gid {:kg fold/empty-kg :head 0 :last-id nil}))

(defn seed-head
  "The server event its seed stands at (0: a graph made here)."
  [gid]
  (or (:head (get @seeds gid)) 0))

(defn last-id-of
  "The id of graph `gid`'s newest event — its seed's when the suffix is empty."
  [gid]
  (or (:ev/id (peek (graph-events gid))) (:last-id (get @seeds gid))))


(defn graph-title [id]
  (or (:title (first (filter #(= id (:id %)) @graphs))) id))

(defn load!
  "The registry of graphs this device opened. A promise; the app renders
   after it, the open graph's seed comes from the server (sync/boot-kg!)."
  []
  (load-registry!)
  (js/Promise.resolve nil))

(defonce ^{:doc "Is this the device's first visit (no registry yet)? The app then opens the Graphs view."}
  first-visit? (atom false))

(defn- load-registry! []
  (let [reg (some->> (read-ls graphs-key nil) vec)
        gs (or (not-empty reg) [{:id "demo" :title (i18n/t :ui/graph-first)}])
        cur (read-ls current-key "demo")]
    (reset! graphs gs)
    (reset! current (if (some #(= cur (:id %)) gs) cur (:id (first gs))))
    (when (empty? reg)
      (reset! first-visit? true)
      (persist-registry!))))

(defn watch-other-tabs!
  "Two tabs share one origin and one storage. Without this they overwrite
   each other last-writer-wins: one tab's registry drops the other's new
   graph, and a shelved log becomes unreachable. Re-read rather than fight."
  []
  (.addEventListener
   js/window "storage"
   (fn [^js e]
     (let [k (.-key e)]
       (cond
         (= k graphs-key) (reset! graphs (read-ls graphs-key @graphs))
         ;; the open graph changed in another tab: adopt it rather than
         ;; keep writing over it from here
         (= k current-key)
         (let [other (read-ls current-key @current)]
           (when (not= other @current)
             (swap! shelf assoc @current @events)
             (reset! current other)
             (reset! events (get @shelf other []))
             (when (nil? (get @seeds other)) (some-> @fetch-seed (apply [other])))
             (reset! last-error {:error :graph-switched-elsewhere :detail other})))
         :else nil)))))

(defn- open!
  "Make graph `id` with log `evs` the open one, the registry becoming `gs`:
   the working copy first, then the registry. A refused write puts the
   previous graph back — the working copy and `current` must never name
   different graphs, or the next switch shelves one graph's log over
   another's only copy (review 2026-10-16 A15). The previous graph is
   already on its shelf when this runs. true when opened."
  [id evs gs]
  (let [old-id @current old-evs @events old-gs @graphs]
    (reset! current id) (reset! events evs) (reset! graphs gs)
    (or (persist-registry!)
        (let [err @last-error]
          (reset! current old-id) (reset! events old-evs) (reset! graphs old-gs)
          (persist-registry!)
          (reset! last-error err)
          false))))

(defn switch-graph!
  "Shelve what is open, then open another. ABORTS if the shelf write fails:
   losing the open graph is never an acceptable cost of navigating."
  [id]
  (let [ok (and (not= id @current) (shelve! @current @events)
                (open! id (get @shelf id []) @graphs))]
    (when (and ok (nil? (get @seeds id))) (some-> @fetch-seed (apply [id])))
    ok))

(declare append!)

(defn new-graph!
  "Shelve what is open, start an empty graph. Returns its id, or nil when
   the open graph could not be shelved. `personal?` marks a learner's own
   graph (built from their material): what they accept there is `generated`
   (ruling 2026-10-02) and it stays private (decision #1)."
  [title & [{:keys [personal?]}]]
  (let [id (str "g-" (.toString (js/Date.now) 36))]
    (seed-new! id)
    (when (and (shelve! @current @events)
               (open! id [] (conj @graphs (cond-> {:id id :title title} personal? (assoc :personal? true)))))
      ;; the title is a graph property too, so it travels with the log (a
      ;; server lists graphs by it — wiki/Graph-Sync.md)
      (append! {:ev/type :change :ops [[:graph-set {:title title}]]})
      id)))

(defn profile
  "The open graph's ontology (the learning profile unless its log set one)."
  []
  (fold/profile (kg)))

(defn- turtle-file?
  "A .ttl name, or text that opens like Turtle (@prefix, PREFIX, @base, <iri>)."
  [text fname]
  (or (str/ends-with? (str/lower-case (str fname)) ".ttl")
      (boolean (re-find #"^\s*(#[^\n]*\n\s*)*(@prefix|@base|PREFIX|BASE|<)" (str text)))))

(defn read-profile
  "An author's ontology file → {:profile p :report r?} or {:error e}: EDN
   in Loretile's own shape, or Turtle from an ontology editor (Protégé,
   TopBraid, VocBench — OWL/RDFS classes and object properties,
   `loretile.turtle`; 2026-10-23). Validated here so the drawer can refuse
   before a graph is created for it."
  ([text] (read-profile text nil))
  ([text fname]
   (if (turtle-file? text fname)
     (try
       (let [{:keys [profile report error]} (turtle/profile (turtle/parse text) {:lang (name @i18n/locale)})]
         (cond
           error {:error {:error :bad-ontology :detail error}}
           (profile/problems profile) {:error {:error :bad-profile :detail (profile/problems profile)}}
           :else {:profile profile :report report}))
       (catch :default e {:error {:error :bad-ontology :detail (ex-message e)}}))
     (try
       (let [p (reader/read-string text)]
         (if-let [why (profile/problems p)]
           {:error {:error :bad-profile :detail why}}
           {:profile p}))
       (catch :default e {:error {:error :bad-edn :detail (str e)}})))))

(defn graph-personal?
  "Is graph `id` a learner's own (built from their material)?"
  [id]
  (boolean (:personal? (first (filter #(= id (:id %)) @graphs)))))

(defn personal?
  "Is the open graph a learner's own?"
  []
  (graph-personal? @current))


(defn forget-graph!
  "Drop a graph and its log. The open one cannot be dropped."
  [id]
  (when (not= id @current)
    (swap! graphs (fn [gs] (vec (remove #(= id (:id %)) gs))))
    (swap! shelf dissoc id)
    (swap! seeds dissoc id)
    (persist-registry!)))

(defn graph-kgs
  "Every graph folded — what the catalog spans. The author edits one graph
   at a time; the learner browses across all of them."
  []
  ;; the open graph is the one already folded (`kg`): a refold per render
  ;; held the catalog 5 s at 40k. ponytail: a shelved graph still folds on
  ;; every call, and the open one in the past view — cache by log if either
  ;; ever shows up. Atoms read HERE, never inside the lazy `for` (a render
  ;; that realised it later would not subscribe to them).
  ;; a graph whose seed has not come yet is left out and asked for
  (let [cur @current head (kg) sd @seeds]
    (keep (fn [g] (cond (= (:id g) cur) (assoc g :kg head)
                        (get sd (:id g)) (assoc g :kg (:kg (get sd (:id g))))
                        :else (do (some-> @fetch-seed (apply [(:id g)])) nil)))
          @graphs)))

(defn find-course
  "Which graph holds this course? Returns {:id :title :kg :course} or nil.
   The learner's route carries only the course id, so the graph is resolved
   rather than routed."
  [course-id]
  (first (for [g (graph-kgs)
               :let [c (get-in g [:kg :courses course-id])]
               :when c]
           (assoc g :course c))))

(defn append-to?
  "Is `graph-id` still the open graph? Long-running work (an LLM round trip)
   captures the graph it started in and checks before writing."
  [graph-id]
  (or (nil? graph-id) (= graph-id @current)))

;; WHO writes (2026-10-21: every event said «denis»). One stable id per
;; device, made once; the person's name is set in Settings and written into
;; each graph they change as `author-named`, so an exported graph still says
;; who added and changed what. Renaming writes a new `author-named`; the id
;; — what every event carries — never changes.
(def ^:private author-key "loretile-author")

(defonce author
  (r/atom (let [a (read-ls author-key nil)]
            (if (and (map? a) (seq (:id a)))
              a
              ;; written on the first change, not here: a page that only reads writes nothing
              {:id (str "a-" (subs (str (random-uuid)) 0 8)) :name ""}))))

(defn set-author-name!
  "The person's name for every change from this device. true when saved."
  [n]
  (let [a (assoc @author :name (str/trim (str n)))]
    (when (write! author-key (pr-str a))
      (reset! author a)
      true)))

(declare append!)

(defn- name-author!
  "Before a change, the graph learns the author's name when it does not
   know it yet (or knows an older one). Nothing when no name is set."
  []
  (let [{:keys [id name]} @author]
    (when (and (seq name) (not= name (get-in (kg) [:authors id])))
      (append! (ops/name-author id name)))))

(defn- naming?
  "Is `e` the change that names an author (it must not name one first)?"
  [e]
  (some (fn [[op a]] (and (= :graph-set op) (contains? a :authors))) (:ops e)))

;; undo / redo (2026-11-20): this session's own edits, per graph, newest
;; last. An undo is a NEW change (fold/undo-ops) — the log stays append-only.
(defonce ^:private undo-stack (atom {}))   ; graph id -> [ev-id …]
(defonce ^:private redo-stack (atom {}))   ; graph id -> [ev-id of an undo …]
(defonce ^:private replaying? (atom false))

(declare remote-append!)

(defn append!
  "An edit of the open graph, sent to the server (`remote-append!`): a
   PROMISE of its answer — nil once stored, the refusal otherwise; read it
   with `after!`. A refusal at the door (the past view) is a value."
  [e]
  (cond
    @as-of (do (reset! last-error {:error :past-view}) @last-error)
    :else (do (when-not (naming? e) (name-author!))
              (remote-append! @current e))))

;; --- the server folds, this browser applies its rows ---------------------------
;; An edit is checked for its shape, queued (`events` / `shelf`) and sent
;; (sync); its promise answers once the server stored it and the rows it sent
;; back are in the graph (`apply-rows!`) — or with the refusal.
(defonce ^:private pending (atom {}))   ; ev-id → {:ok resolve :undo? :graph :ev}

(defn- queue! [gid f]
  (if (= gid @current) (swap! events f) (swap! shelf update gid (fnil f []))))

(defn- remote-append!
  [gid e]
  (let [e (cond-> (merge {:ev/id (str (random-uuid)) :ev/ns gid :ev/actor (:id @author) :ev/ts (js/Date.now)} e)
            (and (:ev/ts e) (not (:ev/recorded e))) (assoc :ev/recorded (js/Date.now)))
        err (cond (nil? (get @seeds gid)) (do (some-> @fetch-seed (apply [gid])) {:error :not-loaded :detail gid})
                  (not (schema/valid? e)) {:error :invalid-schema :detail (schema/explain e)})]
    (when (nil? (read-ls author-key nil)) (write! author-key (pr-str @author)))
    (if err
      (do (reset! last-error err) err)
      (p/create (fn [ok _]
                  (swap! pending assoc (:ev/id e)
                         {:ok ok :graph gid :ev e
                          :undo? (and (not @replaying?) (fold/undoable? e) (not (naming? e)))})
                  (queue! gid #(conj % e))
                  (appended! gid e))))))

(defn apply-rows!
  "The rows the server sent (projection/delta-since) onto graph
   `gid`'s seed — its graph without a fold here. `stored` = the ids of this
   browser's edits they carry: those leave the queue, go on the undo stack
   (with the graph just before them) and their promises answer nil."
  [gid rows stored]
  (when-let [{before :kg} (get @seeds gid)]
    (let [after (fold/apply-delta before (graph-rows/rows->delta before rows))
          mine (keep #(get @pending %) stored)]
      (swap! seeds assoc gid {:kg after :head (:head rows) :last-id (:last-id rows)})
      (queue! gid (fn [q] (vec (remove (comp (set stored) :ev/id) q))))
      (when (seq mine)
        (swap! befores (fn [m] {:graph gid
                                :by (vec (take-last 50 (into (if (= (:graph m) gid) (:by m) []) (map (fn [x] [(:ev x) before]) mine))))})))
      (doseq [{:keys [ev undo? ok]} mine]
        (swap! pending dissoc (:ev/id ev))
        (when undo?
          (swap! undo-stack update gid (fnil conj []) (:ev/id ev))
          (swap! redo-stack dissoc gid))
        (ok nil))
      (when (seq mine) (reset! last-error nil))
      ;; an ontology graph's change flows into the graphs bound to it
      (when (:ontology-graph? after) (sync-bound! gid)))))

(defn refused!
  "The server refused edit `id` of graph `gid` with `err`: it
   leaves the queue and its promise answers the refusal."
  [gid id err]
  (queue! gid (fn [q] (vec (remove #(= id (:ev/id %)) q))))
  (when-let [{:keys [ok]} (get @pending id)] (swap! pending dissoc id) (ok err)))

(defn dropped!
  "Edits `ids` of graph `gid` were taken back (the server out
   of reach): out of the queue, their promises answering `err`."
  [gid ids err]
  (let [gone (set ids)]
    (queue! gid (fn [q] (vec (remove (comp gone :ev/id) q))))
    (doseq [id ids] (when-let [{:keys [ok]} (get @pending id)] (swap! pending dissoc id) (ok err)))))

(defn as-one!
  "Run `f`, one unit of work (a card: a topic with its material and
   questions): the events it appends are announced when it ends, so they go
   to the server as ONE batch, one request (server-first, wiki/Graph-Store.md
   § Backend mode). ponytail: a refusal takes back only the refused event and
   the rest goes again (sync/sync!) — whole-card take-back if that ever bites;
   the page's guard is the server's, so a refusal there is rare. Nested calls
   join the outer one."
  [f]
  (if @held
    (f)
    (do (reset! held #{})
        (try (f)
             (finally (let [gs @held]
                        (reset! held nil)
                        (doseq [g gs] (some-> @on-append (apply [g nil])))))))))

;; --- the ontology as its own graph (wiki/Ontology-Graph.md) ------------------

(defonce sync-refused (r/atom {}))   ; data graph id -> guard error of the last copy it refused

(defn- stamp [gid e]
  (merge {:ev/id (str (random-uuid)) :ev/ns gid :ev/actor (:id @author) :ev/ts (js/Date.now)} e))

(defn- append-to-log!
  "One event for ANY graph, open or shelved, sent to the server: a promise
   of its answer (`remote-append!`)."
  [gid e]
  (remote-append! gid e))

(defn- set-graph-props!
  "Graph properties `props` of graph `id`, open or not, on its registry row
   and in its log (they travel with it: the server and other browsers see
   them). A graph not held here has its seed fetched first — the server takes
   edits only for a graph this browser holds. A refusal, or a server out of
   reach, puts the row back and says so. A promise of the server's answer."
  [id props]
  (let [row (some #(when (= id (:id %)) %) @graphs)
        set-row! (fn [f] (swap! graphs (fn [gs] (mapv #(if (= id (:id %)) (f %) %) gs))) (persist-registry!))
        ;; refused or out of reach: the row says again what the server holds
        undo! (fn [err]
                (set-row! (fn [g] (reduce (fn [g k] (if (contains? row k) (assoc g k (get row k)) (dissoc g k))) g (keys props))))
                (reset! last-error err)
                err)]
    (set-row! #(merge % props))
    (-> (p/let [_ (when (nil? (get @seeds id)) (some-> @fetch-seed (apply [id])))]
          (append-to-log! id (stamp id {:ev/type :change :ops [[:graph-set props]]})))
        (p/then #(some-> % undo!))
        (p/catch (fn [_] (undo! {:error :server-unreachable :detail 0}))))))

(defn rename-graph! [id title] (set-graph-props! id {:title title}))

(defn archive-graph!
  "Archived (true) or back (false): an archived graph is out of the Graphs
   view's list, kept whole on the server. A promise of the server's answer."
  [id archived?]
  (set-graph-props! id {:archived archived?}))

(defn replace-log!
  "Put a graph's whole queue, open or shelved — what sync does when it takes
   edits back. true."
  [gid evs]
  (if (= gid @current)
    (do (reset! events (vec evs)) true)
    (shelve! gid (vec evs))))

(defn add-server-graph!
  "A graph kept by the server, brought onto this device: its log and a
   registry row, then opened. Its id, or nil when the open graph could not
   be shelved."
  [{:keys [id title ontology]} evs]
  (when (and (shelve! @current @events) (shelve! id (vec evs)))
    (reset! graphs (conj (vec (remove #(= id (:id %)) @graphs))
                         (cond-> {:id id :title (or title id)} ontology (assoc :ontology ontology))))
    (when (open! id (vec evs) @graphs) id)))

(defn ontology-graphs
  "The graphs on this device that describe a vocabulary (their ontology is
   the built-in types one), as registry rows."
  []
  (filter #(= fold/types-ontology (:ontology %)) @graphs))

(defn- copy-event
  "The event that gives a data graph the ontology graph `oid` as it stands:
   a graph property holding the vocabulary read out of it (wiki/Property-Graph.md)."
  [oid]
  (when-let [okg (kg-of oid)]
  (let [p (assoc (fold/vocabulary okg) :id oid)
        ;; its competency questions travel too, to be checked over each graph's data
        cqs (vec (for [[id q] (sort-by key (:cqs okg))] (assoc (dissoc q :inherited?) :id id)))]
    (when (and (seq (:node-types p)) (not (profile/problems p)))
      (stamp nil {:ev/type :change
                  :ops [[:graph-set {:ontology oid :ontology-version (last-id-of oid) :ontology-copy p
                                     :ontology-cqs cqs}]]})))))

(defn ontology-latest
  "The ontology graph `oid` as a copy would carry it now: the vocabulary, or
   nil when it is not whole."
  [oid]
  (some-> (copy-event oid) :ops first second :ontology-copy))

(defn stuck
  "Is the open graph held on an old version of its ontology — because the
   newest would drop types or relations its data uses? {:breaks :latest}
   or nil. Computed live, so it survives a reload (the refusal note does not)."
  []
  (let [k (kg)]
    (when-let [oid (get-in k [:ontology :graph])]
      (when-let [latest (some-> (ontology-latest oid) profile/normalize)]
        (when-let [b (fold/sync-breaks k latest)] {:breaks b :latest latest})))))

(defn- relink-ops
  "The ops that move every edge of `k` whose relation is in `relations`
   {old new-or-:remove} to the new relation (its own properties kept), or
   remove it."
  [k relations]
  (mapcat (fn [{:keys [from to type] :as edge}]
            (when-let [n (get relations type)]
              (cond-> [[:edge-remove from type to]]
                (not= :remove n)
                (conj [:edge-set from n to (into (select-keys edge [:justification :inferred?])
                                                 (fold/edge-props edge))]))))
          (:edges k)))

(defn migrate!
  "Unstick the open graph (2026-11-20): it refused its ontology's newest
   version because the version drops types or relations its data uses.
   `plan` = {:types {old new} :relations {old new-or-:remove}}. ONE change:
   the new copy, the nodes of each dropped type retyped, the links of each
   dropped relation retyped (their own properties kept) or removed — the
   guard judges it whole. nil on success, else the guard error."
  [plan]
  (let [k (kg)
        oid (get-in k [:ontology :graph])
        e (copy-event oid)
        retype (for [[id c] (:concepts k) :let [n (get-in plan [:types (:kind c)])] :when n]
                 [:node-set id {:kind n}])
        relink (relink-ops k (:relations plan))]
    (if-not e
      {:error :no-whole-ontology}
      (let [gid @current]
        (after! (append! {:ev/type :change :ops (vec (concat (:ops e) retype relink))})
                (fn [err] (when (nil? err) (swap! sync-refused dissoc gid)) err))))))

(defn rename-relation!
  "In the open ontology graph: relation `old` gets the id written `text`
   (2026-11-20). ONE change — every edge of it moved to the new id, its
   words kept — and the rename recorded in the graph property
   `:relation-renames`, so a graph using the ontology moves its own links
   when it takes the new copy (`sync-bound!`). nil when done or nothing to
   do, else the error."
  [old text]
  (let [k (kg)
        new (keyword (str/replace (str/lower-case (str/trim (str text))) #"\s+" "-"))
        taken (set (map :type (:edges k)))]
    (cond
      (or (str/blank? (str text)) (= new old)) nil
      (taken new) (reset! last-error {:error :relation-exists :detail (name new)})
      :else (append! {:ev/type :change
                      :ops (vec (concat
                                 (for [{:keys [from to type] :as e} (:edges k) :when (= old type)
                                       op [[:edge-remove from old to]
                                           [:edge-set from new to (dissoc e :from :to :type :changed-by :changed-at)]]]
                                   op)
                                 [[:graph-set {:relation-renames (assoc (get-in k [:graph :relation-renames]) old new)}]]))}))))

(defn whole-ontology?
  "Can a data graph take the ontology graph `oid` as it stands (a type, the
   one ordering relation, the whole-profile rules)?"
  [oid]
  (some? (copy-event oid)))

(defn graph-on-device? [id] (some #(= id (:id %)) @graphs))

(defn add-to-ontology!
  "Write ops into the ontology graph `oid` — another graph of this device —
   and copy it to every graph bound to it (slice 4: a missing type joins the
   ontology from a data graph's intake). nil on success, else the error."
  [oid ops]
  ;; a vector: callers build ops with concat, and the schema refuses a seq
  (after! (append-to-log! oid (stamp oid {:ev/type :change :ops (vec ops)}))
          ;; answered once the bound graphs hold the copy: what the caller writes
          ;; next may use what the ontology just gained (backend mode judges it there)
          (fn [err] (if err err (after-all! (sync-bound! oid) (constantly nil))))))

(defn make-types-graph!
  "The open graph becomes one that describes types (its ontology property
   set to the built-in types one) — the one door's «this is an ontology» for
   an empty graph. nil on success, else the guard error."
  []
  (after! (append! {:ev/type :change :ops [[:graph-set {:ontology fold/types-ontology}]]})
   (fn [err]
    (when (nil? err)
      (reset! graphs (mapv #(cond-> % (= @current (:id %)) (assoc :ontology fold/types-ontology)) @graphs))
      (persist-registry!))
    err)))

(defn bind!
  "Give graph `gid` the ontology graph `oid`: its copy goes into gid's log
   and the registry remembers the binding, so changes flow. nil on success,
   else the guard error (an incomplete ontology: `:no-whole-ontology`)."
  [gid oid]
  (if-let [e (copy-event oid)]
    (after! (append-to-log! gid (assoc e :ev/ns gid))
            (fn [err]
              (when (nil? err)
                (reset! graphs (mapv #(cond-> % (= gid (:id %)) (assoc :ontology oid)) @graphs))
                (persist-registry!))
              err))
    {:error :no-whole-ontology}))

(defonce ^:private copying (atom {}))   ; [graph ontology-version] → the copy's write, in flight

(defn sync-bound!
  "After a change in the ontology graph `oid`: every graph bound to it on
   this device takes the new copy — or refuses it when it would break data,
   and stays on its version (`sync-refused` says why). The answers of the
   copies' writes (a copy already on its way is not written twice)."
  [oid]
  (when-let [e (copy-event oid)]
    ;; the ontology graph folded once, not once per bound graph
    (let [renames (delay (get-in (kg-of oid) [:graph :relation-renames]))
          version (get-in e [:ops 0 1 :ontology-version])]
      (vec
       (for [{:keys [id]} (filter #(= oid (:ontology %)) @graphs)
             :let [k (or (kg-of id) {})
                   v (get-in k [:ontology :version])]
             :when (not= v version)]
         (or (get @copying [id version])
             ;; a RENAMED relation (2026-11-20): the graph's own links move to the new
             ;; id in the same change that takes the copy — never a stuck graph
             (let [renames @renames
                   now (set (map :id (get-in e [:ops 0 1 :ontology-copy :relations])))
                   follow (fn [r] (loop [r r seen #{}] (if-let [n (and (not (seen r)) (get renames r))] (recur n (conj seen r)) r)))
                   plan (into {} (for [{:keys [type]} (:edges k)
                                       :let [n (follow type)]
                                       :when (and (not= n type) (now n) (not (now type)))]
                                   [type n]))
                   e (update e :ops (fn [ops] (vec (concat ops (relink-ops k plan)))))
                   r (after! (append-to-log! id (assoc e :ev/ns id :ev/id (str (random-uuid))))
                             (fn [err]
                               (swap! copying dissoc [id version])
                               (swap! sync-refused (if (and err (:error err)) #(assoc % id err) #(dissoc % id)))
                               err))]
               (when (p/promise? r) (swap! copying assoc [id version] r))
               r)))))))

(defn- vocabulary-ops
  "A vocabulary written as an ontology graph's nodes and edges — what an
   old graph's own ontology becomes when it moves over. A relation open at
   an end (any type) has no edge to draw and is left out."
  [p]
  (concat
   (for [t (:node-types p)]
     [:node-set (name (:id t)) (cond-> {:title (:label t)}
                                 (seq (:description t)) (assoc :definition (:description t))
                                 (:color t) (assoc :color (:color t))
                                 (:icon t) (assoc :icon (:icon t))
                                 (:learnable? t) (assoc :learnable? true))])
   (for [r (:relations p) :when (not= :grounded-in (:id r)) f (:from r) to (:to r)]
     [:edge-set (name f) (:id r) (name to)
      (select-keys r [:label :inverse :description :ordering? :acyclic? :symmetric?])])))

(defn new-ontology-graph!
  "Shelve what is open, start an ontology graph (optionally from a
   vocabulary) and open it. An ontology graph is an ordinary graph whose
   graph property says so. Its id, or nil when the open graph could not be
   shelved."
  [title & [p]]
  (let [id (str "o-" (.toString (js/Date.now) 36))
        ev {:ev/type :change
            :ops (into [[:graph-set {:ontology fold/types-ontology :title title}]] (vocabulary-ops p))}]
    (seed-new! id)
    (when (and (shelve! @current @events)
               (open! id [] (conj @graphs {:id id :title title :ontology fold/types-ontology})))
      ;; its first event goes to the server like any edit
      (append! ev)
      id)))

(defn create-graph!
  "A new graph titled `title`, opened: on the built-in learning ontology
   (\"learning\"), as an ontology graph (`fold/types-ontology`), or bound to
   an ontology graph of this device (its id). Its id, or nil (the open graph
   could not be shelved, or the binding was refused — then `last-error`).
   The Graphs view's form and the assistant's create-graph both make graphs here."
  [title ontology]
  (cond
    (or (nil? ontology) (= "learning" ontology)) (new-graph! title)
    (= fold/types-ontology ontology) (new-ontology-graph! title)
    :else (when-let [gid (new-graph! title)]
            (after! (bind! gid ontology)
                    (fn [err] (if err (do (reset! last-error err) nil) gid))))))

(defn- download! [text type fname]
  (let [a (js/document.createElement "a")]
    (set! (.-href a) (js/URL.createObjectURL (js/Blob. #js [text] #js {:type type})))
    (set! (.-download a) fname)
    (.click a)))

(defn kg-of
  "Graph `id` (the open one is `kg`): its seed — nil while it has not come
   (it is asked for)."
  [id]
  (cond (= id @current) (kg)
        (get @seeds id) (:kg (get @seeds id))
        :else (do (some-> @fetch-seed (apply [id])) nil)))

(defn- reverse-of!
  "Append the change that reverses the event `id` of the open graph; the id
   of that new change, or nil (nothing to reverse, or the guard said no)."
  [id]
  ;; the edit and the graph just before it, from this session's stored edits
  ;; (apply-rows!) — the reversal goes to the server like any edit
  (when-let [[e g] (some (fn [[e g]] (when (= id (:ev/id e)) [e g])) (when (= (:graph @befores) @current) (:by @befores)))]
    (when-let [ops (fold/undo-ops g e)]
      (let [uid (str (random-uuid))]
        (reset! replaying? true)
        (after! (try (append! {:ev/id uid :ev/type :change :ops ops}) (finally (reset! replaying? false)))
                (fn [err] (when (nil? err) uid)))))))

(defn can-undo? [] (seq (get @undo-stack @current)))
(defn can-redo? [] (seq (get @redo-stack @current)))

(defn undo!
  "Reverse this session's last edit of the open graph. true when done."
  []
  (when-let [id (peek (get @undo-stack @current))]
    (let [gid @current]
      (after! (reverse-of! id)
              (fn [uid]
                (when uid
                  ;; the reversal's own confirmation put it on the undo stack
                  ;; (it is an edit) — it belongs on redo instead
                  (swap! undo-stack update gid (fn [st] (vec (remove #{id uid} st))))
                  (swap! redo-stack update gid (fnil conj []) uid)
                  true))))))

(defn redo!
  "Reverse the last undo. true when done."
  []
  (when-let [uid (peek (get @redo-stack @current))]
    (let [gid @current]
      (after! (reverse-of! uid)
              (fn [rid]
                (when rid
                  (swap! redo-stack update gid pop)
                  (swap! undo-stack update gid (fn [st] (conj (vec (remove #{rid} st)) rid)))
                  true))))))

(defn export-edn!
  "Download a graph's log as log.edn (the open one by default) — the author
   drops it into kg/{ns}/ in git."
  ([] (export-edn! @current))
  ;; the server holds the log — fetched for the download
  ([id] (-> (@fetch-log id)
            (.then #(download! (with-out-str (doseq [e %] (prn e))) "application/edn" "log.edn"))
            (.catch #(reset! last-error {:error :server-unreachable :detail 0})))))

(defn export-md!
  "Download a graph as ONE markdown file for a coding agent
   (wiki/Profiles.md): typed relations in both directions, sources, stale
   flags. Dropped into a repo's docs/ and pointed at from CLAUDE.md."
  ([] (export-md! @current))
  ([id] (download! (export/markdown (kg-of id) (graph-title id)) "text/markdown" "graph.md")))

(defn export-ttl!
  "Download a graph as RDF (Turtle) for an organisation's own graph tools
   (loretile.rdf). The graph's IRI is a URN of its id: nothing pretends to
   be hosted anywhere."
  ([] (export-ttl! @current))
  ([id] (let [k (kg-of id)]
          (download! (rdf/turtle k {:title (graph-title id)
                                    :base (str "urn:loretile:" (js/encodeURIComponent id) "/")
                                    :lang (or (fold/content-locale k) (name @i18n/locale))})
                     "text/turtle" "graph.ttl"))))

;; --- managing graphs (the Graphs and Ontologies views) -----------------------

(defn ontology-users
  "The graphs on this device bound to the ontology graph `oid`."
  [oid]
  (filter #(= oid (:ontology %)) @graphs))

(defn import-as-new-graph!
  "A log file becomes a graph of its own (the Graphs view; importing used to
   REPLACE the open graph). The registry learns its ontology from its log. The file is checked BEFORE a graph is made: a refused log leaves
   the open graph open and nothing behind. Its id, or nil."
  [title text]
  (if-let [err (:error (read-log text))]
    (do (reset! last-error err) nil)
    (when-let [id (new-graph! title)]
      (after! (import-edn! text)
              (fn [ok]
                (when ok
                  (when-let [o (get-in (kg) [:graph :ontology])]
                    (reset! graphs (mapv #(cond-> % (= id (:id %)) (assoc :ontology o)) @graphs))
                    (persist-registry!))
                  id))))))

(defn delete-graph!
  "Remove a graph from this device — after the server deleted it
   (sync/delete-graph!): its queue and its registry row. Refused
   for an ontology graph a graph here still uses (Denis 2026-11-19 — its
   delete is absent then). The open graph is left first — for another data
   graph, else a fresh empty one — and a failed switch aborts. true when gone."
  [id]
  (cond
    (seq (ontology-users id)) (do (reset! last-error {:error :ontology-in-use :detail id}) false)
    (and (= id @current)
         (not (if-let [other (first (remove #(= id (:id %)) @graphs))]
                (switch-graph! (:id other))
                (new-graph! (i18n/t :ui/graph-first)))))
    false
    :else
    (do (swap! sync-refused dissoc id)
        (boolean (forget-graph! id)))))

(defn- read-log
  "log.edn text → {:events evs} or {:error e}. A log from another device is
   untrusted (security review 2026-10-03): every event must pass the
   schema AND the guard, replayed in order onto `base` (default: an empty
   graph) as if appended — the schema alone let a crafted file declare
   `requires` in a custom profile, a cycle or a dangling edge (review
   2026-10-16 A3). `skip` = ids already in the graph, not replayed."
  [text & [base skip]]
  (try
    (let [evs (vec (reader/read-string (str "[" text "]")))]
      (if-let [bad (first (remove schema/valid? evs))]
        {:error {:error :bad-import :detail (schema/explain bad)}}
        (let [fresh (vec (remove #(contains? (or skip #{}) (:ev/id %)) evs))
              r (fold/replay (or base fold/empty-kg) fresh)]
          (if-let [err (:error r)]
            {:error {:error :bad-import :detail {:event (:ev/id (:bad r)) :refused (:error err)}}}
            {:events fresh}))))
    (catch :default e {:error {:error :bad-edn :detail (str e)}})))

(defn import-edn!
  "The log in `text` into the open graph — `append?` skips events it already
   holds by :ev/id. The events go to the server like edits: a promise, true
   once all are stored; false at once when the file is refused."
  ([text] (import-edn! text false))
  ([text append?]
   (let [{evs :events err :error} (if append?
                                     (read-log text (kg) (set (map :ev/id @events)))
                                     (read-log text))]
     (if err
       (do (reset! last-error err) false)
       (p/then (p/all (mapv #(remote-append! @current %) evs)) #(every? nil? %))))))
