#!/usr/bin/env bb
;; BOXP-814: a manual change of the ticket frontmatter assignee (same rev) is
;; copied to the card's display-only assignee:: only on the transition the spec
;; allows. Expected values come from
;; Projects/task-board-assignment-integrity/spec.md (Obsidian vault), not from
;; the implementation. All data is synthetic.
(require '[clojure.test :refer [deftest is testing run-tests]] '[clojure.string :as str] '[babashka.fs :as fs])
(System/setProperty "babashka.file" "/tmp/load-runner.bb")
(load-file "docker/codex-workspace/task-board/task_board_runner.bb")

;; ---------------------------------------------------------------------------
;; Decision table (spec: 「票の担当の手動変更をカードへ写す」の表)

(defn obs [revs t c] {:revs revs :ticket t :card c})

(deftest decision-table
  (let [r1 ["r1" "r1"] r2 ["r2" "r2"] legacy [nil nil]]
    (testing "no previous observation: never write"
      (is (= :record (assignee-projection-decision nil (obs r1 "claude-opus" "boxp"))))
      (is (= :record (assignee-projection-decision nil (obs r1 "boxp" "boxp")))))
    (testing "previously equal, same revs, card unchanged, ticket changed to a non-blank value: project"
      (is (= :project (assignee-projection-decision (obs r1 "boxp" "boxp") (obs r1 "claude-opus" "boxp"))))
      (is (= :project (assignee-projection-decision (obs legacy "boxp" "boxp") (obs legacy "codex" "boxp")))))
    (testing "revision pair changed: new baseline, no write"
      (is (= :record (assignee-projection-decision (obs r1 "boxp" "boxp") (obs r2 "codex" "boxp")))))
    (testing "previously different (existing mismatch is protected)"
      (is (= :record (assignee-projection-decision (obs legacy "boxp" "fable") (obs legacy "boxp" "fable"))))
      (is (= :record (assignee-projection-decision (obs r1 "claude-opus" "boxp") (obs r1 "codex" "boxp")))))
    (testing "only the card changed"
      (is (= :record (assignee-projection-decision (obs r1 "boxp" "boxp") (obs r1 "boxp" "fable")))))
    (testing "both sides changed"
      (is (= :record (assignee-projection-decision (obs r1 "boxp" "boxp") (obs r1 "codex" "fable")))))
    (testing "ticket assignee became blank"
      (is (= :record (assignee-projection-decision (obs r1 "boxp" "boxp") (obs r1 nil "boxp")))))
    (testing "nothing changed"
      (is (= :record (assignee-projection-decision (obs r1 "boxp" "boxp") (obs r1 "boxp" "boxp")))))))

;; ---------------------------------------------------------------------------
;; End to end through sync-ticket-statuses! on a temporary vault.

(defn card-line [id lane-status assignee rev]
  (str "- [ ] [[Tickets/" id "|" id ": t]] #ticket status::" lane-status " priority::medium"
       (when assignee (str " assignee::" assignee)) (when rev (str " rev::" rev))))

(defn board-text [lines]
  (str "# Task Board\n\n## Backlog\n\n## Ready\n\n" (str/join "\n" lines) "\n\n## In Progress\n\n## Blocked\n\n## Done\n"))

(defn ticket-text [id status assignee rev]
  (str "---\nid: " id "\nstatus: " status "\nassignee: " (or assignee "") "\n"
       (when rev (str "board_rev: " rev "\n")) "---\n\n# " id ": t\n\n## Notes\n"))

(defn with-env [f]
  (let [dir (fs/create-temp-dir)
        vault-dir (fs/path dir "vault")
        root-dir (fs/path dir "root")]
    (fs/create-dirs (fs/path vault-dir "Tickets"))
    (fs/create-dirs (fs/path vault-dir "Boards"))
    (try
      (with-redefs [root (fn [] (str root-dir)) vault (fn [] (str vault-dir)) log! (fn [& _] nil)]
        (f {:vault vault-dir :root root-dir}))
      (finally (fs/delete-tree dir)))))

(defn write-board! [env lines] (spit (str (fs/path (:vault env) "Boards" "Task Board.md")) (board-text lines)))
(defn write-ticket! [env id status assignee rev] (spit (str (fs/path (:vault env) "Tickets" (str id ".md"))) (ticket-text id status assignee rev)))
(defn board [env] (slurp (str (fs/path (:vault env) "Boards" "Task Board.md"))))
(defn ticket [env id] (slurp (str (fs/path (:vault env) "Tickets" (str id ".md")))))
(defn card-of [env id] (first (filter #(str/includes? % (str "[[Tickets/" id "|")) (str/split-lines (board env)))))
(defn restart! [] (reset! revision-mismatches {}))

(deftest manual-ticket-change-reaches-card
  (with-env
    (fn [env]
      (write-ticket! env "BOXP-1" "ready" "boxp" "r1")
      (write-board! env [(card-line "BOXP-1" "ready" "boxp" "r1")])
      (sync-ticket-statuses!)
      (is (str/includes? (card-of env "BOXP-1") "assignee::boxp"))
      ;; Example 1: Owner edits the ticket frontmatter by hand; rev stays r1.
      (write-ticket! env "BOXP-1" "ready" "claude-opus" "r1")
      (let [ticket-before (ticket env "BOXP-1")]
        (sync-ticket-statuses!)
        (is (= (card-line "BOXP-1" "ready" "claude-opus" "r1") (card-of env "BOXP-1"))
            "only assignee:: changes; lane, rev and other attributes stay")
        (is (str/includes? (ticket env "BOXP-1") "assignee: claude-opus"))
        (is (str/includes? (ticket env "BOXP-1") "board_rev: r1"))
        (is (= ticket-before (ticket env "BOXP-1")) "the ticket is not rewritten"))
      (testing "survives a runner restart: the observation is persisted"
        (restart!)
        (write-ticket! env "BOXP-1" "ready" "codex" "r1")
        (sync-ticket-statuses!)
        (is (str/includes? (card-of env "BOXP-1") "assignee::codex"))))))

(deftest locked-ticket-is-not-projected
  ;; BOXP-826 (spec: run 中は票→カードの投影をしない): while the ticket has a run
  ;; lock, the card keeps the assignee written with its revision.
  (with-env
    (fn [env]
      (write-ticket! env "BOXP-9" "in-progress" "claude-fable" "r1")
      (write-board! env [(card-line "BOXP-9" "in-progress" "claude-fable" "r1")])
      (sync-ticket-statuses!)
      (let [lock (fs/path (:root env) "locks" "BOXP-9.edn")]
        (fs/create-dirs (fs/parent lock))
        (spit (str lock) "{:ticket \"BOXP-9\" :run-id \"r\"}")
        (write-ticket! env "BOXP-9" "in-progress" "claude-opus" "r1")
        (sync-ticket-statuses!)
        (is (str/includes? (card-of env "BOXP-9") "assignee::claude-fable") "card kept while the run holds the lock")))))

(deftest existing-mismatch-is-not-overwritten
  (with-env
    (fn [env]
      ;; Example 2 (BOXP-799 shape) and example 3 (legacy rev-less intent card).
      (write-ticket! env "BOXP-2" "ready" "claude-opus" "r1")
      (write-ticket! env "BOXP-3" "ready" "boxp" nil)
      (write-board! env [(card-line "BOXP-2" "ready" "boxp" "r1") (card-line "BOXP-3" "ready" "fable" nil)])
      (let [before (board env)]
        (sync-ticket-statuses!)
        (sync-ticket-statuses!)
        (is (= before (board env)))))))

(deftest card-only-change-is-kept
  (with-env
    (fn [env]
      ;; Example 4.
      (write-ticket! env "BOXP-4" "ready" "boxp" "r1")
      (write-board! env [(card-line "BOXP-4" "ready" "boxp" "r1")])
      (sync-ticket-statuses!)
      (write-board! env [(card-line "BOXP-4" "ready" "fable" "r1")])
      (sync-ticket-statuses!)
      (sync-ticket-statuses!)
      (is (str/includes? (card-of env "BOXP-4") "assignee::fable"))
      (is (str/includes? (ticket env "BOXP-4") "assignee: boxp")))))

(deftest new-revision-is-a-new-baseline
  (with-env
    (fn [env]
      ;; Example 5: the helper wrote r2 on both sides; then a manual ticket change projects again.
      (write-ticket! env "BOXP-5" "ready" "boxp" "r1")
      (write-board! env [(card-line "BOXP-5" "ready" "boxp" "r1")])
      (sync-ticket-statuses!)
      (write-ticket! env "BOXP-5" "ready" "codex" "r2")
      (write-board! env [(card-line "BOXP-5" "ready" "codex" "r2")])
      (sync-ticket-statuses!)
      (write-ticket! env "BOXP-5" "ready" "claude-opus" "r2")
      (sync-ticket-statuses!)
      (is (= (card-line "BOXP-5" "ready" "claude-opus" "r2") (card-of env "BOXP-5"))))))

(deftest both-sides-changed-is-a-conflict
  (with-env
    (fn [env]
      ;; Example 6.
      (write-ticket! env "BOXP-6" "ready" "boxp" "r1")
      (write-board! env [(card-line "BOXP-6" "ready" "boxp" "r1")])
      (sync-ticket-statuses!)
      (write-ticket! env "BOXP-6" "ready" "codex" "r1")
      (write-board! env [(card-line "BOXP-6" "ready" "fable" "r1")])
      (sync-ticket-statuses!)
      (sync-ticket-statuses!)
      (is (str/includes? (card-of env "BOXP-6") "assignee::fable")))))

(deftest held-revision-mismatch-is-not-touched
  (with-env
    (fn [env]
      (write-ticket! env "BOXP-7" "ready" "boxp" "r1")
      (write-board! env [(card-line "BOXP-7" "ready" "boxp" "r1")])
      (sync-ticket-statuses!)
      ;; the ticket side of a helper update (r2) arrived before the card side
      (write-ticket! env "BOXP-7" "ready" "codex" "r2")
      (sync-ticket-statuses!)
      (is (= (card-line "BOXP-7" "ready" "boxp" "r1") (card-of env "BOXP-7"))
          "sync-revision! holds; the assignee projection does not write"))))

(deftest only-selected-ticket-is-observed
  (with-env
    (fn [env]
      (write-ticket! env "BOXP-8" "ready" "boxp" "r1")
      (write-ticket! env "BOXP-9" "ready" "boxp" "r1")
      (write-board! env [(card-line "BOXP-8" "ready" "boxp" "r1") (card-line "BOXP-9" "ready" "boxp" "r1")])
      (sync-ticket-statuses!)
      (write-ticket! env "BOXP-8" "ready" "codex" "r1")
      (write-ticket! env "BOXP-9" "ready" "codex" "r1")
      (reset! only-ticket "BOXP-9")
      (try (sync-ticket-statuses!) (finally (reset! only-ticket nil)))
      (is (str/includes? (card-of env "BOXP-8") "assignee::boxp"))
      (is (str/includes? (card-of env "BOXP-9") "assignee::codex")))))

(deftest compare-and-set-skips-when-the-card-moved
  (with-env
    (fn [env]
      (write-ticket! env "BOXP-10" "ready" "boxp" "r1")
      (write-board! env [(card-line "BOXP-10" "ready" "boxp" "r1")])
      (sync-ticket-statuses!)
      (write-ticket! env "BOXP-10" "ready" "codex" "r1")
      ;; The card line changes between the observation and the board write.
      (let [observed (atom nil)]
        (with-redefs [project-ticket-assignee!
                      (let [orig project-ticket-assignee!]
                        (fn [& args]
                          (write-board! env [(card-line "BOXP-10" "ready" "fable" "r1")])
                          (reset! observed true)
                          (apply orig args)))]
          (sync-ticket-statuses!))
        (is @observed)
        (is (str/includes? (card-of env "BOXP-10") "assignee::fable"))))))

(deftest run-started-after-the-observation-is-not-projected
  ;; BOXP-826 (codex review of arch#15920): the lock check at the observation
  ;; is not enough; a run that takes the lock between the observation and the
  ;; board write keeps the card assignee written with its revision.
  (with-env
    (fn [env]
      (write-ticket! env "BOXP-11" "ready" "claude-fable" "r1")
      (write-board! env [(card-line "BOXP-11" "ready" "claude-fable" "r1")])
      (sync-ticket-statuses!)
      (write-ticket! env "BOXP-11" "ready" "claude-opus" "r1")
      (let [observed (atom nil)]
        (with-redefs [project-ticket-assignee!
                      (let [orig project-ticket-assignee!]
                        (fn [& args]
                          (let [lock (fs/path (:root env) "locks" "BOXP-11.edn")]
                            (fs/create-dirs (fs/parent lock))
                            (spit (str lock) "{:ticket \"BOXP-11\" :run-id \"r\"}"))
                          (reset! observed true)
                          (apply orig args)))]
          (sync-ticket-statuses!))
        (is @observed "the projection was reserved before the run took the lock")
        (is (str/includes? (card-of env "BOXP-11") "assignee::claude-fable"))))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
