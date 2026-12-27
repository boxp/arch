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

;; --- BOXP-887: the PR state could not be read (spec section of the same name) ---

(def ok-check {:name "t" :status "COMPLETED" :conclusion "SUCCESS"})
(defn pr-json [& [checks]]
  (json/generate-string {:url pr :state "OPEN" :isDraft false :mergeStateStatus "CLEAN"
                         :headRefOid head-sha :baseRefOid head-sha
                         :statusCheckRollup (or checks [ok-check])}))
(defn gh-fail [err & [exit]] {:exit (or exit 1) :err err})
(def http-502 (gh-fail "HTTP 502: Bad Gateway (https://api.github.com/graphql)"))
(def http-401 (gh-fail "HTTP 401: Bad credentials (https://api.github.com/graphql)\nTry authenticating with:  gh auth login -h github.com"))
(def refused (gh-fail "Post \"https://api.github.com/graphql\": proxyconnect tcp: dial tcp 127.0.0.1:9: connect: connection refused"))
(def no-pr (gh-fail "GraphQL: Could not resolve to a PullRequest with the number of 9. (repository.pullRequest)"))

(defn with-gh
  "Run `f` with a scripted `gh pr view`: each outcome is the stdout (a string)
  or a failure {:exit :err}. The clock only moves by the gate's own sleeps."
  [outcomes f & [{:keys [timeout] :or {timeout 1800}}]]
  (let [calls (atom []) sleeps (atom []) now (atom 0) logs (atom [])]
    (with-redefs [run-string! (fn [args & _]
                                (let [o (nth outcomes (count @calls))]
                                  (swap! calls conj args)
                                  (if (string? o) o
                                      (throw (ex-info (str "command failed: " (str/join " " args) "\n" (:err o))
                                                      (assoc o :args args))))))
                  gate-now-ms (fn [] @now)
                  gate-sleep! (fn [s] (swap! sleeps conj s) (swap! now + (* 1000 s)))
                  pr-gate-timeout-seconds (constantly timeout)
                  pr-gate-poll-seconds (constantly 15)
                  no-ci-repo? (constantly false)
                  log! (fn [& xs] (swap! logs conj (str/join " " xs)))]
      (let [r (f)] {:result r :calls @calls :sleeps @sleeps :logs @logs}))))

(defn wait-with [outcomes & [opts]] (with-gh outcomes #(wait-for-pr-state! pr) opts))
(defn lane [g] (final-status :implement "continue" 0 g))

(deftest pr-state-retrieval-is-retried
  (testing "S1: one failure, then the ordinary judgment"
    (let [{r :result :keys [calls sleeps]} (wait-with [http-502 (pr-json)])]
      (is (true? (:ok? r)))
      (is (= head-sha (:head r)))
      (is (= 2 (count calls)))
      (is (= [15] sleeps))))
  (testing "S2: two failures, then a CI failure is still a CI failure"
    (let [{r :result :keys [sleeps]} (wait-with [refused (gh-fail "HTTP 503: Service Unavailable")
                                                 (pr-json [(assoc ok-check :conclusion "FAILURE")])])]
      (is (= [:ci :check-failure false] ((juxt :gate :failure-kind :ok?) r)))
      (is (= [15 30] sleeps))))
  (testing "S3: the limit ends in a failed, retryable gate"
    (let [{r :result :keys [calls]} (wait-with [http-502 http-502 http-502 (pr-json)])
          d (pr-gate-diagnostic r)]
      (is (= 3 (count calls)))
      (is (false? (:ok? r)))
      (is (= "in-progress" (lane r)))
      (is (= {:gate "pr-gate" :category "pr-gate-api-error" :pr-url pr :failure-stage "pr-state"
              :failure-code "server-error" :http-status 502 :attempts 3}
             (select-keys d [:gate :category :pr-url :failure-stage :failure-code :http-status :attempts])))))
  (testing "S6: a readable answer resets the count"
    (let [{r :result :keys [calls]} (wait-with [http-502 http-502 (pr-json [{:name "t" :status "IN_PROGRESS"}])
                                                http-502 http-502 (pr-json)])]
      (is (true? (:ok? r)))
      (is (= 6 (count calls)))))
  (testing "S7: no retry that could outlast the gate deadline"
    (let [{r :result :keys [calls sleeps]} (wait-with [http-502 (pr-json)] {:timeout 40})]
      (is (false? (:ok? r)))
      (is (= 1 (count calls) (:attempts (pr-gate-diagnostic r))))
      (is (= [] sleeps)))
    (is (true? (:ok? (:result (wait-with [http-502 (pr-json)] {:timeout 45}))))))
  (testing "rule 3: every call has its own time limit"
    (is (= ["timeout" "-k" "5" "30" "gh" "pr" "view" pr] (take 8 (first (:calls (wait-with [(pr-json)]))))))))

(deftest pr-state-failure-kinds
  (doseq [[outcome kind status expected-lane]
          [[(gh-fail "" 124) "timeout" nil "in-progress"]
           [(gh-fail "" 137) "timeout" nil "in-progress"]
           ["{\"url\":" "invalid-response" nil "in-progress"]
           ["" "invalid-response" nil "in-progress"]
           ["[]" "invalid-response" nil "in-progress"]
           [(gh-fail "HTTP 429: Too Many Requests") "rate-limit" 429 "in-progress"]
           [(gh-fail "HTTP 403: API rate limit exceeded for user ID 1. (https://api.github.com/graphql)") "rate-limit" 403 "in-progress"]
           [(gh-fail "HTTP 403: You have exceeded a secondary rate limit") "rate-limit" 403 "in-progress"]
           [(gh-fail "GraphQL: API rate limit exceeded for user ID 1.") "rate-limit" nil "in-progress"]
           [http-502 "server-error" 502 "in-progress"]
           [(gh-fail "non-200 OK status code: 504 Gateway Timeout body: \"\"") "server-error" 504 "in-progress"]
           [(gh-fail "GraphQL: Something went wrong while executing your query.") "server-error" nil "in-progress"]
           [http-401 "auth" 401 "blocked"]
           [(gh-fail "To get started with GitHub CLI, please run:  gh auth login" 4) "auth" nil "blocked"]
           [(gh-fail "HTTP 403: Resource not accessible by personal access token") "permission" 403 "blocked"]
           [(gh-fail "GraphQL: Resource not accessible by integration (repository.pullRequest)") "permission" nil "blocked"]
           [(gh-fail "GraphQL: Resource protected by organization SAML enforcement.") "permission" nil "blocked"]
           [no-pr "not-found" nil "blocked"]
           [(gh-fail "GraphQL: Could not resolve to a Repository with the name 'a/b'. (repository)") "not-found" nil "blocked"]
           [(gh-fail "HTTP 404: Not Found (https://api.github.com/x)") "not-found" 404 "blocked"]
           [refused "network" nil "in-progress"]
           [(gh-fail "error connecting to api.github.com\ncheck your internet connection or https://githubstatus.com") "network" nil "in-progress"]
           [(gh-fail "Post \"https://api.github.com/graphql\": net/http: TLS handshake timeout") "network" nil "in-progress"]
           [(gh-fail "Post \"https://api.github.com/graphql\": unexpected EOF") "network" nil "in-progress"]
           [(gh-fail "something new") "unknown" nil "in-progress"]]]
    (let [r (:result (wait-with [outcome outcome outcome])) d (pr-gate-diagnostic r)]
      (is (= [false kind status 3 expected-lane]
             [(:ok? r) (:failure-code d) (:http-status d) (:attempts d) (lane r)])
          (pr-str outcome))))
  (testing "S5: only an unbroken run of owner-only kinds stops for the Owner"
    (doseq [[outcomes kind expected] [[[http-502 http-401 http-401] "server-error" "in-progress"]
                                      [[http-401 http-401 refused] "network" "in-progress"]
                                      [[http-401 no-pr http-401] "auth" "blocked"]]]
      (let [r (:result (wait-with outcomes))]
        (is (= [kind expected] [(:failure-code (pr-gate-diagnostic r)) (lane r)]))))))

(deftest pr-state-failure-accounting
  (let [gate (fn [err] (:result (wait-with (repeat 3 (gh-fail err)))))
        a (gate "HTTP 502: Bad Gateway request 1") b (gate "HTTP 503: request 2")]
    (testing "S9: one retry count per PR and kind, whatever the text"
      (is (= (retry-fingerprint a) (retry-fingerprint b)))
      (is (not= (retry-fingerprint a) (retry-fingerprint (gate "connection refused"))))
      (is (not= (retry-fingerprint a) (retry-fingerprint (assoc a :url (str pr "0"))))))
    (testing "rule 6: the existing limits stop it"
      (is (= "blocked" (lane (assoc a :retry-exhausted? true))))
      (is (= "blocked" (lane (assoc a :budget-exhausted? true)))))
    (is (= "result-unknown" (gate-failure-class a)))
    (is (= "unknown" (:correction_class (gate-correction a))))))

(deftest pr-state-failure-in-the-whole-gate
  (let [pr2 "https://github.com/example/project/pull/10"
        secret "ghp_shouldneverbecopied0123456789"
        leak (gh-fail (str "HTTP 502: Bad Gateway (https://api.github.com/x?access=" secret "&q=hidden-query) token " secret))
        reviewed (fn [_ u & _] {:ok? true :url u :reviewed-head head-sha :gate-results [["codex-review" "pass"]]})
        dir (fs/create-temp-dir)]
    (testing "S8, S10: the failing PR, the passed one, and no raw text anywhere"
      (with-redefs [run-codex-review-with-rerun! reviewed
                    run-dir (constantly (str dir))]
        (let [{g :result :keys [logs]} (with-gh [(pr-json) leak leak leak]
                                         #(review-gate! (str dir) (str pr " " pr2 "?x=hidden-query") "BOXP-1"))
              g (assoc g :diagnostic (persist-pr-gate-diagnostic! "BOXP-1" "r1" g))
              kept (persisted-review-gate g)
              prompt (with-redefs [latest-pr-gate-retry (constantly {:pr-url (:url g) :gate "pr-gate" :diagnostic (:diagnostic g)
                                                                     :message (persisted-review-gate-reason g)})]
                       (pr-gate-retry-prompt "BOXP-1"))
              everything (str (pr-str g) (pr-str kept) prompt (str/join "\n" logs)
                              (slurp (str (fs/path dir "pr-gate-diagnostic.edn"))))]
          (is (= [false :pr-gate pr2] ((juxt :ok? :gate :url) kept)))
          (is (= [pr] (:checked-pr-urls kept)))
          (is (= {pr head-sha} (:checked-pr-heads kept)))
          (is (some #{["codex-review" "pass"]} (:gate-results g)))
          (is (= ["pr-gate" "fail"] (last (:gate-results g))))
          (is (= ["pr-state" "server-error" 502 3]
                 ((juxt :gate-failure-stage :gate-failure-code :gate-http-status :gate-attempts) kept)))
          (is (str/includes? prompt "not a pass"))
          (is (not (re-find #"ghp_|hidden-query|Bad Gateway" everything))))))
    (testing "rule 8: an unexpected exception stays blocked and names stage, kind and PR"
      (with-redefs [run-codex-review-with-rerun! (fn [& _] (throw (ex-info (str "command failed: gh\nHTTP 502: " secret)
                                                                          {:exit 1 :err (str "HTTP 502: " secret)})))]
        (let [g (:result (with-gh [(pr-json)] #(review-gate! (str dir) pr "BOXP-1"))) d (pr-gate-diagnostic g)]
          (is (= "blocked" (lane g)))
          (is (= ["pr-gate-api-error" "codex-review" "server-error" 502 pr]
                 ((juxt :category :failure-stage :failure-code :http-status :pr-url) d)))
          (is (not (str/includes? (str (pr-str g) (pr-str d)) secret))))))
    (testing "S13: an unexpected exception on the second PR keeps what the first one passed"
      (with-redefs [run-codex-review-with-rerun! (fn [_ u & _]
                                                   (if (= u pr)
                                                     (assoc (reviewed nil u) :low-priority-findings {:count 1 :paths ["low.md"]})
                                                     (throw (ex-info "command failed: gh" {:exit 1 :err "HTTP 502"}))))]
        (let [g (:result (with-gh [(pr-json) (pr-json)] #(review-gate! (str dir) (str pr " " pr2) "BOXP-1")))]
          (is (= "blocked" (lane g)))
          (is (= [pr2 "codex-review"] ((juxt :url :gate-failure-stage) g)))
          (is (= [pr] (:checked-pr-urls g)))
          (is (= {pr head-sha} (:checked-pr-heads g)))
          (is (= [pr pr2] (:pr-urls g)))
          (is (= [] (:merged-pr-urls g)))
          (is (= {:count 1 :paths ["low.md"]} (select-keys (:passed-low-priority-findings g) [:count :paths])))
          (is (some #{["codex-review" "pass"]} (:gate-results g)))
          (is (= ["pr-gate" "fail"] (last (:gate-results g)))))))))

(deftest a-silent-gh-is-stopped
  (testing "S12: a real process that never answers is cut off by the per-call limit"
    (let [bin (fs/create-temp-dir) gh (fs/path bin "gh")]
      (spit (str gh) "#!/bin/sh\nexec sleep 60\n")
      (fs/set-posix-file-permissions gh "rwxr-xr-x")
      (let [run run-string! started (System/currentTimeMillis)]
        (with-redefs [pr-view-timeout-seconds 1
                      run-string! (fn [args opts] (run args (assoc opts :extra-env {"PATH" (str bin ":" (System/getenv "PATH"))})))]
          (is (= "timeout" (:kind (try (pr-view pr) (catch Exception e (ex-data e))))))
          (is (< (- (System/currentTimeMillis) started) 20000)))))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
