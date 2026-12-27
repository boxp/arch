#!/usr/bin/env bb
;; BOXP-1448: helper が書いた残課題の票を、本物の runner の関数が読めることを確かめる。
;; 期待値は vault Projects/task-board-follow-up/spec.md の F1・F7 から取る。
(ns task-board-follow-up-runner-test
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is run-tests]]))

(def root (str (fs/parent (fs/parent (fs/parent (fs/canonicalize *file*))))))
(def helper (str root "/docker/hermes-agent/skills/obsidian-task-board/bin/task-board.bb"))
(def runner (str root "/docker/codex-workspace/task-board/task_board_runner.bb"))

(defn sh [env & cmd]
  (let [r @(p/process cmd {:env (merge (apply dissoc (into {} (System/getenv)) (filter #(str/starts-with? % "CODEX_TASK_BOARD_") (keys (System/getenv)))) env)
                           :out :string :err :string})]
    (is (zero? (:exit r)) (:err r))
    (:out r)))

(deftest a-follow-up-waits-for-its-dependency-before-any-run
  (let [tmp (str (fs/create-temp-dir {:prefix "follow-up-runner-"})) vault (str tmp "/vault")
        env {"CODEX_TASK_BOARD_VAULT" vault "CODEX_TASK_BOARD_ROOT" (str tmp "/root") "CODEX_TASK_BOARD_WAITING_LANE" "1"}
        create (fn [title & more]
                 (apply sh (assoc env "CODEX_TASK_BOARD_RUN_ID" "r" "CODEX_TASK_BOARD_TICKET" "BOXP-1")
                        "bb" helper "create" "--follow-up" "--title" title "--summary" "s" "--vault" vault more))]
    (fs/create-dirs (str vault "/Boards")) (fs/create-dirs (str vault "/Tickets")) (fs/create-dirs (str tmp "/root"))
    (spit (str vault "/Boards/Task Board.md")
          (str "## Backlog\n\n## Ready\n\n## In Progress\n\n- [ ] [[Tickets/BOXP-1|BOXP-1: t]] #ticket status::in-progress priority::medium assignee::claude-opus rev::a\n\n"
               "## Waiting\n\n## Blocked\n\n- [ ] [[Tickets/BOXP-2|BOXP-2: t]] #ticket status::blocked priority::medium assignee::boxp rev::b\n\n## Done\n"))
    (doseq [[id status assignee rev] [["BOXP-1" "in-progress" "claude-opus" "a"] ["BOXP-2" "blocked" "boxp" "b"]]]
      (spit (str vault "/Tickets/" id ".md")
            (str "---\nid: " id "\nstatus: " status "\nboard_rev: " rev "\nassignee: " assignee "\npriority: medium\n---\n\n# " id ": t\n\n## Notes\n\n- n\n")))
    (create "free")                             ; BOXP-3
    (create "dependent" "--wait-for" "BOXP-2")  ; BOXP-4
    (let [form (str "(load-file " (pr-str runner) ")"
                    "(let [held (mapv #(wait-request-holds? (ticket-frontmatter %) (now)) [\"BOXP-3\" \"BOXP-4\"])]"
                    "  (apply-wait-requests!)"
                    "  (println (str \"RESULT \" (pr-str {:held held"
                    "    :cards (into {} (for [c (parse-board-cards (vec (read-lines (board-path))))] [(:ticket-id c) [(:status c) (attr-value (:line c) \"assignee\")]]))"
                    "    :deps (wait-dependency-ids (get (with-recheck-lock read-rechecks) \"BOXP-4\"))"
                    "    :supported (mapv (comp boolean supported-assignee?) [\"claude-fable\" \"claude-opus\" \"claude-sonnet\" \"codex\" \"codex-sol-high\" \"localllm\" \"localllm-coder\" \"antigravity\"])}))))")
          script (str tmp "/apply.bb")
          _ (spit script form)
          out (sh env "bb" script)
          r (some-> (re-find #"(?m)^RESULT (.*)$" out) second edn/read-string)]
      (is (= [false true] (:held r)) "the dependent card is no run candidate before the request is applied")
      (is (= ["ready" "claude-opus"] (get-in r [:cards "BOXP-3"])))
      (is (= ["waiting" "claude-opus"] (get-in r [:cards "BOXP-4"])))
      (is (= ["BOXP-2"] (vec (:deps r))))
      (is (every? true? (:supported r)) "the assignees the helper accepts are ones the runner starts"))))

(let [{:keys [fail error]} (run-tests 'task-board-follow-up-runner-test)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
