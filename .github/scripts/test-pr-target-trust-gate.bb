#!/usr/bin/env bb
;; BOXP-936: every job of the pull_request_target workflow (test.yaml) except
;; trust-gate must depend on trust-gate (directly or through needs), so that a
;; fork PR cannot reach a job that has secrets, a token or runs the PR's code.
;; status-check must run on failure() and depend on trust-gate, so that a failed
;; trust-gate makes the required check fail (not skip = pass).
;; Usage: bb .github/scripts/test-pr-target-trust-gate.bb [path/to/test.yaml]
(require '[clj-yaml.core :as yaml] '[clojure.string :as str])

(def path (or (first *command-line-args*) ".github/workflows/test.yaml"))
(def wf (yaml/parse-string (slurp path) :keywords false))
(def jobs (get wf "jobs"))

(defn needs-of [j]
  (let [n (get-in jobs [j "needs"])]
    (cond (nil? n) [] (string? n) [n] :else (vec n))))

(defn ancestors-of [j]
  (loop [todo (needs-of j) seen #{}]
    (if-let [x (first todo)]
      (if (seen x) (recur (rest todo) seen)
          (recur (concat (rest todo) (needs-of x)) (conj seen x)))
      seen)))

(def errors
  (concat
   (when-not (contains? jobs "trust-gate") ["trust-gate job is missing"])
   (when (seq (needs-of "trust-gate")) ["trust-gate must not need other jobs"])
   (when (re-find #"secrets\.|checkout" (pr-str (get jobs "trust-gate")))
     ["trust-gate must not use secrets or checkout"])
   (for [j (keys jobs)
         :when (not= j "trust-gate")
         :when (not (contains? (ancestors-of j) "trust-gate"))]
     (str "job " j " does not depend on trust-gate"))
   (when-not (some #{"trust-gate"} (needs-of "status-check"))
     ["status-check must need trust-gate directly"])
   (when-not (str/includes? (str (get-in jobs ["status-check" "if"])) "failure()")
     ["status-check must run on failure()"])
   (let [c (str (get-in jobs ["enable-auto-merge" "if"]))]
     (when (and (contains? jobs "enable-auto-merge")
                (not (str/includes? c "needs.trust-gate.result == 'success'")))
       ["enable-auto-merge (runs on !cancelled()) must require trust-gate success"]))))

(if (seq errors)
  (do (doseq [e errors] (println "FAIL:" e)) (System/exit 1))
  (println "OK:" (count jobs) "jobs, all gated by trust-gate"))
