
;; Records whose Notes write and pending-file write both failed. Kept for the
;; life of the process and retried by every flush. They are part of the
;; queue (and of the unresolved-state) like the pending file: a later
;; resolution is queued behind them, so it is written after them, or lost
;; together with them on a restart (never the finding alone, left unresolved).
(defonce review-findings-memory-pending (atom {}))

(defn review-findings-state-step [m e]
  (case (:kind e)
    (:blocking :unavailable) (assoc m (:pr-url e) (cond-> {:id (:id e) :kind (:kind e)}
                                                    (get-in m [(:pr-url e) :after]) (assoc :after (get-in m [(:pr-url e) :after]))))
    ;; The PR entry stays as :resolved and remembers the resolution id, so a
    ;; later recurrence of the same finding gets a new id (written after it).
    :resolved (if (or (nil? (:prior-id e)) (= (:prior-id e) (get-in m [(:pr-url e) :id])))
                (assoc m (:pr-url e) {:id (:id e) :kind :resolved :after (:id e)})
                m)
    m))

(defonce review-findings-seq (atom 0))

(defn- next-review-findings-seq []
  (swap! review-findings-seq #(max (inc %) (System/currentTimeMillis))))

(defn- review-findings-queue-order [[id e]] [(or (:seq e) 0) (str (:queued-at e)) id])

;; The unresolved-state is never stored on its own: it is rebuilt every time
;; from the durable records themselves, i.e. the marked Notes lines (in Notes
;; order) followed by the pending file (in queue order). A restart therefore
;; loses no state change, and nothing can be "written but not in the state".
;; Memory-only records are stacked after the pending file in queue order: a
;; resolution made from them is queued behind them (FIFO), and whenever the
;; pending file is written the memory records move into it in the same write.
(def review-findings-line-re
  #"^- [^:]+: review-findings:([0-9a-f]{12}) (レビュー未解決所見|レビュー所見を取得できず（実指摘なしではない）|レビュー所見解消|レビュー非ブロッキング所見) PR (\S+) ")

(def review-findings-label-kind
  {"レビュー未解決所見" :blocking
   "レビュー所見を取得できず（実指摘なしではない）" :unavailable
   "レビュー所見解消" :resolved
   "レビュー非ブロッキング所見" :low-only})

(defn review-findings-note-steps
  "Pure: the state steps of the marked record lines among lines, in order."
  [lines]
  (keep (fn [line]
          (when-let [[_ id label u] (re-find review-findings-line-re line)]
            (let [kind (review-findings-label-kind label)]
              (cond-> {:id id :kind kind :pr-url u}
                (= :resolved kind) (assoc :prior-id (second (re-find #"前回の所見 ([0-9a-f]{12}) は" line)))))))
        lines))

(defn- review-findings-ticket-state
  "The unresolved-state of ticket-id, rebuilt from its Notes and pending file."
  [ticket-id]
  (let [path (ticket-path ticket-id)
        written (try (vec (review-findings-note-steps (if (fs/exists? path) (read-lines path) [])))
                     (catch Exception e
                       (log! (str "review findings: could not read Notes of " ticket-id ": "
                                  (sanitize-blocker-reason (.getMessage e))))
                       []))
        written-ids (set (map :id written))
        queued (->> (merge (get @review-findings-memory-pending ticket-id {})
                           (get (read-edn-safely (review-findings-pending-path) {}) ticket-id {}))
                    (sort-by review-findings-queue-order)
                    (remove (fn [[id _]] (contains? written-ids id)))
                    (map (fn [[id e]] (assoc (select-keys e [:kind :pr-url :prior-id]) :id id))))]
    (reduce review-findings-state-step {} (concat written queued))))

(defn- review-findings-queued?
  "True while any record of ticket-id is still waiting to be written."
  [ticket-id]
  (boolean (or (seq (get (read-edn-safely (review-findings-pending-path) {}) ticket-id))
               (seq (get @review-findings-memory-pending ticket-id)))))

(defn- enqueue-review-finding!
  "Put e at the tail of ticket-id's queue: the pending file, or memory when
  that write fails too. A successful file write also moves the ticket's
  memory records into the file, so e is never durable while an older record
  of the same ticket is not. Returns :file or :memory."
  [ticket-id run-id e]
  (let [entry (assoc (select-keys e [:kind :pr-url :note :prior-id])
                     :run-id run-id :queued-at (now-str) :seq (next-review-findings-seq))
        keep-pos #(if % (merge entry (select-keys % [:seq :queued-at])) entry)]
    ;; An id already queued keeps its original position (re-queuing never
    ;; moves it behind a record queued after it).
    (try (let [pending (read-edn-safely (review-findings-pending-path) {})
               mem (get @review-findings-memory-pending ticket-id {})]
           (write-edn-atomically! (review-findings-pending-path)
                                  (update-in (update pending ticket-id #(merge mem %)) [ticket-id (:id e)] keep-pos))
           (swap! review-findings-memory-pending dissoc ticket-id))
         :file
         (catch Exception pe
           (log! (str "review findings: could not keep pending record for " ticket-id " " (:id e)
                      "; kept in memory: " (sanitize-blocker-reason (.getMessage pe))))
           (swap! review-findings-memory-pending update-in [ticket-id (:id e)] keep-pos)
           :memory))))

(defn- flush-pending-review-findings*
  "Write ticket-id's queue in order, stopping at the first failure: a record
  is never written before an older one of the same ticket (so a resolution
  never precedes the finding it resolves)."
  [ticket-id]
  (let [pending (read-edn-safely (review-findings-pending-path) {})
        file-entries (get pending ticket-id {})
        mem-entries (get @review-findings-memory-pending ticket-id {})
        entries (merge mem-entries file-entries)]
    (when (seq entries)
      (let [results (loop [[[id e] & more] (sort-by review-findings-queue-order entries) acc []]
                      (if (nil? id)
                        acc
                        (let [r (try {:id id :kind (:kind e) :status (append-note-once! ticket-id (str "review-findings:" id) (:note e))}
                                     (catch Exception ex
                                       (log! (str "review findings: pending write still failing for " ticket-id " " id ": "
                                                  (sanitize-blocker-reason (.getMessage ex))))
                                       {:id id :kind (:kind e) :status :failed}))]
                          (if (= :failed (:status r))
                            (into (conj acc r) (map (fn [[id2 e2]] {:id id2 :kind (:kind e2) :status :queued})) more)
                            (recur more (conj acc r))))))
            done (set (map :id (filter #(#{:recorded :duplicate} (:status %)) results)))
            remaining-file (apply dissoc file-entries done)
            remaining-mem (apply dissoc mem-entries done)]
        (swap! review-findings-memory-pending
               (fn [m] (if (seq remaining-mem) (assoc m ticket-id remaining-mem) (dissoc m ticket-id))))
        ;; Try to make the still-unwritten memory records durable again.
        (let [to-file (merge remaining-file remaining-mem)]
          (when (or (seq done) (not= (set (keys to-file)) (set (keys remaining-file))))
            (try (write-edn-atomically! (review-findings-pending-path)
                                        (if (seq to-file) (assoc pending ticket-id to-file) (dissoc pending ticket-id)))
                 (swap! review-findings-memory-pending dissoc ticket-id)
                 (catch Exception e (log! (str "review findings: pending file write failed: " (sanitize-blocker-reason (.getMessage e))))))))
        results))))

(defn flush-pending-review-findings!
  "Write the pending records of ticket-id. Returns one {:id :kind :status} per record tried."
  [ticket-id]
  (with-review-findings-lock #(or (flush-pending-review-findings* ticket-id) [])))

(defn flush-all-pending-review-findings! []
  (doseq [ticket-id (distinct (concat (keys (read-edn-safely (review-findings-pending-path) {}))
                                      (keys @review-findings-memory-pending)))
          :when (not (ticket-problem ticket-id))]
    (try (flush-pending-review-findings! ticket-id)
         (catch Exception e (log! (str "review findings: flush failed for " ticket-id ": " (sanitize-blocker-reason (.getMessage e))))))))

(defn record-review-findings!
  "BOXP-775: write the gate's review records to the ticket Notes once each.
  A failed write stays pending (file, or memory when the file write fails too)
  and is retried later, in order (FIFO per ticket); nothing is dropped silently.
  The unresolved-state is rebuilt from the Notes and the pending file, so it
  covers exactly the records written or durably pending. Returns the per-record statuses."
  [ticket-id run-id g]
  (with-review-findings-lock
   (fn []
     (flush-pending-review-findings* ticket-id)
     (let [entries (review-findings-entries ticket-id run-id g (review-findings-ticket-state ticket-id))]
       (when (seq entries)
         ;; FIFO per ticket: while an older record waits, or once one of this
         ;; batch fails, the rest are queued behind it without a write.
         (let [results (loop [[e & more] entries blocked? (review-findings-queued? ticket-id) acc []]
                         (if (nil? e)
                           acc
                           (let [base (select-keys e [:id :kind :pr-url])]
                             (if blocked?
                               (recur more true (conj acc (assoc base :status :queued :pending? (enqueue-review-finding! ticket-id run-id e))))
                               (let [r (try (assoc base :status (append-note-once! ticket-id (str "review-findings:" (:id e)) (:note e)))
                                            (catch Exception ex
                                              (let [reason (sanitize-blocker-reason (.getMessage ex))]
                                                (log! (str "review findings: Notes write failed for " ticket-id " " (:id e) "; kept pending: " reason))
                                                (assoc base :status :failed :reason reason
                                                       :pending? (enqueue-review-finding! ticket-id run-id e)))))]
                                 (recur more (= :failed (:status r)) (conj acc r)))))))]
           (try (let [path (fs/path (run-dir ticket-id run-id) "review-findings.edn")
                      ;; Reprocessing the same run keeps the first outcome of
                      ;; each record (a later :duplicate does not hide :recorded).
                      old (into {} (map (juxt :id identity)) (:entries (read-edn-safely path {})))
                      merged (reduce (fn [m r] (if (and (= :duplicate (:status r)) (contains? m (:id r))) m (assoc m (:id r) r)))
                                     old results)]
                  (fs/create-dirs (fs/parent path))
                  (write-edn-file! path {:format-version 1 :recorded-at (now-str) :entries (vec (vals merged))}))
                (catch Exception e (log! (str "review findings: run record write failed: " (sanitize-blocker-reason (.getMessage e))))))
           results))))))


(def ^:dynamic *wait-blocker*
  "BOXP-883 (S3): {:category :reason} when a run's wait could not enter
  Waiting (spec 6: wait-condition-invalid, wait-chain-limit, wait-record-failed)."
  nil)

(defn blocker-category [result exit review-gate exception]
  (cond
    exception "runner-internal-error"
    ;; BOXP-826: the end of the run found an assignment it must not act on.
    (:assignment-block review-gate) (str "assignment-" (name (:kind (:assignment-block review-gate))))
    ;; BOXP-903 T1: a process failure that could not wait keeps its wait category.
    *wait-blocker* (:category *wait-blocker*)
    (not (zero? (long (or exit 0)))) "agent-process-error"
    (= "waiting" result) "wait-condition-invalid"
    (:todo-gate-exhausted? review-gate) "todo-gate-exhausted"
    (= "blocked" result) "agent-reported-blocked"
    (:stagnation-stop? review-gate) "stagnation-stop"
    (:continuation-exhausted? review-gate) "continuation-limit"
    (= :pr-url (:gate review-gate)) "pr-gate-pr-url"
    (:budget-exhausted? review-gate) "gate-failure-budget-exhausted"
    (:retry-exhausted? review-gate) "pr-gate-retry-limit"
    (and (= :codex-review (:gate review-gate)) (= :invalid-output (:failure-kind review-gate))) "codex-review-invalid-output"
    (:gate review-gate) (str "pr-gate-" (name (:gate review-gate)))
    :else "reason-unavailable"))

(declare assignment-block-note)
(defn blocker-safe-reason [result exit review-gate exception]
  ;; Do not copy agent, CLI, or exception text into user-visible Notes or run
  ;; summaries.  Those strings are untrusted and can contain credentials.
  (cond
    exception "Runner internal error; inspect the referenced run artifacts."
    (:assignment-block review-gate) (assignment-block-note (:assignment-block review-gate))
    *wait-blocker* (:reason *wait-blocker*)
    (not (zero? (long (or exit 0)))) "Agent process exited unsuccessfully; inspect the referenced run artifacts."
    (= "waiting" result) "The wait conditions could not be read."
    (= "blocked" result) "Agent reported blocked; inspect the referenced run artifacts."
    (:continuation-exhausted? review-gate) (:message review-gate)
    (:gate-budget-report review-gate) (:gate-budget-report review-gate)
    (and (= :codex-review (:gate review-gate)) (= :invalid-output (:failure-kind review-gate)))
    (str "Review gate failed (codex-review); " (get-in review-gate [:diagnostic :detail]) " Diagnostic: " (get-in review-gate [:diagnostic :path]))
    (:gate review-gate) "PR gate failed; inspect the referenced run artifacts."
    :else "reason unavailable"))

(defn run-blocker-reason
  "The safe reason, naming the provider limit when one stopped the process. The
  category stays agent-process-error so the observed category enums do not change."
  [ticket-id run-id result exit review-gate exception]
  (or (when (and (nil? exception) (nil? *wait-blocker*) (not (zero? (long (or exit 0)))))
        (when-let [limit (run-provider-rate-limit (fs/path (run-dir ticket-id run-id) "events.jsonl"))]
          ((resolve 'ai-provider-quota/run-rate-limit-reason) limit)))
      (blocker-safe-reason result exit review-gate exception)))

(defn blocker-note [ticket-id run-id action category reason]
  (let [dir (str (run-dir ticket-id run-id))]
    (str "Blocked transition recorded: ticket=" ticket-id
         "; run=" run-id
         "; transition-id=" ticket-id "/" run-id
         "; action=" (name action)
         "; at=" (now-str)
         "; category=" category
         "; reason=" (sanitize-blocker-reason reason)
         (blocker-contract category)
         "; inspect run artifacts: " dir "/summary.edn, " dir "/last-message.md, "
         dir "/events.jsonl, " dir "/stderr.log.")))

(defn blocked-transition-recorded? [ticket-id run-id]
  ;; The note is the durable audit boundary.  If a later state transition
  ;; throws and the outer error handler retries, do not append a second audit
  ;; note for the same run.
  (let [marker (str "transition-id=" ticket-id "/" run-id)]
    (and (fs/exists? (ticket-path ticket-id))
         (some #(str/includes? % marker) (read-lines (ticket-path ticket-id))))))

(defn record-blocked-transition! [ticket-id run-id action result exit review-gate exception]
  (let [category (blocker-category result exit review-gate exception)
        reason (run-blocker-reason ticket-id run-id result exit review-gate exception)]
    (try
      (when-not (blocked-transition-recorded? ticket-id run-id)
        (append-note! ticket-id (blocker-note ticket-id run-id action category reason)))
      true
      (catch Exception e
        ;; A Blocked card without this audit record is worse than leaving the
        ;; current lane intact. Persist the failure where operators can inspect it.
        (try
          (mark-run! ticket-id run-id :blocker-note-failed
                     {:action action
                      :blocker-category category
                      :blocker-reason (sanitize-blocker-reason reason)
                      :notes-error "blocker Notes write failed"
                      :finished-at (now-str)})
          (catch Exception mark-error
            (log! (str "could not record blocker note failure for " ticket-id "/" run-id
                       ": " (.getMessage mark-error)))))
        (log! (str "blocked transition withheld for " ticket-id "/" run-id
                   " because Notes recording failed"))
        false))))

;; BOXP-537: one bounded reservation per ticket, shared by runners and CLI.
(def recheck-mutex (Object.))
(defn recheck-path [] (fs/path (root) "recheck-reservations.edn"))
(defn with-recheck-lock [f]
  (locking recheck-mutex
    (let [path (fs/path (root) "locks" "recheck-reservations.lock")]
      (fs/create-dirs (fs/parent path))
      (with-open [file (java.io.RandomAccessFile. (str path) "rw")
                  channel (.getChannel file)]
        (let [_lock (lock-channel! channel)] (with-inner-lock-hold :recheck f))))))
(defn read-rechecks [] (read-edn-file (recheck-path) {}))
(defn write-rechecks! [db]
  (test-halt-point! "rechecks")
  (let [path (recheck-path) tmp (fs/path (fs/parent path) (str ".rechecks-" (random-uuid) ".tmp"))]
    (write-edn-file! tmp db)
    (fs/move tmp path {:replace-existing true :atomic-move true})))
(defn recheck-max-chain [] (max 1 (env-long "CODEX_TASK_BOARD_RECHECK_MAX_CHAIN" "5")))
(defn recheck-plan [previous run-id reason marker now]
  (let [chain (if (and (= :consumed (:state previous)) (= run-id (:consumed-run-id previous)))
                (inc (:chain previous)) 1)
        due (try (some-> marker java.time.Instant/parse) (catch Exception _ nil))
        min-seconds (max 0 (env-long "CODEX_TASK_BOARD_RECHECK_MIN_SECONDS" "300"))
        valid? (and due (not (.isBefore due (.plusSeconds now min-seconds)))
                    (not (.isAfter due (.plusSeconds now (* 14 86400))))) ]
    (cond
      (#{"owner-decision" "new-scope"} reason) {:note "再確認予約なし: 本人判断/範囲外待ち"}
      (> chain (recheck-max-chain)) {:note "連続自動再確認上限到達: Owner 確認が必要"}
      valid? {:kind :agent :due (str due) :chain chain}
      (= "external-hold" reason) {:kind :fallback :due (str (.plusSeconds now (* 3600 (max 1 (env-long "CODEX_TASK_BOARD_RECHECK_FALLBACK_HOURS" "24"))))) :chain chain}
      :else {:note "再確認予約なし: 有効な再確認期限がありません"})))
(defn recheck-note [r]
  (str "再確認予約: id=" (:id r) "; 期限=" (:due r) " ("
       (.format (java.time.format.DateTimeFormatter/ofPattern "yyyy-MM-dd HH:mm:ss z")
                (.atZone (java.time.Instant/parse (:due r)) (java.time.ZoneId/of "Asia/Tokyo")))
       "); 再開担当=" (:resume-assignee r) "; 種別=" (name (:kind r))
       "; 連続=" (:chain r) "/" (recheck-max-chain)
       "; 取消は recheck-cancel または票の担当/レーン変更"))
(defn save-recheck! [db ticket r]
  (when-not (= r (get db ticket)) (write-rechecks! (assoc db ticket r)))
  (update-frontmatter! ticket {:recheck_id (:id r) :recheck_at (:due r)
                               :recheck_assignee (:resume-assignee r) :recheck_state "pending"})
  (append-note-once! ticket (str "再確認予約: id=" (:id r) ";") (recheck-note r))
  r)
(defn create-agent-recheck!
  "The reservation of a Blocked an agent returned. BOXP-1553 (spec R3): repeated for the
  same run after a stop, it finishes the one already saved. `now`: when the result was returned."
  [ticket run-id assignee rev message & [now]]
  (with-recheck-lock
    (fn []
      (let [db (read-rechecks) saved (get db ticket)
            plan (recheck-plan saved run-id (wait-reason-marker message)
                               (recheck-at-marker message) (or now (java.time.Instant/now)))]
        (if-let [note (:note plan)]
          (do (when (= :pending (:state (get db ticket)))
                (write-rechecks! (assoc db ticket (assoc (get db ticket) :state :superseded :reason "new blocked transition")))
                (update-frontmatter! ticket {:recheck_state "superseded"}))
              (append-note-once! ticket (str note " (run " run-id ")") (str note " (run " run-id ")")))
          (if (and (= run-id (:run-id saved)) (= rev (:board-rev saved)))
            (when (= :pending (:state saved)) (save-recheck! db ticket saved))
            (save-recheck! db ticket (merge plan {:id (str "rc-" (random-uuid)) :ticket ticket
                                                 :resume-assignee assignee :board-rev rev :run-id run-id
                                                 :created-at (now-str) :state :pending}))))))))
(defn reserve-agent-recheck! [ticket run-id assignee rev message & [now]]
  (try (create-agent-recheck! ticket run-id assignee rev message now)
       (catch Exception e
         (log! (str "recheck reservation failed: " (.getMessage e)))
         (try (append-note! ticket "再確認予約の保存に失敗しました。Owner 確認が必要") (catch Exception _ nil)))))
(defn consume-recheck! [ticket rev run-id]
  (with-recheck-lock
    (fn []
      (let [db (read-rechecks) r (get db ticket)]
        (when (and (contains? #{:fired :firing} (:state r)) (= rev (:fired-rev r)))
          (write-rechecks! (assoc db ticket (assoc r :state :consumed :consumed-run-id run-id)))
          (update-frontmatter! ticket (if (= :waiting (:lane r)) {:wait_state "consumed"} {:recheck_state "consumed"}))
          true)))))
(defn prepare-blocked-retry! [ticket rev run-id]
  (when-not (consume-recheck! ticket rev run-id)
    (clear-continuation-budget! ticket)))
(defn recheck-side-state
  "Classify one durable side (frontmatter or card) of a reservation as still
  at the reserved revision (:original), already handed back (:fired), or
  changed by someone else (nil)."
  [r status assignee rev]
  (cond
    (not= "blocked" status) nil
    (and (= "boxp" assignee) (= (:board-rev r) rev)) :original
    (and (:fired-rev r) (= (:resume-assignee r) assignee) (= (:fired-rev r) rev)) :fired))
(defn recheck-due? [r]
  (and (contains? #{:pending :firing} (:state r))
       (try (not (.isAfter (java.time.Instant/parse (:due r)) (java.time.Instant/now)))
            (catch Exception _ false))))

(defn sweep-rechecks! []
  ;; BOXP-737 (spec R13): the recheck lock is an inner lock. Read the due
  ;; candidates, release it, then take ticket guard -> recheck lock per ticket
  ;; (the lifecycle commit's order) and act only if the reservation is still
  ;; the one that was read.
  (doseq [[ticket r0] (with-recheck-lock read-rechecks)
          ;; BOXP-883: Waiting-lane records have their own sweep (`sweep-waits!`).
          :when (and (not= :waiting (:lane r0)) (recheck-due? r0) (not (ticket-problem ticket))
                     (or (nil? @only-ticket) (= @only-ticket ticket)))]
    (try
      (with-ticket-lock-guard ticket
        (fn []
          (with-recheck-lock
            (fn []
              (let [r (get (read-rechecks) ticket)]
                (when (and (= (:id r) (:id r0)) (recheck-due? r))
        (let [fm (when (fs/exists? (ticket-path ticket)) (ticket-frontmatter ticket))
              cards (filter #(= ticket (:ticket-id %)) (parse-board-cards (vec (read-lines (board-path)))))
              card (when (= 1 (count cards)) (first cards))
              fm-side (when fm (recheck-side-state r (:status fm) (:assignee fm) (:board_rev fm)))
              card-side (when card (recheck-side-state r (:status card) (attr-value (:line card) "assignee") (card-rev card)))
              changed (cond (nil? fm) "票なし" (nil? card) "カードなし/重複"
                            (or (not= "blocked" (:status fm)) (not= "blocked" (:status card))) "レーン"
                            (nil? fm-side) "担当/board_rev"
                            (nil? card-side) "カードの担当/board_rev")]
          (cond
            changed (do (write-rechecks! (assoc (read-rechecks) ticket (assoc r :state :superseded :reason changed)))
                        (when fm (update-frontmatter! ticket {:recheck_state "superseded"})
                              (append-note! ticket (str "再確認予約 " (:id r) " は票の状態変更(" changed ")により取消"))))
            (or (fs/exists? (lock-path ticket)) (contains? @in-flight-futures ticket)) nil
            :else (let [;; Write-ahead: persist the hand-back revision before
                        ;; touching the card/frontmatter so an interruption
                        ;; between those writes is resumed by the next sweep
                        ;; (and accepted by consume-recheck!) instead of being
                        ;; misread as an Owner change and superseded.
                        rev (or (:fired-rev r) (new-rev))
                        r (assoc r :state :firing :fired-rev rev)
                        minutes (max 0 (quot (- (.getEpochSecond (java.time.Instant/now))
                                                (.getEpochSecond (java.time.Instant/parse (:due r)))) 60))]
                    (write-rechecks! (assoc (read-rechecks) ticket r))
                    (when (= :original card-side)
                      (move-card! ticket "blocked" (:resume-assignee r) rev))
                    (update-frontmatter! ticket {:assignee (:resume-assignee r) :board_rev rev :recheck_state "fired"})
                    (append-note! ticket (str "再確認予約 " (:id r) " 期限到来 (期限=" (:due r) ", 超過=" minutes
                                              "分): Blocked のまま元担当 " (:resume-assignee r)
                                              " へ正規再投入 (blocked-retry、継続予算は維持)"))
                    (write-rechecks! (assoc (read-rechecks) ticket (assoc r :state :fired :fired-at (now-str)))))))))))))
          ;; One broken ticket must not stop the tick for every other card.
          (catch Exception e
            (log! (str "recheck sweep failed for " ticket ": " (.getMessage e)))))))

;; ---------------------------------------------------------------------------
;; BOXP-883: the Waiting lane (vault Projects/task-board-waiting-lane/spec.md).
;; A Waiting card waits for conditions the runner can check by itself (a time,
;; other tickets reaching Done). Its wait record lives in the recheck
;; reservation file (`:lane :waiting`), so there is one store and one lock.
;; The sweep hands a card whose conditions all hold back to Ready once
;; (write-ahead, like the recheck sweep); a dependency that misses its deadline,
;; a Waiting card without a record and a missing dependency go to Blocked with
;; one Owner notification. Lean model: tests/codex-workspace/wait-model/.

(defn waiting-lane-enabled?
  "Whether runs may enter Waiting by their result (spec S3). The sweep and the
  Owner entry `wait-reserve` work regardless, so turning this off never
  strands a card that is already waiting."
  []
  (contains? #{"1" "true" "on"} (str/lower-case (str/trim (env "CODEX_TASK_BOARD_WAITING_LANE" "off")))))

(defn blocked-owner-only?
  "BOXP-903 (spec 14): Blocked only for what the Owner alone can clear. With
  this on, a time-less external-hold run (C5') and an unreadable waiting
  result (T2) enter Waiting with a fixed recheck time instead of Blocked."
  []
  (contains? #{"1" "true" "on"} (str/lower-case (str/trim (env "CODEX_TASK_BOARD_BLOCKED_OWNER_ONLY" "off")))))

(defn wait-record? [r] (= :waiting (:lane r)))
(defn wait-valid? [r] (and (wait-record? r) (contains? #{:pending :firing} (:state r))))
(def wait-max-dependencies 5)
(defn wait-max-seconds [] (* 14 86400))
(defn wait-orphan-settle-seconds [] (max 0 (env-long "CODEX_TASK_BOARD_WAIT_ORPHAN_SETTLE_SECONDS" "600")))

(defn parse-wait-instant [s]
  (try (.toInstant (java.time.OffsetDateTime/parse (str/trim (str s)))) (catch Exception _ nil)))

(defn wait-dependency-ids [r]
  (vec (keep #(when (= :ticket (:kind %)) (:id %)) (:conditions r))))
(defn wait-until [r]
  (some #(when (= :time (:kind %)) (:at %)) (:conditions r)))

(defn wait-cycle?
  "Whether waiting for `deps` from `ticket` closes a cycle through the valid
  wait records in `db`."
  [db ticket deps]
  (loop [todo (vec deps) seen #{}]
    (if-let [t (first todo)]
      (cond
        (= t ticket) true
        (contains? seen t) (recur (subvec todo 1) seen)
        :else (recur (into (subvec todo 1)
                           (let [r (get db t)] (when (wait-valid? r) (wait-dependency-ids r))))
                     (conj seen t)))
      false)))

(defn wait-plan
  "Validate the conditions of a new wait record (spec 3). Returns
  {:conditions [...] :deadline str-or-nil} or {:error reason}."
  [db ticket {:keys [until for deadline]} now]
  (let [min-seconds (max 0 (env-long "CODEX_TASK_BOARD_RECHECK_MIN_SECONDS" "300"))
        max-at (.plusSeconds now (wait-max-seconds))
        at (when until (parse-wait-instant until))
        deps (vec (distinct (map str/trim (remove str/blank? (str/split (or for "") #"[,\s]+")))))
        dl (when deadline (parse-wait-instant deadline))
        dl (or dl (when (and (seq deps) (nil? deadline)) max-at))]
    (cond
      (and (nil? until) (empty? deps)) {:error "待機条件がありません（時刻か依存票が必要）"}
      (and until (nil? at)) {:error "時刻条件を読めません"}
      (and at (or (.isBefore at (.plusSeconds now min-seconds)) (.isAfter at max-at)))
      {:error "時刻条件が範囲外です（5分後〜14日後）"}
      (> (count deps) wait-max-dependencies) {:error "依存票が多すぎます（最大5件）"}
      (some #(not (re-matches #"BOXP-\d+" %)) deps) {:error "依存票の id を読めません"}
      (some #{ticket} deps) {:error "自分自身を依存票にはできません"}
      (some #(not (fs/exists? (ticket-path %))) deps) {:error "依存票が存在しません"}
      (wait-cycle? db ticket deps) {:error "依存票が循環しています"}
      (and deadline (empty? deps)) {:error "期限は依存票の条件にだけ付けられます"}
      (and deadline (nil? dl)) {:error "期限を読めません"}
      (and dl (or (.isBefore dl (.plusSeconds now 3600)) (.isAfter dl max-at)
                  (and at (not (.isAfter dl at)))))
      {:error "期限が範囲外です（1時間後〜14日後、時刻条件より後）"}
      :else {:conditions (vec (concat (when at [{:kind :time :at (str at)}])
                                      (map (fn [d] {:kind :ticket :id d}) deps)))
             :deadline (some-> dl str)})))

(defn wait-local-time [inst-str]
  (.format (java.time.format.DateTimeFormatter/ofPattern "yyyy-MM-dd'T'HH:mmxxx")
           (.atZone (java.time.Instant/parse inst-str) (java.time.ZoneId/of "Asia/Tokyo"))))

(defn wait-summary
  "The card's `wait::` value (no spaces): BOXP-870&until=2026-12-03T09:00+09:00."
  [r]
  (str/join "&" (concat (wait-dependency-ids r)
                        (when-let [at (wait-until r)] [(str "until=" (wait-local-time at))]))))

(defn wait-note [r]
  (str "待機記録: id=" (:id r)
       (when-let [at (wait-until r)] (str "; 時刻=" at " (" (wait-local-time at) ")"))
       (when-let [deps (seq (wait-dependency-ids r))] (str "; 依存票=" (str/join "," deps)))
       (when (:deadline r) (str "; 期限=" (:deadline r)))
       "; 再開担当=" (:resume-assignee r) "; 由来=" (name (:source r))
       "; 条件が全部成立したら runner が1度だけ Ready へ戻す（本人通知なし）。取消は wait-cancel または票の担当/レーン変更"))

(defn board-cards-of [ticket]
  (filter #(= ticket (:ticket-id %)) (parse-board-cards (vec (read-lines (board-path))))))

(defn wait-side
  "One durable side (card or frontmatter) of a wait record: still at the
  reserved revision (:original), already handed back to Ready (:fired),
  already moved to Blocked by an interrupted R4/R9 hand-over (:blocked),
  already moved to the destination of an interrupted `wait-cancel` (:cancelled), still
  at the state before an interrupted `wait-reserve` (:reserving), or changed by
  someone else (nil). `side` is :card or :fm."
  [r side status assignee rev]
  (cond
    (and (= "waiting" status) (= (:resume-assignee r) assignee) (= (:board-rev r) rev)) :original
    (and (:reserve r) (= :pending (:state r)) (= (get-in r [:reserve side]) [status assignee rev])) :reserving
    (and (:fired-rev r) (= "ready" status) (= (:resume-assignee r) assignee) (= (:fired-rev r) rev)) :fired
    (and (:blocking r) (= "blocked" status) (= "boxp" assignee) (= (get-in r [:blocking :rev]) rev)) :blocked
    (and (get-in r [:revert :rev]) (= "blocked" status) (= "boxp" assignee) (= (get-in r [:revert :rev]) rev)) :reverted
    (and (get-in r [:cancel :rev]) (= [(get-in r [:cancel :status]) (get-in r [:cancel :assignee]) (get-in r [:cancel :rev])]
                                      [status assignee rev])) :cancelled))

(defn wait-dependency-state
  "Whether dependency ticket `id` is Done (:done), not yet (:waiting), or its
  ticket file is gone (:missing). A missing, duplicated or revision-mismatched
  card counts as not yet: it is usually a sync in progress (spec R9)."
  [id]
  (if-not (fs/exists? (ticket-path id))
    :missing
    ;; BOXP-1434 U5: an unreadable dependency is not known to be Done.
    (when-readable :waiting (fn []
    (let [fm (ticket-frontmatter id)
          cards (board-cards-of id)
          card (when (= 1 (count cards)) (first cards))]
      (cond
        (and card (= "done" (:status card)) (= "done" (:status fm))
             (or (str/blank? (:board_rev fm)) (nil? (card-rev card)) (= (:board_rev fm) (card-rev card))))
        :done
        ;; BOXP-976: a done card moved to `Boards/Task Board Archive/` is Done
        ;; when no card of it is left anywhere on the board (any section,
        ;; inline Archive included: an aborted pass leaves the card there with
        ;; a copy in the month file) and the ticket is done with the same
        ;; revision, read outside the `[[...]]` link (a card missing for any
        ;; other reason still waits).
        (and (empty? cards) (= "done" (str/trim (str (:status fm))))
             (not-any? #(and (card-line? %) (= id (ticket-id-from-card %))) (read-lines (board-path)))
             (when-let [archived (board-archive-fn 'archived-done-lines)]
               (some #(let [rev ((board-archive-fn 'attr) % "rev")]
                        (or (nil? rev) (= (str/trim (str (:board_rev fm))) rev)))
                     (archived (vault) id))))
        :done
        :else :waiting))))))

(defn wait-conditions-met? [r now]
  (and (if-let [at (wait-until r)] (not (.isAfter (java.time.Instant/parse at) now)) true)
       (every? #(= :done (wait-dependency-state %)) (wait-dependency-ids r))))

(defn record-wait-event!
  "One Owner notification for a Waiting -> Blocked move made by the sweep (no
  run). The id is fixed by the record, so a retried move cannot notify twice.
  A failure is logged and rethrown (review P1): the caller has not finished
  the hand-over yet, so the next sweep retries it instead of losing the
  notification."
  [ticket event-id]
  (when (= "true" (env "CODEX_TASK_BOARD_EVENTS_ENABLED" "true"))
    (try
      (when @events-module-loaded?
        ((resolve 'task-board-events/record-event!)
         {:event-id event-id :ticket-id ticket :run-id nil :from-status "waiting" :to-status "blocked"
          :result "blocked" :source "task-board-runner"}))
      (catch Exception e
        (log! (str "event outbox record failed for " ticket "/" event-id ": " (.getMessage e)))
        (throw e)))))

(def wait-blocker-contracts
  {"wait-condition-invalid" ["待機条件の確認と再開方法の指示" "条件を直して wait-reserve、または担当を戻して再開"]
   "wait-chain-limit" ["連続待機の原因確認と続行可否" "続行するなら担当を戻す"]
   "wait-deadline-exceeded" ["依存票が期限内に終わらなかった。待ち続けるか、依存を外して進めるか" "wait-reserve で延長、または担当を戻して再開"]
   "wait-dependency-missing" ["依存票の所在確認" "wait-reserve で条件を直す、または担当を戻して再開"]
   "waiting-without-record" ["Waiting に置いた意図（条件）の確認" "wait-reserve で条件を登録、または Ready へ"]
   "wait-record-failed" ["記録の保存失敗の確認" "担当を戻すと再開"]
   "wait-reverted" ["依存票の条件の待機を切戻しで旧形式に戻せなかった。待ち続けるか、依存を外して進めるか" "wait-reserve で条件を登録し直す、または担当を戻して再開"]})

(defn wait-blocked-marker
  "The leading words of `wait-blocked-note`, followed by a space there: the
  marker `append-note-once!` matches at the start of a Notes bullet."
  [ticket transition]
  (str "Blocked transition recorded: ticket=" ticket "; run=none; transition-id=" ticket "/" transition ";"))

(defn wait-blocked-note [ticket transition category reason resume-assignee]
  (let [[needed next-action] (get wait-blocker-contracts category)]
    (str (wait-blocked-marker ticket transition)
         " action=wait-sweep; at=" (now-str)
         "; category=" category "; reason=" reason
         "; needed-input=" needed "; resolver=boxp; next-action=" next-action
         (when resume-assignee (str "; 元担当=" resume-assignee)))))

(declare wait-fire-checkpoint!)

(defn block-from-waiting!
  "Move a Waiting card to Blocked/boxp with revision `rev` (a new one when nil),
  record why once and notify the Owner once. Called under the ticket guard by
  the sweep. `sides` [card fm] skips a side already moved (:blocked) when an
  interrupted hand-over is resumed; the note and the event are idempotent."
  [ticket transition category reason resume-assignee card-expect fm-expect & [rev sides]]
  (let [rev (or rev (new-rev))
        [card-side fm-side] (or sides [:original :original])]
    (when (not= :blocked card-side)
      (binding [*expect-card* card-expect] (move-card! ticket "blocked" "boxp" rev)))
    (when (not= :blocked fm-side)
      (binding [*expect-card* fm-expect] (update-frontmatter! ticket {:status "blocked" :assignee "boxp" :board_rev rev})))
    (wait-fire-checkpoint! :blocked-lane)
    (append-note-once! ticket (wait-blocked-marker ticket transition)
                       (wait-blocked-note ticket transition category reason resume-assignee))
    (record-wait-event! ticket (str ticket "-" (str/replace transition ":" "-") "-blocked"))
    rev))

(defn arm-wait!
  "Move the side(s) of `r` still at the reserved-from state (:reserving) to
  Waiting at the record's revision, write the Notes line once and drop the
  write-ahead `:reserve` from the record. Called under the ticket guard and
  the recheck lock (by `wait-reserve!` and by the sweep after an interruption)."
  [ticket r card-side fm-side]
  (let [rev (:board-rev r)
        [card-from fm-from] [(get-in r [:reserve :card]) (get-in r [:reserve :fm])]]
    (when (= :reserving card-side)
      (binding [*expect-card* [(first card-from) (last card-from)]]
        (move-card! ticket "waiting" (:resume-assignee r) rev {"wait" (wait-summary r)})))
    (wait-fire-checkpoint! :reserve-card)
    (when (= :reserving fm-side)
      (binding [*expect-card* [(first fm-from) (last fm-from)]]
        (update-frontmatter! ticket {:status "waiting" :assignee (:resume-assignee r) :board_rev rev
                                     :wait_id (:id r) :wait_until (or (wait-until r) "")
                                     :wait_for (str/join "," (wait-dependency-ids r))
                                     :wait_deadline (or (:deadline r) "") :wait_state "pending"})))
    (wait-fire-checkpoint! :reserve-fm)
    (append-note-once! ticket (str "待機記録: id=" (:id r) ";")
                       (str (wait-note r) " (登録: " (str/replace (str (:reason r)) #"^by " "") ")"))
    (let [r (dissoc r :reserve)]
      (write-rechecks! (assoc (read-rechecks) ticket r))
      r)))

(defn finish-cancel!
  "Finish a `wait-cancel` written ahead on the still-valid record (:cancel):
  move the side(s) the record still points at (:original) to the requested
  lane, write the Notes line once, then mark the record :cancelled. Called
  under the ticket guard and the recheck lock (by `wait-cancel!` and by the
  sweep after an interruption), so the requested destination is kept."
  [ticket r]
  (let [{:keys [rev status assignee by]} (:cancel r)
        fm? (fs/exists? (ticket-path ticket))
        cards (board-cards-of ticket)
        card (when (= 1 (count cards)) (first cards))]
    ;; Only a side the record still points at (Waiting, resume assignee, the
    ;; reserved revision: :original) goes to the destination (review P1): a card
    ;; the Owner put in Waiting at another revision is the Owner's change and is
    ;; left as it is (the orphan check R8 looks at it). A side already at the
    ;; destination (:cancelled) is skipped, so a resumed cancel is idempotent.
    ;; A side an interrupted hand-back already put in Ready (:fired) is still
    ;; the record's (review P1, 6th): it goes to the destination too, so a
    ;; cancel over a :firing record never leaves the ticket to start a run.
    (when (and rev card (#{:original :fired} (wait-side r :card (:status card) (attr-value (:line card) "assignee") (card-rev card))))
      (binding [*expect-card* [(:status card) (card-rev card)]] (move-card! ticket status assignee rev)))
    (wait-fire-checkpoint! :cancel-card)
    (when fm?
      (if-let [fm (let [fm (ticket-frontmatter ticket)]
                    (when (and rev (#{:original :fired} (wait-side r :fm (:status fm) (:assignee fm) (:board_rev fm)))) fm))]
        (binding [*expect-card* [(:status fm) (:board_rev fm)]]
          (update-frontmatter! ticket {:status status :assignee assignee :board_rev rev :wait_state "cancelled"}))
        (update-frontmatter! ticket {:wait_state "cancelled"})))
    (wait-fire-checkpoint! :cancel-fm)
    (when fm?
      (let [note (str "待機記録 " (:id r) " を " by " が取消")] (append-note-once! ticket note note)))
    (let [r (assoc r :state :cancelled :reason (str "by " by))]
      (write-rechecks! (assoc (read-rechecks) ticket r))
      r)))

(declare migrate-log!)

(defn finish-revert!
  "Finish a `waiting-migrate --revert` written ahead on the still-valid record
  (:revert {:rev :to}) (BOXP-883 S4, review P1): each side still at the
  record's Waiting (:original) goes to Blocked/boxp at the revert revision, a
  side already there (:reverted) is skipped. :legacy turns the record back into
  the legacy recheck reservation; :owner records the Blocked transition and
  one Owner notification (as R4) and supersedes the record. A side someone
  else moved is not overwritten: the record is superseded instead. Called under
  the ticket guard and the recheck lock (by `revert-one!` and by the sweep).
  Returns the destination, or nil when the revert was abandoned."
  [ticket r]
  (let [{:keys [rev to]} (:revert r)
        legacy? (= :legacy to)
        at (wait-until r)
        cards (board-cards-of ticket)
        card (when (= 1 (count cards)) (first cards))
        fm (when (fs/exists? (ticket-path ticket)) (ticket-frontmatter ticket))
        card-side (when card (wait-side r :card (:status card) (attr-value (:line card) "assignee") (card-rev card)))
        fm-side (when fm (wait-side r :fm (:status fm) (:assignee fm) (:board_rev fm)))
        put! (fn [r'] (write-rechecks! (assoc (read-rechecks) ticket r')))
        ours #{:original :reverted}]
    (if-not (and (ours card-side) (ours fm-side))
      (let [after (assoc (dissoc r :revert) :state :superseded :reason "changed during revert")]
        (put! after)
        (when fm
          (update-frontmatter! ticket {:wait_state "superseded"})
          (let [note (str "[BOXP-883 切戻し] 待機記録 " (:id r) " は切戻し中に票が動いたため取消（旧形式に戻さない）")]
            (append-note-once! ticket note note)))
        (migrate-log! :revert ticket r after)
        nil)
      (do
        (if legacy?
          (do
            (when (= :original card-side)
              (binding [*expect-card* ["waiting" (:board-rev r)]] (move-card! ticket "blocked" "boxp" rev)))
            (wait-fire-checkpoint! :revert-card)
            (when (= :original fm-side)
              (binding [*expect-card* ["waiting" (:board-rev r)]]
                (update-frontmatter! ticket {:status "blocked" :assignee "boxp" :board_rev rev :wait_state "reverted"
                                             :recheck_id (:id r) :recheck_at at :recheck_assignee (:resume-assignee r)
                                             :recheck_state "pending"}))))
          (do
            (update-frontmatter! ticket {:wait_state "reverted"})
            (block-from-waiting! ticket (str "wait-revert:" (:id r)) "wait-reverted"
                                 (str "切戻しで依存票 " (str/join "," (wait-dependency-ids r)) " の条件を旧形式に戻せません")
                                 (:resume-assignee r) ["waiting" (:board-rev r)] ["waiting" (:board-rev r)]
                                 rev (mapv #(if (= :reverted %) :blocked %) [card-side fm-side]))))
        (let [after (if legacy?
                      (merge (select-keys r [:id :ticket :chain :resume-assignee :run-id :created-at])
                             {:kind (get-in r [:migrated :kind] :agent) :due at :board-rev rev :state :pending})
                      (assoc (dissoc r :revert) :state :superseded :reason "reverted"))]
          (append-note-once! ticket (str "[BOXP-883 切戻し] 待機記録 " (:id r))
                             (str "[BOXP-883 切戻し] 待機記録 " (:id r)
                                  (if legacy?
                                    (str " を旧形式の再確認予約（期限 " at "、再開担当 " (:resume-assignee r) "）へ戻しました")
                                    " は依存票の条件で旧形式に戻せないため Blocked にしました（本人確認が必要）")))
          (put! after)
          (migrate-log! :revert ticket r after)
          to)))))

(defn wait-fire-checkpoint!
  "No-op between the writes of a hand-back; the model replay replaces it to
  stop the sweep there (the interruption points of the Lean model)."
  [_stage] nil)

(defn rev-instant
  "The time a board revision was made (`new-rev`: base-36 epoch ms, a dash and
  4 hex digits), or nil for any other string."
  [rev]
  (when-let [[_ ms] (and (string? rev) (re-matches #"([0-9a-z]{1,12})-[0-9a-f]{4}" rev))]
    (try (java.time.Instant/ofEpochMilli (Long/parseLong ms 36)) (catch Exception _ nil))))

(defn wait-rolled-back?
  "BOXP-903 R6' (spec 14, flag on): every side of the pending record `r` is
  either still at the record's line (:original) or back on its line from
  before the reservation (`:from`), and at least one is back there: a sync
  that briefly restored the old line, not an Owner move (a new revision).
  A side also counts as back when its revision was made before the record's
  own revision, since an Owner or helper move always writes a newer one: a
  record made before `:from` was kept (2026-12-02), or a sync that restored
  a line older than `:from` (BOXP-1273 R6'', the BOXP-409 case; not In
  Progress, which is a run started from the restored line)."
  [r card-side fm-side card fm]
  (let [older? (fn [rev] (let [t (rev-instant rev) t0 (rev-instant (:board-rev r))]
                           (boolean (and t t0 (.isBefore t t0)))))
        back? (fn [side status assignee rev]
                (or (and (:from r) (= (get-in r [:from side]) [status assignee rev]))
                    ;; A run started from the rolled-back line keeps its revision: a start, not a rollback.
                    (and (older? rev) (or (nil? (:from r)) (not= "in-progress" status)))))
        sides [(or card-side (when (and card (back? :card (:status card) (attr-value (:line card) "assignee") (card-rev card))) :back))
               (or fm-side (when (and fm (back? :fm (:status fm) (:assignee fm) (:board_rev fm))) :back))]]
    (boolean (and (blocked-owner-only?) (= :pending (:state r))
                  (not (:reserve r)) (not (:blocking r)) (not (:cancel r)) (not (:revert r))
                  (every? #{:original :back} sides) (some #{:back} sides)))))

(def wait-required-lanes ["Ready" "In Progress" "Waiting" "Blocked" "Done"])

(defn missing-wait-lanes
  "BOXP-1273 R6'' N1 (spec 16): the required lane headings `lines` lack. Such a
  board is one a sync delivered half-written (2026-12-15 11:24:28Z); what it
  shows, or does not show, of a card says nothing about the wait."
  [lines]
  (vec (remove #(section-range lines %) wait-required-lanes)))

(defn sweep-wait-record!
  "Spec R3-R6 and R9 for one ticket's valid wait record. Called with the
  ticket guard and the recheck lock held, `r` re-read under them."
  [ticket r]
  (let [now (now)
        ;; One read for the headings and the cards, so both speak of the same board.
        lines (vec (read-lines (board-path)))
        partial-board? (boolean (seq (missing-wait-lanes lines)))
        fm (when (fs/exists? (ticket-path ticket)) (ticket-frontmatter ticket))
        cards (filter #(= ticket (:ticket-id %)) (parse-board-cards lines))
        card (when (= 1 (count cards)) (first cards))
        fm-side (when fm (wait-side r :fm (:status fm) (:assignee fm) (:board_rev fm)))
        card-side (when card (wait-side r :card (:status card) (attr-value (:line card) "assignee") (card-rev card)))
        pending? (= :pending (:state r))
        blocking (:blocking r)
        rolled-back? (and card fm (wait-rolled-back? r card-side fm-side card fm))
        ;; BOXP-1273 R6'' (spec 16): no card, or more than one, is not a move by the
        ;; Owner or a helper (theirs leaves one card with a new revision). N2: the
        ;; ticket still points at the record, so the record is kept without a limit.
        ;; N3: nothing points at it any more (or the ticket file is gone while the
        ;; card does not show a newer revision): superseded after the settle time.
        card-lost? (and (nil? card) (some? fm-side))
        unseen (cond (and (nil? card) (nil? fm-side)) (if fm "カードなし/重複" "票なし・カードなし/重複")
                     (and (nil? fm) card
                          (or card-side (wait-rolled-back? r card-side :original card nil))) "票なし")
        ;; R6' / R6'': back within the settle time: the watch is dropped.
        r (let [r' (cond-> r
                     (and card fm (not partial-board?)) (dissoc :card-lost-at)
                     (and card-side fm-side (not partial-board?)) (dissoc :rollback-seen-at))]
            (when (not= r r') (write-rechecks! (assoc (read-rechecks) ticket r')))
            r')
        changed (cond (nil? fm) "票なし"
                      (nil? card-side) "カードのレーン/担当/rev"
                      (nil? fm-side) "票のレーン/担当/rev"
                      (and pending? blocking (not (every? #{:original :blocked} [card-side fm-side]))) "レーン/担当/rev"
                      (and pending? (not blocking) (not (every? #{:original :reserving} [card-side fm-side]))) "レーン/担当/rev")
        put! (fn [r'] (write-rechecks! (assoc (read-rechecks) ticket r')))
        ;; Spec R4/R9 with write-ahead: the hand-over to the Owner is persisted
        ;; on the still-valid record (:blocking) before the card, frontmatter,
        ;; Notes and event are written, and the record becomes :expired only
        ;; after all of them, so an interruption anywhere in between is resumed
        ;; by the next sweep with the same revision, category and event id.
        hand-over! (fn [r category reason]
                     (let [b (or (:blocking r) {:rev (new-rev) :category category :reason reason :at (str now)})
                           r (assoc r :blocking b)]
                       (put! r)
                       (wait-fire-checkpoint! :blocked-write-ahead)
                       (update-frontmatter! ticket {:wait_state "expired"})
                       (block-from-waiting! ticket (str "wait:" (:id r)) (:category b) (:reason b) (:resume-assignee r)
                                            ["waiting" (:board-rev r)] ["waiting" (:board-rev r)]
                                            (:rev b) [(or card-side :original) (or fm-side :original)])
                       (put! (assoc r :state :expired :reason (case (:category b)
                                                                "wait-dependency-missing" "dependency missing"
                                                                "wait-deadline-exceeded" "deadline"
                                                                (:category b))))))
        ;; Write-ahead: persist the hand-back revision before touching the card
        ;; and the frontmatter, so an interruption between those writes is
        ;; resumed by the next sweep (each side is :original or :fired) instead
        ;; of being read as an Owner change. A record with :late (BOXP-903
        ;; R4'/R9') goes back the same way although its conditions do not
        ;; hold; :late is part of the write-ahead, so a resumed hand-back keeps it.
        fire! (fn [r]
                (let [rev (or (:fired-rev r) (new-rev))
                      r (assoc r :state :firing :fired-rev rev :firing-at (or (:firing-at r) (str now)))
                      late (when-let [at (wait-until r)]
                             (max 0 (quot (- (.getEpochSecond now) (.getEpochSecond (java.time.Instant/parse at))) 60)))]
                  (put! r)
                  (wait-fire-checkpoint! :write-ahead)
                  (when (= :original card-side)
                    (binding [*expect-card* ["waiting" (:board-rev r)]] (move-card! ticket "ready" (:resume-assignee r) rev)))
                  (when (= :original fm-side)
                    (binding [*expect-card* ["waiting" (:board-rev r)]]
                      (update-frontmatter! ticket {:status "ready" :assignee (:resume-assignee r) :board_rev rev :wait_state "fired"})))
                  (wait-fire-checkpoint! :lane)
                  (if-let [{:keys [category reason]} (:late r)]
                    (append-note-once! ticket (str "待機記録 " (:id r) " 期限超過:")
                                       (str "待機記録 " (:id r) " 期限超過: " reason "。本人へは渡さず Ready へ戻し元担当 "
                                            (:resume-assignee r) " が再開（category=" category
                                            "。依存を外して進める／延長して waiting／本人判断なら blocked owner-decision を再開 run が決める）"))
                    (append-note-once! ticket (str "待機記録 " (:id r) " 条件成立:")
                                       (str "待機記録 " (:id r) " 条件成立: Waiting から Ready へ戻し元担当 " (:resume-assignee r)
                                            " が再開（通常の開始確認を通る。継続予算は維持）"
                                            (when late (str "; 時刻条件からの超過=" late "分")))))
                  (put! (assoc r :state :fired :fired-at (now-str)))))]
    (cond
      ;; BOXP-1273 R6'' N1 (spec 16): nothing is decided from a half-written board.
      partial-board? nil

      ;; An interrupted `wait-cancel` (review P1): the cancellation was written
      ;; ahead on the record, so it is finished with the requested destination
      ;; before anything else (never fired, never handed to the orphan check).
      ;; This holds for a :firing record too (review P1, 5th): `wait-cancel`
      ;; accepts an interrupted hand-back, so the cancel written over it wins
      ;; and the hand-back is not resumed.
      (:cancel r) (finish-cancel! ticket r)

      ;; An interrupted `waiting-migrate --revert` (review P1, S4): finished the
      ;; same way as a second `--revert --apply`, never fired.
      (:revert r) (finish-revert! ticket r)

      ;; BOXP-903 R6' (spec 14, flag on): a side back on its line from before
      ;; the reservation is a sync rolling back, not an Owner change, until it
      ;; has stayed so for the settle time (R8's). The first sweep that sees it
      ;; starts the watch; the record is superseded only after the settle time.
      ;; BOXP-1273 R6'' N3 (spec 16) waits on the same watch.
      (or rolled-back? unseen)
      (if-let [seen (some-> (:rollback-seen-at r) java.time.Instant/parse)]
        (when-not (.isBefore now (.plusSeconds seen (wait-orphan-settle-seconds)))
          (put! (assoc r :state :superseded :reason (if unseen (str unseen "のまま") "登録前の行のまま")))
          (log! (str "wait record " (:id r) " of " ticket " superseded after the settle time: " (or unseen "登録前の行")))
          (when fm
            (update-frontmatter! ticket {:wait_state "superseded"})
            (let [note (str "待機記録 " (:id r) (if unseen (str " は" unseen "で票も記録を指さないまま") " は登録前の行へ戻ったまま")
                            " settle を超えたため取消（自動再開しない）")]
              (append-note-once! ticket note note))))
        (put! (assoc r :rollback-seen-at (str now))))

      ;; BOXP-1273 R6'' N2 (spec 16): kept, never fired or handed over while the
      ;; card is missing or duplicated; one Notes line once it lasts the settle time.
      card-lost?
      (if-let [seen (some-> (:card-lost-at r) java.time.Instant/parse)]
        (when-not (.isBefore now (.plusSeconds seen (wait-orphan-settle-seconds)))
          (append-note-once! ticket (str "待機記録 " (:id r) " を保持:")
                             (str "待機記録 " (:id r) " を保持: 盤のカードが " (count cards)
                                  " 枚（1 枚でない）のまま settle を超えた。記録は取り消さず、1 枚に戻るまで再開もしない（取り消すなら wait-cancel）")))
        (put! (assoc r :card-lost-at (str now))))

      changed
      (do (put! (assoc r :state :superseded :reason changed))
          (when fm (update-frontmatter! ticket {:wait_state "superseded"})
                (let [note (str "待機記録 " (:id r) " は票の状態変更(" changed ")により取消（自動再開しない）")]
                  (append-note-once! ticket note note))))

      (or (fs/exists? (lock-path ticket)) (contains? @in-flight-futures ticket)) nil

      ;; An interrupted `wait-reserve` (review P1): the record was saved first,
      ;; so the side(s) still at the reserved-from state are moved to Waiting
      ;; now; the conditions are looked at by the next sweep.
      (and pending? (or (:reserve r) (some #{:reserving} [card-side fm-side])))
      (arm-wait! ticket r card-side fm-side)

      ;; An interrupted hand-over to the Owner is finished first, whatever the
      ;; conditions say now (it was already decided; never fire after it).
      (and pending? blocking) (hand-over! r nil nil)

      ;; BOXP-903 R9' (spec 14, flag on): a vanished dependency file goes back
      ;; to the resume assignee in Ready instead of the Owner.
      (and pending? (blocked-owner-only?) (some #(= :missing (wait-dependency-state %)) (wait-dependency-ids r)))
      (fire! (assoc r :late {:category "wait-dependency-missing" :reason "依存票の票ファイルがありません"}))

      (and pending? (some #(= :missing (wait-dependency-state %)) (wait-dependency-ids r)))
      (hand-over! r "wait-dependency-missing" "依存票の票ファイルがありません")

      (or (not pending?) (wait-conditions-met? r now))
      (fire! r)

      ;; BOXP-903 R4' (spec 14, flag on): the deadline hands the ticket back to
      ;; the resume assignee in Ready (no Owner event); the resumed run decides
      ;; to drop the dependency, wait longer, or ask the Owner.
      (and (:deadline r) (.isAfter now (java.time.Instant/parse (:deadline r))) (blocked-owner-only?))
      (fire! (assoc r :late {:category "wait-deadline-exceeded"
                             :reason (str "期限 " (:deadline r) " までに依存票 " (str/join "," (wait-dependency-ids r)) " が Done になりませんでした")}))

      (and (:deadline r) (.isAfter now (java.time.Instant/parse (:deadline r))))
      ;; Spec R4: the deadline hands the ticket to the Owner; it never starts a run.
      (hand-over! r "wait-deadline-exceeded"
                  (str "期限 " (:deadline r) " までに依存票 " (str/join "," (wait-dependency-ids r)) " が Done になりませんでした")))))

(def waiting-orphans
  "ticket -> instant a Waiting card without a valid record was first seen (R8)."
  (atom {}))

(defn wait-armed?
  "Whether a valid wait record points at the ticket's current card and frontmatter."
  [r card fm]
  (and (wait-valid? r) card fm
       (let [sides [(wait-side r :card (:status card) (attr-value (:line card) "assignee") (card-rev card))
                    (wait-side r :fm (:status fm) (:assignee fm) (:board_rev fm))]]
         (or (every? #{:original :reserving} sides)
             (and (or (= :firing (:state r)) (:blocking r) (:cancel r) (:revert r)) (every? some? sides))))))

(defn sweep-waiting-orphan!
  "Spec R8 for one Waiting card, under its ticket guard: a card in Waiting
  without a record pointing at it goes to Blocked once it has been seen so for
  the settle time."
  [ticket]
  (let [cards (board-cards-of ticket)
        card (when (= 1 (count cards)) (first cards))
        fm (when (fs/exists? (ticket-path ticket)) (ticket-frontmatter ticket))
        r (with-recheck-lock #(get (read-rechecks) ticket))]
    (cond
      (or (nil? card) (not= "waiting" (:status card)) (wait-armed? r card fm))
      (swap! waiting-orphans dissoc ticket)

      (or (nil? fm) (fs/exists? (lock-path ticket)) (contains? @in-flight-futures ticket)) nil

      (nil? (get @waiting-orphans ticket))
      (swap! waiting-orphans assoc ticket (now))

      (not (.isBefore (now) (.plusSeconds (get @waiting-orphans ticket) (wait-orphan-settle-seconds))))
      ;; No record to write ahead to, so the card (the only thing that makes
      ;; this ticket found again) is written last (review P1): the frontmatter,
      ;; Notes and the event first, each idempotent for the same card revision;
      ;; an interruption before the card leaves it in Waiting for the next sweep.
      (let [transition (str "wait:orphan-" (or (card-rev card) "norev"))
            rev (new-rev)
            agent (attr-value (:line card) "assignee")]
        (if (and (blocked-owner-only?) (not= "boxp" agent) (supported-assignee? agent))
          ;; BOXP-903 R8' (spec 14, flag on): an agent's Waiting card without a
          ;; record goes back to Ready with the same assignee; nothing for the
          ;; Owner (no event). Same write order: the card last.
          (do
            (binding [*expect-card* [(:status fm) (:board_rev fm)]]
              (update-frontmatter! ticket {:status "ready" :assignee agent :board_rev rev}))
            (wait-fire-checkpoint! :orphan-fm)
            (append-note-once! ticket (str "Waiting without record returned: ticket=" ticket "; transition-id=" ticket "/" transition ";")
                               (str "Waiting without record returned: ticket=" ticket "; transition-id=" ticket "/" transition
                                    "; action=wait-sweep; at=" (now-str) "; category=waiting-without-record"
                                    "; reason=Waiting のカードに有効な待機記録がないため担当 " agent " の Ready へ戻した（R8'、本人対応なし）"))
            (binding [*expect-card* ["waiting" (card-rev card)]] (move-card! ticket "ready" agent rev))
            (swap! waiting-orphans dissoc ticket))
        (do
          (binding [*expect-card* [(:status fm) (:board_rev fm)]]
            (update-frontmatter! ticket {:status "blocked" :assignee "boxp" :board_rev rev}))
          (wait-fire-checkpoint! :orphan-fm)
          (append-note-once! ticket (wait-blocked-marker ticket transition)
                             (wait-blocked-note ticket transition "waiting-without-record"
                                                "Waiting のカードに有効な待機記録がありません" nil))
          (record-wait-event! ticket (str ticket "-" (str/replace transition ":" "-") "-blocked"))
          (wait-fire-checkpoint! :orphan-event)
          (binding [*expect-card* ["waiting" (card-rev card)]] (move-card! ticket "blocked" "boxp" rev))
          (swap! waiting-orphans dissoc ticket)))))))

(defn wait-metrics-text
  "Spec 7 「Waiting の観測」: low-cardinality series from the wait records only
  (no ticket ids, no bodies)."
  [db now]
  (let [valid (filter wait-valid? (vals db))
        count-state #(count (filter (fn [r] (= % (:state r))) valid))
        age #(if-let [t (parse-wait-instant (:created-at %))] (max 0 (.getSeconds (java.time.Duration/between t now))) 0)
        past-deadline? #(when-let [d (parse-wait-instant (:deadline %))] (not (.isAfter d now)))
        due? #(or (= :firing (:state %)) (past-deadline? %) (wait-conditions-met? % now))
        expired (frequencies (keep #(when (and (wait-record? %) (= :expired (:state %)))
                                      (or (get-in % [:blocking :category]) "unknown"))
                                   (vals db)))
        clean #(str/replace (str %) #"[^a-z0-9-]" "_")
        gauge (fn [name help] (str "# HELP " name " " help "\n# TYPE " name " gauge\n"))]
    (str (gauge "codex_task_board_wait_records" "Valid wait records by state.")
         "codex_task_board_wait_records{state=\"pending\"} " (count-state :pending) "\n"
         "codex_task_board_wait_records{state=\"firing\"} " (count-state :firing) "\n"
         (gauge "codex_task_board_wait_oldest_age_seconds" "Seconds since the oldest valid wait record was created (0 if none).")
         "codex_task_board_wait_oldest_age_seconds " (reduce max 0 (map age valid)) "\n"
         (gauge "codex_task_board_wait_due_unprocessed" "Valid wait records whose conditions are met or whose deadline passed (the sweep should already have handled them).")
         "codex_task_board_wait_due_unprocessed " (count (filter due? valid)) "\n"
         (gauge "codex_task_board_wait_expired" "Latest wait records per ticket that went from Waiting to Blocked, by category.")
         (apply str (for [[c n] (sort expired)] (str "codex_task_board_wait_expired{category=\"" (clean c) "\"} " n "\n")))
         (gauge "codex_task_board_wait_generated_timestamp_seconds" "When this file was written.")
         "codex_task_board_wait_generated_timestamp_seconds " (.getEpochSecond now) "\n")))

(declare unreadable-metrics-text)
(defn write-wait-metrics!
  "Write `<root>/ai-ops/wait.prom` atomically. Never throws."
  []
  (try
    (write-lines! (fs/path (root) "ai-ops" "wait.prom")
                  (str/split-lines (str (unreadable-metrics-text) (wait-metrics-text (with-recheck-lock read-rechecks) (now)))))
    (catch Exception e (log! (str "wait metrics write failed: " (.getMessage e))))))

(declare sweep-waits*!)

(def wait-lanes-missing
  "The lane headings the last wait sweep found missing (logged on change only)."
  (atom []))

(defn sweep-waits!
  "Every tick (not while draining). BOXP-1273 R6'' N1 (spec 16): on a board
  without every required lane heading nothing is decided, neither for the
  records nor for the Waiting cards without one."
  []
  (let [missing (missing-wait-lanes (vec (read-lines (board-path))))
        [before _] (reset-vals! wait-lanes-missing missing)]
    (when (not= before missing)
      (log! (if (seq missing)
              (str "wait sweep skipped: the board has no heading for " (str/join ", " missing))
              "wait sweep resumed: every required lane heading is back")))
    (when (empty? missing) (sweep-waits*!))))

(defn sweep-waits*!
  "First the valid wait records (R3-R6, R9), then Waiting cards without a
  record (R8). Locks: read the records under the recheck lock, release it,
  then ticket guard -> recheck lock per ticket (R13)."
  []
  (doseq [[ticket r0] (with-recheck-lock read-rechecks)
          :when (and (wait-valid? r0) (or (nil? @only-ticket) (= @only-ticket ticket)) (not (ticket-problem ticket)))]
    (try
      (with-ticket-lock-guard ticket
        (fn []
          (with-recheck-lock
            (fn []
              (let [r (get (read-rechecks) ticket)]
                (when (and (= (:id r) (:id r0)) (wait-valid? r))
                  (sweep-wait-record! ticket r)))))))
      (catch Exception e
        (log! (str "wait sweep failed for " ticket ": " (.getMessage e))))))
  (let [waiting (->> (parse-board-cards (vec (read-lines (board-path))))
                     (filter #(= "waiting" (:status %)))
                     (map :ticket-id) distinct
                     (filter #(or (nil? @only-ticket) (= @only-ticket %))))]
    (swap! waiting-orphans select-keys waiting)
    (doseq [ticket waiting :when (not (ticket-problem ticket))]
      (try
        (with-ticket-lock-guard ticket #(sweep-waiting-orphan! ticket))
        (catch Exception e
          (log! (str "waiting orphan check failed for " ticket ": " (.getMessage e))))))))

;; BOXP-996 (spec 15, codex review of arch#16091 head d169164): a refusal is
;; final only when the request itself is wrong (assignee, by, a stale revision,
;; a condition wait-plan refuses, a lane the request was never valid for). Any
;; other refusal (a run in flight, a sync between the card and the ticket, a
;; missing file) may be a passing observation: a Hermes request stays pending
;; and its TTL is the only clock that closes it (fail-closed default).
(defn wait-error
  ([message] (wait-error message false))
  ([message final?] (throw (ex-info message {:type :wait-refused :final final?}))))

(defn wait-reserve!
  "Spec R7: the Owner entry. A Blocked (boxp) or Ready ticket without a run
  becomes Waiting for the given conditions; the record, the card and the
  frontmatter are written under the ticket guard and the recheck lock."
  [ticket {:keys [assignee by] :as opts}]
  (when-not (supported-assignee? assignee) (wait-error "unsupported assignee" true))
  (when (str/blank? by) (wait-error "--by is required" true))
  (with-ticket-lock-guard ticket
    (fn []
      (with-recheck-lock
        (fn []
          (let [db (read-rechecks)
                old (get db ticket)
                fm (when (fs/exists? (ticket-path ticket)) (ticket-frontmatter ticket))
                lines (vec (read-lines (board-path)))
                cards (filter #(= ticket (:ticket-id %)) (parse-board-cards lines))
                card (when (= 1 (count cards)) (first cards))
                plan (wait-plan db ticket opts (now))]
            (when-not (section-range lines "Waiting") (wait-error "the board has no ## Waiting heading"))
            (when-not (and fm card) (wait-error "ticket file or a single card is missing"))
            ;; An older wait record of this ticket no longer points at the card (it
            ;; is Blocked or Ready here): the new record replaces it (spec R6).
            (when (and (not (wait-record? old)) (contains? #{:pending :firing} (:state old)))
              (wait-error "a pending recheck reservation exists"))
            (when (or (fs/exists? (lock-path ticket)) (contains? @in-flight-futures ticket)) (wait-error "the ticket has a run"))
            (when-not (and (= (:status fm) (:status card))
                           (or (and (= "blocked" (:status fm)) (= "boxp" (:assignee fm))
                                    (= "boxp" (attr-value (:line card) "assignee")))
                               (= "ready" (:status fm)))
                           (= (:board_rev fm) (card-rev card)))
              (wait-error "ticket must be Blocked (boxp) or Ready with the card and the ticket at the same revision"
                          ;; final only when card and ticket agree (no sync in between)
                          (and (= (:status fm) (:status card)) (= (:board_rev fm) (card-rev card))
                               (= (:assignee fm) (attr-value (:line card) "assignee")))))
            ;; BOXP-996 (spec 15): a wait request names the revision it was made
            ;; at; a card moved since then is the Owner's later change.
            (when (and (:expect-rev opts) (not= (:expect-rev opts) (:board_rev fm))) (wait-error "stale" true))
            (when (:error plan) (wait-error (:error plan) true))
            (let [rev (new-rev)
                  r {:id (str "wt-" (random-uuid)) :ticket ticket :lane :waiting
                     :conditions (:conditions plan) :deadline (:deadline plan)
                     :source :manual :resume-assignee assignee :board-rev rev :chain 1
                     :run-id nil :created-at (now-str) :state :pending :reason (str "by " by)
                     ;; Write-ahead (review P1): the states the card and the
                     ;; frontmatter are moved from, so a sweep after an
                     ;; interruption finishes the move instead of reading it as
                     ;; an Owner change. Dropped once both sides are Waiting.
                     :reserve {:card [(:status card) (attr-value (:line card) "assignee") (card-rev card)]
                               :fm [(:status fm) (:assignee fm) (:board_rev fm)]}
                     ;; BOXP-903 R6' (spec 14): the same lines kept after the move, so
                     ;; a sync that briefly puts a side back on its line before the
                     ;; reservation is told apart from an Owner change (a new revision).
                     :from {:card [(:status card) (attr-value (:line card) "assignee") (card-rev card)]
                            :fm [(:status fm) (:assignee fm) (:board_rev fm)]}}
                  r (cond-> r (:request opts) (assoc :request (:request opts)))]
              (write-rechecks! (assoc db ticket r))
              (arm-wait! ticket r :reserving :reserving))))))))

(defn wait-cancel!
  "Cancel a valid wait record; the card the record still points at (Waiting at
  the reserved revision, or Ready at the fired revision of an interrupted
  hand-back) goes to Blocked (boxp) or, with to=ready, back to Ready
  with the record's assignee. A card the Owner moved is left as it is."
  [ticket by to]
  (when (str/blank? by) (wait-error "--by is required"))
  (with-ticket-lock-guard ticket
    (fn []
      (with-recheck-lock
        (fn []
          (let [r (get (read-rechecks) ticket)]
            (when-not (wait-valid? r) (wait-error "no valid wait record"))
            (let [fm (when (fs/exists? (ticket-path ticket)) (ticket-frontmatter ticket))
                  cards (board-cards-of ticket)
                  card (when (= 1 (count cards)) (first cards))
                  card-side (when card (wait-side r :card (:status card) (attr-value (:line card) "assignee") (card-rev card)))
                  fm-side (when fm (wait-side r :fm (:status fm) (:assignee fm) (:board_rev fm)))
                  ;; An interrupted reserve, hand-over or cancel, or a hand-back
                  ;; applied to one side only, is finished by the next sweep;
                  ;; cancelling over it would mix two destinations. A hand-back
                  ;; interrupted before or after both sides is cancelled as usual.
                  _ (when (or (:reserve r) (:blocking r) (:cancel r)
                              (and (= :firing (:state r)) (not= card-side fm-side)))
                      (wait-error "an interrupted wait transition is being finished by the sweep; retry after the next tick"))
                  [status assignee] (if (= "ready" to) ["ready" (:resume-assignee r)] ["blocked" "boxp"])
                  ;; Write-ahead (review P1): the destination and its revision are
                  ;; saved on the still-valid record before the card and the
                  ;; frontmatter are moved, so the sweep finishes an interrupted
                  ;; cancel with the same destination instead of the orphan check.
                  r (assoc r :cancel {:rev (when (some #{:original :fired} [card-side fm-side]) (new-rev))
                                      :status status :assignee assignee :by by :to (or to "blocked") :at (now-str)})]
              (write-rechecks! (assoc (read-rechecks) ticket r))
              (wait-fire-checkpoint! :cancel-write-ahead)
              (finish-cancel! ticket r))))))))


;; BOXP-996 (vault Projects/task-board-waiting-lane/spec.md 15): a Hermes
;; conversation cannot reach the record file, so its helper writes a one-shot
;; request into the ticket's frontmatter (`wait_request`, board and revision
;; untouched). Each tick, before the sweeps and the run candidates, the runner
;; applies a pending request of a Ready, Blocked or Waiting card with `wait-reserve!`
;; (every R7 check again, plus the request's revision) and writes the result
;; for the same id once. The record keeps the request id, so an interruption
;; between the reservation and the result is recorded, never applied twice.
(defn wait-requests-enabled? []
  (not (contains? #{"0" "false" "off"} (str/lower-case (str/trim (env "CODEX_TASK_BOARD_WAIT_REQUESTS" "on"))))))

(defn wait-request-ttl-seconds [] (max 60 (env-long "CODEX_TASK_BOARD_WAIT_REQUEST_TTL_SECONDS" "3600")))

(defn task-board-kv
  "`k=v;k=v` (the frontmatter form of a wait request and its result) as a map."
  [s]
  (into {} (for [kv (str/split (or s "") #";") :when (str/includes? kv "=")]
             (let [[k v] (str/split kv #"=" 2)] [(str/trim k) (str/trim v)]))))

(defn pending-wait-request
  "The request in the frontmatter while the runner has written no result for its id."
  [fm]
  (let [req (task-board-kv (:wait_request fm))
        id (get req "id")]
    (when (and (not (str/blank? id)) (not= id (get (task-board-kv (:wait_request_result fm)) "id")))
      req)))

(def wait-request-clock-skew-seconds 300)

(defn wait-request-at-problem
  "nil while the request is within its TTL; \"expired\" past it; \"invalid-at\" when
  `at` cannot be read, overflows with the TTL or lies more than the clock skew
  ahead (spec 15: a hand-edited `at` never throws and never holds a card)."
  [req now]
  (try
    (let [at (java.time.Instant/parse (str (get req "at")))]
      (cond
        (.isAfter at (.plusSeconds now wait-request-clock-skew-seconds)) "invalid-at"
        (.isAfter now (.plusSeconds at (wait-request-ttl-seconds))) "expired"))
    (catch Exception _ "invalid-at")))

(defn wait-request-expired? [req now]
  (some? (wait-request-at-problem req now)))

(defn wait-request-holds?
  "A Ready card with a pending, unexpired request is not a run candidate: the
  request is read in the same tick before the candidates (spec 15)."
  [fm now]
  (boolean (and (wait-requests-enabled?) fm
                (when-let [req (pending-wait-request fm)] (not (wait-request-expired? req now))))))

(defn record-wait-request!
  [ticket req state wait-id reason]
  (let [id (get req "id")]
    (append-note-once! ticket (str "待機登録依頼 " id " を")
                       (str "待機登録依頼 " id " を" (if (= "applied" state) "適用" "拒否") ": "
                            (if (= "applied" state)
                              (str "待機記録 " wait-id "（Waiting、再開担当 " (get req "assignee") "）")
                              (case reason
                                "stale" "依頼の後に票またはカードが変わった（rev 不一致）ため、票はそのまま"
                                "expired" (str "依頼から " (quot (wait-request-ttl-seconds) 60) " 分を過ぎたため、票はそのまま")
                                "invalid-at" "依頼時刻 at が読めない・範囲外・未来のため、票はそのまま"
                                "run-started" "依頼が runner に届く前に run が始まっていた（カードが In Progress）ため、票はそのまま。run の後にも適用しない"
                                (str reason "。票はそのまま")))
                            " (依頼者: " (get req "by") (when-let [rp (get req "reply")] (str ", reply_id=" rp)) ")"))
    (update-frontmatter! ticket {:wait_request_result
                                 (str/join ";" (for [[k v] [["id" id] ["state" state] ["wait" wait-id]
                                                            ["reason" (some-> reason (str/replace #"[;=#:\s]+" "_"))]
                                                            ["at" (str (.truncatedTo (now) java.time.temporal.ChronoUnit/SECONDS))]]
                                                     :when v]
                                                 (str k "=" v)))})
    state))

;; BOXP-996 (spec 15, codex review of arch#16091 head ea0887e): the run epoch.
;; Every start claim makes a new epoch, kept in a runner-local file (a sync
;; cannot roll it back) and copied into the ticket's `run_epoch`; the helper
;; copies the ticket's epoch into the request. A request whose epoch is not the
;; latest one was made before a run started and is refused as run-started,
;; whatever lane a board snapshot showed; a request made after that run ended
;; carries the latest epoch and is applied. No decision reads the lane.
(defn run-epoch-path [] (fs/path (root) "run-epochs.edn"))
(def run-epoch-mutex (Object.))

(defn read-run-epochs
  "The runner-local epochs, or :unreadable. Never exits the runner (codex review
  of arch#16091 head d169164): one broken file must not stop unrelated tickets."
  []
  (let [p (run-epoch-path)]
    (if (fs/exists? p)
      (try (let [m (edn/read-string (slurp (str p)))] (if (map? m) m :unreadable))
           (catch Exception _ :unreadable))
      {})))

(defn new-run-epoch! [ticket]
  (locking run-epoch-mutex
    (let [epoch (str "re-" (random-uuid))
          path (run-epoch-path)
          tmp (fs/path (fs/parent path) (str ".run-epochs-" (random-uuid) ".tmp"))
          epochs (read-run-epochs)
          ;; An unreadable file is kept aside and a new one starts with
          ;; :reset-at: a ticket missing from it has an unknown epoch, and its
          ;; requests stay pending (current-run-epoch returns nil).
          epochs (if (= :unreadable epochs)
                   (let [aside (fs/path (fs/parent path) (str "run-epochs.unreadable-" (System/currentTimeMillis) ".edn"))]
                     (log! (str "unreadable " path "; kept as " aside " and started anew"))
                     (fs/move path aside {:replace-existing true})
                     {:reset-at (now-str)})
                   epochs)]
      (fs/create-dirs (fs/parent path))
      (write-edn-file! tmp (assoc epochs ticket epoch))
      (fs/move tmp path {:replace-existing true :atomic-move true})
      epoch)))

(defn current-run-epoch
  "The latest epoch of the ticket: the runner-local one, else the ticket's own
  (no run claimed by this runner yet), else \"\" (never started). nil when it
  cannot be known: the local file is unreadable, or it was started anew after
  being unreadable and the ticket, which has run before, is not in it."
  [ticket fm]
  (let [epochs (locking run-epoch-mutex (read-run-epochs))
        own (not-empty (str (:run_epoch fm)))]
    (cond
      (= :unreadable epochs) nil
      (contains? epochs ticket) (get epochs ticket)
      (and (:reset-at epochs) own) nil
      :else (or own ""))))

(defn apply-wait-request!
  "Apply the pending request of one ticket; returns \"applied\", \"refused\" or nil.
  A request of an older run epoch is refused as run-started (spec 15); a
  request of the current epoch on an In Progress ticket (or card snapshot) is
  left pending for a later tick, never decided from the lane."
  ([ticket] (apply-wait-request! ticket nil))
  ([ticket lane]
  (when-let [req (pending-wait-request (ticket-frontmatter ticket))]
    (let [id (get req "id")
          fm (ticket-frontmatter ticket)
          epoch (current-run-epoch ticket fm)
          existing (get (with-recheck-lock read-rechecks) ticket)
          at-problem (wait-request-at-problem req (now))]
      (cond
        (and (wait-record? existing) (= id (:request existing)))
        (record-wait-request! ticket req "applied" (:id existing) nil)

        at-problem
        (record-wait-request! ticket req "refused" nil at-problem)

        ;; the run epoch is unknown: never guessed; pending until the TTL
        (nil? epoch)
        (do (log! (str "wait request " id " of " ticket " kept pending: run epoch unknown")) nil)

        (not= epoch (or (get req "epoch") ""))
        (do (when (and (not= "" epoch) (not= epoch (:run_epoch fm)))
              (update-frontmatter! ticket {:run_epoch epoch}))
            (record-wait-request! ticket req "refused" nil "run-started"))

        (or (= "in-progress" lane) (= "in-progress" (:status fm)))
        nil

        :else
        (try
          (wait-reserve! ticket {:until (get req "until") :for (get req "for") :deadline (get req "deadline")
                                 :assignee (get req "assignee") :expect-rev (get req "rev") :request id
                                 :by (str (get req "by") " 依頼 " id)})
          (record-wait-request! ticket req "applied" (:id (get (with-recheck-lock read-rechecks) ticket)) nil)
          (catch clojure.lang.ExceptionInfo e
            (cond
              (not= :wait-refused (:type (ex-data e))) (throw e)
              (:final (ex-data e)) (record-wait-request! ticket req "refused" nil (.getMessage e))
              ;; a passing refusal: pending, retried next tick until the TTL
              :else (do (log! (str "wait request " id " of " ticket " kept pending: " (.getMessage e))) nil)))))))))

(defn claim-run-start!
  "BOXP-996 (spec 15, codex review of arch#16091): the first write of a run that
  leaves Ready/Review/Blocked. Under the ticket lock shared with the Hermes
  helper it re-reads the ticket: a pending, unexpired wait request (one written
  after the candidates were read) throws {:type :wait-request-pending} before
  anything is written; otherwise the ticket's status becomes in-progress in the
  same locked write, so a later request is refused by the helper (the ticket no
  longer matches a Ready card)."
  [ticket-id]
  (swap! starting-tickets conj ticket-id)
  (try
    (binding [*refuse-wait-request* (wait-requests-enabled?)]
      ;; The pending check runs inside update-frontmatter!; the new epoch is
      ;; saved locally only after it passed, then written with the status.
      (update-frontmatter! ticket-id {:status "in-progress"
                                      :run_epoch (delay (new-run-epoch! ticket-id))}))
    (catch Throwable e
      (swap! starting-tickets disj ticket-id)
      (throw e))))

(defn end-run-start!
  "The card moved (or the start stopped): the status sync projects it again."
  [ticket-id]
  (swap! starting-tickets disj ticket-id))

(defn apply-wait-requests! []
  (when (wait-requests-enabled?)
    (doseq [{:keys [ticket-id status]} (parse-board-cards (vec (read-lines (board-path))))
            ;; Waiting too: a request applied just before an interruption is
            ;; only recorded there (its card already moved).
            ;; In Progress too: a request of an older run epoch (made before the run
            ;; started, e.g. on another replica) is closed as run-started; the lane
            ;; read here only skips, it never decides a request (spec 15).
            :when (and (#{"ready" "blocked" "waiting" "in-progress"} status) (or (nil? @only-ticket) (= @only-ticket ticket-id))
                       (fs/exists? (ticket-path ticket-id)) (not (ticket-problem ticket-id)))]
      (try
        (apply-wait-request! ticket-id status)
        ;; One broken ticket must not stop the tick; the request stays pending
        ;; and is retried until its TTL closes it.
        (catch Exception e
          (log! (str "wait request failed for " ticket-id ": " (.getMessage e))))))))

;; BOXP-883 S3 (spec 2, 12): a run's own result enters Waiting. Only with the
;; flag on; the classification C1-C7 is a pure function of the record store,
;; the result and the final message, so it is tested directly.
(defn wait-marker
  "The value of a single `TASK_BOARD_<name>:` line; :invalid when it appears
  more than once (an ambiguous condition is never guessed)."
  [text name]
  (let [lines (re-seq (re-pattern (str "(?im)^TASK_BOARD_" name ":[^\\r\\n]*")) (or text ""))]
    (case (count lines)
      0 nil
      1 (str/trim (subs (first lines) (count (str "TASK_BOARD_" name ":"))))
      :invalid)))

(defn wait-result-plan
  "Spec C2-C7 and R10 for a run that ended `result` (waiting / blocked) with
  `message`. Returns {:wait {...record fields}}, {:block {:category :reason}}
  or nil (the legacy Blocked path, with its recheck reservation)."
  [db ticket run-id result message now]
  (let [previous (get db ticket)
        chain (if (and (= :consumed (:state previous)) (= run-id (:consumed-run-id previous)))
                (inc (or (:chain previous) 0)) 1)
        over? (> chain (recheck-max-chain))
        accept (fn [plan source]
                 {:wait {:conditions (:conditions plan) :deadline (:deadline plan) :source source :chain chain}})
        retry (fn [hours source]
                (accept {:conditions [{:kind :time :at (str (.plusSeconds now (* 3600 hours)))}] :deadline nil} source))]
    (case result
      "waiting"
      (let [[until for deadline] (map #(wait-marker message %) ["WAIT_UNTIL" "WAIT_FOR" "WAIT_DEADLINE"])]
        (cond
          (and (some #{:invalid} [until for deadline]) (not (blocked-owner-only?)))
          {:block {:category "wait-condition-invalid" :reason "待機条件の行が重複しています"}}
          over? {:block {:category "wait-chain-limit" :reason (str "連続待機が上限 " (recheck-max-chain) " を超えました")}}
          ;; BOXP-903 T2 (spec 14): the worker can rewrite its own condition, so
          ;; an unreadable one retries in 1h instead of waiting for the Owner.
          (some #{:invalid} [until for deadline]) (retry 1 :retry)
          :else
          (let [plan (wait-plan db ticket {:until (not-empty until) :for (not-empty for) :deadline (not-empty deadline)} now)]
            (cond
              (not (:error plan)) (accept plan :agent)
              (blocked-owner-only?) (retry 1 :retry)
              :else {:block {:category "wait-condition-invalid" :reason (:error plan)}}))))

      "blocked"
      (let [reason (wait-reason-marker message)
            at (recheck-at-marker message)
            plan (when at (wait-plan db ticket {:until at} now))]
        (cond
          (#{"owner-decision" "new-scope"} reason) nil
          ;; BOXP-903: every automatic path stops at the chain limit with its
          ;; own category (spec 14 B0); the legacy path keeps its note.
          over? (when (and (blocked-owner-only?) (= "external-hold" reason))
                  {:block {:category "wait-chain-limit" :reason (str "連続待機が上限 " (recheck-max-chain) " を超えました")}})
          (and plan (not (:error plan))) (accept plan :agent)
          ;; BOXP-903 C5' (spec 14): a time-less (or out-of-range) external-hold
          ;; needs nobody but time; it waits 24h like the legacy fallback did.
          (and (blocked-owner-only?) (= "external-hold" reason))
          (retry (max 1 (env-long "CODEX_TASK_BOARD_RECHECK_FALLBACK_HOURS" "24")) :fallback)
          ;; C5 (review P1, flag off): external-hold without a readable time is
          ;; not a condition the runner can check; it stays on the legacy Blocked
          ;; path (Owner event + the 24h fallback recheck reservation).
          :else nil))
      nil)))

(defn process-error-wait-plan
  "BOXP-903 T1 (spec 14): a run whose agent process exited non-zero needs no
  Owner, so with the flag on it waits and retries with the same assignee: 1h
  later, or at the reset of the provider limit that stopped it (never before),
  counted in the chain. A reset beyond the 14 day range stays on the legacy
  Blocked path; over the chain limit it is wait-chain-limit. nil = legacy."
  [db ticket run-id limit now]
  (when (blocked-owner-only?)
    (let [previous (get db ticket)
          chain (if (and (= :consumed (:state previous)) (= run-id (:consumed-run-id previous)))
                  (inc (or (:chain previous) 0)) 1)
          retry-at (.plusSeconds now 3600)
          reset (when (number? (:resets-at limit)) (java.time.Instant/ofEpochSecond (long (:resets-at limit))))
          at (if (and reset (.isAfter reset retry-at)) reset retry-at)]
      (cond
        (> chain (recheck-max-chain))
        {:block {:category "wait-chain-limit"
                 :reason (str "連続待機が上限 " (recheck-max-chain) " を超えました（元の停止: agent-process-error）")}}
        (.isAfter at (.plusSeconds now (* 14 24 3600))) nil
        :else {:wait {:conditions [{:kind :time :at (str at)}] :deadline nil :source :retry :chain chain}}))))

(defn enter-wait-from-run!
  "Spec R1 inside the lifecycle commit (ticket guard held): save the record
  with the card's and the frontmatter's current state written ahead
  (`:reserve`), then move both to Waiting with the run's assignee. An
  interrupted entry is finished by the sweep once the run's lock is gone."
  [ticket run-id assignee wait]
  (with-recheck-lock
    (fn []
      (let [fm (ticket-frontmatter ticket)
            cards (board-cards-of ticket)
            card (when (= 1 (count cards)) (first cards))
            _ (when-not card (throw (ex-info "the ticket has no single card" {:type :board-conflict})))
            r (merge wait
                     {:id (str "wt-" (random-uuid)) :ticket ticket :lane :waiting
                      :resume-assignee assignee :board-rev (new-rev) :run-id run-id
                      :created-at (now-str) :state :pending :reason (str "run " run-id)
                      :reserve {:card [(:status card) (attr-value (:line card) "assignee") (card-rev card)]
                                :fm [(:status fm) (:assignee fm) (:board_rev fm)]}})]
        (write-rechecks! (assoc (read-rechecks) ticket r))
        (wait-fire-checkpoint! :run-entry-write-ahead)
        (arm-wait! ticket r :reserving :reserving)))))

(defn abandon-wait-entry!
  "After a failed `enter-wait-from-run!`: the record written for `run-id` no
  longer describes the ticket (it goes to Blocked instead)."
  [ticket run-id]
  (with-recheck-lock
    (fn []
      (let [r (get (read-rechecks) ticket)]
        (when (and (wait-valid? r) (= run-id (:run-id r)))
          (write-rechecks! (assoc (read-rechecks) ticket (assoc (dissoc r :reserve) :state :superseded :reason "entry failed"))))))))
(defn wait-audit
  "Spec W0, read only: Waiting cards without a record pointing at them, and
  valid records whose card is elsewhere."
  []
  (let [db (with-recheck-lock read-rechecks)
        cards (parse-board-cards (vec (read-lines (board-path))))
        by-ticket (group-by :ticket-id cards)
        fm-of (fn [id] (when (fs/exists? (ticket-path id)) (when-readable nil #(ticket-frontmatter id))))]
    (vec (concat
          (for [{:keys [ticket-id status]} cards
                :when (= "waiting" status)
                :let [cs (get by-ticket ticket-id)]
                :when (not (wait-armed? (get db ticket-id) (when (= 1 (count cs)) (first cs)) (fm-of ticket-id)))]
            {:ticket ticket-id :problem :waiting-without-record})
          (for [[ticket r] db
                :when (wait-valid? r)
                :let [cs (get by-ticket ticket)]
                :when (not (wait-armed? r (when (= 1 (count cs)) (first cs)) (fm-of ticket)))]
            {:ticket ticket :problem :record-without-waiting-card :id (:id r)})))))


;; BOXP-883 S4 (spec 8, 12): move the legacy recheck reservations of Blocked
;; tickets to the Waiting lane, and back (`--revert`) before an image rollback.
;; Without :apply? nothing is written and the same lists are returned.
(defn migrate-log! [op ticket before after]
  (let [path (fs/path (root) "metrics" "waiting-migrate.log")]
    (fs/create-dirs (fs/parent path))
    (spit (str path) (str (pr-str {:at (now-str) :op op :ticket ticket :before before :after after}) "\n") :append true)))

(defn migrate-skip-reason
  "Why a legacy reservation is not moved to Waiting (nil: it is moved)."
  [ticket r]
  (let [cards (board-cards-of ticket)
        card (when (= 1 (count cards)) (first cards))
        fm (when (fs/exists? (ticket-path ticket)) (ticket-frontmatter ticket))]
    (cond
      (not= :pending (:state r)) (str "state-" (name (:state r)))
      ;; C5: a time-less external-hold is not a condition the runner can check.
      (not= :agent (:kind r)) (name (or (:kind r) :unknown))
      (nil? (parse-wait-instant (:due r))) "due"
      (nil? fm) "ticket-file"
      (nil? card) "card"
      (or (fs/exists? (lock-path ticket)) (contains? @in-flight-futures ticket)) "running"
      (not (and (= "blocked" (:status card) (:status fm))
                (= "boxp" (attr-value (:line card) "assignee") (:assignee fm)))) "lane"
      (not (= (:board-rev r) (card-rev card) (:board_rev fm))) "revision")))

(defn migrate-one! [ticket]
  (with-ticket-lock-guard ticket
    (fn []
      (with-recheck-lock
        (fn []
          (let [r (get (read-rechecks) ticket)]
            (when (and r (not (wait-record? r)) (nil? (migrate-skip-reason ticket r)))
              (let [card (first (board-cards-of ticket)) fm (ticket-frontmatter ticket)
                    at (str (parse-wait-instant (:due r)))
                    w (merge (dissoc r :due :kind)
                             {:lane :waiting :conditions [{:kind :time :at at}] :deadline nil
                              :source :migrated :board-rev (new-rev)
                              :migrated {:kind (:kind r) :due (:due r) :board-rev (:board-rev r)}
                              :reason "by waiting-migrate"
                              :reserve {:card [(:status card) (attr-value (:line card) "assignee") (card-rev card)]
                                        :fm [(:status fm) (:assignee fm) (:board_rev fm)]}})]
                (write-rechecks! (assoc (read-rechecks) ticket w))
                (wait-fire-checkpoint! :migrate-write-ahead)
                (update-frontmatter! ticket {:recheck_state "migrated"})
                (let [after (arm-wait! ticket w :reserving :reserving)]
                  (append-note-once! ticket (str "[BOXP-883 移行] 再確認予約 " (:id r))
                                     (str "[BOXP-883 移行] 再確認予約 " (:id r) " (期限 " (:due r)
                                          ") を Waiting の待機記録へ移しました（時刻条件は同じ期限、再開担当 "
                                          (:resume-assignee r) "）"))
                  (migrate-log! :migrate ticket r after)
                  ticket)))))))))

(defn revert-plan
  "nil (reverted to the legacy form), :owner (a ticket condition) or a skip reason."
  [ticket r]
  (let [cards (board-cards-of ticket)
        card (when (= 1 (count cards)) (first cards))
        fm (when (fs/exists? (ticket-path ticket)) (ticket-frontmatter ticket))
        side #(wait-side r %1 (:status %2) %3 %4)
        to (if (seq (wait-dependency-ids r)) :owner :legacy)]
    (cond
      (:revert r) to
      (= :firing (:state r)) "firing"
      (some r [:reserve :cancel :blocking]) "transition"
      (not (and card fm (= :original (side :card card (attr-value (:line card) "assignee") (card-rev card)))
                (= :original (side :fm fm (:assignee fm) (:board_rev fm))))) "moved"
      :else to)))

(defn revert-one! [ticket]
  (with-ticket-lock-guard ticket
    (fn []
      (with-recheck-lock
        (fn []
          (let [r0 (get (read-rechecks) ticket)
                to (when (and (wait-record? r0) (or (wait-valid? r0) (:revert r0))) (revert-plan ticket r0))]
            (when (keyword? to)
              ;; Write-ahead: the destination and its revision, so an interruption
              ;; is finished by the next sweep or a second `--revert --apply`
              ;; (`finish-revert!`), never fired in between (review P1).
              (let [r (if (:revert r0) r0 (assoc r0 :revert {:rev (new-rev) :to to :at (now-str)}))]
                (write-rechecks! (assoc (read-rechecks) ticket r))
                (finish-revert! ticket r)))))))))


(defn waiting-migrate!
  "Spec S4. opts: :apply? :revert? :tickets (set or nil) :limit."
  [{:keys [apply? revert? tickets limit]}]
  (let [db (with-recheck-lock read-rechecks)
        pick (fn [t] (or (nil? tickets) (contains? tickets t)))]
    (if revert?
      (let [rows (for [[t r] (sort-by key db)
                       :when (and (pick t) (wait-record? r) (or (wait-valid? r) (:revert r)))]
                   [t (revert-plan t r)])
            todo (filter (comp keyword? second) rows)
            done (if apply? (doall (keep (fn [[t _]] (when-let [to (revert-one! t)] [t to])) todo)) todo)]
        {:apply? (boolean apply?) :revert? true
         :revert (vec (keep #(when (= :legacy (second %)) (first %)) done))
         :owner (vec (keep #(when (= :owner (second %)) (first %)) done))
         :skip (vec (for [[t reason] rows :when (string? reason)] {:ticket t :reason reason}))})
      (do
        (when-not (section-range (vec (read-lines (board-path))) "Waiting") (wait-error "the board has no ## Waiting heading"))
        (let [rows (for [[t r] (sort-by key db)
                         :when (and (pick t) (not (wait-record? r)) (contains? #{:pending :firing :fired} (:state r)))]
                     [t (migrate-skip-reason t r)])
              targets (cond->> (map first (remove second rows)) limit (take limit))
              done (if apply? (doall (keep migrate-one! targets)) targets)]
          {:apply? (boolean apply?)
           :migrate (vec done)
           :skip (vec (for [[t reason] rows :when reason] {:ticket t :reason reason}))})))))
(def ^:dynamic *planned-block-rev*
  "The revision of a Blocked transition saved into the start record before it
  is written (BOXP-918), so a repeat finishes the same one."
  nil)

(def ^:dynamic *result-returned-at*
  "When the result being applied was returned, if an earlier runner was cut (BOXP-1553)."
  nil)

(defn block-ticket! [ticket-id run-id action result exit review-gate exception last-message]
  (when (record-blocked-transition! ticket-id run-id action result exit review-gate exception)
    ;; Keep the post-audit transition inside this boundary.  Otherwise a
    ;; failure here escapes to process-card!'s catch, which invokes this
    ;; function again and can duplicate the audit record.
    (try
      ;; Do not confirm the run as blocked until both durable ticket states
      ;; have been updated.  A later card/frontmatter failure is recovered to
      ;; the prior lane by process-card!, so recording :blocked beforehand
      ;; would leave summary.edn contradicting the restored ticket state.
      (let [resume-assignee (when (fs/exists? (ticket-path ticket-id)) (:assignee (ticket-frontmatter ticket-id)))
            rev (or *planned-block-rev* (new-rev))]
        (move-card! ticket-id "blocked" "boxp" rev)
        ;; Deterministic black-box process stop right after the card write
        ;; (nothing after it runs: no catch, no finally); unset in deployment.
        (when (= "true" (System/getenv "CODEX_TASK_BOARD_TEST_HALT_AFTER_BLOCKED_CARD"))
          (.halt (Runtime/getRuntime) 137))
        ;; Deterministic black-box failure hook; unset in deployment.
        (when (= "true" (System/getenv "CODEX_TASK_BOARD_TEST_FAIL_BLOCKED_STATE_UPDATE"))
          (throw (ex-info "forced blocked state update failure" {})))
        (update-frontmatter! ticket-id {:status "blocked" :assignee "boxp" :board_rev rev})
        (when (and (supported-assignee? resume-assignee) (= "agent-reported-blocked" (blocker-category result exit review-gate exception))
                   (or (nil? review-gate) (:ok? review-gate)))
          (reserve-agent-recheck! ticket-id run-id resume-assignee rev last-message *result-returned-at*)))
      ;; run-agent! records a zero-exit agent as succeeded before its result is
      ;; interpreted. Correct that provisional status only after the Blocked
      ;; transition itself has succeeded.
      (mark-run! ticket-id run-id :blocked
                 (cond-> {:action action
                          :exit-code exit
                          :result result
                          :review-gate (persisted-review-gate review-gate)
                          :blocker-category (blocker-category result exit review-gate exception)
                          :blocker-reason (run-blocker-reason ticket-id run-id result exit review-gate exception)
                          :finished-at (now-str)}
                   (and (= "agent-reported-blocked" (blocker-category result exit review-gate exception))
                        (or (nil? review-gate) (:ok? review-gate)))
                   (assoc :wait-reason (wait-reason-marker last-message))))
      true
      (catch Exception e
        (log! (str "blocked transition state update failed for " ticket-id "/" run-id
                   "; preserving/restoring the prior card state: " (.getMessage e)))
        false))))

(defn todo-recheck-rendezvous!
  "Test-only pause after the lane move, for an addition landing right there; a no-op in deployment."
  []
  (when-let [test-dir (not-empty (System/getenv "CODEX_TASK_BOARD_TEST_TODO_RECHECK_DIR"))]
    (spit (str (fs/path test-dir "moved")) "moved")
    (loop [n 0]
      (when (and (< n 500) (not (fs/exists? (fs/path test-dir "continue"))))
        (Thread/sleep 10)
        (recur (inc n))))))

(defn restore-card-state! [ticket-id status assignee]
  ;; A legacy Review card that failed to start has no lane to return to; Ready
  ;; keeps it runnable with the same assignee and does not re-create Review.
  ;; A failed terminal transition may already have stamped a fresh rev on the
  ;; card; realign the card with the ticket's revision so the restored card is
  ;; not later treated as a revision mismatch (and skipped as a candidate).
  (let [status (if (= "review" status) "ready" status)
        ticket-rev (try {:rev (:board_rev (ticket-frontmatter ticket-id))}
                        (catch Exception _ nil))]
    (move-card! ticket-id status assignee
                (when ticket-rev
                  (if (str/blank? (:rev ticket-rev)) ::remove-rev (:rev ticket-rev))))
    (update-frontmatter! ticket-id {:status status :assignee assignee})))

(defn ensure-not-shutting-down!
  "Abort `process-card!` when the SIGTERM hook raised the live shutdown flag.
  `run-agent!` only reports the flag as it was when the agent exited; a TERM
  that lands after that (during the review gate, or just before the lane /
  frontmatter / lock commit) must still leave the card untouched for the next
  owner. `:recorded? false` makes the catch branch mark the run interrupted,
  replacing the success / failure summary `run-agent!` already wrote."
  [stage]
  (when @shutdown-requested?
    (throw (ex-info (str "planned workspace shutdown requested " stage)
                    {:type ::planned-shutdown :recorded? false}))))

(defn begin-lifecycle-commit!
  "Atomically re-check the live shutdown flag and enter the commit section of
  `process-card!`. Runs under `lifecycle-commit-lock`, the monitor the hook
  takes to raise the flag, so a TERM either arrives before the check (run is
  recorded as interrupted, nothing committed) or after it (the whole commit
  runs and the hook waits for it in `await-in-flight-finalization!`). Returns
  only after `committing-cards` was incremented; the caller decrements it."
  []
  (locking lifecycle-commit-lock
    (ensure-not-shutting-down! "before lifecycle commit")
    (swap! committing-cards inc)))

;; A newer helper update (board_rev) that reached this replica during the run
;; wins over the old run's final transition. A localllm docs write already
;; applied keeps its journaled transition, and an unreadable state falls back
;; to the normal transition.
(defn superseded-revision [ticket-id start-rev]
  (try
    (let [ticket-rev (:board_rev (ticket-frontmatter ticket-id))
          card (when (fs/exists? (board-path))
                 (first (filter #(= ticket-id (:ticket-id %)) (parse-board-cards (vec (read-lines (board-path)))))))
          cr (card-rev card)]
      (let [external? #(and (not= % start-rev) (not (contains? (or (some-> *run-revisions* deref) #{}) %)))
            ticket-changed? (external? ticket-rev)
            card-changed? (and cr (external? cr))]
        (when (or ticket-changed? card-changed?)
          {:rev (if ticket-changed? ticket-rev cr) :consistent? (= ticket-rev cr)})))
    (catch Exception e
      (log! (str "superseded check failed for " ticket-id ": " (.getMessage e)))
      nil)))

;; ---------------------------------------------------------------------------
;; BOXP-826: who gets the ticket after a run (spec
;; Projects/task-board-assignment-integrity/spec.md 「run 終了時の担当引き継ぎ」).
;; The runner cannot tell who rewrote a ticket without a new revision (the
;; Owner in Obsidian or the worker process itself), so such a change reaches a
;; new worker only when the Owner named that worker as the handoff target in
;; an approval in Conditions. Otherwise nobody is started (Blocked / boxp), and
;; the start assignee is never written back.

;; The helpers a worker of this container calls (its prompt names them). Each
;; must refuse an assignee change of the run ticket in every command that
;; changes the assignee (update and request-codex): the marker counts the
;; definition and its two uses. A missing or unreadable helper is unguarded
;; (fail-closed); CODEX_TASK_BOARD_WORKER_HELPERS (colon-separated) overrides
;; the paths.
(def worker-helper-guard-marker "refuse-own-handoff!")

(defn getenv-helpers [] (System/getenv "CODEX_TASK_BOARD_WORKER_HELPERS"))

(defn worker-helper-paths []
  (let [v (getenv-helpers)]
    (if (str/blank? v)
      (let [home (System/getProperty "user.home")]
        [(str home "/.claude/skills/obsidian-task-board/bin/task-board.bb")
         (str home "/.codex/skills/obsidian-task-board/bin/task-board.bb")])
      (remove str/blank? (str/split v #":")))))

(defn worker-helpers-guarded? []
  (try
    ;; No path left to check (e.g. `CODEX_TASK_BOARD_WORKER_HELPERS=:`) checks
    ;; nothing: unguarded, never vacuously guarded (spec (z)).
    (let [paths (worker-helper-paths)]
      (boolean
       (and (seq paths)
            (every? (fn [p] (and (fs/exists? p)
                                 (>= (count (re-seq (re-pattern (java.util.regex.Pattern/quote worker-helper-guard-marker)) (slurp (str p)))) 3)))
                    paths))))
    (catch Exception e
      (log! (str "worker helper guard check failed: " (.getMessage e)))
      false)))

(defn valid-end-assignee? [assignee]
  (or (supported-assignee? assignee) (= "boxp" assignee)))

(defn handoff-markers
  "The distinct values of the `TASK_BOARD_HANDOFF:` lines of a final message,
  as written (a value that is not one runnable name is refused later). An
  empty line is the value \"\", so it is refused by H3 instead of vanishing
  (codex review of arch#16000)."
  [text]
  (->> (re-seq #"(?m)^[ \t]*TASK_BOARD_HANDOFF:[ \t]*([^\r\n]*?)[ \t]*$" (or text ""))
       (map second)
       distinct
       vec))

(defn handoff-name-label
  "How an assignee value from a final message or a hand-edited ticket is shown
  in Notes, summaries and notifications: the name itself only when it is one
  the runner knows (a supported assignee or boxp), otherwise `<不正な値>`. An
  allowlist, not a character check: any other text (a token, a URL) is never
  copied into the shared ticket (fail-closed; codex review of arch#16000)."
  [v]
  (if (and (string? v) (valid-end-assignee? v)) v "<不正な値>"))

(defn handoff-reason-marker
  "The text of the last `TASK_BOARD_HANDOFF_REASON:` line, or nil."
  [text]
  (some-> (last (re-seq #"(?m)^[ \t]*TASK_BOARD_HANDOFF_REASON:[ \t]*([^\r\n]*?)[ \t]*$" (or text "")))
          second))

(defn run-handoff-request
  "Spec (ab): the HANDOFF lines of run `run-id` read again from its final
  message, for a judgement remade without the normal end (the exception path,
  the resume check). The final message is the run's durable output: a refusal
  decided at the end whose Blocked plan could not be saved is decided again
  from it, never lost by judging with no HANDOFF (codex review of arch#16000).
  No final message is no request. A final message that exists but cannot be
  read throws (the caller keeps the record and does not start)."
  [ticket-id run-id]
  (let [path (fs/path (run-dir ticket-id run-id) "last-message.md")]
    (if (fs/exists? path)
      (let [;; Deterministic black-box failure hook; unset in deployment.
            _ (when (= "true" (System/getenv "CODEX_TASK_BOARD_TEST_FAIL_HANDOFF_REREAD"))
                (throw (ex-info "forced final message read failure" {})))
            text (slurp (str path))]
        {:handoffs (handoff-markers text) :handoff-reason (handoff-reason-marker text)})
      {:handoffs []})))

(def handoff-reason-categories ["利用枠" "得意分野" "本人の依頼"])

(defn handoff-reason-text
  "The worker's handoff reason as it is copied into the shared Notes, the run
  summary, the chain record and the receiver's prompt: one of the fixed
  categories the reason starts with, else `区分なし`. Free text is never copied,
  since no filter can tell a credential written in plain Japanese from prose
  (fail-closed; codex review of arch#16000). The full text stays in the run's
  final message."
  [reason]
  (or (second (re-find (re-pattern (str "^(" (str/join "|" handoff-reason-categories) ")(?:[:：、]|$)"))
                       (str/trim (str reason))))
      "区分なし"))

(defn handoff-target?
  "H3: a runner-startable assignee other than the localllm workers (they have
  the docs-only flow). CODEX_TASK_BOARD_HANDOFF_TARGETS (comma-separated) can
  only narrow this list."
  ([assignee] (handoff-target? assignee (System/getenv "CODEX_TASK_BOARD_HANDOFF_TARGETS")))
  ([assignee targets]
   (and (string? assignee)
        (supported-assignee? assignee)
        (not (localllm-assignee? assignee))
        (not= localllm-coder-assignee assignee)
        (let [allowed (cond (set? targets) targets
                            (str/blank? targets) nil
                            :else (set (remove str/blank? (map str/trim (str/split targets #",")))))]
          (or (nil? allowed) (contains? allowed assignee))))))

(defn handoff-owner-rules
  "H4 from Conditions: {:forbid? :narrow :unreadable?}. `引き継ぎ不可` in any line in
  force forbids; `引き継ぎ先: <name>` in a line that is not an approval in force narrows to
  that name (any source, also written by hand: it can only narrow). Another line that is
  not in item form and mentions 引き継ぎ refuses (fail-closed). A limit a direct edit
  removed is kept to until the Owner path cancels it (Projects/task-board-conditions
  rule 8). The Owner's approved targets are `handoff-basis`."
  [text]
  (if-not @todo-module-loaded?
    {:forbid? false :narrow [] :unreadable? (boolean (re-find #"引き継ぎ" (or text "")))}
    (let [in-force? (resolve 'task-board-todos/approval-in-force?)
          words #(str (:text %) " " (str/join " " (:children %)))
          standing (remove #(= :cancelled (:kind %)) ((resolve 'task-board-todos/parse-conditions) text))
          lifted ((resolve 'task-board-todos/lifted-limits) text)
          limits (concat standing (filter :text lifted))
          target #(second (re-find #"引き継ぎ先[:：][ \t]*([A-Za-z0-9._@-]+)" (words %)))
          forbids? #(re-find #"引き継ぎ不可" (words %))]
      {:forbid? (boolean (some forbids? limits))
       :narrow (vec (distinct (keep #(when-not (and (= :approval (:kind %))
                                                    ;; An approval that was changed or removed is no limit.
                                                    (or (in-force? text %) (not-any? #{%} standing)))
                                       (target %))
                                    limits)))
       :unreadable? (boolean (or (some #(nil? (:text %)) lifted)
                                 (some #(and (= :plain (:kind %)) (re-find #"引き継ぎ" (words %))
                                             (not (forbids? %)) (not (target %)))
                                       limits)))})))

;; BOXP-950 (spec 「遷移記録の一本化」 T1): one transition record per ticket
;; under the runner root (a worker process cannot write there) holds the start
;; record (:run), the committed target of a transition (:apply) and the handoff
;; chain (:chain). Every write replaces the whole record at once (temporary file
;; and atomic rename), so a stop leaves the old or the new record, never one
;; part of a transition without the other (codex review 12-16 of arch#16000).
(defn transition-record-path [ticket-id]
  (fs/path (root) "transitions" (str ticket-id ".edn")))

(defn- valid-transition-record? [v]
  (and (map? v)
       (or (nil? (:run v)) (and (map? (:run v)) (string? (:run-id (:run v)))))
       (or (nil? (:apply v)) (map? (:apply v)))
       (or (nil? (:chain v)) (and (map? (:chain v)) (vector? (:entries (:chain v)))))))

(defn read-transition-record
  "{} when there is none. A record that exists but cannot be read is
  {:unreadable? true}, never {}: treating it as empty would start a run without
  the resume check or count the chain from 0 (fail-closed, spec T8)."
  [ticket-id]
  (try (let [p (transition-record-path ticket-id)]
         (if (fs/exists? p)
           (let [v (edn/read-string (slurp (str p)))]
             (if (valid-transition-record? v) v {:unreadable? true}))
           {}))
       (catch Exception _ {:unreadable? true})))

(defn write-transition-record!
  "Replace the record in one step. An empty record removes the file."
  [ticket-id record]
  (test-halt-point! "transition-record")
  (let [path (transition-record-path ticket-id)
        record (cond-> (into {} (remove (comp nil? val)) (select-keys record [:run :apply :chain]))
                 (empty? (get-in record [:chain :entries])) (dissoc :chain))]
    (fs/create-dirs (fs/parent path))
    (if (empty? record)
      (fs/delete-if-exists path)
      (let [tmp (fs/path (fs/parent path) (str "." ticket-id "-" (random-uuid) ".tmp"))]
        (spit (str tmp) (str (pr-str record) "\n"))
        (fs/move tmp path {:replace-existing true :atomic-move true})))))

(defn update-transition-record!
  "Read the record, change it with `f` and write it back as one replacement
  (no write when nothing changed). An unreadable record is never overwritten:
  this throws instead. Returns the new record."
  [ticket-id f]
  (let [rec (read-transition-record ticket-id)]
    (when (:unreadable? rec)
      (throw (ex-info (str "the transition record of " ticket-id " cannot be read; it is not overwritten") {})))
    (let [new (f rec)]
      (when (not= new rec)
        (write-transition-record! ticket-id new))
      new)))

(defn transition-pending?
  "Spec T7/T8: the record still holds a start record or a committed target, or
  cannot be read."
  [ticket-id]
  (let [rec (read-transition-record ticket-id)]
    (boolean (or (:unreadable? rec) (:run rec) (:apply rec)))))

;; H5: the handoffs made by the runner since the Owner's last assignment (the
;; :chain of the transition record).
(defn read-handoff-chain
  "The chain {:entries :basis-ids} (nil without one), {:unreadable? true} when
  the record cannot be read."
  [ticket-id]
  (let [rec (read-transition-record ticket-id)]
    (if (:unreadable? rec) {:unreadable? true} (:chain rec))))

(defn handoff-chain-restarted?
  "The Owner assigned `start` (it is not the last handoff target). Never true
  for an unreadable record, nor for the assignee a committed handoff left on
  both sides when the Owner's newer update copied it (:continue-for, spec T4:
  the runner cannot tell that copy from an assignment, so the chain goes on)."
  [record start _basis-ids]
  (boolean (and record (not (:unreadable? record))
                (seq (:entries record))
                (not= start (:to (peek (:entries record))))
                (not= start (:continue-for record)))))

(defn handoff-approval-renewed?
  "The Owner approved a 引き継ぎ先 after the last handoff was committed: the
  approval ids read for that commit are kept with the chain in the same write
  (spec T5), so an id not among them came later."
  [record basis-ids]
  (boolean (and record (not (:unreadable? record)) basis-ids
                (seq (remove (set (:basis-ids record)) basis-ids)))))

(defn counted-handoff-entries
  "Entries that still count toward H5. The Owner's assignment of another
  assignee or a new Owner approval starts the chain again (spec T5). nil for an
  unreadable record."
  [record start basis-ids]
  (cond
    (nil? record) []
    (:unreadable? record) nil
    (handoff-chain-restarted? record start basis-ids) []
    (handoff-approval-renewed? record basis-ids) []
    :else (vec (:entries record))))

(defn effective-handoff-chain
  "Chain length that still counts (`counted-handoff-entries`). An unreadable
  record counts as unlimited. An approved rev-less change (table row 3)
  continues the chain without counting: the runner cannot tell it from the
  worker's own edit, so it must not start the chain again (TLC counterexample,
  BOXP-918)."
  [record start basis-ids]
  (if-let [entries (counted-handoff-entries record start basis-ids)]
    (count (remove :direct? entries))
    Long/MAX_VALUE))

(defn chain-after-start
  "Spec T5: the chain as the start of `start`'s run leaves it (written with the
  start record). nil `basis-ids` (the approvals could not be read) never starts
  it again (safe side)."
  [chain start basis-ids]
  (when (seq (counted-handoff-entries chain start basis-ids))
    chain))
