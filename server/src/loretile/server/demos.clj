(ns loretile.server.demos
  "The demo graphs (kg/demo, served as public/demo/), seeded ONCE: when
   [:app :demos] is on and the database never held a graph, each demo log in
   [:app :demos-locale] becomes a server graph demo-<slug>, appended like any
   POST — judged by the guard, projected. Everyone shares them. Their titles
   are the UI's own (:ui/demo-*-t): the log stays as the generator wrote it."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [loretile.server.config :as config]
            [loretile.server.events :as events]
            [loretile.server.graphs :as graphs]
            [loretile.server.log :refer [log]]))

(def slugs ["sql" "infosec" "vineyard"])

(defn- read-log [f]
  (into [] (comp (remove #(or (str/blank? %) (str/starts-with? % ";"))) (map edn/read-string))
        (str/split-lines (slurp f :encoding "UTF-8"))))

(defn seed!
  "Seed the demo graphs into an empty database. → the ids seeded."
  []
  (when (and (graphs/configured?) (config/get-in-config [:app :demos])
             (empty? (events/graph-ids (graphs/event-store)))
             (empty? (events/deleted-ids (graphs/event-store))))
    (let [loc (config/get-in-config [:app :demos-locale])
          dir (io/file (config/get-in-config [:server :public-dir]) "demo")]
      (vec (for [slug slugs
                 :let [f (io/file dir (str slug "." loc ".edn"))
                       gid (str "demo-" slug)]
                 :when (.isFile f)]
             (let [r (graphs/append! gid (read-log f) 0)]
               (if (:error r)
                 (throw (ex-info (str "demo " gid " was refused: " (pr-str r)) {}))
                 (do (log "demo graph" gid "seeded:" (:stored r) "events") gid))))))))
