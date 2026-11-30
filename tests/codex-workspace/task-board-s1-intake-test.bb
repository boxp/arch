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
    ;; 仕様1章4: 585 が無いときも追記できていないので failed（成功を確認できたときだけ appended）。
    (is (= "failed" (:s1-origin-note result)))
    (is (not (fs/exists? (fs/path v "Tickets" "BOXP-585.md"))))))

(deftest origin-note-success-is-reported-as-appended
  (let [v (new-vault)
        {:keys [exit result]} (create! v "--lane" "Ready" "--assignee" "claude-opus" "--s1-trial" "理由")]
    (is (zero? exit))
    (is (= "appended" (:s1-origin-note result)))))

(deftest kept-or-dry-run-has-no-origin-note-status
  (let [v (new-vault)]
    (is (nil? (:s1-origin-note (:result (create! v "--lane" "Ready" "--assignee" "claude-fable" "--s1-trial" "理由")))))
    (is (nil? (:s1-origin-note (:result (create! v "--lane" "Ready" "--assignee" "claude-opus" "--s1-trial" "理由" "--dry-run")))))))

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

(def root-user? (= "0" (str/trim (:out (p/sh ["id" "-u"])))))

(deftest unwritable-ledger-keeps-default-and-leaves-slot
  ;; 仕様3章: 台帳を先に書き、書けなければ割り当てない（枠が空きのまま Sonnet 票が残らない）。
  (if root-user?
    (println "skip unwritable-ledger-keeps-default-and-leaves-slot: root ignores file permissions")
    (let [v (new-vault) lpath (apply fs/path v ledger-rel) before (ledger v) origin-before (ticket v "BOXP-585")]
      (fs/set-posix-file-permissions lpath "r--r--r--")
      (let [{:keys [exit result err]} (create! v "--lane" "Ready" "--assignee" "claude-opus" "--s1-trial" "理由")]
        (is (zero? exit) err)
        (is (= "kept:ledger-unwritable" (:s1 result)))
        (is (= "claude-opus" (:assignee result)))
        (is (= "claude-opus" (fm-assignee (ticket v (:id result)))))
        (is (= "claude-opus" (card-assignee v (:id result))))
        (is (not (str/includes? (ticket v (:id result)) "S1試行")))
        (is (= before (ledger v)))
        (is (= origin-before (ticket v "BOXP-585"))))
      (fs/set-posix-file-permissions lpath "rw-r--r--")
      (testing "書けるようになれば同じ枠1が使われる"
        (let [{:keys [result]} (create! v "--lane" "Ready" "--assignee" "claude-opus" "--s1-trial" "理由")]
          (is (= "assigned" (:s1 result)))
          (is (= 1 (:s1-slot result))))))))

(deftest ticket-write-failure-restores-ledger
  ;; 仕様3章: 台帳を書いた後に票か盤の書き込みが失敗したら、台帳を元に戻してエラーにする。
  (if root-user?
    (println "skip ticket-write-failure-restores-ledger: root ignores file permissions")
    (let [v (new-vault) tdir (fs/path v "Tickets") before (ledger v) board-before (board v)]
      (fs/set-posix-file-permissions tdir "r-xr-xr-x")
      (let [{:keys [exit]} (create! v "--lane" "Ready" "--assignee" "claude-opus" "--s1-trial" "理由")]
        (fs/set-posix-file-permissions tdir "rwxr-xr-x")
        (is (not (zero? exit)))
        (is (= before (ledger v)) "枠は空きに戻る")
        (is (= board-before (board v)))))))


(deftest unreadable-ledger-is-kept-without-error
  ;; 仕様2章: 台帳が読めない（権限なしなど）ときも kept:ledger-unavailable で指定担当のまま起票する。
  (if root-user?
    (println "skip unreadable-ledger-is-kept-without-error: root ignores file permissions")
    (let [v (new-vault) lpath (apply fs/path v ledger-rel) origin-before (ticket v "BOXP-585")]
      (fs/set-posix-file-permissions lpath "-w-------")
      (let [{:keys [exit result err]} (create! v "--lane" "Ready" "--assignee" "claude-opus" "--s1-trial" "理由")]
        (fs/set-posix-file-permissions lpath "rw-r--r--")
        (is (zero? exit) err)
        (is (= "kept:ledger-unavailable" (:s1 result)))
        (is (= "claude-opus" (fm-assignee (ticket v (:id result)))))
        (is (= "claude-opus" (card-assignee v (:id result))))
        (is (= (ledger-content [free-row-1 free-row-2]) (ledger v)))
        (is (= origin-before (ticket v "BOXP-585")))))))

(deftest origin-note-failure-does-not-fail-create
  ;; 仕様3章: 台帳・票・盤を書いた後の BOXP-585 Notes 追記は付随。失敗しても起票は成功として返し、
  ;; 呼び出し側の再試行で票と枠が重複しないようにする。
  (let [v (new-vault {:origin? false})
        opath (fs/path v "Tickets" "BOXP-585.md")]
    (fs/create-dirs opath) ;; 票の場所がディレクトリ＝読めも書けもしない（root でも失敗する）
    (let [{:keys [exit result err]} (create! v "--lane" "Ready" "--assignee" "claude-opus" "--s1-trial" "理由")]
      (is (zero? exit) err)
      (is (= "assigned" (:s1 result)))
      (is (= 1 (:s1-slot result)))
      (is (= "failed" (:s1-origin-note result)))
      (is (= "claude-sonnet" (fm-assignee (ticket v (:id result)))))
      (is (= "claude-sonnet" (card-assignee v (:id result))))
      (is (str/includes? (ledger v) (str "| 1 | [[Tickets/" (:id result) "]]"))))))

(deftest malformed-origin-ticket-does-not-fail-create
  ;; 585 の frontmatter が壊れていても、起票は成功として返す（helper の die で終了しない）。
  (let [v (new-vault {:origin? false})]
    (spit (str (fs/path v "Tickets" "BOXP-585.md")) "# BOXP-585: frontmatter なし\n")
    (let [{:keys [exit result err]} (create! v "--lane" "Ready" "--assignee" "claude-opus" "--s1-trial" "理由")]
      (is (zero? exit) err)
      (is (= "assigned" (:s1 result)))
      (is (= "failed" (:s1-origin-note result)))
      (is (= "# BOXP-585: frontmatter なし\n" (ticket v "BOXP-585"))))))


;; BOXP-588 の類型テスト: S1 の副経路（台帳 lock・読み・書き）の失敗は本来の起票へ漏らさない。
(defn block-vault-lock-dir!
  "vault/.task-board-locks を通常ファイルにして、lock dir を作れない状態にする（root でも効く）。"
  [vault]
  (spit (str (fs/path vault ".task-board-locks")) "not a directory"))

(deftest without-flag-does-not-touch-ledger-lock
  ;; 仕様2章: --s1-trial なしの起票は台帳にも台帳 lock にも触れない。
  (let [v (new-vault) before (ledger v)]
    (block-vault-lock-dir! v)
    (let [{:keys [exit result err]} (create! v "--lane" "Ready" "--assignee" "claude-opus")]
      (is (zero? exit) err)
      (is (nil? (:s1 result)))
      (is (= "claude-opus" (fm-assignee (ticket v (:id result)))))
      (is (= "claude-opus" (card-assignee v (:id result))))
      (is (= before (ledger v)))
      (is (= "not a directory" (slurp (str (fs/path v ".task-board-locks"))))))))

(deftest ledger-lock-failure-is-kept-without-error
  ;; 仕様2章: 台帳 lock が取れないときも kept:ledger-unavailable で指定担当のまま起票する。
  (let [v (new-vault) before (ledger v) origin-before (ticket v "BOXP-585")]
    (block-vault-lock-dir! v)
    (let [{:keys [exit result err]} (create! v "--lane" "Ready" "--assignee" "claude-opus" "--s1-trial" "理由")]
      (is (zero? exit) err)
      (is (= "kept:ledger-unavailable" (:s1 result)))
      (is (= "claude-opus" (fm-assignee (ticket v (:id result)))))
      (is (= "claude-opus" (card-assignee v (:id result))))
      (is (= before (ledger v)))
      (is (= origin-before (ticket v "BOXP-585"))))))

(let [{:keys [fail error]} (run-tests 'task-board-s1-intake-test)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
