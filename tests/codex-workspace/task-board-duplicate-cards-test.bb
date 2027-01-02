#!/usr/bin/env bb
;; BOXP-847: duplicate board cards are reduced to one card only when the ticket
;; frontmatter decides it (D4), a Board conflict does not exit the runner (D1)
;; and a run that already returned its result is not dispatched again from In
;; Progress (D3). Expected values come from the spec section 「重複カードの収束と、
;; 結果を返した run の再実行防止」 in Projects/task-board-assignment-integrity/spec.md
;; (Obsidian vault), not from the implementation. All data is synthetic.
(require '[clojure.test :refer [deftest is testing run-tests]] '[clojure.string :as str] '[babashka.fs :as fs])
(System/setProperty "babashka.file" "/tmp/load-runner.bb")
(load-file "docker/codex-workspace/task-board/task_board_runner.bb")

;; Revisions encode epoch millis in base 36; R1 < R2 < R3.
(def R1 (str (Long/toString 1700000000000 36) "-0001"))
(def R2 (str (Long/toString 1700000100000 36) "-0002"))
(def R3 (str (Long/toString 1700000200000 36) "-0003"))

(defn card-line [id status assignee rev]
  (str "- [" (if (= "done" status) "x" " ") "] [[Tickets/" id "|" id ": t]] #ticket status::" status " priority::medium"
       (when assignee (str " assignee::" assignee)) (when rev (str " rev::" rev))))

(def lane-of {"ready" "Ready" "in-progress" "In Progress" "blocked" "Blocked" "done" "Done"})

(defn card [idx status assignee rev & [id]]
  (let [id (or id "BOXP-1")]
    {:ticket-id id :lane (lane-of status) :status status :idx idx :line (card-line id status assignee rev)}))

(defn fm [status assignee rev] {:status status :assignee assignee :board_rev rev})

(defn decide [cards ticket]
  (when-let [{:keys [keep drop rule]} (duplicate-resolution cards ticket)]
    {:rule rule :keep (:idx keep) :drop (set (map :idx drop))}))

;; ---------------------------------------------------------------------------
;; D4 decision table (spec examples 1-4 and the 「触らない」 conditions)

(deftest decision-table
  (testing "example 1: Ready R1 + In Progress R1, ticket in-progress R1 -> K1 keeps In Progress"
    (is (= {:rule :k1 :keep 2 :drop #{1}}
           (decide [(card 1 "ready" "claude-opus" R1) (card 2 "in-progress" "claude-opus" R1)]
                   (fm "in-progress" "claude-opus" R1)))))
  (testing "example 2: three identical Done R1, ticket done boxp R2 -> K2 keeps one"
    (is (= {:rule :k2 :keep 1 :drop #{2 3}}
           (decide [(card 1 "done" "claude-opus" R1) (card 2 "done" "claude-opus" R1) (card 3 "done" "claude-opus" R1)]
                   (fm "done" "boxp" R2)))))
  (testing "example 3: a card newer than the ticket (sync in flight) -> untouched"
    (is (nil? (decide [(card 1 "in-progress" "claude-opus" R1) (card 2 "ready" "codex" R2)]
                      (fm "in-progress" "claude-opus" R1)))))
  (testing "example 3 continued: the ticket R2 (ready) arrives -> K1 keeps Ready R2"
    (is (= {:rule :k1 :keep 2 :drop #{1}}
           (decide [(card 1 "in-progress" "claude-opus" R1) (card 2 "ready" "codex" R2)]
                   (fm "ready" "codex" R2)))))
  (testing "example 4: rev-less legacy cards -> untouched, even when identical"
    (is (nil? (decide [(card 1 "done" "boxp" nil) (card 2 "done" "boxp" nil)] (fm "done" "boxp" nil))))
    (is (nil? (decide [(card 1 "done" "boxp" nil) (card 2 "done" "boxp" nil)] (fm "done" "boxp" R1))))
    (is (nil? (decide [(card 1 "done" "boxp" R1) (card 2 "done" "boxp" nil)] (fm "done" "boxp" R1)))))
  (testing "ticket file missing or without board_rev -> untouched"
    (is (nil? (decide [(card 1 "done" "boxp" R1) (card 2 "done" "boxp" R1)] nil)))
    (is (nil? (decide [(card 1 "done" "boxp" R1) (card 2 "done" "boxp" R1)] (fm "done" "boxp" nil)))))
  (testing "identical copies newer than the ticket -> untouched (conservative)"
    (is (nil? (decide [(card 1 "done" "boxp" R3) (card 2 "done" "boxp" R3)] (fm "done" "boxp" R2)))))
  (testing "two different lines matching the ticket lane and rev -> untouched"
    (is (nil? (decide [(card 1 "in-progress" "claude-opus" R1) (card 2 "in-progress" "codex" R1)]
                      (fm "in-progress" "claude-opus" R1)))))
  (testing "no card matches the ticket and lines differ -> untouched"
    (is (nil? (decide [(card 1 "ready" "claude-opus" R1) (card 2 "in-progress" "claude-opus" R1)]
                      (fm "done" "boxp" R2)))))
  (testing "K1 keeps one of several identical matches and drops the rest"
    (is (= {:rule :k1 :keep 2 :drop #{1 3}}
           (decide [(card 1 "ready" "claude-opus" R1) (card 2 "in-progress" "claude-opus" R1) (card 3 "in-progress" "claude-opus" R1)]
                   (fm "in-progress" "claude-opus" R1)))))
  (testing "a single card is never a duplicate"
    (is (nil? (decide [(card 1 "done" "boxp" R1)] (fm "done" "boxp" R1))))))

;; ---------------------------------------------------------------------------
;; Temporary vault

(defn board-text [cards-by-lane]
  (str "# Task Board\n\n"
       (str/join "\n" (for [lane ["Backlog" "Ready" "In Progress" "Blocked" "Done"]]
                        (str "## " lane "\n\n" (str/join "\n" (get cards-by-lane lane)) (when (seq (get cards-by-lane lane)) "\n"))))))

(defn ticket-text [id status assignee rev]
  (str "---\nid: " id "\nstatus: " status "\nassignee: " (or assignee "") "\n"
       (when rev (str "board_rev: " rev "\n")) "---\n\n# " id ": t\n\n## Notes\n"))

(def clock (atom (java.time.Instant/parse "2026-11-30T00:00:00Z")))
(defn advance! [seconds] (swap! clock #(.plusSeconds % seconds)))

(defn with-env [f]
  (let [dir (fs/create-temp-dir)
        vault-dir (fs/path dir "vault")
        root-dir (fs/path dir "root")]
    (fs/create-dirs (fs/path vault-dir "Tickets"))
    (fs/create-dirs (fs/path vault-dir "Boards"))
    (fs/create-dirs (fs/path root-dir "runs"))
    (reset! duplicate-observations {})
    (reset! held-result-notices {})
    (reset! held-result-index-seeded? false)
    (try
      (with-redefs [root (fn [] (str root-dir)) vault (fn [] (str vault-dir)) log! (fn [& _] nil) record-result-hold-event! (fn [& _] nil)
                    now (fn [] @clock)]
        (f {:vault vault-dir :root root-dir}))
      (finally (fs/delete-tree dir)))))

(defn board-file [env] (str (fs/path (:vault env) "Boards" "Task Board.md")))
(defn write-board! [env m] (spit (board-file env) (board-text m)))
(defn write-ticket! [env id status assignee rev] (spit (str (fs/path (:vault env) "Tickets" (str id ".md"))) (ticket-text id status assignee rev)))
(defn ticket [env id] (slurp (str (fs/path (:vault env) "Tickets" (str id ".md")))))
(defn cards-of [env id] (filter #(= id (:ticket-id %)) (parse-board-cards (vec (read-lines (board-path))))))
(defn lanes-of [env id] (sort (map :lane (cards-of env id))))

(deftest convergence-waits-for-the-settle-window
  (with-env
    (fn [env]
      (write-ticket! env "BOXP-1" "in-progress" "claude-opus" R1)
      (write-board! env {"Ready" [(card-line "BOXP-1" "ready" "claude-opus" R1)]
                         "In Progress" [(card-line "BOXP-1" "in-progress" "claude-opus" R1)]})
      (converge-duplicate-cards!)
      (is (= ["In Progress" "Ready"] (lanes-of env "BOXP-1")) "first observation: no write")
      (advance! 59)
      (converge-duplicate-cards!)
      (is (= ["In Progress" "Ready"] (lanes-of env "BOXP-1")) "59 s: still waiting")
      (advance! 1)
      (converge-duplicate-cards!)
      (is (= ["In Progress"] (lanes-of env "BOXP-1")) "60 s unchanged: K1 keeps In Progress")
      (is (= 1 (count (re-seq #"重複カード2枚を1枚に収束" (ticket env "BOXP-1")))) "one note")
      (advance! 120)
      (converge-duplicate-cards!)
      (is (= 1 (count (re-seq #"重複カード" (ticket env "BOXP-1")))) "no further note"))))

(deftest a-changed-duplicate-set-restarts-the-window
  (with-env
    (fn [env]
      (write-ticket! env "BOXP-1" "done" "boxp" R2)
      (write-board! env {"Done" (repeat 2 (card-line "BOXP-1" "done" "claude-opus" R1))})
      (converge-duplicate-cards!)
      (advance! 50)
      ;; another merge adds a third copy: the set changed, the window restarts
      (write-board! env {"Done" (repeat 3 (card-line "BOXP-1" "done" "claude-opus" R1))})
      (converge-duplicate-cards!)
      (advance! 30)
      (converge-duplicate-cards!)
      (is (= 3 (count (cards-of env "BOXP-1"))))
      (advance! 30)
      (converge-duplicate-cards!)
      (is (= 1 (count (cards-of env "BOXP-1"))) "example 2: K2")
      ;; the remaining card and the ticket now differ only by rev; the existing
      ;; rev-mismatch repair (not part of this change) aligns them later.
      (is (= R1 (card-rev (first (cards-of env "BOXP-1"))))))))

(deftest moving-a-card-line-to-another-lane-restarts-the-window
  ;; Moving a line in Obsidian keeps its text. The observed set must include
  ;; the lane, otherwise the window is not restarted and the moved card could
  ;; be removed before the ticket frontmatter of that move arrives.
  (with-env
    (fn [env]
      (write-ticket! env "BOXP-1" "done" "boxp" R1)
      (write-board! env {"Done" (repeat 2 (card-line "BOXP-1" "done" "boxp" R1))})
      (converge-duplicate-cards!)
      (advance! 50)
      (write-board! env {"Ready" [(card-line "BOXP-1" "done" "boxp" R1)]
                         "Done" [(card-line "BOXP-1" "done" "boxp" R1)]})
      (converge-duplicate-cards!)
      (advance! 10)
      (converge-duplicate-cards!)
      (is (= ["Done" "Ready"] (lanes-of env "BOXP-1")) "60 s after the first set, 10 s after the move: no write")
      (advance! 50)
      (converge-duplicate-cards!)
      (is (= ["Done"] (lanes-of env "BOXP-1")) "the moved set stayed 60 s and the ticket still says done: K1"))))

(deftest untouched-sets-stay-as-written
  (with-env
    (fn [env]
      (write-ticket! env "BOXP-210" "done" "boxp" nil)
      (write-ticket! env "BOXP-2" "in-progress" "claude-opus" R1)
      (write-board! env {"Ready" [(card-line "BOXP-2" "ready" "codex" R2)]
                         "In Progress" [(card-line "BOXP-2" "in-progress" "claude-opus" R1)]
                         "Done" (repeat 2 (card-line "BOXP-210" "done" "boxp" nil))})
      (let [before (slurp (board-file env))]
        (converge-duplicate-cards!)
        (advance! 3600)
        (converge-duplicate-cards!)
        (is (= before (slurp (board-file env))))
        (is (not (str/includes? (ticket env "BOXP-2") "重複カード")))))))

(deftest missing-ticket-is-untouched
  (with-env
    (fn [env]
      (write-board! env {"Done" (repeat 2 (card-line "BOXP-9" "done" "boxp" R1))})
      (converge-duplicate-cards!)
      (advance! 3600)
      (converge-duplicate-cards!)
      (is (= 2 (count (cards-of env "BOXP-9")))))))

;; ---------------------------------------------------------------------------
;; D1: a Board conflict is an exception, not a process exit

(deftest move-card-conflict-throws
  (with-env
    (fn [env]
      (write-ticket! env "BOXP-1" "in-progress" "claude-opus" R1)
      (write-board! env {"In Progress" (repeat 2 (card-line "BOXP-1" "in-progress" "claude-opus" R1))})
      (let [e (try (move-card! "BOXP-1" "done") nil (catch clojure.lang.ExceptionInfo e e))]
        (is (= :board-conflict (:type (ex-data e))))
        (is (= "done" (:target-status (ex-data e)))))
      (let [e (try (move-card! "BOXP-404" "done") nil (catch clojure.lang.ExceptionInfo e e))]
        (is (= :board-conflict (:type (ex-data e))) "missing card")))))

;; ---------------------------------------------------------------------------
;; D3: no re-dispatch from In Progress after a returned result

(defn write-run! [env id run-id status message]
  (let [dir (fs/path (:root env) "runs" id run-id)]
    (fs/create-dirs dir)
    (spit (str (fs/path dir "summary.edn")) (pr-str {:ticket id :run-id run-id :status status}))
    (when message (spit (str (fs/path dir "last-message.md")) message))))

(deftest held-result-run-table
  (with-env
    (fn [env]
      (testing "transition-pending -> held"
        (write-run! env "BOXP-1" "20261129T000000Z-a" :transition-pending "TASK_BOARD_RESULT: done")
        (is (= "20261129T000000Z-a" (held-result-run "BOXP-1"))))
      (testing "interrupted after done / blocked -> held (example 6)"
        (write-run! env "BOXP-2" "20261129T000000Z-b" :interrupted "x\nTASK_BOARD_RESULT: done\n")
        (is (some? (held-result-run "BOXP-2")))
        (write-run! env "BOXP-3" "20261129T000000Z-c" :interrupted "TASK_BOARD_RESULT: blocked")
        (is (some? (held-result-run "BOXP-3"))))
      (testing "interrupted without a result (agent stopped mid-run) -> resumes as before"
        (write-run! env "BOXP-4" "20261129T000000Z-d" :interrupted nil)
        (is (nil? (held-result-run "BOXP-4")))
        (write-run! env "BOXP-5" "20261129T000000Z-e" :interrupted "TASK_BOARD_RESULT: continue")
        (is (nil? (held-result-run "BOXP-5"))))
      (testing "a completed run (e.g. review-gate retry left In Progress) -> not held"
        (write-run! env "BOXP-6" "20261129T000000Z-f" :succeeded "TASK_BOARD_RESULT: done")
        (is (nil? (held-result-run "BOXP-6"))))
      (testing "only the latest run counts"
        (write-run! env "BOXP-2" "20261130T000000Z-g" :succeeded "TASK_BOARD_RESULT: continue")
        (is (nil? (held-result-run "BOXP-2")))))))

(deftest held-in-progress-card-is-not-a-candidate
  (with-env
    (fn [env]
      (write-ticket! env "BOXP-1" "in-progress" "claude-opus" R1)
      (write-ticket! env "BOXP-2" "ready" "claude-opus" R1)
      (write-run! env "BOXP-1" "20261129T000000Z-a" :interrupted "TASK_BOARD_RESULT: done")
      (write-run! env "BOXP-2" "20261129T000000Z-b" :interrupted "TASK_BOARD_RESULT: done")
      (write-board! env {"Ready" [(card-line "BOXP-2" "ready" "claude-opus" R1)]
                         "In Progress" [(card-line "BOXP-1" "in-progress" "claude-opus" R1)]})
      (let [ids (set (map :ticket-id (candidate-cards)))]
        (is (not (ids "BOXP-1")) "In Progress after a returned result is held")
        (is (ids "BOXP-2") "Ready (a new request) is dispatched"))
      (candidate-cards)
      (is (= 1 (count (re-seq #"結果返却済みの保留" (ticket env "BOXP-1")))) "Notes once"))))

(deftest moving-a-held-card-out-of-in-progress-releases-the-hold
  (with-env
    (fn [env]
      (write-ticket! env "BOXP-1" "in-progress" "claude-opus" R1)
      (write-run! env "BOXP-1" "20261129T000000Z-a" :transition-pending "TASK_BOARD_RESULT: done")
      (write-board! env {"In Progress" [(card-line "BOXP-1" "in-progress" "claude-opus" R1)]})
      (is (not-any? #(= "BOXP-1" (:ticket-id %)) (candidate-cards)) "held while In Progress")
      (doseq [[lane status] [["Done" "done"] ["Blocked" "blocked"]]]
        (testing (str "Owner moves it to " lane ", restart, then back to In Progress")
          (write-ticket! env "BOXP-1" status "claude-opus" R1)
          (write-board! env {lane [(card-line "BOXP-1" status "claude-opus" R1)]})
          (candidate-cards)
          (reset! held-result-notices {})
          (write-ticket! env "BOXP-1" "in-progress" "claude-opus" R1)
          (write-board! env {"In Progress" [(card-line "BOXP-1" "in-progress" "claude-opus" R1)]})
          (is (some #(= "BOXP-1" (:ticket-id %)) (candidate-cards)) "the new request is dispatched")
          (is (nil? (held-result-run "BOXP-1")))
          ;; re-arm for the next lane
          (write-run! env "BOXP-1" "20261129T000000Z-a" :transition-pending "TASK_BOARD_RESULT: done")
          (is (not-any? #(= "BOXP-1" (:ticket-id %)) (candidate-cards))))))))


;; BOXP-847 round 4 (spec D2/D3 改訂): only a final result (done / blocked) is
;; held, and the hold is recorded when it is born and released by observing
;; the ticket's cards, duplicates included.

(deftest a-continue-result-is-not-held
  (with-env
    (fn [env]
      (write-ticket! env "BOXP-1" "in-progress" "claude-opus" R1)
      (write-run! env "BOXP-1" "20261129T000000Z-a" :transition-pending "TASK_BOARD_RESULT: continue")
      (write-board! env {"In Progress" [(card-line "BOXP-1" "in-progress" "claude-opus" R1)]})
      (is (nil? (held-result-run "BOXP-1")) "continue is not a final result")
      (is (some #(= "BOXP-1" (:ticket-id %)) (candidate-cards)) "continues from In Progress once the duplicate is gone"))))

(defn back-to-in-progress-dispatches? [env]
  (reset! held-result-notices {})
  (write-ticket! env "BOXP-1" "in-progress" "claude-opus" R1)
  (write-board! env {"In Progress" [(card-line "BOXP-1" "in-progress" "claude-opus" R1)]})
  (boolean (some #(= "BOXP-1" (:ticket-id %)) (candidate-cards))))

(deftest a-held-duplicate-cleaned-to-one-final-card-releases-the-hold
  (doseq [[lane status] [["Done" "done"] ["Blocked" "blocked"]]]
    (testing lane
      (with-env
        (fn [env]
          (write-ticket! env "BOXP-1" "in-progress" "claude-opus" R1)
          (write-run! env "BOXP-1" "20261129T000000Z-a" :transition-pending "TASK_BOARD_RESULT: done")
          (write-board! env {"In Progress" [(card-line "BOXP-1" "in-progress" "claude-opus" R1)]
                             "Done" [(card-line "BOXP-1" "done" "claude-opus" R1)]})
          (is (not-any? #(= "BOXP-1" (:ticket-id %)) (candidate-cards)) "duplicate: not dispatched")
          (write-ticket! env "BOXP-1" status "boxp" R1)
          (write-board! env {lane [(card-line "BOXP-1" status "boxp" R1)]})
          (candidate-cards)
          (is (back-to-in-progress-dispatches? env) "a later In Progress is a new request"))))))

(deftest a-hold-born-before-any-poll-is-released
  (with-env
    (fn [env]
      (write-ticket! env "BOXP-1" "in-progress" "claude-opus" R1)
      (fs/create-dirs (fs/path (:root env) "runs" "BOXP-1" "20261129T000000Z-a"))
      (spit (str (fs/path (:root env) "runs" "BOXP-1" "20261129T000000Z-a" "last-message.md")) "TASK_BOARD_RESULT: done")
      (mark-run! "BOXP-1" "20261129T000000Z-a" :transition-pending {:result "done"})
      ;; the Owner cleans the duplicate straight to Done before the next poll
      (write-ticket! env "BOXP-1" "done" "boxp" R1)
      (write-board! env {"Done" [(card-line "BOXP-1" "done" "boxp" R1)]})
      (candidate-cards)
      (is (back-to-in-progress-dispatches? env)))))

(deftest a-missing-card-does-not-release-the-hold
  (with-env
    (fn [env]
      (write-ticket! env "BOXP-1" "in-progress" "claude-opus" R1)
      (write-run! env "BOXP-1" "20261129T000000Z-a" :transition-pending "TASK_BOARD_RESULT: done")
      (write-board! env {"In Progress" [(card-line "BOXP-1" "in-progress" "claude-opus" R1)]})
      (candidate-cards)
      (write-board! env {})
      (candidate-cards)
      (is (not (back-to-in-progress-dispatches? env)) "a card that only vanished (sync in flight) stays held"))))
;; ---------------------------------------------------------------------------
;; Bounded enumeration (depth 4, every order) over the real functions. The
;; Obsidian merge itself is outside: it is an input that adds a card line.

(def events [:merge-old-lane :merge-copy :helper-ready-r2 :tick :restart :owner-done
             :owner-clean-to-done :owner-back-in-progress])

(defn apply-event! [env ev]
  (let [lines (vec (read-lines (board-path)))]
    (case ev
      ;; a line-based merge keeps the pre-move Ready line of the same rev
      :merge-old-lane (write-lines! (board-path) (insert-after-heading lines "Ready" (card-line "BOXP-1" "ready" "claude-opus" R1)))
      :merge-copy (when-let [c (first (cards-of env "BOXP-1"))]
                    (write-lines! (board-path) (insert-after-heading lines (:lane c) (:line c))))
      ;; Hermes re-requests: card Ready R2 arrives, its ticket write also arrives
      :helper-ready-r2 (do (write-lines! (board-path) (insert-after-heading lines "Ready" (card-line "BOXP-1" "ready" "codex" R2)))
                           (write-ticket! env "BOXP-1" "ready" "codex" R2))
      :tick (do (advance! 61) (converge-duplicate-cards!) (converge-duplicate-cards!))
      :restart (do (reset! duplicate-observations {}) (reset! held-result-notices {}) (reset! held-result-index-seeded? false))
      :owner-done (when (= 1 (count (cards-of env "BOXP-1")))
                    (move-card! "BOXP-1" "done" "boxp" R3)
                    (update-frontmatter! "BOXP-1" {:status "done" :assignee "boxp" :board_rev R3}))
      ;; the Owner replaces a duplicate set by hand with one Done card
      :owner-clean-to-done (do (write-board! env {"Done" [(card-line "BOXP-1" "done" "boxp" R3)]})
                               (write-ticket! env "BOXP-1" "done" "boxp" R3))
      ;; the Owner later asks again by moving the single card to In Progress
      :owner-back-in-progress (when (= 1 (count (cards-of env "BOXP-1")))
                                (write-board! env {"In Progress" [(card-line "BOXP-1" "in-progress" "claude-opus" R3)]})
                                (write-ticket! env "BOXP-1" "in-progress" "claude-opus" R3)))))

(deftest enumerated-orders-keep-the-invariants
  (let [seqs (reduce (fn [acc _] (for [s acc e events] (conj s e))) [[]] (range 4))
        failures (atom [])]
    (doseq [s seqs]
      (with-env
        (fn [env]
          ;; the run returned done, the Board transition was lost: ticket In Progress R1
          (write-ticket! env "BOXP-1" "in-progress" "claude-opus" R1)
          (write-run! env "BOXP-1" "20261129T000000Z-a" :transition-pending "TASK_BOARD_RESULT: done")
          (write-board! env {"In Progress" [(card-line "BOXP-1" "in-progress" "claude-opus" R1)]})
          (let [left? (atom false)]
          (doseq [ev s]
            (apply-event! env ev)
            (let [cs (cards-of env "BOXP-1")
                  fmv (ticket-frontmatter "BOXP-1")
                  dispatched? (some #(= "BOXP-1" (:ticket-id %)) (candidate-cards))
                  latest-lane (when (= 1 (count cs)) (:lane (first cs)))
                  _ (when (and (seq cs) (not-any? #(= "In Progress" (:lane %)) cs)) (reset! left? true))]
              (when (empty? cs) (swap! failures conj [s ev :no-card]))
              ;; a card with a rev newer than the ticket is never removed
              (when (and (some #{ev} [:helper-ready-r2]) (not-any? #(= R2 (card-rev %)) cs))
                (swap! failures conj [s ev :newer-card-lost]))
              ;; never re-dispatched from In Progress without a new request
              (when (and dispatched? (= "In Progress" latest-lane) (not @left?))
                (swap! failures conj [s ev :redispatched]))
              ;; after the card left In Progress, a return to In Progress is a new request
              (when (and @left? (= "In Progress" latest-lane) (= R3 (:board_rev fmv)) (not dispatched?))
                (swap! failures conj [s ev :new-request-not-dispatched]))
              ;; dispatched only as the Owner's new request (Ready R2, ticket R2)
              (when (and dispatched? (not (or (and (= "Ready" latest-lane) (= R2 (:board_rev fmv)))
                                              (and @left? (= "In Progress" latest-lane) (= R3 (:board_rev fmv))))))
                (swap! failures conj [s ev :unexpected-dispatch]))))))))
    (is (= [] (take 5 @failures)) (str (count seqs) " sequences"))))

;; BOXP-847 round 5 (spec D3 改訂): the hold follows the result the runner
;; applied, not the raw marker. A TODO gate that turned done / blocked into
;; continue (summary :todo :gate "held", :result "continue") is not final.

(defn write-summary! [env id run-id summary message]
  (let [dir (fs/path (:root env) "runs" id run-id)]
    (fs/create-dirs dir)
    (spit (str (fs/path dir "summary.edn")) (pr-str (merge {:ticket id :run-id run-id} summary)))
    (when message (spit (str (fs/path dir "last-message.md")) message))))

(deftest a-todo-gate-continue-is-not-held
  (with-env
    (fn [env]
      (testing "gate held + continue, raw done, transition-pending -> not held"
        (write-summary! env "BOXP-1" "20261129T000000Z-a"
                        {:status :transition-pending :result "continue" :todo {:gate "held"}} "TASK_BOARD_RESULT: done")
        (is (nil? (held-result-run "BOXP-1"))))
      (testing "gate held, raw blocked, interrupted -> not held"
        (write-summary! env "BOXP-2" "20261129T000000Z-b"
                        {:status :interrupted :todo {:gate "held"}} "TASK_BOARD_RESULT: blocked")
        (is (nil? (held-result-run "BOXP-2"))))
      (testing "recorded result continue, raw done -> not held"
        (write-summary! env "BOXP-3" "20261129T000000Z-c"
                        {:status :transition-pending :result "continue"} "TASK_BOARD_RESULT: done")
        (is (nil? (held-result-run "BOXP-3"))))
      (testing "gate clear, recorded done -> held"
        (write-summary! env "BOXP-4" "20261129T000000Z-d"
                        {:status :transition-pending :result "done" :todo {:gate "clear"}} "TASK_BOARD_RESULT: done")
        (is (some? (held-result-run "BOXP-4")))))))

(deftest a-todo-gate-held-run-hitting-a-duplicate-continues
  (with-env
    (fn [env]
      (write-ticket! env "BOXP-1" "in-progress" "claude-opus" R1)
      (write-summary! env "BOXP-1" "20261129T000000Z-a" {:status :running} "TASK_BOARD_RESULT: done")
      ;; the TODO gate converts done -> continue and records it before the lane move
      (mark-run! "BOXP-1" "20261129T000000Z-a" :running {:result "done" :todo {:gate "held"}})
      ;; the move hits a duplicate: the conflict branch records the raw marker
      (mark-run! "BOXP-1" "20261129T000000Z-a" :transition-pending {:result "done" :target-status "ready"})
      (is (= "continue" (:result (read-edn-file (fs/path (:root env) "runs" "BOXP-1" "20261129T000000Z-a" "summary.edn") {}))))
      (is (not (contains? (read-held-result-index) "BOXP-1")) "not indexed as a hold")
      (write-board! env {"In Progress" [(card-line "BOXP-1" "in-progress" "claude-opus" R1)]})
      (is (some #(= "BOXP-1" (:ticket-id %)) (candidate-cards)) "continues from In Progress once the card is single"))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
