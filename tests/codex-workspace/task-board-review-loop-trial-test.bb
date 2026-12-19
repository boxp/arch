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


;; ---- spec §8: Clef 2 prediction alongside the trial (CD-05) ----
(def now-i (java.time.Instant/parse "2026-12-19T12:00:00Z"))
(def fresh-usage {:status "ok" :success 1 :neurons 239.1 :fetched-at (- (.getEpochSecond now-i) 300)})
(defn live-usage [] (assoc fresh-usage :fetched-at (- (.getEpochSecond (java.time.Instant/now)) 60)))
(defn attempts [n at] (vec (repeat n {:event "clef2-attempt" :recorded-at at})))

(deftest clef2-check
  (testing "spec §8.3 examples"
    (is (nil? (review-loop-trial-clef2-check fresh-usage [] now-i)) "fresh usage, no attempts: send")
    (is (= "daily-neurons" (review-loop-trial-clef2-check (assoc fresh-usage :neurons 8001) [] now-i)))
    (is (nil? (review-loop-trial-clef2-check (assoc fresh-usage :neurons 8000) [] now-i)) "8,000 is still inside")
    (is (= "usage-unknown" (review-loop-trial-clef2-check (assoc fresh-usage :fetched-at (- (.getEpochSecond now-i) 1860)) [] now-i)) "31 minutes old")
    (is (= "usage-unknown" (review-loop-trial-clef2-check (assoc fresh-usage :success 0) [] now-i)))
    (is (= "usage-unknown" (review-loop-trial-clef2-check {:status "unavailable"} [] now-i)))
    (is (= "usage-unknown" (review-loop-trial-clef2-check (dissoc fresh-usage :neurons) [] now-i)) "no series is not zero")
    (is (= "daily-cap" (review-loop-trial-clef2-check fresh-usage (attempts 20 "2026-12-19T01:00:00Z") now-i)))
    (is (nil? (review-loop-trial-clef2-check fresh-usage (attempts 19 "2026-12-19T01:00:00Z") now-i)))
    (is (nil? (review-loop-trial-clef2-check fresh-usage (attempts 20 "2026-12-18T23:59:59Z") now-i)) "yesterday does not count for the day")
    (is (= "monthly-cap" (review-loop-trial-clef2-check fresh-usage (attempts 200 "2026-12-02T00:00:00Z") now-i)))
    (is (nil? (review-loop-trial-clef2-check fresh-usage (attempts 200 "2026-11-30T00:00:00Z") now-i)) "last month does not count")))

(deftest clef2-usage-parse
  (let [body (fn [rs] (json/generate-string {:status "success" :data {:resultType "vector" :result rs}}))
        s (fn [nm labels v] {:metric (assoc labels :__name__ nm) :value [1797684082.6 (str v)]})
        ok [(s "cloudflare_workers_ai_neurons_utc_day" {:date "2026-12-19" :basis "graphql_analytics"} 239.1)
            (s "cloudflare_workers_ai_neurons_fetched_timestamp_seconds" {:date "2026-12-19"} 1797683917)
            (s "cloudflare_workers_ai_usage_last_attempt_success" {} 1)]]
    (is (= {:status "ok" :neurons 239.1 :fetched-at 1797683917 :success 1}
           (parse-review-loop-trial-clef2-usage (body ok) "2026-12-19")))
    (is (nil? (:neurons (parse-review-loop-trial-clef2-usage (body ok) "2026-12-20"))) "another day's series is not today's")
    (is (= "unavailable" (:status (parse-review-loop-trial-clef2-usage "{broken" "2026-12-19"))))
    (is (= "unavailable" (:status (parse-review-loop-trial-clef2-usage (json/generate-string {:status "error"}) "2026-12-19"))))))

(deftest clef2-request-body
  (let [features {:k 3 :findings 2 :p0 1 :p1 1 :files 2 :repeat-files 1 :same-file-escalation true}
        b (review-loop-trial-clef2-body features)
        s (json/generate-string b)]
    (is (= "clef-2" (:model b)))
    (is (= "noul" (get-in b [:questions :q :type])))
    (is (= features (json/parse-string (last (str/split-lines (:state b))) true)) "the state carries exactly the 7 features")
    (is (not (re-find #"(?i)boxp|#|/|github|pull|trial|run" s)) "no identifiers in what is sent")
    (is (< (count (.getBytes s "UTF-8")) 4096) "fits the relay's 4KB body limit")
    (is (thrown? Exception (review-loop-trial-clef2-body (assoc features :ticket "BOXP-1"))) "an unexpected key is never sent")))

(defn serve! [handler]
  (let [port (with-open [s (java.net.ServerSocket. 0)] (.getLocalPort s))
        stop (org.httpkit.server/run-server handler {:port port :ip "127.0.0.1"})]
    [(str "http://127.0.0.1:" port "/clef-2") stop]))

(deftest clef2-flow
  (with-root [dir]
    (write-config! dir {:clef2 {:enabled true}})
    (let [received (atom [])
          [url stop] (serve! (fn [req] (swap! received conj (slurp (:body req)))
                               {:status 200 :headers {"Content-Type" "application/json"}
                                :body (json/generate-string {:result {:answers {:q 0.37}} :success true})}))
          pr-url "https://github.com/boxp/repo/pull/21"
          clef2 (fn [] (filterv #(= "clef2" (:event %)) (events dir)))]
      (try
        (with-redefs [review-loop-trial-clef2-url (fn [] url)
                      review-loop-trial-clef2-usage live-usage]
          (doseq [r ["f1" "f2" "f3"]] (blocking! "BOXP-1" r (gate pr-url ["src/a.bb"])))
          (is (= 1 (count @received)) "sent once at the decision point")
          (is (not (re-find #"(?i)boxp|repo|src/|secret|f3" (first @received))) "no identifiers leave the runner")
          (let [[c] (clef2) d (first (decisions dir))]
            (is (= {:status "ok" :p 0.37 :features-sha256 (:features-sha256 d) :run "f3" :pr "boxp/repo#21"}
                   (select-keys c [:status :p :features-sha256 :run :pr]))))
          (is (= 1 (count (filter #(= "clef2-attempt" (:event %)) (events dir)))))
          (testing "re-processing the same run does not send again"
            (record-review-loop-trial! "BOXP-1" "f3" (gate pr-url ["src/a.bb"]))
            (is (= 1 (count @received))))
          (testing "the prediction never reaches the worker prompt"
            (is (nil? (review-loop-trial-prompt "BOXP-1")) "control group"))
          (with-redefs [review-loop-trial-clef2-usage (fn [] {:status "unavailable"})]
            (blocking! "BOXP-1" "f4" (gate pr-url ["src/a.bb"]))
            (is (= 1 (count @received)) "usage unknown: not sent")
            (is (= ["skipped" "usage-unknown"] ((juxt :status :reason) (last (clef2)))))))
        (finally (stop))))))

(deftest clef2-failures-and-default
  (with-root [dir]
    (testing "without :clef2 nothing is sent and no clef2 record is made"
      (write-config! dir {})
      (let [called (atom 0)]
        (with-redefs [review-loop-trial-clef2-usage (fn [] (swap! called inc) fresh-usage)]
          (doseq [r ["d1" "d2" "d3"]] (blocking! "BOXP-1" r (gate "https://github.com/boxp/repo/pull/30" ["a"]))))
        (is (zero? @called))
        (is (empty? (filter #(str/starts-with? (str (:event %)) "clef2") (events dir))))))
    (testing "a 429 is recorded as failed, not retried, and does not break the decision record"
      (write-config! dir {:clef2 {:enabled true}})
      (let [hits (atom 0)
            [url stop] (serve! (fn [_] (swap! hits inc) {:status 429 :body "{}"}))]
        (try
          (with-redefs [review-loop-trial-clef2-url (fn [] url)
                        review-loop-trial-clef2-usage live-usage]
            (blocking! "BOXP-1" "d4" (gate "https://github.com/boxp/repo/pull/30" ["a"]))
            (record-review-loop-trial! "BOXP-1" "d4" (gate "https://github.com/boxp/repo/pull/30" ["a"])))
          (finally (stop)))
        (is (= 1 @hits))
        (is (= ["failed"] (mapv :status (filter #(= "clef2" (:event %)) (events dir)))))
        (is (= 2 (count (decisions dir))))))
    (testing "an unreachable relay is failed, not an exception"
      (with-redefs [review-loop-trial-clef2-url (fn [] "http://127.0.0.1:1/clef-2")
                    review-loop-trial-clef2-usage live-usage]
        (blocking! "BOXP-1" "d5" (gate "https://github.com/boxp/repo/pull/30" ["a"])))
      (is (= ["failed" "failed"] (mapv :status (filter #(= "clef2" (:event %)) (events dir))))))
    (testing "after the trial ends nothing is sent"
      (write-config! dir {:clef2 {:enabled true} :starts-at (instant -9) :ends-at (instant -1)})
      (let [called (atom 0)]
        (with-redefs [review-loop-trial-clef2-usage (fn [] (swap! called inc) (live-usage))]
          (blocking! "BOXP-1" "d6" (gate "https://github.com/boxp/repo/pull/30" ["a"])))
        (is (zero? @called))))))


;; ---- spec §9: Clef 2 picks the intervention group's fix strategy (CD-06) ----
(def strategy-config {:clef2 {:enabled true :strategy true}})
(defn fake-clef2
  "Stands in for the relay: records the clef2 result spec §8 would record, with p
  taken from the atom (nil = failed)."
  [p]
  (fn [config decision]
    (when decision
      (spit (str (review-loop-trial-log-path))
            (str (json/generate-string (cond-> {:event "clef2" :trial-id (:trial-id config) :ticket (:ticket decision) :pr (:pr decision)
                                                :run (:run decision) :status (if @p "ok" "failed") :recorded-at (str (java.time.Instant/now))}
                                         @p (assoc :p @p))) "\n")
            :append true))))
(defn instructed [dir] (filterv #(= "instructed" (:event %)) (events dir)))
(def focused-text "今回は指摘された箇所を中心に直してください")
(def broad-text "指摘されたファイルを最初から読み直し")
(def rethink-text "今の実装方針のままで指摘が止まるか")

(deftest strategy-selection
  (with-root [dir]
    (write-config! dir strategy-config)
    (let [p (atom 0.55) url "https://github.com/boxp/repo/pull/40"]
      (with-redefs [review-loop-trial-clef2! (fake-clef2 p)]
        (doseq [r ["s1" "s2" "s3"]] (blocking! "BOXP-3" r (gate url ["a"])))
        (testing "k=3, p=0.55: focused, the value never reaches the prompt"
          (let [text (review-loop-trial-prompt "BOXP-3")]
            (is (str/includes? text focused-text))
            (is (str/includes? text "省略せず"))
            (is (str/includes? text "これは承認ではありません"))
            (is (not (str/includes? text broad-text)))
            (is (not (re-find #"0\.55|55|clef|Clef|確率" text))))
          (is (= {:strategy "focused" :strategy-source "clef2" :policy "clef2-strategy-v1" :k 3 :rule-strategy "focused"}
                 (select-keys (last (instructed dir)) [:strategy :strategy-source :policy :k :rule-strategy])))
          (is (= "clef2-strategy-v1" (:policy (last (decisions dir))))))
        (testing "k=4 after focused, p=0.20: broad (the §4 text)"
          (reset! p 0.20)
          (blocking! "BOXP-3" "s4" (gate url ["a" "b"]))
          (let [text (review-loop-trial-prompt "BOXP-3")]
            (is (str/includes? text broad-text))
            (is (str/includes? text "4 回続いています")))
          (is (= ["broad" "broad"] ((juxt :strategy :rule-strategy) (last (instructed dir)))) "k=4 x 2 findings rule 2/18"))
        (testing "k=5 after broad, p=0.20: rethink"
          (blocking! "BOXP-3" "s5" (gate url ["a"]))
          (let [text (review-loop-trial-prompt "BOXP-3")]
            (is (str/includes? text rethink-text))
            (is (str/includes? text "blocked で本人に返して"))
            (is (str/includes? text "省略しないで")))
          (is (= "rethink" (:strategy (last (instructed dir))))))
        (testing "k=6 after rethink, p=0.40 exactly: focused"
          (reset! p 0.40)
          (blocking! "BOXP-3" "s6" (gate url ["a"]))
          (is (str/includes? (review-loop-trial-prompt "BOXP-3") focused-text))
          (is (= "focused" (:strategy (last (instructed dir))))))
        (testing "k=7 after rethink earlier, p=0.39: rethink again"
          (reset! p 0.39)
          (blocking! "BOXP-3" "s7" (gate url ["a"]))
          (review-loop-trial-prompt "BOXP-3")
          (is (= "rethink" (:strategy (last (instructed dir))))))))))

(deftest strategy-fallback-and-scope
  (with-root [dir]
    (let [p (atom nil) url "https://github.com/boxp/repo/pull/41"]
      (with-redefs [review-loop-trial-clef2! (fake-clef2 p)]
        (write-config! dir strategy-config)
        (testing "clef2 failed: fallback with the §4 text (the previous behaviour)"
          (doseq [r ["u1" "u2" "u3"]] (blocking! "BOXP-3" r (gate url ["a"])))
          (is (str/includes? (review-loop-trial-prompt "BOXP-3") broad-text))
          (is (= {:strategy "fallback" :strategy-source "fallback"} (select-keys (last (instructed dir)) [:strategy :strategy-source]))))
        (testing "after a fallback, a low p rethinks"
          (reset! p 0.1)
          (blocking! "BOXP-3" "u4" (gate url ["a"]))
          (is (str/includes? (review-loop-trial-prompt "BOXP-3") rethink-text)))
        (testing "no clef2 record at all (skipped, not sent): fallback"
          (with-redefs [review-loop-trial-clef2! (fn [_ _] nil)]
            (blocking! "BOXP-6" "v1" (gate "https://github.com/boxp/repo/pull/42" ["a"]))
            (blocking! "BOXP-6" "v2" (gate "https://github.com/boxp/repo/pull/42" ["a"]))
            (blocking! "BOXP-6" "v3" (gate "https://github.com/boxp/repo/pull/42" ["a"])))
          (is (str/includes? (review-loop-trial-prompt "BOXP-6") broad-text))
          (is (= "fallback" (:strategy (last (instructed dir))))))
        (testing "control group gets nothing even with p"
          (reset! p 0.9)
          (doseq [r ["w1" "w2" "w3"]] (blocking! "BOXP-1" r (gate "https://github.com/boxp/repo/pull/43" ["a"])))
          (is (nil? (review-loop-trial-prompt "BOXP-1"))))
        (testing "without :strategy the §4 text is used and the records carry no strategy or policy"
          (write-config! dir {:clef2 {:enabled true}})
          (reset! p 0.9)
          (doseq [r ["x1" "x2" "x3"]] (blocking! "BOXP-13" r (gate "https://github.com/boxp/repo/pull/44" ["a"])))
          (is (= :intervention (review-loop-trial-group salt "BOXP-13")))
          (let [text (review-loop-trial-prompt "BOXP-13")]
            (is (str/includes? text broad-text))
            (is (not (str/includes? text focused-text))))
          (let [i (last (instructed dir)) d (last (decisions dir))]
            (is (= "BOXP-13" (:ticket i)))
            (is (not-any? #(contains? i %) [:strategy :strategy-source :policy :rule-strategy]))
            (is (not (contains? d :policy)))))
        (testing "a corrupt log line still gives a prompt"
          (write-config! dir strategy-config)
          (spit (str (review-loop-trial-log-path)) "{broken\n" :append true)
          (is (some? (review-loop-trial-prompt "BOXP-3"))))))))

(deftest strategy-several-open-prs
  ;; spec §9.3 4 / §9.4: one instruction for the ticket; the other open PR's record
  ;; carries the same strategy and policy, marked other-pr, and counts as earlier.
  (with-root [dir]
    (write-config! dir strategy-config)
    (let [p (atom 0.20) a "https://github.com/boxp/repo/pull/50" b "https://github.com/boxp/repo/pull/51" a-id "boxp/repo#50" b-id "boxp/repo#51"]
      (with-redefs [review-loop-trial-clef2! (fake-clef2 p)]
        (doseq [r ["b1" "b2" "b3"]] (blocking! "BOXP-6" r (gate b ["x"])))
        (doseq [r ["a1" "a2" "a3" "a4"]] (blocking! "BOXP-6" r (gate a ["y"])))
        (is (str/includes? (review-loop-trial-prompt "BOXP-6") broad-text))
        (let [by-pr (into {} (map (juxt :pr identity) (take-last 2 (instructed dir))))]
          (is (= {:strategy "broad" :strategy-source "clef2" :policy "clef2-strategy-v1" :k 4}
                 (select-keys (by-pr a-id) [:strategy :strategy-source :policy :k])))
          (is (= {:strategy "broad" :strategy-source "other-pr" :policy "clef2-strategy-v1" :k 3}
                 (select-keys (by-pr b-id) [:strategy :strategy-source :policy :k])))
          (is (not (contains? (by-pr b-id) :rule-strategy))))
        (testing "PR-B k=4, p=0.20 after its other-pr broad: rethink"
          (reset! p 0.20)
          (record-review-loop-trial! "BOXP-6" "a5" {:gate :ci :checked-pr-urls [a]})
          (blocking! "BOXP-6" "b4" (gate b ["x"]))
          (is (str/includes? (review-loop-trial-prompt "BOXP-6") rethink-text))
          (is (= [b-id "rethink" "clef2"] ((juxt :pr :strategy :strategy-source) (last (instructed dir))))))))))

(deftest strategy-choice-table
  (is (= "focused" (review-loop-trial-strategy 0.55 [])))
  (is (= "focused" (review-loop-trial-strategy 0.40 ["broad"])))
  (is (= "broad" (review-loop-trial-strategy 0.20 [])))
  (is (= "broad" (review-loop-trial-strategy 0.20 ["focused"])))
  (is (= "rethink" (review-loop-trial-strategy 0.20 ["focused" "broad"])))
  (is (= "rethink" (review-loop-trial-strategy 0.20 ["fallback"])))
  (is (= "fallback" (review-loop-trial-strategy nil ["broad"]))))
(let [result (run-tests 'user)] (when (pos? (+ (:fail result) (:error result))) (System/exit 1)))
