#!/usr/bin/env bb
;; BOXP-1141: a required review that ends without a result is classified from
;; enumerated values only; transient failures are re-run once inside the gate and
;; then returned to the assignee within the existing retry budget; only failures
;; that need the Owner stay non-retryable. A provider safety refusal (cyber_policy)
;; is kept apart from transient errors: the same request is never re-sent
;; automatically (BOXP-1141 TD-01). A review that did not run never passes.
;; Expected values come from Projects/task-board-review-command-failure/spec.md
;; (Obsidian vault), not from the implementation. All data is synthetic.
(require '[clojure.test :refer [deftest is testing run-tests]] '[clojure.string :as str]
         '[babashka.fs :as fs] '[babashka.process :as p] '[cheshire.core :as json])
(System/setProperty "babashka.file" "/tmp/load-runner.bb")
(load-file "docker/codex-workspace/task-board/task_board_runner.bb")

(def pr "https://github.com/example/project/pull/9")
(def head-sha "0123456789abcdef0123456789abcdef01234567")
(def thread "01a253bc-c190-7300-8828-9ed72df713db")
(def secret-text "sk-should-never-be-copied")

(defn sessions-with
  "A temporary CODEX_HOME sessions tree holding one rollout for `thread` whose
  last task_complete carries `info` (nil = no rollout file)."
  [info]
  (let [dir (fs/create-temp-dir)
        day (doto (fs/path dir "2026" "12" "08") fs/create-dirs)]
    (when info
      (spit (str (fs/path day (str "rollout-2026-12-08T03-40-09-" thread ".jsonl")))
            (str (json/generate-string {:type "event_msg" :payload {:type "token_count"}}) "\n"
                 (json/generate-string {:type "event_msg"
                                        :payload {:type "task_complete"
                                                  :error {:message (str "flagged " secret-text)
                                                          :codex_error_info info}}}) "\n")))
    (str dir)))

(def started-out (str (json/generate-string {:type "thread.started" :thread_id thread}) "\n"))

(defn failure [proc sessions]
  (codex-review-failure proc {:sessions-dir sessions}))

(deftest classification-sources
  (testing "rule 2.1 / example 7: codex_error_info in the JSON output"
    (is (= {:code "server_overloaded" :class :transient}
           (failure {:exit 1 :out (str started-out (json/generate-string {:type "turn.failed" :error {:message "x" :codex_error_info "server_overloaded"}}) "\n") :err ""}
                    (sessions-with nil))))
    (is (= {:code "response_stream_disconnected" :class :transient}
           (failure {:exit 1 :out (str (json/generate-string {:type "error" :codex_error_info {:response_stream_disconnected {:http_status_code nil}}}) "\n") :err ""}
                    (sessions-with nil)))))
  (testing "rule 2.2 / example 7a: the provider's cybersecurity refusal text"
    (is (= {:code "cyber_policy" :class :provider-refusal}
           (failure {:exit 1 :out (str (json/generate-string {:type "turn.failed" :error {:message "This content was flagged for possible cybersecurity risk. If this seems wrong ..."}}) "\n") :err ""}
                    (sessions-with nil)))))
  (testing "rule 2.3 / example 4: input_error_code on stderr"
    (is (= {:code "input_too_large" :class :input-too-large}
           (failure {:exit 1 :out started-out
                     :err "Error: turn/start: turn/start failed: Input exceeds the maximum length of 1048576 characters. (code -32602), data: {\"input_error_code\":\"input_too_large\",\"max_chars\":1048576,\"actual_chars\":1100000}"}
                    (sessions-with nil)))))
  (testing "rule 2.4 / example 2b: the session rollout of the same thread"
    (is (= {:code "cyber_policy" :class :provider-refusal}
           (failure {:exit 1 :out started-out :err ""} (sessions-with "cyber_policy")))))
  (testing "rule 2.4: a thread id that is not a UUID is not looked up"
    (is (= {:code "unknown" :class :owner}
           (failure {:exit 1 :out (str (json/generate-string {:type "thread.started" :thread_id "../../x"}) "\n") :err ""}
                    (sessions-with "cyber_policy")))))
  (testing "rule 2.5 / examples 5, 6, 8: unknown, owner-only and malformed values"
    (is (= {:code "unknown" :class :owner} (failure {:exit 1 :out "" :err "boom"} (sessions-with nil))))
    (is (= {:code "usage_limit_exceeded" :class :owner} (failure {:exit 1 :out started-out :err ""} (sessions-with "usage_limit_exceeded"))))
    (is (= {:code "unauthorized" :class :owner} (failure {:exit 1 :out started-out :err ""} (sessions-with "unauthorized"))))
    (is (= {:code "bio_policy" :class :provider-refusal} (failure {:exit 1 :out started-out :err ""} (sessions-with "bio_policy"))))
    (is (= {:code "unknown" :class :owner} (failure {:exit 1 :out started-out :err ""} (sessions-with "Cyber Policy!"))))))

(def real-env env)

(defn fake-review!
  "Runs the gate's review step with a fake codex: `outcomes` is a vector of
  [exit last-message session-info stderr], consumed one per codex call."
  [outcomes & [{:keys [limit]}]]
  (let [run (doto (fs/path (fs/create-temp-dir) "BOXP-1" "run") fs/create-dirs)
        calls (atom 0)
        sessions (atom nil)]
    (with-redefs [run-string! (fn [cmd & _]
                                (cond
                                  (= ["gh" "pr" "diff"] (take 3 cmd)) "diff --git a/x b/x\n"
                                  (= ["gh" "repo" "view"] (take 3 cmd)) "PRIVATE\n"
                                  :else (throw (ex-info (str "unexpected command " cmd) {}))))
                  codex-sessions-dir (fn [] @sessions)
                  env (fn [k default]
                        (if (and limit (= k "CODEX_TASK_BOARD_REVIEW_TRANSIENT_RERUN_LIMIT")) limit
                            (real-env k default)))
                  p/process (fn [cmd _opts]
                              (let [[exit msg info err] (nth outcomes @calls)
                                    out-path (second (drop-while #(not= "--output-last-message" %) cmd))]
                                (swap! calls inc)
                                (reset! sessions (sessions-with info))
                                (fs/delete-if-exists out-path)
                                (when msg (spit out-path msg))
                                (delay {:exit exit :out started-out :err (or err "")})))]
      {:result (run-codex-review-with-rerun! (str run) pr {:head head-sha}) :calls @calls})))

(def clean "CODEX_REVIEW_RESULT: clean\n")
(def p1 "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P1 | a.clj:1 | wrong result\n")

(deftest gate-rerun-and-retry
  (testing "example 1: a transient error re-run once; the re-run's result decides"
    (let [{r :result n :calls} (fake-review! [[1 nil "server_overloaded"] [0 clean nil]])]
      (is (= 2 n))
      (is (true? (:ok? r)))
      (is (= 1 (:review-reruns r)))))
  (testing "example 2: failed twice -> failed, retryable, never a pass"
    (let [{r :result n :calls} (fake-review! [[1 nil "server_overloaded"] [1 nil "server_overloaded"] [0 clean nil]])]
      (is (= 2 n))
      (is (false? (:ok? r)))
      (is (= :command-error (:failure-kind r)))
      (is (= "server_overloaded" (:review-failure-code r)))
      (is (true? (:retryable? r)))
      (is (= 1 (:review-reruns r)))
      (is (= "codex-review-transient-error" (:category (pr-gate-diagnostic r))))))
  (testing "example 2b: a cyber_policy refusal is not re-sent and stops for a decision"
    (let [{r :result n :calls} (fake-review! [[1 nil "cyber_policy"] [0 clean nil]])
          d (pr-gate-diagnostic r)]
      (is (= 1 n) "the same request is never re-sent automatically")
      (is (false? (:ok? r)))
      (is (= "cyber_policy" (:review-failure-code r)))
      (is (false? (:retryable? r)))
      (is (nil? (:review-reruns r)))
      (is (= "codex-review-provider-refusal" (:category d)))
      (is (str/includes? (:detail d) "not re-sent"))
      (is (str/includes? (:detail d) "Recovery conditions"))
      (is (= "blocked" (final-status :implement "continue" 0 r)))
      (is (not (str/includes? (pr-str r) secret-text)) "no provider message text is kept")))
  (testing "example 3: findings on the re-run are ordinary findings"
    (let [{r :result} (fake-review! [[1 nil "server_overloaded"] [0 p1 nil]])]
      (is (false? (:ok? r)))
      (is (= :findings (:failure-kind r)))))
  (testing "example 4: input too large -> no re-run, retryable"
    (let [{r :result n :calls} (fake-review! [[1 nil nil "data: {\"input_error_code\":\"input_too_large\",\"max_chars\":1048576}"] [0 clean nil]])]
      (is (= 1 n))
      (is (false? (:ok? r)))
      (is (true? (:retryable? r)))
      (is (= "codex-review-input-too-large" (:category (pr-gate-diagnostic r))))))
  (testing "examples 5, 6: unknown and usage limits stay with the Owner"
    (doseq [info [nil "usage_limit_exceeded"]]
      (let [{r :result n :calls} (fake-review! [[1 nil info "opaque"] [0 clean nil]])]
        (is (= 1 n))
        (is (false? (:ok? r)))
        (is (false? (:retryable? r)))
        (is (= "codex-review-command-error" (:category (pr-gate-diagnostic r)))))))
  (testing "example 9: re-run limit 0"
    (let [{r :result n :calls} (fake-review! [[1 nil "server_overloaded"] [0 clean nil]] {:limit "0"})]
      (is (= 1 n))
      (is (false? (:ok? r)))
      (is (true? (:retryable? r)))))
  (testing "rule 3: the re-run limit is clamped to 0..2"
    (let [{n :calls} (fake-review! (vec (repeat 5 [1 nil "server_overloaded"])) {:limit "9"})]
      (is (= 3 n)))))

(deftest retry-accounting
  (let [g {:ok? false :gate :codex-review :failure-kind :command-error :url pr :head head-sha
           :review-failure-code "server_overloaded" :review-failure-class :transient :retryable? true}]
    (testing "rule 4: same PR, value and head share one retry count (stable fingerprint)"
      (is (= (retry-fingerprint (assoc g :fingerprint-key (review-failure-fingerprint-key g)))
             (retry-fingerprint (assoc g :message "other text" :fingerprint-key (review-failure-fingerprint-key g))))))
    (testing "rule 4: a retryable failure returns to the assignee; an exhausted one blocks"
      (is (= "in-progress" (final-status :implement "continue" 0 (assoc g :retry-count 1 :retry-limit 2))))
      (is (= "blocked" (final-status :implement "continue" 0 (assoc g :retry-exhausted? true))))
      (is (= "blocked" (final-status :implement "continue" 0 (assoc g :retryable? false)))))
    (testing "rule 6: the Notes record names the value and never says it passed"
      (let [[e] (review-findings-entries "BOXP-1" "r1" g {})]
        (is (= :unavailable (:kind e)))
        (is (str/includes? (:note e) "command-error:server_overloaded"))
        (is (str/includes? (:note e) "実指摘なしではない"))))
    (testing "rule 5: the retry instruction forbids working around the refusal"
      (let [d (:detail (pr-gate-diagnostic g))]
        (is (str/includes? d "not a finding"))
        (is (str/includes? d "Do not rephrase, hide or remove"))))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
