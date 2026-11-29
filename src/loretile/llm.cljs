(ns loretile.llm
  "The model, through the Loretile server: every call goes to its api/llm or
   api/embed, which hold the gateway and its token — this browser never sees
   a key or a provider. index.html carries <meta name=\"loretile-backend\"
   content=\"{:shape … :model … :embed-model …}\">, written by the server:
   which shape the calls take (:anthropic or :openai-compat) and the names
   of its models."
  (:require [cljs.reader :as reader]
            [promesa.core :as p]
            [loretile.i18n :refer [t]]))

(defonce backend
  ;; absent: the page was not served by the Loretile server (the app shows so)
  (some-> (js/document.querySelector "meta[name=loretile-backend]")
          (.getAttribute "content")
          reader/read-string))

(defn config []
  (cond-> (assoc (select-keys backend [:shape :model :max-output]) :url "api/llm")
    (:embed-model backend) (assoc :embed-url "api/embed" :embed-model (:embed-model backend))))

(defn ready? "Does the server name a model?" [] (boolean (:model backend)))

(defn- parse-json [s] (js->clj (js/JSON.parse s) :keywordize-keys true))

;; --- the token budget: caps day one, fail closed (Ethics; review 2026-10-02 #7) ---
;; The key is the user's, so is the bill: every reply is capped, a day's
;; tokens are counted on this device, and a call that could cross the budget
;; is refused BEFORE it is sent. Counted from what providers report; where a
;; provider reports nothing, ~3 characters per token (Cyrillic runs dense).
;; A record that cannot be read refuses every call until Settings or the
;; next UTC day repairs it; in-flight calls hold a reservation of their
;; worst case, so parallel calls cannot each be admitted against the same room.

(def max-reply-tokens 4096)
(def default-daily-tokens
  ;; about one evening of heavy authoring: a 100-page document read in parts
  ;; plus links, drafts and tutoring
  400000)

(def ^:private budget-key "loretile-llm-budget")
(def ^:private usage-key "loretile-llm-usage")

(defn- read-ls
  "::absent when the key is missing, ::corrupt when it cannot be read."
  [k]
  (try (if-some [s (js/localStorage.getItem k)] (reader/read-string s) ::absent)
       (catch :default _ ::corrupt)))
(defn- write-ls! [k v] (try (js/localStorage.setItem k (pr-str v)) true (catch :default _ false)))

(defn daily-budget
  "Absent → the default; present but not a positive count → nil, which
   refuses every call until a budget is saved (fail closed)."
  []
  (let [b (read-ls budget-key)] (cond (= b ::absent) default-daily-tokens (pos-int? b) b)))
(defn set-daily-budget! [n] (when (pos-int? n) (write-ls! budget-key n)))

(defn- today [] (.slice (.toISOString (js/Date.)) 0 10))

(defn usage
  "{:day :tokens :calls} for today; a new day starts at zero. A record that
   cannot be read, or whose counts are not counts, is today's budget fully
   spent (:corrupt true). An unreadable one is rewritten as today's, so the
   next UTC day starts clean."
  []
  (let [u (read-ls usage-key) d (today) fresh {:day d :tokens 0 :calls 0}]
    (cond
      (= u ::absent) fresh
      (and (map? u) (string? (:day u)) (not= (:day u) d)) fresh
      (and (map? u) (nat-int? (:tokens u)) (nat-int? (:calls u))) u
      :else (do (when-not (and (map? u) (= (:day u) d))
                  (write-ls! usage-key {:day d :tokens :corrupt :calls 0}))
                (assoc fresh :corrupt true)))))

;; tokens spent that storage refused to record (a full localStorage): they
;; count against the budget, and no call is admitted until they are written
;; — the budget failed OPEN here before (review 2026-10-16 A11)
(defonce ^:private unwritten (atom 0))

(defn- spend! [tokens]
  (let [u (usage) n (+ tokens @unwritten)]
    (when-not (:corrupt u)
      (if (write-ls! usage-key (cond-> (update u :tokens + n) (pos? tokens) (update :calls inc)))
        (reset! unwritten 0)
        (reset! unwritten n)))))

(defn- estimate [& texts] (js/Math.ceil (/ (reduce + (map #(count (str %)) texts)) 3)))

;; worst cases of calls admitted and not yet ended
(defonce ^:private reserved (atom 0))

(defn- admit
  "nil when a call costing up to `worst` tokens fits today's budget beside
   the calls still in flight — and `worst` is then reserved, to be released
   by the caller when the call ends — else the refusal, a rejected promise,
   before anything is sent."
  [worst]
  (when (pos? @unwritten) (spend! 0))
  (let [{:keys [tokens corrupt]} (usage) budget (daily-budget) used (+ tokens @reserved @unwritten)]
    (cond
      (or corrupt (nil? budget))
      (p/rejected (ex-info (t :ui/budget-corrupt) {:budget true}))
      (pos? @unwritten)
      (p/rejected (ex-info (t :ui/budget-unrecorded) {:budget true}))
      (> (+ used worst) budget)
      (p/rejected (ex-info (t :ui/budget-spent {"{used}" used "{budget}" budget}) {:budget true}))
      :else (do (swap! reserved + worst) nil))))

(defn- extract-text [shape resp]
  (case shape
    :anthropic (->> (:content resp) (filter #(= "text" (:type %))) (map :text) (apply str))
    (-> resp :choices first :message :content)))

(defn embeddings? [] (boolean (:embed-model backend)))

(defn embed-model
  "The model behind the vectors — part of their cache key."
  []
  (:embed-model backend))

(defn embed!
  "texts → promise of vectors from the server's api/embed (OpenAI-shaped).
   ponytail: batches of 50 in parallel; sequential if the server rate-limits.
   Inside the token budget like every call; a failed batch still counts its
   input estimate."
  [texts]
  (let [batches (partition-all 50 texts)
        ests (map #(apply estimate %) batches)]
  (or (admit (reduce + ests))
  (let [{:keys [embed-url embed-model]} (config)
        one (fn [batch est]
              (let [n (atom est)]
              (-> (js/fetch embed-url
                            (clj->js {:method "POST"
                                      :headers {"content-type" "application/json"}
                                      :body (js/JSON.stringify (clj->js {:model embed-model :input batch}))}))
                  (p/then (fn [r] (if (.-ok r)
                                    (.text r)
                                    (p/rejected (ex-info "embed error" {:status (.-status r)})))))
                  (p/then (fn [txt]
                            (let [resp (parse-json txt)]
                              (some->> (get-in resp [:usage :total_tokens]) (reset! n))
                              (->> (:data resp) (sort-by :index) (mapv :embedding)))))
                  (p/finally (fn [_ _] (swap! reserved - est) (spend! @n))))))]
    (p/let [parts (p/all (map one batches ests))]
      (vec (apply concat parts)))))))

(defn long-reply-cap
  "The reply cap for a call that may need a long answer — an intake part,
   one node per entity of a dense document: the provider's :max-output,
   else max-reply-tokens. A 48k-char process document needed 7.5–9.3k
   tokens per 20k-char part (business dogfood 2026-10-15); at 4096 it is
   read in 32 small parts, at 16k in 3. A provider that still cuts the
   reply short gets the part read again in halves (chat/send!)."
  []
  (or (:max-output backend) max-reply-tokens))

(defn chat!
  "system+user → promise of raw text, through the server's api/llm in the
   shape it names. Every reply is capped at `max-reply-tokens`; a call that
   could cross today's budget is refused before it is sent. A call that
   fails, is aborted or cannot be parsed still counts its prompt.
   `max-tokens` lowers the cap for one call."
  ([system user] (chat! system user nil))
  ([system user {:keys [max-tokens]}]
  (let [cap (or max-tokens max-reply-tokens)
        prompt (estimate system user) worst (+ prompt cap)]
  (or (admit worst)
  (let [{:keys [shape url model]} (config)
        n (atom prompt)
        [headers body]
        (case shape
          :anthropic
          [{"content-type" "application/json" "anthropic-version" "2023-06-01"}
           {:model model :max_tokens cap :system system
            :messages [{:role "user" :content user}]}]
          [{"content-type" "application/json"}
           {:model model :max_tokens cap
            :messages [{:role "system" :content system}
                       {:role "user" :content user}]}])]
    (-> (js/fetch url (clj->js {:method "POST"
                                :headers headers
                                :body (js/JSON.stringify (clj->js body))}))
        (p/then (fn [r] (if (.-ok r)
                          (.text r)
                          (p/rejected (ex-info "LLM error" {:status (.-status r)})))))
        (p/then (fn [txt]
                  (let [resp (parse-json txt)
                        text (extract-text shape resp)
                        {:keys [input_tokens output_tokens prompt_tokens completion_tokens total_tokens]} (:usage resp)]
                    (reset! n (or total_tokens
                                  (when (or input_tokens output_tokens) (+ (or input_tokens 0) (or output_tokens 0)))
                                  (when (or prompt_tokens completion_tokens) (+ (or prompt_tokens 0) (or completion_tokens 0)))
                                  (estimate system user text)))
                    text)))
        (p/finally (fn [_ _] (swap! reserved - worst) (spend! @n)))))))))
