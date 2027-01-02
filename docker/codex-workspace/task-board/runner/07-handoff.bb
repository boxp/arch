
(defn committed-chain-length
  "Spec T5: the chain length a run's end (and the resume check of that run)
  counts: the chain as the run's start left it, never counted again with the
  approvals read now. An approval the Owner added during the run starts the
  chain again only at the next start (codex review of arch#16048). An
  unreadable record counts as unlimited."
  [record]
  (cond
    (nil? record) 0
    (:unreadable? record) Long/MAX_VALUE
    :else (count (remove :direct? (:entries record)))))

(defn chain-basis-ids
  "The approval ids kept with a chain entry: the ones read under the ticket
  lock the commit is made in (spec T5, codex review of arch#16048). Without
  them the ids the judgement read."
  [t]
  (vec (sort (:basis-ids t))))

(defn chain-with-entry
  "The chain with a committed handoff's entry, idempotent per run (a repeated
  commit after a partial failure adds nothing). `basis-ids` are the approvals
  read under the commit's lock: an approval that came before the commit is
  among them and counts with the entries (spec T5 example 7, the safe side),
  never erasing this entry at the next start."
  [chain entry basis-ids]
  (let [entries (vec (:entries chain))]
    (if (some #(= (:run entry) (:run %)) entries)
      chain
      {:entries (conj entries entry) :basis-ids (vec (sort basis-ids))})))

(defn owner-refuses-target?
  "H4: what the Owner wrote in Conditions (`handoff-owner-rules`, `handoff-basis`)
  does not allow a handoff to `to`."
  [{:keys [forbid? unreadable? narrow]} basis to]
  (boolean (or forbid? unreadable?
               (and (seq basis) (not (contains? basis to)))
               (and (seq narrow) (not (every? #(= to %) narrow))))))

(defn handoff-decision
  "H1-H8 for a worker's own handoff request (B = A, no external revision: H7).
  Every failed rule is listed, in order, under :rules."
  [{:keys [start handoffs handoff-reason continue-ready? basis owner chain limit
           review-pending? quota-hold? targets]}]
  (let [hs (vec (distinct (remove #(= start %) handoffs)))
        h (first hs)
        limit (long (or limit 2))
        chain (long (or chain 0))
        rules (cond-> []
                (or (> (count (distinct handoffs)) 1) (str/blank? handoff-reason)) (conj "H1")
                (not continue-ready?) (conj "H2")
                (not (if (some? targets) (handoff-target? h targets) (handoff-target? h))) (conj "H3")
                (owner-refuses-target? owner basis h) (conj "H4")
                (>= chain limit) (conj "H5")
                review-pending? (conj "H6")
                (and quota-hold? (quota-hold? h)) (conj "H8"))]
    (cond
      (empty? hs) {:kind :normal}
      (seq rules) {:kind :handoff-refused :to (str/join "," (map handoff-name-label hs)) :rules rules}
      :else (cond-> {:kind :handoff :to h :chain (inc chain) :reason handoff-reason}
              (get basis h) (assoc :basis (get basis h))))))

(def handoff-rule-labels
  {"H1" "形式（引き継ぎ先が1つで理由がある）"
   "H2" "結果が gate 通過済みの continue（TODO の未受領なし）"
   "H3" "引き継ぎ先が起動できる担当（localllm 系以外）"
   "H4" "本人指定（Conditions の引き継ぎ不可・引き継ぎ先）"
   "H5" "移譲連鎖の上限"
   "H6" "未受領の停滞レビューが無い"
   "H8" "引き継ぎ先の利用枠が拒否中でない"})

(defn handoff-basis
  "Target name -> CD id for every Owner approval in Conditions whose text names
  `引き継ぎ先: <name>`. Only an 【承認】 in force (`approval-in-force?`: registered by the
  Owner path and unchanged since) counts; TODO items never do."
  [text]
  (if-not @todo-module-loaded?
    {}
    (let [in-force? (resolve 'task-board-todos/approval-in-force?)
          approvals (for [c (reverse ((resolve 'task-board-todos/parse-conditions) text))
                          :when (in-force? text c)
                          :let [[_ target] (re-find #"引き継ぎ先[:：][ \t]*([A-Za-z0-9._@-]+)" (:text c))]
                          :when target]
                      [target (:id c)])]
      ;; Every approval id is kept (metadata :ids): a new approval of a
      ;; target that already had one starts the chain again (H5; codex
      ;; review of arch#16000).
      (with-meta (into {} approvals) {:ids (set (map second approvals))}))))

(defn basis-ids
  "Every CD id of the Owner approvals behind `basis` (the map keeps one id per
  target)."
  [basis]
  (or (:ids (meta basis)) (set (vals basis))))

(defn assignment-transition
  "The spec table. :start A, :end B (ticket assignee re-read at the end),
  :external? (a newer revision than the run's own), :rev-assignee C (the card
  assignee written with that revision, nil when the card and ticket revisions
  differ), :handoffs H values, :continue-ready? (continue whose gate passed),
  :basis target -> CD id. Returns {:kind :to :basis}."
  [{:keys [start end external? rev-assignee basis unguarded?] :as m}]
  (let [end (when-not (str/blank? end) end)]
    (if external?
      (let [b (or end rev-assignee start)
            c (or rev-assignee b)]
        (cond
          (not= b c) {:kind :unapproved :to b}
          (not (valid-end-assignee? b)) {:kind :invalid :to b}
          ;; A worker helper without the own-ticket refusal can write a new
          ;; revision itself, so a revision alone does not show the Owner
          ;; made the change: only an Owner-named target starts (boxp starts
          ;; nobody, so it needs no basis).
          (and unguarded? (not= b start) (supported-assignee? b) (not (get basis b))) {:kind :unapproved :to b :unguarded? true}
          :else {:kind :superseded}))
      (if (and end (not= end start))
        (cond
          (not (valid-end-assignee? end)) {:kind :invalid :to end}
          (and (supported-assignee? end) (get basis end)) {:kind :handoff :to end :basis (get basis end) :direct? true}
          :else {:kind :unapproved :to end})
        (handoff-decision m)))))

(defn handoff-todo-clear?
  "H2: nothing of the ticket's latest revision is unreceived (the check a blocked
  result passes; open work does not stop a handoff). A run without a recorded
  start revision has no TODO gate; a ticket that cannot be read is not clear."
  [start-todo view]
  (cond
    (nil? start-todo) true
    (nil? view) false
    :else (not (:hold? ((resolve 'task-board-todos/gate-decision)
                        {:view view :start-rev (:rev start-todo) :result "blocked"})))))

(declare read-assignment-run)

(defn end-assignment-transition
  "`assignment-transition` on the ticket and card as they are now (called
  inside the lifecycle commit's ticket guard). `revision` is the result of
  `superseded-revision`. An unreadable state is :unchecked (fail-closed: the
  caller neither continues nor supersedes on it)."
  [ticket-id start-assignee revision {:keys [handoffs handoff-reason continue-ready? seen]}]
  (try
    (let [;; The revisions a plan made from this judgement may overwrite. Read
          ;; by the caller before `revision`, so an update in between is
          ;; either judged or refused at the write.
          seen (or seen (resume-revisions ticket-id))
          text (slurp (str (ticket-path ticket-id)))
          basis (handoff-basis text)
          ;; BOXP-918: the inputs of H4-H8 are read only for a real request.
          request? (seq (remove #(= start-assignee %) handoffs))
          candidate (first (remove #(= start-assignee %) handoffs))
          fm (ticket-frontmatter ticket-id)
          cards (when (fs/exists? (board-path))
                  (filter #(= ticket-id (:ticket-id %)) (parse-board-cards (vec (read-lines (board-path))))))
          card (when (= 1 (count cards)) (first cards))
          cr (card-rev card)
          t (assignment-transition
             {:start start-assignee
              :end (:assignee fm)
              :external? (boolean revision)
              :rev-assignee (when (and revision card (not (str/blank? cr)) (= cr (:board_rev fm)))
                              (attr-value (:line card) "assignee"))
              :handoffs (vec handoffs)
              :handoff-reason handoff-reason
              :continue-ready? (boolean continue-ready?)
              :basis basis
              :owner (when request? (handoff-owner-rules text))
              :chain (when request? (committed-chain-length (read-handoff-chain ticket-id)))
              :limit (handoff-limit)
              :review-pending? (when request?
                                 (boolean (some #(or (stagnation-review-open? %)
                                                     (and (= "done" (:status %)) (not (stagnation-review-received? text (:id %)))))
                                                (stagnation-reviews-for ticket-id))))
              :quota-hold? (when request?
                             (let [hold? (= :hold (:decision (provider-quota-status candidate)))]
                               #(and hold? (= candidate %))))
              :unguarded? (not (and (true? (:helper-guarded? (read-assignment-run ticket-id)))
                                    (worker-helpers-guarded?)))})]
      (assoc t :seen seen :revision revision :from start-assignee :card-status (:status card) :end (:assignee fm)
             :basis-ids (basis-ids basis)))
    (catch Exception e
      (log! (str "assignment transition check failed for " ticket-id ": " (.getMessage e)))
      {:kind :unchecked :revision revision})))

(defn assignment-block-note [{:keys [kind from to rules unguarded?]}]
  ;; `to` can come from the final message: never copy it unless it is a name.
  (let [safe #(if (string? %) (str/join "," (map handoff-name-label (str/split % #"," -1))) "<不正な値>")
        from (safe from) to (safe to)
        kind (if (and (= :unapproved kind) unguarded?) :unapproved-unguarded kind)]
  (case kind
    :unapproved-unguarded (str "run 中に担当変更 " from " → " to " を検出。worker の helper に自票の担当変更の拒否が無い（未配備）ため、新しい rev が付いていても Owner の更新と区別できない。"
                               "Owner の引き継ぎ先の明示（Conditions の【承認】「引き継ぎ先: " to "」）が無いので " from " にも " to " にも渡さない。Owner が担当を確認して再割当てする。")
    :invalid (str "無効な担当 " to "（直前 " from "）。旧担当にも戻さず、誰も起動しない。Owner が有効な担当を割り当てるまで Blocked。")
    :unapproved (str "run 中に rev を伴わない担当変更 " from " → " to " を検出。Owner の引き継ぎ先の明示（Conditions の【承認】「引き継ぎ先: " to "」）が無い、"
                     "または Owner の更新の後の変更のため、" from " にも " to " にも渡さない。担当を変えるなら Owner 経路の helper で再割当てする。")
    :handoff-refused (str "移譲の拒否: TASK_BOARD_HANDOFF: " to " を受けない（満たさない規則: "
                          (str/join "、" (map #(str % " " (handoff-rule-labels %)) rules))
                          "）。担当は自分では続けないと判断しているため " from " にも戻さず、引き継ぎ先にも渡さない。Owner が担当を決める。")
    :docs-assignee-changed (str "localllm の文書更新を適用した run の間に担当が " from " → " to " に変わった。文書更新の遷移と引き継ぎは両立しないため、"
                                from " にも " to " にも渡さず Blocked。Owner が担当を確認して再割当てする。")
    nil)))

(defn docs-applied-transition
  "A localllm docs write already applied keeps its journaled transition, so a
  newer revision does not supersede it and no handoff is made. An assignee
  that differs from the start one is still never overwritten with it: the run
  ends Blocked / boxp instead (codex review of arch#15920)."
  [start t]
  (case (:kind t)
    :superseded (if (= (:end t) start) {:kind :normal}
                    {:kind :docs-assignee-changed :from start :to (:end t) :seen (:seen t)})
    :handoff {:kind :docs-assignee-changed :from start :to (:to t) :seen (:seen t)}
    t))

;; BOXP-826 (spec: 再開時の確認): the start assignee and revision of the run that
;; holds the ticket lock, the :run of the transition record (BOXP-950 T1).
;; Removed when the run releases its lock; a run that was interrupted (planned
;; shutdown, crash) leaves it for the next lock owner.
(defn read-assignment-run
  "The start record with its committed target (:apply), nil when there is none.
  A record that exists but cannot be read is {:unreadable? true}, never nil:
  treating it as absent would start a run without the resume check
  (fail-closed)."
  [ticket-id]
  (let [rec (read-transition-record ticket-id)]
    (cond
      (:unreadable? rec) {:unreadable? true}
      (:run rec) (cond-> (:run rec) (:apply rec) (assoc :apply (:apply rec)))
      :else nil)))

(defn save-assignment-run!
  "Write the start record and its :apply (the chain is kept)."
  [ticket-id record]
  (update-transition-record! ticket-id #(assoc % :run (dissoc record :apply) :apply (:apply record))))

(defn write-assignment-run!
  "Returns true once the start record is durable. A run must not start without
  it: an interruption would leave nothing for the resume check (fail-closed,
  codex review of arch#15920). The chain is started again in the same write
  when the Owner assigned another assignee or approved a new target (spec T5)."
  [ticket-id run-id agent start-rev basis-ids]
  (try
    (update-transition-record!
     ticket-id
     (fn [rec]
       (assoc rec
              :run (cond-> {:run-id run-id :agent agent :start-rev start-rev
                             :helper-guarded? (worker-helpers-guarded?)}
                     basis-ids (assoc :basis-ids (vec (sort basis-ids))))
              :apply nil
              :chain (chain-after-start (:chain rec) agent basis-ids))))
    true
    (catch Exception e
      (log! (str "not starting " ticket-id ": could not save the run assignment: " (.getMessage e)))
      false)))

(defn finished-record
  "The record once its run is over: no start record and no target. A committed
  Done also ends the chain in the same write (spec T6)."
  [rec]
  (cond-> (dissoc rec :run :apply)
    (get-in rec [:apply :clear-chain?]) (dissoc :chain)))

(defn finish-run-record!
  "Remove the start record and the target of `run-id` (and the chain after a
  Done) in one write. Throws when the write fails."
  [ticket-id run-id]
  (update-transition-record! ticket-id #(if (= run-id (get-in % [:run :run-id])) (finished-record %) %)))

(defn clear-assignment-run! [ticket-id run-id]
  (try (finish-run-record! ticket-id run-id)
       (catch Exception e
         (log! (str "WARN: could not clear the run assignment of " ticket-id ": " (.getMessage e))))))

(defn commit-transition!
  "Spec T2: the one write that makes a transition happen. The target (:apply)
  and the chain entry it carries (a handoff) go into the record together, with
  the approval ids its judgement read. Throws without a start record of
  `run-id`. Returns the start record with the target."
  [ticket-id run-id target]
  (let [new (update-transition-record!
             ticket-id
             (fn [rec]
               (when (not= run-id (get-in rec [:run :run-id]))
                 (throw (ex-info (str "no start record of run " run-id "; the transition is not committed") {})))
               (cond-> (assoc rec :apply target)
                 (get-in target [:chain :entry])
                 (update :chain chain-with-entry (get-in target [:chain :entry]) (get-in target [:chain :basis-ids])))))]
    (assoc (:run new) :apply (:apply new))))

(defn drop-done-target!
  "Spec T6: on the exception paths (a failed completion is Blocked, a Board
  conflict is settled by the Owner) a Done committed by this run did not
  happen: its target is removed (the chain stays). The same for the Blocked
  target of a returned result (BOXP-1553)."
  [ticket-id run-id]
  (update-transition-record! ticket-id #(if (and (= run-id (get-in % [:run :run-id])) (#{:done :blocked} (get-in % [:apply :kind])))
                                          (dissoc % :apply)
                                          %)))

(defn done-held-target
  "Spec T6 (BOXP-960 A'-1): the held result that replaces a committed Done
  when the TODO re-check finds a required item: Ready with the run's assignee
  and its start revision, or Blocked / boxp once the continuation budget is
  spent (the chain stays). The normal end and the resume check build it here
  and put it into the record in one write (`replace-done-with-held!`), so a
  stop anywhere leaves either the Done or the held result in the record."
  [{:keys [ticket-id run-id agent start-rev done latest recheck exhausted? marker-prefix]}]
  (let [states (frequencies (map :state (:items latest)))
        todo {:rev (:rev latest) :mode (:mode latest) :unreceived (get states :unreceived 0)
              :open (get states :received 0) :gate "held"}
        ids (str/join ", " (:blocking-ids recheck))
        marker (str marker-prefix ": ticket=" ticket-id "; run=" run-id ";")]
    (merge (select-keys done [:seen])
           {:kind :held
            :own-revs (vec (distinct (remove nil? (conj (vec (:own-revs done)) (:rev done)))))
            :closed ""
            :todo todo
            :note-marker marker
            :note (str marker " 必須 TODO を検出。Done は成立しなかったものとし、"
                       (if exhausted? "継続予算切れのため Blocked。未受領: " "担当の次 run へ継続: ") ids)}
           (if exhausted?
             {:rev (new-rev) :status "blocked" :assignee "boxp" :event-from "in-progress"
              :blocked-summary {:blocker-category "todo-gate-exhausted"
                                :blocker-reason (str "TODO 再判定で未受領: " ids)}}
             {:rev (if (str/blank? start-rev) (new-rev) start-rev) :status "ready" :assignee agent}))))

(defn replace-done-with-held!
  "Spec T6 (BOXP-960 A'-1): the one write that turns the committed Done of
  `run-id` into `target`. Throws when the record no longer holds that run."
  [ticket-id run-id target]
  (update-transition-record!
   ticket-id
   (fn [rec]
     (when (not= run-id (get-in rec [:run :run-id]))
       (throw (ex-info "the start record changed; the held result is not committed" {})))
     (assoc rec :apply target))))

(defn resume-revisions
  "The board_rev of the ticket and the rev of its card as they are now."
  [ticket-id]
  (let [card (when (fs/exists? (board-path))
               (first (filter #(= ticket-id (:ticket-id %)) (parse-board-cards (vec (read-lines (board-path)))))))]
    {:ticket (:board_rev (ticket-frontmatter ticket-id)) :card (card-rev card)}))

(defn plan-revisions
  "What a plan may overwrite: the revisions its judgement read and the ones this
  runner issued during the run (a failed earlier write of the same run)."
  [ticket-id t]
  {:seen (or (:seen t) (resume-revisions ticket-id))
   :own-revs (vec (some-> *run-revisions* deref))})

(defn expected-revs [{:keys [rev seen own-revs]}]
  (let [own (cond-> (set own-revs) rev (conj rev))]
    {:ticket (conj own (:ticket seen))
     :card (conj own (:card seen))}))

(defn resume-plan-current?
  "True while the ticket and the card carry only the revision seen when the
  resume transition was planned or its own planned revision. Any other
  revision is a newer instruction (an Owner helper update made after a
  partial write) that the planned values must not overwrite (codex review
  of arch#15920)."
  [ticket-id target]
  (let [now (resume-revisions ticket-id)
        expected (expected-revs target)]
    (and (contains? (:ticket expected) (:ticket now))
         (contains? (:card expected) (:card now)))))

(defn write-planned-handoff-summary!
  "Put the planned handoff (from, to, reason, chain) into the run summary when
  it is not there yet: a stop between the plan and the summary write is
  completed by whoever finishes the plan (codex review of arch#16000)."
  [ticket-id run-id {:keys [handoff-summary]}]
  (when handoff-summary
    (let [path (fs/path (run-dir ticket-id run-id) "summary.edn")
          summary (read-edn-file path {})]
      (when-not (:handoff summary)
        (fs/create-dirs (fs/parent path))
        (write-edn-atomically! path (merge {:ticket ticket-id :run-id run-id} summary
                                           {:handoff handoff-summary :updated-at (now-str)}))))))

(defn resume-revision-pending?
  "Spec (h)/(ae): the resume check waits while one side of a newer revision has
  not arrived. A card with rev:: is compared as `rev-mismatch?` does; a
  rev-less card waits while the ticket carries a board_rev other than the one
  the run started with (the legacy exemption of `rev-mismatch?` would let the
  resume judge an old card against a newer ticket)."
  [card fm start-rev]
  (boolean
   (if (card-rev card)
     (rev-mismatch? card fm)
     (let [tr (:board_rev fm)]
       (and (not (str/blank? tr)) (not= tr start-rev))))))

(defn finish-transition-writes!
  "Spec T3: the copies of a committed target that are not the card and the
  ticket (run summary, Notes, the Blocked summary), each idempotent. Under T4
  (`note?` false) the planned Notes line is not written: it would announce an
  assignment the Owner's newer update replaced; the T4 line says what happened."
  [ticket-id record {:keys [note-marker note blocked-summary] :as target} & [{:keys [note?] :or {note? true}}]]
  (write-planned-handoff-summary! ticket-id (:run-id record) target)
  (when (and note? note) (append-note-once! ticket-id note-marker note))
  ;; The run's provisional status (:succeeded) is corrected by whoever finishes
  ;; the planned Blocked transition.
  (when blocked-summary
    (let [summary (read-edn-file (fs/path (run-dir ticket-id (:run-id record)) "summary.edn") nil)]
      (when (map? summary)
        (mark-run! ticket-id (:run-id record) :blocked
                   (merge (dissoc summary :status :updated-at) blocked-summary))))))

(declare resume-done-hold-target! finish-result-copies!)
(defn apply-resume-transition!
  "Write a committed transition (:apply of the record): card, ticket, summary,
  Notes, the Owner event, then finish the record in one write (spec T3). The
  card and the ticket get the planned revision, so a repeat after a write that
  stopped halfway (card written, ticket not) finishes the same transition
  instead of reading the new card revision as an external update (codex review
  of arch#15920). Nothing is judged again: a Conditions change made after the
  commit is a later instruction (BOXP-950)."
  [ticket-id record {:keys [rev status assignee event-from closed] :as target}]
  ;; Every path that writes a committed target (the end of a run, its
  ;; exception path, the resume check) checks here that no newer revision came
  ;; in since the commit: the Owner's newer instruction is never overwritten
  ;; (fail-closed). The record is kept; the resume check finishes it under T4.
  (when-not (resume-plan-current? ticket-id target)
    (throw (ex-info "a newer revision arrived after the transition was committed; it is not written over" {})))
  ;; A transition planned after a failed end-of-run Blocked write carries its
  ;; Owner event; a failure here keeps the record (the dedupe keeps one event).
  (when event-from
    (record-task-board-event-strict! ticket-id (:run-id record) event-from "blocked" "blocked"))
  ;; Each write re-checks the revisions inside the lock it writes under.
  (binding [*expect-revs* (expected-revs target)]
    (move-card! ticket-id status assignee rev)
    ;; Deterministic black-box failure hook; unset in deployment.
    (when (= "true" (System/getenv "CODEX_TASK_BOARD_TEST_FAIL_RESUME_TICKET_WRITE"))
      (throw (ex-info "forced resume ticket write failure" {})))
    (update-frontmatter! ticket-id (cond-> {:status status :assignee assignee :board_rev rev}
                                     closed (assoc :closed closed))))
  (finish-transition-writes! ticket-id record target)
  (let [finish! (fn []
                  ;; BOXP-1553 (spec R3): the note, the event and the summary a cut end still owed.
                  (finish-result-copies! ticket-id (:run-id record) (:copies target))
                  (finish-run-record! ticket-id (:run-id record)))]
  (if (= :done (:kind target))
    ;; Spec T6 (codex review of arch#16048): as on the normal end, the TODO
    ;; gate is read again after the card and the ticket moved, and the Done
    ;; is made final inside that same lock. A required item that came in before
    ;; it turns the Done into the held result.
    (if-let [held (resume-done-hold-target! ticket-id (assoc record :apply target)
                                            #(update-transition-record!
                                              ticket-id
                                              (fn [rec] (cond-> rec
                                                          (= (:run-id record) (get-in rec [:run :run-id]))
                                                          (assoc-in [:apply :kind] :done-final)))))]
      (do
        (when (= :held (:kind held))
          (record-todo-gate-hold! ticket-id (:run-id record) (:todo held)))
        (apply-resume-transition! ticket-id (assoc (dissoc record :apply) :apply held) held))
      (finish!))
    (finish!))))

(def test-end-block-plan-failures
  (atom (or (parse-long (or (System/getenv "CODEX_TASK_BOARD_TEST_FAIL_END_BLOCK_PLAN") "")) 0)))

(defn plan-end-block!
  "Save the Blocked transition of an unapproved or invalid assignee or a refused
  handoff (`t`) into this run's start record, from the card and ticket as they
  are now, and return it. Nothing else is written. nil without a start record
  of this run. The Notes marker is the run's own transition id, the one
  `block-ticket!` writes, so the reason is recorded once whoever writes it."
  [ticket-id run-id from-status t]
  (let [record (read-assignment-run ticket-id)]
    (if (not= run-id (:run-id record))
      (do (log! (str "WARN: no start record of run " run-id " for " ticket-id "; the Blocked write is not planned"))
          nil)
      (let [;; Deterministic black-box failure hook (count of failures); unset in deployment.
            _ (when (pos? (long (first (swap-vals! test-end-block-plan-failures #(max 0 (dec (long %)))))))
                (throw (ex-info "forced end block plan failure" {})))
            {:keys [seen own-revs]} (plan-revisions ticket-id t)
            category (str "assignment-" (name (:kind t)))
            reason (sanitize-blocker-reason (assignment-block-note t))
            marker (str "Blocked transition recorded: ticket=" ticket-id "; run=" run-id
                        "; transition-id=" ticket-id "/" run-id ";")
            target {:seen seen :own-revs own-revs
                    :rev (new-rev) :status "blocked" :assignee "boxp"
                    :event-from from-status
                    :blocked-summary {:blocker-category category :blocker-reason reason}
                    :note-marker marker
                    :note (str marker " at=" (now-str) "; category=" category "; reason=" reason (blocker-contract category))}]
        (save-assignment-run! ticket-id (assoc record :apply target))
        target))))

(defn plan-block-after-failed-end-block!
  "The end of a run found an unapproved or invalid assignee or refused a handoff
  (`t`) but its Blocked write failed. The start assignee must not be written
  back (the resume check would then see no change and start it again; codex
  review of arch#15920). The planned Blocked transition (saved now when it was
  not yet) is applied; a failure keeps the record, so the next lock finishes it
  (or judges again after a newer Owner revision). The caller must not clear the
  record."
  [ticket-id run-id from-status t]
  (try
    (when-let [target (or (let [record (read-assignment-run ticket-id)]
                            (when (= run-id (:run-id record)) (:apply record)))
                          (plan-end-block! ticket-id run-id from-status t))]
      (try (apply-resume-transition! ticket-id (read-assignment-run ticket-id) target)
           (catch Exception e
             (log! (str "planned Blocked transition of " ticket-id " after run " run-id
                        " failed; the next lock finishes it: " (.getMessage e))))))
    (catch Exception e
      (log! (str "could not plan the Blocked transition of " ticket-id " after run " run-id
                 "; the start record is kept for the resume check: " (.getMessage e))))))

(defn record-planned-block-event!
  "The Owner event of a Blocked transition just written by `block-ticket!`.
  With a planned target (an unapproved or invalid assignee, a refused
  handoff) the write must not be lost: it is strict, and false tells the
  caller to keep the start record, so the next lock's resume check finishes
  the plan (same revision) and records the event again (the dedupe keeps one;
  codex review of arch#16000). Without a plan the write is best effort as
  before. Returns true when nothing more is owed."
  [ticket-id run-id from-status result planned]
  (if planned
    (try (record-task-board-event-strict! ticket-id run-id from-status "blocked" result)
         true
         (catch Exception e
           (log! (str "Blocked event of " ticket-id "/" run-id " was not recorded; the planned transition is kept for the next lock: "
                      (sanitize-blocker-reason (.getMessage e))))
           false))
    (do (record-task-board-event! ticket-id run-id from-status "blocked" result)
        true)))

(defn handoff-note-marker [ticket-id run-id]
  (str "移譲記録: ticket=" ticket-id "; run=" run-id ";"))

(defn handoff-note [ticket-id run-id {:keys [from to reason chain basis]}]
  (str (handoff-note-marker ticket-id run-id) " 引き継ぎ: " from " → " to "（担当の判断、理由: "
       (handoff-reason-text reason) "、連鎖 " chain "/" (handoff-limit)
       (when basis (str "、本人指定 " basis)) "）。Ready・新しい rev で次 run は " to
       " が着手する。継続予算・PR gate の再試行数・Conditions・TODO はそのまま引き継ぐ。"))

(declare commit-handoff!)
(defn with-ticket-command-lock
  "Run `f` under the ticket lock the Owner's Conditions and TODO commands write
  with (and the runner's ticket and vault writer locks). Only the transition
  record may be written inside: the card and ticket writes take this lock
  themselves."
  [ticket-id f]
  @todo-module-loaded?
  (locking (ticket-mutex ticket-id)
    (with-vault-writer-lock
     (fn []
       ((or (resolve 'task-board-todos/with-lock) (fn [_ f] (f))) (ticket-path ticket-id) f)))))

(defn direct-handoff-still-approved?
  "Spec T2 for a direct change (row 3): read again under the commit's lock, the
  Owner still names `to` as a 引き継ぎ先 and refuses nothing. Returns the
  approval ids read, or nil when the approval is gone."
  [text to]
  (let [basis (handoff-basis text)]
    (when (and (get basis to) (not (owner-refuses-target? (handoff-owner-rules text) basis to)))
      (basis-ids basis))))

(defn plan-handoff!
  "BOXP-918: before the card and the ticket are written, the handoff target
  is saved into this run's start record (as the resume check's planned
  transition) and the chain entry is added (idempotent per run). A write
  that stops halfway is finished with the same target and revision by the
  exception path or the next lock, never judged again nor written back to A.
  BOXP-950 (spec T2, codex review of arch#16048): the commit is made under the
  ticket lock the Owner's Conditions and TODO commands write with, and H2 and
  H4 are read again inside it, so an Owner refusal or a required TODO that
  landed between the end's judgement and the commit is never missed. Returns
  the target, or {:refused rules} with nothing written."
  [ticket-id run-id rev t & [start-todo]]
  (with-ticket-command-lock
   ticket-id
   (fn []
     (let [text (slurp (str (ticket-path ticket-id)))
           view (when @todo-module-loaded? ((resolve 'task-board-todos/ticket-view) text))
           basis (handoff-basis text)
           rules (cond-> []
                   (not (handoff-todo-clear? start-todo view)) (conj "H2")
                   (owner-refuses-target? (handoff-owner-rules text) basis (:to t)) (conj "H4"))]
       (if (seq rules)
         {:refused rules}
         ;; The approvals read here are the ones kept with the entry (T5).
         (commit-handoff! ticket-id run-id rev (assoc t :basis-ids (basis-ids basis))))))))

(defn commit-handoff! [ticket-id run-id rev t]
  (let [record (read-assignment-run ticket-id)]
    (when (not= run-id (:run-id record))
      (throw (ex-info "no start record of this run; the handoff is not written" {})))
    (let [{:keys [seen own-revs]} (plan-revisions ticket-id t)
          target {:kind :handoff :rev rev :status "ready" :assignee (:to t)
                  :seen seen :own-revs own-revs
                  :chain {:start (:from t) :basis-ids (chain-basis-ids t)
                          :entry {:from (:from t) :to (:to t) :run run-id :rev rev
                                  :reason (handoff-reason-text (:reason t))}}
                  :handoff-summary {:from (:from t) :to (:to t) :reason (handoff-reason-text (:reason t))
                                    :chain (:chain t)}
                  :note-marker (handoff-note-marker ticket-id run-id)
                  :note (str (handoff-note ticket-id run-id t)
                             (when-let [c (:continuation t)] (str "（" c "）")))}]
      ;; BOXP-950 (spec T2): the target and its chain entry in one write.
      (commit-transition! ticket-id run-id target)
      target)))

(defn record-direct-handoff!
  "Row 3 of the spec table: the ticket assignee was changed without a new
  revision to a worker the Owner named as the handoff target. The run is
  superseded; the lane stays where the card is, and the new assignee is
  written to both sides with a new revision so the next tick starts it once.
  The target is saved into the run's start record first (a planned :handoff),
  so a stop after the card write is finished with the same revision, chain
  entry and Note instead of reading the card's new revision as an external
  update (codex review of arch#16000)."
  [ticket-id run-id action agent lane result exit review-gate {:keys [to basis card-status] :as t}]
  (let [{:keys [seen own-revs]} (plan-revisions ticket-id t)
        rev (new-rev)
        status (or card-status "ready")
        handoff {:from agent :to to :basis basis :direct? true}
        marker (handoff-note-marker ticket-id run-id)
        target {:kind :handoff :rev rev :status status :assignee to
                :seen seen :own-revs own-revs
                :chain {:start agent
                        :entry {:from agent :to to :run run-id :rev rev :direct? true}}
                :handoff-summary handoff
                :note-marker marker
                :note (str marker " Codex task-board run " run-id " finished with result " (or result "error")
                           ". 引き継ぎ: " agent " → " to "（根拠 " basis "、票の担当の直接変更）。lane はそのまま、新しい rev " rev
                           " を票とカードへ書いた。継続予算・PR gate の再試行数は保持。")}
        ;; Spec T2 (codex review of arch#16048): the Owner's approval is read
        ;; again under the lock the Owner's Conditions commands write with,
        ;; and the commit is made inside it. An approval withdrawn (or a
        ;; refusal added) after the end's judgement leaves an unapproved change.
        committed (with-ticket-command-lock
                   ticket-id
                   (fn []
                     (if-let [ids (direct-handoff-still-approved? (slurp (str (ticket-path ticket-id))) to)]
                       (let [target (assoc-in target [:chain :basis-ids] (vec (sort ids)))]
                         (if (= run-id (:run-id (read-assignment-run ticket-id)))
                           {:record (commit-transition! ticket-id run-id target) :target target}
                           (do (update-transition-record! ticket-id #(update % :chain chain-with-entry (get-in target [:chain :entry]) (get-in target [:chain :basis-ids])))
                               {:target target})))
                       ::refused)))]
    (if (= ::refused committed)
      (let [blocked (assoc t :kind :unapproved :from agent :to to)]
        (log! (str "the approval behind the direct change of " ticket-id " to " to " is gone; blocking it"))
        (if (= run-id (:run-id (read-assignment-run ticket-id)))
          (plan-block-after-failed-end-block! ticket-id run-id (or card-status "in-progress") blocked)
          (let [rev (new-rev)]
            (append-note! ticket-id (str "run " run-id ": " (sanitize-blocker-reason (assignment-block-note blocked))))
            (binding [*expect-revs* (expected-revs {:rev rev :seen seen :own-revs own-revs})]
              (move-card! ticket-id "blocked" "boxp" rev)
              (update-frontmatter! ticket-id {:status "blocked" :assignee "boxp" :board_rev rev}))))
        :refused)
      (let [{:keys [record target]} committed]
        (mark-run! ticket-id run-id :superseded
                   {:action action :agent agent :lane lane :exit-code exit :result result
                    :review-gate (persisted-review-gate review-gate) :finished-at (now-str)
                    :superseded-by rev :handoff handoff})
        (record-ai-ops-finish! ticket-id run-id agent action nil nil "superseded" {:result result :exit_code exit})
        (if record
          (apply-resume-transition! ticket-id record target)
          (do (binding [*expect-revs* (expected-revs target)]
                (move-card! ticket-id status to rev)
                (update-frontmatter! ticket-id {:status status :assignee to :board_rev rev}))
              (append-note-once! ticket-id marker (:note target))))))))

(defn finish-planned-handoff!
  "The exception path of a run whose handoff was committed (spec T3): write the
  same target. Returns true when written (the record is then gone); false keeps the
  record for the next lock."
  [ticket-id run-id]
  (let [record (read-assignment-run ticket-id)]
    (when (and (= run-id (:run-id record)) (= :handoff (get-in record [:apply :kind])))
      (try (apply-resume-transition! ticket-id record (:apply record))
           true
           (catch Exception e
             (log! (str "planned handoff of " ticket-id " after run " run-id " failed; the next lock finishes it: " (.getMessage e)))
             false)))))


(defn superseded-split-note [ticket-id run-id target card-assignee ticket-assignee]
  (let [safe #(if (string? %) (handoff-name-label %) "<不正な値>")]
    (str "成立済みの遷移（→ " (safe (:assignee target)) "）の書込みの途中に新しい rev が入り、カード（"
         (safe card-assignee) "）と票（" (safe ticket-assignee) "）の担当が食い違ったまま。どちらにも渡さず、Owner が担当を決める。")))

(defn finish-superseded-transition!
  "Spec T4: a committed transition whose card or ticket now carries a newer
  revision (the Owner's). The Owner wins: neither side is written over, and
  nothing is judged again. The transition stays in the record (a handoff keeps
  its chain entry, a Done ends the chain) and its other copies (summary,
  Notes) are written. When the card and ticket assignees disagree, nobody may
  start: a Blocked transition is committed in the same write and written
  (a TLC counterexample: the projection would otherwise copy the ticket's old
  assignee onto the card). While one side of the newer revision has not
  arrived, this waits. Returns true: this tick starts nothing."
  [ticket-id {:keys [run-id] :as record}]
  (let [target (:apply record)
        cards (filter #(= ticket-id (:ticket-id %)) (parse-board-cards (vec (read-lines (board-path)))))
        card (when (= 1 (count cards)) (first cards))
        fm (ticket-frontmatter ticket-id)
        card-assignee (when card (attr-value (:line card) "assignee"))
        marker (str "遷移の後の本人の更新: ticket=" ticket-id "; run=" run-id ";")]
    (cond
      (or (nil? card) (rev-mismatch? card fm))
      (log! (str "not starting " ticket-id ": a newer revision arrived after the transition of run " run-id
                 " was committed and its other side has not arrived; waiting"))

      (not= card-assignee (:assignee fm))
      (let [category "assignment-superseded-split"
            reason (sanitize-blocker-reason (superseded-split-note ticket-id run-id target card-assignee (:assignee fm)))
            block-marker (str "Blocked transition recorded: ticket=" ticket-id "; run=" run-id
                              "; transition-id=" ticket-id "/" run-id "/superseded;")
            blocked {:rev (new-rev) :status "blocked" :assignee "boxp"
                     :seen (resume-revisions ticket-id) :own-revs []
                     :blocked-summary {:blocker-category category :blocker-reason reason}}]
        (finish-transition-writes! ticket-id record (dissoc target :blocked-summary) {:note? false})
        ;; Reason and notification first, as in the other resume Blocked
        ;; transitions: a repeat keeps them to one Note and one event.
        (append-note-once! ticket-id block-marker
                           (str block-marker " at=" (now-str) "; category=" category "; reason=" reason
                                (blocker-contract category)))
        (record-task-board-event-strict! ticket-id run-id (or (:status card) "in-progress") "blocked" "blocked")
        ;; One write: the earlier transition ends (a Done ends the chain) and
        ;; the Blocked one is committed.
        (let [rec (update-transition-record! ticket-id
                                             (fn [rec]
                                               (when (not= run-id (get-in rec [:run :run-id]))
                                                 (throw (ex-info "the start record changed; not committing" {})))
                                               (-> (cond-> rec (get-in rec [:apply :clear-chain?]) (dissoc :chain))
                                                   (assoc :apply blocked))))]
          (apply-resume-transition! ticket-id (assoc (:run rec) :apply blocked) blocked))
        (log! (str "not starting " ticket-id ": card and ticket disagree after the Owner's update over the transition of run " run-id)))

      :else
      (do (finish-transition-writes! ticket-id record target {:note? false})
          (append-note-once! ticket-id marker
                             (str marker " 成立済みの遷移（→ " (handoff-name-label (:assignee target)) "、rev " (:rev target)
                                  "）の後に本人の更新（rev " (:board_rev fm) "）があったため、票とカードは本人の指示のまま。"
                                  "遷移は記録に残す（移譲は連鎖に数えたまま、Done は連鎖を消す）。"))
          ;; A committed handoff whose run's own assignee is now on both
          ;; sides: the Owner's update (a lane change through the helper)
          ;; copied the ticket's old assignee. That copy is not the Owner's
          ;; assignment the runner can tell apart, so the chain goes on for it
          ;; (spec T4, codex review of arch#16048); the same write ends the run.
          (let [from (get-in target [:chain :start])
                continue? (and (= :handoff (:kind target)) from (= from (:assignee fm))
                               (not= from (:assignee target)))]
            (update-transition-record!
             ticket-id
             (fn [rec]
               (if (= run-id (get-in rec [:run :run-id]))
                 (let [done (finished-record rec)]
                   (cond-> done
                     (and continue? (seq (get-in done [:chain :entries]))) (assoc-in [:chain :continue-for] from)))
                 rec))))
          (log! (str "not starting " ticket-id ": the Owner's update came after the transition of run " run-id "; finished it without writing over"))))
    true))

(defn resume-done-hold-target!
  "Spec T6 (codex review of arch#16048): a committed Done that the resume check
  is about to write passes the same TODO re-check as the normal end. When a
  required item arrived after the end's first check, the Done did not happen:
  in one write its target is replaced by the held result (Ready with the run's
  assignee and its start revision, or Blocked / boxp once the continuation
  budget is spent; the chain stays), made under the ticket lock the Owner's
  TODO commands write with. Returns that target, nil when nothing is held.
  `on-clear`, when given, runs inside the same lock when nothing is held: the
  check after the card and ticket writes finishes the record there, so a
  required item added after it comes after the Done (codex review of
  arch#16048)."
  [ticket-id {:keys [run-id agent start-rev] :as record} & [on-clear]]
  (let [done (:apply record)
        start-todo (read-edn-file (fs/path (run-dir ticket-id run-id) "todo-start.edn") nil)
        clear! #(do (when on-clear (on-clear)) nil)]
    (if-not (and (= :done (:kind done)) start-todo @todo-module-loaded?)
      (clear!)
      (locking (ticket-mutex ticket-id)
        (with-vault-writer-lock
         (fn []
           ((resolve 'task-board-todos/with-lock) (ticket-path ticket-id)
            (fn []
              (let [latest ((resolve 'task-board-todos/ticket-view) (slurp (str (ticket-path ticket-id))))
                    recheck ((resolve 'task-board-todos/gate-decision)
                             {:view latest :start-rev (:rev start-todo) :result "done"})]
                (if-not (:hold? recheck)
                  (clear!)
                  (let [gate (consume-todo-hold! ticket-id run-id {:ok? true})
                        target (done-held-target {:ticket-id ticket-id :run-id run-id :agent agent :start-rev start-rev
                                                  :done done :latest latest :recheck recheck
                                                  :exhausted? (:continuation-exhausted? gate)
                                                  :marker-prefix "復帰時の追加"})]
                    (replace-done-with-held! ticket-id run-id target)
                    target)))))))))))

(defn resume-assignment-check!
  "Called right after a new lock was taken. When an earlier run of this ticket
  ended without its lifecycle commit, judge the assignee change since its start
  with the same table (no HANDOFF). Returns true when the card was handed over
  or stopped here, so this tick does not start a run."
  [ticket-id lock]
  (try
  (when-let [{:keys [run-id agent start-rev unreadable?] :as record} (read-assignment-run ticket-id)]
    (cond
      unreadable?
      (do (log! (str "not starting " ticket-id ": the start assignment record of an earlier run cannot be read; the record is kept"))
          true)

      (= run-id (:run-id lock)) nil

      ;; BOXP-1553 (spec R3): a returned Blocked that reached neither the card nor the
      ;; ticket is judged again from the kept result (a TODO may have come in).
      (and (= :blocked (:kind (:apply record))) (= (:seen (:apply record)) (resume-revisions ticket-id)))
      (do (drop-done-target! ticket-id run-id)
          (log! (str "not starting " ticket-id ": the Blocked of run " run-id " was not written yet; its result is judged again"))
          true)

      ;; A transition decided by an earlier check but not fully written:
      ;; finish it as planned without judging again.
      (and (:apply record) (resume-plan-current? ticket-id (:apply record)))
      (let [target (or (resume-done-hold-target! ticket-id record) (:apply record))]
          (when (= :held (:kind target))
            (record-todo-gate-hold! ticket-id run-id (:todo target)))
          (apply-resume-transition! ticket-id record target)
          (log! (str "not starting " ticket-id ": finished the resume transition planned after run " run-id))
          true)

      ;; A newer revision (the Owner's) arrived after the commit: the Owner
      ;; wins, but the committed transition is not taken back (spec T4).
      (:apply record)
      (finish-superseded-transition! ticket-id record)

      ;; One side of a newer revision has not arrived: judge (and start) only
      ;; after both sides agree or the mismatch repair ran (codex review of
      ;; arch#16000).
      ;; A rev-less card is not exempt here: the ticket side of a newer
      ;; revision alone is waited for too (spec (ae)).
      (let [cards (filter #(= ticket-id (:ticket-id %)) (parse-board-cards (vec (read-lines (board-path)))))]
        (and (= 1 (count cards)) (resume-revision-pending? (first cards) (ticket-frontmatter ticket-id) start-rev)))
      (do (log! (str "not starting " ticket-id ": the card and ticket revisions differ; the resume check after run " run-id " waits"))
          true)

      :else
      (let [seen (resume-revisions ticket-id)
            ;; The run's own HANDOFF lines are judged again (H2 is not met on
            ;; a resume: the gate result is not re-verified), so a request
            ;; the end refused is refused again with its reasons instead of
            ;; starting the start assignee (spec (ab)).
            request (run-handoff-request ticket-id run-id)
            t (end-assignment-transition ticket-id agent (superseded-revision ticket-id start-rev)
                                         (assoc request :continue-ready? false :seen seen))
            kind (:kind t)
            from-status (or (:card-status t) "in-progress")
            ;; The planned target is saved into the record before the card
            ;; and ticket are written; a failure before that keeps the card
            ;; as it was, a failure after it is finished by the :apply branch
            ;; on the next lock (codex review of arch#15920).
            plan! (fn [target]
                    (let [target (merge target (plan-revisions ticket-id t))]
                      (apply-resume-transition! ticket-id (commit-transition! ticket-id run-id target) target)))]
        (cond
          (#{:invalid :unapproved :handoff-refused} kind)
          (let [category (str "assignment-" (name kind))
                marker (str "Blocked transition recorded: ticket=" ticket-id "; run=" run-id
                            "; transition-id=" ticket-id "/" run-id "/resume;")]
            ;; The Owner-facing reason and the notification are written
            ;; before the card and ticket (codex review of arch#15920): once
            ;; the new revision is on them, a repeat of this check sees
            ;; :superseded and would drop the record with neither. A failure
            ;; here keeps the record and the card as they were, so the next
            ;; tick repeats the whole transition; the marker and the event
            ;; dedupe keep the repeat to one Note and one event.
            (append-note-once! ticket-id marker
                               (str marker " at=" (now-str)
                                    "; category=" category
                                    "; reason=中断した run の再開時確認: " (sanitize-blocker-reason (assignment-block-note t))
                                    (blocker-contract category)))
            (record-task-board-event-strict! ticket-id run-id from-status "blocked" "blocked")
            (plan! {:rev (new-rev) :status "blocked" :assignee "boxp"
                    :blocked-summary {:blocker-category category
                                      :blocker-reason (str "中断した run の再開時確認: " (sanitize-blocker-reason (assignment-block-note t)))}})
            (log! (str "not starting " ticket-id ": " category " found when resuming after run " run-id))
            true)

          (= :handoff kind)
          (let [rev (new-rev)
                marker (str "中断した run " run-id " の再開時確認: 引き継ぎ: ")]
            ;; The chain entry is committed with the target (spec T2), under
            ;; the lock the Owner's Conditions commands write with, the approval
            ;; read again inside it (codex review of arch#16048). An approval
            ;; gone by then commits nothing: the next check judges it again.
            (let [target (merge {:rev rev :status from-status :assignee (:to t)
                                 :chain {:start agent
                                         :entry {:from agent :to (:to t) :run run-id :rev rev :direct? true}}
                                 :handoff-summary {:from agent :to (:to t) :basis (:basis t) :direct? true :resumed? true}
                                 :note-marker marker
                                 :note (str marker agent " → " (:to t)
                                            "（根拠 " (:basis t) "、票の担当の直接変更）。lane はそのまま、新しい rev " rev " を票とカードへ書いた。")}
                                (plan-revisions ticket-id t))
                  committed (with-ticket-command-lock
                             ticket-id
                             (fn []
                               (when-let [ids (direct-handoff-still-approved? (slurp (str (ticket-path ticket-id))) (:to t))]
                                 (let [target (assoc-in target [:chain :basis-ids] (vec (sort ids)))]
                                   [(commit-transition! ticket-id run-id target) target]))))]
              (if-let [[rec target] committed]
                (apply-resume-transition! ticket-id rec target)
                (log! (str "not starting " ticket-id ": the approval behind the direct change after run " run-id
                           " is gone; the next check judges it again"))))
            true)

          (= :unchecked kind)
          (do (log! (str "not starting " ticket-id ": the assignment after run " run-id " could not be checked; the record is kept"))
              true)

          :else (do (finish-run-record! ticket-id run-id) false)))))
  (catch Exception e
    ;; The record is kept, so the next tick repeats the check; starting the
    ;; run here would let an unchecked assignee run (codex review).
    (log! (str "resume assignment check failed for " ticket-id "; not starting this tick: " (.getMessage e)))
    true)))

;; BOXP-826 (codex review of arch#15920): the resume check is not attached to
;; the paths that may start a run. A record of an earlier run whose lock is no
;; longer live is judged first for every card, also when the current assignee
;; or lane would not start anything (boxp, an invalid value, Done), so no
;; assignee change made while the run was interrupted stays unjudged.
(defn pending-assignment-check?
  [ticket-id]
  (when-let [{:keys [run-id unreadable?]} (read-assignment-run ticket-id)]
    (or unreadable?
    (let [lock (try (read-edn-file (lock-path ticket-id) nil) (catch Exception _ ::corrupt))]
      (or (nil? lock) (= ::corrupt lock) (not= run-id (:run-id lock)) (stale-lock? lock))))))

(defn resume-assignment-gate!
  "Run the resume check of `ticket-id` under its own ticket lock when a record
  is pending. Returns true when this tick must not start the ticket (the card
  was handed over or stopped, the check failed, or the lock is held)."
  [ticket-id lane]
  (if-not (pending-assignment-check? ticket-id)
    false
    (if-let [lock (acquire-lock! ticket-id :assignment-check lane)]
      (try (boolean (resume-assignment-check! ticket-id lock))
           (finally (release-lock! ticket-id lock)))
      true)))

(defn record-superseded! [ticket-id run-id action agent lane result exit review-gate revision]
  ;; :superseded, not :succeeded / :blocked: the lane was left to the newer
  ;; assignment, so no lane-derived status would match the ticket.
  (mark-run! ticket-id run-id :superseded
             {:action action :agent agent :lane lane :exit-code exit :result result
              :review-gate (persisted-review-gate review-gate) :finished-at (now-str)
              :superseded-by (:rev revision)})
  ;; The lane belongs to the newer assignment: no lane.changed.
  (record-ai-ops-finish! ticket-id run-id agent action nil nil "superseded" {:result result :exit_code exit})
  (let [note (str "Codex task-board run " run-id " finished with result " (or result "error")
                  ", but a newer assignment (board_rev " (:rev revision)
                  ") arrived during the run; lane and assignee were left as instructed.")]
    (if (:consistent? revision) (append-note! ticket-id note) (log! note))))

(defn stop-exhausted-ticket!
  "Formal stop made outside a run. The ticket is over budget but the card is not Blocked: the runner died
  between the 10th record and the Blocked transition, or the card/assignee was
  put back without a grant.  Logging alone would leave the card silently
  stuck, so take the ticket lock (no reservation, no run), write the Japanese
  report and move the card to Blocked + boxp.  After that the card no longer
  has an automatic candidate action, so this runs once per such state.
  A card that is already Blocked but was handed back to an agent assignee
  (candidate :blocked-retry) is stopped the same way: the report is written
  and the assignee returned to boxp, so the refusal never stays silent.
  The budget re-read, the exhaustion decision and the Blocked transition run
  under the budget lock, so an Owner `gate-budget-grant` is serialized with
  the stop: it lands either before the re-read (no stop) or after the
  transition (the card is Blocked, the grant is recorded, and the Owner's
  next lane move starts a run).  Lock order stays budget lock -> ticket
  mutex / vault writer; nothing takes the budget lock under those."
  [ticket-id candidate status assignee lane ticket-text]
  (when-let [hold-ms (System/getenv "CODEX_TASK_BOARD_TEST_GATE_BUDGET_STOP_HOLD_MILLIS")]
    ;; Test hook: widen the window between the pre-check and the lock so two
    ;; ticks can both read the pre-stop card state.
    (Thread/sleep (Long/parseLong hold-ms)))
  (let [effective-lane (if (#{"ready" "review" "blocked"} status) "In Progress" lane)]
    (when-let [lock (acquire-lock! ticket-id candidate effective-lane)]
      (try
        (with-gate-failure-budget-lock
         (fn []
           (let [budget (read-gate-failure-budget)
                 statuses [(gate-budget-status budget :ticket ticket-id)]
                 ;; Re-read the card under the lock: a concurrent tick may have
                 ;; completed this stop already (Blocked + boxp has no candidate
                 ;; action), and the stale pre-lock status/assignee must not
                 ;; produce a second report or restore a stale state.
                 fm (try (frontmatter-map (vec (read-lines (ticket-path ticket-id))))
                         (catch Exception _ nil))
                 status (or (:status fm) status)
                 assignee (or (:assignee fm) assignee)
                 still-candidate? (boolean (and fm (candidate-action {:status status :lane lane} assignee)))]
             (when-let [max-ms (System/getenv "CODEX_TASK_BOARD_TEST_GATE_BUDGET_STOP_HOLD_AFTER_READ_MILLIS")]
               ;; Test hook: hold the window between the budget re-read and
               ;; the Blocked transition, with the budget lock held, until the
               ;; test writes the release file (or max-ms elapse), so a
               ;; concurrent grant provably waits for the transition.
               (let [release (fs/path (root) "test-gate-budget-stop-release")
                     deadline (+ (System/currentTimeMillis) (Long/parseLong max-ms))]
                 (spit (str (fs/path (root) "test-gate-budget-stop-holding")) (now-str))
                 (while (and (not (fs/exists? release))
                             (< (System/currentTimeMillis) deadline))
                   (Thread/sleep 50))))
             ;; Re-check under both locks: a grant may have landed since the
             ;; pre-check, and none can land between here and the transition.
             (when (and still-candidate? (some :exhausted? statuses))
               (let [report (gate-budget-report ticket-id nil statuses)
                     transition-id (str ticket-id "/gate-budget-stop-" (:run-id lock))]
                 ;; Audit note first, state transition second (same order as block-ticket!).
                 (append-note! ticket-id
                               (str "Blocked transition recorded: ticket=" ticket-id
                                    "; run=none; transition-id=" transition-id
                                    "; action=" (name candidate)
                                    "; at=" (now-str)
                                    "; category=gate-failure-budget-exhausted"
                                    "; reason=" (sanitize-blocker-reason report)))
                 (try
                   (let [rev (new-rev)]
                  (move-card! ticket-id "blocked" "boxp" rev)
                  (update-frontmatter! ticket-id {:status "blocked" :assignee "boxp" :board_rev rev}))
                   (record-task-board-event! ticket-id (:run-id lock) status "blocked" nil)
                   (log! (str "gate failure budget exhausted; " ticket-id
                              (if (= "blocked" status)
                                " kept Blocked and returned to boxp without a run"
                                " moved to Blocked without a run")))
                   (catch Exception e
                     (log! (str "gate budget stop transition failed for " ticket-id
                                "; restoring the prior card state: " (.getMessage e)))
                     (restore-card-state! ticket-id status assignee))))))))
        (finally
          (release-lock! ticket-id lock))))))

;; Every action that starts an agent, including Backlog grooming.
(def provider-quota-hold-actions #{:groom :implement :review-fix :blocked-retry})
(def provider-quota-hold-logged (atom #{}))

(defn provider-quota-hold-enabled? []
  (not= "off" (env "CODEX_TASK_BOARD_PROVIDER_QUOTA_HOLD" "on")))

;; BOXP-708: while a route is held, no run produces the next rate_limit_event,
;; so a limit restored before its reset (a reset ticket) was never seen. A held
;; route gets one minimal official-CLI observation at a finite, backed-off rate
;; (ai_quota_reprobe.bb decides, claims under a file lock and records through the
;; same function as a run). It never starts a run itself: a cleared route starts
;; on a later tick through the normal lock and budget path.
(def quota-reprobe-sync? (atom false))
(def quota-reprobe-running (atom #{}))
(def quota-reprobe-noted (atom #{}))

(defn quota-reprobe-model [route]
  (if (= "fable" route)
    (or (not-empty (System/getenv "CODEX_TASK_BOARD_FABLE_MODEL")) (:model (resolve-claude-model "claude-fable")))
    (:model (resolve-claude-model route))))

(defn quota-reprobe!
  "One re-observation of a held route; force? is the Owner entry. Returns the
  decision map, with :result and the route's decision afterwards (:after) when it
  probed, or nil when a module is unavailable."
  [route status force?]
  (when (and @subscription-module-loaded? @provider-quota-module-loaded? @quota-reprobe-module-loaded?)
    (let [out ((resolve 'ai-quota-reprobe/reprobe!)
               {:root (root) :route route :model (quota-reprobe-model route) :status status
                :now-s (quot (System/currentTimeMillis) 1000)
                :config ((resolve 'ai-quota-reprobe/config-from-env))
                :force? force? :bin (env "CODEX_TASK_BOARD_CLAUDE_BIN" "claude")
                :scope ((resolve 'ai-subscription-usage/claude-account-scope))})]
      (cond-> out (:result out) (assoc :after (:decision (provider-quota-status route)))))))

(defn maybe-quota-reprobe!
  "Called for every held start. In loop mode the probe runs in the background,
  at most one per route per process; the one-shot tick waits for it."
  [ticket-id status]
  (let [route (:route status)
        go (fn []
             (try
               (let [out (quota-reprobe! route status false)]
                 (when (:result out)
                   (log! (str "quota reprobe " route ": result=" (:result out) " attempt=" (:attempts out)
                              " decision=" (some-> (:after out) name)))
                   (when (and (= "allowed" (:result out)) (some? (:after out)) (not= :hold (:after out)))
                     (let [marker (str "quota-reprobe-released=" (:hold-key out))]
                       (when-not (contains? @quota-reprobe-noted marker)
                         (swap! quota-reprobe-noted conj marker)
                         (append-note! ticket-id (str "利用枠の再観測で上限解除を確認 (route=" route ", result=allowed, attempt="
                                                      (:attempts out) "); " marker
                                                      "; 次の tick から通常の経路で開始します。")))))))
               (catch Exception e (log! (str "quota reprobe failed for " route ": " (.getMessage e))))))]
    (when route
      (if @quota-reprobe-sync?
        (go)
        (let [[old _] (swap-vals! quota-reprobe-running conj route)]
          (when-not (contains? old route)
            (future (try (go) (finally (swap! quota-reprobe-running disj route))))))))))

(defn provider-quota-hold!
  "True when this agent's route has a rejected limit that has not reset, so a new
  run would stop at once. The card, assignee, claim and budgets stay as they are;
  it starts on a later tick after the reset or once a newer observation clears the
  limit. Notes get one line per route, limit and reset."
  [ticket-id action assignee]
  (let [status (when (and (provider-quota-hold-actions action) (provider-quota-hold-enabled?))
                 (provider-quota-status assignee))]
    (when (= :hold (:decision status))
      (let [reason ((resolve 'ai-provider-quota/hold-reason) status)
            marker (str "quota-hold=" ticket-id "/" (:route status) "/"
                        (str/join "," (:limits status)) "/" (:resets-at status))]
        (when-not (contains? @provider-quota-hold-logged marker)
          (swap! provider-quota-hold-logged conj marker)
          (log! (str "not starting " ticket-id ": " reason))
          (try
            (when-not (str/includes? (slurp (str (ticket-path ticket-id))) marker)
              (append-note! ticket-id (str "Run not started: " reason "; " marker
                                           "; the card, assignee and budgets are unchanged; it starts after the reset or a newer observation.")))
            (catch Exception e
              (log! (str "could not note quota hold for " ticket-id ": " (.getMessage e)))))))
      (maybe-quota-reprobe! ticket-id status)
      true)))

;; BOXP-468: an original ticket does not start while its stagnation review is
;; open, so no competing change runs beside the review. Like the quota hold the
;; card, assignee, claim and budgets stay unchanged; it starts on a later tick
;; once the review leaves Ready/In Progress. An Owner resume (blocked-retry) and
;; the review ticket itself are never held.
(def stagnation-review-hold-actions #{:implement :review-fix})
(def stagnation-review-hold-logged (atom #{}))

(defn stagnation-review-hold!
  ([ticket-id action]
   (when (stagnation-review-hold-actions action)
     (let [text (try (slurp (str (ticket-path ticket-id))) (catch Exception _ nil))]
       (when (and text (not (stagnation-review-of text)))
         (stagnation-review-hold! ticket-id action
                                  (try (stagnation-reviews-for ticket-id)
                                       (catch Exception e
                                         (log! (str "stagnation review scan failed: " (.getMessage e)))
                                         [])))))))
  ([ticket-id action reviews]
   (when (stagnation-review-hold-actions action)
     (when-let [open (seq (filter stagnation-review-open? reviews))]
       (let [ids (str/join "," (map :id open))
             marker (str "stagnation-review-hold=" ticket-id "/" ids)]
         (when-not (contains? @stagnation-review-hold-logged marker)
           (swap! stagnation-review-hold-logged conj marker)
           (log! (str "not starting " ticket-id ": stagnation review " ids " is open"))
           (try
             (when-not (str/includes? (slurp (str (ticket-path ticket-id))) marker)
               (append-note! ticket-id (str "Run not started: 停滞レビュー " ids " が進行中; " marker
                                            "; the card, assignee and budgets are unchanged; it starts after the review leaves Ready/In Progress.")))
             (catch Exception e
               (log! (str "could not note stagnation review hold for " ticket-id ": " (.getMessage e))))))
         true)))))

(defn start-state-current?
  "Re-read under the ticket lock: the card's lane and rev and the ticket's
  assignee and rev are still those read before the lock was taken. A parallel
  tick may have handed the ticket over in between (codex review of arch#16000)."
  [{:keys [ticket-id lane status] :as card} fm]
  (let [cards (filter #(= ticket-id (:ticket-id %)) (parse-board-cards (vec (read-lines (board-path)))))
        now (first cards)
        fm-now (ticket-frontmatter ticket-id)]
    (and (= 1 (count cards))
         (= [lane status (card-rev card)] [(:lane now) (:status now) (card-rev now)])
         (= [(:assignee fm) (:board_rev fm)] [(:assignee fm-now) (:board_rev fm-now)]))))
