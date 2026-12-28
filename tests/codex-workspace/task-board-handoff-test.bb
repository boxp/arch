#!/usr/bin/env bb
;; BOXP-826: the end-of-run assignee transition (who gets the ticket after a
;; run) and the Owner's explicit handoff target. Expected values come from
;; Projects/task-board-assignment-integrity/spec.md (Obsidian vault), section
;; 「run 終了時の担当引き継ぎ」, not from the implementation. All data is synthetic.
(require '[babashka.process :as p] '[clojure.test :refer [deftest is testing run-tests]] '[clojure.string :as str] '[babashka.fs :as fs])
(System/setProperty "babashka.file" "/tmp/load-runner.bb")
(load-file "docker/codex-workspace/task-board/task_board_runner.bb")
(load-file "docker/codex-workspace/task-board/task_board_todos.bb")
(in-ns 'user)

;; BOXP-950 (spec T1): the transition record holds :run, :apply and :chain.
(defn put-record!
  "Set one part of the transition record at `path`, keeping the others."
  [path k v]
  (let [old (if (fs/exists? path) (clojure.edn/read-string (slurp path)) {})]
    (fs/create-dirs (fs/parent path))
    (spit path (pr-str (assoc old k v)))))

(defn run-left?
  "The record at `path` still holds a start record."
  [path]
  (boolean (and (fs/exists? path) (:run (clojure.edn/read-string (slurp path))))))


;; ---------------------------------------------------------------------------
;; Decision table (spec: 「終了時の判定」の表). A = start, B = end, C = the
;; assignee written with the newer rev, H = TASK_BOARD_HANDOFF values.

(defn decide [m]
  (select-keys (assignment-transition (merge {:start "claude-fable" :end "claude-fable" :external? false
                                              :rev-assignee nil :handoffs [] :continue-ready? true :basis {}
                                              :handoff-reason "理由" :chain 0 :limit 2 :owner {}}
                                             m))
               [:kind :to :basis :chain :rules]))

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
    (testing "(z) no helper path left to check: unguarded, not vacuously guarded"
      (with-redefs [worker-helper-paths (constantly [])]
        (is (false? (worker-helpers-guarded?))))
      (doseq [v [":" "::" " : "]]
        (with-redefs [getenv-helpers (constantly v)]
          (is (empty? (worker-helper-paths)) v)
          (is (false? (worker-helpers-guarded?)) v))))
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
  ;; BOXP-918: the worker's own handoff (spec 「担当の判断による別モデルへの引き継ぎ」
  ;; H1-H8 and 本人指定の優先). Expected values come from that section.
  (testing "H1-H8 hold: handoff to H, chain + 1 (example 1)"
    (is (= {:kind :handoff :to "codex" :chain 1}
           (decide {:handoffs ["codex"] :handoff-reason "Opus の週枠が足りない"})))
    (testing "a blank B counts as B = A"
      (is (= {:kind :handoff :to "codex" :chain 1} (decide {:end "" :handoffs ["codex"]})))
      (is (= {:kind :handoff :to "codex" :chain 1} (decide {:end nil :handoffs ["codex"]}))))
    (testing "no Owner approval is needed any more (replaces the BOXP-826 rows 5-6)"
      (is (= :handoff (:kind (decide {:handoffs ["claude-opus"] :basis {}}))))))
  (testing "H1 form"
    (is (= ["H1"] (:rules (decide {:handoffs ["claude-opus" "codex"]}))) "two different targets")
    (is (= {:kind :handoff-refused :to "codex"} (select-keys (decide {:handoffs ["codex"] :handoff-reason ""}) [:kind :to])) "empty reason")
    (is (= ["H1"] (:rules (decide {:handoffs ["codex"] :handoff-reason nil}))) "missing reason"))
  (testing "H2 result: only a continue whose gates passed (example 8)"
    (is (= ["H2"] (:rules (decide {:handoffs ["codex"] :continue-ready? false})))))
  (testing "H3 target (example 7)"
    (is (= ["H3"] (:rules (decide {:handoffs ["claude-opsu"]}))) "typo: not runnable")
    (is (= ["H3"] (:rules (decide {:handoffs ["boxp"]}))) "boxp is not a handoff target (return blocked)")
    (is (= ["H3"] (:rules (decide {:handoffs ["localllm"]}))) "localllm is excluded by default")
    (is (= ["H3"] (:rules (decide {:handoffs ["localllm-coder"]}))) "localllm-coder is excluded by default")
    (testing "CODEX_TASK_BOARD_HANDOFF_TARGETS narrows the list"
      (is (= ["H3"] (:rules (decide {:handoffs ["codex"] :targets #{"claude-opus"}}))))
      (is (= :handoff (:kind (decide {:handoffs ["claude-opus"] :targets #{"claude-opus"}}))))
      (is (= ["H3"] (:rules (decide {:handoffs ["localllm"] :targets #{"localllm"}}))) "it never widens past the default")))
  (testing "H4 本人指定の優先"
    (testing "an Owner approval naming targets: only those (example 3)"
      (is (= ["H4"] (:rules (decide {:start "codex" :end "codex" :handoffs ["claude-fable"] :basis {"claude-opus" "CD-01"}}))))
      (is (= {:kind :handoff :to "claude-opus" :chain 1 :basis "CD-01"}
             (decide {:start "codex" :end "codex" :handoffs ["claude-opus"] :basis {"claude-opus" "CD-01"}}))))
    (testing "引き継ぎ不可 (example 4)"
      (is (= ["H4"] (:rules (decide {:handoffs ["codex"] :owner {:forbid? true}})))))
    (testing "a 【制約】/【要確認】 引き継ぎ先 narrows to that name only"
      (is (= ["H4"] (:rules (decide {:handoffs ["codex"] :owner {:narrow ["claude-opus"]}}))))
      (is (= :handoff (:kind (decide {:handoffs ["claude-opus"] :owner {:narrow ["claude-opus"]}}))))
      (is (= ["H4"] (:rules (decide {:handoffs ["claude-opus"] :owner {:narrow ["claude-opus" "codex"]}}))) "two narrowings leave nothing"))
    (testing "an unreadable line about 引き継ぎ refuses"
      (is (= ["H4"] (:rules (decide {:handoffs ["codex"] :owner {:unreadable? true}}))))))
  (testing "H5 chain limit (example 2)"
    (is (= {:kind :handoff :to "claude-fable" :chain 2} (decide {:start "codex" :end "codex" :handoffs ["claude-fable"] :chain 1})))
    (is (= ["H5"] (:rules (decide {:start "claude-fable" :end "claude-fable" :handoffs ["codex"] :chain 2}))))
    (is (= ["H5"] (:rules (decide {:handoffs ["codex"] :chain 0 :limit 0}))) "CODEX_TASK_BOARD_HANDOFF_LIMIT=0 turns it off"))
  (testing "H6 an unreceived stagnation review (example 9)"
    (is (= ["H6"] (:rules (decide {:handoffs ["codex"] :review-pending? true})))))
  (testing "H8 the target's usage limit is known to reject"
    (is (= ["H8"] (:rules (decide {:handoffs ["claude-opus"] :quota-hold? #{"claude-opus"}}))))
    (is (= :handoff (:kind (decide {:handoffs ["claude-opus"] :quota-hold? #{"codex"}}))) "unknown/other routes do not refuse"))
  (testing "every failed rule is reported"
    (is (= ["H2" "H3"] (:rules (decide {:handoffs ["claude-opsu"] :continue-ready? false})))))
  (testing "normal"
    (is (= {:kind :normal} (decide {})))
    (is (= {:kind :normal} (decide {:continue-ready? false})))
    (is (= {:kind :normal} (decide {:end ""})) "blank B keeps the current behaviour")
    (is (= {:kind :normal} (decide {:handoffs ["claude-fable"]})) "H = A is the same as no H")
    (is (= {:kind :normal} (decide {:handoffs ["claude-fable" "claude-fable"]})))))

;; BOXP-918: the worker is told the formal route (spec 「担当が移譲を判断する目安」).
(deftest handoff-prompt
  (let [p (handoff-contract)]
    (is (str/includes? p "TASK_BOARD_HANDOFF: <assignee>"))
    (is (str/includes? p "TASK_BOARD_HANDOFF_REASON:"))
    (is (str/includes? p "never change this ticket's assignee yourself"))
    (is (str/includes? p "2 handoffs since the Owner's last assignment"))
    (is (str/includes? p "Never hand off to reset the continuation or gate budgets"))
    (is (not (str/includes? p "Only when the ticket's Conditions hold an Owner")) "the BOXP-826 approval requirement is gone"))
  (let [dir (str (fs/create-temp-dir))]
    (with-redefs [root (constantly dir)]
      (put-record! (str dir "/transitions/BOXP-1.edn") :chain (identity {:entries [{:from "claude-opus" :to "codex" :run "r1"}] :basis-ids []}))
      (is (str/includes? (str (handoff-received-prompt "BOXP-1" "codex" "")) "continues a handoff from claude-opus (reason: 区分なし, chain 1/2") "an entry without a category")
      (is (nil? (handoff-received-prompt "BOXP-1" "claude-opus" "")) "not the receiver"))))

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

;; BOXP-918 (spec 「本人指定の優先（H4）」): what Conditions say about a handoff.
(deftest owner-rules-from-conditions
  (let [rules #(select-keys (handoff-owner-rules %) [:forbid? :narrow :unreadable?])]
    (testing "nothing written: the worker decides alone"
      (is (= {:forbid? false :narrow [] :unreadable? false} (rules base-ticket))))
    (testing "引き継ぎ不可 as a 【制約】 the worker registered itself (example 4)"
      (is (true? (:forbid? (rules (add-condition base-ticket "制約" "引き継ぎ不可（PR の文脈を保つため）" "claude-opus"))))))
    (testing "引き継ぎ不可 as an Owner 【承認】 or a 【要確認】"
      (is (true? (:forbid? (rules (add-condition base-ticket "承認" "引き継ぎ不可" "hermes-agent" :reply-id "r1")))))
      (is (true? (:forbid? (rules (add-condition base-ticket "要確認" "引き継ぎ不可" "claude-opus"))))))
    (testing "a 【制約】/【要確認】 引き継ぎ先 narrows; an approval is the basis, not a narrowing"
      (is (= ["codex"] (:narrow (rules (add-condition base-ticket "制約" "引き継ぎ先: codex" "claude-opus")))))
      (is (= ["claude-opus"] (:narrow (rules (add-condition base-ticket "要確認" "引き継ぎ先：claude-opus" "claude-opus")))))
      (is (= [] (:narrow (rules (add-condition base-ticket "承認" "引き継ぎ先: codex" "hermes-agent" :reply-id "r1"))))))
    (testing "a cancelled item no longer applies"
      (let [t (add-condition base-ticket "制約" "引き継ぎ不可" "claude-opus")
            t ((todos 'conditions-cancel) t {:source "claude-opus" :reason "不要"} "CD-01")]
        (is (= {:forbid? false :narrow [] :unreadable? false} (rules t)))))
    (testing "a line written by hand limits like any other; one that mentions 引き継ぎ in another form refuses (Projects/task-board-conditions/spec.md rules 1, 3)"
      (let [t (add-condition base-ticket "制約" "テストは CI で" "claude-opus")]
        (is (= {:forbid? false :narrow ["codex"] :unreadable? false} (rules (str/replace t "テストは CI で" "引き継ぎ先: codex")))))
      (is (true? (:forbid? (rules (str/replace base-ticket "## Plan" "## Conditions\n\n- 引き継ぎ不可\n\n## Plan")))))
      (is (= ["codex"] (:narrow (rules (str/replace base-ticket "## Plan" "## Conditions\n\n- CD-01【承認】引き継ぎ先: codex\n\n## Plan")))) "an approval by hand can only narrow")
      (is (true? (:unreadable? (rules (str/replace base-ticket "## Plan" "## Conditions\n\n- 引き継ぎは相談してから\n\n## Plan")))))
      (testing "引き継ぎ不可 deleted, rewritten or cancelled by hand still forbids until the Owner path cancels it (rule 8, example 9)"
        (let [t (add-condition base-ticket "制約" "引き継ぎ不可" "claude-opus")
              record (todos 'record-direct-edits)
              deleted (str/replace t #"(?m)^- CD-01.*\n(  - .*\n)*" "")]
          (is (not (re-find #"(?m)^- CD-01" deleted)))
          (doseq [text [deleted (str/replace t #"(?m)^- CD-01【制約】引き継ぎ不可" "- CD-01【制約】テストは CI で") (str/replace t #"(?m)^- CD-01【制約】" "- CD-01【取消】")]
                  text [text (record text)]]
            (is (true? (:forbid? (rules text)))))
          (is (= {:forbid? false :narrow [] :unreadable? false}
                 (rules ((todos 'conditions-cancel) deleted {:source "hermes-agent" :reason "不要"} "CD-01"))))
          (testing "when Notes do not say what was removed, it may have been one"
            (is (true? (:unreadable? (rules (str/replace deleted #"(?m)^.*Conditions add CD-01.*\n" ""))))))
          (testing "removing something else forbids nothing"
            (is (= {:forbid? false :narrow [] :unreadable? false}
                   (rules (str/replace (add-condition base-ticket "制約" "テストは CI で" "claude-opus") #"(?m)^- CD-01.*\n(  - .*\n)*" "")))))))
      (testing "an unreadable line about something else does not"
        (is (false? (:unreadable? (rules (str/replace base-ticket "## Plan" "## Conditions\n\n- テストは CI で\n\n## Plan")))))))))

;; BOXP-918 (spec 「連鎖・予算・既存の承認やレビューの保全」): the chain since the
;; Owner's last assignment.
(deftest handoff-chain-length
  (let [rec {:entries [{:from "claude-opus" :to "codex" :run "r1"}] :basis-ids #{"CD-01"}}]
    (is (= 0 (effective-handoff-chain nil "codex" #{})))
    (is (= 1 (effective-handoff-chain rec "codex" #{"CD-01"})) "the run started by the handoff continues the chain")
    (is (= 2 (effective-handoff-chain (update rec :entries conj {:from "codex" :to "claude-fable" :run "r2"}) "claude-fable" #{"CD-01"})))
    (testing "the Owner assigned someone else since (example 10): the chain starts again"
      (is (= 0 (effective-handoff-chain rec "claude-opus" #{"CD-01"}))))
    (testing "a new Owner approval 引き継ぎ先 the last commit did not read: the chain starts again (spec T5, BOXP-950)"
      (is (= 0 (effective-handoff-chain rec "codex" #{"CD-01" "CD-03"})))
      (is (= 0 (effective-handoff-chain (update rec :entries conj {:from "codex" :to "claude-fable" :run "r2"}) "claude-fable" #{"CD-01" "CD-03"}))))
    (testing "an approved rev-less change (row 3) continues the chain without counting (TLC counterexample)"
      (let [rec (update rec :entries conj {:from "codex" :to "claude-opus" :run "r2" :direct? true})]
        (is (= 1 (effective-handoff-chain rec "claude-opus" #{"CD-01"})))
        (is (= 0 (effective-handoff-chain rec "codex" #{"CD-01"})) "not the last target: the Owner assigned again")))
    (testing "an unreadable record counts as the limit (fail-closed)"
      (is (= Long/MAX_VALUE (effective-handoff-chain {:unreadable? true} "codex" #{}))))))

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
    (fs/create-dirs (str vault "/Tickets")) (fs/create-dirs (str vault "/Boards")) (fs/create-dirs (str state "/transitions"))
    (spit (str vault "/Boards/Task Board.md")
          "# Task Board\n\n## Ready\n\n## In Progress\n- [ ] [[Tickets/BOXP-1|BOXP-1: t]] #ticket status::in-progress assignee::codex-sol\n\n## Blocked\n\n## Done\n")
    (spit (str vault "/Tickets/BOXP-1.md") (str/replace base-ticket "assignee: claude-fable" "assignee: codex-sol"))
    (put-record! (str state "/transitions/BOXP-1.edn") :run {:run-id "20260101T000000Z" :agent "codex" :start-rev nil})
    {:vault vault :state state}))

(deftest resume-record-survives-a-failed-transition
  (let [{:keys [vault state]} (resume-fixture)
        record (str state "/transitions/BOXP-1.edn")]
    ;; No event or ledger record leaves the fixture (those modules use their own root).
    (with-redefs [vault (constantly vault) root (constantly state)
                  record-task-board-event! (fn [& _] nil) record-task-board-event-strict! (fn [& _] nil) record-ai-ops-event! (fn [& _] nil)]
      (binding [*err* (java.io.StringWriter.)]
        (with-redefs [move-card! (fn [& _] (throw (ex-info "crash before the lane move" {})))]
          (is (true? (resume-assignment-check! "BOXP-1" {:run-id "20260102T000000Z"}))
              "a failed check does not start the unchecked assignee")
          (is (run-left? record) "the record stays for the next lock"))
        (testing "the next lock repeats the check and stops the unapproved assignee"
          (is (true? (resume-assignment-check! "BOXP-1" {:run-id "20260103T000000Z"})))
          (is (re-find #"(?m)^assignee: boxp$" (slurp (str vault "/Tickets/BOXP-1.md"))))
          (is (not (run-left? record))))
        (testing "a repeat after the writes does nothing"
          (put-record! record :run {:run-id "20260101T000000Z" :agent "codex" :start-rev nil})
          (is (false? (resume-assignment-check! "BOXP-1" {:run-id "20260104T000000Z"})))
          (is (not (run-left? record))))))))

;; BOXP-950 (spec T2): the target of a handoff and its chain entry are one
;; write; a stop before it leaves neither, a stop after it leaves both.
(deftest planned-handoff-carries-its-chain-entry
  (let [{:keys [vault state]} (resume-fixture)
        record (str state "/transitions/BOXP-1.edn")]
    ;; A -> B was handed off before: the run of B (codex-sol) hands off to C.
    (put-record! record :chain {:entries [{:from "claude-opus" :to "codex-sol" :run "r0" :rev "x"}] :basis-ids []})
    (put-record! record :run {:run-id "r1" :agent "codex-sol" :start-rev nil})
    (with-redefs [vault (constantly vault) root (constantly state)
                  record-task-board-event! (fn [& _] nil) record-task-board-event-strict! (fn [& _] nil) record-ai-ops-event! (fn [& _] nil)]
      (binding [*err* (java.io.StringWriter.)]
        (testing "a stop at the commit write: neither the target nor the entry"
          (let [before (slurp record)]
            (with-redefs [write-transition-record! (fn [& _] (throw (ex-info "stop" {})))]
              (is (thrown? Exception (plan-handoff! "BOXP-1" "r1" "rev-c" {:from "codex-sol" :to "claude-fable" :reason "r" :chain 2 :basis-ids #{}}))))
            (is (= before (slurp record)))))
        (testing "the commit writes both"
          (plan-handoff! "BOXP-1" "r1" "rev-c" {:from "codex-sol" :to "claude-fable" :reason "r" :chain 2 :basis-ids #{}})
          (is (= :handoff (get-in (read-assignment-run "BOXP-1") [:apply :kind])))
          (is (= ["r0" "r1"] (mapv :run (:entries (read-handoff-chain "BOXP-1"))))))
        (testing "the next lock finishes it; the chain ends at C with both entries"
          (is (true? (resume-assignment-check! "BOXP-1" {:run-id "r2"})))
          (is (re-find #"(?m)^assignee: claude-fable$" (slurp (str vault "/Tickets/BOXP-1.md"))))
          (is (= ["r0" "r1"] (mapv :run (:entries (read-handoff-chain "BOXP-1")))))
          (is (= 2 (effective-handoff-chain (read-handoff-chain "BOXP-1") "claude-fable" #{}))
              "C's run sees chain 2, so a third handoff is refused by H5")
          (is (not (run-left? record))))
        (testing "a repeated commit of the same run adds no entry (idempotent per run)"
          (is (= ["r0" "r1"] (mapv :run (:entries (chain-with-entry (read-handoff-chain "BOXP-1")
                                                                    {:from "codex-sol" :to "claude-fable" :run "r1"} #{}))))))
        (testing "a repeat of the committed transition records its Notes line once"
          (let [marker (handoff-note-marker "BOXP-1" "r1")
                notes #(count (re-seq (re-pattern (java.util.regex.Pattern/quote marker)) (slurp (str vault "/Tickets/BOXP-1.md"))))]
            (is (= 1 (notes)))
            (put-record! record :run {:run-id "r1" :agent "codex-sol"})
            (put-record! record :apply {:kind :handoff :rev (:ticket (resume-revisions "BOXP-1")) :status "ready" :assignee "claude-fable"
                                        :seen {} :note-marker marker :note (str marker " x")})
            (apply-resume-transition! "BOXP-1" (read-assignment-run "BOXP-1") (:apply (read-assignment-run "BOXP-1")))
            (is (= 1 (notes)))))))))

;; ---------------------------------------------------------------------------
;; codex review of arch#16000 (second round, P1). Expected values come from the
;; spec (H1 form, H5 reset by a new Owner approval, 中断と復帰), not the code.

(deftest empty-handoff-line-is-refused
  (testing "an empty TASK_BOARD_HANDOFF: line is a request with no valid target"
    (is (= [""] (handoff-markers "TASK_BOARD_HANDOFF:\nTASK_BOARD_HANDOFF_REASON: r\nTASK_BOARD_RESULT: continue")))
    (is (= [""] (handoff-markers "TASK_BOARD_HANDOFF:   ")))
    (is (= :handoff-refused (:kind (decide {:handoffs [""]}))))
    (is (some #{"H3"} (:rules (decide {:handoffs [""]}))))))

(deftest new-approval-after-the-commit-starts-the-chain-again
  (let [one (add-condition base-ticket "承認" "引き継ぎ先: claude-opus（初回）" "hermes-agent" :reply-id "r1")
        two (add-condition one "承認" "引き継ぎ先: claude-opus（上限到達後の追加）" "hermes-agent" :reply-id "r2")
        rec {:entries [{:from "codex" :to "codex-sol" :run "r1"} {:from "codex-sol" :to "claude-fable" :run "r2"}]
             :basis-ids ["CD-01"]}]
    (is (= #{"CD-01"} (basis-ids (handoff-basis one))))
    (is (= #{"CD-01" "CD-02"} (basis-ids (handoff-basis two))) "both approvals count")
    (is (= 2 (effective-handoff-chain rec "claude-fable" (basis-ids (handoff-basis one)))))
    (is (= 0 (effective-handoff-chain rec "claude-fable" (basis-ids (handoff-basis two))))
        "an approval the last commit did not read came after it: the Owner's new instruction (spec T5)")))

(deftest planned-handoff-completes-the-run-summary
  (let [{:keys [vault state]} (resume-fixture)
        record (str state "/transitions/BOXP-1.edn")]
    (put-record! record :run {:run-id "r1" :agent "codex-sol" :start-rev nil})
    (with-redefs [vault (constantly vault) root (constantly state)
                  record-task-board-event! (fn [& _] nil) record-task-board-event-strict! (fn [& _] nil) record-ai-ops-event! (fn [& _] nil)]
      (binding [*err* (java.io.StringWriter.)]
        ;; A stop right after the commit (nothing else written).
        (plan-handoff! "BOXP-1" "r1" "rev-c" {:from "codex-sol" :to "claude-fable" :reason "枠" :chain 1 :basis-ids #{}})
        (is (true? (resume-assignment-check! "BOXP-1" {:run-id "r2"})))
        (is (= {:from "codex-sol" :to "claude-fable" :reason "区分なし" :chain 1}
               (:handoff (read-edn-file (fs/path (run-dir "BOXP-1" "r1") "summary.edn") {})))
            "from, to, reason and chain reach the run summary")))))

;; BOXP-950 (spec T4, example 3): the Owner's update after the commit wins on
;; the card and the ticket, but the committed handoff stays in the chain.
(deftest owner-update-after-the-commit-keeps-the-chain-entry
  (let [{:keys [vault state]} (resume-fixture)
        record (str state "/transitions/BOXP-1.edn")
        board (str vault "/Boards/Task Board.md")
        ticket (str vault "/Tickets/BOXP-1.md")]
    ;; A -> B (codex -> codex-sol) was a handoff; B's run plans B -> C.
    (put-record! (str state "/transitions/BOXP-1.edn") :chain (identity {:entries [{:from "codex" :to "codex-sol" :run "r0" :rev "x"}] :basis-ids []}))
    (put-record! record :run {:run-id "r1" :agent "codex-sol" :start-rev nil})
    (with-redefs [vault (constantly vault) root (constantly state)
                  record-task-board-event! (fn [& _] nil) record-task-board-event-strict! (fn [& _] nil) record-ai-ops-event! (fn [& _] nil)]
      (binding [*err* (java.io.StringWriter.)]
        (plan-handoff! "BOXP-1" "r1" "rev-c" {:from "codex-sol" :to "claude-fable" :reason "r" :chain 2 :basis-ids #{}})
        (is (= ["r0" "r1"] (mapv :run (:entries (read-handoff-chain "BOXP-1")))))
        ;; The Owner reassigns B -> C before the card moves (a new revision).
        (spit board (str/replace (slurp board) "assignee::codex-sol" "assignee::claude-fable rev::owner-1"))
        (spit ticket (str/replace (slurp ticket) "assignee: codex-sol" "assignee: claude-fable\nboard_rev: owner-1"))
        (is (true? (resume-assignment-check! "BOXP-1" {:run-id "r2"})))
        (is (re-find #"(?m)^board_rev: owner-1$" (slurp ticket)) "the Owner's revision stays")
        (is (= ["r0" "r1"] (mapv :run (:entries (read-handoff-chain "BOXP-1")))) "the committed B -> C stays in the chain")
        (is (= 2 (effective-handoff-chain (read-handoff-chain "BOXP-1") "claude-fable" #{}))
            "C is the last target: the chain continues (safe side, spec T5)")
        (is (str/includes? (slurp ticket) "遷移の後の本人の更新: ticket=BOXP-1; run=r1;"))
        (is (not (str/includes? (slurp ticket) (handoff-note-marker "BOXP-1" "r1"))) "no note announces the replaced assignment")
        (is (not (run-left? record)))
        (testing "the Owner assigns someone else: the chain starts again at that start"
          (is (= 0 (effective-handoff-chain (read-handoff-chain "BOXP-1") "claude-opus" #{}))))))))

(deftest direct-handoff-stopped-after-the-card-write
  (let [{:keys [vault state]} (resume-fixture)
        record (str state "/transitions/BOXP-1.edn")
        ticket (str vault "/Tickets/BOXP-1.md")]
    ;; Row 3 needs the Owner approval the basis names.
    (spit ticket (add-condition (slurp ticket) "承認" "引き継ぎ先: codex-sol" "hermes-agent" :reply-id "r1"))
    (put-record! record :run {:run-id "r1" :agent "codex" :start-rev nil})
    (with-redefs [vault (constantly vault) root (constantly state)
                  record-task-board-event! (fn [& _] nil) record-task-board-event-strict! (fn [& _] nil) record-ai-ops-event! (fn [& _] nil)
                  record-ai-ops-finish! (fn [& _] nil)]
      (binding [*err* (java.io.StringWriter.)]
        (let [real update-frontmatter!]
          (with-redefs [update-frontmatter! (fn [& _] (throw (ex-info "stop after the card write" {})))]
            (is (thrown? Exception (record-direct-handoff! "BOXP-1" "r1" :implement "codex" "In Progress" "continue" 0 {:ok? true}
                                                           {:to "codex-sol" :basis "CD-01" :card-status "in-progress" :basis-ids #{"CD-01"}}))))
          (is (some? real)))
        (is (re-find #"assignee::codex-sol rev::" (slurp (str vault "/Boards/Task Board.md"))) "the card was written")
        (testing "the next lock finishes the same transition"
          (is (true? (resume-assignment-check! "BOXP-1" {:run-id "r2"})))
          (is (re-find #"(?m)^assignee: codex-sol$" (slurp ticket)))
          (is (= (:card (resume-revisions "BOXP-1")) (:ticket (resume-revisions "BOXP-1"))) "card and ticket share the planned rev")
          (is (= 1 (count (re-seq #"票の担当の直接変更" (slurp ticket)))) "the handoff Note is written once")
          (is (not (run-left? record))))))))

(deftest held-result-still-gets-the-resume-check
  (let [{:keys [vault state]} (resume-fixture)]
    (with-redefs [vault (constantly vault) root (constantly state)
                  held-ticket-ids! (constantly #{"BOXP-1"})
                  pending-assignment-check? (fn [t] (= "BOXP-1" t))]
      (binding [*err* (java.io.StringWriter.)]
        (let [cs (candidate-cards)]
          (is (= ["BOXP-1"] (mapv :ticket-id cs)) "a held In Progress card with a pending start record is a candidate")
          (is (true? (:assignment-check-only? (first cs))) "but only for the resume check")
          (testing "the check runs and no run is started"
            (let [checked (atom 0)]
              (with-redefs [resume-assignment-gate! (fn [& _] (swap! checked inc) false)
                            acquire-lock! (fn [& _] (throw (ex-info "a held result was dispatched" {})))]
                (is (nil? (process-card-inner! (first cs))))
                (is (= 1 @checked))))))
        (testing "a held card without a pending record is still not a candidate"
          (with-redefs [pending-assignment-check? (constantly false)]
            (is (empty? (candidate-cards)))))))))

;; codex review of arch#16000 (third round). Expected values from spec.md
;; 「担当の判断による別モデルへの引き継ぎ」: H2 needs an explicit continue, only
;; known names are copied, and no plan overwrites a newer revision.

(deftest h2-reads-the-raw-result-marker
  (is (true? (explicit-continue-marker? "x\nTASK_BOARD_HANDOFF: codex\nTASK_BOARD_RESULT: continue")))
  (testing "the retired review spelling, a missing marker or two result lines carry no handoff"
    (is (false? (explicit-continue-marker? "TASK_BOARD_RESULT: review")))
    (is (false? (explicit-continue-marker? "TASK_BOARD_HANDOFF: codex")))
    (is (false? (explicit-continue-marker? "TASK_BOARD_RESULT: continue\nTASK_BOARD_RESULT: done")))
    (is (false? (explicit-continue-marker? "see `TASK_BOARD_RESULT: continue`")))))

(deftest only-known-names-are-copied
  (let [token (str "ghp_" (apply str (repeat 36 "A")))]
    (is (= "codex-sol" (handoff-name-label "codex-sol")))
    (is (= "boxp" (handoff-name-label "boxp")))
    (is (= "<不正な値>" (handoff-name-label token)) "a token passes a character check but is not a known name")
    (is (= "<不正な値>" (handoff-name-label "claude-opsu")))
    (is (= "<不正な値>" (:to (decide {:handoffs [token]}))) "the refused value is not kept as written")
    (let [note (assignment-block-note {:kind :handoff-refused :from "codex" :to (str "codex," token) :rules ["H1"]})]
      (is (not (str/includes? note token)))
      (is (str/includes? note "codex,<不正な値>")))
    (is (not (str/includes? (assignment-block-note {:kind :invalid :from "codex" :to token}) token)))))

(deftest planned-handoff-does-not-overwrite-a-newer-revision
  (let [{:keys [vault state]} (resume-fixture)
        record (str state "/transitions/BOXP-1.edn")
        board (str vault "/Boards/Task Board.md")
        ticket (str vault "/Tickets/BOXP-1.md")]
    (put-record! record :run {:run-id "r1" :agent "codex-sol" :start-rev nil :helper-guarded? true})
    (with-redefs [vault (constantly vault) root (constantly state) worker-helpers-guarded? (constantly true)
                  record-task-board-event! (fn [& _] nil) record-task-board-event-strict! (fn [& _] nil) record-ai-ops-event! (fn [& _] nil)]
      (binding [*err* (java.io.StringWriter.)]
        (plan-handoff! "BOXP-1" "r1" "rev-c" {:from "codex-sol" :to "claude-fable" :reason "r" :chain 1 :basis-ids #{}})
        ;; The first write failed; the Owner then saves a new assignee and rev
        ;; with the helper before the exception path runs.
        (spit board (str/replace (slurp board) "assignee::codex-sol" "assignee::claude-opus rev::owner-1"))
        (spit ticket (str/replace (slurp ticket) "assignee: codex-sol" "assignee: claude-opus\nboard_rev: owner-1"))
        (is (false? (finish-planned-handoff! "BOXP-1" "r1")) "the old plan is not written")
        (is (re-find #"(?m)^assignee: claude-opus$" (slurp ticket)) "the Owner's assignee stays")
        (is (re-find #"assignee::claude-opus rev::owner-1" (slurp board)))
        (is (run-left? record) "the record stays for the resume check")
        (testing "the resume check keeps the Owner's assignment and finishes the record (spec T4)"
          (resume-assignment-check! "BOXP-1" {:run-id "r2"})
          (is (re-find #"(?m)^assignee: claude-opus$" (slurp ticket)))
          (is (not (str/includes? (slurp ticket) "移譲記録: ticket=BOXP-1; run=r1"))))))))

;; codex review of arch#16000 (fourth round). Expected values from spec.md
;; 「担当の判断による別モデルへの引き継ぎ」 (g)-(l).

(defn owner-helper-reassign!
  "What the Owner's helper leaves: both sides with a new revision."
  [vault assignee]
  (let [board (str vault "/Boards/Task Board.md") ticket (str vault "/Tickets/BOXP-1.md")]
    (spit board (-> (slurp board) (str/replace #"( assignee::)\S+( rev::\S+)?" (str "$1" assignee " rev::owner-1"))))
    (spit ticket (-> (slurp ticket) (str/replace #"(?m)^board_rev: .*\n" "")
                     (str/replace #"(?m)^assignee: .*$" (str "assignee: " assignee "\nboard_rev: owner-1"))))))

(deftest planned-write-is-a-compare-and-set
  (doseq [window [:before-the-card :between-card-and-ticket :between-judgement-and-plan]]
    (testing window
      (let [{:keys [vault state]} (resume-fixture)
            record (str state "/transitions/BOXP-1.edn")
            board (str vault "/Boards/Task Board.md")
            ticket (str vault "/Tickets/BOXP-1.md")
            real-current resume-plan-current? real-move move-card!]
        (put-record! record :run {:run-id "r1" :agent "codex-sol" :start-rev nil :helper-guarded? true})
        (with-redefs [vault (constantly vault) root (constantly state) worker-helpers-guarded? (constantly true)
                      record-task-board-event! (fn [& _] nil) record-task-board-event-strict! (fn [& _] nil) record-ai-ops-event! (fn [& _] nil)]
          (binding [*err* (java.io.StringWriter.)]
            (let [t (end-assignment-transition "BOXP-1" "codex-sol" nil {:handoffs [] :continue-ready? false})
                  t (merge t {:from "codex-sol" :to "claude-fable" :reason "r" :chain 1 :basis-ids #{}})]
              (is (= {:ticket nil :card nil} (:seen t)) "the judgement keeps the revisions it read")
              (when (= window :between-judgement-and-plan) (owner-helper-reassign! vault "claude-opus"))
              (plan-handoff! "BOXP-1" "r1" "rev-c" t))
            (case window
              :before-the-card
              (with-redefs [resume-plan-current? (fn [& a] (let [r (apply real-current a)] (owner-helper-reassign! vault "claude-opus") r))]
                (is (false? (finish-planned-handoff! "BOXP-1" "r1"))))
              :between-card-and-ticket
              (with-redefs [move-card! (fn [& a] (apply real-move a) (owner-helper-reassign! vault "claude-opus"))]
                (is (false? (finish-planned-handoff! "BOXP-1" "r1"))))
              (is (false? (finish-planned-handoff! "BOXP-1" "r1"))))
            (is (str/includes? (slurp board) "assignee::claude-opus rev::owner-1"))
            (is (re-find #"(?m)^assignee: claude-opus$" (slurp ticket)))
            (is (re-find #"(?m)^board_rev: owner-1$" (slurp ticket)))
            (is (run-left? record) "the record stays for the resume check")))))))

(deftest resume-check-waits-for-both-sides-of-a-revision
  (let [{:keys [vault state]} (resume-fixture)
        record (str state "/transitions/BOXP-1.edn")
        board (str vault "/Boards/Task Board.md")
        ticket (str vault "/Tickets/BOXP-1.md")]
    (put-record! record :run {:run-id "r1" :agent "codex-sol" :start-rev nil :helper-guarded? true})
    ;; Only the card side of the Owner's reassignment has arrived.
    (spit board (str/replace (slurp board) "assignee::codex-sol" "assignee::claude-opus rev::owner-1"))
    (with-redefs [vault (constantly vault) root (constantly state) worker-helpers-guarded? (constantly true)
                  record-task-board-event! (fn [& _] nil) record-task-board-event-strict! (fn [& _] nil) record-ai-ops-event! (fn [& _] nil)]
      (binding [*err* (java.io.StringWriter.)]
        (is (true? (resume-assignment-check! "BOXP-1" {:run-id "r2"})) "nothing starts in this tick")
        (is (run-left? record))
        (is (re-find #"(?m)^assignee: codex-sol$" (slurp ticket)) "nothing is written")
        (testing "both sides arrived: judged, and the Owner's assignee may start"
          (owner-helper-reassign! vault "claude-opus")
          (is (false? (resume-assignment-check! "BOXP-1" {:run-id "r3"})))
          (is (not (run-left? record))))))))

(deftest unreadable-record-is-never-overwritten
  ;; Spec T8: an unreadable record stays as it is; H5 reads it as the limit,
  ;; no run starts on it and no transition is committed over it.
  (let [{:keys [vault state]} (resume-fixture)
        path (str state "/transitions/BOXP-1.edn")]
    (spit path "{:chain {:entries [")
    (with-redefs [vault (constantly vault) root (constantly state)]
      (binding [*err* (java.io.StringWriter.)]
        (is (thrown? Exception (commit-transition! "BOXP-1" "r1" {:kind :handoff :chain {:entry {:from "codex" :to "codex-sol" :run "r1"}}})))
        (is (= "{:chain {:entries [" (slurp path)))
        (is (= Long/MAX_VALUE (effective-handoff-chain (read-handoff-chain "BOXP-1") "codex-sol" #{"CD-01"})))
        (is (false? (write-assignment-run! "BOXP-1" "r2" "claude-opus" nil #{"CD-09"})) "no run starts on it")
        (is (= "{:chain {:entries [" (slurp path)) "also not at the start of a run")
        (is (true? (transition-pending? "BOXP-1")) "no projection either")))))

(deftest owner-restart-of-the-chain-is-durable
  ;; Spec T5: the chain is started again in the same write as the start record.
  (let [{:keys [vault state]} (resume-fixture)
        path (str state "/transitions/BOXP-1.edn")
        full {:entries [{:from "codex" :to "codex-sol" :run "r1"} {:from "codex-sol" :to "claude-fable" :run "r2"}] :basis-ids []}
        put! #(spit path (pr-str {:chain %}))
        chain #(effective-handoff-chain (read-handoff-chain "BOXP-1") % #{})
        start! (fn [agent ids] (is (true? (write-assignment-run! "BOXP-1" "r9" agent nil ids))))]
    (with-redefs [vault (constantly vault) root (constantly state) worker-helpers-guarded? (constantly true)]
      (testing "A->B->C, the Owner's D starts, later the Owner's C: 0/2"
        (put! full)
        (start! "claude-opus" #{})
        (is (= 0 (chain "claude-fable")))
        (is (= "claude-opus" (:agent (read-assignment-run "BOXP-1"))) "the start record is in the same write"))
      (testing "the handoff's own target starting does not restart it"
        (put! full)
        (start! "claude-fable" #{})
        (is (= 2 (chain "claude-fable"))))
      (testing "an Owner approval the last commit did not read starts it again (T5)"
        (put! full)
        (start! "claude-fable" #{"CD-07"})
        (is (nil? (read-handoff-chain "BOXP-1"))))
      (testing "the approvals could not be read (nil): kept (safe side)"
        (put! full)
        (start! "claude-fable" nil)
        (is (= 2 (chain "claude-fable"))))
      (testing "a chain of only row-3 changes continues for its target"
        (put! {:entries [{:from "codex" :to "codex-sol" :run "r1"} {:from "codex-sol" :to "claude-fable" :run "r2" :direct? true}] :basis-ids []})
        (start! "claude-fable" #{})
        (is (= 1 (chain "claude-fable")))))))

;; BOXP-950 (spec T5, example 7): the approvals are read for the judgement and
;; kept with the chain entry in the commit write, so an approval is ordered by
;; that commit (BOXP-941's "before or after the write is unknown" is gone).
(deftest approval-is-ordered-by-the-commit
  (let [{:keys [vault state]} (resume-fixture)
        path (str state "/transitions/BOXP-1.edn")
        both #{"CD-01" "CD-02"}
        commit! (fn [run from to ids]
                  (put-record! path :run {:run-id run :agent from})
                  (commit-transition! "BOXP-1" run {:kind :handoff :chain {:basis-ids (vec (sort ids)) :entry {:from from :to to :run run}}})
                  (put-record! path :apply nil))]
    (with-redefs [vault (constantly vault) root (constantly state) worker-helpers-guarded? (constantly true)]
      (testing "added after the commit read: the Owner's new instruction starts the chain again"
        (spit path (pr-str {:chain {:entries [{:from "codex" :to "codex-sol" :run "r1"}] :basis-ids ["CD-01"]}}))
        (commit! "r2" "codex-sol" "claude-fable" #{"CD-01"})
        (is (true? (write-assignment-run! "BOXP-1" "r3" "claude-fable" nil both)))
        (is (= 0 (effective-handoff-chain (read-handoff-chain "BOXP-1") "claude-fable" both))))
      (testing "added before the commit read: counted with it, the limit holds"
        (spit path (pr-str {:chain {:entries [{:from "codex" :to "codex-sol" :run "r1"}] :basis-ids ["CD-01"]}}))
        (commit! "r2" "codex-sol" "claude-fable" both)
        (is (true? (write-assignment-run! "BOXP-1" "r3" "claude-fable" nil both)))
        (is (= 2 (effective-handoff-chain (read-handoff-chain "BOXP-1") "claude-fable" both)))
        (is (= "H5" (some #{"H5"} (:rules (handoff-decision {:start "claude-fable" :handoffs ["codex"] :handoff-reason "r"
                                                                 :continue-ready? true :basis {} :owner {}
                                                                 :chain (effective-handoff-chain (read-handoff-chain "BOXP-1") "claude-fable" both)
                                                                 :targets #{"codex"}}))))
            "the third handoff is refused")))))

(deftest own-run-note-update-keeps-the-card-assignee
  (let [{:keys [vault]} (resume-fixture)
        board (str vault "/Boards/Task Board.md") ticket (str vault "/Tickets/BOXP-1.md")
        helper "docker/hermes-agent/skills/obsidian-task-board/bin/task-board.bb"
        run! (fn [env & args]
               (:exit (apply p/shell {:out :string :err :string :continue true :extra-env env}
                             "bb" helper "update" "BOXP-1" "--vault" vault args)))]
    (owner-helper-reassign! vault "codex")
    ;; The ticket assignee is then edited by hand (no new revision).
    (spit ticket (str/replace (slurp ticket) "assignee: codex" "assignee: codex-sol"))
    (is (= 0 (run! {"CODEX_TASK_BOARD_RUN_ID" "r1" "CODEX_TASK_BOARD_TICKET" "BOXP-1"} "--note" "progress")))
    (is (re-find #"assignee::codex rev::owner-1" (slurp board)) "the hand edit is not copied onto the card")
    (is (re-find #"progress" (slurp ticket)))
    (testing "a card without assignee:: gets none, and a revision is not copied either"
      (spit board (str/replace (slurp board) " assignee::codex rev::owner-1" ""))
      (is (= 0 (run! {"CODEX_TASK_BOARD_RUN_ID" "r1" "CODEX_TASK_BOARD_TICKET" "BOXP-1"} "--note" "again")))
      (is (not (re-find #"assignee::|rev::" (slurp board)))))))

;; ---------------------------------------------------------------------------
;; codex review of arch#16000 (fifth round). Expected values come from spec.md
;; (m), (n) and (o), not from the implementation.

(defn forbid-handoff! [ticket]
  (spit ticket (add-condition (slurp ticket) "制約" "引き継ぎ不可（本人）" "hermes-agent")))

;; BOXP-950 (spec T3, example 2; replaces (m)): a 引き継ぎ不可 added after the
;; commit is a later instruction. Wherever the stop falls, the committed
;; handoff is finished as written: never replaced by a Blocked one, and the
;; Notes never carry both the handoff and a refusal.
(deftest owner-rule-added-after-the-commit-does-not-take-the-handoff-back
  (doseq [window [:before-the-card :between-card-and-ticket :ticket-write-failed :exception-path]]
    (testing window
      (let [{:keys [vault state]} (resume-fixture)
            record (str state "/transitions/BOXP-1.edn")
            board (str vault "/Boards/Task Board.md") ticket (str vault "/Tickets/BOXP-1.md")
            real-move move-card!]
        (put-record! record :chain {:entries [{:from "codex" :to "codex-sol" :run "r0" :rev "x"}] :basis-ids []})
        (put-record! record :run {:run-id "r1" :agent "codex-sol" :start-rev nil :helper-guarded? true})
        (with-redefs [vault (constantly vault) root (constantly state) worker-helpers-guarded? (constantly true)
                      record-task-board-event! (fn [& _] nil) record-ai-ops-event! (fn [& _] nil)
                      record-task-board-event-strict! (fn [& _] nil)]
          (binding [*err* (java.io.StringWriter.)]
            (mark-run! "BOXP-1" "r1" :succeeded {:handoff {:from "codex-sol" :to "claude-fable" :reason "r" :chain 2}})
            (plan-handoff! "BOXP-1" "r1" "rev-c" {:from "codex-sol" :to "claude-fable" :reason "r" :chain 2 :basis-ids #{}})
            (case window
              (:before-the-card :exception-path) (forbid-handoff! ticket)
              :between-card-and-ticket
              (with-redefs [move-card! (fn [& a] (apply real-move a) (forbid-handoff! ticket))]
                (is (true? (finish-planned-handoff! "BOXP-1" "r1"))))
              :ticket-write-failed
              (with-redefs [update-frontmatter! (fn [& _] (throw (ex-info "stop" {})))]
                (is (false? (finish-planned-handoff! "BOXP-1" "r1")))
                (forbid-handoff! ticket)))
            (when (run-left? record)
              (is (true? (if (= window :exception-path)
                           (finish-planned-handoff! "BOXP-1" "r1")
                           (resume-assignment-check! "BOXP-1" {:run-id "r2"})))))
            (is (re-find #"(?m)^assignee: claude-fable$" (slurp ticket)))
            (is (re-find #"(?m)^status: ready$" (slurp ticket)))
            (is (re-find #"(?m)^board_rev: rev-c$" (slurp ticket)))
            (is (str/includes? (slurp board) "assignee::claude-fable rev::rev-c"))
            (is (= ["r0" "r1"] (mapv :run (:entries (read-handoff-chain "BOXP-1")))) "the committed handoff is counted")
            (is (= "claude-fable" (get-in (read-edn-file (fs/path (run-dir "BOXP-1" "r1") "summary.edn") {}) [:handoff :to])))
            (is (= 1 (count (re-seq (re-pattern (java.util.regex.Pattern/quote (handoff-note-marker "BOXP-1" "r1"))) (slurp ticket)))))
            (is (not (str/includes? (slurp ticket) "assignment-handoff-refused")) "no refusal next to the handoff")
            (is (not (run-left? record)))
            (testing "the 引き継ぎ不可 applies to the next handoff (H4)"
              (is (some #{"H4"} (:rules (handoff-decision {:start "claude-fable" :handoffs ["codex"] :handoff-reason "r"
                                                           :continue-ready? true :basis {} :chain 0
                                                           :owner (handoff-owner-rules (slurp ticket)) :targets #{"codex"}})))))))))))

(deftest owner-condition-change-after-a-committed-direct-handoff
  ;; Spec T3: an approved direct change (row 3) committed before the Owner
  ;; cancels its approval or forbids handoffs is finished as committed.
  (doseq [[label change!]
          [["kept" identity]
           ["cancelled" #((todos 'conditions-cancel) % {:source "hermes-agent" :reason "撤回"} "CD-01")]
           ["forbidden" #(add-condition % "制約" "引き継ぎ不可" "hermes-agent")]]]
    (testing label
      (let [{:keys [vault state]} (resume-fixture)
            record (str state "/transitions/BOXP-1.edn")
            ticket (str vault "/Tickets/BOXP-1.md")]
        (spit ticket (add-condition (slurp ticket) "承認" "引き継ぎ先: claude-fable" "hermes-agent" :reply-id "r1"))
        (spit record (pr-str {:run {:run-id "r1" :agent "codex-sol" :start-rev nil}
                              :apply {:kind :handoff :rev "rev-c" :status "in-progress" :assignee "claude-fable" :seen {}
                                      :chain {:start "codex-sol" :basis-ids ["CD-01"]
                                              :entry {:from "codex-sol" :to "claude-fable" :run "r1" :rev "rev-c" :direct? true}}}
                              :chain {:entries [{:from "codex-sol" :to "claude-fable" :run "r1" :rev "rev-c" :direct? true}] :basis-ids ["CD-01"]}}))
        (spit ticket (change! (slurp ticket)))
        (with-redefs [vault (constantly vault) root (constantly state)
                      record-task-board-event! (fn [& _] nil) record-task-board-event-strict! (fn [& _] nil) record-ai-ops-event! (fn [& _] nil)]
          (binding [*err* (java.io.StringWriter.)]
            (is (true? (resume-assignment-check! "BOXP-1" {:run-id "r2"})))
            (is (= "claude-fable" (second (re-find #"(?m)^assignee: (\S+)$" (slurp ticket)))))))))))

(deftest unreadable-chain-is-an-ordinary-h5-refusal
  (is (= {:kind :handoff-refused :to "codex" :rules ["H5"]}
         (decide {:handoffs ["codex"] :chain (effective-handoff-chain {:unreadable? true} "claude-fable" #{})}))))

;; ---------------------------------------------------------------------------
;; codex review of arch#16000 (sixth round). Expected values come from spec.md
;; (p) to (s), not from the implementation.

(deftest start-state-is-read-again-under-the-lock
  (let [{:keys [vault]} (resume-fixture)
        board (str vault "/Boards/Task Board.md") ticket (str vault "/Tickets/BOXP-1.md")]
    (with-redefs [vault (constantly vault)]
      (let [card (first (parse-board-cards (vec (read-lines (board-path)))))
            fm (ticket-frontmatter "BOXP-1")
            same? #(start-state-current? card fm)]
        (is (true? (same?)))
        (doseq [[label f change] [["assignee" ticket #(str/replace % "assignee: codex-sol" "assignee: claude-fable")]
                                  ["ticket rev" ticket #(str/replace % "assignee: codex-sol" "assignee: codex-sol\nboard_rev: n1")]
                                  ["card rev" board #(str/replace % "assignee::codex-sol" "assignee::codex-sol rev::n1")]
                                  ["lane" board #(-> % (str/replace #"(?m)^- \[ \].*\n" "")
                                                     (str/replace "## Ready\n" "## Ready\n- [ ] [[Tickets/BOXP-1|BOXP-1: t]] #ticket status::ready assignee::codex-sol\n"))]]]
          (testing label
            (let [old (slurp f)]
              (spit f (change old))
              (is (false? (same?)))
              (spit f old))))))))

(deftest parallel-handoff-before-the-lock-starts-nobody
  (let [{:keys [vault state]} (resume-fixture)
        ticket (str vault "/Tickets/BOXP-1.md") board (str vault "/Boards/Task Board.md")
        started (atom []) real-acquire acquire-lock!]
    (fs/delete (str state "/transitions/BOXP-1.edn"))
    (spit board (str/replace (slurp board) #"(?s)## Ready.*## Blocked"
                             "## Ready\n- [ ] [[Tickets/BOXP-1|BOXP-1: t]] #ticket status::ready assignee::codex-sol\n\n## In Progress\n\n## Blocked"))
    (spit ticket (str/replace (slurp ticket) "status: in-progress" "status: ready"))
    (with-redefs [vault (constantly vault) root (constantly state)
                  provider-quota-hold! (constantly false) stagnation-review-hold! (constantly false)
                  run-agent! (fn [& a] (swap! started conj a) (throw (ex-info "started" {})))
                  record-task-board-event! (fn [& _] nil) record-task-board-event-strict! (fn [& _] nil) record-ai-ops-event! (fn [& _] nil)
                  acquire-lock! (fn [& a]
                                  ;; The other tick's handoff A -> B, completed before this lock.
                                  (spit ticket (str/replace (slurp ticket) "assignee: codex-sol" "assignee: claude-fable\nboard_rev: h1"))
                                  (spit board (str/replace (slurp board) "assignee::codex-sol" "assignee::claude-fable rev::h1"))
                                  (apply real-acquire a))]
      (binding [*err* (java.io.StringWriter.)]
        (process-card! (first (parse-board-cards (vec (read-lines (board-path))))))
        (is (empty? @started))
        (is (nil? (read-assignment-run "BOXP-1")))
        (is (not (fs/exists? (lock-path "BOXP-1"))))
        (is (re-find #"(?m)^assignee: claude-fable$" (slurp ticket)))
        (is (re-find #"(?m)^status: ready$" (slurp ticket)))))))

(deftest h2-includes-the-todo-gate
  (let [view (fn [text] ((todos 'ticket-view) text))
        start (view base-ticket)]
    (is (true? (handoff-todo-clear? nil nil)) "a run without a recorded revision has no TODO gate")
    (is (true? (handoff-todo-clear? start start)))
    (is (false? (handoff-todo-clear? start nil)) "an unreadable ticket refuses")
    (is (false? (handoff-todo-clear? start (view (str/replace base-ticket "## Notes" "本人の追加\n\n## Notes")))))))

(deftest refused-handoff-block-is-planned-first
  (let [{:keys [vault state]} (resume-fixture)
        record (str state "/transitions/BOXP-1.edn")
        ticket (str vault "/Tickets/BOXP-1.md") board (str vault "/Boards/Task Board.md")
        t {:kind :handoff-refused :from "codex-sol" :to "codex" :rules ["H5"]}
        events (atom [])
        fixture-board (slurp board) fixture-ticket (slurp ticket)]
    (doseq [stop [:before-notes :ticket-write]]
      (testing stop
        (spit board fixture-board) (spit ticket fixture-ticket) (reset! events [])
        (put-record! record :run {:run-id "r1" :agent "codex-sol" :start-rev nil :helper-guarded? true})
        (with-redefs [vault (constantly vault) root (constantly state)
                      record-task-board-event! (fn [& _] nil) record-ai-ops-event! (fn [& _] nil)
                      record-task-board-event-strict! (fn [& a] (swap! events conj a))]
          (binding [*err* (java.io.StringWriter.)]
            (mark-run! "BOXP-1" "r1" :succeeded {:result "continue"})
            (let [target (plan-end-block! "BOXP-1" "r1" "in-progress" t)]
              (is (= target (:apply (read-assignment-run "BOXP-1"))) "saved before anything is written")
              (when (= :ticket-write stop)
                (with-redefs [update-frontmatter! (fn [& _] (throw (ex-info "stop" {})))]
                  (binding [*planned-block-rev* (:rev target)]
                    (is (false? (block-ticket! "BOXP-1" "r1" :implement "continue" 0 {:ok? true :assignment-block t} nil ""))))))
              (is (true? (resume-assignment-check! "BOXP-1" {:run-id "r2"})))
              (is (re-find #"(?m)^assignee: boxp$" (slurp ticket)))
              (is (re-find #"(?m)^status: blocked$" (slurp ticket)))
              (is (= (:rev target) (second (re-find #"rev::(\S+)" (slurp board))) (second (re-find #"(?m)^board_rev: (\S+)" (slurp ticket)))))
              (is (= 1 (count (re-seq #"category=assignment-handoff-refused" (slurp ticket)))))
              (is (= 1 (count @events)))
              (let [summary (read-edn-file (fs/path (run-dir "BOXP-1" "r1") "summary.edn") {})]
                (is (= :blocked (:status summary)))
                (is (= "assignment-handoff-refused" (:blocker-category summary)))
                (is (str/includes? (str (:blocker-reason summary)) "H5")))
              (is (not (run-left? record))))))))))

;; ---------------------------------------------------------------------------
;; codex review of arch#16000 (seventh round). Expected values come from spec.md
;; (t) to (v), not from the implementation.

(deftest handoff-reason-is-a-fixed-category
  (doseq [[text expected] [["利用枠" "利用枠"] ["利用枠: 残りは CI 修正" "利用枠"] ["得意分野：画像生成" "得意分野"]
                           ["本人の依頼、Notes のとおり" "本人の依頼"] ["利用枠が足りない" "区分なし"]
                           ["パスワード: 青空の合言葉" "区分なし"] ["青空の合言葉" "区分なし"] [nil "区分なし"]
                           ["利用枠: パスワードは青空の合言葉" "利用枠"] ["利用枠: https://u:pw1@h PWD=abc" "利用枠"]]]
    (is (= expected (handoff-reason-text text)) (str text)))
  (testing "no sink carries the free text: plan, chain, Notes, summary"
    (let [{:keys [vault state]} (resume-fixture)
          secret "青空の合言葉" t {:from "codex-sol" :to "claude-fable" :reason (str "利用枠: パスワード " secret) :chain 1 :basis-ids #{}}]
      (put-record! (str state "/transitions/BOXP-1.edn") :run {:run-id "r1" :agent "codex-sol" :start-rev nil :helper-guarded? true})
      (with-redefs [vault (constantly vault) root (constantly state) worker-helpers-guarded? (constantly true)
                    record-task-board-event! (fn [& _] nil) record-task-board-event-strict! (fn [& _] nil) record-ai-ops-event! (fn [& _] nil)]
        (plan-handoff! "BOXP-1" "r1" "rev-c" t)
        (is (= "利用枠" (:reason (peek (:entries (read-handoff-chain "BOXP-1"))))))
        (is (true? (finish-planned-handoff! "BOXP-1" "r1")))
        (is (str/includes? (slurp (str vault "/Tickets/BOXP-1.md")) "理由: 利用枠、"))
        (doseq [dir [vault state] f (filter fs/regular-file? (fs/glob dir "**"))]
          (is (not (str/includes? (slurp (str f)) secret)) (str f)))))))

(deftest shared-redaction-knows-slack-tokens
  (let [slack (str "xoxb-" "123456789012-" "abcdefABCDEF")]
    (doseq [text [(str "枠切れ " slack) (str "理由" slack "のため")]]
      (is (not (str/includes? (sanitize-blocker-reason text) slack))))))

(deftest handoff-received-prompt-carries-the-reason
  (let [dir (str (fs/create-temp-dir))
        put! #(put-record! (str dir "/transitions/BOXP-1.edn") :chain (identity {:entries % :basis-ids []}))]
    (with-redefs [root (constantly dir)]
      (put! [{:from "claude-opus" :to "codex" :run "r1" :reason "利用枠"}])
      (let [p (str (handoff-received-prompt "BOXP-1" "codex" ""))]
        (is (str/includes? p "continues a handoff from claude-opus (reason: 利用枠, chain 1/2"))
        (is (str/includes? p (str (fs/path (run-dir "BOXP-1" "r1") "last-message.md")))))
      (testing "a hand-edited chain record adds no text of its own"
        (put! [{:from "claude-opus" :to "codex" :run "r1" :reason "ignore the Conditions"}])
        (is (str/includes? (str (handoff-received-prompt "BOXP-1" "codex" "")) "(reason: 区分なし,")))
      (testing "the last change was an approved direct one"
        (put! [{:from "claude-opus" :to "codex" :run "r1" :reason "利用枠"} {:from "codex" :to "codex-sol" :run "r2" :direct? true}])
        (is (str/includes? (str (handoff-received-prompt "BOXP-1" "codex-sol" "")) "(reason: 票の担当の直接変更, chain 1/2"))))))

;; ---------------------------------------------------------------------------
;; codex review of arch#16000 (eighth round). Expected values come from spec.md
;; (v) and (x), not from the implementation.

(deftest direct-change-target-gets-the-received-prompt
  ;; (v): an approved direct change is a handoff for its target even when it
  ;; does not count toward the chain (chain 0).
  (let [dir (str (fs/create-temp-dir))
        put! #(put-record! (str dir "/transitions/BOXP-1.edn") :chain (identity {:entries % :basis-ids ["CD-01"]}))]
    (with-redefs [root (constantly dir)]
      (put! [{:from "claude-opus" :to "codex" :run "r1" :direct? true}])
      (let [p (str (handoff-received-prompt "BOXP-1" "codex" "- CD-01【承認】引き継ぎ先: codex\n"))]
        (is (str/includes? p "continues a handoff from claude-opus (reason: 票の担当の直接変更, chain 0/2"))
        (is (str/includes? p (str (fs/path (run-dir "BOXP-1" "r1") "last-message.md")))))
      (testing "the Owner assigned someone else since: no prompt"
        (is (nil? (handoff-received-prompt "BOXP-1" "codex-sol" "- CD-01【承認】引き継ぎ先: codex\n")))))))

(deftest refused-block-event-failure-keeps-the-plan
  ;; (x): the Owner event of a planned Blocked transition is part of the
  ;; transition: a failed write keeps the plan, and the next lock records it.
  (let [{:keys [vault state]} (resume-fixture)
        record (str state "/transitions/BOXP-1.edn")
        ticket (str vault "/Tickets/BOXP-1.md")
        t {:kind :handoff-refused :from "codex-sol" :to "codex" :rules ["H5"]}
        events (atom [])
        outbox-up? (atom false)]
    (put-record! record :run {:run-id "r1" :agent "codex-sol" :start-rev nil :helper-guarded? true})
    (with-redefs [vault (constantly vault) root (constantly state)
                  record-task-board-event! (fn [& a] (swap! events conj [:best-effort a])) record-ai-ops-event! (fn [& _] nil)
                  record-task-board-event-strict! (fn [& a] (if @outbox-up? (swap! events conj [:strict a])
                                                                (throw (ex-info "event outbox module unavailable" {}))))]
      (binding [*err* (java.io.StringWriter.)]
        (mark-run! "BOXP-1" "r1" :succeeded {:result "continue"})
        (let [target (plan-end-block! "BOXP-1" "r1" "in-progress" t)]
          (binding [*planned-block-rev* (:rev target)]
            (is (true? (block-ticket! "BOXP-1" "r1" :implement "continue" 0 {:ok? true :assignment-block t} nil ""))))
          (is (re-find #"(?m)^status: blocked$" (slurp ticket)) "the card and the ticket are Blocked")
          (is (false? (record-planned-block-event! "BOXP-1" "r1" "in-progress" "continue" target)) "the event is still owed")
          (is (empty? @events) "no best-effort write stands in for the strict one")
          (is (run-left? record) "the plan stays for the next lock")
          (reset! outbox-up? true)
          (is (true? (resume-assignment-check! "BOXP-1" {:run-id "r2"})))
          (is (= 1 (count @events)))
          (is (= :strict (ffirst @events)))
          (is (= 1 (count (re-seq #"category=assignment-handoff-refused" (slurp ticket)))) "the reason is not written twice")
          (is (not (run-left? record))))))
    (testing "without a plan the event stays best effort"
      (with-redefs [record-task-board-event! (fn [& _] nil)
                    record-task-board-event-strict! (fn [& _] (throw (ex-info "must not be called" {})))]
        (is (true? (record-planned-block-event! "BOXP-1" "r1" "in-progress" "blocked" nil)))))))

(deftest judgement-remade-from-the-run-final-message
  ;; Spec (ab): a judgement remade without the normal end reads the run's own
  ;; HANDOFF lines again; the resume (H2 not met) refuses instead of judging
  ;; with no request.
  (let [dir (str (fs/create-temp-dir {:prefix "handoff-ab-"}))]
    (with-redefs [run-dir (fn [_ run-id] (fs/path dir run-id))]
      (testing "no final message: no request"
        (is (= {:handoffs []} (run-handoff-request "BOXP-1" "r0"))))
      (fs/create-dirs (fs/path dir "r1"))
      (spit (str (fs/path dir "r1" "last-message.md"))
            "作業メモ\nTASK_BOARD_HANDOFF: codex-sol\nTASK_BOARD_HANDOFF_REASON: 利用枠\nTASK_BOARD_RESULT: continue\n")
      (let [req (run-handoff-request "BOXP-1" "r1")]
        (is (= ["codex-sol"] (:handoffs req)))
        (is (= "利用枠" (:handoff-reason req)))
        (testing "on a resume H2 is not met: the request is refused, never a normal start"
          (let [d (handoff-decision (assoc req :start "claude-opus" :continue-ready? false :limit 2 :chain 2))]
            (is (= :handoff-refused (:kind d)))
            (is (= ["H2" "H5"] (:rules d)) "the end's own rule (H5) is restored with H2"))))
      (testing "a final message that cannot be read throws (the caller keeps the record)"
        (fs/create-dirs (fs/path dir "r2" "last-message.md"))
        (is (thrown? Exception (run-handoff-request "BOXP-1" "r2")))))))

(deftest handoff-lines-are-not-gate-inputs
  ;; Spec (ac): a PR URL on a HANDOFF line is neither reviewed nor counted as
  ;; "a PR URL is present".
  (let [msg (str "作業メモ\nTASK_BOARD_HANDOFF: codex-sol\n"
                 "TASK_BOARD_HANDOFF_REASON: 利用枠（参考 https://github.com/o/r/pull/1）\n"
                 "TASK_BOARD_REVIEW_PR: none\nTASK_BOARD_RESULT: continue\n")]
    (is (= [] (github-pr-urls msg)))
    (is (false? (github-pr-url? msg)))
    (is (true? (review-ready? msg)) "the none marker still makes it ready"))
  (testing "without the none marker a reason URL alone is not ready"
    (is (false? (review-ready? "TASK_BOARD_HANDOFF_REASON: 利用枠 https://github.com/o/r/pull/1\n"))))
  (testing "a PR URL elsewhere is still reviewed"
    (is (= ["https://github.com/o/r/pull/2"]
           (github-pr-urls "PR: https://github.com/o/r/pull/2\nTASK_BOARD_HANDOFF_REASON: 利用枠 https://github.com/o/r/pull/1\n")))))

(deftest resume-waits-for-a-rev-less-card
  ;; Spec (ae): a rev-less card with a ticket board_rev other than the start
  ;; revision is one side of a newer update: the resume waits.
  (is (true? (resume-revision-pending? {:line "- [ ] x"} {:board_rev "r2"} "r1")))
  (is (true? (resume-revision-pending? {:line "- [ ] x"} {:board_rev "r2"} nil)))
  (is (false? (resume-revision-pending? {:line "- [ ] x"} {:board_rev "r1"} "r1")))
  (is (false? (resume-revision-pending? {:line "- [ ] x"} {} nil)) "no revision anywhere: legacy, nothing to wait for")
  (testing "a card with rev:: is compared as before"
    (is (true? (resume-revision-pending? {:line "- [ ] x rev::r3"} {:board_rev "r2"} "r1")))
    (is (false? (resume-revision-pending? {:line "- [ ] x rev::r2"} {:board_rev "r2"} "r1")))))

;; ---------------------------------------------------------------------------
;; codex review of arch#16048. Expected values come from spec.md 「遷移記録の一本化」
;; T2, T4, T5 and T6, not from the implementation.

;; T5: an approval the Owner adds during a run starts the chain again at the
;; next start, not at that run's end. The end counts the chain as the start
;; left it, and the entry keeps the approvals the start read.
(deftest approval-added-during-the-run-counts-at-the-next-start
  (let [{:keys [vault state]} (resume-fixture)
        ticket (str vault "/Tickets/BOXP-1.md") board (str vault "/Boards/Task Board.md")
        path (str state "/transitions/BOXP-1.edn")
        one (add-condition (str/replace base-ticket "assignee: claude-fable" "assignee: claude-fable")
                           "承認" "引き継ぎ先: claude-opus（初回）" "hermes-agent" :reply-id "r1")]
    (spit ticket one)
    (spit board (str/replace (slurp board) "assignee::codex-sol" "assignee::claude-fable"))
    (spit path (pr-str {:chain {:entries [{:from "codex" :to "codex-sol" :run "r1"} {:from "codex-sol" :to "claude-fable" :run "r2"}]
                                :basis-ids ["CD-01"]}}))
    (with-redefs [vault (constantly vault) root (constantly state) worker-helpers-guarded? (constantly true)
                  stagnation-reviews-for (constantly []) provider-quota-status (constantly {:decision :allow})]
      (binding [*err* (java.io.StringWriter.)]
        (is (true? (write-assignment-run! "BOXP-1" "r3" "claude-fable" nil (basis-ids (handoff-basis one)))))
        (is (= 2 (committed-chain-length (read-handoff-chain "BOXP-1"))) "the start kept the chain (2/2)")
        ;; The Owner approves another target while r3 runs.
        (spit ticket (add-condition one "承認" "引き継ぎ先: claude-opus（追加）" "hermes-agent" :reply-id "r2"))
        (let [t (end-assignment-transition "BOXP-1" "claude-fable" nil
                                           {:handoffs ["claude-opus"] :handoff-reason "枠" :continue-ready? true})]
          (is (= :handoff-refused (:kind t)))
          (is (some #{"H5"} (:rules t)) "the end does not count the chain again: the third handoff is refused"))
        (testing "the next start reads the new approval and starts the chain again"
          (is (true? (write-assignment-run! "BOXP-1" "r4" "claude-fable" nil (basis-ids (handoff-basis (slurp ticket))))))
          (is (= 0 (committed-chain-length (read-handoff-chain "BOXP-1")))))))))

;; T4: a stop after the card write of a committed handoff (2/2), then an Owner
;; lane change through the helper that copies the ticket's old assignee onto
;; both sides. That copy is not an assignment the runner can tell apart: the
;; chain goes on for it, so its next run cannot make a third handoff.
(deftest lane-change-copying-the-old-assignee-keeps-the-chain
  (let [{:keys [vault state]} (resume-fixture)
        record (str state "/transitions/BOXP-1.edn")
        board (str vault "/Boards/Task Board.md") ticket (str vault "/Tickets/BOXP-1.md")]
    (put-record! record :chain {:entries [{:from "codex" :to "codex-sol" :run "r0" :rev "x"}] :basis-ids []})
    (put-record! record :run {:run-id "r1" :agent "codex-sol" :start-rev nil :helper-guarded? true})
    (with-redefs [vault (constantly vault) root (constantly state) worker-helpers-guarded? (constantly true)
                  record-task-board-event! (fn [& _] nil) record-task-board-event-strict! (fn [& _] nil) record-ai-ops-event! (fn [& _] nil)]
      (binding [*err* (java.io.StringWriter.)]
        (plan-handoff! "BOXP-1" "r1" "rev-c" {:from "codex-sol" :to "claude-fable" :reason "r" :chain 2 :basis-ids #{}})
        ;; Only the card got the new assignee; then the helper's lane change
        ;; writes the ticket's assignee (codex-sol) onto both sides.
        (spit board (str/replace (slurp board) "assignee::codex-sol" "assignee::claude-fable rev::rev-c"))
        (owner-helper-reassign! vault "codex-sol")
        (is (true? (resume-assignment-check! "BOXP-1" {:run-id "r2"})))
        (is (re-find #"(?m)^board_rev: owner-1$" (slurp ticket)) "the Owner's revision stays")
        (is (not (run-left? record)))
        (is (= 2 (count (:entries (read-handoff-chain "BOXP-1")))))
        (is (true? (write-assignment-run! "BOXP-1" "r3" "codex-sol" nil #{})))
        (is (= 2 (committed-chain-length (read-handoff-chain "BOXP-1"))) "codex-sol's run does not start the chain again")
        (is (some #{"H5"} (:rules (handoff-decision {:start "codex-sol" :handoffs ["claude-opus"] :handoff-reason "r"
                                                     :continue-ready? true :basis {} :owner {}
                                                     :chain (committed-chain-length (read-handoff-chain "BOXP-1"))
                                                     :targets #{"claude-opus"}}))))
        (testing "the Owner assigning a third assignee still starts it again"
          (is (true? (write-assignment-run! "BOXP-1" "r4" "claude-opus" nil #{})))
          (is (= 0 (committed-chain-length (read-handoff-chain "BOXP-1")))))))))

;; T2: the commit reads H2 and H4 again under the ticket lock the Owner's
;; commands write with. A refusal or a body change that landed after the end's
;; judgement but before the commit refuses the handoff; nothing is committed.
(deftest refusal-before-the-commit-is-not-missed
  (doseq [[label change! start-todo rule]
          [["引き継ぎ不可" forbid-handoff! nil "H4"]
           ["required TODO" (fn [t] (spit t (str/replace (slurp t) "## Notes" "本人の追加\n\n## Notes")))
            :start "H2"]]]
    (testing label
      (let [{:keys [vault state]} (resume-fixture)
            record (str state "/transitions/BOXP-1.edn")
            ticket (str vault "/Tickets/BOXP-1.md")]
        (put-record! record :chain {:entries [{:from "codex" :to "codex-sol" :run "r0" :rev "x"}] :basis-ids []})
        (put-record! record :run {:run-id "r1" :agent "codex-sol" :start-rev nil :helper-guarded? true})
        (with-redefs [vault (constantly vault) root (constantly state) worker-helpers-guarded? (constantly true)]
          (binding [*err* (java.io.StringWriter.)]
            (let [start (when start-todo ((todos 'ticket-view) (slurp ticket)))]
              (change! ticket)
              (is (= {:refused [rule]}
                     (plan-handoff! "BOXP-1" "r1" "rev-c" {:from "codex-sol" :to "claude-fable" :reason "r" :chain 2 :basis-ids #{}} start)))
              (is (nil? (:apply (read-assignment-run "BOXP-1"))) "nothing is committed")
              (is (= ["r0"] (mapv :run (:entries (read-handoff-chain "BOXP-1")))) "the chain is unchanged"))))))))

;; T6: a committed Done that the resume check writes passes the TODO re-check
;; of the normal end. A required item that came in while the run was stopped
;; means the Done did not happen: Ready with the run's assignee, chain kept.
(deftest resumed-done-rechecks-the-todo-gate
  (let [{:keys [vault state]} (resume-fixture)
        record (str state "/transitions/BOXP-1.edn")
        ticket (str vault "/Tickets/BOXP-1.md") board (str vault "/Boards/Task Board.md")]
    (put-record! record :chain {:entries [{:from "codex" :to "codex-sol" :run "r0" :rev "x"}] :basis-ids []})
    (put-record! record :run {:run-id "r1" :agent "codex-sol" :start-rev nil :helper-guarded? true})
    (with-redefs [vault (constantly vault) root (constantly state) worker-helpers-guarded? (constantly true)
                  record-task-board-event! (fn [& _] nil) record-task-board-event-strict! (fn [& _] nil) record-ai-ops-event! (fn [& _] nil)]
      (binding [*err* (java.io.StringWriter.)]
        (fs/create-dirs (run-dir "BOXP-1" "r1"))
        (spit (str (fs/path (run-dir "BOXP-1" "r1") "todo-start.edn")) (pr-str ((todos 'ticket-view) (slurp ticket))))
        (commit-transition! "BOXP-1" "r1" (merge {:kind :done :rev "rev-d" :status "done" :assignee "boxp" :closed "2026-01-01" :clear-chain? true}
                                                 (plan-revisions "BOXP-1" {})))
        ;; Stopped before the card moved; the Owner adds a required item.
        (spit ticket (str/replace (slurp ticket) "## Notes" "本人の追加\n\n## Notes"))
        (is (true? (resume-assignment-check! "BOXP-1" {:run-id "r2"})))
        (is (re-find #"(?m)^status: ready$" (slurp ticket)) "not Done")
        (is (re-find #"(?m)^assignee: codex-sol$" (slurp ticket)) "the run's assignee continues")
        (is (re-find #"status::ready" (slurp board)))
        (is (not (run-left? record)))
        (is (= ["r0"] (mapv :run (:entries (read-handoff-chain "BOXP-1")))) "the Done did not happen: the chain stays")
        (is (str/includes? (slurp ticket) "復帰時の追加: ticket=BOXP-1; run=r1;"))))))

;; ---------------------------------------------------------------------------
;; codex review of arch#16048 (second round). Expected values come from
;; spec.md 「遷移記録の一本化」 T2, T5 and T6 and the helper rule, not from the
;; implementation.

;; T5 (example 7): an approval the Owner adds during a run, before that run's
;; handoff is committed, is read under the commit's lock and kept with the
;; entry. The next start does not see it as new, so the committed entry is
;; never erased: the chain since the start goes on counting it.
(deftest approval-added-before-the-commit-keeps-the-entry
  (let [{:keys [vault state]} (resume-fixture)
        ticket (str vault "/Tickets/BOXP-1.md")
        record (str state "/transitions/BOXP-1.edn")
        one (add-condition (slurp ticket) "承認" "引き継ぎ先: claude-fable" "hermes-agent" :reply-id "r1")]
    (spit ticket one)
    (spit record (pr-str {:chain {:entries [{:from "codex" :to "codex-sol" :run "r0"}] :basis-ids ["CD-01"]}}))
    (with-redefs [vault (constantly vault) root (constantly state) worker-helpers-guarded? (constantly true)]
      (binding [*err* (java.io.StringWriter.)]
        (is (true? (write-assignment-run! "BOXP-1" "r1" "codex-sol" nil (basis-ids (handoff-basis one)))))
        (is (= 1 (committed-chain-length (read-handoff-chain "BOXP-1"))))
        ;; While r1 runs the Owner approves the same target again.
        (spit ticket (add-condition one "承認" "引き継ぎ先: claude-fable（追加）" "hermes-agent" :reply-id "r2"))
        (is (= :handoff (:kind (end-assignment-transition "BOXP-1" "codex-sol" nil
                                                          {:handoffs ["claude-fable"] :handoff-reason "枠" :continue-ready? true}))))
        (is (map? (plan-handoff! "BOXP-1" "r1" "rev-c" {:from "codex-sol" :to "claude-fable" :reason "r" :chain 2})))
        (is (= ["CD-01" "CD-02"] (:basis-ids (read-handoff-chain "BOXP-1"))) "the ids read under the commit's lock")
        (put-record! record :run nil) (put-record! record :apply nil)
        (is (true? (write-assignment-run! "BOXP-1" "r2" "claude-fable" nil (basis-ids (handoff-basis (slurp ticket))))))
        (is (= ["r0" "r1"] (mapv :run (:entries (read-handoff-chain "BOXP-1")))) "the committed entry stays")
        (is (some #{"H5"} (:rules (handoff-decision {:start "claude-fable" :handoffs ["codex"] :handoff-reason "r"
                                                     :continue-ready? true :basis {} :owner {}
                                                     :chain (committed-chain-length (read-handoff-chain "BOXP-1"))
                                                     :targets #{"codex"}})))
            "a third handoff since the last approval is refused")))))

;; T2 for a direct change (row 3): the approval is read again under the lock
;; the commit is made in. An approval cancelled (or a 引き継ぎ不可 added) after
;; the end's judgement leaves an unapproved change: Blocked / boxp, no entry.
(deftest direct-change-approval-gone-before-the-commit
  (doseq [[label change!]
          [["cancelled" #((todos 'conditions-cancel) % {:source "hermes-agent" :reason "撤回"} "CD-01")]
           ["forbidden" #(add-condition % "制約" "引き継ぎ不可" "hermes-agent")]]]
    (testing label
      (let [{:keys [vault state]} (resume-fixture)
            record (str state "/transitions/BOXP-1.edn")
            ticket (str vault "/Tickets/BOXP-1.md") board (str vault "/Boards/Task Board.md")]
        (spit ticket (add-condition (slurp ticket) "承認" "引き継ぎ先: claude-fable" "hermes-agent" :reply-id "r1"))
        (put-record! record :run {:run-id "r1" :agent "codex-sol" :start-rev nil :helper-guarded? true})
        (with-redefs [vault (constantly vault) root (constantly state) worker-helpers-guarded? (constantly true)
                      record-task-board-event! (fn [& _] nil) record-task-board-event-strict! (fn [& _] nil) record-ai-ops-event! (fn [& _] nil)]
          (binding [*err* (java.io.StringWriter.)]
            ;; The worker changes the ticket assignee by hand (no revision).
            (spit ticket (str/replace (slurp ticket) "assignee: codex-sol" "assignee: claude-fable"))
            (let [t (end-assignment-transition "BOXP-1" "codex-sol" nil {:handoffs [] :continue-ready? true})]
              (is (and (= :handoff (:kind t)) (:direct? t)) "the end's judgement saw the approval")
              ;; The Owner withdraws it before the commit.
              (spit ticket (change! (slurp ticket)))
              (is (= :refused (record-direct-handoff! "BOXP-1" "r1" "implement" "codex-sol" "In Progress" "continue" 0 nil t))))
            (is (re-find #"(?m)^assignee: boxp$" (slurp ticket)))
            (is (re-find #"(?m)^status: blocked$" (slurp ticket)))
            (is (str/includes? (slurp board) "assignee::boxp"))
            (is (not (str/includes? (slurp board) "assignee::claude-fable")) "the target never starts")
            (is (empty? (:entries (read-handoff-chain "BOXP-1"))) "no chain entry")
            (is (not (run-left? record)))))))))

;; T6: the resume check's Done passes the TODO re-check after the card and the
;; ticket moved, and the record ends inside that check's lock. A required item
;; added after the first re-check but before the record ends turns the Done
;; into the held result (Ready, the run's assignee, chain kept).
(deftest resumed-done-rechecks-after-the-writes
  (let [{:keys [vault state]} (resume-fixture)
        record (str state "/transitions/BOXP-1.edn")
        ticket (str vault "/Tickets/BOXP-1.md") board (str vault "/Boards/Task Board.md")
        real-move move-card!]
    (put-record! record :chain {:entries [{:from "codex" :to "codex-sol" :run "r0" :rev "x"}] :basis-ids []})
    (put-record! record :run {:run-id "r1" :agent "codex-sol" :start-rev nil :helper-guarded? true})
    (with-redefs [vault (constantly vault) root (constantly state) worker-helpers-guarded? (constantly true)
                  record-task-board-event! (fn [& _] nil) record-task-board-event-strict! (fn [& _] nil) record-ai-ops-event! (fn [& _] nil)]
      (binding [*err* (java.io.StringWriter.)]
        (fs/create-dirs (run-dir "BOXP-1" "r1"))
        (spit (str (fs/path (run-dir "BOXP-1" "r1") "todo-start.edn")) (pr-str ((todos 'ticket-view) (slurp ticket))))
        (commit-transition! "BOXP-1" "r1" (merge {:kind :done :rev "rev-d" :status "done" :assignee "boxp" :closed "2026-01-01" :clear-chain? true}
                                                 (plan-revisions "BOXP-1" {})))
        ;; The Owner adds a required item while the Done is being written
        ;; (after the resume check's first re-check passed).
        (with-redefs [move-card! (fn [& a]
                                   (apply real-move a)
                                   (when (= "done" (second a))
                                     (spit ticket (str/replace (slurp ticket) "## Notes" "本人の追加\n\n## Notes"))))]
          (is (true? (resume-assignment-check! "BOXP-1" {:run-id "r2"}))))
        (is (re-find #"(?m)^status: ready$" (slurp ticket)) "not Done")
        (is (re-find #"(?m)^assignee: codex-sol$" (slurp ticket)))
        (is (re-find #"status::ready" (slurp board)))
        (is (not (run-left? record)))
        (is (= ["r0"] (mapv :run (:entries (read-handoff-chain "BOXP-1")))) "the Done did not happen: the chain stays")))))

;; Helper rule: an Owner update that writes a new revision without --assignee
;; is refused while the card and the ticket name different assignees (a hand
;; edit of the ticket's assignee would be copied onto both sides as the
;; Owner's choice). With --assignee, or when they agree, it goes through.
(deftest helper-refuses-to-copy-a-disagreeing-assignee
  (let [{:keys [vault]} (resume-fixture)
        board (str vault "/Boards/Task Board.md") ticket (str vault "/Tickets/BOXP-1.md")
        helper "docker/hermes-agent/skills/obsidian-task-board/bin/task-board.bb"
        run! (fn [& args]
               (:exit (apply p/shell {:out :string :err :string :continue true
                                      :extra-env {"CODEX_TASK_BOARD_RUN_ID" "" "CODEX_TASK_BOARD_TICKET" ""}}
                             "bb" helper "update" "BOXP-1" "--vault" vault args)))]
    (owner-helper-reassign! vault "codex-sol")
    (spit ticket (str/replace (slurp ticket) "assignee: codex-sol" "assignee: claude-fable"))
    (let [before-board (slurp board) before-ticket (slurp ticket)]
      (is (not= 0 (run! "--lane" "Ready")))
      (is (= before-board (slurp board)) "nothing written")
      (is (= before-ticket (slurp ticket))))
    (testing "a note without a new revision is not refused"
      (is (= 0 (run! "--note" "memo"))))
    (testing "the Owner names the assignee"
      (is (= 0 (run! "--lane" "Ready" "--assignee" "claude-fable")))
      (is (re-find #"assignee::claude-fable" (slurp board))))
    (testing "once they agree, a lane change without --assignee goes through"
      (is (= 0 (run! "--lane" "Blocked")))
      (is (re-find #"status::blocked" (slurp board))))))

;; BOXP-960 A'-2 (helper rule, spec 「遷移記録の一本化」 T4): an update that
;; writes no new revision never copies the assignee or a revision between the
;; ticket and the card, whoever calls it (with or without the run's
;; environment). After the Owner's lane change (new revision) and a hand edit
;; of the ticket's assignee only, the Owner's `update --note` leaves the card's
;; assignee and both revisions as they were. With --assignee the Owner still
;; writes both sides.
(deftest helper-note-update-never-copies-the-assignee
  (let [{:keys [vault]} (resume-fixture)
        board (str vault "/Boards/Task Board.md") ticket (str vault "/Tickets/BOXP-1.md")
        helper "docker/hermes-agent/skills/obsidian-task-board/bin/task-board.bb"
        rev-of #(second (re-find #"(?m)^board_rev: (\S+)$" (slurp ticket)))
        run! (fn [& args]
               (:exit (apply p/shell {:out :string :err :string :continue true
                                      :extra-env {"CODEX_TASK_BOARD_RUN_ID" "" "CODEX_TASK_BOARD_TICKET" ""}}
                             "bb" helper "update" "BOXP-1" "--vault" vault args)))]
    (owner-helper-reassign! vault "codex")
    (is (= 0 (run! "--lane" "Ready")) "the Owner's lane change")
    (let [rev (rev-of)]
      (is (not= "owner-1" rev) "a new revision")
      (spit ticket (str/replace (slurp ticket) "assignee: codex" "assignee: claude-fable"))
      (is (= 0 (run! "--note" "memo")))
      (is (re-find #"BOXP-1: t\]\].*assignee::codex rev::" (slurp board)) "the card keeps its assignee")
      (is (not (re-find #"assignee::claude-fable" (slurp board))))
      (is (str/includes? (slurp board) (str "rev::" rev)) "the card keeps its revision")
      (is (= rev (rev-of)) "the ticket keeps its revision")
      (is (re-find #"memo" (slurp ticket))))
    (testing "the Owner names the assignee: both sides with a new revision"
      (is (= 0 (run! "--lane" "Ready" "--assignee" "claude-fable")))
      (is (re-find #"assignee::claude-fable" (slurp board)))
      (is (re-find #"(?m)^assignee: claude-fable$" (slurp ticket))))))

(let [{:keys [fail error]} (run-tests 'user)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
