#!/usr/bin/env bb
;; BOXP-1200: the continuation policy that replaces the fixed 8-run limit with
;; progress and stagnation. Expected values come from the vault spec
;; Projects/task-board-continuation-policy/spec.md (sections 4, 5, 6, 8, 9, 11,
;; 12 and the examples P1-P9 / N1-N17 in section 13), not from the
;; implementation. All data is synthetic.
(require '[clojure.test :refer [deftest is testing run-tests]] '[clojure.string :as str] '[babashka.fs :as fs])
(def repo-root (-> *file* fs/parent fs/parent fs/parent str))
(System/setProperty "babashka.file" "/tmp/load-runner.bb")
(load-file (str repo-root "/docker/codex-workspace/task-board/task_board_runner.bb"))
(in-ns 'user)

;; ---------------------------------------------------------------------------
;; Pure step (spec 6). A run is a map of facts; `play` folds them from zero.

(def P {:class :progress})
(def H {:class :probe})
(def N {:class :none})
(defn ext [r] (assoc r :external? true))

(defn play
  "Fold runs from `state` (zero by default). Returns every step result."
  ([runs] (play nil runs))
  ([state runs]
   (loop [s state [r & more :as rs] runs i 1 out []]
     (if (empty? rs)
       out
       (let [res (continuation-step s (merge {:run-id (str "r" i)} r) (continuation-config))]
         (if (= :stop (:outcome res))
           (conj out res)
           (recur (:state res) more (inc i) (conj out res))))))))

(defn gate-at [results] (some (fn [[i r]] (when (= :gate-opened (:outcome r)) (inc i))) (map-indexed vector results)))
(defn stop-at [results] (some (fn [[i r]] (when (= :stop (:outcome r)) (inc i))) (map-indexed vector results)))
(defn final [results] (:state (last results)))

(deftest p1-progress-without-external-check-continues-past-eight
  (let [rs (play (repeat 12 P))]
    (is (= 12 (count rs)) "every run continues")
    (is (nil? (gate-at rs)))
    (is (nil? (stop-at rs)))
    (is (= 12 (:unverified (final rs))))
    (is (= [8] (keep-indexed (fn [i r] (when (:milestone? r) (inc i))) rs)) "one milestone record at the 8th run")))

(deftest p2-progress-with-new-pr-heads
  (let [rs (play (repeat 20 (ext P)))]
    (is (nil? (gate-at rs)))
    (is (zero? (:unverified (final rs))))))

(deftest p3-probe-then-progress
  (let [rs (play [H H P H H])]
    (is (nil? (gate-at rs)))
    (is (= [0 2] ((juxt :hard :soft) (final rs))))
    (is (= [0 0] ((juxt :hard :soft) (:state (nth rs 2)))) "progress resets both")))

(deftest p4-review-requested-at-gate
  (let [rs (play [N N N (assoc N :review-hold? true) (assoc N :receipt "BOXP-9") P P])]
    (is (= 3 (gate-at rs)))
    (is (nil? (stop-at rs)))
    (is (= {:hard 0 :soft 0 :unverified 0 :reviews 1}
           (select-keys (:state (nth rs 4)) [:hard :soft :unverified :reviews])))
    (is (nil? (:gate (:state (nth rs 4)))))
    (is (= 7 (count rs)))))

(deftest p5-dependency-done-starts-a-new-section
  (let [rs (play (concat (repeat 15 P) [(assoc P :dep? true)] (repeat 15 P)))]
    (is (nil? (gate-at rs)))
    (is (= 15 (:unverified (final rs))))))

(deftest p6-waiting-does-not-change-counts
  ;; Waiting runs are not continuation runs: they never reach the step.
  (let [a (final (play [N N]))
        b (final (play [N N]))]
    (is (= (dissoc a :last-run-id) (dissoc b :last-run-id)))))

(deftest p7-owner-retry-clears-everything
  (let [s (final (play [N N N (assoc N :review-hold? true)]))
        s (continuation-owner-reset s)]
    (is (= [0 0 0 0 0] ((juxt :hard :soft :unverified :reviews :total) s)))
    (is (nil? (:gate s)))))

(deftest p8-missing-class-is-a-probe
  (let [line "段階=作成; 進展=画面を直した; 根拠=比較図; 次=確認"]
    (is (= :probe (:class (progress-class line []))))
    (is (nil? (stop-at (play [H]))))))

(deftest p9-self-requested-review-receipt
  (let [rs (play [N N (assoc N :receipt "BOXP-9")])]
    (is (= [0 1] ((juxt :hard :reviews) (final rs))))))

(deftest n1-repeated-no-progress
  (let [rs (play (repeat 8 N))]
    (is (= 3 (gate-at rs)))
    (is (= 5 (stop-at rs)))))

(deftest n3-same-text-is-no-progress
  (let [line "区分=進展; 段階=作成; 進展=同じ;  根拠=同じ図; 次=x"
        c1 (progress-class line [])
        c2 (progress-class "区分=進展; 段階=作成; 進展=同じ; 根拠=同じ図 ; 次=y" [(:pair c1)])]
    (is (= :progress (:class c1)))
    (is (= [:none :same] ((juxt :class :reason) c2)))
    ;; first run progress, then same text: hard 1,2,3 at runs 2,3,4
    (let [rs (play (cons P (repeat 8 N)))]
      (is (= 4 (gate-at rs)))
      (is (= 6 (stop-at rs))))))

(deftest n4-probes-only
  (let [rs (play (repeat 9 H))]
    (is (= 5 (gate-at rs)))
    (is (= 7 (stop-at rs)))))

(deftest n6-third-time-after-two-reviews
  (let [rs (play (concat [N N N (assoc N :review-hold? true) (assoc N :receipt "BOXP-8")]
                         [N N N (assoc N :review-hold? true) (assoc N :receipt "BOXP-9")]
                         [N N N N]))]
    (is (= 13 (stop-at rs)))
    (is (= 2 (:reviews (:state (nth rs 9)))))))

(deftest n7-self-reported-progress-only
  (let [rs (play (concat (repeat 16 P) [(assoc P :review-hold? true) (assoc P :receipt "BOXP-8")]
                         (repeat 16 P) [(assoc P :review-hold? true) (assoc P :receipt "BOXP-9")]
                         (repeat 20 P)))]
    (is (= 16 (gate-at rs)))
    (is (= 52 (stop-at rs)))))

(deftest n9-review-ticket-stops-without-gate
  (let [rs (play (map #(assoc % :review-ticket? true) (repeat 5 N)))]
    (is (nil? (gate-at rs)))
    (is (= 3 (stop-at rs)))))

(deftest n10-same-run-twice-counts-once
  (let [s0 (:state (continuation-step nil {:run-id "a" :class :none} (continuation-config)))
        again (continuation-step s0 {:run-id "a" :class :none} (continuation-config))]
    (is (= 1 (:hard (:state again))))
    (is (= s0 (:state again)))))

(deftest n11-same-receipt-twice-resets-once
  (let [rs (play [N N (assoc N :receipt "BOXP-9") N N (assoc N :receipt "BOXP-9")])]
    (is (= 1 (:reviews (final rs))))
    (is (= 3 (:hard (final rs))) "the second receipt line does not reset again")))

(deftest gate-unknown-review-scan-holds
  (testing "spec 8: a scan failure is unknown: the miss count does not grow"
    (let [rs (play [N N N (assoc N :review-hold? true) (assoc N :review-hold? true) (assoc N :review-hold? true)])]
      (is (nil? (stop-at rs)))
      (is (= 0 (get-in (final rs) [:gate :misses]))))))

(deftest invalid-thresholds-use-defaults
  (with-redefs [env (fn [k & [d]] (case k "CODEX_TASK_BOARD_STALL_GATE_AT" "0" "CODEX_TASK_BOARD_PROBE_GATE_AT" "x" d))]
    (is (= 3 (:stall (continuation-config))))
    (is (= 5 (:probe (continuation-config))))
    (is (= 16 (:unverified (continuation-config))))))

;; ---------------------------------------------------------------------------
;; Record classification (spec 4).

(deftest classification-table
  (is (= [:none :missing] ((juxt :class :reason) (progress-class nil []))))
  (is (= [:none :no-progress] ((juxt :class :reason) (progress-class "区分=進展なし; 段階=検証; 進展=CI再実行; 根拠=なし; 次=待つ" []))))
  (is (= :probe (:class (progress-class "区分=仮説検証; 段階=検証; 進展=影の原因; 根拠=比較; 次=v12" []))))
  (is (= :probe (:class (progress-class "区分=進展; 段階=検証; 進展=; 根拠=比較; 次=v12" []))) "empty 進展= falls back to a probe")
  (is (= :probe (:class (progress-class "区分=よくなった; 進展=a; 根拠=b" []))) "unreadable 区分 is a probe")
  (is (= :progress (:class (progress-class "区分=進展; 段階=検証; 進展=穴 9048→0; 根拠=reveal/; 次=x" [])))))

(deftest stage-order
  (is (= ["作成" "検証" "配備" "本人受入"] continuation-stage-order))
  (is (= "検証" (:stage (progress-class "区分=進展; 段階=検証; 進展=a; 根拠=b" [])))))

;; ---------------------------------------------------------------------------
;; Policy switch, persistence and the runner wrapper (spec 6, 9, 11, 12).

(defn with-root [f]
  (let [dir (str (fs/create-temp-dir))]
    (try (with-redefs [root (constantly dir)] (f dir))
         (finally (fs/delete-tree dir)))))

(defn gate-of [policy facts]
  (with-redefs [continuation-policy (constantly policy)]
    (consume-continuation! "BOXP-1" (:run-id facts) {:ok? true} facts)))

(deftest count-policy-keeps-the-old-limit
  (with-root
    (fn [_]
      (with-redefs [continuation-limit (constantly 2)]
        (let [gs (mapv #(gate-of "count" {:run-id (str "r" %) :progress-line nil}) [1 2 3])]
          (is (= [true true false] (mapv :ok? gs)))
          (is (= "continuation-limit" (blocker-category "continue" 0 (last gs) nil)))
          (is (not (fs/exists? (continuation-state-path)))))))))

(deftest observe-policy-records-without-stopping
  (with-root
    (fn [_]
      (with-redefs [continuation-limit (constantly 100)]
        (let [gs (mapv #(gate-of "observe" {:run-id (str "r" %) :progress-line nil}) (range 1 7))]
          (is (every? :ok? gs) "observe never stops by the new rule")
          (is (not-any? #(get-in % [:continuation :would-stop?]) (take 4 gs)))
          (is (get-in (nth gs 4) [:continuation :would-stop?]) "the 5th no-progress run would stop")
          (is (fs/exists? (continuation-state-path))))))))

(deftest progress-policy-continues-past-eight-and-stops-on-stagnation
  (with-root
    (fn [_]
      (let [line #(str "区分=進展; 段階=作成; 進展=改善" % "; 根拠=比較" % "; 次=x")
            gs (mapv #(gate-of "progress" {:run-id (str "p" %) :progress-line (line %)}) (range 1 13))]
        (is (every? :ok? gs) "12 progress runs all continue")
        (is (not (fs/exists? (continuation-budget-path))) "the old budget does not grow under progress"))
      (with-redefs [continuation-limit (constantly 100)]
        (let [gs (mapv #(gate-of "progress" {:run-id (str "n" %) :progress-line "区分=進展なし; 段階=作成; 進展=なし; 根拠=なし; 次=x"}) (range 1 6))]
          (is (= [true true true true false] (mapv :ok? gs)))
          (is (get-in (nth gs 2) [:continuation :gate-opened?]))
          (is (= "stagnation-stop" (blocker-category "continue" 0 (last gs) nil)))
          (is (= "blocked" (final-status :implement "continue" 0 (last gs)))))))))

(deftest progress-policy-restores-from-summary
  (testing "N15: a removed state file is restored from the latest summary.edn"
    (with-root
      (fn [dir]
        (let [g (gate-of "progress" {:run-id "r1" :progress-line nil})]
          (fs/create-dirs (fs/path dir "runs" "BOXP-1" "r1"))
          (spit (str (fs/path dir "runs" "BOXP-1" "r1" "summary.edn")) (pr-str {:review-gate (persisted-review-gate g)}))
          (fs/delete (continuation-state-path))
          (let [g2 (gate-of "progress" {:run-id "r2" :progress-line nil})]
            (is (= 2 (get-in g2 [:continuation :hard])))))))))

(deftest progress-policy-unreadable-state-is-kept
  (with-root
    (fn [dir]
      (spit (str (continuation-state-path)) "{:broken")
      (let [g (gate-of "progress" {:run-id "r1" :progress-line nil})]
        (is (:ok? g))
        (is (= 1 (get-in g [:continuation :hard])))
        (is (seq (filter #(str/includes? (str (fs/file-name %)) "continuation-state.edn.unreadable") (fs/list-dir dir))))))))

(deftest n12-todo-hold-streak
  (with-root
    (fn [_]
      (with-redefs [continuation-policy (constantly "progress")]
        (let [gs (mapv #(consume-todo-hold! "BOXP-1" (str "t" %) {:ok? true} "rev-a") [1 2 3])]
          (is (= [false false true] (mapv #(boolean (:continuation-exhausted? %)) gs)))
          (is (:todo-gate-exhausted? (last gs))))
        (testing "a new acknowledged revision starts the streak again"
          (is (not (:continuation-exhausted? (consume-todo-hold! "BOXP-2" "u1" {:ok? true} "a"))))
          (consume-todo-hold! "BOXP-2" "u2" {:ok? true} "a")
          (is (not (:continuation-exhausted? (consume-todo-hold! "BOXP-2" "u3" {:ok? true} "b")))))
        (testing "spec 9: a run that ends without a hold (a continuation run) starts the streak again"
          (consume-todo-hold! "BOXP-4" "w1" {:ok? true} "a")
          (consume-todo-hold! "BOXP-4" "w2" {:ok? true} "a")
          (consume-continuation! "BOXP-4" "w3" {:ok? true} {:progress-line "区分=進展; 段階=作成; 進展=a; 根拠=b; 次=c"})
          (is (= 1 (:todo-hold-count (consume-todo-hold! "BOXP-4" "w4" {:ok? true} "a")))))
        (testing "the same run is counted once"
          (let [a (consume-todo-hold! "BOXP-3" "v1" {:ok? true} "a")
                b (consume-todo-hold! "BOXP-3" "v1" {:ok? true} "a")]
            (is (= (:todo-hold-count a) (:todo-hold-count b) 1))))))))

(deftest owner-retry-resets-state-file
  (with-root
    (fn [_]
      (gate-of "progress" {:run-id "r1" :progress-line nil})
      (gate-of "progress" {:run-id "r2" :progress-line nil})
      (clear-continuation-budget! "BOXP-1")
      (let [g (gate-of "progress" {:run-id "r3" :progress-line nil})]
        (is (= 1 (get-in g [:continuation :hard])))))))

(deftest stagnation-stop-contract
  (is (str/includes? (blocker-contract "stagnation-stop") "停滞"))
  (is (= "stagnation-stop" (blocker-category "continue" 0 {:ok? false :continuation-exhausted? true :stagnation-stop? true} nil))))


;; ---------------------------------------------------------------------------
;; Follow-ups from the codex review of arch#16630 (P2, spec 8, 12, 6 step 7-8).

(deftest review-ticket-unknown-scan-does-not-stop
  (testing "spec 8 table: a failed scan is unknown, never a Blocked, also on a review ticket"
    (let [rs (play (map #(assoc % :review-ticket? true :review-unknown? true) (repeat 5 N)))]
      (is (nil? (stop-at rs)))
      (is (nil? (gate-at rs)) "a review ticket never gets a gate")))
  (testing "once the scan reads again the review ticket stops as N9"
    (let [rs (play (concat (map #(assoc % :review-ticket? true :review-unknown? true) (repeat 3 N))
                           [(assoc N :review-ticket? true)]))]
      (is (= 4 (stop-at rs))))))

(defn- write-summary! [dir run-id m]
  (fs/create-dirs (fs/path dir "runs" "BOXP-1" run-id))
  (spit (str (fs/path dir "runs" "BOXP-1" run-id "summary.edn")) (pr-str m))
  (Thread/sleep 15))

(deftest restore-keeps-decided-reviews-heads-and-recent
  (testing "spec 8 / 12 (N11, N15): a lost state file does not re-apply a decided review, re-count a seen head or forget a repeated record"
    (with-root
      (fn [dir]
        (let [line "区分=進展; 段階=作成; 進展=穴 9048→0; 根拠=reveal; 次=x"
              heads {"https://github.com/o/r/pull/1" "aaa"}
              g1 (gate-of "progress" {:run-id "r1" :progress-line line :heads #{"https://github.com/o/r/pull/1@aaa"}
                                      :receipt "BOXP-9"})]
          (is (= 1 (get-in g1 [:continuation :reviews])))
          (write-summary! dir "r1" {:progress line
                                    :review-gate (persisted-review-gate (assoc g1 :checked-pr-heads heads))})
          ;; a summary of a run that was not a continuation run is not a source
          (write-summary! dir "w1" {:progress "区分=進展; 段階=作成; 進展=別; 根拠=別; 次=x"
                                    :review-gate {:checked-pr-heads {"https://github.com/o/r/pull/2" "bbb"}}})
          (fs/delete (continuation-state-path))
          (let [g2 (gate-of "progress" {:run-id "r2" :progress-line line :heads #{"https://github.com/o/r/pull/1@aaa"}
                                        :receipt "BOXP-9"})
                c (:continuation g2)]
            (is (= 1 (:reviews c)) "the decided review is not applied again")
            (is (nil? (:review c)))
            (is (= [] (:external c)) "the seen head is not a new external check")
            (is (= 1 (:unverified c)) "r1 saw a new head (0), r2 only the seen one (+1)")
            (is (= :same (:class c)) "the repeated record is still the same text")
            (is (= 1 (:hard c)))))))))

(deftest handoff-final-note-keeps-gate-and-milestone
  (testing "spec 6 steps 7-8: the gate and milestone lines are written on a handoff as well"
    (with-redefs [continuation-policy (constantly "progress")]
      (let [gate {:continuation {:gate-opened? true :reason :hard :hard 3 :soft 0 :unverified 3 :total 8
                                 :milestone? true :last-external []}}
            plain (continuation-note-tail true nil "claude-opus" gate)
            handoff (continuation-note-tail true "claude-fable" "claude-opus" gate)]
        (is (str/includes? plain "Ready継続"))
        (is (str/includes? plain "停滞関門"))
        (is (not (str/includes? handoff "Ready継続")) "the handoff record is its own bullet")
        (is (str/includes? handoff "停滞関門: 理由=無進展 3 連続"))
        (is (str/includes? handoff "節目の記録"))
        (is (nil? (continuation-note-tail false nil "claude-opus" gate)))))))

(defn- run-and-record!
  "One continuation run through the end-of-run step, with its summary.edn as
  the runner writes it (spec 12 reads those)."
  [dir policy run-id facts heads]
  (let [g (gate-of policy (assoc facts :run-id run-id))]
    (write-summary! dir run-id {:progress (:progress-line facts)
                                :review-gate (persisted-review-gate (assoc g :checked-pr-heads heads))})
    g))

(deftest recent-window-counts-records-with-empty-fields
  (testing "spec 4 / 16: a record whose 進展 and 根拠 are both empty is still one of the last 8, live and after a restore"
    (doseq [restore? [false true]]
      (with-root
        (fn [dir]
          (let [a "区分=進展; 段階=作成; 進展=穴 9048→0; 根拠=reveal; 次=x"
                empty-line "区分=仮説検証; 段階=作成; 進展=; 根拠=; 次=x"]
            (run-and-record! dir "observe" "r0" {:progress-line a} {})
            (doseq [i (range 1 9)]
              (run-and-record! dir "observe" (str "r" i) {:progress-line empty-line} {}))
            (when restore? (fs/delete (continuation-state-path)))
            (let [c (:continuation (gate-of "observe" {:run-id "r9" :progress-line a}))]
              (is (= :progress (:class c))
                  (str "A is out of the last 8 records" (when restore? " (restored)"))))))))))

(deftest seen-heads-are-not-cut-at-64
  (testing "spec 5 / 16: a head seen before the 65th other head is still not a new external check, live and after a restore"
    (doseq [restore? [false true]]
      (with-root
        (fn [dir]
          (let [line "区分=進展; 段階=作成; 進展=p; 根拠=b; 次=x"
                url "https://github.com/o/r/pull/1"
                sha #(format "%07x" (+ 0x1000000 %))]
            (doseq [i (range 65)]
              (run-and-record! dir "observe" (str "r" i)
                               {:progress-line (str line i) :heads #{(str url "@" (sha i))}}
                               {url (sha i)}))
            (when restore? (fs/delete (continuation-state-path)))
            (let [c (:continuation (gate-of "observe" {:run-id "r65" :progress-line (str line "z")
                                                       :heads #{(str url "@" (sha 0))}}))]
              (is (= [] (:external c))
                  (str "the first head was seen" (when restore? " (restored)"))))))))))

(let [{:keys [fail error]} (run-tests 'user)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
