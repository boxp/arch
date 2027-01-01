#!/usr/bin/env bb
;; BOXP-1391: per-ticket Claude effort. Expected values come from the spec note
;; Projects/task-board-claude-effort/spec.md (vault), not from the implementation.
(require '[clojure.test :refer [deftest is testing run-tests]] '[clojure.string :as str] '[babashka.fs :as fs]
         '[babashka.process :as p] '[cheshire.core :as json] '[clojure.edn :as edn])
(System/setProperty "babashka.file" "/tmp/load-runner.bb")
(load-file "docker/codex-workspace/task-board/task_board_runner.bb")

(def helper (or (System/getenv "TASK_BOARD_HELPER_UNDER_TEST") "docker/hermes-agent/skills/obsidian-task-board/bin/task-board.bb"))
(def opus "claude-opus-5-6")
(defn plan [agent value model] (claude-effort-plan agent {:claude-effort value} model))

;; --- 起動時の判定 -----------------------------------------------------------
(deftest no-request-adds-no-argument
  (doseq [fm [{} {:claude-effort ""} {:claude-effort "  "}]]
    (is (nil? (claude-effort-plan "claude-opus" fm opus)))
    (is (= [] (claude-effort-args (claude-effort-plan "claude-opus" fm opus))))))

(deftest every-valid-level-is-passed
  (doseq [level ["low" "medium" "high" "xhigh" "max"]
          [agent model] [["claude-opus" opus] ["claude-sonnet" "claude-sonnet-5-6"] ["claude-fable" "claude-fable-5-2"] ["fable" nil]]]
    (is (= ["--effort" level] (claude-effort-args (plan agent level model))) (str agent level)))
  (is (= ["--effort" "max"] (claude-effort-args (plan "claude-opus" "\"max\"" opus))) "YAML quotes are not part of the value"))

(deftest invalid-values-are-refused-not-replaced
  (doseq [v ["maximum" "MAX" "max --model x" "ultracode" "none"]]
    (is (= "invalid-value" (:refused (plan "claude-opus" v opus))) v)
    (is (= [] (claude-effort-args (plan "claude-opus" v opus))) v)))

(deftest unsupported-model-is-refused
  (doseq [[model level refused?] [["claude-opus-4-6" "xhigh" true] ["claude-opus-4-6" "max" false] ["claude-sonnet-4-6" "xhigh" true]
                                  ["claude-sonnet-4-6" "max" false] ["claude-opus-4-7" "xhigh" false] ["claude-opus-4-5" "max" true]
                                  ["claude-haiku-4-5" "low" true] ["claude-haiku-5-5" "max" false] ["claude-sonnet-5-0" "max" false]
                                  ["claude-opus-5-10" "max" false] ["claude-opus-6-0" "max" false]]]
    (is (= (when refused? "unsupported-by-model") (:refused (plan "claude-opus" level model))) (str model level))))

(deftest other-routes-are-recorded-and-unchanged
  (doseq [agent ["codex" "codex-sol-high" "antigravity"]]
    (let [p (plan agent "max" nil)]
      (is (= "not-claude-route" (:not-applied p)) agent)
      (is (nil? (:refused p)))
      (is (= [] (claude-effort-args p)))))
  (is (= ["--model" "gpt-6.2-sol" "-c" "model_reasoning_effort=high"] (codex-model-profile-args "codex-sol-high" nil nil))))

;; --- 終了時の照合 -----------------------------------------------------------
(deftest verdicts
  (let [v (fn [requested effective] (:verdict (claude-effort-verdict requested (when effective {:effective effective :models [opus]}))))]
    (is (= "match" (v "max" {"max" 3})))
    (is (= "mixed" (v "max" {"max" 3 "low" 1})))
    (is (= "mismatch" (v "max" {"medium" 3})))
    (is (= "mismatch" (v "max" {"none" 2})))
    (is (= "unverified" (v "max" nil)))
    (is (= "unverified" (v "max" {})))
    (is (= "unrequested" (v nil {"medium" 3})))
    (is (nil? (claude-effort-verdict nil nil)))
    (testing "an unreadable response row leaves only `mixed` certain"
      (doseq [[effective verdict] [[{"max" 3} "unverified"] [{"medium" 3} "unverified"] [{"max" 1 "low" 1} "mixed"]]]
        (let [r (claude-effort-verdict "max" {:effective effective :models [opus] :unparsed 1})]
          (is (= verdict (:verdict r)))
          (is (= 1 (:unparsed r)))
          (is (str/includes? (claude-effort-note r) "読めない応答行 1")))))))

(deftest unreadable-ticket-is-not-taken-as-no-request
  (doseq [[agent reads refused?] [["claude-opus" [:throw :throw :throw] true] ["claude-opus" [{} {} {}] true]
                                  ["claude-opus" [:throw {:id "BOXP-1" :claude-effort "max"}] false]
                                  ["codex" [:throw :throw :throw] false]]]
    (let [left (atom reads) started (atom nil) tmp (str (fs/create-temp-dir))]
      (with-redefs [root (constantly tmp) append-note! (fn [& _]) claude-effort-read-wait-ms 1
                    read-ticket (constantly {:text "## Conditions\n" :frontmatter {}})
                    ticket-frontmatter (fn [_] (let [r (first @left)] (swap! left rest) (if (= :throw r) (throw (ex-info "io" {})) r)))
                    run-agent-process! (fn [_ _ _ _ _ effort] (reset! started effort) {:result "done"})]
        (let [r (run-agent! "BOXP-1" :implement "In Progress" agent {:run-id "r"})]
          (is (= refused? (nil? @started)) (pr-str agent reads))
          (when refused?
            (is (= "blocked" (:result r)))
            (is (= "agent-recoverable" (wait-reason-marker (:last-message r))))
            (is (= "unreadable-ticket" (get-in (edn/read-string (slurp (str (fs/path (run-dir "BOXP-1" "r") "summary.edn")))) [:claude-effort :verdict]))))
          (when (and (not refused?) (= agent "claude-opus"))
            (is (= {:requested "max"} (:plan @started)))))))))

(defn row [id effort & [extra]]
  (json/generate-string (merge {:type "assistant" :effort effort :isSidechain false :message {:id id :model opus}} extra)))

(deftest effective-value-comes-from-the-parent-transcript
  (let [home (str (fs/create-temp-dir)) dir (fs/path home "projects" "p")
        sid "11111111-2222-3333-4444-555555555555"]
    (fs/create-dirs dir)
    (spit (str (fs/path dir (str sid ".jsonl")))
          (str/join "\n" [(row "m1" "max") (row "m1" "max") (row "m2" "max") (row "s" "low" {:isSidechain true})
                          (row "e" "low" {:message {:id "e" :model "<synthetic>"}}) "{broken \"type\":\"assistant\"" "{\"type\":\"user\"}"]))
    (is (= {:effective {"max" 2} :models [opus] :unparsed 1} (claude-effective-effort home sid)))
    (testing "missing or unusable session ids are unknown, never applied"
      (is (nil? (claude-effective-effort home nil)))
      (is (nil? (claude-effective-effort home "../../etc")))
      (is (nil? (claude-effective-effort home "99999999-2222-3333-4444-555555555555"))))
    (spit (str (fs/path dir (str sid ".jsonl"))) (row "h" nil))
    (is (= {"none" 1} (:effective (claude-effective-effort home sid))))))

;; --- run-agent! を偽の CLI で通す -------------------------------------------
(def sid "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee")
(def fake-claude
  (str "#!/usr/bin/env bash\nprintf '%s\\n' \"$@\" >>\"$FAKE_DIR/args\"; echo run >>\"$FAKE_DIR/starts\"; cat >/dev/null\n"
       "echo '{\"type\":\"system\",\"subtype\":\"init\",\"session_id\":\"" sid "\",\"model\":\"" opus "\"}'\n"
       "echo '{\"type\":\"result\",\"subtype\":\"success\",\"result\":\"work https://github.com/a/b/pull/1\\nTASK_BOARD_RESULT: done\"}'\n"))

(defn run-once
  "One real run-agent! against a fake CLI; the transcript says `effective`."
  [fm-line effective & [agent]]
  (let [tmp (str (fs/create-temp-dir {:prefix "claude-effort-"}))
        vault-dir (str tmp "/vault") config (str tmp "/config") bin (str tmp "/claude")
        script (str tmp "/run.bb") agent (or agent "claude-opus")]
    (doseq [d [(str vault-dir "/Tickets") (str vault-dir "/Boards") (str config "/projects/p") (str tmp "/root")]] (fs/create-dirs d))
    (spit (str vault-dir "/Boards/Task Board.md") "## In Progress\n\n")
    (spit (str vault-dir "/Tickets/BOXP-1.md")
          (str "---\nid: BOXP-1\nstatus: in-progress\nassignee: " agent "\n" fm-line "---\n\n# BOXP-1: t\n\n## Notes\n\n- seed\n"))
    (when effective (spit (str config "/projects/p/" sid ".jsonl") (str/join "\n" (map-indexed #(row (str "m" %1) %2) effective))))
    (spit bin fake-claude) (fs/set-posix-file-permissions bin "rwxr-xr-x")
    (fs/create-sym-link (str tmp "/codex") bin)
    (spit script (str "(System/setProperty \"babashka.file\" \"/tmp/x.bb\") (load-file \"docker/codex-workspace/task-board/task_board_runner.bb\")"
                      "(alter-var-root #'fetch-ai-ops-alerts (constantly (fn [& _] nil)))"
                      "(let [r (run-agent! \"BOXP-1\" :implement \"In Progress\" \"" agent "\" {:run-id \"r1\"})]"
                      " (spit \"" tmp "/ret\" (pr-str (select-keys r [:exit :result :last-message])))) (shutdown-agents) (System/exit 0)"))
    (let [proc @(p/process ["timeout" "60" "bb" script]
                           {:out :string :err :string
                            :extra-env {"CODEX_TASK_BOARD_VAULT" vault-dir "CODEX_TASK_BOARD_ROOT" (str tmp "/root") "CLAUDE_CONFIG_DIR" config
                                        "CODEX_TASK_BOARD_CLAUDE_BIN" bin "FAKE_DIR" tmp "PATH" (str tmp ":" (System/getenv "PATH"))
                                        "CODEX_TASK_BOARD_MODEL_CATALOG" "docker/codex-workspace/model-catalog.edn"
                                        "CODEX_TASK_BOARD_MODEL_STATE" (str tmp "/none") "CODEX_TASK_BOARD_SCRATCH_ROOT" (str tmp "/scratch")
                                        "GRAFANA_URL" "" "TASK_BOARD_VAULT_WRITER_LOCK_DIR" ""}})
          read (fn [f] (when (fs/exists? (str tmp "/" f)) (slurp (str tmp "/" f))))
          dir (str tmp "/root/runs/BOXP-1/r1")]
      {:ret (some-> (read "ret") edn/read-string) :err (str (:out proc) (:err proc))
       :args (some-> (read "args") str/split-lines) :started? (boolean (read "starts"))
       :summary (when (fs/exists? (str dir "/summary.edn")) (edn/read-string (slurp (str dir "/summary.edn"))))
       :files (str/join (map #(slurp (str %)) (filter fs/regular-file? (fs/glob dir "**"))))
       :ticket (slurp (str vault-dir "/Tickets/BOXP-1.md"))})))

(deftest run-with-max-is-passed-and-matched
  (let [{:keys [ret args summary ticket files err]} (run-once "claude-effort: max\n" ["max" "max"])]
    (is (= "done" (:result ret)) err)
    (is (= ["--effort" "max"] (vec (take-last 2 args))))
    (is (= {:requested "max" :effective {"max" 2} :models [opus] :verdict "match"} (:claude-effort summary)))
    (is (str/includes? ticket "Claude effort: 要求=max / 実効=max×2"))
    (is (str/includes? ticket "判定=match"))
    (is (not (str/includes? files sid)) "the session id stays out of the run records")))

(deftest run-without-a-request-is-unchanged
  (let [{:keys [ret args summary ticket err]} (run-once "" ["medium"])]
    (is (= "done" (:result ret)) err)
    (is (not (some #{"--effort"} args)))
    (is (= {:requested nil :effective {"medium" 1} :models [opus] :verdict "unrequested"} (:claude-effort summary)))
    (is (not (str/includes? ticket "Claude effort")))))

(deftest mismatch-stops-for-the-owner-and-keeps-the-work
  (let [{:keys [ret summary ticket err]} (run-once "claude-effort: max\n" ["medium"])]
    (is (= "blocked" (:result ret)) err)
    (is (= "mismatch" (get-in summary [:claude-effort :verdict])))
    (is (= "blocked" (:result summary)))
    (is (= "blocked" (result-marker (:last-message ret))))
    (is (= "owner-decision" (wait-reason-marker (:last-message ret))))
    (is (str/includes? (:last-message ret) "https://github.com/a/b/pull/1"))
    (is (str/includes? ticket "実効=medium×1"))))

(deftest unverified-is-said-and-does-not-stop
  (let [{:keys [ret summary ticket err]} (run-once "claude-effort: max\n" nil)]
    (is (= "done" (:result ret)) err)
    (is (= "unverified" (get-in summary [:claude-effort :verdict])))
    (is (str/includes? ticket "実効=未確認"))))

(deftest invalid-value-never-starts-claude
  (let [{:keys [ret started? summary ticket err]} (run-once "claude-effort: maximum\n" ["max"])]
    (is (false? started?) err)
    (is (= {:exit 0 :result "blocked"} (select-keys ret [:exit :result])))
    (is (= "owner-decision" (wait-reason-marker (:last-message ret))))
    (is (= {:requested "maximum" :verdict "invalid-value"} (:claude-effort summary)))
    (is (str/includes? ticket "invalid-value"))))

(deftest record-survives-later-rewrites
  (let [tmp (str (fs/create-temp-dir))]
    (with-redefs [root (constantly tmp)]
      (mark-run! "BOXP-1" "r" :succeeded {:claude-effort {:requested "max" :verdict "match"}})
      (mark-run! "BOXP-1" "r" :blocked {})
      (is (= "max" (get-in (edn/read-string (slurp (str (fs/path (run-dir "BOXP-1" "r") "summary.edn")))) [:claude-effort :requested]))))))

;; --- helper -----------------------------------------------------------------
(defn new-vault []
  (let [v (str (fs/create-temp-dir))]
    (fs/create-dirs (fs/path v "Boards")) (fs/create-dirs (fs/path v "Tickets"))
    (spit (str (fs/path v "Boards" "Task Board.md")) "## Backlog\n\n## Ready\n\n## In Progress\n\n## Blocked\n\n## Done\n") v))
(defn helper! [v & args]
  @(p/process (concat ["bb" helper] args ["--vault" v "--json"])
              {:out :string :err :string :extra-env {"CODEX_TASK_BOARD_RUN_ID" "" "CODEX_TASK_BOARD_TICKET" ""}}))
(defn ticket [v] (slurp (str (fs/path v "Tickets" "BOXP-1.md"))))
(defn board [v] (slurp (str (fs/path v "Boards" "Task Board.md"))))

(deftest helper-sets-changes-and-clears
  (let [v (new-vault)]
    (is (zero? (:exit (helper! v "create" "--title" "t" "--lane" "Ready" "--assignee" "claude-opus" "--claude-effort" "max"))))
    (is (str/includes? (ticket v) "\nclaude-effort: max\n"))
    (is (= "max" (get-in (json/parse-string (:out (helper! v "show" "BOXP-1")) true) [:ticket :claude-effort])))
    (let [b (board v) rev (re-find #"board_rev: .*" (ticket v))]
      (is (zero? (:exit (helper! v "update" "BOXP-1" "--claude-effort" "high"))))
      (is (str/includes? (ticket v) "\nclaude-effort: high\n"))
      (is (str/includes? (ticket v) "claude-effort: max → high"))
      (is (zero? (:exit (helper! v "update" "BOXP-1" "--title" "t"))))
      (is (str/includes? (ticket v) "\nclaude-effort: high\n") "another update keeps it")
      (is (zero? (:exit (helper! v "update" "BOXP-1" "--claude-effort" "none"))))
      (is (nil? (re-find #"(?m)^claude-effort: *\S" (ticket v))))
      (is (nil? (get-in (json/parse-string (:out (helper! v "show" "BOXP-1")) true) [:ticket :claude-effort])))
      (is (= b (board v)) "card, lane and rev do not change")
      (is (= rev (re-find #"board_rev: .*" (ticket v)))))))

(deftest helper-refuses-without-writing
  (let [v (new-vault) b (board v)]
    (doseq [args [["--assignee" "claude-opus" "--claude-effort" "maximum"] ["--assignee" "claude-opus" "--claude-effort" ""]
                  ["--assignee" "claude-opus" "--claude-effort"]
                  ["--assignee" "codex-sol" "--claude-effort" "max"] ["--assignee" "claude-opus" "--claude-effort" "max" "--s1-trial" "x"]]]
      (let [r (if (= "--claude-effort" (last args))
                @(p/process (concat ["bb" helper "create" "--vault" v "--title" "t" "--lane" "Ready"] args) {:out :string :err :string})
                (apply helper! v "create" "--title" "t" "--lane" "Ready" args))]
        (is (not (zero? (:exit r))) (pr-str args))))
    (is (= b (board v)))
    (is (empty? (fs/list-dir (fs/path v "Tickets"))))
    (helper! v "create" "--title" "t" "--lane" "Backlog")
    (is (not (str/includes? (ticket v) "claude-effort")) "no flag, no key")
    (is (zero? (:exit (helper! v "update" "BOXP-1" "--claude-effort" "max"))) "boxp may hold it")
    (let [before (ticket v)]
      (is (not (zero? (:exit (helper! v "update" "BOXP-1" "--claude-effort" "ultra")))))
      (is (not (zero? (:exit (helper! v "update" "BOXP-1" "--assignee" "codex" "--claude-effort" "high")))))
      (is (= before (ticket v))))))

(let [{:keys [fail error]} (run-tests)] (System/exit (if (pos? (+ fail error)) 1 0)))
