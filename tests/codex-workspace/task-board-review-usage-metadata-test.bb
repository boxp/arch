#!/usr/bin/env bb
;; BOXP-1155 (INC-14 AI-1): every review usage record (success and failure) keeps
;; non-confidential metadata: reviewer, head, attempt on that head, model, effort,
;; CLI version, request and tool counts, the cumulative session usage and the
;; failure code. No conversation, command, output or message text is kept.
;; Expected values come from the section "usage 記録の非機密メタデータ" of
;; Projects/task-board-review-command-failure/spec.md (Obsidian vault), examples
;; U1-U6, not from the implementation. All data is synthetic.
(require '[clojure.test :refer [deftest is testing run-tests]] '[clojure.string :as str]
         '[babashka.fs :as fs] '[babashka.process :as p] '[cheshire.core :as json])
(System/setProperty "babashka.file" "/tmp/load-runner.bb")
(load-file "docker/codex-workspace/task-board/task_board_runner.bb")

(def pr "https://github.com/example/project/pull/9")
(def head-sha "0123456789abcdef0123456789abcdef01234567")
(def base-sha "1111111111111111111111111111111111111111")
(def other-head "fedcba9876543210fedcba9876543210fedcba98")
(def thread "01a253bc-c190-7300-8828-9ed72df713db")
(def secret-text "sk-should-never-be-copied")

(defn jl [& events] (str (str/join "\n" (map json/generate-string events)) "\n"))

(defn token-count [total-input]
  {:type "event_msg"
   :payload {:type "token_count"
             :info {:total_token_usage {:input_tokens total-input :cached_input_tokens 100 :output_tokens 50
                                        :reasoning_output_tokens 10 :total_tokens (+ total-input 50)}
                    :last_token_usage {:input_tokens (quot total-input 2) :output_tokens 5}
                    :model_context_window 475000}}})

(defn session-text
  "A synthetic rollout: meta, context, `n` token counts (the last total is
  `total`), a response id and secret text that must never be copied, and an
  optional failure code."
  [{:keys [n total failure cli] :or {n 3 total 9000 cli "0.174.0"}}]
  (apply jl
         (concat
          [{:type "session_meta" :payload {:id thread :cli_version cli :originator "codex_exec"
                                           :instructions secret-text}}
           {:type "turn_context" :payload {:model "gpt-6.1-terra" :effort "medium" :cwd (str "/tmp/" secret-text)}}
           {:type "event_msg" :payload {:type "token_count" :info nil :rate_limits {:primary {:used_percent 3}}}}
           {:type "response_item" :payload {:type "message" :id "resp_123" :content [{:text secret-text}]}}]
          (map #(token-count (* % (quot total n))) (range 1 (inc n)))
          [{:type "event_msg"
            :payload (cond-> {:type "task_complete" :last_agent_message secret-text}
                       failure (assoc :error {:message (str "flagged " secret-text) :codex_error_info failure}))}])))

(defn exec-out
  "codex exec --json output: thread start, two commands (one failing), one MCP
  call, and a turn.completed with usage only on success."
  [ok?]
  (apply jl
         (cond-> [{:type "thread.started" :thread_id thread}
                  {:type "item.completed" :item {:id "i0" :type "reasoning" :text secret-text}}
                  {:type "item.completed" :item {:id "i1" :type "command_execution" :command (str "cat " secret-text)
                                                 :aggregated_output secret-text :exit_code 0 :status "completed"}}
                  {:type "item.completed" :item {:id "i2" :type "command_execution" :command "false"
                                                 :aggregated_output secret-text :exit_code 1 :status "failed"}}
                  {:type "item.completed" :item {:id "i3" :type "mcp_tool_call" :server "github" :tool "get"
                                                 :arguments {:q secret-text} :status "completed"}}]
           ok? (conj {:type "turn.completed" :usage {:input_tokens 9000 :cached_input_tokens 100 :output_tokens 50}})
           (not ok?) (conj {:type "turn.failed" :error {:message (str "stopped " secret-text)}}))))

(def clean "CODEX_REVIEW_RESULT: clean\n")

(defn fake-review!
  "Runs the gate's review step with a fake codex. `outcomes` is a vector of
  {:exit :msg :session (session opts or nil = no rollout) :thread}, one per
  codex call. Returns the run dir, the result and the parsed usage lines."
  [outcomes & [{:keys [run]}]]
  (let [run (or run (doto (fs/path (fs/create-temp-dir) "BOXP-1" "run") fs/create-dirs))
        calls (atom 0)
        sessions (fs/create-temp-dir)]
    (with-redefs [run-string! (fn [cmd & _]
                                (cond
                                  (= ["gh" "api"] (take 2 cmd)) "diff --git a/x b/x\n"
                                  (= ["gh" "repo" "view"] (take 3 cmd)) "PRIVATE\n"
                                  :else (throw (ex-info (str "unexpected command " cmd) {}))))
                  codex-sessions-dir (fn [] (str sessions))
                  p/process (fn [cmd _opts]
                              (let [{:keys [exit msg session] :as o} (nth outcomes @calls)
                                    out-path (second (drop-while #(not= "--output-last-message" %) cmd))
                                    day (doto (fs/path sessions "2026" "12" "08") fs/create-dirs)]
                                (swap! calls inc)
                                (doseq [f (fs/glob sessions "**.jsonl")] (fs/delete f))
                                (when session
                                  (spit (str (fs/path day (str "rollout-2026-12-08T03-40-09-" thread ".jsonl")))
                                        (session-text session)))
                                (fs/delete-if-exists out-path)
                                (when msg (spit out-path msg))
                                (delay {:exit exit :out (if (contains? o :out) (:out o) (exec-out (zero? exit)))
                                        :err (str "error " secret-text)})))]
      (let [r (run-codex-review-with-rerun! (str run) pr {:head head-sha :base base-sha})
            f (fs/path run "codex-review-example__project-9-usage.jsonl")
            text (slurp (str f))]
        {:run run :result r :text text
         :lines (mapv #(json/parse-string % true) (str/split-lines text))}))))

(deftest u1-success
  (let [{[u] :lines text :text} (fake-review! [{:exit 0 :msg clean :session {:n 3 :total 9000}}])]
    (is (= "codex-review-usage/v1" (:schema u)))
    (is (= "codex" (:reviewer u)))
    (is (= head-sha (:head_sha u)))
    (is (= 1 (:attempt_on_head u)))
    (is (= "gpt-6.1-terra" (:model u)))
    (is (= "medium" (:reasoning_effort u)))
    (is (= "0.174.0" (:cli_version u)))
    (is (= 3 (:model_requests u)) "token_count events without info are not requests")
    (is (= 9000 (get-in u [:session_usage :input_tokens])))
    (is (= 4500 (:last_request_input_tokens u)))
    (is (= {:command 2 :mcp 1 :web_search 0} (:tool_calls u)))
    (is (= 1 (:failed_commands u)))
    (is (= "read" (:session_status u)))
    (is (string? (:started_at u)))
    (is (not (contains? u :review_failure_code)) "success: the failure code is omitted")
    (testing "existing fields keep their meaning"
      (is (= pr (:pr_url u)))
      (is (= 0 (:exit_code u)))
      (is (= thread (:thread_id u)))
      (is (= "recorded" (:usage_status u)))
      (is (= 9000 (get-in u [:usage :input_tokens])))
      (is (integer? (:duration_ms u))))
    (testing "U6: no raw text and no response id"
      (is (not (str/includes? text secret-text)))
      (is (not (str/includes? text "resp_123")))
      (is (not (str/includes? text "/tmp/"))))))

(deftest u2-cyber-policy-failure
  (let [{[u] :lines text :text r :result}
        (fake-review! [{:exit 1 :session {:n 9 :total 90000 :failure "cyber_policy"}}])]
    (is (= "cyber_policy" (:review-failure-code r)))
    (is (= 1 (:exit_code u)))
    (is (nil? (:usage u)))
    (is (= "unrecorded" (:usage_status u)))
    (is (= "cyber_policy" (:review_failure_code u)))
    (is (= 90000 (get-in u [:session_usage :input_tokens])) "the cumulative input survives a failure")
    (is (= 9 (:model_requests u)))
    (is (= "gpt-6.1-terra" (:model u)))
    (is (= "0.174.0" (:cli_version u)))
    (is (= head-sha (:head_sha u)))
    (is (= {:command 2 :mcp 1 :web_search 0} (:tool_calls u)))
    (is (not (str/includes? text secret-text)) "U6: no message, stderr or command text")))

(deftest u3-transient-rerun-is-a-second-attempt
  (let [{[a b :as lines] :lines} (fake-review! [{:exit 1 :session {:failure "server_overloaded"}}
                                                {:exit 0 :msg clean :session {}}])]
    (is (= 2 (count lines)))
    (is (= [1 2] (map :attempt_on_head lines)))
    (is (= "server_overloaded" (:review_failure_code a)))
    (is (not (contains? b :review_failure_code)))))

(deftest u4-earlier-run-on-the-same-head
  (let [ticket-dir (fs/path (fs/create-temp-dir) "BOXP-1")
        earlier (doto (fs/path ticket-dir "run-0") fs/create-dirs)
        run (doto (fs/path ticket-dir "run-1") fs/create-dirs)]
    (spit (str (fs/path earlier "codex-review-example__project-9-usage.jsonl"))
          (jl {:schema "codex-review-usage/v1" :pr_url pr :head_sha head-sha :exit_code 1}
              {:schema "codex-review-usage/v1" :pr_url pr :head_sha other-head :exit_code 0}
              {:schema "codex-review-usage/v0" :pr_url pr :exit_code 0}))
    (let [{[u] :lines} (fake-review! [{:exit 0 :msg clean :session {}}] {:run run})]
      (is (= 2 (:attempt_on_head u))))))

(deftest u5-no-session-record
  (let [{[u] :lines} (with-redefs [codex-review-model-profile-args (fn [] ["--model" "gpt-test" "-c" "model_reasoning_effort=high"])]
                       (fake-review! [{:exit 0 :msg clean :session nil}]))]
    (is (= "missing" (:session_status u)))
    (is (= "gpt-test" (:model u)) "falls back to the requested model")
    (is (= "high" (:reasoning_effort u)))
    (is (not (contains? u :cli_version)))
    (is (not (contains? u :model_requests)))
    (is (not (contains? u :session_usage)))))

(deftest u1-rule1-malformed-strings-are-omitted
  (let [{[u] :lines} (with-redefs [codex-review-model-profile-args (fn [] ["--model" "gpt test; rm -rf /"])]
                       (fake-review! [{:exit 0 :msg clean :session nil}]))]
    (is (not (contains? u :model)))))

(deftest rule1-cli-version-shape
  (testing "規則 1: 版は英数字と . _ : - + で 64 文字以内なら残す"
    (let [v (str "0.175.0_rc:" (apply str (repeat 53 "a")))]
      (is (= 64 (count v)))
      (let [{[u] :lines} (fake-review! [{:exit 0 :msg clean :session {:cli v}}])]
        (is (= v (:cli_version u))))))
  (testing "65 文字以上・空白入りは省略"
    (doseq [v [(apply str (repeat 65 "1")) "0.1 beta"]]
      (let [{[u] :lines} (fake-review! [{:exit 0 :msg clean :session {:cli v}}])]
        (is (not (contains? u :cli_version)))))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
