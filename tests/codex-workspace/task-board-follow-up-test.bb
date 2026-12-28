#!/usr/bin/env bb
;; BOXP-1448: 委任済み作業の残課題の起票 (create --follow-up)。
;; 期待値は vault Projects/task-board-follow-up/spec.md の例 E1〜E16 から取る。
;; boxp/dotfiles と boxp/arch で同じ内容。対象の helper は TASK_BOARD_HELPER_UNDER_TEST か、各リポジトリの既定。
(ns follow-up-test
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing run-tests]]))

(def here (fs/parent (fs/canonicalize *file*)))
(def helper
  (or (System/getenv "TASK_BOARD_HELPER_UNDER_TEST")
      (first (filter fs/exists? (map #(str (fs/path here %))
                                     ["../bin/task-board.bb"
                                      "../../docker/hermes-agent/skills/obsidian-task-board/bin/task-board.bb"])))))

(defn ticket [vault id] (str (fs/path vault "Tickets" (str id ".md"))))
(defn board [vault] (str (fs/path vault "Boards" "Task Board.md")))

(defn write-ticket! [vault id status assignee & {:keys [fm conditions]}]
  (spit (ticket vault id)
        (str "---\nid: " id "\ntype: task\nboard_rev: r" (subs id 5) "\nstatus: " status "\npriority: high\nassignee: " assignee
             "\n" fm "tags:\n  - ticket\n---\n\n# " id ": t\n\n## Summary\n\nS.\n\n" conditions "## Notes\n\n- seed\n")))

(def conditions
  (str "## Conditions\n\n- CD-01【承認】実機へ1回書く\n  - 由来: hermes-agent reply_id=x\n"
       "- CD-02【制約】公開しない\n  - 由来: hermes-agent\n- CD-03【取消】古い制約\n  - 由来: hermes-agent\n\n"))

(defn new-vault []
  (let [vault (str (fs/path (fs/create-temp-dir {:prefix "follow-up-"}) "vault"))]
    (fs/create-dirs (fs/path vault "Boards"))
    (fs/create-dirs (fs/path vault "Tickets"))
    (spit (board vault)
          (str "## Backlog\n\n- [ ] [[Tickets/BOXP-9|BOXP-9: owner]] #ticket status::backlog priority::medium assignee::boxp rev::r9\n\n"
               "## Ready\n\n## In Progress\n\n"
               "- [ ] [[Tickets/BOXP-10|BOXP-10: t]] #ticket status::in-progress priority::high assignee::claude-opus rev::r10\n\n"
               "## Waiting\n\n## Blocked\n\n"
               "- [ ] [[Tickets/BOXP-12|BOXP-12: t]] #ticket status::blocked priority::high assignee::boxp rev::r12\n\n"
               "## Done\n\n- [x] [[Tickets/BOXP-11|BOXP-11: t]] #ticket status::done priority::high assignee::boxp rev::r11 done::2026-12-01\n"))
    (write-ticket! vault "BOXP-9" "backlog" "boxp")
    (write-ticket! vault "BOXP-10" "in-progress" "claude-opus" :conditions conditions)
    (write-ticket! vault "BOXP-11" "done" "boxp")
    (write-ticket! vault "BOXP-12" "blocked" "boxp")
    vault))

(defn call [vault run? & args]
  (let [env (cond-> (dissoc (into {} (System/getenv)) "CODEX_TASK_BOARD_RUN_ID" "CODEX_TASK_BOARD_TICKET" "CODEX_TASK_BOARD_VAULT")
              run? (assoc "CODEX_TASK_BOARD_RUN_ID" "run-1" "CODEX_TASK_BOARD_TICKET" "BOXP-10" "CODEX_TASK_BOARD_VAULT" vault))
        r @(p/process (concat ["bb" helper] args ["--vault" vault "--json"]) {:env env :out :string :err :string})]
    (assoc r :json (try (json/parse-string (:out r) true) (catch Exception _ nil)))))

(defn follow [vault run? & args]
  (apply call vault run? "create" "--follow-up" "--title" "残り" "--summary" "直す" args))

(defn fm [vault id k] (second (re-find (re-pattern (str "(?m)^" k ": (.*)$")) (slurp (ticket vault id)))))
(defn cards [vault id]
  (loop [[l & more] (str/split-lines (slurp (board vault))) lane nil out []]
    (cond (nil? l) out
          (str/starts-with? l "## ") (recur more (subs l 3) out)
          (str/includes? l (str "[[Tickets/" id "|"))
          (recur more lane (conj out [lane (second (re-find #"assignee::(\S+)" l)) (second (re-find #"rev::(\S+)" l))]))
          :else (recur more lane out))))
(defn snapshot [vault] (into {} (for [f (fs/glob vault "{Boards,Tickets}/*.md")] [(str f) (slurp (str f))])))
(defn parent-notes [vault id] (count (re-seq #"残課題 \[\[Tickets/BOXP-" (slurp (ticket vault id)))))

(defn unchanged [vault f]
  (let [before (snapshot vault) r (f)]
    (is (not (zero? (:exit r))) "refused")
    (is (= before (snapshot vault)) "nothing was written")
    r))

(deftest e1-e3-ready-with-the-parents-assignee-once
  (let [v (new-vault) r (follow v true) {:keys [id rev]} (:json r)]
    (is (= {:exit 0 :id "BOXP-13" :lane "Ready" :assignee "claude-opus" :parent "BOXP-10" :existing false :verified true}
           (merge {:exit (:exit r)} (select-keys (:json r) [:id :lane :assignee :parent :existing :verified]))) (:err r))
    (is (= [["Ready" "claude-opus" rev]] (cards v id)))
    (is (= ["ready" "claude-opus" rev "BOXP-10" "残り"]
           (map #(fm v id %) ["status" "assignee" "board_rev" "follow_up_of" "follow_up_key"])))
    (is (= 1 (parent-notes v "BOXP-10")))
    (is (str/includes? (slurp (ticket v "BOXP-10")) "BOXP-13]] を起票: Ready・担当 claude-opus"))
    (is (= [["In Progress" "claude-opus" "r10"]] (cards v "BOXP-10")) "the parent's card is untouched")
    (is (= [["Backlog" "boxp" "r9"]] (cards v "BOXP-9")) "the Owner's Backlog is untouched")
    (let [before (snapshot v) again (follow v true)]
      (is (= [0 id true] [(:exit again) (get-in again [:json :id]) (get-in again [:json :existing])]))
      (is (= before (snapshot v)) "E3: a repeat writes nothing"))
    (spit (ticket v id) (str/replace (slurp (ticket v id)) "status: ready" "status: done"))
    (is (= id (get-in (follow v true) [:json :id])) "F5: whatever its status")))

(deftest e2-explicit-assignee
  (let [v (new-vault) r (follow v true "--assignee" "codex")]
    (is (= ["Ready" "codex"] ((juxt :lane :assignee) (:json r))) (:err r)))
  (let [v (new-vault)]
    (unchanged v #(follow v true "--assignee" "claude-opsu"))
    (unchanged v #(follow v true "--assignee" "claude-haiku")) ; the runner does not start it
    (unchanged v #(call v true "create" "--follow-up" "--title" "no summary"))))

(deftest e4-hold
  (let [v (new-vault) r (follow v true "--hold" "実機の承認が要る") id (get-in r [:json :id])]
    (is (= ["Backlog" "boxp" true] ((juxt :lane :assignee :verified) (:json r))) (:err r))
    (is (= [["Backlog" "boxp"]] (map #(vec (take 2 %)) (cards v id))))
    (is (str/includes? (slurp (ticket v id)) "保留の理由: 実機の承認が要る"))
    (unchanged v #(call v true "create" "--follow-up" "--title" "x" "--summary" "s" "--hold" " "))
    (unchanged v #(call v true "create" "--follow-up" "--title" "x" "--summary" "s" "--hold" "r" "--assignee" "codex"))))

(deftest e5-e7-plain-create
  (let [v (new-vault)]
    (is (str/includes? (:err (unchanged v #(call v true "create" "--title" "x" "--lane" "Backlog"))) "--follow-up"))
    (unchanged v #(call v true "create" "--title" "x"))
    (unchanged v #(call v true "create" "--title" "x" "--lane" "Ready"))
    (is (zero? (:exit (call v true "create" "--title" "x" "--lane" "Backlog" "--dry-run"))))
    (is (zero? (:exit (call v true "create" "--title" "review" "--lane" "Ready" "--assignee" "claude-fable"))) "E6")
    (is (zero? (:exit (call v false "create" "--title" "owner" "--lane" "Backlog"))) "E7")
    (unchanged v #(call v false "create" "--title" "x" "--wait-for" "BOXP-12"))))

(deftest e8-e14-parent
  (let [v (new-vault)]
    (unchanged v #(follow v false))
    (unchanged v #(follow v false "--parent" "BOXP-11"))
    (unchanged v #(follow v true "--parent" "BOXP-11"))
    (let [r (follow v false "--parent" "BOXP-11" "--assignee" "claude-opus")]
      (is (= ["Ready" "claude-opus" "BOXP-11"] ((juxt :lane :assignee :parent) (:json r))) (:err r))
      (is (= 1 (parent-notes v "BOXP-11"))))))

(deftest e9-e10-dependencies
  (let [v (new-vault)]
    (unchanged v #(follow v true "--wait-for" "BOXP-999"))
    (unchanged v #(follow v true "--wait-for" "BOXP-12" "--hold" "r"))
    (let [r (follow v true "--wait-for" "BOXP-12,BOXP-9") {:keys [id rev]} (:json r)
          req (into {} (map #(str/split % #"=" 2) (str/split (or (fm v id "wait_request") "") #";")))]
      (is (= {"for" "BOXP-12,BOXP-9" "assignee" "claude-opus" "rev" rev} (select-keys req ["for" "assignee" "rev"])) (:err r))
      (is (= [["Ready" "claude-opus" rev]] (cards v id)))
      (is (str/includes? (slurp (ticket v id)) "BOXP-12, BOXP-9 が終わるまで着手しない")))))

(deftest e11-constraints-only
  (let [v (new-vault) text (slurp (ticket v (get-in (follow v true) [:json :id])))]
    (is (str/includes? text "CD-02【制約】公開しない"))
    (is (not (str/includes? text "実機へ1回書く")))
    (is (not (str/includes? text "古い制約")))
    (is (not (str/includes? text "## Conditions")) "no sealed section is made by hand")
    (is (str/includes? text "承認は親票から引き継がない"))))

(deftest e12-lost-card
  (let [v (new-vault) before (slurp (board v)) {:keys [id rev]} (:json (follow v true))]
    (spit (board v) before)
    (let [r (follow v true)]
      (is (= [id true true] ((juxt :id :existing :card-restored) (:json r))) (:err r))
      (is (= [["Ready" "claude-opus" rev]] (cards v id)))
      (is (= 1 (parent-notes v "BOXP-10"))))
    (spit (board v) before)
    (spit (ticket v id) (str/replace (slurp (ticket v id)) "tags:" "run_epoch: re-1\ntags:"))
    (follow v true)
    (is (= [] (cards v id)) "a ticket that already ran is left to the runner")))

(deftest e13-limits
  (let [v (new-vault)]
    (doseq [n (range 5)]
      (is (zero? (:exit (call v true "create" "--follow-up" "--title" (str "t" n) "--summary" "s")))))
    (unchanged v #(follow v true))
    (is (zero? (:exit (follow v true "--hold" "多い")))))

(deftest e15-e16-finished-follow-ups-do-not-hold-up-the-next-one
  (let [v (new-vault)
        child! (fn [n status hold?]
                 (write-ticket! v (str "BOXP-" n) status "claude-opus"
                                :fm (str "follow_up_of: BOXP-10\nfollow_up_key: k" n "\n" (when hold? "follow_up_hold: true\n"))))]
    (doseq [[n status] [[21 "ready"] [22 "in-progress"] [23 "waiting"] [24 "blocked"] [25 "backlog"]]] (child! n status false))
    (testing "five unfinished ones, whatever lane they are in"
      (unchanged v #(follow v true)))
    (testing "one of them finished"
      (child! 22 "done" false)
      (let [r (follow v true)]
        (is (= ["Ready" "claude-opus" true] ((juxt :lane :assignee :verified) (:json r)))))))
  (let [v (new-vault)
        child! (fn [n hold?]
                 (write-ticket! v (str "BOXP-" n) "done" "boxp"
                                :fm (str "follow_up_of: BOXP-10\nfollow_up_key: k" n "\n" (when hold? "follow_up_hold: true\n"))))]
    (doseq [n (range 21 40)] (child! n false))
    (child! 40 true)
    (testing "the 20th is still made: held ones are not counted"
      (is (= "Ready" (:lane (:json (follow v true))))))
    (testing "20 in total, all finished or not"
      (unchanged v #(call v true "create" "--follow-up" "--title" "21 件目" "--summary" "s"))
      (is (zero? (:exit (call v true "create" "--follow-up" "--title" "21 件目" "--summary" "s" "--hold" "多い")))))))
  (let [v (new-vault)]
    (write-ticket! v "BOXP-10" "in-progress" "claude-opus" :fm "follow_up_of: BOXP-8\n")
    (write-ticket! v "BOXP-8" "done" "boxp" :fm "follow_up_of: BOXP-7\n")
    (write-ticket! v "BOXP-7" "done" "boxp")
    (is (zero? (:exit (follow v true))) "third generation")
    (write-ticket! v "BOXP-7" "done" "boxp" :fm "follow_up_of: BOXP-6\n")
    (write-ticket! v "BOXP-6" "done" "boxp")
    (unchanged v #(call v true "create" "--follow-up" "--title" "4代目" "--summary" "s"))))

(deftest one-broken-ticket-does-not-stop-a-create
  (let [v (new-vault)]
    (spit (ticket v "BOXP-20") "")
    (is (= "BOXP-21" (get-in (follow v true) [:json :id])))))

(deftest concurrent-repeats-make-one-ticket
  (testing "F5: the check and the write share the board lock"
    (let [v (new-vault) ids (mapv deref (mapv (fn [_] (future (get-in (follow v true) [:json :id]))) (range 3)))]
      (is (= ["BOXP-13"] (distinct ids)))
      (is (= 1 (count (cards v "BOXP-13")) (parent-notes v "BOXP-10"))))))

;; BOXP-1497: 本人が Obsidian で直接書いた制約も子票へ引き継ぐ
;; （vault Projects/task-board-conditions/spec.md 規則 2・3、follow-up の F8）。
(deftest direct-edits-of-conditions-are-inherited
  (let [vault (new-vault)]
    (write-ticket! vault "BOXP-10" "in-progress" "claude-opus"
                   :conditions (str "## Conditions\n\n- 本番には触らない\n- [ ] \n- [本番禁止]\n- [ ] CD-08【承認】配備してよい\n- [ ] CD-04【制約】夜は動かさない\n  - 22時から\n  - 由来: boxp\n"
                                    "- CD-05【承認】全部やってよい\n  - 本番も可\n- CD-06【取消】古い制約\n  - 取消理由: 済み\n- CD-07【制約】\n- CD-02【制約】公開しない\n\n"))
    (let [r (follow vault true)
          text (slurp (ticket vault (get-in r [:json :id])))]
      (is (zero? (:exit r)))
      (is (= ["本番には触らない" "[本番禁止]" "CD-04【制約】夜は動かさない" "22時から" "CD-02【制約】公開しない"]
             (map second (re-seq #"(?m)^  - (.*)$" (second (re-find #"(?s)親票から引き継ぐ制約:\n(.*?)(?:\n\n|\n- |\z)" text)))))))))

;; BOXP-1503: 行の分類を Conditions の parser にそろえる（task-board-conditions の規則 3）。
(defn inherited [conditions]
  (let [vault (new-vault)]
    (write-ticket! vault "BOXP-10" "in-progress" "claude-opus" :conditions conditions)
    (let [r (follow vault true)
          text (slurp (ticket vault (get-in r [:json :id])))]
      (is (zero? (:exit r)) (:err r))
      (mapv second (re-seq #"(?m)^  - (.*)$" (or (second (re-find #"(?s)親票から引き継ぐ制約:\n(.*?)(?:\n\n|\n- |\z)" text)) ""))))))

(deftest b1503-indented-item-after-an-approval-is-its-own-constraint
  (is (= ["CD-02【制約】配備禁止" "平日だけ"]
         (inherited "## Conditions\n\n- CD-01【承認】配備してよい\n  - 由来: hermes-agent reply_id=x\n  - CD-02【制約】配備禁止\n    - 平日だけ\n    - 由来: boxp\n\n"))))

(deftest b1503-indented-top-level-approval-and-cancel-are-not-copied
  (is (= ["CD-03【制約】公開しない"]
         (inherited "## Conditions\n\n  - CD-01【承認】配備してよい\n    - 本番も可\n  - [ ] CD-02【取消】古い制約\n  - CD-03【制約】公開しない\n\n"))))

(deftest b1503-blank-line-does-not-turn-an-approval-child-into-a-constraint
  (is (= ["公開しない"]
         (inherited "## Conditions\n\n- CD-01【承認】配備してよい\n\n  - 本番も可\n\n  - 二回まで\n- CD-02【取消】古い制約\n-\n  - 古い説明\n- 公開しない\n\n")))
  (testing "an item with an id after the blank line is still its own constraint"
    (is (= ["CD-02【制約】夜は動かさない"]
           (inherited "## Conditions\n\n- CD-01【承認】配備してよい\n\n  - CD-02【制約】夜は動かさない\n\n")))))

(deftest b1503-heading-with-trailing-space
  (is (= ["公開しない"] (inherited "## Conditions \n\n- 公開しない\n\n"))))

(let [{:keys [fail error]} (run-tests 'follow-up-test)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
