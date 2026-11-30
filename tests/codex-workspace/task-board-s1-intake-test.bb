#!/usr/bin/env bb
;; BOXP-849: S1 限定試行の起票入口（create --s1-trial）。
;; 期待値は vault Projects/model-usage-attribution/s1-intake-spec.md の 2〜4 章から取る。
(ns task-board-s1-intake-test
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing run-tests]]))

(def root (-> (io/file *file*) .getParentFile .getParentFile .getParent))
(def helper (str root "/docker/hermes-agent/skills/obsidian-task-board/bin/task-board.bb"))
(def ledger-rel ["Projects" "model-usage-attribution" "trial-s1.md"])

(def free-row-1 "| 1 | （空き） | — | — | — | 待ち |")
(def free-row-2 "| 2 | （空き） | — | — | — | 待ち |")

(defn ledger-content [rows]
  (str "# S1 限定試行\n\n## 1. 対象にする票\n\n本文。\n\n## 2. 試行枠の台帳\n\n"
       "| 枠 | 票 | 担当 | 起票・開始 | 適合の理由 | 状態 |\n"
       "|---|---|---|---|---|---|\n"
       (str/join "\n" rows)
       "\n\n- 確認メモ。\n\n## 3. 比較の相手\n\n| 票 | 種類 |\n|---|---|\n| 1 | x |\n"))

(def board-content
  "---\n\nkanban-plugin: board\n\n---\n\n## Backlog\n\n## Ready\n\n## In Progress\n\n## Blocked\n\n- [ ] [[Tickets/BOXP-585|BOXP-585: S1]] #ticket status::blocked priority::medium assignee::claude-opus\n\n## Done\n\n")

(def origin-content
  "---\nid: BOXP-585\ntype: task\nstatus: blocked\npriority: medium\nassignee: claude-opus\ntags:\n  - ticket\n---\n\n# BOXP-585: S1\n\n## Summary\n\nS1.\n\n## Notes\n\n- seed\n")

(defn new-vault
  ([] (new-vault {}))
  ([{:keys [rows ledger? origin?] :or {rows [free-row-1 free-row-2] ledger? true origin? true}}]
   (let [vault (fs/path (fs/create-temp-dir {:prefix "s1-intake-"}) "vault")]
     (fs/create-dirs (fs/path vault "Boards"))
     (fs/create-dirs (fs/path vault "Tickets"))
     (spit (str (fs/path vault "Boards" "Task Board.md")) board-content)
     (when origin? (spit (str (fs/path vault "Tickets" "BOXP-585.md")) origin-content))
     (when ledger?
       (let [path (apply fs/path vault ledger-rel)]
         (fs/create-dirs (fs/parent path))
         (spit (str path) (ledger-content rows))))
     (str vault))))

(defn ledger [vault] (slurp (str (apply fs/path vault ledger-rel))))
(defn ticket [vault id] (slurp (str (fs/path vault "Tickets" (str id ".md")))))
(defn board [vault] (slurp (str (fs/path vault "Boards" "Task Board.md"))))
(defn fm-assignee [text] (second (re-find #"(?m)^assignee: (.*)$" text)))
(defn card-assignee [vault id]
  (some #(when (str/includes? % (str "[[Tickets/" id "|")) (second (re-find #"assignee::(\S+)" %)))
        (str/split-lines (board vault))))
(defn summary-first-line [text]
  (let [after (second (str/split text #"## Summary\n\n" 2))]
    (first (str/split-lines after))))

(defn snapshot [vault]
  (into (sorted-map)
        (for [f (file-seq (io/file vault)) :when (.isFile f)
              :when (not (str/includes? (str f) ".task-board-locks"))]
          [(str f) (slurp f)])))

(defn create! [vault & args]
  (let [{:keys [exit out err]} (p/sh (concat ["bb" helper "create" "--vault" vault "--json" "--title" "小型の手順票"] args))]
    {:exit exit :err err :result (when (zero? exit) (json/parse-string out true))}))

(deftest without-flag-nothing-changes
  (let [v (new-vault) before (ledger v)
        {:keys [exit result]} (create! v "--lane" "Ready" "--assignee" "claude-opus")]
    (is (zero? exit))
    (is (nil? (:s1 result)))
    (is (= "claude-opus" (fm-assignee (ticket v (:id result)))))
    (is (= before (ledger v)) "台帳は読みも書きもしない")
    (is (not (str/includes? (ticket v "BOXP-585") (:id result))))))

(deftest assigns-first-free-slot-then-second-then-full
  (let [v (new-vault)
        a (create! v "--lane" "Ready" "--assignee" "claude-opus" "--s1-trial" "Renovate PR の型チェック修正")
        id (get-in a [:result :id])]
    (testing "1件目"
      (is (zero? (:exit a)))
      (is (= "assigned" (get-in a [:result :s1])))
      (is (= 1 (get-in a [:result :s1-slot])))
      (is (= "claude-sonnet" (get-in a [:result :assignee])))
      (is (= "claude-sonnet" (fm-assignee (ticket v id))))
      (is (= "claude-sonnet" (card-assignee v id)))
      (is (= "S1試行 1/2（BOXP-585）" (summary-first-line (ticket v id))))
      (is (re-find #"評価は BOXP-585 の Opus" (ticket v id)))
      (is (str/includes? (ledger v) (str "| 1 | [[Tickets/" id "]] | claude-sonnet | ")))
      (is (str/includes? (ledger v) "| Renovate PR の型チェック修正 | 進行中 |"))
      (is (str/includes? (ledger v) free-row-2))
      (is (re-find (re-pattern (str "S1試行 1/2.*" id)) (ticket v "BOXP-585"))))
    (let [b (create! v "--lane" "Backlog" "--assignee" "claude-opus" "--s1-trial" "設定値の変更")
          id2 (get-in b [:result :id])]
      (testing "2件目は枠2"
        (is (= "assigned" (get-in b [:result :s1])))
        (is (= 2 (get-in b [:result :s1-slot])))
        (is (= "S1試行 2/2（BOXP-585）" (summary-first-line (ticket v id2))))
        (is (str/includes? (ledger v) (str "| 2 | [[Tickets/" id2 "]] | claude-sonnet | ")))))
    (let [before (ledger v)
          c (create! v "--lane" "Ready" "--assignee" "claude-opus" "--s1-trial" "lint 導入")
          id3 (get-in c [:result :id])]
      (testing "3件目は枠が無く既定のまま"
        (is (= "kept:slots-full" (get-in c [:result :s1])))
        (is (= "claude-opus" (fm-assignee (ticket v id3))))
        (is (= "claude-opus" (card-assignee v id3)))
        (is (not (str/includes? (ticket v id3) "S1試行")))
        (is (= before (ledger v)))))))

(deftest explicit-or-other-assignee-is-kept
  (doseq [[args expect] [[["--assignee" "claude-fable"] "claude-fable"]
                         [["--assignee" "codex"] "codex"]
                         [[] "boxp"]]]
    (let [v (new-vault) before (ledger v)
          {:keys [result]} (apply create! v (concat ["--lane" "Ready" "--s1-trial" "理由"] args))]
      (is (= "kept:not-default" (:s1 result)) (pr-str args))
      (is (= expect (fm-assignee (ticket v (:id result)))))
      (is (= before (ledger v))))))

(deftest lane-outside-backlog-ready-is-kept
  (doseq [lane ["In Progress" "Blocked" "Done"]]
    (let [v (new-vault) before (ledger v)
          {:keys [result]} (create! v "--lane" lane "--assignee" "claude-opus" "--s1-trial" "理由")]
      (is (= "kept:lane" (:s1 result)) lane)
      (is (= "claude-opus" (fm-assignee (ticket v (:id result)))))
      (is (= before (ledger v))))))

(deftest missing-or-unreadable-ledger-is-kept
  (let [v (new-vault {:ledger? false})
        {:keys [exit result]} (create! v "--lane" "Ready" "--assignee" "claude-opus" "--s1-trial" "理由")]
    (is (zero? exit))
    (is (= "kept:ledger-unavailable" (:s1 result)))
    (is (= "claude-opus" (fm-assignee (ticket v (:id result))))))
  (let [v (new-vault {:rows []})
        {:keys [result]} (create! v "--lane" "Ready" "--assignee" "claude-opus" "--s1-trial" "理由")]
    (is (= "kept:ledger-unavailable" (:s1 result)))))

(deftest closed-slot-is-not-used
  (let [v (new-vault {:rows ["| 1 | （空き） | — | — | — | 閉止 |" "| 2 | （空き） | — | — | — | 閉止 |"]})
        {:keys [result]} (create! v "--lane" "Ready" "--assignee" "claude-opus" "--s1-trial" "理由")]
    (is (= "kept:slots-full" (:s1 result)))
    (is (= "claude-opus" (fm-assignee (ticket v (:id result)))))))

(deftest filled-slot-one-uses-slot-two
  (let [v (new-vault {:rows ["| 1 | [[Tickets/BOXP-700]] | claude-sonnet | 2026-11-30 起票 | 既存 | 進行中 |" free-row-2]})
        {:keys [result]} (create! v "--lane" "Ready" "--assignee" "claude-opus" "--s1-trial" "理由")]
    (is (= 2 (:s1-slot result)))
    (is (= "S1試行 2/2（BOXP-585）" (summary-first-line (ticket v (:id result)))))
    (is (str/includes? (ledger v) "[[Tickets/BOXP-700]]"))))

(deftest blank-reason-creates-nothing
  (let [v (new-vault) before (snapshot v)
        {:keys [exit]} (create! v "--lane" "Ready" "--assignee" "claude-opus" "--s1-trial" "  ")]
    (is (not (zero? exit)))
    (is (= before (snapshot v)))))

(deftest dry-run-writes-nothing
  (let [v (new-vault) before (snapshot v)
        {:keys [exit result]} (create! v "--lane" "Ready" "--assignee" "claude-opus" "--s1-trial" "理由" "--dry-run")]
    (is (zero? exit))
    (is (= "assigned" (:s1 result)))
    (is (= 1 (:s1-slot result)))
    (is (= before (snapshot v)))))

(deftest reason-is-sanitized-in-ledger
  (let [v (new-vault)
        {:keys [result]} (create! v "--lane" "Ready" "--assignee" "claude-opus" "--s1-trial" "a|b\nc")]
    (is (= "assigned" (:s1 result)))
    (is (str/includes? (ledger v) "| a b c | 進行中 |"))
    (is (= 4 (count (re-seq #"(?m)^\|" (first (str/split (second (str/split (ledger v) #"## 2\. 試行枠の台帳" 2)) #"## 3\." 2)))))
        "2章の表の行数は変わらない（見出し2行＋枠2行）")))

(deftest origin-ticket-missing-still-assigns
  (let [v (new-vault {:origin? false})
        {:keys [exit result]} (create! v "--lane" "Ready" "--assignee" "claude-opus" "--s1-trial" "理由")]
    (is (zero? exit))
    (is (= "assigned" (:s1 result)))
    (is (not (fs/exists? (fs/path v "Tickets" "BOXP-585.md"))))))

(deftest concurrent-creates-never-share-a-slot
  (dotimes [_ 3]
    (let [v (new-vault {:rows ["| 1 | [[Tickets/BOXP-700]] | claude-sonnet | 2026-11-30 起票 | 既存 | 進行中 |" free-row-2]})
          procs (doall (for [i (range 2)]
                         (p/process ["bb" helper "create" "--vault" v "--json" "--title" (str "並行" i)
                                     "--lane" "Ready" "--assignee" "claude-opus" "--s1-trial" (str "理由" i)]
                                    {:out :string :err :string})))
          results (mapv #(let [r @%] (is (zero? (:exit r)) (:err r)) (json/parse-string (:out r) true)) procs)]
      (is (= #{"assigned" "kept:slots-full"} (set (map :s1 results))))
      (is (not= (:id (first results)) (:id (second results))))
      (is (= 1 (count (re-seq #"\| 2 \| \[\[Tickets/" (ledger v)))))
      (let [winner (first (filter #(= "assigned" (:s1 %)) results))]
        (is (str/includes? (ledger v) (str "[[Tickets/" (:id winner) "]]")))))))

(let [{:keys [fail error]} (run-tests 'task-board-s1-intake-test)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
