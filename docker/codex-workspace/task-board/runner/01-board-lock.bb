
(def lane->status
  {"Backlog" "backlog"
   "Ready" "ready"
   "In Progress" "in-progress"
   ;; BOXP-883: a card waiting for a machine-checkable condition (time, other
   ;; tickets). Never started (`candidate-action`); only the wait sweep moves it.
   "Waiting" "waiting"
   "Blocked" "blocked"
   "Done" "done"})

;; BOXP-395: the Review lane is retired. `lane->status` / `status->lane` are the
;; current lane set, so nothing can be moved to Review any more. A card still
;; sitting under a leftover `## Review` heading (migration in progress, or an
;; old helper) stays readable as the legacy status "review" so it is neither
;; lost nor silently re-created.
(def legacy-lane->status (assoc lane->status "Review" "review"))

(def status->lane
  (into {} (map (fn [[lane status]] [status lane]) lane->status)))

(def default-vault "/home/boxp/Documents/obsidian-headless/BOXP")
(def default-root "/home/boxp/.codex-task-board")
(def assignee->model
  ;; Model performance order: gpt-6.3-astra > gpt-6.2-sol > gpt-6.1-terra > gpt-5.6-luna.
  ;; codex (default) / codex-terra route to GPT-6.1 Terra, the cost-efficient default.
  ;; codex-sol / codex-full route to gpt-6.2-sol (GPT-6.2 Sol, BOXP-881; rollback target gpt-6.1-sol; complex tasks only).
  ;; codex-mini routes to Luna (lightweight tier).
  ;; codex-astra routes to gpt-6.3-astra (GPT-6.3 Astra, BOXP-1213; needs codex-cli >= 0.177; rollback target gpt-6-astra; most capable, highest cost).
  {"codex"       "gpt-6.1-terra"
   "codex-sol"   "gpt-6.2-sol"
   "codex-full"  "gpt-6.2-sol"
   "codex-terra" "gpt-6.1-terra"
   "codex-mini"  "gpt-5.6-luna"
   "codex-astra" "gpt-6.3-astra"})

(def reasoning-levels #{"minimal" "low" "medium" "high" "xhigh"})

;; I1 introduces only a structural validator. Activation requires the later
;; authenticated control/writer gates; no environment value can enable it here.
(defn autonomy-v2-enabled? [] false)

;; codex-astra (gpt-6.3-astra) is kept to only low/medium/high reasoning efforts.
(def astra-reasoning-levels #{"low" "medium" "high"})

;; gpt-6.2-sol (like gpt-6.1-sol) has no minimal effort; runner exposes low/medium/high/xhigh.
(def sol-reasoning-levels #{"low" "medium" "high" "xhigh"})

;; Per-assignee override; assignees not listed here accept all reasoning-levels.
(def assignee->reasoning-levels
  {"codex-astra" astra-reasoning-levels
   "codex-sol"   sol-reasoning-levels
   "codex-full"  sol-reasoning-levels})

(def board-mutex (Object.))
(def log-mutex (Object.))

;; Fixed pool of 256 lock objects (striped locking). Serializes all ticket-scoped
;; mutations in this JVM, including frontmatter / Notes writes and the process-shared
;; lock guard, with bounded memory regardless of the number of distinct ticket IDs.
(def ^:private ticket-lock-stripes
  (vec (repeatedly 256 #(Object.))))

(def ^:private owner-lock-stripes
  (vec (repeatedly 256 #(Object.))))

(defn ticket-mutex [ticket-id]
  (nth ticket-lock-stripes
       (Math/floorMod (.hashCode (str ticket-id)) (count ticket-lock-stripes))))

(defn owner-mutex [owner]
  (nth owner-lock-stripes
       (Math/floorMod (.hashCode (str owner)) (count owner-lock-stripes))))

(defn log! [message]
  (locking log-mutex
    (println message)))

(defn env [k default]
  (or (System/getenv k) default))

;; BOXP-918 / BOXP-941 review: deterministic stop-position sweep. Unset in
;; deployment. CODEX_TASK_BOARD_TEST_HALT_AT_WRITE=N ends the process (as a
;; kill would, no cleanup) right before the N-th durable write of the run
;; state or the vault; CODEX_TASK_BOARD_TEST_HALT_TRACE=<file> lists the writes.
(def ^:private test-halt-writes (atom 0))

(defn test-halt-point! [label]
  (let [at (some-> (System/getenv "CODEX_TASK_BOARD_TEST_HALT_AT_WRITE") parse-long)
        trace (System/getenv "CODEX_TASK_BOARD_TEST_HALT_TRACE")]
    (when (or at trace)
      (let [n (swap! test-halt-writes inc)]
        (when trace (spit trace (str n " " label "\n") :append true))
        (when (= at n)
          (.halt (Runtime/getRuntime) 137))))))

;; BOXP-270: Task Board -> Hermes event outbox. The module lives next to this
;; script and is loaded lazily; a missing or broken module only disables event
;; recording and never affects a run. The runner only writes outbox files: the
;; signed delivery runs in the dispatcher container (task_board_events.bb loop).
(def events-module-path
  (str (fs/path (fs/parent (fs/canonicalize runner-entry-file)) "task_board_events.bb")))

(def events-module-loaded?
  (delay
    (try
      (load-file events-module-path)
      true
      (catch Exception e
        (log! (str "event outbox module unavailable (" events-module-path "): " (.getMessage e)))
        false))))

;; BOXP-976: old done cards move to `Boards/Task Board Archive/` (board_archive.bb).
(def board-archive-module-path (str (fs/path (fs/parent (fs/canonicalize runner-entry-file)) "board_archive.bb")))
(def board-archive-loaded?
  (delay (try (load-file board-archive-module-path) true
              (catch Throwable e (log! (str "board archive module unavailable: " (.getMessage e))) false))))
(defn board-archive-fn [sym] (when @board-archive-loaded? (resolve (symbol "board-archive" (name sym)))))

(def todo-module-path (str (fs/path (fs/parent (fs/canonicalize runner-entry-file)) "task_board_todos.bb")))
(def todo-module-loaded?
  (delay (try (load-file todo-module-path) true
              (catch Throwable e (log! (str "todo module unavailable: " (.getMessage e))) false))))
(declare ticket-path)
(defn todo-view [ticket-id]
  (when @todo-module-loaded?
    (try ((resolve 'task-board-todos/ticket-view) (slurp (str (ticket-path ticket-id))))
         (catch Throwable e (log! (str "todo view unavailable: " (.getMessage e))) nil))))

(def localllm-docs-module-path
  (str (fs/path (fs/parent (fs/canonicalize runner-entry-file)) "localllm_docs.bb")))

(def localllm-docs-module-loaded?
  ;; BOXP-277: document-update route for `assignee: localllm`. Loaded lazily so a
  ;; broken module can never affect the cloud routes.
  (delay
    (try
      (load-file localllm-docs-module-path)
      true
      (catch Exception e
        (log! (str "localllm docs module unavailable (" localllm-docs-module-path "): " (.getMessage e)))
        false))))

(defn record-task-board-event-strict!
  "Like record-task-board-event!, but a failed outbox write throws, so a
  caller that must not lose the notification can keep its retry state
  (BOXP-826 resume check). A duplicate inside the dedupe window is success."
  [ticket-id run-id from-status to-status result]
  (test-halt-point! "event-strict")
  (when (= "true" (env "CODEX_TASK_BOARD_EVENTS_ENABLED" "true"))
    ;; An enabled outbox whose module cannot be loaded did not record the
    ;; event: fail like a write failure (codex review of arch#15920).
    (when-not @events-module-loaded?
      (throw (ex-info "event outbox module unavailable" {})))
    (when (= "true" (System/getenv "CODEX_TASK_BOARD_TEST_FAIL_RESUME_EVENT"))
      ;; Deterministic black-box failure hook; unset in deployment.
      (throw (ex-info "forced resume event write failure" {})))
    ((resolve 'task-board-events/record-run-event!) ticket-id run-id from-status to-status result)))

(defn record-task-board-event!
  "Record a minimal event after a run's final transition was committed. Only
  blocked / done transitions are triggers; the module skips the rest."
  [ticket-id run-id from-status to-status result]
  (test-halt-point! "event")
  (when (= "true" (env "CODEX_TASK_BOARD_EVENTS_ENABLED" "true"))
    (try
      (when @events-module-loaded?
        ((resolve 'task-board-events/record-run-event!) ticket-id run-id from-status to-status result))
      (catch Exception e
        (log! (str "event outbox record failed for " ticket-id "/" run-id ": " (.getMessage e)))))))

(defn record-fallback-waiting-event!
  "BOXP-903 N6: the one event of a run that entered Waiting on a time-less
  external hold (spec 14 C5'). Same failure handling as the run events."
  [ticket-id run-id from-status]
  (when (= "true" (env "CODEX_TASK_BOARD_EVENTS_ENABLED" "true"))
    (try
      (when @events-module-loaded?
        ((resolve 'task-board-events/record-fallback-waiting-event!) ticket-id run-id from-status))
      (catch Exception e
        (log! (str "event outbox record failed for " ticket-id "/" run-id ": " (.getMessage e)))))))

;; BOXP-360: metadata-only AI ops ledger. Loaded lazily like the event outbox;
;; a missing or broken module, a full disk or a privacy rejection only loses
;; (and counts) observation events and never affects a run.
(def ai-ops-module-path
  (str (fs/path (fs/parent (fs/canonicalize runner-entry-file)) "ai_ops_ledger.bb")))

(def ai-ops-module-loaded?
  (delay
    (try
      (load-file ai-ops-module-path)
      true
      (catch Exception e
        (log! (str "ai ops ledger module unavailable (" ai-ops-module-path "): " (.getMessage e)))
        false))))

(def conflict-module-path
  (str (fs/path (fs/parent (fs/canonicalize runner-entry-file)) "task_board_conflict.bb")))
(def conflict-module-loaded?
  (delay (try (load-file conflict-module-path) true
              (catch Throwable e (log! (str "conflict observation module unavailable: " (.getMessage e))) false))))
(defn conflict-observe! [f-sym & args]
  (try (when (and @conflict-module-loaded? ((resolve 'task-board-conflict/enabled?)))
         (with-bindings {(resolve 'task-board-conflict/*warning-handler*) log!}
           (apply (resolve f-sym) args)))
       (catch Throwable e (log! (str "conflict observation failed: " (.getMessage e))) nil)))
(defn conflict-declare-instruction [ticket-id]
  (try (when (and @conflict-module-loaded? ((resolve 'task-board-conflict/enabled?)))
         (str "Conflict observation (record only; it changes neither start nor merge): once your investigation shows what you will change, run once: bb " conflict-module-path " declare " ticket-id " --keys '<comma separated keys>' with keys like code:<repo>:<dir>, spec:<feature-or-contract>, deploy:<target>, res:<resource>. Skip it if you change nothing.\n"))
       (catch Throwable e (log! (str "conflict observation prompt failed: " (.getMessage e))) nil)))

(def subscription-module-path
  (str (fs/path (fs/parent (fs/canonicalize runner-entry-file)) "ai_subscription_usage.bb")))

(def subscription-module-loaded?
  (delay (try (load-file subscription-module-path) true
              (catch Exception e
                (log! (str "subscription module unavailable: " (.getMessage e))) false))))

(def provider-quota-module-path
  (str (fs/path (fs/parent (fs/canonicalize runner-entry-file)) "ai_provider_quota.bb")))

(def provider-quota-module-loaded?
  (delay (try (load-file provider-quota-module-path) true
              (catch Exception e
                (log! (str "provider quota module unavailable: " (.getMessage e))) false))))

;; BOXP-708: re-observation of a held usage limit (ai_quota_reprobe.bb).
(def quota-reprobe-module-path
  (str (fs/path (fs/parent (fs/canonicalize runner-entry-file)) "ai_quota_reprobe.bb")))

(def quota-reprobe-module-loaded?
  (delay (try (load-file quota-reprobe-module-path) true
              (catch Exception e
                (log! (str "quota reprobe module unavailable: " (.getMessage e))) false))))

;; BOXP-204: non-secret auth expiry metadata of the agent CLIs (ai-ops/agent-auth.prom).
(def agent-auth-module-path
  (str (fs/path (fs/parent (fs/canonicalize runner-entry-file)) "agent_auth_expiry.bb")))

(def agent-auth-module-loaded?
  (delay (try (load-file agent-auth-module-path) true
              (catch Exception e
                (log! (str "agent auth module unavailable: " (.getMessage e))) false))))

(declare root)

(defn assignee-runtime [assignee]
  (let [a (str assignee)]
    (cond (str/starts-with? a "codex") "codex-cli"
          (= "localllm" a) "localllm"
          (= "localllm-coder" a) "localllm-coder"
          (= "antigravity" a) "antigravity-cli"
          (str/blank? a) "unknown"
          :else "claude-cli")))

(defn record-ai-ops-event!
  "Append one run lifecycle fact to the AI ops ledger. `word` selects the
  ledger event id suffix; `fields` are ai-ops-event/v0 keys."
  [ticket-id run-id assignee action word fields]
  (try
    (when @ai-ops-module-loaded?
      ((resolve 'ai-ops-ledger/emit!)
       (root)
       (merge {:event_id ((resolve 'ai-ops-ledger/event-id) ticket-id run-id word)
               :task_id ticket-id
               :request_id (str "req:" ticket-id)
               :run_id run-id
               :agent assignee
               :runtime (assignee-runtime assignee)
               :action (some-> action name)}
              fields)))
    (catch Exception e
      (log! (str "ai ops ledger record failed for " ticket-id "/" run-id ": " (.getMessage e))))))

(defn gate-correction
  "Provisional rule classification of a failed review gate. Only failures
  that show a defect in the agent's output (failed CI checks, review
  findings, draft or conflicting merge state, missing PR URL) count as
  agent-system. A gate that could not evaluate (CI wait timeout, missing or
  unknown mergeStateStatus, review command error, gate API error) or a
  failure without a known kind is unknown."
  [review-gate]
  (case [(:gate review-gate) (:failure-kind review-gate)]
    ([:ci :check-failure] [:codex-review :findings])
    {:correction_class "gate_defect" :correction_origin "agent-system" :confidence "high"}
    ([:mergeability :merge-state] [:conflict :merge-state] [:pr-url nil])
    {:correction_class "gate_defect" :correction_origin "agent-system" :confidence "medium"}
    {:correction_class "unknown" :correction_origin "unknown" :confidence "low"}))

(defn gate-results
  "Individual [gate result] pairs of a review gate, excluding gate=all."
  [review-gate]
  (or (not-empty (:gate-results review-gate))
      (when (and (not (:ok? review-gate)) (:gate review-gate))
        [[(name (:gate review-gate)) "fail"]])))

(defn record-ai-ops-gate!
  "Count the review gate result and record a failed gate as a correction."
  [ticket-id run-id assignee action review-gate]
  (try
    ;; Count every individual gate result (pass / fail / skip), so a
    ;; per-gate failure rate has its successes in the denominator. A gate
    ;; result without :gate-results falls back to counting the failed gate.
    (when @ai-ops-module-loaded?
      (doseq [[gate result] (gate-results review-gate)]
        ((resolve 'ai-ops-ledger/record-gate!) (root) gate result)))
    ;; gate="all" is the overall denominator: count every evaluated result,
    ;; failures included, or the overall failure rate is understated.
    (when (and @ai-ops-module-loaded? (not (:ok? review-gate)))
      ((resolve 'ai-ops-ledger/record-gate!) (root) "all" false))
    ;; A gate that checked nothing (TASK_BOARD_REVIEW_PR: none, or only
    ;; already-merged PRs) is counted as skip, not pass.
    (when (and @ai-ops-module-loaded? (:ok? review-gate))
      ((resolve 'ai-ops-ledger/record-gate!) (root) "all" (if (:skipped? review-gate) "skip" "pass")))
    (catch Exception e
      (log! (str "ai ops gate record failed for " ticket-id "/" run-id ": " (.getMessage e)))))
  (when-not (:ok? review-gate)
    (record-ai-ops-event! ticket-id run-id assignee action "correction"
                          (merge {:event_type "correction"
                                  :classifier "rule"
                                  :classifier_version "correction-rules/v0"
                                  :evidence_event_ids [(str ticket-id "/" run-id ":ledger:started")]}
                                 (gate-correction review-gate)))))

(defn record-ai-ops-finish!
  "Record run.finished and, when the card moved, lane.changed."
  [ticket-id run-id assignee action from-status to-status summary-status fields]
  (record-ai-ops-event! ticket-id run-id assignee action "finished"
                        (merge {:event_type "run.finished" :status summary-status} fields))
  (when (and to-status (not= from-status to-status))
    (record-ai-ops-event! ticket-id run-id assignee action "lane"
                          {:event_type "lane.changed" :lane_from from-status :lane_to to-status})))

(defn ai-ops-run-lane
  "Lane the card is in while the run executes: Ready/Blocked (and legacy Review) cards are
  moved to In Progress at start, others (Backlog groom, In Progress) stay put."
  [status]
  (if (#{"ready" "review" "blocked"} status) "in-progress" status))

(def ai-ops-metrics-last-ms (atom 0))
(declare write-wait-metrics!)

(defn maybe-write-ai-ops-metrics!
  ;; sync? (one-shot `tick`): Babashka exits without waiting for futures, so the
  ;; SLI refresh must complete before metrics.prom is written.
  ([] (maybe-write-ai-ops-metrics! false))
  ([sync?]
  (let [now-ms (System/currentTimeMillis)]
    (when (= "false" (env "CODEX_TASK_BOARD_SUBSCRIPTION_METRICS" "true"))
      (try (fs/delete-if-exists (fs/path (root) "ai-ops/subscription-usage.prom"))
           (catch Exception e (log! (str "subscription metrics delete failed: " (.getMessage e))))))
    (when (>= (- now-ms @ai-ops-metrics-last-ms) 60000)
      (reset! ai-ops-metrics-last-ms now-ms)
      (try
        (when @ai-ops-module-loaded?
          ((resolve (if sync? 'ai-ops-ledger/refresh-sli! 'ai-ops-ledger/refresh-sli-async!))
           (root) (System/getenv "CODEX_TASK_BOARD_VAULT"))
          ((resolve 'ai-ops-ledger/write-metrics!) (root)))
        (catch Exception e (log! (str "ai ops metrics write failed: " (.getMessage e)))))
      (try
        (when (and (not= "false" (env "CODEX_TASK_BOARD_SUBSCRIPTION_METRICS" "true"))
                   @subscription-module-loaded?)
          ;; BOXP-637: opt-in Antigravity /usage refresh (at most one official
          ;; CLI call per interval, in the background unless sync?).
          (try ((resolve 'ai-subscription-usage/maybe-refresh-antigravity!) (root) sync?)
               (catch Exception e (log! (str "antigravity usage refresh failed: " (.getMessage e)))))
          ;; BOXP-1415: opt-in Grok weekly allowance refresh, same rules.
          (try ((resolve 'ai-subscription-usage/maybe-refresh-grok!) (root) sync?)
               (catch Exception e (log! (str "grok usage refresh failed: " (.getMessage e)))))
          ((resolve 'ai-subscription-usage/write-metrics!) (root)))
        (catch Exception e (log! (str "subscription metrics write failed: " (.getMessage e)))))
      (try
        (when (and (not= "false" (env "CODEX_TASK_BOARD_AGENT_AUTH_METRICS" "true"))
                   @agent-auth-module-loaded?)
          ((resolve 'agent-auth-expiry/write-metrics!) (root)))
        (catch Exception _ (log! "agent auth metrics write failed")))
      ;; BOXP-883 spec 7: Waiting observation (ai-ops/wait.prom).
      (when-not (= "false" (env "CODEX_TASK_BOARD_WAIT_METRICS" "true"))
        (write-wait-metrics!))))))

;; BOXP-737 (spec R13): lock layers. Outer locks (gate budget, owner lock guard)
;; -> ticket guard -> inner locks (recheck reservations, same-file review
;; streaks, vault writer). A thread holding an inner lock may not newly take a
;; ticket guard, and a thread holding a ticket guard or an inner lock may not
;; newly take an outer lock: such a request throws instead of waiting (fail
;; closed), so no inverse order can deadlock. Same-thread re-entry is allowed.
(def ^:private inner-lock-holds
  "Thread -> {lock-name hold-count} of the inner locks the thread holds."
  (atom {}))

(defn current-thread-inner-locks []
  (set (keys (get @inner-lock-holds (Thread/currentThread)))))

(defn with-inner-lock-hold
  "Run f while recording that the current thread holds inner lock lock-name.
  Call it inside the inner lock's critical section."
  [lock-name f]
  (let [t (Thread/currentThread)]
    (swap! inner-lock-holds update-in [t lock-name] (fnil inc 0))
    (try
      (f)
      (finally
        (swap! inner-lock-holds
               (fn [m]
                 (let [n (dec (get-in m [t lock-name] 1))
                       m (if (pos? n)
                           (assoc-in m [t lock-name] n)
                           (update m t dissoc lock-name))]
                   (if (empty? (get m t)) (dissoc m t) m))))))))

(defn lock-order-violation! [message]
  (throw (ex-info (str "lock order violation: " message)
                  {:type :user/lock-order-violation})))

(declare current-thread-holds-ticket-guard?)

(defn ensure-outer-lock-allowed! [lock-name]
  (when (current-thread-holds-ticket-guard?)
    (lock-order-violation! (str lock-name " requested while holding a ticket guard")))
  (when-let [inner (seq (current-thread-inner-locks))]
    (lock-order-violation! (str lock-name " requested while holding inner lock(s) " (str/join "," (map name (sort inner)))))))

(def false-deadlock-wait-ms 60000)

(defn retry-false-deadlock
  "BOXP-1516: call `lock!`, again while it fails with a reported deadlock, for up to
  `limit-ms`. Linux looks for fcntl lock cycles per process, not per thread, so
  another process whose heartbeat thread holds the lock we want while its run thread
  waits for one we hold looks like a cycle although every thread can go on. The
  runner's lock order (spec R11/R13 of BOXP-737) leaves no real cycle; one that
  outlasts the limit, and every other error, is thrown as before."
  [limit-ms lock!]
  (let [deadline (+ (System/nanoTime) (* 1000000 (long limit-ms)))]
    (loop []
      (let [result (try (lock!)
                        (catch java.io.IOException e
                          (if (and (re-find #"(?i)resource deadlock" (str (.getMessage e)))
                                   (< (System/nanoTime) deadline))
                            ::reported-deadlock
                            (throw e))))]
        (if (= ::reported-deadlock result)
          (do (Thread/sleep (+ 10 (rand-int 20)))
              (recur))
          result)))))

(defn lock-channel!
  "Wait for the exclusive FileLock of `channel`. Every blocking file lock of the
  runner is taken through this."
  [^java.nio.channels.FileChannel channel]
  (retry-false-deadlock false-deadlock-wait-ms #(.lock channel)))

;; BOXP-201 I3: opt-in lock shared with the helper and vault_writer.bb so that
;; Board/ticket read-modify-write cycles serialize across processes. Unset in
;; deployment, where writes behave exactly as before; every writer moves onto it
;; together at the I7 writer-generation switch.
(def vault-writer-mutex (Object.))
(def ^:dynamic *vault-writer-lock-held* false)

(defn vault-writer-lock-dir []
  (let [dir (System/getenv "TASK_BOARD_VAULT_WRITER_LOCK_DIR")]
    (when-not (str/blank? dir) dir)))

(defn with-vault-writer-lock [f]
  (let [dir (vault-writer-lock-dir)]
    (if (or (nil? dir) *vault-writer-lock-held*)
      (f)
      (locking vault-writer-mutex
        (fs/create-dirs dir)
        (with-open [file (java.io.RandomAccessFile. (str (fs/path dir "vault-writer.lock")) "rw")
                    channel (.getChannel file)]
          (let [_file-lock (lock-channel! channel)]
            (binding [*vault-writer-lock-held* true]
              (with-inner-lock-hold :vault-writer f))))))))

(defn parse-codex-assignee [assignee]
  (cond
    (contains? assignee->model assignee)
    {:base-assignee assignee}

    :else
    (when-let [[_ base-assignee reasoning-effort]
               (re-matches #"^(.*)-([^-]+)$" (or assignee ""))]
      (let [allowed-levels (get assignee->reasoning-levels base-assignee reasoning-levels)]
        (when (and (contains? assignee->model base-assignee)
                   (contains? allowed-levels reasoning-effort))
          {:base-assignee base-assignee
           :reasoning-effort reasoning-effort})))))

(def claude-builtin-models
  {"claude-fable" "claude-fable-5-2"
   "claude-opus" "claude-opus-5-5"
   "claude-sonnet" "claude-sonnet-5-5"})

(def claude-roles #{"claude-fable" "claude-opus" "claude-sonnet"})

(defn read-model-catalog [path]
  (with-open [reader (java.io.PushbackReader. (io/reader path))]
    (let [eof (Object.) value (edn/read {:eof eof} reader)]
      (when-not (identical? eof (edn/read {:eof eof} reader))
        (throw (Exception. "trailing catalog data")))
      value)))

(defn resolve-claude-model [role]
  (let [path (or (System/getenv "CODEX_TASK_BOARD_MODEL_CATALOG") "/opt/codex-workspace/model-catalog.edn")
        state-path (or (System/getenv "CODEX_TASK_BOARD_MODEL_STATE") (str (System/getProperty "user.home") "/.codex-task-board/model-updates/state.edn"))
        warn (fn [s] (binding [*out* *err*] (println (str "model catalog: " s))))
        catalog (try (let [v (read-model-catalog path)]
                       (when-not (and (= 1 (:version v)) (map? (:roles v))) (throw (Exception. "invalid catalog")))
                       (when (seq (remove claude-roles (keys (:roles v)))) (warn "unknown roles ignored")) v)
                     (catch Exception e (warn (str "using builtin: " (.getMessage e))) nil))
        entry (get-in catalog [:roles role])
        family (subs role 7)
        valid? (and (= family (:family entry)) (string? (:model entry)) (re-matches (re-pattern (str "^claude-" family "-[0-9]+-[0-9]+$")) (:model entry)))
        _ (when (and catalog (not valid?)) (warn (str "invalid role " role "; using builtin")))
        state (try (edn/read-string (slurp state-path)) (catch Exception _ {}))
        hold (get-in state [:hold role])
        hold-valid? (and valid? (string? hold) (some #{hold} [(:model entry) (:previous entry)]) (re-matches (re-pattern (str "^claude-" family "-[0-9]+-[0-9]+$")) hold))
        _ (when (and (map? (:hold state)) (contains? (:hold state) role) (not hold-valid?)) (warn (str "invalid hold for " role)))]
    (cond hold-valid? {:model hold :model-source :hold}
          valid? {:model (:model entry) :model-source :catalog}
          :else {:model (get claude-builtin-models role) :model-source :builtin})))

(defn claude-assignee? [assignee]
  (or (= "fable" assignee)
      (contains? claude-roles assignee)))

(def localllm-assignee "localllm")
(def localllm-coder-assignee "localllm-coder")

(defn localllm-assignee? [assignee]
  (= localllm-assignee assignee))

(defn todo-contract-agent?
  "Only the Claude and Codex CLI workers run under the TODO contract: they get
  its commands and hooks, and `todo-start.edn` subjects their result to the gate.
  localllm and localllm-coder get none of these, so holding them would only use
  up the continuation budget."
  [agent]
  (and (not (localllm-assignee? agent)) (not= localllm-coder-assignee agent)))

;; BOXP-630: Google Antigravity CLI (`agy`) as a Task Board worker. The runner
;; starts the official binary directly in headless mode (`agy -p`, the direct
;; scripting / CI use the Antigravity FAQ names) with the Owner's own login,
;; which the CLI keeps in its own storage. The runner never reads, copies or
;; forwards those credentials, no other coding agent drives `agy`, and the run
;; can neither switch to API-key / ADC billing nor spend AI credits.
(def antigravity-assignee "antigravity")

(defn antigravity-assignee? [assignee]
  (= antigravity-assignee assignee))

(defn supported-assignee? [assignee]
  (or (claude-assignee? assignee)
      (localllm-assignee? assignee)
      (= localllm-coder-assignee assignee)
      (antigravity-assignee? assignee)
      (some? (parse-codex-assignee assignee))))

(defn root []
  (env "CODEX_TASK_BOARD_ROOT" default-root))

(defn owner-id []
  (env "CODEX_TASK_BOARD_OWNER_ID"
       (or (System/getenv "HOSTNAME") "unknown-owner")))

(def runner-instance-id
  (env "CODEX_TASK_BOARD_RUNNER_INSTANCE_ID"
       (str (java.util.UUID/randomUUID))))

(defn safe-owner-id [value]
  (str/replace (str value) #"[^A-Za-z0-9._-]" "_"))

(defn owners-dir []
  (fs/path (root) "owners"))

(defn terminating-owners-dir []
  (fs/path (root) "terminating-owners"))

(defn lock-guards-dir []
  (fs/path (root) "lock-guards"))

(defn owner-lock-guards-dir []
  (fs/path (root) "owner-lock-guards"))

(defn owner-state-path
  ([] (owner-state-path (owner-id)))
  ([value] (fs/path (owners-dir) (str (safe-owner-id value) ".edn"))))

(defn shutdown-marker-path
  ([] (shutdown-marker-path (owner-id)))
  ([value] (fs/path (terminating-owners-dir) (str (safe-owner-id value) ".edn"))))

(defn owner-lock-guard-path [value]
  (fs/path (owner-lock-guards-dir) (str (safe-owner-id value) ".lock")))

(defn with-owner-lock-guard [value f]
  ;; Planned-shutdown marker changes and every lock acquisition for an owner must
  ;; share one cross-process critical section. Ticket guards cannot close the gap
  ;; between a directory-wide rescan and deleting the owner marker.
  (ensure-outer-lock-allowed! "owner lock guard")
  (let [guard-key (safe-owner-id value)]
    (locking (owner-mutex guard-key)
      (fs/create-dirs (owner-lock-guards-dir))
      (with-open [file (java.io.RandomAccessFile. (str (owner-lock-guard-path guard-key)) "rw")
                  channel (.getChannel file)]
        (let [_file-lock (lock-channel! channel)]
          (f))))))

(defn vault []
  (env "CODEX_TASK_BOARD_VAULT" default-vault))

(defn board-path []
  (fs/path (vault) "Boards" "Task Board.md"))

(defn tickets-dir []
  (fs/path (vault) "Tickets"))

(defn now []
  (java.time.Instant/now))

(defn now-str []
  (str (now)))

(defn today []
  (str (java.time.LocalDate/now java.time.ZoneOffset/UTC)))

(defn run-timestamp []
  (env "CODEX_TASK_BOARD_RUN_TIMESTAMP"
       (.format (java.time.format.DateTimeFormatter/ofPattern "yyyyMMdd'T'HHmmss'Z'")
                (java.time.ZonedDateTime/now java.time.ZoneOffset/UTC))))

(defn unique-run-id [timestamp]
  (str timestamp "-" (java.util.UUID/randomUUID)))

(defn run-id []
  (unique-run-id (run-timestamp)))

;; The home apply port binds this on its request thread so a
;; missing file during one write request becomes an exception (HTTP 500) and
;; does not exit the runner process with the poll loop in it.
(def ^:dynamic *fail-throws?* false)

(defn fail [message]
  (when *fail-throws?*
    (throw (ex-info (str "error: " message) {:type :fail})))
  (binding [*out* *err*]
    (println (str "error: " message)))
  (System/exit 1))

(defn ensure-root! []
  (doseq [path [(root)
                (fs/path (root) "locks")
                (fs/path (root) "runs")
                (owners-dir)
                (terminating-owners-dir)
                (lock-guards-dir)
                (owner-lock-guards-dir)]]
    (fs/create-dirs path)))

(defn read-edn-file [path fallback]
  (if (fs/exists? path)
    (edn/read-string (slurp (str path)))
    fallback))

(defn write-edn-file! [path value]
  (when (str/includes? (str path) "/runs/") (test-halt-point! (str "edn " (fs/file-name path))))
  (fs/create-dirs (fs/parent path))
  (spit (str path) (str (pr-str value) "\n")))

(defn activate-owner! []
  (with-owner-lock-guard
   (owner-id)
   #(write-edn-file! (owner-state-path)
                     {:owner-id (owner-id)
                      :instance-id runner-instance-id
                      :status :active
                      :host (or (System/getenv "HOSTNAME") "unknown")
                      :pid (.pid (java.lang.ProcessHandle/current))
                      :started-at (now-str)})))

(defn prepare-shutdown! []
  (ensure-root!)
  (with-owner-lock-guard
   (owner-id)
   (fn []
     (let [active (try
                    (read-edn-file (owner-state-path) {})
                    (catch Exception _ {}))
           instance (or (:instance-id active) runner-instance-id)
           requested-at (now-str)
           marker {:owner-id (owner-id)
                   :instance-id instance
                   :host (or (:host active) (System/getenv "HOSTNAME") "unknown")
                   :requested-at requested-at}]
       (write-edn-file! (owner-state-path)
                        (merge active
                               {:owner-id (owner-id)
                                :instance-id instance
                                :status :terminating
                                :shutdown-requested-at requested-at}))
       (write-edn-file! (shutdown-marker-path) marker)
       (log! (str "prepared shutdown for owner " (:owner-id marker)
                  ", instance=" (or (:instance-id marker) "unknown")))
       marker))))

(def shutdown-hook-installed? (atom false))

;; Set by the SIGTERM shutdown hook. `run-agent!` / `process-card!` consult it so
;; an agent that exits because the runner signalled it is recorded as an
;; interrupted run instead of a failed one, and so no lane / lock change is made
;; while the Pod is going away.
(def shutdown-requested? (atom false))

;; `process-card!` decides "still allowed to commit lane / frontmatter / lock
;; changes?" and enters its commit section under this monitor; the shutdown
;; hook raises `shutdown-requested?` under the same monitor. So either the
;; check sees the flag (and the run is recorded as interrupted), or the commit
;; has already begun and is counted in `committing-cards`, which the hook then
;; waits for (bounded). A commit is never cut in half by the flag.
(def lifecycle-commit-lock (Object.))
(def committing-cards (atom 0))

;; Wall-clock anchor of the shutdown hook (epoch millis), set once by
;; `request-shutdown!`. The commit budget below is measured from it, so the
;; wait for an in-progress lifecycle commit is bounded by the Pod's remaining
;; grace and not by the time the agent stop happened to take.
(def shutdown-started-at-ms (atom nil))

(defn request-shutdown! []
  (locking lifecycle-commit-lock
    (compare-and-set! shutdown-started-at-ms nil (System/currentTimeMillis))
    (reset! shutdown-requested? true)))

;; run-id -> java.lang.Process of the agent CLI started through `setsid`. The
;; shutdown hook signals these process groups so the agent and its descendants
;; receive TERM before PID 1 exits and the kernel SIGKILLs the whole namespace.
(def in-flight-agent-processes (atom {}))

;; Set once `stop-in-flight-agents!` has sent its final KILL pass. An agent
;; registered after that point would otherwise outlive the hook, so
;; `register-agent-process!` kills it on the spot instead of only TERMing it.
(def in-flight-agents-stopped? (atom false))

(declare kill-process-group!)

(defn register-agent-process! [run-id process]
  (swap! in-flight-agent-processes assoc run-id process)
  ;; The shutdown hook may already have signalled the registered set before
  ;; this agent was started. Re-check after registering so the agent group is
  ;; still stopped (bounded by the hook's finalize wait and the Pod grace).
  (cond
    @in-flight-agents-stopped?
    (do (kill-process-group! process "TERM")
        (kill-process-group! process "KILL"))

    @shutdown-requested?
    (kill-process-group! process "TERM")))

(defn unregister-agent-process! [run-id]
  ;; During shutdown the registry doubles as the final KILL list: keep the
  ;; entry so a TERM-resistant child of an agent that already exited is still
  ;; killed by the group KILL pass.
  (when-not @shutdown-requested?
    (swap! in-flight-agent-processes dissoc run-id)))

(defn shutdown-agent-grace-seconds []
  ;; Bounded wait for agents after TERM. Must stay well below the Pod's
  ;; terminationGracePeriodSeconds (60) minus the preStop hook time.
  (let [parsed (try
                 (Long/parseLong (env "CODEX_TASK_BOARD_SHUTDOWN_AGENT_GRACE_SECONDS" "20"))
                 (catch Exception _ 20))]
    (max 0 (min parsed 45))))

(defn kill-process-group! [process signal]
  ;; The agent is started through `setsid`, so its PID is also its process
  ;; group ID. Signalling the negative PID reaches every descendant.
  (try
    (let [result @(p/process ["/bin/kill" (str "-" signal) "--" (str "-" (.pid process))]
                             {:out :string :err :string})]
      (zero? (:exit result)))
    (catch Exception _ false)))

(defn stop-in-flight-agents! []
  ;; TERM every registered agent process group, wait up to the bounded grace,
  ;; then KILL whatever is still alive. Never waits for an LLM turn to finish.
  ;; Agents registered while this runs receive TERM from
  ;; `register-agent-process!`; the wait loop and the final KILL pass re-read
  ;; the registry so they are covered too, and anything registered after the
  ;; final pass is killed by `register-agent-process!` itself.
  (let [alive? #(.isAlive ^java.lang.Process %)
        initial (vals @in-flight-agent-processes)]
    (when (seq initial)
      (log! (str "shutdown: signalling TERM to " (count initial) " in-flight agent process group(s), grace="
                 (shutdown-agent-grace-seconds) "s"))
      (doseq [process initial]
        (kill-process-group! process "TERM"))
      (let [deadline (+ (System/currentTimeMillis) (* 1000 (shutdown-agent-grace-seconds)))]
        (loop []
          (when (and (some alive? (vals @in-flight-agent-processes))
                     (< (System/currentTimeMillis) deadline))
            (Thread/sleep 250)
            (recur)))))
    ;; Flip the flag before the final snapshot: a registration racing with the
    ;; snapshot is then either in it or kills itself.
    (reset! in-flight-agents-stopped? true)
    (let [processes (distinct (concat initial (vals @in-flight-agent-processes)))
          survivors (filter alive? processes)]
      (when (seq processes)
        (when (seq survivors)
          (log! (str "shutdown: " (count survivors) " agent process group(s) did not exit within grace; sending KILL")))
        ;; KILL the group even when the agent itself exited: a TERM-resistant or
        ;; late-created child can still be running inside the group.
        (doseq [process processes]
          (kill-process-group! process "KILL"))
        (doseq [process survivors]
          (try (.waitFor ^java.lang.Process process 2 java.util.concurrent.TimeUnit/SECONDS)
               (catch Exception _ nil)))
        (log! "shutdown: in-flight agents stopped")))))

(declare in-flight-futures)

(defn shutdown-finalize-seconds []
  ;; Bounded wait for `process-card!` threads to record their interrupted run
  ;; after the agents were stopped. Short: the next owner re-marks the run anyway.
  (let [parsed (try
                 (Long/parseLong (env "CODEX_TASK_BOARD_SHUTDOWN_FINALIZE_SECONDS" "5"))
                 (catch Exception _ 5))]
    (max 0 (min parsed 15))))

(defn shutdown-commit-budget-seconds []
  ;; How long after the hook started an in-progress lifecycle commit (lane,
  ;; frontmatter, Notes, summary, gate diagnostic / retry counter, lock) may
  ;; keep running before the hook returns anyway. A commit is local vault /
  ;; run-dir writes only, so it normally finishes in well under a second; the
  ;; budget exists for a stalled filesystem. Measured from the hook start, so
  ;; preStop (~3 s) + budget + the kubelet margin stays inside
  ;; terminationGracePeriodSeconds (60) even when the agent grace (20 s) and
  ;; the KILL wait (2 s) were fully used.
  (let [parsed (try
                 (Long/parseLong (env "CODEX_TASK_BOARD_SHUTDOWN_COMMIT_BUDGET_SECONDS" "45"))
                 (catch Exception _ 45))]
    (max 0 (min parsed 55))))

(defn shutdown-commit-deadline-ms []
  (+ (or @shutdown-started-at-ms (System/currentTimeMillis))
     (* 1000 (shutdown-commit-budget-seconds))))

(defn await-in-flight-finalization! []
  ;; Two deadlines:
  ;; - `process-card!` futures that only have to record their interrupted run
  ;;   get the short finalize window (the next owner re-marks the run anyway).
  ;; - A lifecycle commit that began before the flag was raised must not be
  ;;   cut in half (lane moved, frontmatter stale, lock released without the
  ;;   summary). It is waited for up to the shutdown commit budget measured
  ;;   from the hook start, and the future that ran it gets a fresh finalize
  ;;   window afterwards so its lock release / summary write also lands.
  ;;   Tests drive this through `committing-cards` without `in-flight-futures`.
  (let [futures (vals @in-flight-futures)
        finalize-ms (* 1000 (shutdown-finalize-seconds))
        start (System/currentTimeMillis)
        commit-deadline (max (+ start finalize-ms) (shutdown-commit-deadline-ms))
        futures-pending? (fn [] (boolean (some #(not (future-done? %)) futures)))
        committing? (fn [] (pos? @committing-cards))]
    (when (or (futures-pending?) (committing?))
      (loop [futures-deadline (+ start finalize-ms)]
        (let [t (System/currentTimeMillis)
              committing (committing?)
              futures-deadline (if committing
                                 (min commit-deadline (+ t finalize-ms))
                                 futures-deadline)]
          (when (or (and committing (< t commit-deadline))
                    (and (futures-pending?) (< t futures-deadline)))
            (Thread/sleep 100)
            (recur futures-deadline))))
      (let [pending (count (remove future-done? futures))
            committing @committing-cards]
        (cond
          (and (zero? pending) (zero? committing))
          (log! "shutdown: in-flight card processing finalized")

          (pos? committing)
          (log! (str "shutdown: " committing " lifecycle commit(s) still in progress "
                     (shutdown-commit-budget-seconds) "s after the shutdown started; exiting to stay inside "
                     "terminationGracePeriodSeconds, the next owner recovers the card through the planned-shutdown marker"))

          :else
          (log! (str "shutdown: " pending " in-flight card(s) not finalized within "
                     (shutdown-finalize-seconds) "s; the next owner records them as interrupted")))))))

(defn install-shutdown-hook! []
  (when (compare-and-set! shutdown-hook-installed? false true)
    (.addShutdownHook
     (Runtime/getRuntime)
     (Thread.
      ^Runnable
      (fn []
        ;; Persist the planned-shutdown marker first: it is what lets the next
        ;; owner recover this owner's locks even if everything below fails.
        (request-shutdown!)
        (try
          (prepare-shutdown!)
          (catch Exception e
            (binding [*out* *err*]
              (println (str "failed to prepare task-board shutdown: " (.getMessage e))))))
        (try
          (stop-in-flight-agents!)
          (catch Exception e
            (binding [*out* *err*]
              (println (str "failed to stop in-flight agents during shutdown: " (.getMessage e))))))
        (try
          (await-in-flight-finalization!)
          (catch Exception e
            (binding [*out* *err*]
              (println (str "failed to await in-flight finalization during shutdown: " (.getMessage e)))))))))))

(defn current-runner-marker? [marker]
  (and (= (owner-id) (:owner-id marker))
       (= runner-instance-id (:instance-id marker))))

(defn current-owner-marker? [marker]
  (= (owner-id) (:owner-id marker)))

(defn previous-runner-marker? [marker]
  (and (current-owner-marker? marker)
       (not (current-runner-marker? marker))))

(defn stopping-owner-state? [state]
  (and (= (owner-id) (:owner-id state))
       (contains? #{:terminating :terminated} (:status state))))

(defn draining? []
  (try
    (or (when (fs/exists? (shutdown-marker-path))
          (current-owner-marker? (read-edn-file (shutdown-marker-path) {})))
        (when (fs/exists? (owner-state-path))
          (stopping-owner-state? (read-edn-file (owner-state-path) {}))))
    (catch Exception _ false)))

(defn read-lines [path]
  (if (fs/exists? path)
    (str/split-lines (slurp (str path)))
    (fail (str "missing file: " path))))

(defn write-lines!
  "Replace `path` atomically: the content goes to a temp file in the same
  directory and is renamed over the target, so a concurrent reader (another
  runner thread, the Task Board helper, kohako-event) sees either the old or
  the new file and never a truncated one. BOXP-296 E2E: a plain `spit`
  (truncate + write) let a localllm run read a ticket whose frontmatter was
  empty for a moment and fall back to the wording rules."
  [path lines]
  (let [target (fs/path (str path))
        dir (or (fs/parent target) (fs/path "."))
        tmp (fs/path dir (str "." (fs/file-name target) "." (random-uuid) ".tmp"))
        content (str (str/join "\n" lines) "\n")]
    (test-halt-point! (str "vault " (fs/file-name target)))
    (fs/create-dirs dir)
    (try
      (spit (str tmp) content)
      (java.nio.file.Files/move tmp target
                                (into-array java.nio.file.CopyOption
                                            [java.nio.file.StandardCopyOption/ATOMIC_MOVE
                                             java.nio.file.StandardCopyOption/REPLACE_EXISTING]))
      (finally
        (fs/delete-if-exists tmp)))))

(defn section-index [lines heading]
  (first (keep-indexed (fn [idx line]
                         (when (= heading line) idx))
                       lines)))

(defn next-section-index [lines start-idx]
  (or (first (keep-indexed (fn [idx line]
                             (when (and (> idx start-idx)
                                        (re-matches #"##\s+.+\s*" line))
                               idx))
                           lines))
      (count lines)))

(defn section-range [lines lane]
  (when-let [start (section-index lines (str "## " lane))]
    {:heading start
     :body-start (inc start)
     :end (next-section-index lines start)}))

(defn card-line? [line]
  (boolean (re-matches #"\s*-\s+\[[ xX]\]\s+.*" line)))

(defn ticket-id-from-card [line]
  (second (re-find #"\[\[Tickets/(BOXP-\d+)\|" line)))

(defn attr-value [line key]
  (second (re-find (re-pattern (str "(?:^|\\s)" key "::([^\\s]+)")) line)))

(defn card-rev [card] (when-let [line (:line card)] (attr-value line "rev")))


(defn superseded-card-lines-path [ticket-id]
  (fs/path (root) "superseded-card-lines" (str ticket-id ".edn")))

(defn superseded-card-lines
  "Exact [lane line] pairs of rev-less cards this runner itself replaced on
  the Board."
  [ticket-id]
  (try (let [path (superseded-card-lines-path ticket-id)]
         (if (fs/exists? path) (set (filter vector? (edn/read-string (slurp (str path))))) #{}))
       (catch Exception _ #{})))

(defn record-superseded-card-line!
  "Remember the lane and rev-less line of a card the runner is about to
  replace, so a Board copy restored from before the replacement can be
  recognised (see rev-mismatch?)."
  [ticket-id old-card new-line]
  (when (and (:line old-card) (not= (:line old-card) new-line) (not (attr-value (:line old-card) "rev")))
    (try
      (let [path (superseded-card-lines-path ticket-id)
            current (if (fs/exists? path) (vec (filter vector? (edn/read-string (slurp (str path))))) [])
            entry [(:lane old-card) (:line old-card)]]
        (when-not (some #{entry} current)
          (fs/create-dirs (fs/parent path))
          (spit (str path) (str (pr-str (vec (take-last 32 (conj current entry)))) "\n"))))
      (catch Exception _ nil))))

(defn rev-mismatch?
  "A card whose rev:: differs from the ticket's board_rev. A card without rev::
  is legacy and normally follows its ticket, except when the ticket was moved
  to a terminal state (done / blocked) with a revision and the card is exactly
  a rev-less line this runner already replaced, still in the lane it had when
  it was replaced, while the ticket still holds the terminal transition's
  Owner assignment: nothing about that card differs from the pre-transition
  Board, so it may be an older Board copy restored by a last-writer-wins sync
  and must not be projected back (sync-revision! holds it without rewriting
  either side). A re-request that changes the card -- moved to another lane
  (e.g. Ready) or its text / assignee edited -- is followed like any other
  rev-less edit."
  [card fm]
  (let [cr (card-rev card)]
    (if cr
      (not= cr (:board_rev fm))
      (boolean (and (not (str/blank? (:board_rev fm)))
                    (#{"done" "blocked"} (:status fm))
                    (not= (:status fm) (:status card))
                    (= "boxp" (:assignee fm))
                    (contains? (superseded-card-lines (:ticket-id card)) [(:lane card) (:line card)]))))))

(def revision-mismatches (atom {}))

(defn rev-epoch
  "Epoch millis encoded in a helper revision (`<base36 millis>-<hex>`), or nil."
  [rev]
  (try (Long/parseLong (first (str/split (str rev) #"-")) 36)
       (catch Exception _ nil)))

(defn rev-mismatch-warn-seconds []
  (try (Long/parseLong (env "CODEX_TASK_BOARD_REV_MISMATCH_WARN_SECONDS" "300"))
       (catch Exception _ 300)))

(declare repair-card-revision! repair-ticket-revision! update-frontmatter! ticket-frontmatter)

(defn sync-revision!
  "BOXP-357: the helper stamps one revision on the ticket (board_rev) and its
  card (rev::). While they differ this replica holds one side of an update the
  other side of which has not arrived (or was lost to a last-writer-wins sync),
  so the stale ticket must not be rewritten nor dispatched. Normally the other
  side arrives within a few sync intervals. Only when the same pair outlives
  the warn window is the older side taken as lost and repaired from the newer
  one: a newer ticket is a complete helper write, so the card is repaired from
  it (the shared board file can be reverted by another card's write); a newer
  card repairs the ticket frontmatter. Repairing earlier would overwrite the
  helper's in-flight write of the other file. Returns false
  when consistent, true to hold the projection, or a repair fn that also holds
  it. The caller runs the fn after releasing its ticket / vault locks, because
  the board repair takes the board mutex (lock order: board mutex, vault lock)."
  [card fm]
  (let [id (:ticket-id card)
        card-rev' (card-rev card)
        ticket-rev (:board_rev fm)
        pair [card-rev' ticket-rev]]
    (if-not (rev-mismatch? card fm)
      (do (swap! revision-mismatches dissoc id) false)
      (let [entry (get (swap! revision-mismatches
                              (fn [m] (if (= pair (get-in m [id :pair])) m
                                          (assoc m id {:pair pair :first-seen (now)}))))
                       id)
            card-at (rev-epoch card-rev')
            ticket-at (rev-epoch ticket-rev)
            ticket-lane (status->lane (:status fm))
            card-assignee (attr-value (:line card) "assignee")
            expired? (> (.toNanos (java.time.Duration/between (:first-seen entry) (now)))
                        (* 1000000000 (rev-mismatch-warn-seconds)))]
        (cond
          ;; A rev-less card identical to the line this runner replaced (lane
          ;; and text) is either an older Board copy restored by sync or a user
          ;; who rebuilt exactly that line by hand; the two cannot be told
          ;; apart. Neither side is overwritten: projection and dispatch stay
          ;; held and the card is left as written. Any edit that makes the card
          ;; differ (another lane such as Ready, another assignee, or a helper
          ;; update that stamps rev::) is followed normally.
          (nil? card-rev')
          (do (when (and expired? (not (:warned? entry)))
                (swap! revision-mismatches assoc-in [id :warned?] true)
                (log! (str "WARN: " id " card equals the pre-transition rev-less line in " (:lane card)
                           " while the ticket is " (:status fm) " rev=" ticket-rev
                           "; holding projection and dispatch without rewriting the card. Move the card to Ready"
                           " or update it with the helper to re-request, or set it to the ticket's state.")))
              true)

          (and expired? ticket-at card-at (> ticket-at card-at) ticket-lane)
          (do (log! (str "WARN: assignment revision mismatch persisted for " id "; the card write was lost, repairing the card from ticket rev=" ticket-rev
                         " (card rev=" card-rev' ")"))
              (swap! revision-mismatches dissoc id)
              #(repair-card-revision! id (:status fm) (:assignee fm) ticket-rev card-rev'))

          (and expired? card-at (or (nil? ticket-at) (> card-at ticket-at)) card-assignee)
          (do (log! (str "WARN: assignment revision mismatch persisted for " id " card rev=" card-rev'
                         " ticket rev=" ticket-rev "; the ticket write was lost, repairing its frontmatter from the card"))
              (swap! revision-mismatches dissoc id)
              #(repair-ticket-revision! id {:status (:status card) :assignee card-assignee :board_rev card-rev'} ticket-rev))

          :else
          (do (when-not (:logged? entry)
                (swap! revision-mismatches assoc-in [id :logged?] true)
                (log! (str "assignment sync pending for " id ": card rev=" card-rev'
                           " ticket rev=" ticket-rev " lane=" (:lane card))))
              true))))))

(defn parse-board-cards [lines]
  (->> legacy-lane->status
       keys
       (mapcat (fn [lane]
                 (let [status (legacy-lane->status lane)]
                   (when-let [{:keys [body-start end]} (section-range lines lane)]
                     (keep-indexed
                      (fn [idx line]
                        (when (and (card-line? line) (ticket-id-from-card line))
                          {:ticket-id (ticket-id-from-card line)
                           :lane lane
                           :status status
                           :done (attr-value line "done")
                           :line line
                           :idx (+ body-start idx)}))
                      (subvec (vec lines) body-start end))))))
       vec))

(defn replace-or-add-attr [line key value]
  (let [pattern (re-pattern (str "(?:^|\\s)" key "::[^\\s]+"))]
    (if (re-find pattern line)
      (str/replace line pattern (str " " key "::" value))
      (str line " " key "::" value))))

(defn remove-attr [line key]
  (-> line
      (str/replace (re-pattern (str "(?:^|\\s)" key "::[^\\s]+")) "")
      (str/replace #"\s+" " ")
      str/trim))

(defn normalize-card-line [line status]
  (let [line (str/replace line #"^\s*-\s+\[[ xX]\]" (if (= "done" status) "- [x]" "- [ ]"))
        line (replace-or-add-attr line "status" status)
        line (if (= "done" status)
               (if (attr-value line "done") line (replace-or-add-attr line "done" (today)))
               (remove-attr line "done"))
        ;; BOXP-883: the wait summary belongs to the Waiting lane only.
        line (if (= "waiting" status) line (remove-attr line "wait"))]
    line))

(defn insert-after-heading [lines lane new-line]
  (let [{:keys [body-start]} (or (section-range lines lane)
                                 (fail (str "missing lane: " lane)))
        insertion-idx (loop [idx body-start]
                        (if (and (< idx (count lines))
                                 (str/blank? (nth lines idx)))
                          (recur (inc idx))
                          idx))]
    (vec (concat (subvec lines 0 insertion-idx)
                 [new-line]
                 (subvec lines insertion-idx)))))

(defn remove-index [lines idx]
  (vec (concat (subvec lines 0 idx) (subvec lines (inc idx)))))

(def ^:dynamic *run-revisions* nil)
(defn new-rev []
  (let [rev (str (Long/toString (System/currentTimeMillis) 36) "-" (format "%04x" (rand-int 65536)))]
    (when *run-revisions* (swap! *run-revisions* conj rev))
    rev))

(def duplicate-warnings (atom {}))
(defn duplicate-ids! [cards]
  (let [groups (group-by :ticket-id cards)
        duplicates (into {} (for [[id cs] groups :when (> (count cs) 1)]
                              [id (set (map (juxt :lane card-rev) cs))]))]
    (doseq [[id signature] duplicates :when (not= signature (get @duplicate-warnings id))]
      (log! (str "WARN duplicate board cards for " id ": " (pr-str signature))))
    (reset! duplicate-warnings duplicates)
    (set (keys duplicates))))

(defn board-conflict!
  "BOXP-847 (spec D1): a card the runner cannot move is an error of this one
  transition, not of the runner. `fail` would `System/exit` the loop and, via
  the shutdown hook, interrupt every other in-flight run (BOXP-817/804/821 on
  2026-11-29), whose agents had already finished or were mid-run."
  [ticket-id target-status message]
  (throw (ex-info message {:type :board-conflict :ticket ticket-id :target-status target-status})))

(def ^:dynamic *expect-card*
  "BOXP-883: when bound to [status rev], `move-card!` and `update-frontmatter!`
  write only if the card (resp. the ticket) is still at that lane and revision,
  checked under the lock the helper writes with. A helper move that lands in the
  middle of a wait sweep is then never overwritten; the next sweep sees it."
  nil)

(def ^:dynamic *expect-revs*
  "BOXP-918: when bound to {:ticket #{revs} :card #{revs}}, `move-card!` and
  `update-frontmatter!` write only while the ticket and the card carry one of
  those revisions (or one this runner issued during the run), re-read inside
  the ticket lock the helper writes both files under. A plan is therefore never
  written over an Owner update that lands between its check and its writes."
  nil)

(def ^:dynamic *refuse-wait-request*
  "BOXP-996 (spec 15, codex review of arch#16091): when true, `update-frontmatter!`
  throws {:type :wait-request-pending} instead of writing while the ticket holds a
  pending, unexpired wait request, re-read under the ticket lock the Hermes helper
  writes `wait_request` under. The run start claims the ticket with it."
  false)

(defonce ^{:doc "BOXP-996 (spec 15, codex review of arch#16091 head 211e18c): tickets
  between the start claim (status in-progress) and the card move. The status sync
  does not project the card (still Ready) back onto them, so the Hermes helper
  keeps refusing a request (the ticket and the card differ) until the card moves."}
  starting-tickets (atom #{}))

(declare resume-revisions)
(defn check-expected-revs! [ticket-id]
  (when *expect-revs*
    ;; BOXP-950 (spec T3): the Owner's Conditions are not read again here; a
    ;; change made after the commit is a later instruction.
    (let [{:keys [ticket card]} (resume-revisions ticket-id)
          own (or (some-> *run-revisions* deref) #{})
          ok? (fn [allowed rev] (or (contains? allowed rev) (contains? own rev)))]
      ;; Not a :board-conflict: the saved plan is kept and judged again.
      (when-not (and (ok? (:ticket *expect-revs*) ticket) (ok? (:card *expect-revs*) card))
        (throw (ex-info (str "a newer revision of " ticket-id " arrived after the transition was planned; the plan is not written") {}))))))

(declare ticket-path)
(defn with-expected-revs-lock
  "The ticket lock shared with the helper, held around a Board write that has
  `*expect-revs*` (no-op otherwise: other Board writes are unchanged)."
  [ticket-id f]
  (if-not *expect-revs*
    (f)
    (do @todo-module-loaded?
        ((or (resolve 'task-board-todos/with-lock) (fn [_ f] (f))) (ticket-path ticket-id) f))))

(defn expectation-failed! [ticket-id what]
  (throw (ex-info (str ticket-id " changed during the wait sweep (" what ")") {:type :board-conflict :ticket ticket-id})))

(defn move-card!
  ([ticket-id target-status] (move-card! ticket-id target-status nil))
  ([ticket-id target-status assignee] (move-card! ticket-id target-status assignee nil))
  ([ticket-id target-status assignee rev] (move-card! ticket-id target-status assignee rev nil))
  ([ticket-id target-status assignee rev attrs]
  ;; Lock order: ticket mutex, board mutex, vault lock, ticket file lock.
  (locking (if *expect-revs* (ticket-mutex ticket-id) board-mutex)
  (locking board-mutex
    (with-vault-writer-lock
     (fn []
      (with-expected-revs-lock
       ticket-id
       (fn []
       (check-expected-revs! ticket-id)
       (let [path (board-path)
             lines (vec (read-lines path))
             cards (filter #(= ticket-id (:ticket-id %)) (parse-board-cards lines))
             _ (when (> (count cards) 1)
                 (board-conflict! ticket-id target-status (str "duplicate board cards for " ticket-id "; cannot move")))
             card (first cards)
             target-lane (or (status->lane target-status)
                             (board-conflict! ticket-id target-status (str "invalid target status: " target-status)))]
         (when-not card
           (board-conflict! ticket-id target-status (str "ticket card not found: " ticket-id)))
         (when-let [[status rev] *expect-card*]
           (when-not (and (= status (:status card)) (= rev (card-rev card))) (expectation-failed! ticket-id "card")))
         (let [new-line (cond-> (normalize-card-line (:line card) target-status)
                          assignee (replace-or-add-attr "assignee" assignee)
                          (= ::remove-rev rev) (remove-attr "rev")
                          (string? rev) (replace-or-add-attr "rev" rev))
               new-line (reduce (fn [l [k v]] (replace-or-add-attr l k v)) new-line attrs)
               without (remove-index lines (:idx card))
               moved (insert-after-heading without target-lane new-line)]
           (record-superseded-card-line! ticket-id card new-line)
           (write-lines! path moved)))))))))))

(defn repair-card-revision!
  "Move a card to the ticket's lane and copy the ticket's assignee and
  revision onto it, in one board write (see `sync-revision!`). Skipped when
  either side changed since the mismatch was observed."
  [ticket-id target-status assignee rev expected-card-rev]
  (locking board-mutex
    (with-vault-writer-lock
     (fn []
       (let [path (board-path)
             lines (vec (read-lines path))
             cards (filter #(= ticket-id (:ticket-id %)) (parse-board-cards lines))
             _ (when (> (count cards) 1) (log! (str "WARN duplicate board cards for " ticket-id "; skipping repair")))
             card (when (= 1 (count cards)) (first cards))]
         (when (and card
                    (= expected-card-rev (card-rev card))
                    (= rev (:board_rev (ticket-frontmatter ticket-id))))
           (let [new-line (cond-> (-> (normalize-card-line (:line card) target-status)
                                      (replace-or-add-attr "rev" rev))
                            assignee (replace-or-add-attr "assignee" assignee))]
             (record-superseded-card-line! ticket-id card new-line)
             (write-lines! path (insert-after-heading (remove-index lines (:idx card))
                                                      (status->lane target-status) new-line)))))))))

(defn repair-ticket-revision!
  "Copy the card's lane status, assignee and revision onto the ticket
  frontmatter (see `sync-revision!`). Skipped when either side changed since
  the mismatch was observed."
  [ticket-id {:keys [board_rev] :as updates} expected-ticket-rev]
  (locking (ticket-mutex ticket-id)
    (with-vault-writer-lock
     (fn []
       (let [cards (filter #(= ticket-id (:ticket-id %))
                           (parse-board-cards (vec (read-lines (board-path)))))
             _ (when (> (count cards) 1) (log! (str "WARN duplicate board cards for " ticket-id "; skipping repair")))
             card (when (= 1 (count cards)) (first cards))]
         (when (and card (= board_rev (card-rev card))
                    (= expected-ticket-rev (:board_rev (ticket-frontmatter ticket-id))))
           (update-frontmatter! ticket-id updates)))))))

;; BOXP-814 (spec: Projects/task-board-assignment-integrity/spec.md in the
;; vault). The ticket frontmatter assignee is the source of truth and the
;; card's assignee:: is its display copy, but a hand edit of the ticket keeps
;; its rev, so nothing used to copy it to the card. The runner remembers the
;; last observation per ticket and copies the ticket assignee only on the one
;; transition that cannot be an older mismatch or a card-side intent: both
;; sides agreed, the rev pair is unchanged, the card is unchanged and only the
;; ticket moved to a non-blank value.

(defn- blank->nil [s] (when-not (str/blank? s) s))

(defn assignee-observation
  "{:revs [card-rev board_rev] :ticket assignee :card assignee::} of a card and its ticket frontmatter."
  [card fm]
  {:revs [(blank->nil (card-rev card)) (blank->nil (:board_rev fm))]
   :ticket (blank->nil (:assignee fm))
   :card (blank->nil (attr-value (:line card) "assignee"))})

(defn assignee-projection-decision
  ":project when the card's assignee:: must follow the ticket, else :record."
  [prev cur]
  (if (and prev
           (= (:revs prev) (:revs cur))
           (= (:ticket prev) (:card prev))
           (= (:card prev) (:card cur))
           (:ticket cur)
           (not= (:ticket prev) (:ticket cur)))
    :project
    :record))

(defn assignee-observation-path [ticket-id]
  (fs/path (root) "assignee-observations" (str ticket-id ".edn")))

(defn read-assignee-observation [ticket-id]
  (try (let [path (assignee-observation-path ticket-id)]
         (when (fs/exists? path)
           (let [v (edn/read-string (slurp (str path)))]
             (when (and (map? v) (vector? (:revs v))) v))))
       (catch Exception _ nil)))

(defn write-assignee-observation! [ticket-id observation]
  (try
    (when (not= observation (read-assignee-observation ticket-id))
      (let [path (assignee-observation-path ticket-id)]
        (fs/create-dirs (fs/parent path))
        (spit (str path) (str (pr-str observation) "\n"))))
    (catch Exception e
      (log! (str "WARN: could not save the assignee observation for " ticket-id ": " (.getMessage e))))))

(declare lock-path with-ticket-lock-guard transition-pending?)

(defn project-ticket-assignee!
  "Write the ticket's assignee onto the card's assignee:: in one board write,
  only when the card line is still the observed one and the ticket assignee
  and board_rev are still the observed ones. Lock order: ticket guard,
  board mutex, vault lock. Nothing else on the card or the ticket changes."
  [ticket-id observed-line cur]
  ;; BOXP-826 (codex review of arch#15920): the run lock is re-checked here,
  ;; inside the ticket guard that `acquire-lock!` creates the lock under, so a
  ;; run that starts between the observation and this write never has its
  ;; card assignee replaced. The ticket guard is the outermost lock.
  (with-ticket-lock-guard
   ticket-id
   (fn []
  (locking board-mutex
    (with-vault-writer-lock
     (fn []
       (let [path (board-path)
             lines (vec (read-lines path))
             cards (filter #(= ticket-id (:ticket-id %)) (parse-board-cards lines))
             card (when (= 1 (count cards)) (first cards))
             fm (ticket-frontmatter ticket-id)]
         (cond
           (fs/exists? (lock-path ticket-id))
           (log! (str "assignee projection for " ticket-id " skipped: a run holds the ticket lock"))
           ;; BOXP-950 (spec T7): also while the transition record holds a start
           ;; record or a committed target (no lock needed).
           (transition-pending? ticket-id)
           (log! (str "assignee projection for " ticket-id " skipped: the transition record is not finished"))
           (and card
                  (= observed-line (:line card))
                  (= cur (assignee-observation card fm)))
           (let [new-line (replace-or-add-attr (:line card) "assignee" (:ticket cur))]
             (write-lines! path (assoc lines (:idx card) new-line))
             (write-assignee-observation! ticket-id (assoc cur :card (:ticket cur)))
             (log! (str "projected the ticket assignee of " ticket-id " onto its card: "
                        (:card cur) " -> " (:ticket cur) " (rev unchanged)")))
           :else
           (log! (str "assignee projection for " ticket-id " skipped: the card or ticket changed since the observation"))))))))))

(defn observe-assignee!
  "Record the observation of a consistent (not held) card / ticket pair and
  return a fn that projects the ticket assignee when the transition allows it.
  The caller runs the fn after releasing its ticket / vault locks.
  BOXP-826: a ticket with a run lock is neither observed nor projected: the
  card keeps the assignee written with its revision, which the end of the run
  compares with the ticket (a worker rewriting only the ticket must not reach
  the card)."
  [card fm]
  (let [id (:ticket-id card)
        cur (assignee-observation card fm)]
    (cond
      (fs/exists? (lock-path id)) nil
      ;; BOXP-950 (spec T7): neither observed nor projected until the resume
      ;; check finished the record.
      (transition-pending? id) nil
      (= :project (assignee-projection-decision (read-assignee-observation id) cur))
      #(project-ticket-assignee! id (:line card) cur)
      :else (do (write-assignee-observation! id cur) nil))))

(declare only-ticket)

(defn synced-card?
  "`tick --ticket BOXP-N` must not touch any other card: the board / ticket
  status sync is restricted to the selected ticket as well (codex review),
  so a card moved by hand and not yet synced is left for the loop."
  [{:keys [ticket-id]}]
  (or (nil? @only-ticket) (= @only-ticket ticket-id)))

(defn sync-board-statuses! []
  (locking board-mutex
    (with-vault-writer-lock
     (fn []
       (let [path (board-path)
             lines (vec (read-lines path))
             cards (filter synced-card? (parse-board-cards lines))
             updates (into {} (map (fn [{:keys [idx line status]}]
                                     [idx (normalize-card-line line status)])
                                   cards))
             new-lines (mapv (fn [idx line] (get updates idx line))
                             (range (count lines))
                             lines)]
         (when (not= lines new-lines)
           (write-lines! path new-lines)))))))

(defn ticket-path [ticket-id]
  (fs/path (tickets-dir) (str ticket-id ".md")))

(defn frontmatter-range [lines]
  (when (= "---" (first lines))
    (when-let [end (first (keep-indexed (fn [idx line]
                                          (when (and (pos? idx) (= "---" line)) idx))
                                        lines))]
      {:start 0 :end end})))

(defn frontmatter-map [lines]
  (if-let [{:keys [end]} (frontmatter-range lines)]
    (->> (subvec (vec lines) 1 end)
         (keep (fn [line]
                 (when-let [[_ k v] (re-matches #"([A-Za-z0-9_-]+):\s*(.*)" line)]
                   [(keyword k) v])))
         (into {}))
    {}))

;; BOXP-1434 (spec Projects/task-board-unreadable-ticket/spec.md, U1-U4). A ticket
;; file that exists but holds no frontmatter (0 bytes after a bad sync, cut off,
;; an I/O error) says nothing about its state. Reading it as a ticket with empty
;; fields cancelled wait records, and writing to it ended the whole runner
;; (2026-12-25: 100 restarts). Every read and write of the runner goes through
;; `readable-ticket-lines`, which throws for that one ticket; the loops skip it.
(defn ticket-lines-problem [lines]
  (cond
    (every? str/blank? lines) "empty"
    (nil? (frontmatter-range lines)) "no-frontmatter"
    (empty? (frontmatter-map lines)) "empty-frontmatter"))

(defn unreadable-ticket! [ticket-id reason]
  (throw (ex-info (str "unreadable ticket " ticket-id ": " reason) {:type :unreadable-ticket :ticket ticket-id :reason reason})))

(defn readable-lines [ticket-id lines]
  (when-let [problem (ticket-lines-problem lines)] (unreadable-ticket! ticket-id problem))
  lines)

(defn readable-ticket-text [ticket-id]
  (try (slurp (str (ticket-path ticket-id)))
       (catch java.io.FileNotFoundException _
         (unreadable-ticket! ticket-id (if (fs/exists? (ticket-path ticket-id)) "read-error" "missing")))
       (catch java.io.IOException _ (unreadable-ticket! ticket-id "read-error"))))

(defn readable-ticket-lines [ticket-id]
  (readable-lines ticket-id (vec (str/split-lines (readable-ticket-text ticket-id)))))

(defn ticket-problem
  "Why the existing ticket file cannot be read (`empty`, `no-frontmatter`,
  `empty-frontmatter`, `read-error`), or nil. A missing file is not a problem
  here: it keeps its own handling."
  [ticket-id]
  (when (fs/exists? (ticket-path ticket-id))
    (try (readable-ticket-lines ticket-id) nil
         (catch clojure.lang.ExceptionInfo e
           (let [reason (:reason (ex-data e))] (when (not= "missing" reason) reason))))))

(defn when-readable
  "(f), or `default` when the ticket turns out unreadable meanwhile."
  [default f]
  (try (f)
       (catch clojure.lang.ExceptionInfo e
         (if (= :unreadable-ticket (:type (ex-data e))) default (throw e)))))

(defn set-frontmatter-key [fm-lines key value]
  (let [pattern (re-pattern (str "^" (name key) ":\\s*.*$"))
        replacement (str (name key) ": " value)]
    (if (some #(re-matches pattern %) fm-lines)
      (mapv #(if (re-matches pattern %) replacement %) fm-lines)
      (conj (vec fm-lines) replacement))))

(defn update-frontmatter! [ticket-id updates]
  @todo-module-loaded?
  (locking (ticket-mutex ticket-id)
    (with-vault-writer-lock
     (fn []
       ((or (resolve 'task-board-todos/with-lock) (fn [_ f] (f))) (ticket-path ticket-id)
        (fn []
       (check-expected-revs! ticket-id)
       (let [path (ticket-path ticket-id)
             lines (readable-ticket-lines ticket-id)
             {:keys [end]} (frontmatter-range lines)
             before (subvec lines 0 (inc end))
             body (subvec lines (inc end))
             fm-lines (subvec before 1 end)
             _ (when-let [[status rev] *expect-card*]
                 (let [fm (frontmatter-map lines)]
                   (when-not (and (= status (:status fm)) (= rev (:board_rev fm))) (expectation-failed! ticket-id "frontmatter"))))
             _ (when (and *refuse-wait-request* ((resolve 'wait-request-holds?) (frontmatter-map lines) (now)))
                 (throw (ex-info (str ticket-id " has a pending wait request") {:type :wait-request-pending :ticket ticket-id})))
             new-fm (reduce (fn [acc [k v]] (set-frontmatter-key acc k (force v)))  ; a delay is computed after the checks above
                            fm-lines
                            updates)
             new-lines (vec (concat ["---"] new-fm ["---"] body))]
         (when (not= lines new-lines)
           (write-lines! path new-lines)))))))))

(defn refresh-todo-state!
  "The TODO counts, and the direct edits of Conditions since the last record (spec
  Projects/task-board-conditions rule 10): each gets its Notes line and the record is
  brought up to the ticket. Neither changes a condition or the revision."
  [ticket-id]
  ;; Re-read under the same locks as helper mutations so a concurrent add
  ;; cannot be overwritten with counts computed from an older snapshot.
  (when @todo-module-loaded?
    (locking (ticket-mutex ticket-id)
      (with-vault-writer-lock
       (fn []
         ((resolve 'task-board-todos/with-lock) (ticket-path ticket-id)
          (fn []
            (loop [attempts 3]
              (let [path (ticket-path ticket-id)
                    on-disk (slurp (str path))
                    text ((resolve 'task-board-todos/record-direct-edits) on-disk)
                    view ((resolve 'task-board-todos/ticket-view) text)
                    updated (if (= :v1 (:mode view))
                              ((resolve 'task-board-todos/set-fm) text "todo_state" ((resolve 'task-board-todos/state-summary) view))
                              text)]
                ;; A write from outside our locks (Obsidian sync) wins: read again.
                (when (and (not= on-disk updated)
                           (not ((resolve 'task-board-todos/write-if-unchanged) path on-disk updated))
                           (> attempts 1))
                  (recur (dec attempts))))))))))))

(defn record-condition-edits!
  "`refresh-todo-state!` for a run's start and end. A failed record stops nothing: the
  difference is still there for the next one."
  [ticket-id]
  (try (refresh-todo-state! ticket-id)
       (catch Throwable e (log! (str "direct edits of Conditions not recorded for " ticket-id ": " (.getMessage e))))))

(defn ticket-frontmatter [ticket-id]
  (frontmatter-map (readable-ticket-lines ticket-id)))

(defn read-ticket
  "One consistent view of a ticket for a localllm run: text and frontmatter
  from the same read, taken under the shared vault writer lock so an in-flight
  write by the helper / another thread is never observed half-way (BOXP-296
  E2E: two separate reads let a run see a complete body with an empty
  frontmatter map). Returns {:text :frontmatter}."
  [ticket-id]
  (let [text (with-vault-writer-lock (fn [] (readable-ticket-text ticket-id)))]
    {:text text
     :frontmatter (frontmatter-map (readable-lines ticket-id (vec (str/split-lines text))))}))

(declare append-note-lines!)

(defn append-note! [ticket-id note]
  (append-note-lines! ticket-id note nil))

(defn append-note-if-readable!
  "For lock recovery: an unreadable ticket gets no note, and the lock is still closed."
  [ticket-id note]
  (when-not (when-readable :unreadable #(do (append-note! ticket-id note) nil))
    true))

(defn append-note-once!
  "BOXP-775: append note unless a line of the ticket already contains marker.
  The check and the write share the ticket's write locks, so concurrent or
  repeated calls with the same marker leave one line. Returns :recorded or
  :duplicate."
  [ticket-id marker note]
  (append-note-lines! ticket-id note marker))

(defn append-note-lines! [ticket-id note marker]
  @todo-module-loaded?
  (locking (ticket-mutex ticket-id)
    ;; Deterministic black-box failure hook; unset in deployment.
    (when (and (= "true" (System/getenv "CODEX_TASK_BOARD_TEST_FAIL_BLOCKER_NOTE"))
               (str/includes? note "Blocked transition recorded:"))
      (throw (ex-info "forced blocker Notes write failure" {})))
    (when (and (= "true" (System/getenv "CODEX_TASK_BOARD_TEST_FAIL_LOCALLLM_FINAL_NOTE"))
               (str/includes? note "本人確認待ちで停止しました"))
      (throw (ex-info "forced localllm final Notes write failure" {})))
    (with-vault-writer-lock
     (fn []
       ((or (resolve 'task-board-todos/with-lock) (fn [_ f] (f))) (ticket-path ticket-id)
        (fn []
       (let [path (ticket-path ticket-id)
             lines (readable-ticket-lines ticket-id)
             bullet (str "- " (today) ": " note)
             idx (or (section-index lines "## Notes") (dec (count lines)))
             insert-idx (if (= "## Notes" (nth lines idx))
                          (count lines)
                          (count lines))
             ;; The marker must be the first token of the bullet: a line
             ;; that merely mentions it (e.g. a resolution citing the prior
             ;; record) is not that record.
             marker-re (when marker
                         (re-pattern (str "^- [^:]+: " (java.util.regex.Pattern/quote marker) "(\\s|$)")))
             present? (if marker
                        (some #(re-find marker-re %) lines)
                        (some #(= bullet %) lines))
             new-lines (if present?
                         lines
                         (vec (concat (subvec lines 0 insert-idx) [bullet] (subvec lines insert-idx))))]
         (when-not present? (write-lines! path new-lines))
         (if present? :duplicate :recorded))))))))

(defn project-ticket-status! [ticket-id {:keys [status done]}]
  ;; BOXP-996: checked under the ticket mutex the start claim writes under, so a
  ;; claim cannot land between the check and the write.
  (locking (ticket-mutex ticket-id)
    (when-not (contains? @starting-tickets ticket-id)
      (update-frontmatter! ticket-id (cond-> {:status status}
                                       (= "done" status) (assoc :closed (or done (today))))))))

(defn sync-ticket-statuses! []
  (let [lines (vec (read-lines (board-path)))
        cards (parse-board-cards lines)
        duplicates (duplicate-ids! cards)]
    (doseq [{:keys [ticket-id] :as card} cards
            :when (not (duplicates ticket-id))
            :when (synced-card? card)
            :let [path (ticket-path ticket-id)]
            :when (and (fs/exists? path) (not (ticket-problem ticket-id)))]
     (when-readable nil (fn []
      (if (vault-writer-lock-dir)
        ;; With the shared lock, another writer may move the card after the
        ;; snapshot above. Re-read the lane inside the lock so a stale status is
        ;; never projected. Lock order stays ticket mutex, then vault lock.
        (let [held (locking (ticket-mutex ticket-id)
                     (with-vault-writer-lock
                      (fn []
                        (when-let [current (let [matches (filter #(= ticket-id (:ticket-id %))
                                                          (parse-board-cards (vec (read-lines (board-path)))))]
                                             (when (= 1 (count matches)) (first matches)))]
                          (when (fs/exists? path)
                            (let [fm (ticket-frontmatter ticket-id)
                                  held (sync-revision! current fm)]
                              (if held
                                held
                                (do (project-ticket-status! ticket-id current)
                                    (observe-assignee! current fm)))))))))]
          (when (fn? held) (held)))
        (let [fm (ticket-frontmatter ticket-id)
              held (sync-revision! card fm)]
          (cond
            (fn? held) (held)
            (not held) (do (project-ticket-status! ticket-id card)
                           (when-let [project (observe-assignee! card fm)] (project)))))))))))

;; BOXP-847 (spec: Projects/task-board-assignment-integrity/spec.md, D4).
;; Obsidian Sync merges the Board line by line, so a card move that races
;; another replica's Board write can leave the old and the new line (or two
;; copies of one line). Duplicates were only held (no move, projection or
;; dispatch) and never went away. A duplicate set is reduced to one card only
;; when the ticket frontmatter decides it without doubt, after the same set
;; was observed unchanged for the settle window.

(defn duplicate-settle-seconds []
  (max 10 (try (Long/parseLong (env "CODEX_TASK_BOARD_DUPLICATE_SETTLE_SECONDS" "60"))
               (catch Exception _ 60))))

(defn duplicate-resolution
  "{:keep card :drop [cards] :rule :k1|:k2} for the cards of one ticket, or nil
  when they must be left alone. `fm` is the ticket frontmatter (nil when the
  ticket file is missing)."
  [cards fm]
  (let [text #(str/trim (:line %))
        trev (when fm (blank->nil (:board_rev fm)))
        newer-than-ticket? (fn [card]
                             (let [r (card-rev card)]
                               (and (not= r trev)
                                    (let [a (rev-epoch r) b (rev-epoch trev)]
                                      (or (nil? a) (nil? b) (> a b))))))]
    (when (and fm trev (> (count cards) 1)
               (every? #(blank->nil (card-rev %)) cards)
               (not-any? newer-than-ticket? cards))
      (let [lane (status->lane (:status fm))
            matches (filter #(and (= lane (:lane %)) (= trev (card-rev %))) cards)
            [keep rule] (cond
                          (and (seq matches) (apply = (map text matches))) [(first matches) :k1]
                          (apply = (map text cards)) [(first cards) :k2])]
        (when keep
          {:keep keep :rule rule :drop (vec (remove #(= (:idx %) (:idx keep)) cards))})))))

(def duplicate-observations (atom {}))

;; The lane is part of the signature: moving a line in Obsidian keeps its text,
;; and such a move must restart the settle window.
(defn- duplicate-signature [cards] (vec (sort (map #(str (:lane %) "\t" (str/trim (:line %))) cards))))

(defn converge-duplicate-cards!
  "Apply `duplicate-resolution` to every duplicate set that stayed the same for
  `duplicate-settle-seconds`. The Board is re-read inside the board mutex and
  the vault lock and written only when the set is still the observed one."
  []
  (let [groups (->> (parse-board-cards (vec (read-lines (board-path))))
                    (group-by :ticket-id)
                    (filter #(> (count (val %)) 1))
                    (into {}))]
    (swap! duplicate-observations select-keys (keys groups))
    (doseq [[id cards] groups
            :let [sig (duplicate-signature cards)
                  entry (get (swap! duplicate-observations
                                    (fn [m] (if (= sig (get-in m [id :sig])) m
                                                (assoc m id {:sig sig :first-seen (now)}))))
                             id)]
            :when (>= (.getSeconds (java.time.Duration/between (:first-seen entry) (now)))
                      (duplicate-settle-seconds))
            :when (and (fs/exists? (ticket-path id)) (not (ticket-problem id)))]
      (when-let [{:keys [keep drop rule]}
                 (locking board-mutex
                   (with-vault-writer-lock
                    (fn []
                      (let [path (board-path)
                            lines (vec (read-lines path))
                            current (filter #(= id (:ticket-id %)) (parse-board-cards lines))]
                        (when (and (= sig (duplicate-signature current)) (fs/exists? (ticket-path id)))
                          (when-let [res (duplicate-resolution current (ticket-frontmatter id))]
                            (write-lines! path (reduce remove-index lines (sort > (map :idx (:drop res)))))
                            res))))))]
        (swap! duplicate-observations dissoc id)
        (log! (str "converged duplicate board cards for " id ": kept " (:lane keep) " rev=" (card-rev keep)
                   ", removed " (count drop) " (" (name rule) ")"))
        (append-note! id (str "重複カード" (inc (count drop)) "枚を1枚に収束（runner、規則 " (str/upper-case (name rule))
                              "）: 残したカード " (:lane keep) " rev=" (card-rev keep) "、消したカード "
                              (str/join ", " (map #(str (:lane %) " rev=" (card-rev %)) drop))
                              "。仕様 task-board-assignment-integrity D4。"))))))

(defn sync-all! []
  (try (converge-duplicate-cards!)
       (catch Exception e (log! (str "duplicate card convergence failed: " (.getMessage e)))))
  (sync-board-statuses!)
  (sync-ticket-statuses!))

(defn lock-path [ticket-id]
  (fs/path (root) "locks" (str ticket-id ".edn")))

(defn run-dir [ticket-id run-id]
  (fs/path (root) "runs" ticket-id run-id))

(defn run-workspace-dir [ticket-id run-id]
  (fs/path (root) "workspaces" ticket-id run-id))

(defn state-path []
  (fs/path (root) "state.edn"))

(defn runner-state []
  (read-edn-file (state-path) {}))

(defn write-runner-state! [state]
  (write-edn-file! (state-path) state))

(defn env-long [k default]
  (Long/parseLong (env k default)))

(defn seconds-since [instant-str]
  (try
    (let [then (java.time.Instant/parse instant-str)]
      (.getSeconds (java.time.Duration/between then (now))))
    (catch Exception _
      Long/MAX_VALUE)))

(defn stale-lock? [lock]
  (> (seconds-since (:heartbeat-at lock))
     (Long/parseLong (env "CODEX_TASK_BOARD_LOCK_STALE_SECONDS" "180"))))

(defn current-runner-lock? [lock]
  (and (= (owner-id) (:owner-id lock))
       (= runner-instance-id (:owner-instance-id lock))))

(defn same-ticket-lock? [expected actual]
  (and (= (:ticket expected) (:ticket actual))
       (= (:run-id expected) (:run-id actual))
       (= (:owner-id expected) (:owner-id actual))
       (= (:owner-instance-id expected) (:owner-instance-id actual))))

(defn ticket-lock-guard-path [ticket-id]
  (fs/path (lock-guards-dir) (str (safe-owner-id ticket-id) ".lock")))

(def ^:private ticket-guard-stripes
  (vec (repeatedly 256 #(java.util.concurrent.locks.ReentrantLock.))))

(def ^:private ticket-guard-holds
  "BOXP-737 (spec R10): ticket id -> {:thread :count :file :channel} of the held
  ticket guard. The thread holding it may re-enter guarded helpers (heartbeat, lock
  release, ownership checks) without re-taking the FileLock, which would throw
  OverlappingFileLockException. Other threads and processes block."
  (atom {}))

(defn- ticket-guard-stripe ^java.util.concurrent.locks.ReentrantLock [ticket-id]
  (nth ticket-guard-stripes
       (Math/floorMod (.hashCode (str ticket-id)) (count ticket-guard-stripes))))

(defn acquire-ticket-guard!
  "Enter the ticket guard (reentrant per thread). Pair with `release-ticket-guard!`
  in a finally. The in-JVM lock serializes threads; the FileLock extends the same
  critical section to helper commands and replacement runner JVMs sharing the PVC."
  [ticket-id]
  (when-not (identical? (Thread/currentThread) (:thread (get @ticket-guard-holds ticket-id)))
    (when-let [inner (seq (current-thread-inner-locks))]
      (lock-order-violation! (str "ticket guard requested while holding inner lock(s) "
                                  (str/join "," (map name (sort inner)))))))
  (let [stripe (ticket-guard-stripe ticket-id)]
    (.lock stripe)
    (try
      (let [held (get @ticket-guard-holds ticket-id)]
        (if (identical? (Thread/currentThread) (:thread held))
          (swap! ticket-guard-holds update-in [ticket-id :count] inc)
          (do
            (fs/create-dirs (lock-guards-dir))
            (let [file (java.io.RandomAccessFile. (str (ticket-lock-guard-path ticket-id)) "rw")]
              (try
                (let [channel (.getChannel file)]
                  (lock-channel! channel)
                  (swap! ticket-guard-holds assoc ticket-id
                         {:thread (Thread/currentThread) :count 1 :file file :channel channel}))
                (catch Throwable t
                  (.close file)
                  (throw t)))))))
      (catch Throwable t
        (.unlock stripe)
        (throw t)))
    true))

(defn release-ticket-guard! [ticket-id]
  (let [stripe (ticket-guard-stripe ticket-id)
        held (get @ticket-guard-holds ticket-id)]
    (try
      (if (> (:count held 0) 1)
        (swap! ticket-guard-holds update-in [ticket-id :count] dec)
        (do
          (swap! ticket-guard-holds dissoc ticket-id)
          ;; Closing the channel releases its FileLock; Babashka does not expose
          ;; FileLock.release on the JDK's internal FileLock implementation.
          (when-let [file (:file held)] (.close ^java.io.RandomAccessFile file))))
      (finally
        (.unlock stripe)))))

(defn with-ticket-lock-guard [ticket-id f]
  (acquire-ticket-guard! ticket-id)
  (try
    (f)
    (finally
      (release-ticket-guard! ticket-id))))

(defn delete-lock-if-matches-under-guard! [ticket-id expected]
  (let [path (lock-path ticket-id)
        actual (try
                 (read-edn-file path nil)
                 (catch Exception _ nil))]
    (when (same-ticket-lock? expected actual)
      ;; Deterministic black-box race hook; unset in the deployment.
      (when-let [signal-path (System/getenv "CODEX_TASK_BOARD_TEST_BEFORE_LOCK_DELETE_SIGNAL")]
        (spit signal-path "ready\n"))
      (when-let [hold-ms (System/getenv "CODEX_TASK_BOARD_TEST_BEFORE_LOCK_DELETE_MILLIS")]
        (Thread/sleep (Long/parseLong hold-ms)))
      (fs/delete-if-exists path)
      true)))

(defn delete-lock-if-matches! [ticket-id expected]
  (with-ticket-lock-guard
   ticket-id
   #(delete-lock-if-matches-under-guard! ticket-id expected)))

;; BOXP-847 (spec D3): runs whose final result (done / blocked) never reached
;; the Board. The index {ticket-id run-id} is written where the hold is born
;; (here, in `mark-run!`), so it exists even when the card was duplicated or
;; already cleaned up before the next poll, and it survives a restart.
(declare result-marker write-edn-atomically! mark-run!)

(def held-final-results #{"done" "blocked" "waiting"})

(defn applied-run-result
  "The result the runner applies for `run-id`, not the raw marker: a TODO gate
  that held the result (`:todo :gate \"held\"`) turned it into `continue`;
  otherwise the recorded `:result`; only a summary without one (an agent
  stopped by a planned shutdown) falls back to the marker in last-message.md."
  [ticket-id run-id summary]
  (cond
    (= "held" (get-in summary [:todo :gate])) "continue"
    (some? (:result summary)) (:result summary)
    :else (result-marker (try (slurp (str (fs/path (run-dir ticket-id run-id) "last-message.md")))
                              (catch Exception _ nil)))))

(defn held-summary?
  "True when the summary of `run-id` is a hold: the run ended as
  `:transition-pending` or `:interrupted` after a final result
  (`applied-run-result`), and the hold was not released. `continue`, also one
  a TODO gate made from done / blocked, is not final: that run resumes from In
  Progress as before once its card is a single card again."
  [ticket-id run-id summary]
  (boolean
   (and (not (:hold-released-at summary))
        (#{:transition-pending :interrupted} (:status summary))
        (held-final-results (applied-run-result ticket-id run-id summary)))))

(defn record-todo-gate-hold!
  "BOXP-847 (spec D3): record that the TODO gate turned this run's result into
  `continue` before the lane move, so a Board conflict in that move does not
  read the raw done / blocked marker as the applied result."
  [ticket-id run-id todo]
  (let [summary (read-edn-file (fs/path (run-dir ticket-id run-id) "summary.edn") {})]
    (mark-run! ticket-id run-id (:status summary)
               (assoc (dissoc summary :status) :result "continue" :todo todo))))

(def held-result-index-mutex (Object.))
(defn held-result-index-path [] (fs/path (root) "held-result-runs.edn"))
(defn read-held-result-index []
  (try (read-edn-file (held-result-index-path) {}) (catch Exception _ {})))
(defn update-held-result-index! [f & args]
  (locking held-result-index-mutex
    (let [before (read-held-result-index) after (apply f before args)]
      (when (not= before after) (write-edn-atomically! (held-result-index-path) after)))))

(defn mark-run! [ticket-id run-id status extra]
  (let [path (fs/path (run-dir ticket-id run-id) "summary.edn")
        ;; Later lifecycle transitions replace the summary. Keep the selected
        ;; assignee so failed and blocked runs remain attributable in history.
        ;; `:shutdown` is written by the terminating runner itself; keep it when
        ;; the next owner re-marks the same run as interrupted.
        ;; `:agent-plugins` (BOXP-851 spec rule 7) marks a plugin-trial run and must
        ;; survive the later blocked/held rewrite.
        previous-agent (try
                         (select-keys (read-edn-file path {}) [:agent :shutdown :todo :progress :model :model-source :agent-plugins :codex-plugins :claude-effort :astra-effort
                                                              :hold-released-at :hold-released-lanes :returned-result])
                         (catch Exception _ {}))
        summary (merge previous-agent
                       {:ticket ticket-id
                        :run-id run-id
                        :status status
                        :updated-at (now-str)}
                       extra)
        summary (if (= "held" (get-in summary [:todo :gate]))
                  (assoc summary :result "continue") summary)]
    (write-edn-file! path summary)
    ;; BOXP-847 (spec D3): index a hold where it is born.
    (when (held-summary? ticket-id run-id summary)
      (update-held-result-index! assoc ticket-id run-id))))

(defn localllm-commit-marker-path [ticket-id run-id]
  (fs/path (run-dir ticket-id run-id) "localllm-committed.edn"))

(defn record-localllm-commit!
  "Run-specific, durable journal of a localllm docs-edit's lane / frontmatter
  transition after its note write (BOXP-277). Written inside the lifecycle
  commit: `:committing` (with the target status) right before the lane move,
  `:committed` right after the frontmatter update. Crash recovery reads it
  instead of the ticket's own `status`, which is not run-specific (a Review
  re-run starts from `review`, an operator may edit it, and a failed restore
  puts the original status back)."
  [ticket-id run-id phase next-status]
  (write-edn-file! (localllm-commit-marker-path ticket-id run-id)
                   {:ticket ticket-id :run-id run-id :phase phase :status next-status :at (now-str)}))

(declare sanitize-blocker-reason)

(declare owner-acceptance-contract)

(defn recover-localllm-write!
  "Crash recovery for a localllm docs-edit run (BOXP-277): the audit written
  right after the note write is the persistent journal of the write, and
  `localllm-committed.edn` the journal of the transition that follows it.
  - no transition journal: the process died before the lane move started;
    restore the notes from the run backup (hash-checked, under the write lock)
    so the next run starts from the original note.
  - `:committing`: the lane / frontmatter transition was interrupted half way;
    the note write is complete and verified, so finish the transition
    (idempotent lane move + frontmatter) instead of leaving Review / In Progress
    and the note inconsistent. Only while every written note still carries
    exactly the content of the audit (`:after-sha256`, checked under the
    write lock together with the transition): a note edited or restored by
    hand after the crash must not be presented as \"applied\" in Review, so
    the ticket is moved to Blocked with the mismatch instead (codex review).
  - `:committed` / `:rolled-back` / `:conflict`: nothing to do (the run
    finished the transition, already restored the notes itself after a
    failure, or was already blocked by a recovery).
  Returns the rollback report, the completion record, or nil."
  [ticket-id run-id]
  (let [dir (run-dir ticket-id run-id)
        audit (read-edn-file (fs/path dir "localllm-audit.edn") nil)
        ;; Only this run's own journal is trusted. The run summary is marked
        ;; succeeded earlier and the ticket status is shared state (already
        ;; `review` when a Review re-run starts).
        journal (read-edn-file (localllm-commit-marker-path ticket-id run-id) nil)
        phase (:phase journal)]
    (when (and (seq (:applied audit))
               (not (contains? #{:committed :rolled-back :conflict} phase))
               @localllm-docs-module-loaded?)
      (if (= :committing phase)
        ;; A journal written by an older runner names the retired "review"
        ;; status: the document was applied and now waits for the Owner, which
        ;; is the Blocked owner-acceptance state (BOXP-395).
        (let [next-status (let [s (str (:status journal "blocked"))] (if (= "review" s) "blocked" s))
              ticket-exists? (fs/exists? (ticket-path ticket-id))
              complete! (fn []
                          (when ticket-exists?
                            (let [rev (new-rev)]
                              (move-card! ticket-id next-status "boxp" rev)
                              (update-frontmatter! ticket-id {:status next-status :assignee "boxp" :board_rev rev}))
                            (record-localllm-commit! ticket-id run-id :committed next-status))
                          {:completed next-status})
              ;; Hash check + transition under the localllm write lock.
              r ((resolve 'localllm-docs/with-applied-intact!) (vault) (str dir) complete!)]
          (if (:ok? r)
            (do
              (log! (str "run " run-id " for " ticket-id ": completed the interrupted lane transition of a localllm docs write (" next-status ")"))
              (when ticket-exists?
                (append-note! ticket-id (str "localllm docs run " run-id
                                             " は文書を更新した後の lane / frontmatter 遷移の途中で終了していたため、遷移を " next-status
                                             " として完了させました（文書の更新は適用済み。戻す場合は Obsidian の履歴機能で）"
                                             (when (= "blocked" next-status) owner-acceptance-contract))))
              (:result r))
            (let [reason (sanitize-blocker-reason (str (:reason r)))]
              ;; The notes no longer match what the run wrote (edited, restored
              ;; or removed by hand after the crash), or the write lock could
              ;; not be taken: neither complete the transition nor restore
              ;; from backup. Block with the mismatch and record the journal
              ;; as :conflict so no later recovery re-decides it.
              (log! (str "run " run-id " for " ticket-id ": did not complete the interrupted localllm transition, the written notes changed since the write: " reason))
              (record-localllm-commit! ticket-id run-id :conflict nil)
              (when ticket-exists?
                (let [rev (new-rev)]
                  (move-card! ticket-id "blocked" "boxp" rev)
                  (update-frontmatter! ticket-id {:status "blocked" :assignee "boxp" :board_rev rev}))
                (append-note! ticket-id (str "localllm docs run " run-id
                                             " は文書を更新した後の lane / frontmatter 遷移の途中で終了し、その後に対象文書が run の書込み内容から変わっていたため、遷移を完了せず Blocked にしました（文書は現在の内容のまま。backup からの復元もしていません。確認後に手動で Done / 再実行を判断してください）: "
                                             reason)))
              {:conflict reason})))
        (let [restored (try ((resolve 'localllm-docs/rollback!) (vault) (str dir))
                            (catch Exception e [{:status :error :reason (subs (str (.getMessage e)) 0 (min 200 (count (str (.getMessage e)))))}]))]
          (log! (str "run " run-id " for " ticket-id ": restored localllm docs write left by an unfinished run: " (pr-str restored)))
          (when (fs/exists? (ticket-path ticket-id))
            (append-note! ticket-id (str "localllm docs run " run-id
                                         " は文書を更新した後に完了せず終了していたため、backup から復元しました（未適用扱い）: "
                                         (str/join "; " (map #(str (:path %) " " (name (:status %)) " " (:reason %)) restored)))))
          restored)))))
