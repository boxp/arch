#!/usr/bin/env bb
;; BOXP-883 S1: the Hermes Task Board helper reads the Waiting lane.
;; 期待値は vault Projects/task-board-waiting-lane/spec.md 7 章（helper・表示）から取る:
;; Waiting を読める・list に出す。update --lane Waiting と create --lane Waiting は拒否し
;; wait-reserve を案内する（記録なしの Waiting を作らせない）。Waiting からの移動は許可。
(ns task-board-waiting-helper-test
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing run-tests]]))

(def root (-> (io/file *file*) .getParentFile .getParentFile .getParent))
(def helper (str root "/docker/hermes-agent/skills/obsidian-task-board/bin/task-board.bb"))

(def waiting-card
  "- [ ] [[Tickets/BOXP-1|BOXP-1: t]] #ticket status::waiting priority::medium assignee::claude-opus rev::r1 wait::2026-12-02T00:05Z")

(def board-content
  (str "---\n\nkanban-plugin: board\n\n---\n\n## Backlog\n\n## Ready\n\n"
       "- [ ] [[Tickets/BOXP-2|BOXP-2: ready]] #ticket status::ready priority::medium assignee::codex\n\n"
       "## In Progress\n\n## Waiting\n\n" waiting-card "\n\n## Blocked\n\n## Done\n\n"))

(defn ticket-content [id status assignee rev]
  (str "---\nid: " id "\ntype: task\nboard_rev: " rev "\nstatus: " status "\npriority: medium\nassignee: " assignee
       "\ntags:\n  - ticket\n---\n\n# " id ": t\n\n## Summary\n\nS.\n\n## Notes\n\n- seed\n"))

(defn new-vault []
  (let [vault (fs/path (fs/create-temp-dir {:prefix "waiting-helper-"}) "vault")]
    (fs/create-dirs (fs/path vault "Boards"))
    (fs/create-dirs (fs/path vault "Tickets"))
    (spit (str (fs/path vault "Boards" "Task Board.md")) board-content)
    (spit (str (fs/path vault "Tickets" "BOXP-1.md")) (ticket-content "BOXP-1" "waiting" "claude-opus" "r1"))
    (spit (str (fs/path vault "Tickets" "BOXP-2.md")) (ticket-content "BOXP-2" "ready" "codex" "r2"))
    (str vault)))

(defn run [vault & args]
  @(p/process (into ["bb" helper] (concat args ["--vault" vault])) {:out :string :err :string}))
(defn board [vault] (slurp (str (fs/path vault "Boards" "Task Board.md"))))
(defn ticket [vault id] (slurp (str (fs/path vault "Tickets" (str id ".md")))))
(defn card-of [vault id] (some #(when (str/includes? % (str "[[Tickets/" id "|")) %) (str/split-lines (board vault))))
(defn lane-of [vault id]
  (loop [lines (str/split-lines (board vault)) lane nil]
    (when-let [line (first lines)]
      (cond (str/starts-with? line "## ") (recur (rest lines) (subs line 3))
            (str/includes? line (str "[[Tickets/" id "|")) lane
            :else (recur (rest lines) lane)))))

(deftest waiting-cards-are-listed
  (let [vault (new-vault)
        r (run vault "list" "--json")
        cards (:tickets (json/parse-string (:out r) true))]
    (is (zero? (:exit r)) (:err r))
    (is (= {:lane "Waiting" :status "waiting" :assignee "claude-opus"}
           (select-keys (first (filter #(= "BOXP-1" (:id %)) cards)) [:lane :status :assignee])))))

(deftest list-can-filter-the-waiting-lane
  ;; spec 7 章: Waiting は読める（書き込みだけ拒否）。dotfiles#101 の review P2 と同じ契約。
  (let [r (run (new-vault) "list" "--lane" "Waiting" "--json")]
    (is (zero? (:exit r)) (:err r))
    (is (= ["BOXP-1"] (map :id (:tickets (json/parse-string (:out r) true))))))
  (let [r (run (new-vault) "list" "--lane" "Nope" "--json")]
    (is (not (zero? (:exit r))))))

(deftest a-waiting-card-cannot-be-made-by-hand
  (let [vault (new-vault)
        before [(board vault) (ticket vault "BOXP-2")]]
    (testing "update --lane Waiting is refused and points to wait-reserve"
      (let [r (run vault "update" "BOXP-2" "--lane" "Waiting")]
        (is (not (zero? (:exit r))))
        (is (str/includes? (:err r) "wait-reserve"))))
    (testing "create --lane Waiting is refused"
      (let [r (run vault "create" "--title" "new" "--lane" "Waiting")]
        (is (not (zero? (:exit r))))
        (is (str/includes? (:err r) "wait-reserve"))))
    (is (= before [(board vault) (ticket vault "BOXP-2")]) "nothing is written")
    (is (= ["BOXP-1.md" "BOXP-2.md"] (sort (map str (map fs/file-name (fs/list-dir (fs/path vault "Tickets")))))))))

(deftest a-waiting-card-can-be-moved-out
  (let [vault (new-vault)
        r (run vault "update" "BOXP-1" "--lane" "Ready" "--assignee" "claude-opus")]
    (is (zero? (:exit r)) (:err r))
    (is (= "Ready" (lane-of vault "BOXP-1")))
    (is (= 1 (count (re-seq #"\[\[Tickets/BOXP-1\|" (board vault)))) "the Waiting card is moved, not copied")
    (is (str/includes? (card-of vault "BOXP-1") "status::ready"))
    (is (not (str/includes? (card-of vault "BOXP-1") "wait::")) "the wait summary leaves with the card")
    (is (str/includes? (ticket vault "BOXP-1") "status: ready"))
    (is (not (str/includes? (card-of vault "BOXP-1") "rev::r1")) "moving out is a new assignment (new rev)")))

(deftest a-text-edit-keeps-the-card-waiting
  ;; Editing a Waiting ticket's text is not an assignment: lane, rev and the wait summary stay,
  ;; so the runner's record still matches (spec R6: rev is the identity of the wait).
  (let [vault (new-vault)
        r (run vault "update" "BOXP-1" "--summary" "new summary")]
    (is (zero? (:exit r)) (:err r))
    (is (= "Waiting" (lane-of vault "BOXP-1")))
    (is (= waiting-card (card-of vault "BOXP-1")))
    (is (str/includes? (ticket vault "BOXP-1") "status: waiting"))
    (is (str/includes? (ticket vault "BOXP-1") "board_rev: r1"))
    (is (str/includes? (ticket vault "BOXP-1") "new summary"))))

(let [{:keys [fail error]} (run-tests 'task-board-waiting-helper-test)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
