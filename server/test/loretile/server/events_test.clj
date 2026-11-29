(ns loretile.server.events-test
  "The event store behind its protocol (loretile.server.events): every store
   keeps this contract; SQLite is the one there is."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [loretile.server.events :as events]
            [loretile.server.projection :as proj])
  (:import (java.io File)
           (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(defn- temp-dir ^File [] (.toFile (Files/createTempDirectory "loretile-events" (make-array FileAttribute 0))))

(defn- sqlite-store [] (events/sqlite (proj/open (str (temp-dir) "/loretile.sqlite3"))))

(defn- ev [id & [text]]
  {:ev/id id :ev/ns "g" :ev/actor "t" :ev/ts 1 :ev/type :change
   :ops [[:node-set id {:title (or text (str "Узел " id))}]]})

(defn- contract [st]
  (testing "batches come back in order, events as written"
    (events/write-batch! st "g-1" 1 [(ev "a") (ev "b")])
    (events/write-batch! st "g-1" 2 [(ev "c")])
    (events/write-batch! st "g-2" 1 [(ev "x")])
    (is (= [[1 [(ev "a") (ev "b")]] [2 [(ev "c")]]] (events/batches st "g-1")))
    (is (= ["g-1" "g-2"] (events/graph-ids st)))
    (is (= [] (events/batches st "nobody"))))
  (testing "a batch number is taken once — a second writer fails loudly"
    (is (thrown? Exception (events/write-batch! st "g-1" 2 [(ev "d")])))
    (is (= [[2 [(ev "c")]]] (rest (events/batches st "g-1")))))
  (testing "changesets: stored once, listed, read back; never a graph id"
    (events/put-changeset! st "cs-1" "---\ngraph: g-1\n---\n# Правка")
    (is (= ["cs-1"] (events/changeset-ids st)))
    (is (= "---\ngraph: g-1\n---\n# Правка" (events/changeset st "cs-1")))
    (is (nil? (events/changeset st "nope")))
    (is (thrown? Exception (events/put-changeset! st "cs-1" "again")))
    (is (= ["g-1" "g-2"] (events/graph-ids st))))
  (testing "a deleted graph is gone with the changesets named, the others stay"
    (events/put-changeset! st "cs-2" "---\ngraph: g-2\n---\nx")
    (events/delete-graph! st "g-2" ["cs-2"])
    (is (= [] (events/batches st "g-2")))
    (is (= ["g-1"] (events/graph-ids st)))
    (is (nil? (events/changeset st "cs-2")))
    (is (some? (events/changeset st "cs-1")))
    (is (= #{"g-2"} (events/deleted-ids st)) "its id is kept as deleted"))
  (testing "a big batch (many items' worth, non-ASCII) comes back whole"
    (let [big (mapv #(ev (str "n" %) (apply str "Длинный текст " % " " (repeat 400 "ж"))) (range 1200))]
      (events/write-batch! st "big" 1 big)
      (is (= [[1 big]] (events/batches st "big"))))))

(deftest sqlite-store-keeps-the-contract (contract (sqlite-store)))
