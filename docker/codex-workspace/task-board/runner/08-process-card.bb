
(declare returned-result-current? begin-returned-result! returned-agent-run done-copies returned-block-target)
;; `:returned-result` (BOXP-1553): the plan of `returned-result-step`. The run is over and
;; only its end is done here, under its own run id: no start transition, no agent, and no
;; hold that only an agent needs (usage limit, budget, stagnation review).
(defn process-card-inner! [{:keys [ticket-id lane status assignment-check-only? returned-result] :as card}]
  (when-not (or (and (not returned-result) (resume-assignment-gate! ticket-id lane)) assignment-check-only?)
  (let [fm (ticket-frontmatter ticket-id)
        assignee (if returned-result (:agent returned-result) (:assignee fm))
        start-rev (if returned-result (:start-rev returned-result) (:board_rev fm))
        candidate (if returned-result (:action returned-result) (candidate-action card assignee))
        ;; BOXP-369: once the cumulative gate-failure budget is spent, no
        ;; automatic run may start again, even when the card or assignee was
        ;; moved back.  Only an Owner `gate-budget-grant` reopens it.
        ticket-text (when (#{:implement :review-fix :blocked-retry} candidate)
                      (try (slurp (str (ticket-path ticket-id)))
                           (catch Exception _ nil)))
        action (if (and (not returned-result)
                        (#{:implement :review-fix :blocked-retry} candidate)
                        (fs/exists? (gate-failure-budget-path))
                        (gate-budget-exhausted-for-ticket? ticket-id))
                 (do (log! (str "gate failure budget exhausted; not starting " ticket-id
                                " until an Owner gate-budget-grant"))
                     ;; A card left outside Blocked (interrupted transition, or
                     ;; moved back without a grant) is stopped formally here.
                     (stop-exhausted-ticket! ticket-id candidate status assignee lane ticket-text)
                     nil)
                 candidate)
        action (when-not (and (not returned-result) (provider-quota-hold! ticket-id action assignee)) action)
        action (when-not (and (not returned-result) (stagnation-review-hold! ticket-id action)) action)]
    (when action
      (let [effective-lane (if (#{"ready" "review" "blocked"} status) "In Progress" lane)
            lock (when-let [lock (acquire-lock! ticket-id action effective-lane (:run-id returned-result))]
                   ;; BOXP-369: the pre-check above is not atomic with the
                   ;; start; reserve under the budget lock before any
                   ;; lane/Notes transition and back out if it is refused.
                   ;; BOXP-826: first the resume check of an interrupted run.
                   (cond
                     ;; Its start record and lock id are the run's own, read again under the lock.
                     returned-result
                     (if (and (start-state-current? card fm) (returned-result-current? ticket-id returned-result))
                       lock
                       (do (release-lock! ticket-id lock) nil))
                     (resume-assignment-check! ticket-id lock)
                     (do (release-lock! ticket-id lock) nil)
                     (not (start-state-current? card fm))
                     (do (log! (str "not starting " ticket-id ": its card or assignment changed before the lock was taken"))
                         (release-lock! ticket-id lock) nil)
                     ;; BOXP-826 (fail-closed): no durable start record, no run.
                     ;; BOXP-950 (spec T5): the chain is started again in the same write.
                     (not (write-assignment-run! ticket-id (:run-id lock) assignee start-rev
                                                 (try (basis-ids (handoff-basis (slurp (str (ticket-path ticket-id)))))
                                                      (catch Exception e
                                                        (log! (str "WARN: approvals of " ticket-id " not read at the start; the chain is kept: " (.getMessage e)))
                                                        nil))))
                     (do (release-lock! ticket-id lock) nil)
                     (or (not (#{:implement :review-fix :blocked-retry} action))
                           (reserve-gate-budget-run! ticket-id (:run-id lock)))
                     lock
                     :else
                     (do (clear-assignment-run! ticket-id (:run-id lock))
                         (release-lock! ticket-id lock) nil)))]
        (when lock
          (let [stop? (atom false)
                hb (heartbeat! ticket-id lock stop?)
                ;; Set when this runner is shutting down: the lock is left in place
                ;; so the next owner recovers it through the planned-shutdown
                ;; marker, and no lane / frontmatter / Notes change is made here.
                keep-lock? (atom false)
                ;; Set once `begin-lifecycle-commit!` succeeded, so the finally
                ;; block releases the `committing-cards` slot exactly once.
                committing? (atom false)
                ;; BOXP-737 (spec R10): true while this thread holds the ticket guard
                ;; of the lifecycle commit (released first in the finally below).
                commit-guard-held? (atom false)
                ;; BOXP-737 (spec R11): true while this thread holds the budget
                ;; lock taken before that ticket guard (released after it).
                commit-budget-held? (atom false)
                ;; BOXP-737 (spec R8): delivered true once this run passed the
                ;; ownership check of its lifecycle commit, false when it did
                ;; not (lock lost, exception, shutdown). The asynchronous PR
                ;; conflict observation writes its record only after a true.
                commit-owned (promise)
                ;; BOXP-737 (spec R9): the PR conflict observation future, so
                ;; the lock release can wait for it (bounded) before releasing.
                pr-observation (atom nil)
                ;; BOXP-775: the gate result once it is known (with the retry
                ;; state once recorded), so the exception path can still write
                ;; the review findings record; whether it was written already.
                findings-gate (atom nil)
                findings-recorded? (atom false)
                ;; Set once a localllm docs-edit wrote its target notes inside
                ;; this commit; a later failure of the lane / frontmatter /
                ;; Notes transition rolls that write back (Blocked == unapplied).
                docs-applied? (atom false)
                ;; BOXP-826 (fail-closed): set only by a path that judged the
                ;; assignment at the end and wrote its result. Otherwise the
                ;; start record stays and the next tick repeats the judgement.
                assignment-settled? (atom false)
                ;; BOXP-826: an unapproved assignee whose Blocked write failed
                ;; was planned into the start record; that record stays.
                assignment-planned? (atom false)
                end-block-planned (atom nil)
                ;; The normal end's Blocked judgement (a refused handoff
                ;; included), carried to the exception path when its plan
                ;; could not be saved (spec (aa)).
                end-assignment-block (atom nil)]
            (try
              ;; The start transition (lane, frontmatter, start Note) is a
              ;; lifecycle commit as well: a TERM that lands right after the
              ;; lock was taken must not move the card to In Progress, and a
              ;; TERM during the transition lets it complete (the hook waits).
              (begin-lifecycle-commit!)
              (reset! committing? true)
              (try
                (if returned-result
                (begin-returned-result! ticket-id returned-result)
                (do
                ;; BOXP-996 (spec 15, codex review of arch#16091): the first
                ;; write of the start is the ticket's in-progress status, made
                ;; only while no wait request is pending under the ticket lock
                ;; the Hermes helper writes requests under. A request that
                ;; arrived after the candidates were read stops the start here
                ;; (before any other write); a later one is refused by the helper.
                (when (#{"ready" "review" "blocked"} status)
                  (claim-run-start! ticket-id))
                ;; The runner hands a stopped card to boxp, so seeing it with a
                ;; worker again means someone explicitly resumed it.
                (when (= :blocked-retry action)
                  (prepare-blocked-retry! ticket-id start-rev (:run-id lock)))
                ;; BOXP-883 (spec R3.4): a card the wait sweep handed back to Ready
                ;; starts as a normal :implement run; its record is consumed here.
                ;; The continuation budget is kept (spec R11).
                (when (= :implement action)
                  (consume-recheck! ticket-id start-rev (:run-id lock)))
                (when (#{"ready" "review" "blocked"} status)
                  (move-card! ticket-id "in-progress"))
                (append-note! ticket-id (str "Codex task-board run " (:run-id lock) " started from " lane " with action " (name action) " using " assignee "."))
                (record-ai-ops-event! ticket-id (:run-id lock) assignee action "started"
                                      {:event_type "run.started" :lane_from status :lane_to (ai-ops-run-lane status)})
                (try (when (conflict-observe! 'task-board-conflict/enabled?)
                       (conflict-observe! 'task-board-conflict/record-pre! (env "CODEX_TASK_BOARD_ROOT" default-root)
                                          {:ticket ticket-id :run (:run-id lock) :agent assignee :action (name action)
                                           :repos (ticket-repos ticket-id) :text (slurp (str (ticket-path ticket-id)))}))
                     (catch Throwable e (log! (str "conflict observation pre failed: " (.getMessage e)))))
                ;; The card actually moved: record the start transition as well so
                ;; the ledger lane history matches the board (run.started is not a
                ;; state transition for the aggregator).
                (when (#{"ready" "review" "blocked"} status)
                  (record-ai-ops-event! ticket-id (:run-id lock) assignee action "lane-start"
                                        {:event_type "lane.changed" :lane_from status :lane_to "in-progress"}))))
                (finally
                  (end-run-start! ticket-id)
                  (reset! committing? false)
                  (swap! committing-cards dec)))
              ;; Do not start an agent the hook would only have to stop again
              ;; (a TERM after this check is covered by `register-agent-process!`).
              (ensure-not-shutting-down! "before agent start")
              (let [agent-run (if returned-result
                              (returned-agent-run ticket-id returned-result effective-lane)
                              (case action
                                :docs-edit (run-localllm-docs! ticket-id action effective-lane lane assignee lock)
                                :docs-groom (run-localllm-groom! ticket-id action effective-lane lane assignee lock)
                                (if (= localllm-coder-assignee assignee)
                                  (run-localllm-coder! ticket-id action effective-lane assignee lock)
                                  (run-agent! ticket-id action effective-lane assignee lock))))
                    {:keys [exit result run-id dir last-message idle-timeout? shutdown?]} agent-run
                    _ (when shutdown?
                        ;; `run-agent!` already recorded the interrupted run.
                        (throw (ex-info "agent stopped by planned workspace shutdown"
                                        {:type ::planned-shutdown :recorded? true})))
                    ;; The flag may have been raised after the agent exited
                    ;; normally; do not start the review gate in that case.
                    _ (ensure-not-shutting-down! "after agent exit")
                    _ (when (= "true" (System/getenv "CODEX_TASK_BOARD_TEST_FORCE_RUNNER_EXCEPTION"))
                        ;; Deterministic black-box failure hook; unset in deployment.
                        (throw (ex-info (env "CODEX_TASK_BOARD_TEST_RUNNER_EXCEPTION_MESSAGE"
                                             "forced runner internal error token=super-secret-token") {})))
                    intended (intended-outcome action result exit)
                    ;; The gate can take minutes (PR checks, codex review); it
                    ;; writes nothing itself. Everything that persists state
                    ;; (gate diagnostic / retry counter, summary, lane,
                    ;; frontmatter, Notes, lock) happens after the single
                    ;; commit boundary below.
                    gate-result (when (= "continue" intended)
                                  (review-gate! dir last-message ticket-id assignee))
                    _ (when gate-result
                        (try (reset! pr-observation (future
                               (try (doseq [url (:pr-urls gate-result)]
                                      (when (conflict-observe! 'task-board-conflict/enabled?)
                                        (if-let [pr (conflict-observe! 'task-board-conflict/fetch-pr url)]
                                          (if-not (and (deref commit-owned)
                                                       ;; R9: the check and the write share the ticket guard.
                                                       (call-as-lock-owner!
                                                        ticket-id lock
                                                        #(conflict-observe! 'task-board-conflict/record-pr! (env "CODEX_TASK_BOARD_ROOT" default-root)
                                                                            (merge pr {:ticket ticket-id :run run-id :pr url
                                                                                       :gate-ok (:ok? gate-result)
                                                                                       :gate (when-not (:ok? gate-result) (some-> (:gate gate-result) name))}))))
                                            (log! (str "conflict observation PR record skipped: run " run-id " does not own the lock: " url)))
                                          (log! (str "conflict observation PR fetch failed or timed out: " url)))))
                                    (catch Throwable e (log! (str "conflict observation PR failed: " (.getMessage e)))))))
                             (catch Throwable e (log! (str "conflict observation future failed: " (.getMessage e))))))
                    _ (do (begin-lifecycle-commit!)
                          (reset! committing? true))
                    ;; BOXP-737 (spec R10): the ownership check and every write of
                    ;; the lifecycle commit (and of the exception path below) run
                    ;; in one ticket-guard critical section, so a run paused after
                    ;; the check cannot write after a takeover (`acquire-lock!`
                    ;; and stale-lock recovery take the same guard). Released
                    ;; first in the finally.
                    ;; R11: budget lock first, then the ticket guard (the global
                    ;; lock order), because the commit writes the gate and
                    ;; continuation budgets under the budget lock.
                    _ (do (acquire-gate-failure-budget-lock!)
                          (reset! commit-budget-held? true)
                          (acquire-ticket-guard! ticket-id)
                          (reset! commit-guard-held? true))
                    ;; BOXP-737: before anything below persists state, make sure
                    ;; this run still owns the ticket lock.
                    _ (when-not (lifecycle-commit-owner? ticket-id lock)
                        (throw (ex-info "ticket lock ownership lost before lifecycle commit"
                                        {:type ::lock-lost})))
                    _ (deliver commit-owned true)
                    ;; BOXP-737 (spec R6/R12): the gate counters and the failure
                    ;; correction event are written in the commit's single
                    ;; critical section, after its ownership check. A separate,
                    ;; earlier section would let a takeover land between the two
                    ;; checks and leave a record from a run that ends lock-lost.
                    _ (when gate-result
                        (record-ai-ops-gate! ticket-id run-id assignee action gate-result))
                    ;; localllm docs-edit: the document write was staged, not
                    ;; applied. Commit it here, inside the same lifecycle commit
                    ;; as Notes / lane / lock, so a planned shutdown either
                    ;; leaves the note untouched (flag seen above) or lets the
                    ;; write and the transition complete together.
                    committed (when-let [commit! (:deferred-commit! agent-run)]
                                (commit! (fn [] (reset! docs-applied? true))))
                    result (if committed (:result committed) result)
                    last-message (if committed (:last-message committed) last-message)
                    ;; A deferred localllm commit can still end in blocked.
                    outcome (intended-outcome action result exit)
                    _ (reset! findings-gate gate-result)
                    _ (when gate-result (record-gate-pr-registrations! ticket-id run-id gate-result))
                    _ (when gate-result (try (record-same-file-review-streak! ticket-id run-id gate-result) (catch Throwable e (log! (str "same-file review streak recording failed: " (.getMessage e))))))
                    review-gate (if gate-result
                                  (let [gate-result (assoc gate-result :diagnostic
                                                           (persist-pr-gate-diagnostic! ticket-id run-id gate-result))]
                                    (if (and (not (:ok? gate-result))
                                             (:retryable? gate-result))
                                      (record-pr-gate-failure! ticket-id run-id assignee gate-result)
                                      gate-result))
                                  {:ok? true})
                    ;; BOXP-775: after the ownership check, before lane / final
                    ;; note / event. Write failures are kept pending inside.
                    _ (when gate-result
                        (reset! findings-gate review-gate)
                        (try (record-review-findings! ticket-id run-id review-gate)
                             (reset! findings-recorded? true)
                             (catch Throwable e (log! (str "review findings recording failed: " (sanitize-blocker-reason (.getMessage e)))))))
                    ;; BOXP-395: a passed gate returns the card to Ready, so a
                    ;; finite budget keeps a run that never finishes from
                    ;; looping forever. Persisted first: a crash can only
                    ;; over-count, and a rollout never resets it.
                    review-gate (if (and (= "continue" intended) (:ok? review-gate) (not idle-timeout?))
                                  ;; BOXP-1200: observe / progress also read the run's
                                  ;; progress line and the external checks (spec 4, 5, 8).
                                  (if (= "count" (continuation-policy))
                                    (consume-continuation! ticket-id run-id review-gate)
                                    (consume-continuation! ticket-id run-id review-gate
                                                           (try (continuation-facts ticket-id run-id review-gate last-message)
                                                                (catch Exception e
                                                                  (log! (str "continuation facts unavailable for " ticket-id ": " (.getMessage e)))
                                                                  {:progress-line (progress-marker last-message) :review-hold? true :review-unknown? true}))))
                                  review-gate)
                    next-status (if idle-timeout?
                                  "in-progress"
                                  (final-status action result exit review-gate))]
                (when idle-timeout?
                  (mark-run! ticket-id run-id :retrying
                             {:action action
                              :agent assignee
                              :lane effective-lane
                              :exit-code exit
                              :result result
                              :idle-timeout? true
                              :finished-at (now-str)}))
                ;; A non-retryable review-gate failure reaches block-ticket!.
                ;; Let that function write :blocked only after the card and
                ;; frontmatter transition have both succeeded.  Writing it
                ;; here would leave summary.edn at :blocked when a later
                ;; blocked-state failure restores the original lane.
                (when (or (= "owner-acceptance" outcome)
                          (and (= "continue" intended)
                               (not= "blocked" next-status)))
                  (mark-run! ticket-id run-id (cond
                                                (:ok? review-gate) :succeeded
                                                (= "in-progress" next-status) :retrying
                                                :else :succeeded)
                             {:action action
                              :agent assignee
                              :lane effective-lane
                              :exit-code exit
                              ;; No marker still means continue on the board.
                              :result (if (= "continue" intended) "continue" result)
                              :review-gate (persisted-review-gate review-gate)
                              :finished-at (now-str)}))
                (let [;; Before anything is judged on Conditions (spec rule 10).
                      _ (record-condition-edits! ticket-id)
                      ;; BOXP-826: who gets the ticket (spec 「run 終了時の担当引き継ぎ」).
                      seen (resume-revisions ticket-id)
                      transition (cond->> (end-assignment-transition
                                           ticket-id assignee (superseded-revision ticket-id start-rev)
                                           {:seen seen
                                            :handoffs (when-not idle-timeout? (handoff-markers last-message))
                                            :handoff-reason (handoff-reason-marker last-message)
                                            ;; H2 needs an explicit `TASK_BOARD_RESULT: continue`:
                                            ;; a missing marker is only defaulted to continue
                                            ;; for the lane (codex review of arch#16000).
                                            :continue-ready? (and (= "continue" intended) (explicit-continue-marker? last-message)
                                                                  (= "ready" next-status)
                                                                  (not idle-timeout?) (:ok? review-gate)
                                                                  (handoff-todo-clear? (read-edn-file (fs/path dir "todo-start.edn") nil)
                                                                                       (todo-view ticket-id)))})
                                   @docs-applied? (docs-applied-transition assignee))
                      ;; BOXP-950 (spec T2, codex review of arch#16048): a worker's
                      ;; handoff is committed here, under the ticket lock the Owner's
                      ;; Conditions / TODO commands write with, H2 and H4 read again
                      ;; inside it. A refusal that landed before the commit turns the
                      ;; handoff into a refused one (Blocked / boxp).
                      handoff-commit (when (and (= :handoff (:kind transition)) (not (:direct? transition)))
                                       (plan-handoff! ticket-id run-id (new-rev)
                                                      (assoc transition :continuation (continuation-label review-gate))
                                                      (read-edn-file (fs/path dir "todo-start.edn") nil)))
                      transition (if-let [rules (:refused handoff-commit)]
                                   (-> transition
                                       (dissoc :chain :reason :basis)
                                       (assoc :kind :handoff-refused :rules rules))
                                   transition)
                      handoff-commit (when-not (:refused handoff-commit) handoff-commit)
                      ;; A handoff keeps the PR gate retry history with the
                      ;; ticket (spec H7); every other passed gate clears it
                      ;; (codex review of arch#16000).
                      _ (when (and (:ok? review-gate) (not= :handoff (:kind transition)))
                          (clear-pr-gate-retries! ticket-id))
                      assignment-block (when (#{:invalid :unapproved :handoff-refused :docs-assignee-changed} (:kind transition)) transition)
                      handoff-to (when (and (= :handoff (:kind transition)) (not (:direct? transition))) (:to transition))
                      review-gate (cond-> review-gate assignment-block (assoc :assignment-block assignment-block))
                      next-status (if assignment-block "blocked" next-status)
                      _ (reset! end-assignment-block assignment-block)]
                (cond
                  (= :unchecked (:kind transition))
                  (throw (ex-info "the end-of-run assignment could not be checked" {}))
                  (= :superseded (:kind transition))
                  (do (record-superseded! ticket-id run-id action assignee effective-lane result exit review-gate (:revision transition))
                      ;; BOXP-918 (H4-1): the Owner's update during the run wins.
                      (when-let [h (seq (remove #(= assignee %) (handoff-markers last-message)))]
                        (append-note! ticket-id (str "本人の再割当てを優先し HANDOFF（→ " (str/join "," (map handoff-name-label h))
                                                     "）は使わない（run " run-id "）。"))))
                  (:direct? transition)
                  ;; A refused direct change (approval gone before the commit) was
                  ;; planned as Blocked: its record is kept until that write is done.
                  (when (= :refused (record-direct-handoff! ticket-id run-id action assignee effective-lane result exit review-gate transition))
                    (reset! assignment-planned? true))
                  :else
                                    (let [start-todo (read-edn-file (fs/path dir "todo-start.edn") nil)
                        view (when start-todo (todo-view ticket-id))
                        decision (when (and view (not assignment-block) (zero? (long (or exit 1))) (not idle-timeout?) (:ok? review-gate) (#{"done" "blocked" "waiting"} result))
                                   ((resolve 'task-board-todos/gate-decision) {:view view :start-rev (:rev start-todo) :result result}))
                        held? (:hold? decision)
                        review-gate (if held? (let [g (consume-todo-hold! ticket-id run-id review-gate)]
                                                (cond-> g (:continuation-exhausted? g) (assoc :todo-gate-exhausted? true))) review-gate)
                        next-status (if held? (if (:continuation-exhausted? review-gate) "blocked" "ready") next-status)
                        intended (if held? "continue" intended)
                        result (if held? "continue" result)]
                    (when view
                      (refresh-todo-state! ticket-id)
                      (let [states (frequencies (map :state (:items view)))
                            summary (read-edn-file (fs/path dir "summary.edn") {})]
                        (mark-run! ticket-id run-id (:status summary) (cond-> (assoc (dissoc summary :status) :todo {:rev (:rev view) :mode (:mode view) :unreceived (get states :unreceived 0) :open (get states :received 0) :gate (if held? "held" "clear")})
                          held? (assoc :result "continue")))))
                    (when held? (append-note! ticket-id (str "runの結果を保留: " (str/join ", " (:blocking-ids decision)))))
                  (if (and (= "blocked" next-status) (or assignment-block (not= "owner-acceptance" outcome)))
                  ;; BOXP-883 S3 (spec 2 C3-C6, R1, R10): with the flag on, a stop
                  ;; the runner can check by itself enters Waiting (no Owner event);
                  ;; a wait it cannot accept goes to Blocked with its own category.
                  (let [run-wait (cond assignment-block nil
                                   (and (waiting-lane-enabled?) (not held?)
                                        (#{"waiting" "blocked"} result)
                                        (#{"agent-reported-blocked" "wait-condition-invalid"}
                                         (blocker-category result exit review-gate nil))
                                        (or (nil? review-gate) (:ok? review-gate)))
                                   (wait-result-plan (with-recheck-lock read-rechecks) ticket-id run-id result last-message
                                                     (or (:returned-at returned-result) (now)))
                                   ;; BOXP-903 T1: a process failure retries with
                                   ;; the same assignee (after the limit's reset).
                                   (and (waiting-lane-enabled?) (not held?)
                                        (= "agent-process-error" (blocker-category result exit review-gate nil)))
                                   (process-error-wait-plan (with-recheck-lock read-rechecks) ticket-id run-id
                                                            (run-provider-rate-limit (fs/path dir "events.jsonl")) (now)))
                        entered (when-let [wait (:wait run-wait)]
                                  (try (enter-wait-from-run! ticket-id run-id assignee wait)
                                       (catch Exception e
                                         (log! (str "wait entry failed for " ticket-id "/" run-id ": " (.getMessage e)))
                                         (try (abandon-wait-entry! ticket-id run-id)
                                              (catch Exception ae (log! (str "wait entry cleanup failed: " (.getMessage ae)))))
                                         (when (= :board-conflict (:type (ex-data e))) (throw e))
                                         ::wait-entry-failed)))]
                  (if (map? entered)
                    (do (mark-run! ticket-id run-id :waiting
                                   {:action action :agent assignee :lane effective-lane :exit-code exit
                                    :result "waiting" :review-gate (persisted-review-gate review-gate)
                                    :wait (select-keys entered [:id :conditions :deadline :source :chain])
                                    :finished-at (now-str)})
                        (append-note! ticket-id (str (final-note run-id "waiting" "waiting" last-message review-gate false)
                                                     " 待機記録 " (:id entered) "（" (wait-summary entered) "）。"
                                                     (when-let [progress (progress-marker last-message)]
                                                       (str " 進展記録: " progress))))
                        ;; No Owner notification: entering Waiting never notifies (spec 5).
                        ;; BOXP-903 N6: a fallback (time-less external hold) records one
                        ;; run event for the outside party, never for the Owner.
                        (when (= :fallback (:source entered))
                          (record-fallback-waiting-event! ticket-id run-id status))
                        (record-ai-ops-finish! ticket-id run-id assignee action (ai-ops-run-lane status) "waiting" "waiting"
                                               {:result "waiting" :exit_code exit}))
                  (binding [*wait-blocker* (cond (= ::wait-entry-failed entered)
                                                 {:category "wait-record-failed" :reason "待機記録の保存またはWaitingへの移動に失敗しました"}
                                                 :else (:block run-wait))]
                  (if (let [planned (if assignment-block
                                      (plan-end-block! ticket-id run-id status assignment-block)
                                      ;; BOXP-1553 (spec R3): like a Done, the Blocked an agent returned is
                                      ;; committed before the card and the ticket, so a stop after either
                                      ;; write is finished (the Owner's event included) by the next lock.
                                      (when (and (not held?) (zero? (long (or exit 1))) (:ok? review-gate) (#{"blocked" "waiting"} result))
                                        (try (:apply (commit-transition!
                                                      ticket-id run-id
                                                      (returned-block-target ticket-id {:run-id run-id :agent assignee :action action :status status
                                                                                        :exit exit :result result :review-gate review-gate :message last-message
                                                                                        :revisions (plan-revisions ticket-id transition)})))
                                             (catch Exception e
                                               (log! (str "WARN: Blocked of " ticket-id " not committed to the transition record: "
                                                          (sanitize-blocker-reason (.getMessage e))))
                                               nil))))]
                        (reset! end-block-planned planned)
                        (binding [*planned-block-rev* (:rev planned)
                                  *result-returned-at* (:returned-at returned-result)
                                  *expect-revs* (cond (and assignment-block planned) (expected-revs planned)
                                                      (:seen assignment-block) (expected-revs assignment-block))]
                        (block-ticket! ticket-id run-id action result exit review-gate nil last-message)))
                    ;; Same re-read as Done: a required item added while the card was
                    ;; moving must not stay unreceived behind this Blocked result.
                    (let [_ (when decision (todo-recheck-rendezvous!))
                          latest (when (and decision (not held?)) (todo-view ticket-id))
                          recheck (when latest ((resolve 'task-board-todos/gate-decision)
                                                {:view latest :start-rev (:rev start-todo) :result "blocked"}))]
                      (if (:hold? recheck)
                        (let [_ (drop-done-target! ticket-id run-id)
                              _ (reset! end-block-planned nil)
                              gate (consume-todo-hold! ticket-id run-id review-gate)
                              exhausted? (:continuation-exhausted? gate)
                              final (if exhausted? "blocked" "ready")
                              final-result (if exhausted? result "continue")
                              states (frequencies (map :state (:items latest)))
                              todo {:rev (:rev latest) :mode (:mode latest) :unreceived (get states :unreceived 0)
                                    :open (get states :received 0) :gate "held"}
                              summary (dissoc (read-edn-file (fs/path dir "summary.edn") {}) :status)]
                          ;; A held result is not a terminal transition: the
                          ;; assignment (and its revision) stays as it was.
                          (when-not exhausted?
                            (record-todo-gate-hold! ticket-id run-id todo)
                            (move-card! ticket-id "ready" assignee)
                            (update-frontmatter! ticket-id {:status "ready" :assignee assignee}))
                          (mark-run! ticket-id run-id (if exhausted? :blocked :succeeded)
                                     (assoc (if exhausted? summary (dissoc summary :blocker-category :blocker-reason :wait-reason))
                                            :result final-result :todo todo))
                          (append-note! ticket-id (str "判定直後の追加: "
                                                       (if exhausted?
                                                         "継続予算切れのためBlockedのまま。未受領: "
                                                         "Blockedを保留して担当の次runへ継続: ")
                                                       (str/join ", " (:blocking-ids recheck))))
                          (record-task-board-event! ticket-id run-id status final final-result)
                          (record-ai-ops-finish! ticket-id run-id assignee action (ai-ops-run-lane status) final
                                                 (if exhausted? "blocked" "succeeded")
                                                 {:result final-result :exit_code exit}))
                        (do (when-not (record-planned-block-event! ticket-id run-id status result @end-block-planned)
                              (reset! assignment-planned? true))
                            (record-ai-ops-finish! ticket-id run-id assignee action (ai-ops-run-lane status) "blocked" "blocked"
                                                   {:result result :exit_code exit}))))
                    (if assignment-block
                      (do (reset! assignment-planned? true)
                          (plan-block-after-failed-end-block! ticket-id run-id status assignment-block))
                      (restore-card-state! ticket-id status assignee))))))
                  (let [;; A continuation stays with its worker; a groom or a
                        ;; result waiting for the Owner goes to the Owner.
                        continuing? (and (= "ready" next-status) (= "continue" intended))
                        next-assignee (cond handoff-to handoff-to
                                            (or continuing? (= "in-progress" next-status)) assignee
                                            :else "boxp")
                        ;; Terminal (done / blocked) transitions issue a fresh
                        ;; revision so a stale synced Board copy cannot project
                        ;; the earlier lane back. A continuation keeps the
                        ;; assignment and its revision.
                        ;; BOXP-826: a handoff is a new assignment: new revision.
                        rev (cond handoff-to (:rev handoff-commit)
                                  (#{"done" "blocked"} next-status) (new-rev))
                        planned-target (atom nil)]
                    ;; localllm docs-edit: journal the transition before it
                    ;; starts so a crash in the middle is completed (not rolled
                    ;; back) by `recover-localllm-write!`.
                    (when @docs-applied?
                      (record-localllm-commit! ticket-id run-id :committing next-status))
                    (when handoff-to
                      (reset! planned-target handoff-commit)
                      (mark-run! ticket-id run-id :succeeded
                                 (assoc (dissoc (read-edn-file (fs/path dir "summary.edn") {}) :status)
                                        :handoff {:from assignee :to handoff-to :reason (handoff-reason-text (:reason transition))
                                                  :chain (:chain transition)})))
                    ;; BOXP-950 (spec T6): Done is committed, with the end of the chain,
                    ;; before the card and the ticket move; a stop after either write is
                    ;; finished by the exception path or the next lock (a failed commit
                    ;; keeps the chain: safe side).
                    (when (= "done" next-status)
                      (try (commit-transition! ticket-id run-id
                                               (merge {:kind :done :rev rev :status "done" :assignee next-assignee
                                                       :closed (today) :clear-chain? true
                                                       :copies (done-copies {:run-id run-id :agent assignee :action action :status status
                                                                             :exit exit :review-gate review-gate :message last-message})}
                                                      (plan-revisions ticket-id transition)))
                           (catch Exception e
                             (log! (str "WARN: Done of " ticket-id " not committed to the transition record; the chain is kept: "
                                        (sanitize-blocker-reason (.getMessage e)))))))
                    (binding [*expect-revs* (some-> @planned-target expected-revs)]
                    (move-card! ticket-id next-status next-assignee rev)
                    (when (= "true" (System/getenv "CODEX_TASK_BOARD_TEST_FORCE_POST_COMMIT_EXCEPTION"))
                      ;; Deterministic black-box failure hook after the document
                      ;; write and the lane move; unset in deployment.
                      (throw (ex-info "forced failure after the lane move" {})))
                    (update-frontmatter! ticket-id (cond-> {:status next-status
                                                             :assignee next-assignee}
                                                      rev (assoc :board_rev rev)
                                                      (= "done" next-status) (assoc :closed (today)))))
                    (todo-recheck-rendezvous!)
                    ;; Re-read after the move; a concurrent addition must also consume
                    ;; the continuation budget and determine every later record.
                    (let [[next-status review-gate]
                          (if (= "done" next-status)
                            (let [latest (when start-todo (todo-view ticket-id))
                                  recheck (when latest ((resolve 'task-board-todos/gate-decision)
                                                        {:view latest :start-rev (:rev start-todo) :result "done"}))]
                              (if (:hold? recheck)
                                (let [gate (consume-todo-hold! ticket-id run-id review-gate)
                                      exhausted? (:continuation-exhausted? gate)
                                      gate (cond-> gate exhausted? (assoc :todo-gate-exhausted? true))
                                      final (if exhausted? "blocked" "ready")
                                      states (frequencies (map :state (:items latest)))
                                      ;; BOXP-950 (spec T6, BOXP-960 A'-1): the Done did not
                                      ;; happen. One write replaces its target with the held
                                      ;; result (the chain stays), the same write the resume
                                      ;; check makes: a stop anywhere leaves the Done or the
                                      ;; held result in the record, never neither.
                                      rec (read-assignment-run ticket-id)
                                      held (when (and (= run-id (:run-id rec)) (= :done (get-in rec [:apply :kind])))
                                             (let [t (done-held-target {:ticket-id ticket-id :run-id run-id :agent assignee
                                                                        :start-rev start-rev :done (:apply rec)
                                                                        :latest latest :recheck recheck :exhausted? exhausted?
                                                                        :marker-prefix "判定直後の追加"})]
                                               (replace-done-with-held! ticket-id run-id t)
                                               t))]
                                  ;; Recorded before the move: a Board conflict in it must
                                  ;; see continue, not the raw done marker (spec D3).
                                  (record-todo-gate-hold! ticket-id run-id
                                                          {:rev (:rev latest) :mode (:mode latest)
                                                           :unreceived (get states :unreceived 0) :open (get states :received 0) :gate "held"})
                                  (if exhausted?
                                    (if (binding [*planned-block-rev* (:rev held)]
                                          (block-ticket! ticket-id run-id action "continue" exit gate nil last-message))
                                      (update-frontmatter! ticket-id {:closed ""})
                                      (throw (ex-info "could not record TODO gate block" {})))
                                    ;; The Done stamp is withdrawn: the held result keeps
                                    ;; the run's starting assignment revision.
                                    (let [rev (or (:rev held) (if (str/blank? start-rev) (new-rev) start-rev))]
                                      (move-card! ticket-id final assignee rev)
                                      (update-frontmatter! ticket-id {:status final :assignee assignee :closed "" :board_rev rev})))
                                  (mark-run! ticket-id run-id (if exhausted? :blocked :succeeded)
                                             (merge (dissoc (read-edn-file (fs/path dir "summary.edn") {}) :status)
                                                    {:result "continue" :todo {:rev (:rev latest) :mode (:mode latest)
                                                     :unreceived (get states :unreceived 0) :open (get states :received 0) :gate "held"}}))
                                  (if held
                                    (append-note-once! ticket-id (:note-marker held) (:note held))
                                    (append-note! ticket-id (str "判定直後の追加: runの結果を保留 " (str/join ", " (:blocking-ids recheck)))))
                                  [final gate])
                                (do (clear-continuation-budget! ticket-id) [next-status review-gate])))
                            [next-status review-gate])
                          result (if (and (= "done" result) (not= "done" next-status)) "continue" result)]
                    ;; localllm docs-edit: lane and frontmatter are durable, so
                    ;; a crash from here on must not roll the note write back
                    ;; (crash recovery reads this run-specific record, see
                    ;; `recover-localllm-write!`).
                    (when @docs-applied?
                      (record-localllm-commit! ticket-id run-id :committed next-status))
                    (append-note! ticket-id (str (final-note run-id next-status result last-message review-gate idle-timeout?)
                                                 (when-let [progress (when-not idle-timeout? (progress-marker last-message))]
                                                   (str " 進展記録: " progress))
                                                 (continuation-note-tail continuing? handoff-to assignee review-gate)
                                                 (when (= "owner-acceptance" outcome)
                                                   owner-acceptance-contract)))
                    ;; The handoff record is its own bullet that starts with its
                    ;; marker, the same one the resume path writes, so a stop
                    ;; before the start record is removed never records it twice
                    ;; (codex review of arch#16000).
                    (when handoff-to
                      (let [planned (get-in (read-assignment-run ticket-id) [:apply])]
                        (when (= :handoff (:kind planned))
                          (append-note-once! ticket-id (:note-marker planned) (:note planned)))))
                    ;; After lane, frontmatter and Notes are durable: wake Kohako.
                    (record-task-board-event! ticket-id run-id status next-status result)
                    (record-ai-ops-finish! ticket-id run-id assignee action (ai-ops-run-lane status) next-status
                                           (cond
                                             (= "in-progress" next-status) "retrying"
                                             (= "blocked" next-status) "blocked"
                                             :else "succeeded")
                                           {:result (if (= "done" next-status) result (if (= "held" (get-in (read-edn-file (fs/path dir "summary.edn") {}) [:todo :gate])) "continue" result)) :exit_code exit :idle_timeout (boolean idle-timeout?)})))))))
                (when-not @assignment-planned?
                  (reset! assignment-settled? true))
                true)
              (catch Exception e
                ;; BOXP-737 (spec R10): the ownership check and the writes of the
                ;; exception path share one ticket-guard critical section as well.
                (with-lifecycle-commit-locks
                 ticket-id
                 (fn []
                (cond
                  ;; BOXP-737 (spec R2-R5): a run that lost its lock writes only
                  ;; its own summary and a log line, also when a shutdown was
                  ;; requested meanwhile (no interrupted event, no lane change).
                  ;; The lock now belongs to someone else: leave it alone.
                  (or (= ::lock-lost (:type (ex-data e)))
                      (not (try (lifecycle-commit-owner? ticket-id lock)
                                (catch Exception _ false))))
                  (do (reset! keep-lock? true)
                      (record-lock-lost-run! ticket-id (:run-id lock) action assignee effective-lane))

                  (or (= ::planned-shutdown (:type (ex-data e)))
                      @shutdown-requested?)
                  (do
                    ;; Planned shutdown: keep the run attributable as interrupted and
                    ;; leave the card, frontmatter and lock untouched for the next owner.
                    (reset! keep-lock? true)
                    (when-not (:recorded? (ex-data e))
                      (mark-run! ticket-id (:run-id lock) :interrupted
                                 {:action action
                                  :agent assignee
                                  :lane effective-lane
                                  :reason "planned workspace shutdown"
                                  :shutdown {:owner-id (owner-id)
                                             :instance-id runner-instance-id
                                             :error (.getMessage e)
                                             :agent-stopped-at (now-str)}}))
                    (record-ai-ops-event! ticket-id (:run-id lock) assignee action "interrupted"
                                          {:event_type "run.interrupted" :status "interrupted"})
                    (log! (str "run " (:run-id lock) " for " ticket-id
                               " interrupted by planned workspace shutdown; lock kept for the next owner")))

                  ;; BOXP-996 (codex review of arch#16091): the start claim met a
                  ;; pending wait request. Nothing was written; the run lock and
                  ;; the start record are dropped and the next tick applies it.
                  (= :wait-request-pending (:type (ex-data e)))
                  (do (log! (str "not starting " ticket-id ": a wait request arrived before the start; the next tick applies it"))
                      (reset! assignment-settled? true))

                  ;; BOXP-847 (spec D2): the agent returned its result but the
                  ;; Board cannot take the transition (duplicate / missing card).
                  ;; Blocking or restoring would hit the same conflict, so the
                  ;; card and ticket stay as they are and the run is recorded as
                  ;; transition-pending; `held-result-run` keeps it from being
                  ;; dispatched again from In Progress when the result is final (done /
                  ;; blocked); a `continue` resumes once the card is single again.
                  ;; BOXP-1434 (spec U6): the same when the ticket became unreadable.
                  (and (contains? #{:board-conflict :unreadable-ticket} (:type (ex-data e)))
                       (not @docs-applied?)
                       (result-marker (try (slurp (str (fs/path (run-dir ticket-id (:run-id lock)) "last-message.md")))
                                           (catch Exception _ nil))))
                  (let [run-id (:run-id lock)
                        ;; BOXP-950 (spec T6): the Owner settles a result the Board could
                        ;; not take (D2), so a Done committed by this run is not finished
                        ;; by the resume check either: its target goes (the chain stays).
                        _ (try (drop-done-target! ticket-id run-id)
                               (catch Exception de
                                 (log! (str "WARN: the Done target of " ticket-id " could not be removed: "
                                            (sanitize-blocker-reason (.getMessage de))))))
                        summary-path (fs/path (run-dir ticket-id run-id) "summary.edn")
                        previous (read-edn-file summary-path {})
                        ;; The applied result (a TODO gate may have turned done /
                        ;; blocked into continue before the move), not the raw marker.
                        result (if (= "held" (get-in previous [:todo :gate]))
                                 "continue"
                                 (result-marker (slurp (str (fs/path (run-dir ticket-id run-id) "last-message.md")))))
                        _ (mark-run! ticket-id run-id :transition-pending
                                     {:action action :agent assignee :lane effective-lane :result result
                                      :target-status (:target-status (ex-data e))
                                      :reason (sanitize-blocker-reason (.getMessage e))
                                      :finished-at (now-str)})
                        result (applied-run-result ticket-id run-id (read-edn-file summary-path {}))]
                    (log! (str "run " run-id " for " ticket-id " returned " result
                               " but the board transition failed: " (.getMessage e) "; card left as is" (when (held-final-results result) ", not re-dispatched")))
                    (try (append-note-once! ticket-id (str "結果未適用: run " run-id)
                                            (str "結果未適用: run " run-id " は結果 " result " を返したが、盤の遷移ができなかった（"
                                                 (sanitize-blocker-reason (.getMessage e)) "）。カード・票は変えず、"
                                                 (if (held-final-results result)
                                                   "In Progress からは再実行しない。重複が解けたら Owner / helper で Done（受入）か Ready（再依頼）へ移す。"
                                                   "結果は最終ではないため、カードが1枚に戻れば In Progress から続行する。")))
                         (catch Exception ne (log! (str "transition-pending note failed: " (.getMessage ne))))))

                  ;; BOXP-1434 (spec U3): no result, or a docs write to undo, while
                  ;; the ticket cannot be read. Close the run as a crash would
                  ;; (docs journal, interrupted summary); the start record stays for
                  ;; the resume check once the ticket is readable again.
                  (= :unreadable-ticket (:type (ex-data e)))
                  (let [run-id (:run-id lock)]
                    (try (recover-localllm-write! ticket-id run-id)
                         (catch Exception re (log! (str "localllm write recovery failed for " ticket-id ": " (sanitize-blocker-reason (.getMessage re))))))
                    (mark-run! ticket-id run-id :interrupted
                               {:action action :agent assignee :lane effective-lane :reason "unreadable ticket"})
                    (log! (str "run " run-id " for " ticket-id " interrupted: " (.getMessage e))))

                  ;; BOXP-918 / BOXP-950 (spec T3): a handoff committed before the
                  ;; writes is finished with the same target and revision (never
                  ;; judged again, never written back to the start assignee).
                  (let [rec (read-assignment-run ticket-id)]
                    (and (= (:run-id lock) (:run-id rec)) (= :handoff (get-in rec [:apply :kind]))))
                  (do (log! (str "run " (:run-id lock) " for " ticket-id " failed (" (sanitize-blocker-reason (.getMessage e))
                                 ") after its handoff was planned; finishing the handoff"))
                      (when (finish-planned-handoff! ticket-id (:run-id lock))
                        (reset! assignment-settled? true)))

                  :else
                  (let [;; BOXP-950 (spec T6): a failure of the completion is Blocked as
                        ;; before, so a Done committed by this run did not happen: its
                        ;; target goes first (the chain stays). A failed write keeps the
                        ;; record for the resume check.
                        _ (try (drop-done-target! ticket-id (:run-id lock))
                               (catch Exception de
                                 (log! (str "WARN: the Done target of " ticket-id " could not be removed: "
                                            (sanitize-blocker-reason (.getMessage de))))))
                        ;; BOXP-826 (codex review of arch#15920): a newer revision
                        ;; does not end the run as superseded on its own; the
                        ;; assignee is compared with the one written with that
                        ;; revision first, as on the normal end.
                        ;; The assignee is compared also without a newer
                        ;; revision: a rev-less change made during the run is
                        ;; judged here as on the normal end, so a failed Blocked
                        ;; write never restores the start assignee over it
                        ;; (codex review of arch#15920).
                        seen (resume-revisions ticket-id)
                        revision (when-not @docs-applied? (superseded-revision ticket-id start-rev))
                        ;; A judgement the normal end already made (a refused
                        ;; handoff, an unapproved assignee) is kept: judging
                        ;; again without the HANDOFF lines would lose the
                        ;; refusal (spec (aa), codex review of arch#16000).
                        ;; A final message that exists but cannot be read is
                        ;; not "no request": nothing is written and the start
                        ;; record stays for the resume check (spec (ad)).
                        request (when-not (or @end-assignment-block @docs-applied?)
                                  (try (run-handoff-request ticket-id (:run-id lock))
                                       (catch Exception re
                                         (log! (str "run " (:run-id lock) " for " ticket-id
                                                    ": the final message cannot be read on the exception path: "
                                                    (sanitize-blocker-reason (.getMessage re))))
                                         ::unreadable)))
                        transition (cond
                                     @end-assignment-block @end-assignment-block
                                     (= ::unreadable request) {:kind :unchecked :revision revision :unreadable-request? true}
                                     :else
                                     (cond->> (end-assignment-transition ticket-id assignee revision
                                                                         (assoc (if @docs-applied? {:handoffs []} request)
                                                                                :continue-ready? false :seen seen))
                                       @docs-applied? (docs-applied-transition assignee)))
                        assignment-block (when (#{:invalid :unapproved :handoff-refused :docs-assignee-changed} (:kind transition)) transition)
                        unreadable-request? (:unreadable-request? transition)
                        unchecked? (= :unchecked (:kind transition))]
                  (cond
                    (= :superseded (:kind transition))
                    (do (record-superseded! ticket-id (:run-id lock) action assignee effective-lane nil nil nil revision)
                        (reset! assignment-settled? true))
                    (:direct? transition)
                    (do (log! (str "run " (:run-id lock) " for " ticket-id " failed (" (sanitize-blocker-reason (.getMessage e))
                                   ") after an approved handoff to " (:to transition) "; handing it over"))
                        (when-not (= :refused (record-direct-handoff! ticket-id (:run-id lock) action assignee effective-lane nil nil nil transition))
                          (reset! assignment-settled? true)))
                    :else
                    (do
                    (when assignment-block
                      (log! (str "run " (:run-id lock) " for " ticket-id " failed (" (sanitize-blocker-reason (.getMessage e))
                                 ") after an unapproved assignee change; blocking it as " (name (:kind assignment-block)))))
                    (when @docs-applied?
                      ;; The target notes were written but the transition did
                      ;; not complete: restore them from this run's backup
                      ;; (only while their content is still what the run wrote)
                      ;; so Blocked keeps meaning "nothing applied".
                      (let [restored (try ((resolve 'localllm-docs/rollback!) (vault) (str (run-dir ticket-id (:run-id lock))))
                                          (catch Exception re [{:status :error :reason (sanitize-blocker-reason (.getMessage re))}]))]
                        (log! (str "run " (:run-id lock) " for " ticket-id ": rolled back localllm docs write after a failed transition: " (pr-str restored)))
                        ;; A `:committing` journal may already exist (written
                        ;; before the acceptance note); mark the run as restored so
                        ;; no later recovery "completes" a rolled-back write.
                        (record-localllm-commit! ticket-id (:run-id lock) :rolled-back nil)
                        (append-note! ticket-id (str "localllm docs run " (:run-id lock)
                                                     " は文書を更新した後の状態遷移に失敗したため、backup から復元しました（未適用扱い）: "
                                                     (str/join "; " (map #(str (:path %) " " (name (:status %)) " " (:reason %)) restored))))))
                    ;; BOXP-775: a crash after the gate still leaves the review
                    ;; findings in the Notes (the marker prevents a duplicate).
                    (when (and @findings-gate (not @findings-recorded?))
                      (try (record-review-findings! ticket-id (:run-id lock) @findings-gate)
                           (catch Throwable re (log! (str "review findings recording failed: " (sanitize-blocker-reason (.getMessage re)))))))
                    (if (let [;; Saved before the card is written, as on the normal
                              ;; end: a stop right after the card write is finished
                              ;; with the same revision by the next lock (codex
                              ;; review of arch#16000).
                              planned (when assignment-block
                                        (try (or ;; A plan the normal end already saved is kept.
                                                 (let [rec (read-assignment-run ticket-id)]
                                                   (when (and (= (:run-id lock) (:run-id rec)) (= "blocked" (get-in rec [:apply :status])))
                                                     (:apply rec)))
                                                 (plan-end-block! ticket-id (:run-id lock) status assignment-block))
                                             (catch Exception pe
                                               (log! (str "could not plan the Blocked transition of " ticket-id
                                                          "; not writing the card: " (sanitize-blocker-reason (.getMessage pe))))
                                               ::plan-failed)))]
                          (if (or (= ::plan-failed planned) unreadable-request?)
                            false
                            (do (reset! end-block-planned planned)
                                (binding [*planned-block-rev* (:rev planned)
                                          *expect-revs* (cond planned (expected-revs planned)
                                                              (:seen assignment-block) (expected-revs assignment-block))]
                                  (block-ticket! ticket-id (:run-id lock) action nil nil
                                                 (when assignment-block {:assignment-block assignment-block})
                                                 (when-not assignment-block e) nil)))))
                      (do (reset! assignment-settled? true)
                          (when-not (record-planned-block-event! ticket-id (:run-id lock) status nil @end-block-planned)
                            (reset! assignment-settled? false))
                          (record-ai-ops-finish! ticket-id (:run-id lock) assignee action (ai-ops-run-lane status) "blocked" "blocked" {}))
                      (cond
                        assignment-block
                        (plan-block-after-failed-end-block! ticket-id (:run-id lock) status assignment-block)
                        ;; The assignee could not be read: do not write the
                        ;; start one back; the start record stays and the
                        ;; next lock's resume check judges the ticket again.
                        unchecked?
                        (log! (str "run " (:run-id lock) " for " ticket-id
                                   ": the assignee could not be checked after a failure; keeping the start record for the resume check"))
                        :else
                        (restore-card-state! ticket-id status assignee)))))))))
                true)
              (finally
                ;; R10: leave the commit's critical section before waiting for the
                ;; PR observation (which needs the guard) and releasing the lock.
                (when @commit-guard-held?
                  (reset! commit-guard-held? false)
                  (release-ticket-guard! ticket-id))
                (when @commit-budget-held?
                  (reset! commit-budget-held? false)
                  (release-gate-failure-budget-lock!))
                ;; No-op after a true; releases a pending PR observation otherwise.
                (deliver commit-owned false)
                ;; R9: an owner run lets its pending observation write while it
                ;; still holds the lock; past the bound the record is dropped.
                (when-let [obs @pr-observation]
                  (when (= ::pending (deref obs pr-observation-release-wait-ms ::pending))
                    (log! (str "conflict observation still pending at lock release: run " (:run-id lock) "; a late record is dropped"))))
                (reset! stop? true)
                @hb
                (when-not @keep-lock?
                  (when @assignment-settled?
                    (clear-assignment-run! ticket-id (:run-id lock)))
                  (release-lock! ticket-id lock))
                (when @committing?
                  (swap! committing-cards dec)))))))))))
