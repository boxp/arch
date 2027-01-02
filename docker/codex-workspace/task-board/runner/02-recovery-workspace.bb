
(defn close-interrupted-lock! [ticket-id lock reason note]
  ;; BOXP-1553: the lock of a resume check is no run. A run directory made for it here
  ;; would become the latest run and hide a returned result, which would then run again.
  (when-let [interrupted-run (when-not (= :assignment-check (:action lock)) (:run-id lock))]
    (recover-localllm-write! ticket-id interrupted-run)
    (mark-run! ticket-id interrupted-run :interrupted
               {:reason reason
                :previous-lock lock})
    (when (fs/exists? (ticket-path ticket-id))
      (append-note-if-readable! ticket-id (str "Codex run " interrupted-run " " note))))
  (delete-lock-if-matches-under-guard! ticket-id lock))

(defn close-stale-lock! [ticket-id lock]
  (close-interrupted-lock! ticket-id lock
                           "heartbeat timeout"
                           "was marked interrupted after heartbeat timeout."))

(defn close-planned-shutdown-lock! [ticket-id lock marker]
  (close-interrupted-lock! ticket-id lock
                           "planned workspace shutdown"
                           (str "was marked interrupted after planned workspace shutdown of owner "
                                (:owner-id marker) ".")))

(defn close-corrupt-lock! [ticket-id path error]
  (log! (str "closing corrupt lock: " ticket-id " (" (.getMessage error) ")"))
  (when (fs/exists? (ticket-path ticket-id))
    (append-note-if-readable! ticket-id "Codex lock file was corrupt and was cleared so the runner can recover."))
  (fs/delete-if-exists path))

(defn lock-ticket-id [path]
  (second (re-find #"(BOXP-\d+)\.edn$" (str path))))

(defn shutdown-marker-owner-key [path]
  (str/replace (str (.getFileName (fs/path path))) #"\.edn$" ""))

(declare only-ticket)

(defn cleanup-stale-locks! []
  (let [locks-dir (fs/path (root) "locks")]
    (when (fs/exists? locks-dir)
      (doseq [path (fs/list-dir locks-dir)
              :let [ticket-id (lock-ticket-id path)]
              :when ticket-id
              ;; `tick --ticket BOXP-N` must not touch any other card: a stale
              ;; lock of another ticket is left for the loop to recover.
              :when (or (nil? @only-ticket) (= @only-ticket ticket-id))]
        (with-ticket-lock-guard
         ticket-id
         (fn []
          (try
            (let [lock (read-edn-file path {})]
              (when (and (stale-lock? lock)
                         (not (current-runner-lock? lock)))
                (log! (str "closing stale lock: " ticket-id))
                (close-stale-lock! ticket-id lock)))
            (catch Exception e
              (close-corrupt-lock! ticket-id path e)))))))))

(defn read-shutdown-markers []
  (let [dir (terminating-owners-dir)]
    (if-not (fs/exists? dir)
      []
      (reduce (fn [markers path]
                (with-owner-lock-guard
                 (shutdown-marker-owner-key path)
                 (fn []
                   (try
                     (let [marker (read-edn-file path {})]
                       (if (and (seq (:owner-id marker))
                                (seq (:instance-id marker)))
                         (conj markers (assoc marker :path path))
                         (do
                           (log! (str "discarding incomplete shutdown marker: " path))
                           (fs/delete-if-exists path)
                           markers)))
                     (catch Exception e
                       (log! (str "discarding corrupt shutdown marker " path ": " (.getMessage e)))
                       (fs/delete-if-exists path)
                       markers)))))
              []
              (fs/list-dir dir)))))

(defn matching-shutdown-marker [markers lock]
  (first (filter #(and (= (:owner-id %) (:owner-id lock))
                       (= (:instance-id %) (:owner-instance-id lock)))
                 markers)))

(defn same-shutdown-marker? [expected actual]
  (and (= (:owner-id expected) (:owner-id actual))
       (= (:instance-id expected) (:instance-id actual))
       (= (:requested-at expected) (:requested-at actual))))

(defn owner-instance-for-lock-under-guard []
  (let [state (try
                (read-edn-file (owner-state-path) {})
                (catch Exception _ {}))]
    (if (and (= (owner-id) (:owner-id state))
             (seq (:instance-id state))
             (not (contains? #{:terminating :terminated} (:status state))))
      (:instance-id state)
      runner-instance-id)))

(defn owner-accepting-locks-under-guard? []
  (let [state (try
                (read-edn-file (owner-state-path) {})
                (catch Exception _ {}))]
    (and (not (fs/exists? (shutdown-marker-path)))
         (not (stopping-owner-state? state)))))

(defn matching-shutdown-lock-exists? [marker]
  (let [locks-dir (fs/path (root) "locks")]
    (and (fs/exists? locks-dir)
         (boolean
          (some (fn [path]
                  (when-let [ticket-id (lock-ticket-id path)]
                    (with-ticket-lock-guard
                     ticket-id
                     (fn []
                       (try
                         (some? (matching-shutdown-marker [marker]
                                                          (read-edn-file path {})))
                         (catch Exception _ false))))))
                (fs/list-dir locks-dir))))))

(defn retire-owner-under-guard! [marker]
  (let [path (owner-state-path (:owner-id marker))
        state (try
                (read-edn-file path {})
                (catch Exception _ {}))]
    ;; Do not overwrite a newer instance if an owner ID was unexpectedly reused.
    (when (or (empty? state)
              (= (:instance-id marker) (:instance-id state)))
      (write-edn-file! path
                       (merge state
                              {:owner-id (:owner-id marker)
                               :instance-id (:instance-id marker)
                               :status :terminated
                               :terminated-at (now-str)}))
      true)))

(defn shutdown-marker-retention-seconds []
  ;; A planned-shutdown marker of another owner that never matched a lock is
  ;; kept for a while so a lock written just before that owner died can still be
  ;; recovered. After this long the old Pod is certainly gone (its grace period
  ;; is 60 seconds) and any such lock would have hit the heartbeat timeout
  ;; anyway, so the marker is retired instead of accumulating forever.
  (let [parsed (try
                 (Long/parseLong (env "CODEX_TASK_BOARD_SHUTDOWN_MARKER_RETENTION_SECONDS" "3600"))
                 (catch Exception _ 3600))]
    (max 600 parsed)))

(defn expired-shutdown-marker? [marker]
  (and (string? (:requested-at marker))
       (not= Long/MAX_VALUE (seconds-since (:requested-at marker)))
       (> (seconds-since (:requested-at marker)) (shutdown-marker-retention-seconds))))

(defn recover-planned-shutdown-marker! [marker retire-empty-marker?]
  (with-owner-lock-guard
   (:owner-id marker)
   (fn []
     ;; The marker may have been replaced while marker paths were enumerated. Only
     ;; consume the exact generation observed by this recovery pass.
     (let [current-marker (try
                            (read-edn-file (:path marker) {})
                            (catch Exception _ {}))
           recovered? (atom false)
           locks-dir (fs/path (root) "locks")]
       (when (same-shutdown-marker? marker current-marker)
         (when (fs/exists? locks-dir)
           (doseq [path (fs/list-dir locks-dir)
                   :let [ticket-id (lock-ticket-id path)]
                   :when ticket-id
                   ;; `tick --ticket BOXP-N` recovers only that ticket's lock;
                   ;; the other locks of the terminated owner (and the marker)
                   ;; are left for the loop.
                   :when (or (nil? @only-ticket) (= @only-ticket ticket-id))]
             (with-ticket-lock-guard
              ticket-id
              (fn []
                (try
                  (let [lock (read-edn-file path {})]
                    (when (matching-shutdown-marker [marker] lock)
                      (log! (str "closing lock from planned owner shutdown: " ticket-id
                                 " owner=" (:owner-id marker)))
                      (when (close-planned-shutdown-lock! ticket-id lock marker)
                        (reset! recovered? true))))
                  (catch Exception e
                    (close-corrupt-lock! ticket-id path e)))))))
         ;; Give deterministic black-box tests a point to create a second matching lock
         ;; after the first directory scan but before the final guarded recheck.
         (when @recovered?
           (when-let [signal-path (System/getenv "CODEX_TASK_BOARD_TEST_BEFORE_MARKER_DELETE_SIGNAL")]
             (spit signal-path "ready\n"))
           (when-let [hold-ms (System/getenv "CODEX_TASK_BOARD_TEST_BEFORE_MARKER_DELETE_MILLIS")]
             (Thread/sleep (Long/parseLong hold-ms))))
         ;; Lock creation for this owner takes the same owner guard. Marking the owner
         ;; terminated before deleting the marker also prevents a waiter from creating
         ;; a lock immediately after this critical section ends.
         (when (and (nil? @only-ticket)
                    (or @recovered? retire-empty-marker? (expired-shutdown-marker? marker))
                    (not (matching-shutdown-lock-exists? marker))
                    (same-shutdown-marker? marker
                                           (try
                                             (read-edn-file (:path marker) {})
                                             (catch Exception _ {})))
                    (retire-owner-under-guard! marker))
           (fs/delete-if-exists (:path marker))))))))

(defn recover-planned-shutdown-locks!
  ([] (recover-planned-shutdown-locks! false))
  ([runner-startup?]
   (let [markers (read-shutdown-markers)
         ;; Helper commands keep excluding the whole current owner. Only loop startup
         ;; may recover a previous instance that reused the Pod UID.
         current-marker? (if runner-startup?
                           current-runner-marker?
                           current-owner-marker?)
         recoverable-markers (remove current-marker? markers)]
     (doseq [marker recoverable-markers]
       ;; A replacement loop starts only after the old container process exited. Under
       ;; the owner guard it may therefore retire an old same-owner marker even when
       ;; that instance had no in-flight locks. Other owners retain empty markers so a
       ;; late matching lock can still be recovered on a future scan.
       (recover-planned-shutdown-marker!
        marker
        (and runner-startup? (previous-runner-marker? marker)))))))

(defn recover-locks!
  ([] (recover-locks! false))
  ([runner-startup?]
   (ensure-root!)
   ;; Under `tick --ticket` both passes are filtered to the selected ticket
   ;; (its planned-shutdown lock is recovered right away, its stale lock is
   ;; closed) and no other card's lane / frontmatter / Notes change.
   (recover-planned-shutdown-locks! runner-startup?)
   (cleanup-stale-locks!)))

(defn create-lock-under-guard! [path lock]
  (when (.createNewFile (io/file (str path)))
    (write-edn-file! path lock)
    lock))

(defn acquire-lock!
  "`run`: the id of an earlier run whose returned result is applied (BOXP-1553); a new one otherwise."
  [ticket-id action lane & [run]]
  (with-owner-lock-guard
   (owner-id)
   (fn []
     (when (owner-accepting-locks-under-guard?)
       (with-ticket-lock-guard
        ticket-id
        (fn []
         (let [path (lock-path ticket-id)
               run (or run (run-id))
               lock {:ticket ticket-id
                     :run-id run
                     :action action
                     :lane lane
                     :owner-id (owner-id)
                     :owner-instance-id (owner-instance-for-lock-under-guard)
                     :host (or (System/getenv "HOSTNAME") "unknown")
                     :pid (.pid (java.lang.ProcessHandle/current))
                     :started-at (now-str)
                     :heartbeat-at (now-str)}]
           (fs/create-dirs (fs/parent path))
           (if-let [created (create-lock-under-guard! path lock)]
             created
             (try
               (let [existing (read-edn-file path {})]
                 (if (and (stale-lock? existing)
                          (not (current-runner-lock? existing)))
                   (do
                     (close-stale-lock! ticket-id existing)
                     (or (create-lock-under-guard! path lock)
                         (do
                           (log! (str "ticket lock changed while recovering: " ticket-id))
                           nil)))
                   (do
                     (log! (str "ticket already locked: " ticket-id))
                     nil)))
               (catch Exception e
                 (close-corrupt-lock! ticket-id path e)
                 (or (create-lock-under-guard! path lock)
                     (do
                       (log! (str "ticket lock changed while clearing corruption: " ticket-id))
                       nil))))))))))))

(defn release-lock! [ticket-id lock]
  (delete-lock-if-matches! ticket-id lock))

(defn heartbeat-once!
  "One heartbeat of a run: refresh the lock's heartbeat when the lock file still is
  this run's lock and return true; otherwise leave the file alone and return false.
  Split out of `heartbeat!` (BOXP-650) so the lock trace test can step it."
  [ticket-id lock]
  (with-ticket-lock-guard
   ticket-id
   (fn []
     (let [path (lock-path ticket-id)
           existing (try
                      (read-edn-file path nil)
                      (catch Exception _ nil))]
       (if (same-ticket-lock? lock existing)
         (do (write-edn-file! path (assoc existing :heartbeat-at (now-str)))
             true)
         false)))))

(defn lifecycle-commit-owner?
  "BOXP-737 (spec R1): the end-of-run lifecycle commit belongs to the lock owner
  only. Under the ticket guard, check that the lock file still is this run's lock
  and refresh its heartbeat (`heartbeat-once!`). A run whose lock was taken over or
  removed while it was paused gets false and must not write lane / frontmatter /
  Notes / budgets / events. R10: the caller holds the ticket guard from this
  check through the last write of the commit, so a takeover cannot interleave."
  [ticket-id lock]
  (heartbeat-once! ticket-id lock))

(defn call-as-lock-owner!
  "BOXP-737 (spec R9): run `f` only while this run owns the ticket lock, inside
  the ticket guard, so the ownership check and the write are one critical section
  (a takeover by `acquire-lock!` takes the same guard and cannot interleave).
  Returns true when `f` ran, false when the lock was taken over, removed or
  released. Writes that run apart from the main commit (asynchronous observation
  records) go through here instead of an earlier point-in-time check."
  [ticket-id lock f]
  (with-ticket-lock-guard
   ticket-id
   (fn []
     (let [existing (try (read-edn-file (lock-path ticket-id) nil)
                         (catch Exception _ nil))]
       (if (same-ticket-lock? lock existing)
         (do (f) true)
         false)))))

(def pr-observation-release-wait-ms
  "BOXP-737 (spec R9): how long the lock release waits for a pending PR conflict
  observation of an owner run. Past it the lock is released and the late record is
  dropped by `call-as-lock-owner!` (fail closed; observation is record only)."
  30000)

(defn record-lock-lost-run!
  "BOXP-737 (spec R2-R4): a run that lost its lock only marks its own summary
  interrupted (matching what the new owner's recovery wrote) and logs. The ticket,
  the board and the new owner's lock are left alone."
  [ticket-id run-id action agent lane]
  (mark-run! ticket-id run-id :interrupted
             {:action action :agent agent :lane lane
              :reason "lock ownership lost before lifecycle commit"
              :finished-at (now-str)})
  (log! (str "lock ownership lost before lifecycle commit: " ticket-id
             " run " run-id "; lane, frontmatter and Notes were left to the current owner")))

(defn heartbeat! [ticket-id lock stop?]
  (future
    (while (not @stop?)
      (when-not (heartbeat-once! ticket-id lock)
        (log! (str "heartbeat stopped because lock ownership changed: " ticket-id))
        (reset! stop? true))
      (Thread/sleep 1000))))

(defn previous-run-summaries [ticket-id]
  (let [dir (fs/path (root) "runs" ticket-id)]
    (when (fs/exists? dir)
      (->> (fs/list-dir dir)
           (sort-by #(str (fs/file-name %)))
           (map #(fs/path % "summary.edn"))
           (filter fs/exists?)
           (map #(try (read-edn-file % nil) (catch Exception _ nil)))
           (remove nil?)
           (take-last 3)
           vec))))

(defn pr-gate-retry-limit []
  (env-long "CODEX_TASK_BOARD_PR_GATE_RETRY_LIMIT" "2"))

(defn persisted-review-gate [review-gate]
  ;; Gate results can contain CLI stderr or review-agent text. Persist only
  ;; structured status so run summaries and retry state never copy secrets.
  (select-keys review-gate [:ok? :gate :url :retryable? :retry-count :continuation-exhausted? :continuation-count :checked-pr-heads
                            :retry-limit :retry-exhausted? :checked-pr-urls
                            :merged-pr-urls :pr-urls :diagnostic
                            :budget-exhausted? :gate-budget :low-priority-findings :blocking-findings
                            :review-judgment-failure :review-judgment-ids :review-criteria
                            ;; BOXP-935: reviewed head (SHA) and the history breakdown (counts only).
                            :head :review-history
                            ;; BOXP-1141: enumerated value, class and in-gate re-runs only.
                            :review-failure-code :review-failure-class :review-reruns
                            ;; BOXP-887: enumerated stage and kind, HTTP status and attempts only.
                            :gate-failure-stage :gate-failure-code :gate-http-status :gate-attempts
                            ;; BOXP-1143: designated reviewer records (enumerated/structured only).
                            :reviewer :reviewers :reviewer-designation
                            ;; BOXP-1200: progress counts (numbers and enumerated values only).
                            :continuation :stagnation-stop? :todo-hold-count]))

(defn review-judgment-ids
  "BOXP-984: the Hn named by an invalid-output gate, kept only when Hn-shaped."
  [review-gate]
  (when (= :invalid-output (:failure-kind review-gate))
    (filterv #(and (string? %) (re-matches #"H[1-9][0-9]*" %)) (:review-judgment-ids review-gate))))

(defn pr-gate-unreadable-detail
  "BOXP-887: fixed text per failure kind."
  [{:keys [gate-failure-stage gate-failure-code gate-attempts retryable?]}]
  (str "The PR gate could not evaluate the PR (stage=" (or gate-failure-stage "unknown")
       ", kind=" (or gate-failure-code "unknown")
       (when gate-attempts (str ", attempts=" gate-attempts))
       "). This is not a finding and not a pass. "
       (if retryable?
         "If nothing else needs fixing, return TASK_BOARD_RESULT: continue with the same PR URL; the gate reads the PR again within the retry limit."
         (case gate-failure-code
           "auth" "The runner's gh login was refused. The Owner renews it, then the gate is re-run."
           "permission" "The runner's gh login may not read this PR. The Owner checks its access, then the gate is re-run."
           "not-found" "GitHub does not show this PR or repository. Check the PR URL, then re-run the gate."
           "Re-run the gate after checking GitHub availability."))))

(defn pr-gate-diagnostic [review-gate]
  ;; A gate's :message may contain gh stderr or review-agent text.  Keep a
  ;; useful but entirely derived diagnosis: it identifies the failing class
  ;; and next action without retaining any untrusted diagnostic text.
  (let [gate (:gate review-gate)]
    (merge {:format-version 1
     :gate (some-> gate name)
     :pr-url (:url review-gate)
     :category (case gate
                 :ci "ci-check-failure"
                 :mergeability "mergeability"
                 :conflict "merge-conflict"
                 :codex-review (case (:failure-kind review-gate)
                                 :findings "codex-review-findings"
                                 :invalid-output "codex-review-invalid-output"
                                 ;; BOXP-1141 (spec rule 6)
                                 (case (:review-failure-class review-gate)
                                   :owner (if (#{"claude_review_failed" "claude_review_unverified" "reviewer_designation_unresolved" "deploy_prerequisite_unverified"} (:review-failure-code review-gate))
                                            "claude-review-command-error" "codex-review-command-error")
                                   :transient "codex-review-transient-error"
                                   :provider-refusal "codex-review-provider-refusal"
                                   :input-too-large "codex-review-input-too-large"
                                   "codex-review-command-error"))
                 :pr-url "missing-pr-url"
                 :pr-gate "pr-gate-api-error"
                 "pr-gate-failure")
     :detail (case gate
               :ci "One or more required CI checks failed. Inspect the PR checks."
               :mergeability "The PR is not mergeable yet. Inspect its merge state."
               :conflict "The PR has merge conflicts. Resolve conflicts and update the PR."
               :codex-review (case (:failure-kind review-gate)
                               :findings (str "Codex review reported P0/P1 blocking finding(s). Fix only the findings listed in the blocking artifact; P2/P3/nit findings are non-blocking reference and are not retry conditions. Blocking artifact: " (get-in review-gate [:blocking-findings :path]))
                               :invalid-output (str "Codex review output violated the result or finding format (" (:review-judgment-failure review-gate) (when-let [ids (seq (review-judgment-ids review-gate))] (str ": " (str/join ", " ids))) "); the gate could not be judged and this is not treated as a finding. Inspect the review artifact and re-run review manually.")
                               ;; BOXP-1141 (spec rule 5): fixed text per class only.
                               (case (:review-failure-class review-gate)
                                 :transient (str "Codex review ended without a result (" (:review-failure-code review-gate)
                                                 ") after " (inc (long (or (:review-reruns review-gate) 0))) " attempt(s) on the same head. This is not a finding and not a pass. "
                                                 "Do not rephrase, hide or remove content of the PR to get around it. If nothing else needs fixing, return TASK_BOARD_RESULT: continue with the same PR URL; the gate runs the review again within the retry limit.")
                                 :provider-refusal (str "Codex review was stopped by the provider's safety check (" (:review-failure-code review-gate)
                                                        "). This is not a finding and not a pass, and the same request was not re-sent. Do not rephrase, hide or remove content of the PR to get around it. "
                                                        "Recovery conditions (the required review is never skipped): (1) the Owner, or whoever the Owner delegated, allows one re-submission of the same head through the normal gate; "
                                                        "(2) an alternative regular review route the Owner approved (for this head only: an Owner 【承認】 in Conditions starting with \"独立レビュアー: claude <PR URL> <head SHA>\"); or (3) an upstream fix of the false positive.")
                                 :input-too-large (str "Codex review could not start: the PR diff exceeds the review input limit (" (:review-failure-code review-gate) "). This is not a finding and not a pass. "
                                                       "Make the diff smaller in a legitimate way (split the PR, keep generated or vendored files out of the diff) so every change is still reviewed, then return TASK_BOARD_RESULT: continue with the PR URL(s).")
                                 (case (:review-failure-code review-gate)
                                   ;; BOXP-1143 (spec rule 10)
                                   "reviewer_designation_unresolved"
                                   (str "The PR gate could not settle whether the Owner designated claude as the reviewer of this head (the ticket or its review context could not be read). "
                                        "No review was run and codex was not run in its place; this is not a finding and not a pass. The Owner checks the ticket and re-runs the gate.")
                                   "claude_review_unverified"
                                   ;; BOXP-1143 (spec rule 6.1)
                                   (str "The Owner-designated claude review (" (get-in review-gate [:reviewer :designation]) ") could not confirm every point (it is given no ticket; see the unverified artifact). This is not a pass; it was not re-run and the gate did not switch to codex. "
                                        ;; BOXP-1152 (spec rule 6.1): gaps in past records alone no longer stop it; there is no path that accepts unverified points.
                                        "What stops it is a point of this version that was not confirmed (an unverified line, an earlier finding left unverifiable, or review history the runner could not read or write); missing records of earlier reviews alone do not stop it. "
                                        "Next step: when the point is a deploy prerequisite, register it as a Conditions item starting with \"配備前提: <ticket> が Done\" so the runner checks it, then re-run the gate; otherwise the Owner confirms the point and designates again for a new head, or withdraws the designation so the default codex review runs.")
                                   "deploy_prerequisite_unverified"
                                   ;; BOXP-1152 (spec rule 5.2)
                                   (str "A deploy prerequisite of this PR (a Conditions item starting with \"配備前提:\") could not be confirmed by the runner: "
                                        (str/join ", " (concat (map #(str (:id %) " " (:ticket %) " " (:state %))
                                                                     (remove #(= "done" (:state %)) (:prerequisites review-gate)))
                                                                (map #(str % " unreadable") (:prerequisites-unreadable review-gate))))
                                        ". The designated claude review was not run and codex was not run in its place; this is not a finding and not a pass. "
                                        "Re-run the gate after the listed tickets are Done, or fix the item so it reads exactly \"配備前提: <ticket>[、<ticket>] が Done\".")
                                   "claude_review_failed"
                                   ;; BOXP-1143 (spec rule 7)
                                   (str "The Owner-designated claude review (" (get-in review-gate [:reviewer :designation]) ") ended without a usable result. This is not a finding and not a pass; it was not re-run and the gate did not switch to codex. "
                                        "The Owner decides the next step (designate again for the current head, or withdraw the designation so the default codex review runs).")
                                   (str "Codex review command failed (" (or (:review-failure-code review-gate) "unknown") "); the gate could not evaluate and needs the Owner."))))
               :pr-url "Review was requested without a GitHub PR URL."
               :pr-gate (pr-gate-unreadable-detail review-gate)
               "PR gate failed; inspect the PR and referenced run artifacts.")}
     (when-let [ids (seq (review-judgment-ids review-gate))]
       {:review-judgment-ids (vec ids)})
     (when (= :pr-gate gate)
       {:failure-stage (:gate-failure-stage review-gate)
        :failure-code (:gate-failure-code review-gate)
        :http-status (:gate-http-status review-gate)
        :attempts (:gate-attempts review-gate)})
     (when (and (= :codex-review gate) (= :command-error (:failure-kind review-gate)))
       (cond-> {:review-failure-code (or (:review-failure-code review-gate) "unknown")}
         (:review-reruns review-gate) (assoc :review-reruns (:review-reruns review-gate))))
     ;; BOXP-1143 (spec rule 8): structured reviewer records only.
     (when (:reviewer review-gate) {:reviewer (:reviewer review-gate)})
     (when (:reviewer-designation review-gate) {:reviewer-designation (:reviewer-designation review-gate)})
     (when (and (= :codex-review gate) (= :findings (:failure-kind review-gate)))
       {:blocking-findings-path (get-in review-gate [:blocking-findings :path])
        :blocking-findings-count (get-in review-gate [:blocking-findings :count])
        :low-priority-findings-count (get-in review-gate [:low-priority-findings :count])}))))

(defn persist-pr-gate-diagnostic! [ticket-id run-id review-gate]
  (when (and (not (:ok? review-gate)) (:gate review-gate))
    (let [path (fs/path (run-dir ticket-id run-id) "pr-gate-diagnostic.edn")
          diagnostic (assoc (pr-gate-diagnostic review-gate) :recorded-at (now-str))]
      (write-edn-file! path diagnostic)
      {:path (str path)
       :category (:category diagnostic)
       :detail (:detail diagnostic)})))

(defn persisted-review-gate-reason [review-gate]
  (cond
    (:ok? review-gate)
    ;; Merged PR URLs are derived from the agent message by regex and already
    ;; appear in Notes, so listing them here retains no untrusted text.
    (str "Review gates passed."
         (when-let [merged (seq (:merged-pr-urls review-gate))]
           (str " Already-merged PR(s) skipped gates and codex review: "
                (str/join ", " merged) "."))
         (when (pos? (get-in review-gate [:low-priority-findings :count] 0))
           (str " Non-blocking low-priority review findings (P2/P3/nit): " (get-in review-gate [:low-priority-findings :count]) "; kept for reference in the review artifact(s).")))
    (:gate review-gate) "PR gate failed; inspect the referenced run artifacts."
    :else "reason unavailable"))

(defn retry-fingerprint [review-gate]
  ;; The key is persisted in state, so retain no diagnostic text.  Its digest
  ;; still distinguishes separate failures of the same PR gate, preventing a
  ;; new failure from consuming the retry budget of an earlier one.
  (let [digest (java.security.MessageDigest/getInstance "SHA-256")
        reason (str (or (:fingerprint-key review-gate) (:message review-gate) "reason unavailable"))
        reason-hash (->> (.digest digest (.getBytes reason "UTF-8"))
                         (map #(format "%02x" (bit-and 0xff %)))
                         (apply str))]
    (str (:url review-gate) "|" (some-> (:gate review-gate) name)
         "|" reason-hash)))

(defn latest-pr-gate-retry [ticket-id]
  (let [retries (get-in (runner-state) [:pr-gate-retries ticket-id])]
    (when (seq retries)
      (->> (vals retries)
           (sort-by #(or (:updated-at %) ""))
           last))))

(defn pr-gate-retry-prompt [ticket-id]
  (when-let [{:keys [pr-url gate message diagnostic run-id run-dir count limit agent]} (latest-pr-gate-retry ticket-id)]
    (str "Pending PR gate retry instruction:\n"
         (when pr-url (str "- Target PR URL: " pr-url "\n"))
         "- Failed gate: " gate "\n"
         "- Failure reason: " message "\n"
         (when diagnostic
           (str "- Safe diagnostic: " (:path diagnostic)
                " (category=" (:category diagnostic) "; detail=" (:detail diagnostic) ")\n"))
         (when (= gate "codex-review")
           "- Severity policy (BOXP-377): only P0/P1 findings in the blocking artifact are conditions for this retry; P2/P3/nit findings are non-blocking reference, must not be re-labelled as P1, and must not be addressed as a retry condition.\n")
         "- Retry agent: " (or agent "codex") "\n"
         "- Retry count for this same PR/gate/reason: " count "/" limit "\n"
         "- Previous run summary: " run-dir "/summary.edn\n"
         "- Previous run logs: " run-dir "/events.jsonl and " run-dir "/stderr.log\n"
         (if (= gate "pr-url")
           "- Re-check Notes and PR state. End the final message with the PR URL, or TASK_BOARD_REVIEW_PR: none if no repository change was made, plus exactly one TASK_BOARD_RESULT marker. A trailing reply to a background notification must not replace this report.\n\n"
           "- Expected completion state: update the same PR until draft/mergeability/CI/codex-review gates pass, then return TASK_BOARD_RESULT: continue with the PR URL.\n\n"))))

;; --- BOXP-369: cumulative gate-failure budget ---------------------------
;; The short-term retry limit above is keyed by the failure fingerprint, so a
;; changed review text (or a new head) starts a fresh 1/limit count; BOXP-360
;; observed 58 consecutive automatic retries that way.  This budget counts
;; every retryable gate failure per ticket and per canonical PR independently
;; of the failure text, head, run, runner restart or assignee.  It lives in its
;; own file so clear-pr-gate-retries! (success) never resets it, and records
;; are only ever appended: the only way to continue after exhaustion is an
;; explicit Owner grant (`gate-budget-grant`), which adds budget instead of
;; deleting history.  See docs/project_docs/BOXP-369/plan.md.
;;
;; BOXP-448: the ticket budget scales with the ticket's own PRs.  The ticket
;; limit is max(unit x max(1, N), unit + legacy grants) + additive grants,
;; where N counts distinct canonical PRs this ticket's runs actually put
;; through the PR gate (or failed on), minus PRs first registered by another
;; ticket and PRs the Owner excluded (`gate-budget-exclude-pr`).  Notes links
;; alone never count.  Grants without :kind predate BOXP-448 and only act as a
;; floor (no double counting with unit x N); new grants are :additive.  The
;; BOXP-450: PR counts and historical limits are audit-only; only the ticket
;; pool can stop a run. See docs/project_docs/BOXP-450/plan.md.
;;
;; BOXP-753: when the original ticket has received the result of a finished
;; stagnation review (`停滞レビュー受領: <review>` in its Notes, the review linked
;; through `stagnation-review-of::` and done), the ticket limit is raised once
;; per review to used + unit x max(1, N), so consumption before the review does
;; not stop the run right after it.  Decided only at the run start
;; (reservation), when the PR gate result of a run is recorded (before its PR
;; registrations and its failure are counted) and just before an Owner ticket
;; grant; each review is decided once (applied or not, with the reason)
;; in :stagnation-refreshes, append-only.  Not applied while exhausted, without
;; a failure since the previous refresh, or past the per-ticket cap.  See the
;; vault spec Projects/task-board-gate-budget/spec.md rule 11.

;; BOXP-933: the unit (ticket pool per own PR, max(1, N)) is 20; it was 10.
;; The PR's historical audit-only limit keeps the old 10 (min(10, unit)).
;; See docs/project_docs/BOXP-933/plan.md.
(def gate-failure-budget-max 20)

(def gate-failure-budget-legacy-pr-unit 10)

(defn gate-failure-budget-limit []
  ;; The environment may only tighten the initial budget, never loosen it.
  (let [configured (try (env-long "CODEX_TASK_BOARD_GATE_FAILURE_BUDGET"
                                  (str gate-failure-budget-max))
                        (catch Exception _ gate-failure-budget-max))]
    (max 1 (min gate-failure-budget-max configured))))

(defn gate-failure-budget-path []
  (fs/path (root) "gate-failure-budget.edn"))

(defn gate-failure-budget-lock-path []
  (fs/path (root) "locks" "gate-failure-budget.lock"))

(def ^:private gate-failure-budget-reentrant
  (java.util.concurrent.locks.ReentrantLock.))

(def ^:private gate-failure-budget-hold
  "BOXP-737 (spec R11): {:thread :count :file} of the held budget lock, so the
  holding thread may re-enter it (the lifecycle commit takes it before the ticket
  guard, and budget helpers inside the commit take it again) without re-taking
  the FileLock, which would throw OverlappingFileLockException."
  (atom nil))

(defn current-thread-holds-ticket-guard? []
  (let [t (Thread/currentThread)]
    (boolean (some #(identical? t (:thread %)) (vals @ticket-guard-holds)))))

(defn acquire-gate-failure-budget-lock!
  "BOXP-737 (spec R11): lock order is budget lock -> ticket guard everywhere.
  A thread that holds a ticket guard but not the budget lock is refused (fail
  closed) instead of waiting, so the inverse order can never deadlock with a
  run that holds the budget lock and waits for the ticket guard."
  []
  (let [t (Thread/currentThread)]
    (if (identical? t (:thread @gate-failure-budget-hold))
      (swap! gate-failure-budget-hold update :count inc)
      (do
        (ensure-outer-lock-allowed! "budget lock")
        (.lock gate-failure-budget-reentrant)
        (try
          (fs/create-dirs (fs/parent (gate-failure-budget-lock-path)))
          (let [file (java.io.RandomAccessFile. (str (gate-failure-budget-lock-path)) "rw")]
            (try
              (lock-channel! (.getChannel file))
              (reset! gate-failure-budget-hold {:thread t :count 1 :file file})
              (catch Throwable e
                (.close file)
                (throw e))))
          (catch Throwable e
            (.unlock gate-failure-budget-reentrant)
            (throw e)))))
    true))

(defn release-gate-failure-budget-lock! []
  (let [held @gate-failure-budget-hold]
    (when (identical? (Thread/currentThread) (:thread held))
      (if (> (:count held) 1)
        (swap! gate-failure-budget-hold update :count dec)
        (try
          (reset! gate-failure-budget-hold nil)
          (.close ^java.io.RandomAccessFile (:file held))
          (finally
            (.unlock gate-failure-budget-reentrant)))))))

(defn with-gate-failure-budget-lock [f]
  ;; Same pattern as with-ticket-lock-guard: an in-JVM lock for threads, a
  ;; FileLock for helper commands and replacement runner JVMs on the PVC.
  (acquire-gate-failure-budget-lock!)
  (try
    (f)
    (finally
      (release-gate-failure-budget-lock!))))

(defn with-lifecycle-commit-locks
  "BOXP-737 (spec R11): the lifecycle commit sections take the budget lock and
  then the ticket guard, the same order as budget reservation and the gate
  budget stop, so the ownership check and every write (budgets included) stay in
  one critical section without a lock-order inversion."
  [ticket-id f]
  (with-gate-failure-budget-lock
   #(with-ticket-lock-guard ticket-id f)))

(defn read-gate-failure-budget []
  (merge {:format-version 1 :failures {} :grants [] :reservations {}
          :pr-registrations {} :pr-exclusions [] :stagnation-refreshes [] :start-waits {}}
         (read-edn-file (gate-failure-budget-path) {})))

(defn write-gate-failure-budget! [budget]
  ;; Write a sibling file and rename it so a crash never truncates history.
  (let [path (gate-failure-budget-path)
        tmp (fs/path (fs/parent path) (str ".gate-failure-budget.edn." (random-uuid) ".tmp"))]
    (write-edn-file! tmp budget)
    (fs/move tmp path {:replace-existing true :atomic-move true})))

(defn canonical-pr-id [pr-url]
  ;; owner/repo#N, case-folded: the same PR under any URL spelling (trailing
  ;; path, /files, different case) shares a single budget.
  (when-let [[_ owner repo number] (re-find #"(?i)github\.com/([^/\s]+)/([^/\s]+)/pull/(\d+)"
                                            (str pr-url))]
    (str (str/lower-case owner) "/" (str/lower-case repo) "#" (Long/parseLong number))))

(defn positive-env-long [key default]
  (try (let [n (Long/parseLong (str/trim (env key default)))] (when (pos? n) n))
       (catch Exception _ nil)))

(def same-file-review-mutex (Object.))
(defn same-file-review-threshold []
  (positive-env-long "CODEX_TASK_BOARD_SAME_FILE_REVIEW_STREAK_THRESHOLD" "3"))
(defn same-file-review-path [] (fs/path (root) "same-file-review-streaks.edn"))
(defn with-same-file-review-lock [f]
  (locking same-file-review-mutex
    (let [path (fs/path (root) "locks" "same-file-review-streaks.lock")]
      (fs/create-dirs (fs/parent path))
      (with-open [file (java.io.RandomAccessFile. (str path) "rw") channel (.getChannel file)]
        (let [_lock (lock-channel! channel)] (with-inner-lock-hold :same-file-review f))))))
(defn read-same-file-review-streaks []
  (read-edn-file (same-file-review-path) {:format-version 1 :streaks {}}))
(defn write-same-file-review-streaks! [state]
  (let [path (same-file-review-path) tmp (fs/path (fs/parent path) (str ".same-file-review-streaks." (random-uuid) ".tmp"))]
    (write-edn-file! tmp state)
    (fs/move tmp path {:replace-existing true :atomic-move true})))
(defn record-same-file-review-streak! [ticket-id run-id gate-result]
  (with-same-file-review-lock
    (fn []
      (let [state (read-same-file-review-streaks)
            timestamp (now-str)
            history (atom [])
            cleared (reduce (fn [s pr]
                              (if (get-in s [:streaks ticket-id pr])
                                (do (swap! history conj {:event "reset" :ticket ticket-id :run run-id :pr pr :recorded-at timestamp})
                                    (update-in s [:streaks ticket-id] dissoc pr)) s))
                            state (distinct (keep canonical-pr-id (concat (:checked-pr-urls gate-result) (:merged-pr-urls gate-result)))))
            pr (canonical-pr-id (:url gate-result))
            blocking? (and (= :codex-review (:gate gate-result)) (= :findings (:failure-kind gate-result)) pr)
            threshold (same-file-review-threshold)
            files (when blocking?
                    (into {} (map (fn [file]
                                    (let [old (get-in cleared [:streaks ticket-id pr file])]
                                      ;; Re-processing a run (recovery) must not count it twice.
                                      [file (if (= run-id (last (:runs old)))
                                              old
                                              {:count (inc (or (:count old) 0)) :runs (vec (take-last 5 (conj (vec (:runs old)) run-id))) :updated-at timestamp})]))
                                  (distinct (:blocking-files gate-result)))))
            updated (if blocking? (assoc-in cleared [:streaks ticket-id pr] files) cleared)]
        (when blocking?
          (swap! history conj {:event "blocking" :ticket ticket-id :run run-id :pr pr
                               :files (into {} (map (fn [[f v]] [f (:count v)]) files))
                               :threshold threshold :triggered (vec (sort (keep (fn [[f v]] (when (and threshold (>= (:count v) threshold)) f)) files))) :recorded-at timestamp}))
        (when (not= state updated) (write-same-file-review-streaks! updated))
        (doseq [event @history]
          (spit (str (fs/path (root) "same-file-review-history.jsonl")) (str (json/generate-string event) "\n") :append true))))))
(defn same-file-review-escalation-prompt [ticket-id]
  (when-let [threshold (same-file-review-threshold)]
    ;; Read failures must never break prompt generation: no escalation then.
    (let [streaks (try (get-in (read-same-file-review-streaks) [:streaks ticket-id])
                       (catch Exception e
                         (log! (str "same-file review streak read failed: " (.getMessage e)))
                         nil))
          ;; A streak ends only by a later review result on its PR, so a PR that was closed
          ;; without one would escalate forever: streaks not updated for 7 days are ignored.
          fresh? (fn [data] (try (.isAfter (java.time.Instant/parse (:updated-at data))
                                           (.minus (java.time.Instant/now) (java.time.Duration/ofDays 7)))
                                 (catch Exception _ false)))
          hits (for [[pr files] streaks
                     [file data] files :when (and (>= (:count data) threshold) (fresh? data))] [pr file data])]
      (when (seq hits)
        (str "Same-file review escalation (BOXP-588): codex review reported P0/P1 findings on the same file of the same PR in consecutive review results:\n"
             (apply str (for [[pr file data] (sort-by (juxt first second) hits)]
                          (str "- " pr " " file ": " (:count data) " consecutive (runs: " (str/join ", " (:runs data)) ")\n")))
             "This is an approximation (same PR + same file); the findings may be unrelated problems, and a PR listed here may have been closed or replaced since (then ignore its line). Before fixing the latest finding: (1) compare the consecutive findings (blocking artifacts of those runs) and judge whether they share one root cause; (2) if they do, stop patching findings one at a time: revise the underlying design (for example replace an enumerated list with a fail-closed default) and fix the whole class together with tests for the class; (3) if they are unrelated, record that judgment and the reason in Notes and fix normally; (4) if the design change exceeds the approved scope, this instruction is not an approval: return TASK_BOARD_RESULT: blocked with TASK_BOARD_WAIT_REASON: owner-decision and the evidence, or request a stagnation review. Record your root-cause judgment in Notes. Retry limits, gate budget and the P0/P1 policy are unchanged.\n\n")))))

(defn gate-failure-class [review-gate]
  ;; Keep CI, review and merge-state failures apart from results that could
  ;; not be determined.  Agent/infrastructure interruptions never reach a PR
  ;; gate and are therefore not counted at all.
  (let [gate (:gate review-gate)
        kind (:failure-kind review-gate)]
    (cond
      (= :timeout kind) "result-unknown"
      (= :ci gate) "ci-failure"
      (= :codex-review gate) "review-findings"
      (#{:mergeability :conflict} gate) "merge-state"
      :else "result-unknown")))

(defn gate-failure-class-basis [review-gate]
  (str "gate=" (some-> (:gate review-gate) name)
       "; failure-kind=" (or (some-> (:failure-kind review-gate) name) "none")))

(defn gate-budget-granted [budget scope key]
  (->> (:grants budget)
       (filter #(and (= scope (:scope %)) (= key (:key %))))
       (map #(long (or (:amount %) 0)))
       (reduce + 0)))

(defn gate-budget-usage [budget scope key]
  (let [field (if (= :ticket scope) :ticket :pr)]
    (count (filter #(= key (get % field)) (vals (:failures budget))))))

(defn gate-budget-scope-prs [budget ticket-id]
  (let [records (concat (map #(assoc % :time (:registered-at %)) (vals (:pr-registrations budget)))
                        (map #(assoc % :time (:recorded-at %)) (vals (:failures budget))))
        excluded (set (keep #(when (= ticket-id (:ticket %)) (:pr %)) (:pr-exclusions budget)))]
    (->> records
         (filter :pr)
         (group-by :pr)
         (keep (fn [[pr rs]]
                 (let [earliest (first (sort (map #(or (:time %) "") rs)))
                       owners (set (map :ticket (filter #(= earliest (or (:time %) "")) rs)))]
                   (when (and (contains? owners ticket-id) (not (contains? excluded pr))) pr))))
         sort vec)))

(def stagnation-refresh-cap
  "BOXP-753: automatic refreshes per ticket; further reviews need an Owner grant."
  2)

(defn gate-budget-applied-refreshes [budget ticket-id]
  (filterv #(and (= ticket-id (:ticket %)) (:applied? %)) (:stagnation-refreshes budget)))

(defn gate-budget-status [budget scope key]
  (let [used (gate-budget-usage budget scope key)
        unit (gate-failure-budget-limit)
        grants (filter #(and (= scope (:scope %)) (= key (:key %))) (:grants budget))
        sum (fn [gs] (reduce + 0 (map #(long (or (:amount %) 0)) gs)))]
    (if (= :ticket scope)
      (let [prs (gate-budget-scope-prs budget key)
            n (count prs)
            base (* unit (max 1 n))
            legacy (sum (filter #(not (contains? % :kind)) grants))
            additive (sum (filter #(= :additive (:kind %)) grants))
            refreshes (gate-budget-applied-refreshes budget key)
            refreshed (reduce + 0 (map #(long (or (:amount %) 0)) refreshes))
            limit (+ (max base (+ unit legacy)) additive refreshed)]
        (cond-> {:scope scope :key key :used used :limit limit :exhausted? (>= used limit)
                 :scope-prs prs :n n :base base :legacy-granted legacy :additive-granted additive}
          (seq refreshes) (assoc :review-refreshed refreshed :review-refreshes (count refreshes))))
      (let [limit (+ (min gate-failure-budget-legacy-pr-unit unit) (sum grants))]
        {:scope scope :key key :used used :limit limit :exhausted? false
         :legacy-limit-reached? (>= used limit)}))))

(declare stagnation-review-pattern)

(defn decide-stagnation-refresh
  "BOXP-753 (spec rule 11): the budget after deciding the received reviews
  `review-ids` (oldest first) of `ticket-id`.  A review already decided is
  skipped, so re-delivered or duplicated receipts never refresh twice."
  [budget ticket-id review-ids]
  (reduce
   (fn [b review]
     (if (some #(and (= ticket-id (:ticket %)) (= review (:review %))) (:stagnation-refreshes b))
       b
       (let [{:keys [used limit base exhausted?]} (gate-budget-status b :ticket ticket-id)
             applied (gate-budget-applied-refreshes b ticket-id)
             mark (long (or (:used-at (peek applied)) 0))
             reason (cond
                      exhausted? "exhausted"
                      (<= used mark) "no-failure-since-last-refresh"
                      (>= (count applied) stagnation-refresh-cap) "cap-reached"
                      (<= (+ used base) limit) "remaining-not-below-base")
             record (cond-> {:ticket ticket-id :review review :applied? (nil? reason)
                             :used-at used :limit-before limit :base base :decided-at (now-str)}
                      reason (assoc :reason reason)
                      (nil? reason) (assoc :amount (- (+ used base) limit)))]
         (update b :stagnation-refreshes (fnil conj []) record))))
   budget
   review-ids))

(defn received-stagnation-review-ids
  "Reviews whose receipt (`停滞レビュー受領: <id>`) the Notes of `ticket-id`
  record, in receipt order, that are not in `decided`, are done and link back
  through `stagnation-review-of:: <ticket-id>`.  Only the named review tickets
  are read (no Tickets/ scan).  A ticket or review that cannot be read is left
  out, so nothing is decided for it and the next decision point reads it again."
  [ticket-id decided]
  (try
    (let [path (ticket-path ticket-id)
          text (when (fs/exists? path) (slurp (str path)))
          lines (vec (str/split-lines (or text "")))
          notes (when-let [i (section-index lines "## Notes")]
                  (subvec lines (inc i) (next-section-index lines i)))
          ;; Only a Notes line whose note body starts with the receipt counts;
          ;; examples in Summary/Plan or quotes mid-sentence are not receipts.
          ids (->> notes
                   (keep #(re-find #"^\s*-\s+[^\[\]]*\[[^\]]+\]:\s*停滞レビュー受領:\s*([A-Z][A-Z0-9]*-\d+)\b" %))
                   (map second) distinct (remove #(or (= ticket-id %) (contains? decided %))))
          link (stagnation-review-pattern (java.util.regex.Pattern/quote ticket-id))]
      (filterv (fn [id]
                 (try
                   (let [review-path (ticket-path id)
                         review (when (fs/exists? review-path) (slurp (str review-path)))]
                     (and review (re-find link review)
                          (= "done" (:status (frontmatter-map (vec (str/split-lines review)))))))
                   (catch Exception e
                     (log! (str "stagnation review refresh: could not read " id ": " (.getMessage e)))
                     false)))
               ids))
    (catch Exception e
      (log! (str "stagnation review refresh: could not read " ticket-id ": " (.getMessage e)))
      nil)))

(defn refresh-gate-budget-for-reviews
  "Call under the budget lock with the budget just read."
  [budget ticket-id]
  (let [decided (set (keep #(when (= ticket-id (:ticket %)) (:review %)) (:stagnation-refreshes budget)))
        ids (received-stagnation-review-ids ticket-id decided)]
    (if (seq ids)
      (let [updated (decide-stagnation-refresh budget ticket-id ids)]
        (doseq [rec (drop (count (:stagnation-refreshes budget)) (:stagnation-refreshes updated))]
          (log! (str "stagnation review refresh " ticket-id "/" (:review rec) ": "
                     (if (:applied? rec)
                       (str "limit " (:limit-before rec) " -> " (+ (:limit-before rec) (:amount rec)))
                       (str "not applied (" (:reason rec) ")")))))
        updated)
      budget)))

(defn record-gate-pr-registrations! [ticket-id run-id gate-result]
  (with-gate-failure-budget-lock
   (fn []
     ;; BOXP-753: received reviews are decided before this run registers PRs,
     ;; so the base of a refresh does not include the PRs the run adds now.
     (let [before (read-gate-failure-budget)
           budget (refresh-gate-budget-for-reviews before ticket-id)
           urls (concat (:checked-pr-urls gate-result) (:merged-pr-urls gate-result)
                        (when (not (:ok? gate-result)) [(:url gate-result)]))
           prs (distinct (keep canonical-pr-id urls))
           updated (reduce (fn [b pr]
                             (let [k (str ticket-id "|" pr)]
                               (if (contains? (:pr-registrations b) k) b
                                   (assoc-in b [:pr-registrations k]
                                             {:ticket ticket-id :pr pr :run-id run-id :registered-at (now-str)}))))
                           budget prs)]
       (when (not= before updated) (write-gate-failure-budget! updated))
       updated))))

(defn gate-budget-exclude-pr! [ticket-id pr-id by]
  (with-gate-failure-budget-lock
   (fn []
     (let [budget (read-gate-failure-budget)
           exists? (some #(and (= ticket-id (:ticket %)) (= pr-id (:pr %))) (:pr-exclusions budget))
           updated (if exists? budget
                       (update budget :pr-exclusions (fnil conj [])
                               {:ticket ticket-id :pr pr-id :excluded-by by :excluded-at (now-str)}))]
       (when-not exists? (write-gate-failure-budget! updated))
       (gate-budget-status updated :ticket ticket-id)))))

(defn gate-budget-statuses [budget ticket-id pr-id]
  (cond-> [(gate-budget-status budget :ticket ticket-id)]
    pr-id (conj (gate-budget-status budget :pr pr-id))))

(defn record-gate-failure-budget!
  "Count one retryable gate failure for the ticket and its canonical PR.  The
  record key is ticket/run-id, so re-processing the same run is idempotent."
  [ticket-id run-id agent review-gate]
  (with-gate-failure-budget-lock
   (fn []
     (let [budget (refresh-gate-budget-for-reviews (read-gate-failure-budget) ticket-id)
           pr-id (canonical-pr-id (:url review-gate))
           event-id (str ticket-id "/" run-id)
           event {:ticket ticket-id
                  :pr pr-id
                  :run-id run-id
                  :agent agent
                  :gate (some-> (:gate review-gate) name)
                  :class (gate-failure-class review-gate)
                  :class-basis (gate-failure-class-basis review-gate)
                  :category (get-in review-gate [:diagnostic :category])
                  :recorded-at (now-str)}
           budget (if (contains? (:failures budget) event-id)
                    budget
                    (assoc-in budget [:failures event-id] event))]
       (when-let [hold-ms (System/getenv "CODEX_TASK_BOARD_TEST_GATE_BUDGET_HOLD_MILLIS")]
         ;; Deterministic black-box race hook; unset in the deployment.
         (Thread/sleep (Long/parseLong hold-ms)))
       (write-gate-failure-budget! budget)
       (let [statuses (gate-budget-statuses budget ticket-id pr-id)]
         {:event (get-in budget [:failures event-id])
          :statuses statuses
          :exhausted? (boolean (some :exhausted? statuses))})))))

(defn gate-budget-touched-prs
  "BOXP-1544 (spec rule 10): the PRs `ticket-id` took through a PR gate, whoever
  owns them and whether or not the Owner excluded them, plus the PRs it has
  failed on.  A PR URL in the ticket's body or Notes is not enough: handover
  notes that quote each other's PR made tickets hold back each other's start."
  [budget ticket-id]
  (->> (concat (vals (:pr-registrations budget)) (vals (:failures budget)))
       (filter #(= ticket-id (:ticket %)))
       (keep :pr)
       distinct
       sort
       vec))

(defn gate-budget-exhausted-in? [budget ticket-id]
  (:exhausted? (gate-budget-status budget :ticket ticket-id)))

(defn gate-budget-exhausted-for-ticket?
  "True when the ticket's own cumulative budget is spent. A cheap
  pre-check before taking the ticket lock; `reserve-gate-budget-run!` is the
  authoritative check."
  [ticket-id]
  (gate-budget-exhausted-in? (read-gate-failure-budget) ticket-id))

(defn gate-budget-reservation-live?
  "A reservation lives exactly as long as the ticket lock of its run, so a
  finished, crashed or recovered run never needs an explicit release."
  [{:keys [ticket run-id]}]
  ;; Read under the ticket's lock guard: heartbeat!/acquire-lock! rewrite the
  ;; lock file with a truncating `spit` under that guard, so an unguarded read
  ;; could see an empty file (nil) and drop a live reservation.  Lock order is
  ;; budget lock -> ticket guard; nothing takes the budget lock under a ticket
  ;; guard.
  (with-ticket-lock-guard
   ticket
   (fn []
     (let [path (lock-path ticket)
           live-fallback {:run-id run-id :heartbeat-at (now-str)}
           lock (try (or (read-edn-file path nil)
                         ;; An existing but empty/unreadable lock still fails
                         ;; closed; the next tick re-reads it.
                         (when (fs/exists? path) live-fallback))
                     (catch Exception _ live-fallback))]
       (boolean (and lock (= run-id (:run-id lock)) (not (stale-lock? lock))))))))

(defn note-start-wait!
  "BOXP-1544 (spec rule 12): tell the ticket which PR of which ticket's run it
  waits for.  The marker carries the wait, so one wait records each PR and holder
  once however many ticks refuse the start.  A failed write is retried by the
  next refused tick and never changes the start decision."
  [ticket-id {:keys [wait-id pr holder]}]
  (try
    (let [marker (str "開始待ち（待ち=" wait-id "; PR=" pr "; 使用中=" holder "）:")]
      (append-note-once! ticket-id marker
                         (str marker " この票が触った PR " pr " を " holder
                              " の run が使っているため、この票の run はまだ始めていません。"
                              "同じ PR に2つの票が同時に書かないための待ちです。その run が終わると自動で始まります。")))
    (catch Exception e
      (log! (str "WARN: start wait of " ticket-id " not noted: " (.getMessage e))))))

(defn reserve-gate-budget-run!
  "Authoritative start check, taken after the ticket lock and before any
  lane/Notes transition.  Under the budget lock it re-checks exhaustion and
  serializes runs per PR: while another ticket's live run holds a PR this
  ticket has touched (`gate-budget-touched-prs`), this run does not start.
  Without that, two tickets could concurrently modify the same PR.  Returns
  true when the run may start."
  [ticket-id run-id]
  (let [{:keys [ok? wait]}
        (with-gate-failure-budget-lock
         (fn []
           (let [budget (refresh-gate-budget-for-reviews (read-gate-failure-budget) ticket-id)
                 prs (gate-budget-touched-prs budget ticket-id)
                 live (into {} (filter (comp gate-budget-reservation-live? val))
                            (:reservations budget))
                 holders (into {} (for [r (vals live) :when (not= ticket-id (:ticket r)) pr (:prs r)]
                                    [pr (:ticket r)]))
                 conflict (first (filter holders prs))
                 exhausted? (gate-budget-exhausted-in? budget ticket-id)
                 ok? (and (not exhausted?) (not conflict))
                 ;; The wait lasts from the first refusal until the ticket starts
                 ;; (or is exhausted); its id is the run-id of that refusal.
                 wait (when (and conflict (not exhausted?))
                        {:wait-id (get-in budget [:start-waits ticket-id] run-id)
                         :pr conflict :holder (holders conflict)})]
             (write-gate-failure-budget!
              (-> budget
                  (assoc :reservations
                         (cond-> live
                           ok? (assoc ticket-id {:ticket ticket-id :run-id run-id :prs prs
                                                 :reserved-at (now-str)})))
                  (assoc :start-waits
                         (if wait
                           (assoc (:start-waits budget) ticket-id (:wait-id wait))
                           (dissoc (:start-waits budget) ticket-id)))))
             (cond
               exhausted? (log! (str "gate failure budget exhausted; not starting " ticket-id
                                     " until an Owner gate-budget-grant"))
               conflict (log! (str "gate failure budget: " conflict " is held by the run of "
                                   (:holder wait) "; not starting " ticket-id)))
             {:ok? ok? :wait wait})))]
    ;; Outside the budget lock: Notes take the ticket and vault writer locks.
    (when wait (note-start-wait! ticket-id wait))
    ok?))

(defn gate-budget-report
  "Japanese stop report.  Built only from counts, gate names, classes and the
  derived diagnostic category, never from agent, review or CLI text.
  `review-gate` is nil when the stop is made outside a run (see
  `stop-exhausted-ticket!`)."
  [ticket-id review-gate statuses]
  (let [failures (->> (vals (:failures (read-gate-failure-budget)))
                      (filter #(= ticket-id (:ticket %))))
        by-class (frequencies (map :class failures))]
    (str "ticket のゲート累積失敗上限に到達したため自動再試行を停止しました。"
         " 上限: "
         (str/join ", " (map #(str (if (= :ticket (:scope %)) "ticket " "PR (旧上限・監査) ")
                                   (:key %) " " (:used %) "/" (:limit %)
                                   (when (= :ticket (:scope %))
                                     (str " (PR数N=" (:n %) "×" (gate-failure-budget-limit) ")")))
                             statuses))
         (if review-gate
           (str "。 直近: gate=" (some-> (:gate review-gate) name)
                " 分類=" (gate-failure-class review-gate)
                " (" (gate-failure-class-basis review-gate) ")"
                (when-let [diagnostic (:diagnostic review-gate)]
                  (str " 未解決=" (:category diagnostic) " 根拠=" (:path diagnostic))))
           (str "。 直近: 上限到達済みの ticket が自動 run の対象になっていたため"
                "（前回の停止遷移が未完了、またはカード/担当が戻された）、run を開始せず停止状態へ戻しました"))
         "。 実施済み: 自動修正run " (count failures) "回 ("
         (str/join ", " (map (fn [[k v]] (str k "=" v)) (sort by-class)))
         ")。 必要判断: 未解決指摘への方針を決め、続行する場合は Owner が"
         " ticket へ "
         (str/join " と " (map #(str "`task_board_runner.bb gate-budget-grant " (:key %)
                                      " --amount N --by <Owner>`")
                               (filter :exhausted? statuses)))
         " で追加予算を付与してから担当を戻してください。")))

(defn gate-budget-grant!
  "Owner-only explicit resume: append a grant record.  Failure history is
  never deleted, so the count stays auditable."
  [scope key amount granted-by]
  (when-not (pos? amount)
    (throw (ex-info "amount must be positive" {:amount amount})))
  (with-gate-failure-budget-lock
   (fn []
     (let [budget (cond-> (read-gate-failure-budget)
                    ;; BOXP-753: decide received reviews before the grant, so a
                    ;; review received while exhausted never adds to it later.
                    (= :ticket scope) (refresh-gate-budget-for-reviews key))
           grant {:scope scope :key key :amount amount :kind :additive
                  :granted-by granted-by :granted-at (now-str)}
           budget (update budget :grants (fnil conj []) grant)]
       (write-gate-failure-budget! budget)
       (gate-budget-status budget scope key)))))

(defn record-pr-gate-failure! [ticket-id run-id agent review-gate]
  (let [limit (pr-gate-retry-limit)
        fingerprint (retry-fingerprint review-gate)
        path [:pr-gate-retries ticket-id fingerprint]
        state (runner-state)
        current (get-in state path)
        count (inc (long (or (:count current) 0)))
        record {:pr-url (:url review-gate)
                :gate (some-> (:gate review-gate) name)
                :message (persisted-review-gate-reason review-gate)
                :diagnostic (:diagnostic review-gate)
                :run-id run-id
                :run-dir (str (run-dir ticket-id run-id))
                :agent agent
                :count count
                :limit limit
                :updated-at (now-str)}
        next-state (assoc-in state path record)
        ;; BOXP-369: the cumulative budget is counted independently of the
        ;; fingerprint above, so a new failure text cannot reset it.
        budget (record-gate-failure-budget! ticket-id run-id agent review-gate)]
    (write-runner-state! next-state)
    (assoc review-gate
           :retry-count count
           :retry-limit limit
           :retry-exhausted? (> count limit)
           :budget-exhausted? (:exhausted? budget)
           :gate-budget (mapv #(select-keys % [:scope :key :used :limit]) (:statuses budget))
           :gate-budget-report (when (:exhausted? budget)
                                 (gate-budget-report ticket-id review-gate (:statuses budget))))))

(defn clear-pr-gate-retries! [ticket-id]
  (let [state (runner-state)
        retries (dissoc (:pr-gate-retries state) ticket-id)
        next-state (if (seq retries)
                     (assoc state :pr-gate-retries retries)
                     (dissoc state :pr-gate-retries))]
    (when (not= state next-state)
      (write-runner-state! next-state))))


(defn ticket-repos [ticket-id]
  (->> (str/split (or (:repo (ticket-frontmatter ticket-id)) "") #"[,\s]+")
       (map str/trim)
       (remove str/blank?)
       vec))

;; BOXP-1139: the ghq root holds the shared checkouts and the ticket-dedicated
;; worktrees (spec codex-workspace-cleanup §7). Tests point it at a fixture.
(defn ghq-root []
  (or (not-empty (System/getenv "CODEX_TASK_BOARD_GHQ_ROOT")) "/home/boxp/ghq"))

(defn local-repo-path [repo]
  (let [[owner name] (str/split repo #"/" 2)]
    (when (and owner name)
      (fs/path (ghq-root) "github.com" owner name))))

(defn ticket-worktree-branch [ticket-id run-id]
  (str "codex-task-board/" ticket-id "-" run-id))

(defn git-path [repo-path rev-parse-arg]
  (let [proc @(p/process ["git" "-C" (str repo-path) "rev-parse" rev-parse-arg]
                         {:out :string :err :string})]
    (when (zero? (:exit proc))
      (let [path (str/trim (:out proc))]
        (if (fs/absolute? path)
          path
          (str (fs/path repo-path path)))))))

(declare try-reuse-repo-worktree! record-workspace-prepare!)

;; BOXP-494: the localllm coder resets its worktree to the remote base before
;; and after a run, which would discard a carried-over dirty worktree, so its
;; runs never take the carryover path (they keep the legacy clean-only reuse).
(def ^:dynamic *workspace-carryover-allowed?* true)

;; BOXP-638 S3a: a capacity-relief run started below the hard disk guard gets no
;; repository checkout, so the run that is meant to free space cannot fill it.
(def ^:dynamic *capacity-relief-no-checkout?* false)

(defn prepare-repo-worktree!
  "With :reuse-only? a checkout of the previous run is carried over when it can
  be, and nothing new is made when it cannot."
  [workspace-dir ticket-id run-id repo & [{:keys [reuse-only?]}]]
  (let [source (local-repo-path repo)
        target (fs/path workspace-dir "ghq/github.com" repo)
        branch (ticket-worktree-branch ticket-id run-id)]
    (if-not (and source (fs/exists? source))
      {:repo repo
       :missing true
       :reuse-fallback "source-missing"
       :message (str "Local checkout was not found at " source ". Clone or prepare this repository inside the run workspace if needed.")}
      (let [fallback (atom nil)
            reused (try-reuse-repo-worktree! source target ticket-id run-id repo branch fallback)]
        (or reused
        (when reuse-only?
          {:repo repo :reuse-fallback @fallback
           :message (str "The previous run's worktree could not be carried over (" @fallback ") and stays in that run's workspace. Create a new one only when this run needs it.")})
        (do
        (fs/create-dirs (fs/parent target))
        (let [proc @(p/process ["git" "-C" (str source) "worktree" "add" "-b" branch (str target) "HEAD"]
                               {:out :string :err :string})]
          (if (zero? (:exit proc))
            {:repo repo
             :reuse-fallback @fallback
             :path (str target)
             :branch branch
             :git-dirs (vec (distinct (remove str/blank?
                                               [(git-path target "--git-dir")
                                                (git-path target "--git-common-dir")])))}
            {:repo repo
             :reuse-fallback @fallback
             :worktree-failed true
             :message (str "Could not create a per-run worktree: " (:err proc)
                           " Clone or prepare this repository inside the run workspace if needed.")}))))))))

;; BOXP-1139 (spec codex-workspace-cleanup §7): routes that can use the worktree
;; skill (Claude and Codex CLIs without a sandbox) get no worktree up front.
;; They create a ticket-dedicated worktree under the ghq root only when needed;
;; the runner registers it at the end of the run that made it, offers it to the
;; ticket's next run and reclaims it after the ticket is done.
(def ^:dynamic *ghq-worktree-route?* false)

(declare child-directories command-result workspaces-dir run-id-instant one-line)

(defn ghq-worktree-mode []
  (if (= "off" (some-> (System/getenv "CODEX_TASK_BOARD_GHQ_WORKTREE") str/trim str/lower-case)) :off :on))

(defn ghq-ticket-branch [ticket-id]
  (str "codex-task-board/" ticket-id))

(defn ghq-ticket-worktree-path [ticket-id repo]
  (let [[owner name] (str/split repo #"/" 2)]
    (str (fs/path (ghq-root) "github.com" owner (str name "=codex-task-board-" ticket-id)))))

(defn ghq-normal-path [path]
  (str (fs/normalize (fs/absolutize path))))

(defn ghq-source-repos
  "[owner/repo source] for each shared checkout <ghq>/github.com/<owner>/<repo>."
  []
  (vec (for [owner (child-directories (fs/path (ghq-root) "github.com"))
             source (child-directories owner)
             :let [n (str (fs/file-name source))]
             :when (and (not (str/includes? n "="))
                        (fs/exists? (fs/path source ".git") {:nofollow-links true}))]
         [(str (fs/file-name owner) "/" n) (str source)])))

(defn parse-worktree-porcelain [out]
  (vec (keep (fn [block]
               (let [fields (into {} (keep #(let [[k v] (str/split % #" " 2)] (when (seq k) [k (or v "")]))
                                           (str/split-lines block)))]
                 (when-let [path (get fields "worktree")]
                   {:path path :branch (get fields "branch") :locked? (contains? fields "locked")})))
             (str/split (str out) #"\n\n"))))

(defn ghq-ticket-worktrees-found
  "Worktrees of the shared checkouts on the ticket's branch, with :named? when
  they sit at the §7 place. Throws when a checkout cannot be listed."
  [ticket-id]
  (let [ref (str "refs/heads/" (ghq-ticket-branch ticket-id))]
    (vec (for [[repo source] (ghq-source-repos)
               :let [r (command-result ["git" "-C" source "worktree" "list" "--porcelain"] {:timeout-seconds 60})
                     _ (when-not (zero? (:exit r))
                         (throw (ex-info (str "worktree-list-failed " source) {})))]
               w (parse-worktree-porcelain (:out r))
               :when (= ref (:branch w))]
           {:repo repo :source source :branch (ghq-ticket-branch ticket-id)
            :path (ghq-normal-path (:path w)) :locked? (:locked? w)
            :named? (= (ghq-normal-path (:path w)) (ghq-ticket-worktree-path ticket-id repo))}))))

(defn ghq-registry-path [ticket-id]
  (fs/path (root) "ghq-worktrees" (str ticket-id ".edn")))

(defn ghq-registry
  "Registered entries of the ticket; throws when the file cannot be read."
  [ticket-id]
  (let [v (read-edn-file (ghq-registry-path ticket-id) {})]
    (when-not (and (map? v) (sequential? (:worktrees v []))) (throw (ex-info "ghq-registry-invalid" {})))
    (vec (filter #(and (map? %) (string? (:path %)) (string? (:repo %))) (:worktrees v)))))

(defn write-ghq-registry! [ticket-id entries]
  (let [path (ghq-registry-path ticket-id)]
    (if (empty? entries)
      (fs/delete-if-exists path)
      (let [tmp (fs/path (fs/parent path) (str "." ticket-id ".edn.tmp"))]
        (fs/create-dirs (fs/parent path))
        (spit (str tmp) (str (pr-str {:ticket ticket-id :worktrees (vec entries)}) "\n"))
        (fs/move tmp path {:replace-existing true :atomic-move true})))))

(defn ghq-start-snapshot-path [ticket-id run-id]
  (fs/path (run-dir ticket-id run-id) "ghq-worktrees-start.edn"))

(defn previous-run-checkout?
  "True when the ticket's previous run workspace still holds a checkout of
  `repo`: that run keeps the per-run carryover (protects runs in progress)."
  [ticket-id run-id repo]
  (let [current (run-id-instant run-id)
        previous (when current
                   (first (sort-by (juxt run-id-instant str) #(compare %2 %1)
                                   (filter #(and (not= run-id %) (run-id-instant %)
                                                 (.isBefore (run-id-instant %) current))
                                           (map (comp str fs/file-name) (child-directories (fs/path (workspaces-dir) ticket-id)))))))]
    (boolean (and previous
                  (fs/exists? (fs/path (run-workspace-dir ticket-id previous) "ghq/github.com" repo ".git")
                              {:nofollow-links true})))))

(declare adopt-interrupted-ghq-worktrees! previous-run-linked-repos earlier-run-workspaces earlier-runs-prompt
         linked-worktree-command prepare-scratch! scratch-prompt)

(defn ghq-default-ref
  "The remote default branch as the shared checkout knows it, or nil."
  [source]
  (when (and source (fs/exists? source))
    (let [r (command-result ["git" "-C" (str source) "symbolic-ref" "--short" "refs/remotes/origin/HEAD"] {:timeout-seconds 30})
          ref (str/trim (:out r))]
      (when (and (zero? (:exit r)) (re-matches #"origin/[A-Za-z0-9._/-]+" ref) (not (str/includes? ref "..")))
        ref))))

(defn ghq-workspace-plan!
  "What the prompt offers for the ticket's worktrees under the ghq root, and the
  start snapshot the run end compares against. Nothing is created here."
  [ticket-id run-id repos legacy-repos]
  (try
    (let [found (ghq-ticket-worktrees-found ticket-id)
          registered (adopt-interrupted-ghq-worktrees! ticket-id run-id found (ghq-registry ticket-id))
          known (set (map :path registered))
          _ (do (fs/create-dirs (run-dir ticket-id run-id))
                (spit (str (ghq-start-snapshot-path ticket-id run-id)) (pr-str {:paths (mapv :path found)})))
          live (set (map :path (filter :named? found)))
          reuse (vec (filter #(live (:path %)) registered))
          foreign (vec (for [w found :when (not (known (:path w)))]
                         (assoc w :default-ref (ghq-default-ref (:source w)) :carried? (boolean (some #{(:repo w)} legacy-repos)))))
          taken (set (concat legacy-repos (map :repo reuse) (map :repo foreign)))]
      {:ticket ticket-id
       :run-id run-id
       :workspace-dir (str (run-workspace-dir ticket-id run-id))
       :branch (ghq-ticket-branch ticket-id)
       :reuse reuse
       :foreign foreign
       :create (vec (for [repo (distinct repos) :when (not (taken repo))
                          :let [source (local-repo-path repo)]]
                      {:repo repo :path (ghq-ticket-worktree-path ticket-id repo)
                       :source (some-> source str)
                       :default-ref (ghq-default-ref source)
                       :source-missing? (not (and source (fs/exists? source)))
                       ;; Something already sits at the place (another branch, a
                       ;; leftover directory): never offer to create over it.
                       :occupied? (fs/exists? (ghq-ticket-worktree-path ticket-id repo) {:nofollow-links true})}))})
    (catch Exception e
      (log! (str "ghq-worktree: plan-failed ticket=" ticket-id " " (one-line (.getMessage e))))
      {:ticket ticket-id :branch (ghq-ticket-branch ticket-id) :error (one-line (.getMessage e))
       :reuse [] :foreign []
       :create []})))

(defn register-ghq-worktrees!
  "At the end of a run: registers the ticket-named worktrees under the ghq root
  that did not exist when the run started. Runs only for a run with a start
  snapshot; anything unreadable registers nothing."
  [ticket-id run-id]
  (let [start-path (ghq-start-snapshot-path ticket-id run-id)]
    (when (fs/exists? start-path)
      (try
        (let [start (set (:paths (read-edn-file start-path {})))
              registered (ghq-registry ticket-id)
              known (set (map :path registered))
              found (ghq-ticket-worktrees-found ticket-id)
              fresh (vec (filter #(and (:named? %) (not (known (:path %))) (not (start (:path %)))) found))]
          (doseq [w found :when (and (not (known (:path w))) (not (some #{w} fresh)))]
            (log! (str "ghq-worktree: not-registered ticket=" ticket-id " path=" (:path w)
                       " reason=" (if (:named? w) "existed-at-start" "path-not-named"))))
          (when (seq fresh)
            (write-ghq-registry! ticket-id (into registered (map #(assoc (select-keys % [:repo :path :branch])
                                                                        :registered-run run-id :registered-at (now-str))
                                                                 fresh)))
            (doseq [w fresh] (log! (str "ghq-worktree: register ticket=" ticket-id " path=" (:path w)))))
          fresh)
        (catch Exception e
          (log! (str "ghq-worktree: register-failed ticket=" ticket-id " " (one-line (.getMessage e))))
          nil)))))

(defn prepare-run-workspace! [ticket-id run-id]
  (let [workspace-dir (run-workspace-dir ticket-id run-id)
        relief? *capacity-relief-no-checkout?*
        repos (if relief? [] (ticket-repos ticket-id))
        ghq? (and (not relief?) *ghq-worktree-route?* (= :on (ghq-worktree-mode)))
        carried (if ghq? (filterv #(previous-run-checkout? ticket-id run-id %) repos) repos)
        ;; BOXP-1387: also what the previous run linked for a repository the
        ;; ticket does not name; carried over or left, never made anew.
        extra (if ghq? (vec (remove (set repos) (previous-run-linked-repos ticket-id run-id))) [])
        _ (fs/create-dirs workspace-dir)
        plan (when ghq? (ghq-workspace-plan! ticket-id run-id repos (into carried extra)))
        ;; A plan that could not read git or the registry falls back to the
        ;; per-run worktrees, so the run never starts without a usable place.
        ghq-plan (when-not (:error plan) plan)
        legacy-repos (if ghq-plan carried repos)]
    (let [worktrees (into (mapv #(prepare-repo-worktree! workspace-dir ticket-id run-id %) legacy-repos)
                          (map #(prepare-repo-worktree! workspace-dir ticket-id run-id % {:reuse-only? true}))
                          extra)
          skill-route? (and (not relief?) *ghq-worktree-route?*)
          scratch (when skill-route? (prepare-scratch! ticket-id run-id))
          earlier (when skill-route? (earlier-run-workspaces ticket-id run-id))
          metrics (mapv #(record-workspace-prepare! ticket-id run-id %) worktrees)]
      (try
        (fs/create-dirs (run-dir ticket-id run-id))
        (spit (str (fs/path (run-dir ticket-id run-id) "workspace-reuse.edn"))
              (pr-str (mapv #(select-keys % [:repo :reused-from :reuse-base :reuse-base-reason :reuse-fallback :worktree-failed :carryover :carryover-head :carryover-dirty :branch :detached? :mode :new-bytes-est :new-bytes-basis :moved]) (map merge worktrees metrics))))
        (catch Exception e (log! (str "workspace-reuse: audit-write-failed " (.getMessage e)))))
      (cond-> {:workspace-dir (str workspace-dir) :repo-worktrees worktrees}
        relief? (assoc :capacity-relief true)
        scratch (assoc :scratch-dir scratch)
        (seq earlier) (assoc :earlier-runs earlier)
        ghq-plan (assoc :ghq-worktrees ghq-plan)))))

(defn ghq-workspace-prompt
  "The BOXP-1139 part of the prompt (spec codex-workspace-cleanup §7)."
  [{:keys [ticket run-id branch reuse create foreign] :as plan} earlier-runs]
  (let [q (fn [x] (str "'" (str/replace (str x) "'" "'\"'\"'") "'"))
        root (ghq-root)]
    (str "Ticket-dedicated worktrees under " root " (BOXP-1139): the runner does not create them up front. "
         "When this run has to change a repository, create its worktree with the existing worktree skill (gwq) only then, "
         "with exactly this branch and place: branch " branch " at " root "/github.com/<owner>/<repo>=codex-task-board-" ticket ". "
         "The runner registers worktrees made this way during this run to this ticket when the run ends, offers them to the ticket's next run, "
         "and removes them (and the branch once it is on GitHub) after the ticket is done. Do not run gwq remove on them, do not create other worktrees under " root
         ", and do not touch worktrees that are not this ticket's. Do not edit the shared checkouts (" root "/github.com/<owner>/<repo>) themselves.\n"
         "Do not clone a repository that has a shared checkout: a linked worktree shares its history, a clone copies it to the PVC again.\n"
         (str/join "" (map (fn [{:keys [repo path registered-run adopted-by]}]
                              (str "- " repo " -> " path " (branch " branch "), registered to this ticket by an earlier run: continue there. "
                                   (when (and run-id (= adopted-by run-id))
                                     (str "Run " registered-run " made it and was interrupted, so an index.lock or a half-written checkout can remain: check that no git process uses it before removing a leftover index.lock. "
                                          (when (some #(pos? (compare (str (fs/file-name %)) registered-run)) earlier-runs)
                                            "Until now later runs were told not to use it and may have continued elsewhere: compare it with their checkouts (listed below) and the ticket's branches on GitHub, and continue from the newest work. ")))
                                   "This is the continuation of the same ticket's work: inspect `git status` and `git log` first and do NOT run git reset --hard, git clean, git checkout -- . or git stash drop to discard it.\n"))
                            reuse))
         (str/join "" (map (fn [{:keys [repo path source source-missing? default-ref occupied?]}]
                              (cond
                                source-missing?
                                (str "- " repo ": no shared checkout at " source ". Clone or prepare this repository inside the run workspace if needed.\n")
                                occupied?
                                (str "- " repo ": " path " already exists but is not a worktree on branch " branch ": leave it untouched (do not reset, clean or remove it). If you need this repository, make a linked worktree inside the run workspace instead:\n    " (linked-worktree-command plan {:repo repo :source source :default-ref default-ref}) "\n")
                                :else
                                (str "- " repo ": not created yet. When needed, run this as one command (each step runs only when the previous one succeeded):\n"
                                     "    cd " (q source) " && git fetch origin && test ! -e " (q path) " && gwq add -b " branch " " (q path) " && cd " (q path) " && git reset --hard " (or default-ref "origin/<default-branch>") "\n"
                                     "  (the shared checkout's HEAD can be old, so reset the new worktree to the repository's default branch"
                                     (when-not default-ref ", which the shared checkout does not record: check it with gh repo view --json defaultBranchRef")
                                     ". If any step fails, stop: never run git reset --hard in an existing directory. If the branch already exists, run gwq add without -b and do not reset it).\n")))
                            create))
         (str/join "" (map (fn [{:keys [repo path carried?] :as w}]
                              (str "- " repo ": " path " (branch " branch ") already existed when this run started and is not registered to this ticket: leave it untouched. "
                                   (if carried?
                                     "Use this run's worktree of the repository listed above.\n"
                                     (str "If you need this repository, make a linked worktree inside the run workspace instead; the ticket's next run inherits it from there:\n    " (linked-worktree-command plan w) "\n"))))
                            foreign))
         "For another repository, use the same pattern (git fetch origin in its shared checkout, then gwq add -b " branch " " root "/github.com/<owner>/<repo>=codex-task-board-" ticket ").\n")))

(declare storage-headroom)

(defn storage-advice []
  (let [{:keys [level reserve remaining]} (storage-headroom)]
    (str "PVC at prompt creation: " (name level) " reserve-bytes=" reserve
         " remaining-bytes=" (or remaining "unknown") ". "
         (when (not= level :normal)
           "Recheck df before large writes. Skip optional intermediate frames and redundant builds. Preserve required evidence and deliverables. ")
         "Coordinate installs with delegates. Reuse matching read-only dependencies within this run only, with separate writable outputs. "
         "For a new temporary dependency pinned by full SHA that needs no history or tags, use "
         "git clone --depth=1 --no-tags --revision=<SHA> <URL> <new-dir> and verify HEAD equals the pin. "
         "Never substitute another revision or change ticket worktree setup. Skip cloning in capacity relief. "
         "Before exit, clean up only disposable copies and caches you created in this run once no longer in use. "
         "Preserve shared, resumable, unpushed, unsaved, unique, unknown or held files and evidence. "
         "For a Studio web bundle check alone, from apps/kohako-studio/web use node /opt/codex-workspace/task-board/studio-bundle-check.mjs (no dist or public copy). Use the normal build for delivery or output checks.\n")))

(defn workspace-prompt [workspace]
  (let [repo-worktrees (:repo-worktrees workspace)
        prepared (filter :path repo-worktrees)
        unavailable (remove :path repo-worktrees)]
    (str "Ticket run workspace: " (:workspace-dir workspace) "\n"
         (if (seq prepared)
           (str "Repository worktrees for this run:\n"
                (str/join "" (map (fn [{:keys [repo path branch reused-from reuse-base reuse-base-reason carryover carryover-head carryover-dirty]}]
                                    (str "- " repo " -> " path " (branch " (or branch "detached") ")\n"
                                         (when carryover (str "  Carried over from previous run " reused-from " as-is (HEAD " carryover-head ", branch " (or branch "detached") "; " (:modified carryover-dirty) " modified, " (:untracked carryover-dirty) " untracked, " (:unpushed carryover-dirty) " unpushed commits). This is the continuation of the same ticket's work: inspect `git status` and `git log` first and do NOT run git reset --hard, git clean, git checkout -- . or git stash drop to discard it. Create or switch branches only after committing or deliberately preserving these changes.\n"))
                                         (when (and reused-from (not carryover)) (str "  Reused from previous run " reused-from "; tracked files are clean "
                                                                (if (contains? #{"studio-dist-keep-head" "bff-dist-keep-head"} reuse-base-reason)
                                                                  (str "at the previous run's own HEAD (" reuse-base "), kept to preserve its verified dist; it can include that run's already-pushed commits, so switch to the correct base or PR branch before committing.")
                                                                  (str "at " reuse-base " on a new branch (source HEAD, or the previous run's default-branch base when that is newer)."))
                                                                " Regenerable ignored outputs (node_modules, dist, ...) may remain; reinstall or rebuild when relevant.\n"))))
                                  prepared))
                "Use these per-run worktrees for repository changes. Do not edit shared checkouts under /home/boxp/ghq for this task.\n")
           (if (:capacity-relief workspace)
             (str "No repository worktree was prepared: this capacity-relief run started while free disk space is below the runner's guard (BOXP-638 S3a). "
                  "Work on freeing space without new clones, builds or installs; if a repository change is needed, return blocked so a normal run takes it once space is back.\n")
             (when-not (:ghq-worktrees workspace) "No repository worktree was prepared for this ticket.\n")))
         (when-let [plan (:ghq-worktrees workspace)] (ghq-workspace-prompt plan (:earlier-runs workspace)))
         (earlier-runs-prompt (:earlier-runs workspace))
         (when-not (:capacity-relief workspace) (storage-advice))
         "Storage placement: put temporary clones, extra worktrees, caches, build outputs and verification copies inside this run workspace (automatic cleanup can be held). When verification needs a copy of a built site or large tracked assets, do not duplicate files already tracked in the repository; reference the checkout path or symlink into it. Do not create temporary copies or caches under /home/boxp/ghq, ~/.cache or elsewhere in the home directory, where nothing cleans them up. Verification media (screenshots, screen recordings, rendered frames, comparison images, audio) must not be written or copied into the Obsidian vault, which syncs to a size-limited remote: keep the media that has to be kept under /home/boxp/verification-artifacts/<TICKET>/<label>/ (outside the vault, not cleaned up) and record in the vault only a text summary of the result and that path. Images the ticket itself asks for as deliverables are not verification media.\n"
         (when (:ghq-worktrees workspace)
           "The ticket-dedicated worktrees under /home/boxp/ghq described above are the only exception to that placement rule.\n")
         (when-let [dir (:scratch-dir workspace)] (scratch-prompt dir))
         (when (seq unavailable)
           (str "Repositories that need preparation inside this run workspace:\n"
                (str/join "" (map (fn [{:keys [repo message]}]
                                    (str "- " repo ": " message "\n"))
                                  unavailable)))))))

(defn workspace-add-dirs [workspace]
  (->> (:repo-worktrees workspace)
       (mapcat :git-dirs)
       (remove str/blank?)
       distinct
       vec))

;; BOXP-604 / BOXP-611: the runner does not mandate Codex (terra) delegation for
;; Claude parents, which already use lower-cost subagents on their own. `optional`
;; was trialled in BOXP-604 and confirmed as the default by the Owner in BOXP-611
;; (total saving not proven; keep watching the rollback signals). `required`
;; restores the previous contract (done needs verified delegation or an exemption);
;; `optional` keeps the helper available but neither instructs nor gates it. Only
;; the Claude parents below are affected: codex-sol/full/astra parents, the
;; independent codex review, PR gates, budgets and retry limits are unchanged.
(def delegation-modes #{"required" "optional"})
(def default-delegation-mode "optional")
(def optional-delegation-agents #{"fable" "claude-fable" "claude-opus"})

(defn delegation-mode []
  (let [v (some-> (System/getenv "CODEX_TASK_BOARD_DELEGATION_MODE") str/trim str/lower-case)]
    (if (contains? delegation-modes v) v default-delegation-mode)))

(defn delegation-optional-for? [agent]
  (and (= "optional" (delegation-mode)) (contains? optional-delegation-agents agent)))

(def optional-delegation-policy-line
  (str "- Codex delegation is optional for this run: the runner neither requires nor checks it. "
       "Use subagents or lower-cost models at your own discretion when they reduce the total cost of the task "
       "(parent + children + review + retries) without lowering quality; do work yourself when delegation overhead would exceed the saving. "
       "Retain final judgment and verify delegated results.\n"))

(defn fable-policy-prompt []
  (str "Fable routing policy:\n"
       "- You are the Claude Code fable entry point for this Task Board run.\n"
       "- Minimize fable token and limit consumption. Keep your own work focused on short judgment, routing, review perspective, and concise direction.\n"
       (if (delegation-optional-for? "fable")
         optional-delegation-policy-line
         (str "- Delegate long investigation, implementation, file editing, and test execution to Codex whenever practical. If no explicit Codex model is supplied, use the default Codex route: gpt-6.1-terra (cost-efficient), unless CODEX_TASK_BOARD_MODEL overrides it. Reserve gpt-6.2-sol (the codex-sol/codex-full route; for a delegated subtask set CODEX_TASK_BOARD_MODEL=gpt-6.2-sol) for high-complexity tasks; a coding subtask (implementation, file editing, tests) delegated with `run coding` on that route runs on gpt-6.3-astra instead (BOXP-1221). Reserve gpt-6.3-astra (via codex-astra assignee) for the most demanding tasks requiring the highest capability. Use the prepared workspace and repository worktrees from this prompt.\n"
              "- If delegation is unavailable, report blocked. Do not fall back to another API key.\n"))
       "- If Codex is delegated work, preserve the Task Board runner contract: include a concise delegated-work summary in your final response and end with exactly one TASK_BOARD_RESULT marker that the runner can parse.\n"
       "- For repository changes, make sure a GitHub PR URL is included before returning TASK_BOARD_RESULT: continue. If no repository changes were made, include TASK_BOARD_REVIEW_PR: none.\n"
       "- Progress logging: at each milestone (investigation complete, approach decided, PR created, blocker encountered), append a note to the ticket Notes by running: bb ~/.claude/skills/obsidian-task-board/bin/task-board.bb append-note TICKET_ID --vault \"$CODEX_TASK_BOARD_VAULT\" --source fable --note \"<milestone summary>\". For lengthy work, log a concise checkpoint before CODEX_TASK_BOARD_AGENT_IDLE_TIMEOUT_SECONDS elapses; an entirely idle run is stopped and retried.\n\n"))

(defn claude-policy-prompt [agent]
  (str "Claude Code routing policy:\n"
       "- You are the " agent " entry point for this Task Board run. Complete the task using the explicitly selected Claude model.\n"
       (when (delegation-optional-for? agent)
         optional-delegation-policy-line)
       (when (and (contains? #{"claude-fable" "claude-opus"} agent) (not (delegation-optional-for? agent)))
         (str "- Delegate independent investigation, implementation, file editing, and test execution to Codex whenever practical. Use the default Codex route (gpt-6.1-terra, unless CODEX_TASK_BOARD_MODEL overrides it); reserve gpt-6.2-sol (the codex-sol/codex-full route; for a delegated subtask set CODEX_TASK_BOARD_MODEL=gpt-6.2-sol) for high-complexity work, where a coding subtask delegated with `run coding` runs on gpt-6.3-astra instead (BOXP-1221), and gpt-6.3-astra for the most demanding work. Retain final judgment and verify delegated results.\n"
              "- If delegation is unavailable, report blocked. Do not fall back to another API key.\n"))
       "- Preserve the Task Board runner contract: include a concise work summary in your final response and end with exactly one TASK_BOARD_RESULT marker that the runner can parse.\n"
       "- For repository changes, make sure a GitHub PR URL is included before returning TASK_BOARD_RESULT: continue. If no repository changes were made, include TASK_BOARD_REVIEW_PR: none.\n\n"))

;; BOXP-851: per-ticket AI plugins for Claude Code runs (vault spec
;; Projects/task-board-agent-plugins/spec.md). Only allow-listed names, only the
;; pinned copy baked into the image, only for this session (--plugin-dir).
(def agent-plugin-names #{"pstack"})

(defn agent-plugin-root []
  (env "CODEX_TASK_BOARD_AGENT_PLUGIN_ROOT" "/opt/codex-workspace/plugins"))

(defn agent-plugin-plan
  "nil when the ticket asks for no plugin; otherwise which requested plugins this
  run loads and why the others are skipped."
  [agent ticket-fm]
  (let [requested (->> (str/split (str/replace (str (:agent-plugins ticket-fm)) #"[\"'\[\]]" " ") #"[,\s]+")
                       (remove str/blank?)
                       distinct
                       vec)]
    (when (seq requested)
      (let [decide (fn [name]
                     (let [dir (str (fs/path (agent-plugin-root) name))]
                       (cond (not (claude-assignee? agent)) {:name name :reason "not-claude-route"}
                             (not (contains? agent-plugin-names name)) {:name name :reason "unknown-name"}
                             (not (fs/regular-file? (fs/path dir ".claude-plugin" "plugin.json")))
                             {:name name :reason "not-installed"}
                             :else {:name name :dir dir})))
            decisions (map decide requested)]
        {:requested requested
         :loaded (vec (keep #(when (:dir %) (:name %)) decisions))
         :dirs (vec (keep :dir decisions))
         :skipped (vec (remove :dir decisions))}))))

(defn agent-plugin-args [plan]
  (vec (mapcat (fn [dir] ["--plugin-dir" dir]) (:dirs plan))))

(defn agent-plugin-prompt [plan]
  (when (seq (:loaded plan))
    (str "Agent plugins loaded for this run only: " (str/join ", " (:loaded plan)) ".\n"
         (when (some #{"pstack"} (:loaded plan))
           "- pstack (Poteto's official pstack, pinned copy) is available: run a skill with /pstack:<name> or read its SKILL.md under the plugin directory, mapped with pstack's docs/harness/claude-code.md.\n")
         "- The Task Board runner contract comes first: the ticket's Conditions, the approved scope, the PR gates and merge rules, the TODO commands and exactly one TASK_BOARD_RESULT marker. Where a plugin playbook says otherwise (shipping, autopilot, autonomous run, never-block-on-the-human, landing a stack), follow this prompt.\n"
         "- Do not run setup-pstack or write ~/.claude/rules, and do not follow plugin advice that adds cost or permission: no fast mode, no non-Claude model panels, no new billing.\n\n")))

;; BOXP-908: the same pinned plugin for Codex that writes code (vault spec
;; Projects/task-board-agent-plugins/spec.md, "Codex 経路"). Codex reads the
;; official `.claude-plugin` tree natively from its plugin cache; the runner keeps
;; an unchanged copy under its own namespace and enables it per session with -c.
;; `agent-plugins` (Claude Code) is a different key and is not read here.
(def codex-plugin-namespace "codex-task-board")
(def codex-plugin-actions #{:implement :review-fix :blocked-retry})

;; The installed plan of the current run, read by prompt-for (nil elsewhere).
(def ^:dynamic *codex-plugin-plan* nil)

(defn codex-home []
  (env "CODEX_HOME" (str (System/getProperty "user.home") "/.codex")))

(defn- direct-codex-route? [agent]
  (and (some? (parse-codex-assignee agent))
       (not (claude-assignee? agent))
       (not (antigravity-assignee? agent))
       (not (localllm-assignee? agent))
       (not= localllm-coder-assignee agent)))

(declare delegation-route?)

(defn- plugin-source-commit [dir]
  (let [f (fs/path dir ".source-commit")]
    (when (fs/regular-file? f)
      (let [c (str/trim (slurp (str f)))]
        (when (re-matches #"[0-9a-f]{40}" c) c)))))

(defn codex-plugin-plan
  "nil when the ticket asks for no Codex plugin; otherwise which requested
  plugins Codex loads in this run, for which targets (direct run, delegated
  children), and why the others are skipped. Does not touch the cache."
  [agent action ticket-fm]
  (let [requested (->> (str/split (str/replace (str (:codex-plugins ticket-fm)) #"[\"'\[\]]" " ") #"[,\s]+")
                       (remove str/blank?)
                       distinct
                       vec)]
    (when (seq requested)
      (let [targets (cond-> []
                      (direct-codex-route? agent) (conj "direct")
                      (delegation-route? agent) (conj "delegated"))
            decide (fn [name]
                     (let [dir (str (fs/path (agent-plugin-root) name))]
                       (cond (not (contains? codex-plugin-actions action)) {:name name :reason "not-implementation-action"}
                             (empty? targets) {:name name :reason "no-codex-route"}
                             (not (contains? agent-plugin-names name)) {:name name :reason "unknown-name"}
                             (not (and (fs/regular-file? (fs/path dir ".claude-plugin" "plugin.json"))
                                       (plugin-source-commit dir)))
                             {:name name :reason "not-installed"}
                             :else {:name name :dir dir :commit (plugin-source-commit dir)})))
            decisions (map decide requested)]
        {:requested requested
         :loaded (vec (keep #(when (:dir %) (:name %)) decisions))
         :skipped (vec (remove :dir decisions))
         :targets targets
         :sources (vec (filter :dir decisions))}))))

(defn- install-codex-plugin!
  "Put an unchanged copy of the pinned tree at
  $CODEX_HOME/plugins/cache/<ns>/<name>/<commit>, keeping only that version.
  Returns the installed path, or nil on failure."
  [{:keys [name dir commit]}]
  (try
    (let [cache (fs/path (codex-home) "plugins" "cache" codex-plugin-namespace name)
          target (fs/path cache commit)
          ready? #(= commit (plugin-source-commit target))]
      (when-not (ready?)
        (let [staging-root (fs/path (codex-home) "plugins" ".codex-task-board-staging")
              _ (fs/create-dirs staging-root)
              staging (fs/path staging-root (str (java.util.UUID/randomUUID)))]
          (try
            (fs/copy-tree dir staging {:copy-attributes true})
            (fs/create-dirs cache)
            ;; Another run may have put the same version in place meanwhile.
            (when-not (ready?)
              (when (fs/exists? target) (fs/delete-tree target))
              (try (fs/move staging target {:atomic-move true})
                   (catch Exception e (when-not (ready?) (throw e)))))
            (finally (when (fs/exists? staging) (fs/delete-tree staging))))))
      (when (ready?)
        (doseq [other (fs/list-dir cache)
                :when (not= (str (fs/file-name other)) commit)]
          (fs/delete-tree other))
        (str target)))
    (catch Exception e
      (log! (str "codex plugin install failed for " name ": " (.getMessage e)))
      nil)))

(defn install-codex-plugins!
  "Install every loadable plugin of the plan into the Codex cache; a failed copy
  moves that plugin to :skipped with install-failed. The run always continues."
  [plan]
  (when plan
    (let [results (map (fn [src] (assoc src :path (install-codex-plugin! src))) (:sources plan))
          ok (filter :path results)
          failed (remove :path results)]
      (-> plan
          (assoc :loaded (vec (map :name ok))
                 :sources (vec ok))
          (update :skipped into (map (fn [s] {:name (:name s) :reason "install-failed"}) failed))))))

(defn- codex-plugin-ids [plan]
  (vec (for [n (:loaded plan)] (str n "@" codex-plugin-namespace))))

(defn codex-plugin-args [plan]
  (if (some #{"direct"} (:targets plan))
    (vec (mapcat (fn [id] ["-c" (str "plugins." id ".enabled=true")]) (codex-plugin-ids plan)))
    []))

(defn codex-plugin-env [plan]
  (if (and (some #{"delegated"} (:targets plan)) (seq (:loaded plan)))
    {"TASK_BOARD_DELEGATION_CODEX_PLUGINS" (str/join "," (codex-plugin-ids plan))}
    {}))

(defn codex-plugin-prompt [plan]
  (when (seq (:loaded plan))
    (let [direct? (some #{"direct"} (:targets plan))
          delegated? (some #{"delegated"} (:targets plan))]
      (str (when direct?
             (str "Codex plugins loaded for this run only: " (str/join ", " (:loaded plan)) ".\n"
                  (when (some #{"pstack"} (:loaded plan))
                    (let [src (first (filter #(= "pstack" (:name %)) (:sources plan)))]
                      (str "- pstack (Poteto's official pstack, pinned copy " (:commit src) ") is listed in your skills as pstack:<name>; "
                           "read its SKILL.md under " (codex-home) "/plugins/cache/" codex-plugin-namespace "/pstack/" (:commit src) "/skills/<name>/SKILL.md. "
                           "Its skills are written for Cursor/Claude Code: map tool names to your own tools.\n")))
                  "- Use a plugin skill only when it fits this task, and name the skills you used in your final summary.\n"
                  "- The Task Board runner contract comes first: the ticket's Conditions, the approved scope, the PR gates and merge rules, the TODO commands and exactly one TASK_BOARD_RESULT marker. Where a plugin playbook says otherwise (shipping, autopilot, autonomous run, never-block-on-the-human, landing a stack), follow this prompt.\n"
                  "- Do not run setup-pstack or write ~/.claude or ~/.cursor rules, and do not follow plugin advice that adds cost or permission: no fast mode, no other model panels, no new billing.\n"))
           (when delegated?
             (str "- Codex children you delegate with the Task Board delegation helper in this run get "
                  (str/join ", " (:loaded plan)) " (pinned) loaded; this does not change your own tools.\n"))
           "\n"))))

(defn antigravity-policy-prompt [agent]
  (str "Antigravity CLI routing policy:\n"
       "- You are the " agent " entry point for this Task Board run: the Owner's runner script started the official Antigravity CLI directly in headless mode.\n"
       "- Do the work yourself. Do not start other coding agent CLIs (claude, codex, cursor-agent, pi, agy) or the delegation helper from this run.\n"
       "- Do not read, copy, print or forward Antigravity or Google credentials, and do not switch to an API key, Application Default Credentials or AI credits. If the quota runs out, stop and report blocked.\n"
       "- Preserve the Task Board runner contract: include a concise work summary in your final response and end with exactly one TASK_BOARD_RESULT marker that the runner can parse.\n"
       "- For repository changes, make sure a GitHub PR URL is included before returning TASK_BOARD_RESULT: continue. If no repository changes were made, include TASK_BOARD_REVIEW_PR: none.\n\n"))

(defn codex-sol-policy-prompt [agent]
  (str "High-cost model routing policy:\n"
       "- You are the " agent " high-cost entry point for this Task Board run.\n"
       "- Focus your own effort on task decomposition, results integration, critical decisions, and final review.\n"
       "- Delegate independent investigation, implementation, and verification to lower-cost models whenever practical. Use the codex (gpt-6.1-terra) assignee as the default delegation route, unless CODEX_TASK_BOARD_MODEL overrides it.\n"
       "- Do NOT delegate: tasks smaller than the delegation overhead, tasks requiring shared context or elevated permissions, and tasks requiring final judgment or acceptance.\n"
       "- If delegation fails, follow the Delegation contract. Do not use recursive delegation.\n"
       "- If delegation is unavailable, report blocked. Do not fall back to another API key.\n"
       "- If Codex is delegated work, preserve the Task Board runner contract: include a concise delegated-work summary in your final response and end with exactly one TASK_BOARD_RESULT marker that the runner can parse.\n"
       "- For repository changes, make sure a GitHub PR URL is included before returning TASK_BOARD_RESULT: continue. If no repository changes were made, include TASK_BOARD_REVIEW_PR: none.\n"
       "- Progress logging: at each milestone (investigation complete, approach decided, PR created, blocker encountered), append a note to the ticket Notes by running: bb ~/.codex/skills/obsidian-task-board/bin/task-board.bb append-note TICKET_ID --vault \"$CODEX_TASK_BOARD_VAULT\" --source codex --note \"<milestone summary>\"\n\n"))

(defn codex-astra-policy-prompt [agent]
  (str "Highest-capability model routing policy:\n"
       "- You are the " agent " top-tier entry point for this Task Board run. You run on gpt-6.3-astra, the most capable and highest-cost model available.\n"
       "- Reserve your own compute for the most demanding subtasks: complex reasoning, cross-cutting architectural decisions, synthesis of ambiguous requirements, and final acceptance checks.\n"
       "- Aggressively delegate to lower-cost models for any work that does not require gpt-6.3-astra capability. Use the delegation helper for implementation and investigation.\n"
       "- Do NOT delegate: tasks requiring your full reasoning capacity, tasks with shared context that cannot be serialized, and final quality judgments.\n"
       "- If delegation fails, follow the Delegation contract. Do not escalate or use recursive delegation.\n"
       "- If delegation is unavailable, report blocked. Do not fall back to another API key.\n"
       "- If Codex is delegated work, preserve the Task Board runner contract: include a concise delegated-work summary in your final response and end with exactly one TASK_BOARD_RESULT marker that the runner can parse.\n"
       "- For repository changes, make sure a GitHub PR URL is included before returning TASK_BOARD_RESULT: continue. If no repository changes were made, include TASK_BOARD_REVIEW_PR: none.\n"
       "- Progress logging: at each milestone (investigation complete, approach decided, PR created, blocker encountered), append a note to the ticket Notes by running: bb ~/.codex/skills/obsidian-task-board/bin/task-board.bb append-note TICKET_ID --vault \"$CODEX_TASK_BOARD_VAULT\" --source " agent " --note \"<milestone summary>\"\n\n"))

(defn append-note-instruction [agent ticket-id]
  (let [helper (if (claude-assignee? agent)
                 "~/.claude/skills/obsidian-task-board/bin/task-board.bb"
                 "~/.codex/skills/obsidian-task-board/bin/task-board.bb")]
    (str "Progress logging: at each milestone during your work (investigation complete, approach decided, PR created, blocker encountered), "
         "and before CODEX_TASK_BOARD_AGENT_IDLE_TIMEOUT_SECONDS elapses during lengthy work, "
         "append a note to this ticket's Notes by running:\n"
         "  bb " helper " append-note " ticket-id " --vault \"$CODEX_TASK_BOARD_VAULT\" --source " agent " --note \"<milestone summary>\"\n")))

(def spec-first-standard-note "Projects/lean-spec-driven-testing/standard.md")
(def spec-index-module-path "/opt/codex-workspace/task-board/spec_index.bb")

(declare waiting-lane-enabled? blocked-owner-only?)
(def legacy-result-marker-contract
  "End your final message with exactly one marker line: TASK_BOARD_RESULT: done, TASK_BOARD_RESULT: continue, or TASK_BOARD_RESULT: blocked\nWhen returning blocked, also add exactly one line TASK_BOARD_WAIT_REASON: owner-decision | external-hold | new-scope | agent-recoverable (owner-decision = needs the Owner's decision or acceptance, external-hold = waiting on an external system/person, new-scope = work outside the approved scope, agent-recoverable = the agent could recover with a retry/fix).\nIf you return blocked only because time must pass (observation window, scheduled job, rollout), also add exactly one line TASK_BOARD_RECHECK_AT: <UTC ISO-8601 instant> between 5 minutes and 14 days ahead; the runner stores a recheck reservation and hands the card back to you as blocked-retry at that time without Owner action. Do not register your own cron for it.\n")

(defn result-marker-contract
  "The final-marker contract of implement / blocked-retry / review-fix runs.
  BOXP-883 S3: with the Waiting flag on, a stop the runner can check by itself
  (a time, other tickets reaching Done) is `waiting`; blocked is for the Owner."
  []
  (if-not (waiting-lane-enabled?)
    legacy-result-marker-contract
    (str "End your final message with exactly one marker line: TASK_BOARD_RESULT: done, TASK_BOARD_RESULT: continue, TASK_BOARD_RESULT: waiting, or TASK_BOARD_RESULT: blocked\n"
         "Return waiting when the work can only continue after a condition the runner checks by itself: a time (observation window, scheduled job, rollout) or other tickets reaching Done. Add TASK_BOARD_WAIT_UNTIL: <UTC ISO-8601 instant> between 5 minutes and 14 days ahead and/or TASK_BOARD_WAIT_FOR: BOXP-N[, BOXP-M] (at most 5 tickets, optionally TASK_BOARD_WAIT_DEADLINE: <UTC ISO-8601 instant> between 1 hour and 14 days ahead; without it the deadline is 14 days). The card moves to Waiting with you as assignee, no one is notified, and the runner hands it back to you once when every condition holds; "
         (if (blocked-owner-only?)
           "a dependency still open at the deadline, or deleted, hands the card back to you as Ready: then proceed without it, wait again with a new deadline, or return blocked owner-decision if only the Owner can settle it. "
           "a dependency still open at the deadline goes to the Owner instead. ")
         "Before returning waiting, append to Notes what you wait for and what the next run checks. Do not register your own cron for it.\n"
         (if (blocked-owner-only?)
           (str "Waiting on an external system or person that needs no Owner action is not an Owner block: if you know when to check again, return waiting with TASK_BOARD_WAIT_UNTIL; if you do not know a time, return blocked with TASK_BOARD_WAIT_REASON: external-hold and no time, which the runner turns into waiting with a 24-hour recheck (the Owner is not asked). Never return waiting without a time or ticket condition: it is only retried after 1 hour and repeated retries end in the Owner's Blocked. A run whose process fails is handed back to you after 1 hour (after the usage-limit reset when a limit stopped it).\n"
                "Return blocked only when only the Owner can act (a decision, acceptance, input, physical check or permission; work outside the approved scope; raising a retry or budget limit), or as the timeless external-hold above: add exactly one line TASK_BOARD_WAIT_REASON: owner-decision | external-hold | new-scope | agent-recoverable (owner-decision = needs the Owner's decision or acceptance, external-hold = waiting on an external system/person, new-scope = work outside the approved scope, agent-recoverable = the agent could recover with a retry/fix).\n")
           "Return blocked only when the Owner must decide, accept or act (or the work is outside the approved scope, or failed in a way you cannot recover): add exactly one line TASK_BOARD_WAIT_REASON: owner-decision | external-hold | new-scope | agent-recoverable (owner-decision = needs the Owner's decision or acceptance, external-hold = waiting on an external system/person, new-scope = work outside the approved scope, agent-recoverable = the agent could recover with a retry/fix).\n"))))

(defn spec-first-contract-prompt
  "BOXP-673: the standard order of work for new behaviour and behaviour changes. It asks
  for a stated reason when the order does not apply, never for a Lean file as a form.
  BOXP-805: the TLA+ decision is made at the same point as the Lean one; it is never required
  unconditionally, only reasoned."
  []
  (str "Spec-first development (standard for new behaviour and behaviour changes; details: $CODEX_TASK_BOARD_VAULT/" spec-first-standard-note "):\n"
       "- Order: (1) a short Japanese spec with concrete examples in the feature's current-spec note in the Obsidian vault (find it with: bb " spec-index-module-path " show <feature> --vault \"$CODEX_TASK_BOARD_VAULT\", or list; a note marked proposal or history is not the current spec), with a state transition diagram plus conditions and exceptions when state and order matter; (2) for rules that must hold in every order over a small state machine, a Lean model and its properties; (3) tests whose expected results come from the spec or the model, not from the implementation, seen failing first; (4) the implementation, changed until they pass.\n"
       "- Keep the three claims apart: the spec is right / the model's proofs hold / the implementation agreed with the model on the enumerated sequences only. Record what the model leaves out, the enumeration depth and that real concurrency is not covered.\n"
       "- At the same point as the Lean decision, also decide whether a TLA+ model checked with TLC is needed. Candidates: interleaving between processes or concurrent runs, retries, duplicates, interruption and resume, out-of-order events, or safety and liveness properties across steps (the Lean replay runs one operation at a time and cannot show interleavings; example: tests/codex-workspace/tla-lock-model/). TLA+ is not required by default, is not added for form, and does not replace Lean or the tests. Record in one line, in the existing spec note, PR body or Notes, whether TLA+ is used and why; if used, also the properties checked and what TLA+, Lean and the implementation tests each cover.\n"
       "- When this order or the Lean step does not apply (wording, configuration or documentation only, a plain input-output function already covered by direct tests, a flow decided by an external response, no rule that can be stated), say so in one line with the reason in the PR body or Notes. Do not attach a Lean file for form, and do not copy expected values from the implementation.\n"))

(defn delegation-route? [agent]
  (and (not= localllm-coder-assignee agent)
       (or (contains? #{"fable" "claude-fable" "claude-opus"} agent)
           (contains? #{"codex-sol" "codex-full" "codex-astra"}
                      (:base-assignee (parse-codex-assignee agent))))))

(defn delegation-required? [agent]
  (and (delegation-route? agent) (not (delegation-optional-for? agent))))

(def delegation-helper
  (str (fs/path (fs/parent (fs/absolutize (System/getProperty "babashka.file"))) "delegate.py")))

(defn delegation-prompt []
  (str "Delegation contract: run `python3 " delegation-helper " run` with the subtask on stdin; "
       "use `run coding` instead when the subtask is coding (implementation, file editing, tests). "
       "This runs one lower-cost Codex child; verify its result. Each run gets one attempt, so put the whole subtask in it, and let the helper finish: it stops itself after 30 minutes, so give any wrapper a longer timeout and do not stop it early. "
       "A refused second attempt ('Delegation already attempted'), a child failure or a timeout is not a blocker by itself: record what happened in Notes, then finish what you safely can or return continue so the next run gets a new attempt (automatic continuations without progress are limited). "
       "Delegation counts as unavailable, so return blocked, only when a retry cannot help: missing authentication or permission, an authentication or budget hold, or the same failure repeating across runs. Never substitute another model or API. "
       "If the entire task is exempt, record exactly one reason using `python3 " delegation-helper
       " exempt <reason>` where reason is small-task, shared-context, elevated-permissions, final-judgment, or full-reasoning. "
       "Exemptions are self-reported. A done result requires verified delegation or an explicit exemption.\n\n"))

(defn optional-delegation-prompt []
  (str "Optional delegation: this run has no mandatory Codex delegation and needs no exemption record. "
       "If one lower-cost Codex child clearly helps, `python3 " delegation-helper " run` with the subtask on stdin (`run coding` for a coding subtask) is still available (one attempt per run, it stops itself after 30 minutes); verify its result. "
       "Never substitute another API key or account.\n\n"))

;; BOXP-918 (spec 「担当の判断による別モデルへの引き継ぎ」): the worker may hand the
;; ticket to another model by itself, through one marker the runner checks.
(defn handoff-limit []
  (let [v (System/getenv "CODEX_TASK_BOARD_HANDOFF_LIMIT")]
    (or (when-not (str/blank? v) (parse-long (str/trim v))) 2)))

(defn handoff-contract []
  (str "- Handing the remaining work to another model (handoff): never change this ticket's assignee yourself (the helper refuses it and a hand edit stops the ticket as Blocked). "
       "When you judge another model should continue, add exactly these two lines and return continue: `TASK_BOARD_HANDOFF: <assignee>` and `TASK_BOARD_HANDOFF_REASON: <category>: <short Japanese reason>`, where the category is `利用枠` (usage limit), `得意分野` (the target model fits the remaining work) or `本人の依頼` (the Owner asked). Only the category is copied to Notes and the next run's prompt; write what the next model needs into Notes. "
       "After the gates pass the runner moves the card to Ready with that assignee. It refuses the handoff (the ticket goes Blocked to the Owner) when the result is not a gated continue, the target cannot be started or is a localllm worker, "
       "the ticket's Conditions forbid it (`引き継ぎ不可`) or name other targets (`引き継ぎ先: <assignee>`), " (handoff-limit) " handoffs since the Owner's last assignment were already made, "
       "a stagnation review is not yet received, or the target's usage limit is known to be rejected. "
       "Good reasons: your usage limit runs out before the work can finish, the remaining work clearly fits another model, or the Owner asked for that model. "
       "Never hand off to reset the continuation or gate budgets, to avoid review findings or a stagnation review, or to push an Owner decision onto another model: use blocked or a stagnation review. "
       "For one part of a run, delegate to a child agent instead (you stay the assignee). Budgets, approvals, review findings and Conditions stay with the ticket.\n"))

(declare read-handoff-chain effective-handoff-chain handoff-chain-restarted? handoff-basis basis-ids handoff-reason-text)
(defn handoff-received-prompt
  "Tell the model that received a handoff where it came from (BOXP-918)."
  [ticket-id agent ticket-text]
  (try
    (let [record (read-handoff-chain ticket-id)
          last-entry (peek (:entries record))
          ids (basis-ids (handoff-basis ticket-text))
          n (effective-handoff-chain record agent ids)]
      ;; An approved direct change (table row 3) does not count, so its chain
      ;; may be 0: the entry still reaches its target as long as the Owner did
      ;; not assign again since (codex review of arch#16000, spec (v)).
      (when (and last-entry (< n Long/MAX_VALUE) (= agent (:to last-entry))
                 (or (pos? n) (and (:direct? last-entry) (not (handoff-chain-restarted? record agent ids)))))
        (str "This run continues a handoff from " (:from last-entry)
             " (reason: " (if (:direct? last-entry) "票の担当の直接変更" (handoff-reason-text (:reason last-entry)))
             ", chain " n "/" (handoff-limit) "; the previous run's final message is "
             (fs/path (run-dir ticket-id (:run last-entry)) "last-message.md") "). Budgets, approvals, review findings and Conditions carry over; acknowledge the latest TODO revision again.\n")))
    (catch Exception e
      (log! (str "handoff prompt read failed: " (.getMessage e)))
      nil)))

;; BOXP-1448 (vault Projects/task-board-follow-up/spec.md): remaining work goes to
;; an assignee when the ticket is created, not to the Owner's Backlog.
(defn follow-up-contract []
  (str "- Remaining work (残課題) you find and will not finish in this ticket: the Owner wants it assigned automatically, so do not leave it in Backlog or end with 'whether to start is the Owner's decision'. First finish here what belongs to this ticket's goal; splitting is not a way to close it early. For separate work that an agent can start, run: "
       "bb ~/.claude/skills/obsidian-task-board/bin/task-board.bb create --follow-up --vault \"$CODEX_TASK_BOARD_VAULT\" --title TITLE --summary-file FILE --repo OWNER/REPO --json. "
       "It creates the ticket in Ready with your assignee (or --assignee AGENT when another worker fits better), records parent and child, returns the existing ticket for the same title (or --follow-up-key), and copies this ticket's constraints but no approval. Check `verified: true` in its output (for `existing: true`, check the lane and assignee it prints). "
       "Add --wait-for BOXP-N[,BOXP-M] when it depends on, or must not run beside, another ticket. "
       "Work that needs an approval only for a later step (a device operation, a write, publishing) is still Ready: say in the summary what can be done first and what needs approval. "
       "Use --hold \"REASON\" (Backlog, boxp) only when not even the first step can start without the Owner, or the Owner asked to hold it. "
       "Do not move or assign tickets that were already in the Owner's Backlog. "
       "In your final message list each follow-up with its ticket, lane and assignee, and give the reason for any remaining problem you did not ticket.\n"))

(defn lane-contract []
  ;; BOXP-395: there is no Review lane. PR code review and the runner's gates remain.
  (str "Task Board contract: a run ending is not the task ending, and the board has no Review lane (PR code review and the runner's independent gates remain).\n"
       "- continue: approved work remains and you can keep going. The runner evaluates the PR gates (draft, mergeability, CI, codex review) for every PR URL in your final message; on a pass the card returns to Ready with the same assignee and you continue in the next run without waiting for a person.\n"
       "- Code review, fixes, merge, and deployment/verification inside the approved scope are part of this work. Merge only after the gates passed for the PR's current head and you confirmed approved scope, latest head, required CI, branch protection, and no unresolved P0/P1; GitHub mergeable=true alone is not enough.\n"
       "- done: the original request's goal is demonstrated with evidence. A merge alone does not prove deployment or acceptance. If the work became unnecessary or moved to a successor, say so with the reason and successor; do not present it as achieved.\n"
       (if (and (waiting-lane-enabled?) (blocked-owner-only?))
         "- blocked: only for a new Owner decision, owner-only acceptance, missing permission, an unrecoverable failure or a finite retry limit (waiting on an external system or person is waiting, or a timeless external-hold that the runner turns into waiting). "
         "- blocked: only for a new Owner decision, owner-only acceptance, missing permission, an external dependency, an unrecoverable failure or a finite retry limit. ")
       "Before returning it, append to Notes: reason, required input or clearing condition, who resolves it, and the next action after it clears. 'PR created', 'reported', or fixable review findings are not blockers.\n"
       "- Outside the approved scope, or anything needing new permission, billing or an unapproved production change: do not perform it; return blocked.\n"
       "- Do not return continue just to wait for time to pass or an outside event: the next run starts right away and automatic continuations without progress are limited. "
       (if (waiting-lane-enabled?)
         (if (blocked-owner-only?)
           "Return waiting with its condition (a time or tickets reaching Done); return blocked and give the clearing condition only when only the Owner can act.\n"
           "Return waiting with its condition (a time or tickets reaching Done); return blocked and give the clearing condition only when the Owner or an outside person must act.\n")
         "Return blocked and give the clearing condition.\n")
       ;; BOXP-1547: a run that waits for its own rollout keeps the gate closed.
       "- Updates of codex-workspace itself (image from boxp/arch docker/codex-workspace, or boxp/lolice argoproj/codex-workspace) go in at a break between runs, at most 4 hours after they are ready. "
       "Your own run counts as running, so do not wait for such a rollout inside the run: "
       (if (waiting-lane-enabled?)
         "return waiting with TASK_BOARD_WAIT_UNTIL about 1 hour ahead and check it in the next run. "
         "finish the run and check it in the next one. ")
       "See what waits with: bb /opt/codex-workspace/task-board/task_board_runner.bb rollout-gate-status. "
       "Only for an outage or when the Owner asks for speed, `rollout-gate-open --by NAME --reason TEXT` lets it in at once; that cuts every running run.\n"
       ;; BOXP-918: the only way for the worker to hand the ticket to another model.
       (handoff-contract)
       (follow-up-contract)))

(defn continuation-gate-prompt
  "Tell a continuation run which PR heads the runner's gates passed, so a merge
  decision is made against the reviewed head rather than the agent's memory."
  [previous]
  (let [gate (:review-gate (last previous))]
    (when (and (:ok? gate) (seq (:checked-pr-heads gate)))
      (str "Runner PR gates passed in the previous run for these PR heads: "
           (str/join ", " (map (fn [[url head]] (str url " @ " head)) (:checked-pr-heads gate)))
           ". If a PR's head has since changed, these results do not apply to it: return continue so the gates run again.\n"))))

;; BOXP-405 stage 2: AI Ops decision support. The runner reads the AiOps*
;; Prometheus alerts once per run through the existing Grafana datasource proxy
;; (read-only, opt-in through CODEX_TASK_BOARD_AI_OPS_ALERTS_DATASOURCE_UID) and
;; shows the agent only allowlisted alert names and labels. A failed read is
;; reported as unknown, never as "no alerts", and the raw response stays in
;; memory: summary.edn keeps only the allowlisted names.
(def ai-ops-alert-allowlist
  #{"AiOpsOutcomeBurnFast" "AiOpsOutcomeBurnSlow" "AiOpsOutcomeMeasurementStale" "AiOpsHarnessEvalRegression"
    "AiProviderQuotaExhausted" "AiProviderQuotaObservationStale"})

(defn ai-ops-alerts-config []
  (let [uid (System/getenv "CODEX_TASK_BOARD_AI_OPS_ALERTS_DATASOURCE_UID")]
    (when-not (str/blank? uid)
      {:uid uid
       :url (System/getenv "GRAFANA_URL")
       :token (System/getenv "GRAFANA_SERVICE_ACCOUNT_TOKEN")
       :timeout-seconds (env-long "CODEX_TASK_BOARD_AI_OPS_ALERTS_TIMEOUT_SECONDS" "5")})))

(defn parse-ai-ops-alerts
  "Allowlisted alerts from a Prometheus /api/v1/alerts body, sorted and without
  annotations or values. Throws on a malformed or unsuccessful response."
  [body]
  (let [data (json/parse-string body true)]
    (when-not (= "success" (:status data))
      (throw (ex-info "alerts query was not successful" {:status (:status data)})))
    ;; A successful status with a missing or non-list data.alerts is a malformed
    ;; response, not "no alerts": fail so the caller reports it as unavailable.
    (when-not (sequential? (get-in data [:data :alerts]))
      (throw (ex-info "alerts query response has no data.alerts list" {:status (:status data)})))
    (->> (get-in data [:data :alerts])
         (keep (fn [{:keys [labels state]}]
                 (let [alertname (:alertname labels)]
                   (when (contains? ai-ops-alert-allowlist alertname)
                     (cond-> {:alertname alertname :state (str (or state "unknown"))}
                       (string? (:severity labels)) (assoc :severity (:severity labels))
                       (string? (:window labels)) (assoc :window (:window labels))
                       (string? (:scope labels)) (assoc :scope (:scope labels))
                       (string? (:model_rev labels)) (assoc :model-rev (:model_rev labels))
                       (string? (:harness_version labels)) (assoc :harness-version (:harness_version labels))
                       (string? (:definition_version labels)) (assoc :definition-version (:definition_version labels)))))))
         distinct
         (sort-by (juxt :alertname :window :state))
         vec)))

(defn fetch-ai-ops-alerts
  "nil when disabled; {:status \"ok\" :alerts [...]} or {:status \"unavailable\" :reason ...}."
  []
  (when-let [{:keys [uid url token timeout-seconds]} (ai-ops-alerts-config)]
    (if (or (str/blank? url) (str/blank? token))
      {:status "unavailable" :reason "grafana-env-missing"}
      (try
        (let [endpoint (str (str/replace url #"/+$" "") "/api/datasources/proxy/uid/" uid "/api/v1/alerts")
              ;; curl expands the token from its own environment, so it is on
              ;; neither the command line nor disk.
              result @(p/process ["curl" "--fail" "--silent" "--show-error" "--max-time" (str timeout-seconds)
                                  "--variable" "%GRAFANA_SERVICE_ACCOUNT_TOKEN"
                                  "--expand-header" "Authorization: Bearer {{GRAFANA_SERVICE_ACCOUNT_TOKEN}}"
                                  endpoint]
                                 {:out :string :err :string})]
          (if (zero? (:exit result))
            {:status "ok" :alerts (parse-ai-ops-alerts (:out result))}
            {:status "unavailable" :reason (str "curl-exit-" (:exit result))}))
        (catch Exception e
          (log! (str "ai ops alerts read failed: " (.getMessage e)))
          {:status "unavailable" :reason "response-unreadable"})))))

(defn ai-ops-alert-line [{:keys [alertname state severity window scope model-rev harness-version definition-version]}]
  (str alertname "{state=" state
       (when severity (str ",severity=" severity))
       (when window (str ",window=" window))
       (when scope (str ",scope=" scope))
       (when model-rev (str ",model_rev=" model-rev))
       (when harness-version (str ",harness_version=" harness-version))
       (when definition-version (str ",definition_version=" definition-version))
       "}"))

(defn ai-ops-summary-fields
  "summary.edn fields for the alert read: allowlisted names only, and the read
  status so a failed read is distinguishable from no alerts."
  [ai-ops]
  (cond
    (nil? ai-ops) {}
    (= "ok" (:status ai-ops)) {:ai-ops-alerts-status "ok"
                               :ai-ops-alerts (vec (distinct (map :alertname (:alerts ai-ops))))}
    :else {:ai-ops-alerts-status "unavailable"}))

;; BOXP-987: Pod logs were sometimes read by reaching for a ServiceAccount
;; directly. Every worker is told which existing, read-only observation route to
;; use first and how to report a gap; observation stays optional and no new
;; SA/RBAC is created for it. Static text: no secret value is ever embedded.
(defn observation-routes-prompt []
  (str "Observation routes (観測経路):\n"
       "- Use these when the task needs logs, metrics or the history of earlier runs; observation is not required for every task.\n"
       "- Pod logs and cluster or service metrics: read them first through Grafana with the existing read-only $GRAFANA_URL and $GRAFANA_SERVICE_ACCOUNT_TOKEN: Loki (labels namespace, pod, container, app) at $GRAFANA_URL/api/datasources/proxy/uid/<loki uid>/loki/api/v1/query_range, Prometheus metrics at .../proxy/uid/<prometheus uid>/api/v1/query; list the uids with $GRAFANA_URL/api/datasources. Pass the token without putting it in argv or on disk, as the runner does: curl --variable %GRAFANA_SERVICE_ACCOUNT_TOKEN --expand-header 'Authorization: Bearer {{GRAFANA_SERVICE_ACCOUNT_TOKEN}}'; never print it or write it into files, Notes, PRs or logs.\n"
       "- Agent run history (what an earlier Task Board or agent run did, its tool calls, errors and timing): read Langfuse through the read-only langfuse MCP tools (listObservations, getObservation). A Task Board run's session id is the ticket ID, its trace has the tag ticket:<ID> and metadata run_id; a running run is sent while it works, usually within a minute, and replaced by its final record after it ends (metadata run_state on the root: quiet means no new log lines for an unknown reason, only owner_wait is an explicit wait for the Owner), and some bodies are masked or withheld.\n"
       "- kubectl get, describe or logs within the permissions you already have is a fallback when Grafana lacks the data (for example a Pod that only just started). Do not create or bind ServiceAccounts, tokens, Roles or RoleBindings, or widen any permission, to read logs.\n"
       "- When a route is unavailable or empty (environment variable or MCP tool missing, request refused, outside retention, not yet exported, withheld), record in Notes (or in your final report when you cannot write Notes) which route and window you tried, what was missing and what you used instead. Treat missing data as unknown, never as zero or success; if only a new permission would close the gap, return blocked for the Owner instead of adding it.\n\n"))

(defn ai-ops-decision-prompt [ai-ops]
  (when ai-ops
    (str "AI Ops decision support (AI Ops 判断支援):\n"
         "- Source: Prometheus alerts named AiOps* and AiProviderQuota* read once at run start through the Grafana datasource proxy (read-only). Definition outcome/v2-draft with provisional thresholds; this is not a formal SLO.\n"
         "- Status: "
         (cond
           (not= "ok" (:status ai-ops))
           (str "unavailable (measurement could not be read: " (or (:reason ai-ops) "unknown") "). Treat this as unknown, not as 'no alerts'.")

           (empty? (:alerts ai-ops))
           "no AiOps alerts are firing or pending."

           :else
           (str "alerts " (str/join "; " (map ai-ops-alert-line (:alerts ai-ops))) "."))
         "\n"
         "- Meaning: AiProviderQuotaExhausted = a provider usage limit is rejected until its reset (scope=shared binds every Claude model, scope=model binds one); AiProviderQuotaObservationStale = the limit state is not known; neither is an outcome SLO burn. AiOpsOutcomeBurnFast = the 7-day window consumes the outcome error budget at >= 2x; AiOpsOutcomeBurnSlow = the 28-day window at >= 1x; AiOpsOutcomeMeasurementStale = the outcome export failed or is older than 2h, so outcome numbers are not trustworthy right now; AiOpsHarnessEvalRegression = the fixed-task comparison suggests the current harness underperforms the minimal setup on the same model.\n"
         "- Allowed when an alert is firing: record the evidence in this ticket's Notes (alert name, window, counts and definition version from the ai-ops-quality dashboard), isolate the likely cause (model update / harness update / external outage / task difficulty), re-evaluate under the same conditions, and propose small fixes inside the already approved scope.\n"
         "- Not allowed because of these alerts: releasing gates, approvals or locks; resetting retry or continuation budgets; automatic production changes; re-sending notifications; restarting Pods or Hermes; declaring an SLO met or missed. Alerts are context for your judgment, not a blocker: keep working this ticket's approved scope.\n\n")))

;; BOXP-405 AIOPS-QUOTA: provider usage limits as a decision input, separate from
;; the outcome SLO. The state comes from the local snapshot of the CLI's own
;; rate_limit_event values. Every failure here fails open and reads as unknown:
;; a broken quota read must not stop runs or look like available quota.
(defn claude-quota-snapshot []
  (if (and @subscription-module-loaded? @provider-quota-module-loaded?)
    ((resolve 'ai-subscription-usage/snapshot) (fs/path (root) "ai-ops/subscription/claude.json"))
    {:state "unavailable"}))

(defn provider-quota-prompt
  "The usage limit section for a Claude route; nil for other runtimes."
  ([agent]
   (when (claude-assignee? agent)
     (try
       (provider-quota-prompt agent (claude-quota-snapshot) (quot (System/currentTimeMillis) 1000))
       (catch Exception e
         (log! (str "provider quota read failed: " (.getMessage e)))
         (provider-quota-prompt agent {:state "unavailable"} 0)))))
  ([agent {:keys [state data]} now-s]
   (when (claude-assignee? agent)
     (if (= "ok" state)
       ((resolve 'ai-provider-quota/prompt-section) data agent now-s
        ((resolve 'ai-subscription-usage/claude-account-scope)))
       (str "Provider usage limits (利用枠): unknown, no readable observation (" state "). Do not read this as available.\n")))))
