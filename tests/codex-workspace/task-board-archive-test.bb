#!/usr/bin/env bb
;; BOXP-976: old done cards move out of the board into `Boards/Task Board Archive/`.
;; Expected values come from the spec Projects/task-board-archive/spec.md
;; (Obsidian vault): the example table of section 3, the order and invariants
;; I1-I3 of section 4 and the dependency rule of section 5. All data is synthetic.
(require '[clojure.test :refer [deftest is testing run-tests]] '[clojure.string :as str] '[babashka.fs :as fs]
         '[babashka.process :as p])
(System/setProperty "babashka.file" "/tmp/load-runner.bb")
(load-file "docker/codex-workspace/task-board/task_board_runner.bb")
(load-file "docker/codex-workspace/task-board/board_archive.bb")

(def R1 "mwaaaaaa-0001")
(def R2 "mwbbbbbb-0002")

(defn card [id status done & {:keys [rev checked]}]
  (str "- [" (if (if (some? checked) checked (= "done" status)) "x" " ") "] [[Tickets/" id "|" id ": t]] #ticket status::" status
       " priority::medium assignee::boxp" (when rev (str " rev::" rev)) (when done (str " done::" done))))

(defn board [& {:keys [ready done archive]}]
  (vec (concat ["---" "" "kanban-plugin: board" "" "---" "" "## Task Board" "" "- [ ] ルール" "" ""
                "## Ready" ""] ready ["" "" "## Done" ""] done ["" "" "***" "" "## Archive" ""] archive
               ["%% kanban:settings" "```" "{\"kanban-plugin\":\"board\"}" "```" "%%"])))

(defn fms [m] (fn [id] (get m id)))

(defn moved-ids [p] (set (map :id (:move p))))
(defn reasons [p] (into {} (map (juxt #(or (:id %) (:line %)) :reason) (:skipped p))))

;; ---------------------------------------------------------------------------
;; Section 3 example table (today 2026-12-03, retain 14 -> cutoff 2026-11-19)

(deftest example-table
  (let [lines (board :done [(card "BOXP-4" "done" "2026-10-01" :rev R1)]
                     :ready [(card "BOXP-7" "ready" nil)]
                     :archive [(card "BOXP-1" "done" "2026-11-03")
                               (card "BOXP-2" "done" "2026-11-19")
                               (card "BOXP-3" "done" "2026-11-20")
                               (card "BOXP-5" "blocked" nil)
                               "- [ ] [BOXP-58: old](Tickets/BOXP-58) #ticket status::backlog"
                               (card "BOXP-7" "done" "2026-11-01")
                               (card "BOXP-8" "done" nil)])
        fm {"BOXP-1" {:status "done"} "BOXP-2" {:status "done"} "BOXP-3" {:status "done"}
            "BOXP-4" {:status "done" :board_rev R1} "BOXP-5" {:status "blocked"} "BOXP-7" {:status "ready"}
            "BOXP-8" {:status "done"}}
        p (board-archive/plan lines {:today "2026-12-03" :retain 14} (fms fm))]
    (is (= "2026-11-19" (:cutoff p)))
    (is (= #{"BOXP-1" "BOXP-2" "BOXP-4"} (moved-ids p)) "11-03 and the boundary day 11-19 move; Done 10-01 moves")
    (is (= {"2026-11" 2 "2026-10" 1} (frequencies (map :month (:move p)))))
    (let [r (reasons p)]
      (is (= :retained (r "BOXP-3")))
      (is (= :not-done (r "BOXP-5")) "a blocked card in Archive stays and is reported")
      (is (= :not-done (r "- [ ] [BOXP-58: old](Tickets/BOXP-58) #ticket status::backlog")) "old link format stays")
      (is (= :reopened (r "BOXP-7")) "a ticket also on Ready is held entirely")
      (is (= :done-date-unknown (r "BOXP-8"))))
    (testing "the Ready card is never looked at"
      (is (not-any? #(= "Ready" (:section %)) (concat (:move p) (:skipped p)))))))

(deftest ticket-and-revision-guards
  (let [lines (board :archive [(card "BOXP-1" "done" "2026-11-01" :rev R1)
                               (card "BOXP-2" "done" "2026-11-01")
                               (card "BOXP-3" "done" "2026-11-01" :rev R1)
                               (card "BOXP-4" "done" "2026-11-01" :rev R1)])
        p (board-archive/plan lines {:today "2026-12-03"}
                              (fms {"BOXP-1" {:status "done" :board_rev R2} ;; A6 every card has rev, none matches
                                    "BOXP-3" {:status "in-progress"}       ;; A4 ticket not done
                                    "BOXP-4" {:status "done" :board_rev R1}}))]
    (is (= #{"BOXP-4"} (moved-ids p)))
    (is (= {"BOXP-1" :rev-mismatch "BOXP-2" :ticket-missing "BOXP-3" :ticket-not-done} (reasons p)))))

(deftest done-and-archive-copies-of-one-ticket-move-together
  (let [lines (board :done [(card "BOXP-1" "done" "2026-11-02" :rev R2)]
                     :archive [(card "BOXP-1" "done" "2026-10-02" :rev R1)])
        p (board-archive/plan lines {:today "2026-12-03"} (fms {"BOXP-1" {:status "done" :board_rev R2}}))]
    (is (= 2 (count (:move p))) "A5 holds (no other lane) and one card carries the ticket's rev")))

(deftest retain-days-setting
  (is (= 14 (board-archive/retain-days nil)))
  (is (= 14 (board-archive/retain-days "x")))
  (is (= 14 (board-archive/retain-days "0")))
  (is (= 7 (board-archive/retain-days " 7 "))))

(deftest archive-merge-never-duplicates
  (let [{l1 :lines a1 :added} (board-archive/merge-archive nil "2026-11" ["a" "b"])
        {l2 :lines a2 :added} (board-archive/merge-archive l1 "2026-11" ["b" "c"])]
    (is (= ["a" "b"] a1))
    (is (= ["c"] a2))
    (is (= 1 (count (filter #{"b"} l2))) "I2")
    (is (= l2 (:lines (board-archive/merge-archive l2 "2026-11" ["a" "b" "c"]))) "re-run adds nothing")))

;; ---------------------------------------------------------------------------
;; Section 4: the runner pass on a temp vault

(defn temp-vault [lines fm]
  (let [v (fs/create-temp-dir {:prefix "board-archive-vault"})
        r (fs/create-temp-dir {:prefix "board-archive-root"})]
    (fs/create-dirs (fs/path v "Boards"))
    (fs/create-dirs (fs/path v "Tickets"))
    (spit (str (fs/path v "Boards" "Task Board.md")) (str (str/join "\n" lines) "\n"))
    (doseq [[id m] fm]
      (spit (str (fs/path v "Tickets" (str id ".md")))
            (str "---\nid: " id "\nstatus: " (:status m) "\nboard_rev: " (or (:board_rev m) "") "\nassignee: boxp\n---\n\n# " id ": t\n\n## Notes\n\nbody\n")))
    {:vault (str v) :root (str r)}))

(defmacro in-vault [tv & body]
  `(with-redefs [~'vault (constantly (:vault ~tv)) ~'root (constantly (:root ~tv))] ~@body))

(defn board-text [v] (slurp (str (fs/path v "Boards" "Task Board.md"))))
(defn month-text [v m] (let [f (fs/path v "Boards" "Task Board Archive" (str m ".md"))] (when (fs/exists? f) (slurp (str f)))))

(def sample-lines
  (board :ready [(card "BOXP-9" "ready" nil)]
         :archive [(card "BOXP-1" "done" "2026-11-03" :rev R1) (card "BOXP-3" "done" "2026-11-30")
                   (card "BOXP-5" "blocked" nil)]))
(def sample-fm {"BOXP-1" {:status "done" :board_rev R1} "BOXP-3" {:status "done"} "BOXP-5" {:status "blocked"}
                "BOXP-9" {:status "ready"}})

(deftest runner-pass-moves-and-keeps-tickets
  (let [tv (temp-vault sample-lines sample-fm)
        ticket-before (slurp (str (fs/path (:vault tv) "Tickets" "BOXP-1.md")))
        r (in-vault tv (archive-board! "2026-12-03"))
        b (board-text (:vault tv))]
    (is (= 1 (:moved r)))
    (is (:written r))
    (is (not (str/includes? b "BOXP-1|")) "moved off the board")
    (is (str/includes? b "BOXP-3|") "retained")
    (is (str/includes? b "BOXP-5|") "non-done stays")
    (is (str/includes? b "BOXP-9|"))
    (is (str/includes? b "[[Boards/Task Board Archive/README|") "pointer added")
    (is (str/includes? (month-text (:vault tv) "2026-11") (card "BOXP-1" "done" "2026-11-03" :rev R1)) "the line is copied verbatim")
    (is (fs/exists? (fs/path (:vault tv) "Boards" "Task Board Archive" "README.md")))
    (is (= ticket-before (slurp (str (fs/path (:vault tv) "Tickets" "BOXP-1.md")))) "I3: ticket untouched")
    (testing "a second pass changes nothing"
      (let [b1 (board-text (:vault tv)) m1 (month-text (:vault tv) "2026-11")
            r2 (in-vault tv (archive-board! "2026-12-03"))]
        (is (= 0 (:moved r2)))
        (is (= b1 (board-text (:vault tv))))
        (is (= m1 (month-text (:vault tv) "2026-11")))
        (is (= 1 (count (re-seq #"Task Board Archive/README\|" (board-text (:vault tv))))) "pointer is not added twice")))))

(deftest crash-after-archive-write-is-safe-to-rerun
  (let [tv (temp-vault sample-lines sample-fm)
        real write-lines!]
    (testing "the board write fails after the archive write"
      (is (thrown? Exception
                   (in-vault tv (with-redefs [write-lines! (fn [path lines]
                                                             (if (str/ends-with? (str path) "Task Board.md")
                                                               (throw (ex-info "halt" {}))
                                                               (real path lines)))]
                                  (archive-board! "2026-12-03")))))
      (is (str/includes? (board-text (:vault tv)) "BOXP-1|") "I1: still on the board")
      (is (str/includes? (month-text (:vault tv) "2026-11") "BOXP-1|") "and in the archive"))
    (testing "re-run finishes without duplicating"
      (in-vault tv (archive-board! "2026-12-03"))
      (is (not (str/includes? (board-text (:vault tv)) "BOXP-1|")))
      (is (= 1 (count (re-seq #"BOXP-1\|" (month-text (:vault tv) "2026-11"))))))))

(deftest board-changed-during-pass-aborts-without-board-write
  (let [tv (temp-vault sample-lines sample-fm)
        real write-lines!
        other (str (board-text (:vault tv)) "- [ ] [[Tickets/BOXP-10|BOXP-10: x]] #ticket status::backlog\n")
        r (in-vault tv (with-redefs [write-lines! (fn [path lines]
                                                    (real path lines)
                                                    (when (str/includes? (str path) "Task Board Archive")
                                                      (spit (str (fs/path (:vault tv) "Boards" "Task Board.md")) other)))]
                         (archive-board! "2026-12-03")))]
    (is (= "board-changed" (:aborted r)))
    (is (= other (board-text (:vault tv))) "the other writer's board is kept as is")
    (let [r2 (in-vault tv (archive-board! "2026-12-03"))]
      (is (= 1 (:moved r2)) "next loop completes")
      (is (str/includes? (board-text (:vault tv)) "BOXP-10|")))))

(deftest switch-off
  (let [tv (temp-vault sample-lines sample-fm) before (board-text (:vault tv))]
    (with-redefs [env (fn [k d] (if (= k "CODEX_TASK_BOARD_ARCHIVE") "off" d))]
      (in-vault tv (reset! board-archive-last-day nil) (maybe-archive-board!)))
    (is (= before (board-text (:vault tv))))))

;; ---------------------------------------------------------------------------
;; Section 5: dependency wait sees an archived done ticket as Done

(deftest archived-dependency-counts-as-done
  (let [tv (temp-vault sample-lines (assoc sample-fm "BOXP-6" {:status "done" :board_rev R2}))]
    (in-vault tv
      (is (= :waiting (wait-dependency-state "BOXP-1")) "before: still on Archive (not a runner lane)")
      (archive-board! "2026-12-03")
      (is (= :done (wait-dependency-state "BOXP-1")) "after: no card, ticket done, archived with the same rev")
      (is (= :waiting (wait-dependency-state "BOXP-3")) "a card still on the board is judged as before")
      (testing "no card and no archived line (sync in flight) still waits"
        (is (= :waiting (wait-dependency-state "BOXP-6"))))
      (testing "an archived line with another revision does not count"
        (spit (str (fs/path (:vault tv) "Boards" "Task Board Archive" "2026-11.md"))
              (str (card "BOXP-6" "done" "2026-11-01" :rev R1) "\n") :append true)
        (is (= :waiting (wait-dependency-state "BOXP-6")))))))

;; ---------------------------------------------------------------------------
;; Section 6: reopening an archived ticket with the helper recreates its card

(deftest helper-reopens-an-archived-ticket
  (let [tv (temp-vault sample-lines sample-fm)]
    (in-vault tv (archive-board! "2026-12-03"))
    (let [res (p/sh {:extra-env {"TASK_BOARD_VAULT_WRITER_LOCK_DIR" ""}}
                    "bb" "docker/hermes-agent/skills/obsidian-task-board/bin/task-board.bb" "update" "BOXP-1"
                    "--vault" (:vault tv) "--lane" "Ready" "--assignee" "codex")]
      (is (zero? (:exit res)) (:err res))
      (let [b (board-text (:vault tv))
            ready (second (re-find #"(?s)## Ready\n(.*?)## Done" b))]
        (is (str/includes? ready "[[Tickets/BOXP-1|") "card recreated in Ready")
        (is (str/includes? (month-text (:vault tv) "2026-11") "BOXP-1|") "the archive keeps its history")))))


;; ---------------------------------------------------------------------------
;; Review follow-ups (PR #16065 codex review P2), expected values from the spec

(deftest only-boxp-ticket-links-are-a1
  (let [lines (board :archive [(card "FOO-1" "done" "2026-11-01")])
        p (board-archive/plan lines {:today "2026-12-03"} (fms {"FOO-1" {:status "done"}}))]
    (is (empty? (:move p)) "A1: only [[Tickets/BOXP-N| cards")))

(deftest done-date-comes-from-the-attributes-not-the-title
  (let [lines (board :archive ["- [x] [[Tickets/BOXP-1|BOXP-1: done::2026-01-01 の件]] #ticket status::done done::2026-11-30"])
        p (board-archive/plan lines {:today "2026-12-03"} (fms {"BOXP-1" {:status "done"}}))]
    (is (empty? (:move p)) "11-30 is within 14 days")
    (is (= {"BOXP-1" :retained} (reasons p)))))

(deftest archive-non-done-is-reported-even-with-a-copy-in-another-lane
  (let [lines (board :ready [(card "BOXP-5" "blocked" nil)] :archive [(card "BOXP-5" "blocked" nil)])
        p (board-archive/plan lines {:today "2026-12-03"} (fms {"BOXP-5" {:status "blocked"}}))]
    (is (= {"BOXP-5" :not-done} (reasons p)))))

(deftest retain-days-out-of-date-range-falls-back
  (is (= 14 (board-archive/retain-days "9223372036854775807")))
  (is (= "2026-11-19" (:cutoff (board-archive/plan (board) {:today "2026-12-03" :retain (board-archive/retain-days "9223372036854775807")} (fms {}))))))

(deftest pointer-is-checked-inside-the-task-board-section
  (let [lines (board :ready ["- [ ] [[Boards/Task Board Archive/README|Task Board Archive]]"])
        out (board-archive/ensure-pointer lines)
        tb (take-while #(not= "## Ready" %) (drop-while #(not= "## Task Board" %) out))]
    (is (some #{board-archive/pointer-line} tb))))

(deftest nothing-to-move-writes-nothing
  (let [tv (temp-vault (board :archive [(card "BOXP-3" "done" "2026-11-30")]) {"BOXP-3" {:status "done"}})
        before (board-text (:vault tv))
        r (in-vault tv (archive-board! "2026-12-03"))]
    (is (= 0 (:moved r)))
    (is (false? (:written r)))
    (is (= before (board-text (:vault tv))) "0 件なら何も書かない (no pointer line either)")
    (is (not (fs/exists? (fs/path (:vault tv) "Boards" "Task Board Archive"))))))

(deftest restart-on-the-same-day-does-not-run-again
  (let [tv (temp-vault sample-lines sample-fm) before (board-text (:vault tv))]
    (fs/create-dirs (fs/path (:root tv) "board-archive"))
    (spit (str (fs/path (:root tv) "board-archive" "last.edn")) (pr-str {:day "2026-12-03" :moved 7}))
    (with-redefs [today (constantly "2026-12-03")]
      (in-vault tv (reset! board-archive-last-day nil) (maybe-archive-board!)))
    (is (= before (board-text (:vault tv))))
    (is (= 7 (:moved (read-string (slurp (str (fs/path (:root tv) "board-archive" "last.edn")))))) "first report kept")))

(deftest archived-line-with-rev-needs-the-ticket-rev
  (let [tv (temp-vault sample-lines (assoc sample-fm "BOXP-6" {:status "done"}))]
    (fs/create-dirs (fs/path (:vault tv) "Boards" "Task Board Archive"))
    (spit (str (fs/path (:vault tv) "Boards" "Task Board Archive" "2026-11.md")) (str (card "BOXP-6" "done" "2026-11-01" :rev R1) "\n"))
    (in-vault tv (is (= :waiting (wait-dependency-state "BOXP-6")) "spec 5: rev matches the ticket, or the line has no rev"))))

(deftest a6-holds-what-the-archived-dependency-check-would-not-accept
  ;; spec A6: a card moves only when 5章 would still call it Done after the move.
  (let [lines (board :archive [(card "BOXP-1" "done" "2026-11-01" :rev R1)            ;; ticket board_rev blank
                               (card "BOXP-2" "done" "2026-11-01" :rev R1)            ;; mixed: rev R1 + rev-less
                               (card "BOXP-2" "done" "2026-10-01")
                               (card "BOXP-3" "done" "2026-11-01" :rev R1)])          ;; matches
        p (board-archive/plan lines {:today "2026-12-03"}
                              (fms {"BOXP-1" {:status "done"}
                                    "BOXP-2" {:status "done" :board_rev R2}
                                    "BOXP-3" {:status "done" :board_rev R1}}))]
    (is (= #{"BOXP-2" "BOXP-3"} (moved-ids p)))
    (is (= {"BOXP-1" :rev-mismatch} (reasons p)))))

(deftest zero-move-plan-reports-the-board-unchanged
  ;; spec: with nothing to move the runner writes nothing, so :after = :before.
  (let [lines (board :archive [(card "BOXP-3" "done" "2026-11-30")])
        p (board-archive/plan lines {:today "2026-12-03"} (fms {"BOXP-3" {:status "done"}}))
        s (board-archive/summary lines (board-archive/plan-board lines p) p)]
    (is (= 0 (:moved s)))
    (is (= (:before s) (:after s)))))

;; spec 5 (H1/H13): a card still anywhere on the board (e.g. inline Archive
;; after an aborted pass whose month file was already written) is not Done
;; through the archive copy.
(deftest archived-copy-does-not-count-while-the-card-is-on-the-board
  (let [tv (temp-vault (board :archive [(card "BOXP-6" "done" "2026-11-01" :rev R1)])
                       {"BOXP-6" {:status "done" :board_rev R1}})]
    (fs/create-dirs (fs/path (:vault tv) "Boards" "Task Board Archive"))
    (spit (str (fs/path (:vault tv) "Boards" "Task Board Archive" "2026-11.md")) (str (card "BOXP-6" "done" "2026-11-01" :rev R1) "\n"))
    (in-vault tv (is (= :waiting (wait-dependency-state "BOXP-6")) "inline Archive card + archive copy (aborted pass) still waits"))))

(deftest aborted-pass-leaves-the-dependency-waiting
  (let [tv (temp-vault sample-lines sample-fm)
        orig-write write-lines!
        n (atom 0)]
    (in-vault tv
      (with-redefs [write-lines! (fn [path lines]
                                   (orig-write path lines)
                                   ;; the sync rewrites the board right after the month file
                                   (when (and (= 1 (swap! n inc)) (not= (str path) (str (board-path))))
                                     (spit (str (board-path)) "- [ ] sync edit\n" :append true)))]
        (is (= "board-changed" (:aborted (archive-board! "2026-12-03")))))
      (is (= :waiting (wait-dependency-state "BOXP-1")) "card still on the board after the abort"))))

;; spec 5: `rev::` inside the link title is not the card's revision.
(deftest archived-rev-is-read-outside-the-link
  (let [tv (temp-vault (board) {"BOXP-6" {:status "done" :board_rev R1}})
        line (str "- [x] [[Tickets/BOXP-6|BOXP-6: rev::" R1 " t]] #ticket status::done priority::medium assignee::boxp rev::" R2 " done::2026-11-01")]
    (fs/create-dirs (fs/path (:vault tv) "Boards" "Task Board Archive"))
    (spit (str (fs/path (:vault tv) "Boards" "Task Board Archive" "2026-11.md")) (str line "\n"))
    (in-vault tv (is (= :waiting (wait-dependency-state "BOXP-6")) "real rev R2 differs from the ticket R1"))))

;; spec 5 / A6: a title holding a lone `]` and `rev::` still counts as inside
;; the link; the real attribute (old R2) is what is compared.
(def lone-bracket-line
  (str "- [x] [[Tickets/BOXP-7|BOXP-7: a ] rev::" R1 " t]] #ticket status::done priority::medium assignee::boxp rev::" R2 " done::2026-11-01"))

(deftest attr-skips-a-link-title-with-a-lone-bracket
  (is (= R2 (board-archive/attr lone-bracket-line "rev")))
  (is (= "2026-11-01" (board-archive/attr lone-bracket-line "done"))))

(deftest a6-holds-a-lone-bracket-title-with-the-current-rev
  (let [p (board-archive/plan (board :archive [lone-bracket-line]) {:today "2026-12-03"}
                              (fms {"BOXP-7" {:status "done" :board_rev R1}}))]
    (is (= :rev-mismatch (get (reasons p) "BOXP-7")))))

(deftest archived-lone-bracket-title-still-waits
  (let [tv (temp-vault (board) {"BOXP-7" {:status "done" :board_rev R1}})]
    (fs/create-dirs (fs/path (:vault tv) "Boards" "Task Board Archive"))
    (spit (str (fs/path (:vault tv) "Boards" "Task Board Archive" "2026-11.md")) (str lone-bracket-line "\n"))
    (in-vault tv (is (= :waiting (wait-dependency-state "BOXP-7")) "real rev R2 differs from the ticket R1"))))
(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
