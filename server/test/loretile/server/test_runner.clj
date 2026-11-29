(ns loretile.server.test-runner
  "Every server test: `cd server && clojure -M:test`."
  (:require [clojure.test :refer [run-tests]]
            [loretile.server.events-test]
            [loretile.server.projection-test]))

(defn -main [& _]
  (let [{:keys [fail error]} (run-tests 'loretile.server.projection-test 'loretile.server.events-test)]
    (shutdown-agents)
    (System/exit (if (zero? (+ fail error)) 0 1))))
