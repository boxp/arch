(require '[clojure.test :refer [deftest is run-tests]])
(load-file "scripts/codex-task-board-unused-report.bb")

(deftest reachability
  (let [defs {'entry '#{prod} 'prod #{} 'outside '#{leaf} 'leaf #{} 'self #{} 'both #{} 'unused #{}}
        result (classify defs #{'entry} #{'outside 'both} #{'self 'both})]
    (is (= {'outside :external-only 'leaf :external-only 'self :self-only 'both :both 'unused :unreferenced} result))))

(deftest evidence
  (let [today (java.time.LocalDate/parse "2026-12-14")
        condition {:days 30 :evidence {:verified-at "2026-12-14" :from "2026-11-14" :to "2026-12-14" :by "owner" :source "logs" :confirmed true}}]
    (is (= :met (condition-status condition today)))
    (is (= :unknown (condition-status (assoc-in condition [:evidence :from] "2026-11-15") today)))
    (is (= :unknown (condition-status (assoc-in condition [:evidence :verified-at] "2026-12-15") today)))
    (is (= :unknown (condition-status (assoc-in condition [:evidence :to] "2026-11-14") today)))
    (is (= :unknown (condition-status (assoc-in condition [:evidence :verified-at] "2026-12-06") today)))
    (is (= :unknown (condition-status (assoc-in condition [:evidence :source] "") today)))
    (is (= :unknown (condition-status (dissoc condition :evidence) today)))))

(deftest split-same-namespace
  (let [files ['entry-file 'part-file]
        contents {'entry-file '[(defn entry [] (live)) (defn run-tests! [] (only-test)) (when direct (case cmd "go" (entry) "test" (do (only-test) (run-tests!))))]
                  'part-file '[(declare unused) (defn live [] 1) (defn only-test [] 1) (defn unused [] 1)]}
        output (with-redefs [source-files (constantly files) forms contents test-refs (fn [_ _] #{})]
                 (with-out-str (reachability-report)))]
    (is (re-find #"unreferenced \(1\): unused" output))
    (is (re-find #"self-only \(1\): only-test" output))
    (is (not (re-find #"live" output)))))

(deftest weekly
  (let [today (LocalDate/parse "2026-12-14")
        record {:once true :evidence {:verified-at "2026-11-03" :confirmed true :by "reviewer" :source "ticket"}}]
    (is (= :met (condition-status record today)))
    (is (= :unknown (condition-status (assoc record :days 30) today)))
    (is (= :unknown (condition-status (assoc record :days 0) today))))
  (is (single-definition? "probe?" ["(defn probe? [] false)"] []))
  (is (not (single-definition? "probe?" ["(defn probe? [] false)"] ["(probe?)"])))
  (is (not (single-definition? "probe?" ["(probe?)"] [])))
  (is (not (single-definition? "probe?" [] ["(def probe? 1)"]))))

(deftest weekly-summary
  (let [entries [{:target "migrate" :ticket "BOXP-1"
                  :conditions [{:description "完了" :once true
                                :evidence {:verified-at "2026-11-01" :confirmed true :by "reviewer" :source "ticket"}}
                               {:description "30日" :days 30}]}
                 {:target "probe" :ticket "BOXP-2" :conditions [{:single-definition true}]}
                 {:target "missing" :ticket "BOXP-3" :conditions []}]
        report (fn [tests]
                 (with-redefs [source-files (constantly [:src]) test-files (constantly [:test])
                               slurp {:catalog (pr-str entries) :src "(def probe 1)" :test tests}]
                   (with-out-str (retirement-report :catalog (LocalDate/parse "2026-12-14")))))]
    (is (str/includes? (report "") "migrate — 未確認（BOXP-1）"))
    (is (str/includes? (report "") "probe — 条件充足（BOXP-2）"))
    (is (str/includes? (report "probe") "probe — 未確認（BOXP-2）"))
    (is (str/includes? (report "") "missing — 未確認（BOXP-3）"))))

(let [r (run-tests)] (when (pos? (+ (:fail r) (:error r))) (System/exit 1)))
