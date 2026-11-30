#!/usr/bin/env bb
;; BOXP-851: per-ticket AI plugin loading for Claude Code runs. Expected values come
;; from the spec note Projects/task-board-agent-plugins/spec.md (vault), not from the
;; implementation.
(require '[clojure.test :refer [deftest is testing run-tests]] '[clojure.string :as str] '[babashka.fs :as fs])
(System/setProperty "babashka.file" "/tmp/load-runner.bb")
(load-file "docker/codex-workspace/task-board/task_board_runner.bb")

(defn installed-root []
  (let [root (fs/create-temp-dir)]
    (fs/create-dirs (fs/path root "pstack" ".claude-plugin"))
    (spit (str (fs/path root "pstack" ".claude-plugin" "plugin.json")) "{\"name\":\"pstack\"}")
    (str root)))

(defn plan [agent fm root]
  (with-redefs [agent-plugin-root (constantly root)]
    (agent-plugin-plan agent fm)))

(deftest no-request-changes-nothing
  (let [root (installed-root)]
    (is (nil? (plan "claude-opus" {} root)))
    (is (nil? (plan "claude-opus" {:agent-plugins ""} root)))
    (is (nil? (plan "claude-opus" {:agent-plugins "  "} root)))
    (is (= [] (agent-plugin-args nil)))
    (is (nil? (agent-plugin-prompt nil)))))

(deftest claude-route-loads-the-pinned-plugin
  (let [root (installed-root)
        p (plan "claude-opus" {:agent-plugins "pstack"} root)]
    (is (= ["pstack"] (:requested p)))
    (is (= ["pstack"] (:loaded p)))
    (is (= [] (:skipped p)))
    (is (= ["--plugin-dir" (str (fs/path root "pstack"))] (agent-plugin-args p)))
    (testing "every Claude Code route, fable included"
      (doseq [agent ["claude-sonnet" "claude-fable" "fable"]]
        (is (= ["pstack"] (:loaded (plan agent {:agent-plugins "pstack"} root))) agent)))))

(deftest names-are-read-from-a-loose-list-once
  (let [root (installed-root)]
    (is (= ["pstack"] (:loaded (plan "claude-opus" {:agent-plugins "\"pstack, pstack\""} root))))
    (is (= ["--plugin-dir" (str (fs/path root "pstack"))]
           (agent-plugin-args (plan "claude-opus" {:agent-plugins "pstack pstack"} root)))
        "a repeated name is passed once")
    (let [p (plan "claude-opus" {:agent-plugins "[pstack, evil]"} root)]
      (is (= ["pstack" "evil"] (:requested p)))
      (is (= ["pstack"] (:loaded p)))
      (is (= [{:name "evil" :reason "unknown-name"}] (:skipped p))))))

(deftest only-allow-listed-names-never-paths
  (let [root (installed-root)]
    (doseq [raw ["/tmp/x" "../pstack" "https://example.com/p.zip" "PSTACK"]]
      (let [p (plan "claude-opus" {:agent-plugins raw} root)]
        (is (= [] (:loaded p)) raw)
        (is (= [] (agent-plugin-args p)) raw)
        (is (every? #(= "unknown-name" (:reason %)) (:skipped p)) raw)))))

(deftest missing-install-is-skipped-not-fatal
  (let [p (plan "claude-opus" {:agent-plugins "pstack"} (str (fs/create-temp-dir)))]
    (is (= [] (:loaded p)))
    (is (= [{:name "pstack" :reason "not-installed"}] (:skipped p)))
    (is (= [] (agent-plugin-args p)))
    (is (nil? (agent-plugin-prompt p)))))

(deftest non-claude-routes-never-load
  (let [root (installed-root)]
    (doseq [agent ["codex" "codex-sol" "antigravity" "localllm" "localllm-coder"]]
      (let [p (plan agent {:agent-plugins "pstack"} root)]
        (is (= [] (:loaded p)) agent)
        (is (= [{:name "pstack" :reason "not-claude-route"}] (:skipped p)) agent)))))

(deftest prompt-keeps-the-runner-contract-first
  (let [root (installed-root)
        text (agent-plugin-prompt (plan "claude-opus" {:agent-plugins "pstack"} root))]
    (is (string? text))
    (doseq [needle ["pstack" "/pstack:" "TASK_BOARD_RESULT" "Conditions" "setup-pstack" "fast"]]
      (is (str/includes? text needle) needle))))

(deftest summary-keeps-the-plugin-record-across-later-transitions
  ;; spec rule 7: a later rewrite (blocked, held, interrupted) keeps :agent-plugins.
  (let [root (str (fs/create-temp-dir))
        rec {:requested ["pstack"] :loaded ["pstack"] :skipped []}
        read-summary (fn [run] (clojure.edn/read-string (slurp (str (fs/path root "runs" "BOXP-1" run "summary.edn")))))]
    (with-redefs [root (constantly root)]
      (fs/create-dirs (fs/path root "runs" "BOXP-1" "r1"))
      (mark-run! "BOXP-1" "r1" :succeeded {:agent "claude-opus" :result "blocked" :agent-plugins rec})
      (mark-run! "BOXP-1" "r1" :blocked {:result "blocked" :blocker-reason "x"})
      (is (= rec (:agent-plugins (read-summary "r1"))))
      (fs/create-dirs (fs/path root "runs" "BOXP-1" "r2"))
      (mark-run! "BOXP-1" "r2" :succeeded {:agent "claude-opus" :result "blocked"})
      (mark-run! "BOXP-1" "r2" :blocked {:result "blocked"})
      (is (not (contains? (read-summary "r2") :agent-plugins)) "no request, no record"))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (pos? (+ fail error)) 1 0)))
