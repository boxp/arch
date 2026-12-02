#!/usr/bin/env bb
;; BOXP-908: per-ticket pstack for Codex runs (direct Codex and delegated Codex
;; children). Expected values come from the spec note
;; Projects/task-board-agent-plugins/spec.md "Codex 経路（BOXP-908）" (vault), not
;; from the implementation.
(require '[clojure.test :refer [deftest is testing run-tests]] '[clojure.string :as str] '[babashka.fs :as fs])
(System/setProperty "babashka.file" "/tmp/load-runner.bb")
(load-file "docker/codex-workspace/task-board/task_board_runner.bb")

(def commit "4d5593ed7f5d978ab643800443aad3d8c131d289")
(def plugin-id "pstack@codex-task-board")
(def enable-args ["-c" "plugins.pstack@codex-task-board.enabled=true"])

(defn installed-root
  ([] (installed-root commit))
  ([source-commit]
   (let [root (fs/create-temp-dir)]
     (fs/create-dirs (fs/path root "pstack" ".claude-plugin"))
     (fs/create-dirs (fs/path root "pstack" "skills" "unslop"))
     (spit (str (fs/path root "pstack" ".claude-plugin" "plugin.json")) "{\"name\":\"pstack\",\"version\":\"0.15.49\"}")
     (spit (str (fs/path root "pstack" "skills" "unslop" "SKILL.md")) "---\nname: unslop\n---\n")
     (when source-commit (spit (str (fs/path root "pstack" ".source-commit")) (str source-commit "\n")))
     (str root))))

(defn plan [agent action fm root]
  (with-redefs [agent-plugin-root (constantly root)]
    (codex-plugin-plan agent action fm)))

(defn cache-dir [home] (fs/path home "plugins" "cache" "codex-task-board" "pstack"))

(deftest no-request-changes-nothing
  (let [root (installed-root)]
    (is (nil? (plan "codex" :implement {} root)))
    (is (nil? (plan "codex" :implement {:codex-plugins ""} root)))
    (is (nil? (plan "codex" :implement {:agent-plugins "pstack"} root))
        "agent-plugins stays Claude-only")
    (is (= [] (codex-plugin-args nil)))
    (is (= {} (codex-plugin-env nil)))
    (is (nil? (codex-plugin-prompt nil)))))

(deftest direct-codex-route-loads
  (let [root (installed-root)
        p (plan "codex" :implement {:codex-plugins "pstack"} root)]
    (is (= ["pstack"] (:requested p)))
    (is (= ["pstack"] (:loaded p)))
    (is (= [] (:skipped p)))
    (is (= ["direct"] (:targets p)))
    (is (= enable-args (codex-plugin-args p)))
    (is (= {} (codex-plugin-env p)) "a codex route that does not delegate gets no delegation variable")
    (testing "every direct Codex route, with reasoning suffix too"
      (doseq [agent ["codex-terra" "codex-mini" "codex-high"]]
        (is (= ["direct"] (:targets (plan agent :implement {:codex-plugins "pstack"} root))) agent)))))

(deftest sol-route-loads-direct-and-delegated
  (let [root (installed-root)
        p (plan "codex-sol-high" :review-fix {:codex-plugins "pstack"} root)]
    (is (= ["pstack"] (:loaded p)))
    (is (= ["direct" "delegated"] (:targets p)))
    (is (= enable-args (codex-plugin-args p)))
    (is (= {"TASK_BOARD_DELEGATION_CODEX_PLUGINS" plugin-id} (codex-plugin-env p)))))

(deftest claude-parent-passes-to-delegated-children-only
  (let [root (installed-root)]
    (doseq [agent ["claude-opus" "claude-fable" "fable"]]
      (let [p (plan agent :implement {:codex-plugins "pstack"} root)]
        (is (= ["pstack"] (:loaded p)) agent)
        (is (= ["delegated"] (:targets p)) agent)
        (is (= [] (codex-plugin-args p)) agent)
        (is (= {"TASK_BOARD_DELEGATION_CODEX_PLUGINS" plugin-id} (codex-plugin-env p)) agent)))
    (testing "the existing Claude plugin plan is untouched by codex-plugins"
      (with-redefs [agent-plugin-root (constantly root)]
        (is (nil? (agent-plugin-plan "claude-opus" {:codex-plugins "pstack"})))))))

(deftest routes-without-codex-are-skipped
  (let [root (installed-root)]
    (doseq [agent ["claude-sonnet" "antigravity" "localllm" "localllm-coder"]]
      (let [p (plan agent :implement {:codex-plugins "pstack"} root)]
        (is (= [] (:loaded p)) agent)
        (is (= [{:name "pstack" :reason "no-codex-route"}] (:skipped p)) agent)
        (is (= [] (codex-plugin-args p)) agent)
        (is (= {} (codex-plugin-env p)) agent)))))

(deftest only-implementation-actions
  (let [root (installed-root)]
    (doseq [action [:implement :review-fix :blocked-retry]]
      (is (= ["pstack"] (:loaded (plan "codex" action {:codex-plugins "pstack"} root))) action))
    (doseq [action [:review :merge :recheck nil]]
      (let [p (plan "codex" action {:codex-plugins "pstack"} root)]
        (is (= [{:name "pstack" :reason "not-implementation-action"}] (:skipped p)) action)
        (is (= [] (codex-plugin-args p)) action)))))

(deftest only-allow-listed-names
  (let [root (installed-root)]
    (let [p (plan "codex" :implement {:codex-plugins "[pstack, evil, pstack]"} root)]
      (is (= ["pstack" "evil"] (:requested p)))
      (is (= ["pstack"] (:loaded p)))
      (is (= [{:name "evil" :reason "unknown-name"}] (:skipped p)))
      (is (= enable-args (codex-plugin-args p)) "a repeated name is passed once"))
    (doseq [raw ["/tmp/x" "pstack@cursor-plugins" "PSTACK"]]
      (is (= [] (:loaded (plan "codex" :implement {:codex-plugins raw} root))) raw))))

(deftest missing-or-unpinned-install-is-skipped
  (is (= [{:name "pstack" :reason "not-installed"}]
         (:skipped (plan "codex" :implement {:codex-plugins "pstack"} (str (fs/create-temp-dir))))))
  (doseq [bad [nil "main" "4d5593ed"]]
    (is (= [{:name "pstack" :reason "not-installed"}]
           (:skipped (plan "codex" :implement {:codex-plugins "pstack"} (installed-root bad))))
        (str bad))))

(deftest install-copies-the-pinned-tree-unchanged-and-keeps-one-version
  (let [root (installed-root)
        home (str (fs/create-temp-dir))
        target (fs/path (cache-dir home) commit)]
    (fs/create-dirs (fs/path (cache-dir home) "0000000000000000000000000000000000000000" "skills"))
    (let [p (with-redefs [agent-plugin-root (constantly root) codex-home (constantly home)]
              (install-codex-plugins! (codex-plugin-plan "codex" :implement {:codex-plugins "pstack"})))]
      (is (= ["pstack"] (:loaded p)))
      (is (= (slurp (str (fs/path root "pstack" "skills" "unslop" "SKILL.md")))
             (slurp (str (fs/path target "skills" "unslop" "SKILL.md")))))
      (is (= commit (str/trim (slurp (str (fs/path target ".source-commit"))))))
      (is (fs/regular-file? (fs/path target ".claude-plugin" "plugin.json")))
      (is (= [(str commit)] (mapv (comp str fs/file-name) (fs/list-dir (cache-dir home))))
          "other versions in the runner namespace are removed"))
    (testing "a second install reuses the same copy"
      (spit (str (fs/path target "marker")) "x")
      (with-redefs [agent-plugin-root (constantly root) codex-home (constantly home)]
        (install-codex-plugins! (codex-plugin-plan "codex" :implement {:codex-plugins "pstack"})))
      (is (fs/exists? (fs/path target "marker"))))
    (testing "the source tree is not modified"
      (is (= ["unslop"] (mapv (comp str fs/file-name) (fs/list-dir (fs/path root "pstack" "skills"))))))))

(deftest install-failure-is-not-fatal
  (let [root (installed-root)
        home (str (fs/create-temp-dir))]
    ;; a file where the cache directory must be makes the copy fail
    (fs/create-dirs (fs/path home "plugins"))
    (spit (str (fs/path home "plugins" "cache")) "not a directory")
    (let [p (with-redefs [agent-plugin-root (constantly root) codex-home (constantly home)]
              (install-codex-plugins! (codex-plugin-plan "codex" :implement {:codex-plugins "pstack"})))]
      (is (= [] (:loaded p)))
      (is (= [{:name "pstack" :reason "install-failed"}] (:skipped p)))
      (is (= [] (codex-plugin-args p)))
      (is (= {} (codex-plugin-env p)))
      (is (nil? (codex-plugin-prompt p))))))

(deftest prompts-keep-the-runner-contract-first
  (let [root (installed-root)
        direct (codex-plugin-prompt (plan "codex" :implement {:codex-plugins "pstack"} root))
        parent (codex-plugin-prompt (plan "claude-opus" :implement {:codex-plugins "pstack"} root))]
    (is (string? direct))
    (doseq [needle ["pstack" "SKILL.md" commit "TASK_BOARD_RESULT" "Conditions" "setup-pstack" "skill"]]
      (is (str/includes? direct needle) needle))
    (is (string? parent))
    (is (str/includes? parent "delegate") "the Claude parent is told only about its Codex children")
    (is (not (str/includes? parent "SKILL.md")))))

(deftest summary-keeps-the-codex-plugin-record
  (let [root (str (fs/create-temp-dir))
        rec {:requested ["pstack"] :loaded ["pstack"] :skipped [] :targets ["direct"]}
        read-summary (fn [run] (clojure.edn/read-string (slurp (str (fs/path root "runs" "BOXP-1" run "summary.edn")))))]
    (with-redefs [root (constantly root)]
      (fs/create-dirs (fs/path root "runs" "BOXP-1" "r1"))
      (mark-run! "BOXP-1" "r1" :succeeded {:agent "codex" :result "blocked" :codex-plugins rec})
      (mark-run! "BOXP-1" "r1" :blocked {:result "blocked" :blocker-reason "x"})
      (is (= rec (:codex-plugins (read-summary "r1")))))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (pos? (+ fail error)) 1 0)))
