#!/usr/bin/env bb
;; BOXP-826: the end-of-run assignee transition (who gets the ticket after a
;; run) and the Owner's explicit handoff target. Expected values come from
;; Projects/task-board-assignment-integrity/spec.md (Obsidian vault), section
;; 「run 終了時の担当引き継ぎ」, not from the implementation. All data is synthetic.
(require '[clojure.test :refer [deftest is testing run-tests]] '[clojure.string :as str] '[babashka.fs :as fs])
(System/setProperty "babashka.file" "/tmp/load-runner.bb")
(load-file "docker/codex-workspace/task-board/task_board_runner.bb")
(load-file "docker/codex-workspace/task-board/task_board_todos.bb")
(in-ns 'user)

;; ---------------------------------------------------------------------------
;; Decision table (spec: 「終了時の判定」の表). A = start, B = end, C = the
;; assignee written with the newer rev, H = TASK_BOARD_HANDOFF values.

(defn decide [m]
  (select-keys (assignment-transition (merge {:start "claude-fable" :end "claude-fable" :external? false
                                              :rev-assignee nil :handoffs [] :continue-ready? true :basis {}}
                                             m))
               [:kind :to :basis]))

(deftest row-1-external-revision
  (testing "1: external rev, B = C, B valid: superseded (nothing is written)"
    (is (= {:kind :superseded} (decide {:external? true :end "codex-sol" :rev-assignee "codex-sol"})))
    (is (= {:kind :superseded} (decide {:external? true :end "boxp" :rev-assignee "boxp"})))
    (testing "the card revision did not match: C is taken to be B"
      (is (= {:kind :superseded} (decide {:external? true :end "codex-sol" :rev-assignee nil}))))
    (testing "a HANDOFF line does not override the newer Owner update"
      (is (= {:kind :superseded} (decide {:external? true :end "claude-fable" :rev-assignee "claude-fable"
                                          :handoffs ["claude-opus"] :basis {"claude-opus" "CD-01"}})))))
  (testing "1': external rev, B = C, B invalid: blocked as invalid"
    (is (= {:kind :invalid :to "claude-opsu"} (decide {:external? true :end "claude-opsu" :rev-assignee "claude-opsu"}))))
  (testing "1'': external rev, B != C: unapproved, even with an approval for B"
    (is (= {:kind :unapproved :to "claude-opus"} (decide {:external? true :end "claude-opus" :rev-assignee "claude-fable"})))
    (is (= {:kind :unapproved :to "claude-opus"} (decide {:external? true :end "claude-opus" :rev-assignee "claude-fable"
                                                         :basis {"claude-opus" "CD-01"}})))))

(deftest row-1-unguarded-worker-helper
  ;; codex review of arch#15920: a worker helper without the own-ticket refusal
  ;; writes a new revision itself, so the revision does not show the Owner.
  (testing "1-u: external rev with an unguarded helper, B != A without a basis: unapproved"
    (is (= {:kind :unapproved :to "codex-sol"} (decide {:external? true :end "codex-sol" :rev-assignee "codex-sol" :unguarded? true})))
    (is (= {:kind :unapproved :to "codex-sol"} (decide {:external? true :end "codex-sol" :rev-assignee "codex-sol" :unguarded? true
                                                         :basis {"claude-opus" "CD-01"}}))))
  (testing "an Owner-named target or an unchanged assignee is still superseded"
    (is (= {:kind :superseded} (decide {:external? true :end "codex-sol" :rev-assignee "codex-sol" :unguarded? true
                                        :basis {"codex-sol" "CD-01"}})))
    (is (= {:kind :superseded} (decide {:external? true :end "claude-fable" :rev-assignee "claude-fable" :unguarded? true})))
    (is (= {:kind :superseded} (decide {:external? true :end "boxp" :rev-assignee "boxp" :unguarded? true})) "boxp starts nobody"))
  (testing "the invalid and B != C rows are unchanged"
    (is (= {:kind :invalid :to "claude-opsu"} (decide {:external? true :end "claude-opsu" :rev-assignee "claude-opsu" :unguarded? true})))))

(deftest worker-helper-guard
  (let [dir (str (fs/create-temp-dir))
        guarded (str dir "/g.bb") partial (str dir "/p.bb") none (str dir "/n.bb")]
    (spit guarded "(defn refuse-own-handoff! [])\n(refuse-own-handoff! a)\n(refuse-own-handoff! b)\n")
    (spit partial "(defn refuse-own-handoff! [])\n(refuse-own-handoff! a)\n")
    (spit none "(defn cmd-update [])\n")
    (with-redefs [worker-helper-paths (constantly [guarded])]
      (is (true? (worker-helpers-guarded?))))
    (testing "update only, request-codex not guarded"
      (with-redefs [worker-helper-paths (constantly [guarded partial])]
        (is (false? (worker-helpers-guarded?)))))
    (testing "no refusal, or a missing helper: unguarded (fail-closed)"
      (with-redefs [worker-helper-paths (constantly [none])]
        (is (false? (worker-helpers-guarded?))))
      (with-redefs [worker-helper-paths (constantly [(str dir "/missing.bb")])]
        (is (false? (worker-helpers-guarded?)))))
    (testing "the helpers this repository ships are guarded"
      (with-redefs [worker-helper-paths (constantly ["docker/hermes-agent/skills/obsidian-task-board/bin/task-board.bb"])]
        (is (true? (worker-helpers-guarded?)))))))

(deftest rows-2-4-revisionless-change
  (testing "2: B != A, B invalid"
    (is (= {:kind :invalid :to "claude-opsu"} (decide {:end "claude-opsu"})))
    (is (= {:kind :invalid :to "claude-opsu"} (decide {:end "claude-opsu" :basis {"claude-opsu" "CD-01"}}))))
  (testing "3: B != A, B runnable with an Owner basis: handoff, lane kept"
    (is (= {:kind :handoff :to "claude-opus" :basis "CD-02"} (decide {:end "claude-opus" :basis {"claude-opus" "CD-02"}})))
    (testing "whatever the run reported"
      (is (= {:kind :handoff :to "claude-opus" :basis "CD-02"}
             (decide {:end "claude-opus" :basis {"claude-opus" "CD-02"} :continue-ready? false})))))
  (testing "4: B != A without a basis (BOXP-822): unapproved, neither A nor B"
    (is (= {:kind :unapproved :to "claude-opus"} (decide {:end "claude-opus"})))
    (is (= {:kind :unapproved :to "claude-opus"} (decide {:end "claude-opus" :basis {"codex" "CD-01"}})))
    (testing "B = boxp is not runnable, so no basis can apply"
      (is (= {:kind :unapproved :to "boxp"} (decide {:end "boxp" :basis {"boxp" "CD-01"}}))))
    (testing "a HANDOFF line does not rescue an unapproved direct change"
      (is (= {:kind :unapproved :to "claude-opus"} (decide {:end "claude-opus" :handoffs ["claude-opus"]}))))))

(deftest rows-5-7-handoff-request
  (testing "6: B = A, single H with a basis and a Ready continuation"
    (is (= {:kind :handoff :to "claude-opus" :basis "CD-03"}
           (decide {:handoffs ["claude-opus"] :basis {"claude-opus" "CD-03"}})))
    (testing "a blank B counts as B = A"
      (is (= {:kind :handoff :to "claude-opus" :basis "CD-03"}
             (decide {:end "" :handoffs ["claude-opus"] :basis {"claude-opus" "CD-03"}})))
      (is (= {:kind :handoff :to "claude-opus" :basis "CD-03"}
             (decide {:end nil :handoffs ["claude-opus"] :basis {"claude-opus" "CD-03"}})))))
  (testing "5: refused"
    (is (= {:kind :handoff-refused :to "claude-opus"} (decide {:handoffs ["claude-opus"]})) "no basis")
    (is (= {:kind :handoff-refused :to "claude-opus"} (decide {:handoffs ["claude-opus"] :basis {"codex" "CD-01"}})) "basis for another name")
    (is (= {:kind :handoff-refused :to "claude-opsu"} (decide {:handoffs ["claude-opsu"] :basis {"claude-opsu" "CD-01"}})) "not runnable")
    (is (= {:kind :handoff-refused :to "boxp"} (decide {:handoffs ["boxp"] :basis {"boxp" "CD-01"}})) "boxp is not a worker")
    (is (= {:kind :handoff-refused :to "claude-opus"}
           (decide {:handoffs ["claude-opus"] :basis {"claude-opus" "CD-01"} :continue-ready? false})) "not a Ready continuation")
    (is (= :handoff-refused (:kind (decide {:handoffs ["claude-opus" "codex"] :basis {"claude-opus" "CD-01" "codex" "CD-02"}})))
        "two different targets"))
  (testing "7: normal"
    (is (= {:kind :normal} (decide {})))
    (is (= {:kind :normal} (decide {:continue-ready? false})))
    (is (= {:kind :normal} (decide {:end ""})) "blank B keeps the current behaviour")
    (is (= {:kind :normal} (decide {:handoffs ["claude-fable"]})) "H = A is the same as no H")
    (is (= {:kind :normal} (decide {:handoffs ["claude-fable" "claude-fable"]})))))

;; ---------------------------------------------------------------------------
;; TASK_BOARD_HANDOFF lines

(deftest handoff-marker-lines
  (is (= [] (handoff-markers nil)))
  (is (= [] (handoff-markers "TASK_BOARD_RESULT: continue")))
  (is (= ["claude-opus"] (handoff-markers "work\nTASK_BOARD_HANDOFF: claude-opus\nTASK_BOARD_RESULT: continue")))
  (is (= ["claude-opus"] (handoff-markers "TASK_BOARD_HANDOFF: claude-opus\nTASK_BOARD_HANDOFF:  claude-opus ")))
  (is (= ["claude-opus" "codex"] (handoff-markers "TASK_BOARD_HANDOFF: claude-opus\nTASK_BOARD_HANDOFF: codex")))
  (testing "a value that is not one name stays as written, so it is refused as not runnable"
    (is (= ["claude opus"] (handoff-markers "TASK_BOARD_HANDOFF: claude opus"))))
  (testing "only a line of its own"
    (is (= [] (handoff-markers "use `TASK_BOARD_HANDOFF: claude-opus` next time")))))

;; ---------------------------------------------------------------------------
;; The Owner's explicit handoff target in Conditions (spec: 「引き継ぎ先の明示」)

(def todos-ns (the-ns 'task-board-todos))
(defn todos [sym] @(ns-resolve todos-ns sym))

(def base-ticket "---\nid: BOXP-1\nstatus: in-progress\nassignee: claude-fable\n---\n\n# BOXP-1: t\n\n## Summary\n\ns\n\n## Plan\n\n## Notes\n")

(defn add-condition [text kind body source & {:as extra}]
  (binding [*err* (java.io.StringWriter.)]
    ((todos 'conditions-add) text (merge {:kind kind :text body :source source} extra))))

(deftest basis-from-conditions
  (let [approved (add-condition base-ticket "承認" "引き継ぎ先: claude-opus（残りは Opus で）" "hermes-agent" :reply-id "r1")]
    (testing "an Owner approval naming the target"
      (is (= {"claude-opus" "CD-01"} (handoff-basis approved))))
    (testing "full-width colon"
      (is (= {"codex-sol" "CD-01"}
             (handoff-basis (add-condition base-ticket "承認" "引き継ぎ先：codex-sol" "hermes-agent" :reply-id "r1")))))
    (testing "a constraint or an unconfirmed item is not an approval"
      (is (= {} (handoff-basis (add-condition base-ticket "制約" "引き継ぎ先: claude-opus" "hermes-agent"))))
      (is (= {} (handoff-basis (add-condition base-ticket "要確認" "引き継ぎ先: claude-opus" "claude-fable")))))
    (testing "a cancelled approval"
      (let [cancelled ((todos 'conditions-cancel) approved {:source "hermes-agent" :reason "撤回"} "CD-01")]
        (is (= {} (handoff-basis cancelled)))))
    (testing "an approval written by hand (no seal entry) is not used"
      (let [hand (str/replace approved #"(?m)^(  - 由来: hermes-agent reply_id=r1)$" "$1\n- CD-02【承認】引き継ぎ先: codex\n  - 由来: hermes-agent reply_id=r9")]
        (is (= {"claude-opus" "CD-01"} (handoff-basis hand)))))
    (testing "an approval rewritten by hand is not used"
      (is (= {} (handoff-basis (str/replace approved "引き継ぎ先: claude-opus" "引き継ぎ先: codex")))))
    (testing "an unsealed ticket is not used"
      (is (= {} (handoff-basis (str/replace approved #"(?m)^conditions_seal: .*\n" "")))))
    (testing "an approval without the Owner's reply"
      (let [no-reply (str/replace approved " reply_id=r1" "")]
        (is (= {} (handoff-basis no-reply)))))
    (testing "the name must match exactly"
      (is (= {"claude-opus" "CD-01"} (handoff-basis approved)))
      (is (nil? (get (handoff-basis approved) "claude-opus-x"))))
    (testing "an approval without the handoff phrase"
      (is (= {} (handoff-basis (add-condition base-ticket "承認" "claude-opus を使ってよい" "hermes-agent" :reply-id "r1")))))))

;; ---------------------------------------------------------------------------
;; A localllm docs write already applied (spec: 「文書更新を適用した run」).
;; It keeps its journaled transition, but an assignee that differs from the
;; start one is never written back with it: Blocked / boxp instead.

(deftest docs-applied-run
  (let [f #(select-keys (docs-applied-transition "localllm" %) [:kind :from :to])]
    (testing "a newer revision that kept the start assignee: the journaled transition"
      (is (= {:kind :normal} (f {:kind :superseded :end "localllm"}))))
    (testing "a newer revision with another assignee: nobody is started"
      (is (= {:kind :docs-assignee-changed :from "localllm" :to "claude-opus"}
             (f {:kind :superseded :end "claude-opus"}))))
    (testing "an approved direct change is not made together with the docs transition"
      (is (= {:kind :docs-assignee-changed :from "localllm" :to "claude-opus"}
             (f {:kind :handoff :to "claude-opus" :basis "CD-01" :direct? true}))))
    (testing "the rest of the table is unchanged"
      (is (= {:kind :unapproved :to "claude-opus"} (f {:kind :unapproved :to "claude-opus"})))
      (is (= {:kind :invalid :to "x"} (f {:kind :invalid :to "x"})))
      (is (= {:kind :normal} (f {:kind :normal}))))))

;; ---------------------------------------------------------------------------
;; 再開時の確認: the start record is removed only after the transition is durable.

(defn resume-fixture []
  (let [dir (str (fs/create-temp-dir {:prefix "handoff-resume-"}))
        vault (str dir "/vault") state (str dir "/state")]
    (fs/create-dirs (str vault "/Tickets")) (fs/create-dirs (str vault "/Boards")) (fs/create-dirs (str state "/assignment-runs"))
    (spit (str vault "/Boards/Task Board.md")
          "# Task Board\n\n## Ready\n\n## In Progress\n- [ ] [[Tickets/BOXP-1|BOXP-1: t]] #ticket status::in-progress assignee::codex-sol\n\n## Blocked\n\n## Done\n")
    (spit (str vault "/Tickets/BOXP-1.md") (str/replace base-ticket "assignee: claude-fable" "assignee: codex-sol"))
    (spit (str state "/assignment-runs/BOXP-1.edn") "{:run-id \"20260101T000000Z\" :agent \"codex\" :start-rev nil}\n")
    {:vault vault :state state}))

(deftest resume-record-survives-a-failed-transition
  (let [{:keys [vault state]} (resume-fixture)
        record (str state "/assignment-runs/BOXP-1.edn")]
    ;; No event or ledger record leaves the fixture (those modules use their own root).
    (with-redefs [vault (constantly vault) root (constantly state)
                  record-task-board-event! (fn [& _] nil) record-task-board-event-strict! (fn [& _] nil) record-ai-ops-event! (fn [& _] nil)]
      (binding [*err* (java.io.StringWriter.)]
        (with-redefs [move-card! (fn [& _] (throw (ex-info "crash before the lane move" {})))]
          (is (true? (resume-assignment-check! "BOXP-1" {:run-id "20260102T000000Z"}))
              "a failed check does not start the unchecked assignee")
          (is (fs/exists? record) "the record stays for the next lock"))
        (testing "the next lock repeats the check and stops the unapproved assignee"
          (is (true? (resume-assignment-check! "BOXP-1" {:run-id "20260103T000000Z"})))
          (is (re-find #"(?m)^assignee: boxp$" (slurp (str vault "/Tickets/BOXP-1.md"))))
          (is (not (fs/exists? record))))
        (testing "a repeat after the writes does nothing"
          (spit record "{:run-id \"20260101T000000Z\" :agent \"codex\" :start-rev nil}\n")
          (is (false? (resume-assignment-check! "BOXP-1" {:run-id "20260104T000000Z"})))
          (is (not (fs/exists? record))))))))

(let [{:keys [fail error]} (run-tests 'user)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
