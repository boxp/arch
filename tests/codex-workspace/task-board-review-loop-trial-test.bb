#!/usr/bin/env bb
;; BOXP-1315: review loop trial (3rd P0/P1 rule). Expected values come from
;; Projects/review-loop-trial/spec.md (vault), not from the implementation.
(require '[clojure.test :refer [deftest is testing run-tests]] '[clojure.string :as str] '[babashka.fs :as fs] '[cheshire.core :as json])
(System/setProperty "babashka.file" "/tmp/load-runner.bb")
(load-file "docker/codex-workspace/task-board/task_board_runner.bb")

(def salt "test-salt-0123456789")
(defn instant [days] (str (.plus (java.time.Instant/now) (java.time.Duration/ofSeconds (long (* days 86400))))))
(defn write-config! [dir m]
  (spit (str (fs/path dir "review-loop-trial.edn"))
        (pr-str (merge {:trial-id "BOXP-1315" :enabled true :salt salt :starts-at (instant -1) :ends-at (instant 7)} m))))
(defn events [dir]
  (let [f (fs/path dir "review-loop-trial.jsonl")]
    (if (fs/exists? f) (mapv #(json/parse-string % true) (str/split-lines (slurp (str f)))) [])))
(defn decisions [dir] (filterv #(= "decision" (:event %)) (events dir)))
(defn gate [url files & [severities]]
  {:gate :codex-review :failure-kind :findings :url url :blocking-files files
   :blocking-findings {:count (count (or severities files))}
   :blocking-items (mapv (fn [f s] {:severity s :location (str f ":1") :description "secret text"}) files (or severities (repeat "P1")))})
(defmacro with-root [[dir] & body]
  `(let [~dir (fs/create-temp-dir)]
     (try (with-redefs [root (fn [] ~dir)] ~@body) (finally (fs/delete-tree ~dir)))))
(defn blocking! [ticket run g]
  (record-same-file-review-streak! ticket run g)
  (record-review-loop-trial! ticket run g))

(deftest config-validity
  (with-root [dir]
    (is (nil? (review-loop-trial-config)) "no file: disabled by default")
    (write-config! dir {})
    (is (= "BOXP-1315" (:trial-id (review-loop-trial-config))))
    (doseq [[label m] [["enabled false" {:enabled false}] ["before start" {:starts-at (instant 1) :ends-at (instant 8)}]
                       ["after end" {:starts-at (instant -9) :ends-at (instant -1)}] ["longer than 57 days" {:starts-at (instant -1) :ends-at (instant 57)}]
                       ["short salt" {:salt "short"}] ["missing salt" {:salt nil}] ["bad time" {:ends-at "tomorrow"}] ["end before start" {:starts-at (instant -1) :ends-at (instant -2)}]]]
      (write-config! dir m)
      (is (nil? (review-loop-trial-config)) label))
    (spit (str (fs/path dir "review-loop-trial.edn")) "{:enabled true")
    (is (nil? (review-loop-trial-config)) "corrupt file")))

(deftest assignment
  ;; sha256("test-salt-0123456789:BOXP-N") first bytes: 1=cc 2=66 3=9b 4=62 5=70 6=e5
  (is (= [:control :control :intervention :control :control :intervention]
         (mapv #(review-loop-trial-group salt (str "BOXP-" %)) (range 1 7))))
  (is (= :intervention (review-loop-trial-group salt "BOXP-3"))))

(deftest rule-table
  (doseq [[k n expected] [[3 1 [24 54]] [3 2 [0 23]] [3 3 [24 81]] [3 7 [24 81]] [4 1 [16 38]] [4 2 [2 18]] [4 3 [18 57]]
                          [5 1 [11 33]] [5 2 [0 8]] [5 4 [11 42]] [6 1 [29 147]] [9 1 [29 147]] [6 2 [3 26]] [12 3 [32 176]]]]
    (is (= expected (review-loop-trial-rule-prediction k n)) (str k "x" n)))
  (is (nil? (review-loop-trial-rule-prediction 2 1))))

(deftest intervention-flow
  (with-root [dir]
    (write-config! dir {})
    (let [url "https://github.com/Boxp/Repo/pull/7"]
      (blocking! "BOXP-3" "r1" (gate url ["src/a.bb"]))
      (blocking! "BOXP-3" "r2" (gate url ["src/a.bb"]))
      (is (empty? (decisions dir)) "1st and 2nd are not decision points")
      (is (nil? (review-loop-trial-prompt "BOXP-3")))
      (blocking! "BOXP-3" "r3" (gate url ["src/a.bb" "src/b.bb"] ["P0" "P1"]))
      (let [[d :as ds] (decisions dir)]
        (is (= 1 (count ds)))
        (is (= {:ticket "BOXP-3" :pr "boxp/repo#7" :run "r3" :k 3 :eligible true :group "intervention" :trial-id "BOXP-1315"}
               (select-keys d [:ticket :pr :run :k :eligible :group :trial-id])))
        (is (= [0 23] (:rule-prediction d)) "k=3, 2 findings")
        (is (= {:k 3 :findings 2 :p0 1 :p1 1 :files 2 :repeat-files 1 :same-file-escalation true} (:features d)))
        (is (re-matches #"[0-9a-f]{64}" (:features-sha256 d)))
        (is (not (re-find #"(?i)boxp|repo|src/|secret" (json/generate-string (:features d)))) "no identifiers in features"))
      (testing "re-processing the same run does not record twice"
        (record-review-loop-trial! "BOXP-3" "r3" (gate url ["src/a.bb" "src/b.bb"] ["P0" "P1"]))
        (is (= 1 (count (decisions dir)))))
      (let [p (review-loop-trial-prompt "BOXP-3")]
        (is (str/includes? p "P0/P1 の指摘が 3 回続いています"))
        (is (str/includes? p "これは承認ではありません"))
        (is (not (re-find #"0/23|23|sha256|rule|features" p)) "predictions never reach the prompt"))
      (is (= 1 (count (filter #(= "instructed" (:event %)) (events dir)))))
      (blocking! "BOXP-3" "r4" (gate url ["src/a.bb"]))
      (is (= [3 4] (mapv :k (decisions dir))))
      (is (str/includes? (review-loop-trial-prompt "BOXP-3") "4 回続いています"))
      (testing "a passed review ends the instruction"
        (record-review-loop-trial! "BOXP-3" "r5" {:ok? true :checked-pr-urls [url]})
        (is (= 1 (count (filter #(= "pass" (:event %)) (events dir)))))
        (is (nil? (review-loop-trial-prompt "BOXP-3"))))
      (testing "passes of PRs without a decision point are not recorded"
        (record-review-loop-trial! "BOXP-3" "r6" {:ok? true :checked-pr-urls ["https://github.com/boxp/other/pull/1"]})
        (is (= 1 (count (filter #(= "pass" (:event %)) (events dir)))))))))

(deftest control-and-exclusions
  (with-root [dir]
    (write-config! dir {})
    (let [url "https://github.com/boxp/repo/pull/8"]
      (doseq [r ["c1" "c2" "c3"]] (blocking! "BOXP-1" r (gate url ["x.bb"])))
      (is (= ["control"] (mapv :group (decisions dir))))
      (is (= [[24 54]] (mapv :rule-prediction (decisions dir))) "predictions are recorded in both groups")
      (is (nil? (review-loop-trial-prompt "BOXP-1")) "control gets no instruction"))
    (testing "a PR already past 3 before the start is recorded as ineligible and not instructed"
      (let [url "https://github.com/boxp/repo/pull/9" old (instant -3)]
        (doseq [r ["o1" "o2" "o3"]]
          (spit (str (fs/path dir "same-file-review-history.jsonl"))
                (str (json/generate-string {:event "blocking" :ticket "BOXP-3" :run r :pr "boxp/repo#9" :files {"a" 1} :recorded-at old}) "\n") :append true))
        (blocking! "BOXP-3" "n4" (gate url ["a"]))
        (let [d (last (decisions dir))] (is (= [4 false] [(:k d) (:eligible d)])))
        (is (nil? (review-loop-trial-prompt "BOXP-3")))))
    (testing "a PR with 2 before the start becomes a decision point at its 3rd"
      (let [url "https://github.com/boxp/repo/pull/10" old (instant -3)]
        (doseq [r ["p1" "p2"]]
          (spit (str (fs/path dir "same-file-review-history.jsonl"))
                (str (json/generate-string {:event "blocking" :ticket "BOXP-6" :run r :pr "boxp/repo#10" :files {"a" 1} :recorded-at old}) "\n") :append true))
        (blocking! "BOXP-6" "q3" (gate url ["a"]))
        (let [d (last (decisions dir))] (is (= [3 true "intervention"] [(:k d) (:eligible d) (:group d)])))))
    (testing "other gate failures are not decision points"
      (let [before (count (events dir))]
        (record-review-loop-trial! "BOXP-3" "ci" {:gate :ci :failure-kind :failed :url "https://github.com/boxp/repo/pull/7"})
        (is (= before (count (events dir))))))))

(deftest inactive-and-failures
  (with-root [dir]
    (let [url "https://github.com/boxp/repo/pull/11"]
      (doseq [r ["i1" "i2" "i3"]] (blocking! "BOXP-3" r (gate url ["a"])))
      (is (empty? (events dir)) "disabled: nothing is recorded")
      (is (nil? (review-loop-trial-prompt "BOXP-3")))
      (write-config! dir {})
      (blocking! "BOXP-3" "i4" (gate url ["a"]))
      (is (some? (review-loop-trial-prompt "BOXP-3")))
      (write-config! dir {:starts-at (instant -9) :ends-at (instant -1)})
      (is (nil? (review-loop-trial-prompt "BOXP-3")) "after the end the instruction stops")
      (write-config! dir {})
      (testing "a decision point older than 7 days is not instructed"
        (let [f (str (fs/path dir "review-loop-trial.jsonl"))
              lines (map #(json/parse-string % true) (str/split-lines (slurp f)))]
          (spit f (str/join "" (map #(str (json/generate-string (assoc % :recorded-at (instant -8))) "\n") lines)))
          (is (nil? (review-loop-trial-prompt "BOXP-3")))))
      (testing "a corrupt record line does not break prompt generation"
        (spit (str (fs/path dir "review-loop-trial.jsonl")) "{not json\n" :append true)
        (is (nil? (review-loop-trial-prompt "BOXP-3"))))
      (testing "an unreadable 588 history records nothing rather than a wrong k"
        (fs/delete-tree (fs/path dir "review-loop-trial.jsonl"))
        (spit (str (fs/path dir "same-file-review-history.jsonl")) "{broken\n")
        (record-review-loop-trial! "BOXP-3" "i9" (gate url ["a"]))
        (is (empty? (decisions dir)))))))

(deftest wiring
  (let [parts (into {} (map (fn [p] [(str (fs/file-name p)) (slurp (str p))]) (fs/glob "docker/codex-workspace/task-board/runner" "*.bb")))
        all (apply str (vals parts))]
    (testing "the instruction goes only into the worker prompt, next to BOXP-588"
      (is (str/includes? (parts "03-quota-review.bb") "(when (#{:implement :review-fix :blocked-retry} action) (review-loop-trial-prompt ticket-id))"))
      (is (= 1 (count (re-seq #"\(review-loop-trial-prompt " all))) "called only from the worker prompt"))
    (testing "recording runs after the BOXP-588 record and cannot break the gate"
      (is (re-find #"record-same-file-review-streak! ticket-id run-id gate-result\).*\n.*\(try \(record-review-loop-trial! ticket-id run-id gate-result\) \(catch Throwable" (parts "08-process-card.bb"))))))

(let [result (run-tests 'user)] (when (pos? (+ (:fail result) (:error result))) (System/exit 1)))
