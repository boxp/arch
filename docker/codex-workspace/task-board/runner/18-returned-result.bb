;; BOXP-1553 (spec Projects/task-board-assignment-integrity/spec.md R1-R5 in the
;; vault): a run that returned a final result and was cut before the Board took it.
;; The next runner gives the kept final message to the usual end of a run, under the
;; same run id and without an agent. Finished work is still never run again
;; (BOXP-847 D3): what cannot be decided stays held and the Owner is told once.

(def returned-result-max-attempts 3)
(def returned-result-actions #{:implement :review-fix :blocked-retry})

(defn- last-typed-event
  "The last JSON event of `types` in an events.jsonl, or nil."
  [path types]
  (when (fs/exists? path)
    (with-open [reader (io/reader (str path))]
      (reduce (fn [last-event line]
                (let [e (when (str/starts-with? (str/triml line) "{")
                          (try (json/parse-string line true) (catch Exception _ nil)))]
                  (if (and (map? e) (types (:type e))) e last-event)))
              nil (line-seq reader)))))

(defn returned-output-problem
  "R1: why the kept output does not show that `agent` finished with `message`, or nil."
  [ticket-id run-id agent summary message]
  (let [dir (run-dir ticket-id run-id)
        events (fs/path dir "events.jsonl")
        exit (get-in summary [:shutdown :agent-exit-code])
        codex? (some? (parse-codex-assignee agent))]
    (cond
      ;; 143 / 137: stopped by the shutdown's TERM / KILL after the output was complete.
      (not (contains? #{nil 0 143 137} exit)) "担当の process が失敗で終わっている"
      (= "mismatch" (get-in summary [:claude-effort :verdict])) "指定した effort で動いていない"
      (and codex? (:requested (astra-effort-plan agent (:text (read-ticket ticket-id))))
           (or (fs/exists? (fs/path dir "astra-denied")) (not (fs/exists? (fs/path dir "astra-confirmed")))))
      "指定した effort の確認が残っていない"
      (and (delegation-required? agent) (= "done" (result-marker message))
           (not (delegation-verified? (str (fs/path dir "delegation.json")))))
      "必須の委任を確認できない"
      codex?
      (when-not (= "turn.completed" (:type (last-typed-event events #{"turn.started" "turn.completed" "turn.failed" "item.started" "item.updated" "item.completed"})))
        "最終出力が最後まで残っていない")
      (claude-assignee? agent)
      (let [e (last-typed-event events #{"assistant" "user" "result"})]
        (when-not (and (= "result" (:type e)) (= "success" (:subtype e)) (not (:is_error e)) (= (:result e) message))
          "最終出力が最後まで残っていない"))
      :else "この担当の結果は続きの対象外")))

(defn result-returned-at [ticket-id run-id]
  (let [path (fs/path (run-dir ticket-id run-id) "last-message.md")]
    (when (fs/exists? path) (.toInstant (fs/last-modified-time path)))))

(defn returned-result-step
  "R1 for the In Progress card of a held run: {:step :apply ...} (finish it without an
  agent), {:step :check} (the resume check has something to settle first), {:step :wait}
  (one side of an update has not arrived) or {:step :hold :reason}."
  [ticket-id run-id]
  (let [dir (run-dir ticket-id run-id)
        summary (read-edn-file (fs/path dir "summary.edn") {})
        {start-run :run-id :keys [agent start-rev unreadable?] :as record} (read-assignment-run ticket-id)
        wait (get (with-recheck-lock read-rechecks) ticket-id)
        cards (board-cards-of ticket-id)
        card (first cards)
        fm (ticket-frontmatter ticket-id)
        action (or (:action summary) (get-in summary [:previous-lock :action]))
        message-path (fs/path dir "last-message.md")
        hold (fn [reason] {:step :hold :reason reason})]
    (cond
      (not= :interrupted (:status summary)) (hold "盤の遷移ができなかった（D2）")
      (and (= run-id (:run-id wait)) (wait-valid? wait)) {:step :wait}
      unreadable? (hold "遷移記録を読めない")
      (not= run-id start-run) (hold "この run の開始記録が残っていない（反映済みか、判定済み）")
      (:apply record) {:step :check}
      (not= 1 (count cards)) {:step :wait}
      (resume-revision-pending? card fm start-rev) {:step :wait}
      ;; The Owner's update, or an assignee changed by hand: judged by the resume check.
      (not (and (= agent (:assignee fm) (attr-value (:line card) "assignee"))
                (= (or start-rev "") (or (:board_rev fm) ""))
                (contains? #{nil start-rev} (card-rev card))))
      {:step :check}
      (not (returned-result-actions action)) (hold "この種類の run は続きの対象外")
      (>= (get-in summary [:returned-result :attempts] 0) returned-result-max-attempts)
      (hold (str "反映の続きが " returned-result-max-attempts " 回とも途中で切れた"))
      (not (fs/exists? message-path)) (hold "最終出力が残っていない")
      :else
      (let [message (slurp (str message-path))]
        (if-let [problem (returned-output-problem ticket-id run-id agent summary message)]
          (hold problem)
          {:step :apply :run-id run-id :agent agent :start-rev start-rev :action action
           :result (result-marker message) :message message
           ;; A wait is judged at the time the result was returned (R2).
           :returned-at (result-returned-at ticket-id run-id)})))))

(defn returned-result-current?
  "Read again under the ticket lock: R1 still gives the same plan."
  [ticket-id plan]
  (= plan (returned-result-step ticket-id (:run-id plan))))

(defn begin-returned-result!
  "R2, R5: count the attempt before anything is written, and say so once in Notes."
  [ticket-id {:keys [run-id result]}]
  (let [summary (read-edn-file (fs/path (run-dir ticket-id run-id) "summary.edn") {})]
    (mark-run! ticket-id run-id :interrupted
               (assoc (dissoc summary :status :updated-at)
                      :returned-result {:attempts (inc (get-in summary [:returned-result :attempts] 0)) :at (now-str)}))
    (append-note-once! ticket-id (str "結果の反映の続き: run " run-id)
                       (str "結果の反映の続き: run " run-id " は結果 " result " を返した後、盤へ反映する前に中断した。"
                            "AI は動かさず、残った結果を普段の終了処理で反映する。"))
    (log! (str "applying the returned result " result " of " ticket-id " run " run-id " without an agent"))))

(defn returned-agent-run
  "What `run-agent!` would have returned, from the kept output; the same provisional summary."
  [ticket-id {:keys [run-id agent action result message]} lane]
  (mark-run! ticket-id run-id :succeeded
             (cond-> {:action action :agent agent :lane lane :exit-code 0 :idle-timeout? false :result result :finished-at (now-str)}
               (progress-marker message) (assoc :progress (progress-marker message))))
  {:exit 0 :result result :run-id run-id :dir (str (run-dir ticket-id run-id)) :last-message message
   :idle-timeout? false :shutdown? false})

;; ---- R3: what is written after the card and the ticket

(defn finish-note-marker [run-id] (str "Codex task-board run " run-id " finished with result"))

(defn done-copies
  "The copies of a Done besides the card and the ticket, kept with its target."
  [{:keys [run-id agent action status exit review-gate message]}]
  {:summary {:status :succeeded :result "done"}
   :note-marker (finish-note-marker run-id)
   :note (str (final-note run-id "done" "done" message review-gate false)
              (when-let [progress (progress-marker message)] (str " 進展記録: " progress)))
   :event [status "done" "done"]
   :ai-ops {:agent agent :action action :from (ai-ops-run-lane status) :to "done" :status "succeeded"
            :fields {:result "done" :exit_code exit :idle_timeout false}}})

(defn returned-block-target
  "The Blocked target of a result the agent returned, committed before it is written."
  [ticket-id {:keys [run-id agent action status exit result review-gate message revisions]}]
  (let [category (blocker-category result exit review-gate nil)
        reason (run-blocker-reason ticket-id run-id result exit review-gate nil)
        rev (new-rev)]
    (merge revisions
           {:kind :blocked :rev rev :status "blocked" :assignee "boxp" :event-from status
            :blocked-summary {:result result :blocker-category category :blocker-reason reason
                              :wait-reason (wait-reason-marker message)}
            :note-marker (str "Blocked transition recorded: ticket=" ticket-id "; run=" run-id
                              "; transition-id=" ticket-id "/" run-id ";")
            :note (blocker-note ticket-id run-id action category reason)
            :copies (cond-> {:ai-ops {:agent agent :action action :from (ai-ops-run-lane status) :to "blocked" :status "blocked"
                                      :fields {:result result :exit_code exit}}}
                      ;; The same condition as in `block-ticket!`.
                      (and (supported-assignee? agent) (= "agent-reported-blocked" category))
                      (assoc :recheck {:assignee agent :rev rev :message message}))})))

(defn finish-result-copies!
  "Write the `:copies` of a committed target, each once. Called before the record is finished."
  [ticket-id run-id {:keys [summary note-marker note event ai-ops recheck]}]
  (when-let [{:keys [assignee rev message]} recheck]
    (reserve-agent-recheck! ticket-id run-id assignee rev message (result-returned-at ticket-id run-id)))
  (when note (append-note-once! ticket-id note-marker note))
  (when-let [[from to result] event] (record-task-board-event-strict! ticket-id run-id from to result))
  (when-let [{:keys [agent action from to status fields]} ai-ops]
    (record-ai-ops-finish! ticket-id run-id agent action from to status fields))
  (when summary
    (let [old (read-edn-file (fs/path (run-dir ticket-id run-id) "summary.edn") {})]
      (mark-run! ticket-id run-id (:status summary)
                 (merge (dissoc old :status :updated-at :reason) {:finished-at (now-str)} (dissoc summary :status))))))

(defn settle-applied-wait!
  "R3: the wait record of this run is the committed target of a `waiting` result. Once the
  sweep moved the card, the note and the summary the cut end still owed are written."
  [ticket-id run-id]
  (let [wait (get (with-recheck-lock read-rechecks) ticket-id)]
    (when (and (= run-id (:run-id wait)) (wait-record? wait) (not (:reserve wait)))
      (let [dir (run-dir ticket-id run-id)
            message (slurp (str (fs/path dir "last-message.md")))
            old (read-edn-file (fs/path dir "summary.edn") {})]
        (append-note-once! ticket-id (finish-note-marker run-id)
                           (str (final-note run-id "waiting" "waiting" message {:ok? true} false)
                                " 待機記録 " (:id wait) "（" (wait-summary wait) "）。"
                                (when-let [progress (progress-marker message)] (str " 進展記録: " progress))))
        (when (= :fallback (:source wait)) (record-fallback-waiting-event! ticket-id run-id "in-progress"))
        (record-ai-ops-finish! ticket-id run-id (:resume-assignee wait) (or (:action old) (get-in old [:previous-lock :action]))
                               "in-progress" "waiting" "waiting" {:result "waiting"})
        (mark-run! ticket-id run-id :waiting
                   (merge (dissoc old :status :updated-at :reason)
                          {:result "waiting" :wait (select-keys wait [:id :conditions :deadline :source :chain]) :finished-at (now-str)}))
        true))))

;; ---- R4

(defn record-result-hold-event!
  "The one Owner event of a held result."
  [ticket-id run-id]
  (when (= "true" (env "CODEX_TASK_BOARD_EVENTS_ENABLED" "true"))
    (when-not @events-module-loaded? (throw (ex-info "event outbox module unavailable" {})))
    ((resolve 'task-board-events/record-event!)
     {:event-id (str ticket-id "-" run-id "-result-held-blocked") :ticket-id ticket-id :run-id nil
      :from-status "in-progress" :to-status "blocked" :result "blocked" :source "task-board-runner"})))

(defn note-held-result!
  "Tell the Owner once, then leave the note: the note says that it was told."
  [ticket-id run-id reason]
  (let [marker (str "結果返却済みの保留: run " run-id)]
    (when-not (str/includes? (slurp (str (ticket-path ticket-id))) marker)
      (record-result-hold-event! ticket-id run-id)
      (append-note-once! ticket-id marker
                         (str marker " は最新の run で、結果を返し終えているため、In Progress からは再実行しない。"
                              "反映の続きもしない（理由: " reason "）。本人へ 1 度知らせた。"
                              "受入なら Done、やり直しなら Ready（再依頼）へ Owner / helper で移す。")))))
