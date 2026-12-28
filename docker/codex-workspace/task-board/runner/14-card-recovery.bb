;; BOXP-1370 (spec: Projects/task-board-card-recovery/spec.md in the vault, C1-C12).
;; Hermes and codex-workspace each write a whole Board file in their own vault
;; and Obsidian Sync keeps the later upload, so a card written by one side can be
;; lost while its ticket file arrives (BOXP-1181). The Board sync starts from
;; cards, so such a ticket was invisible. Every tick the tickets without any card
;; are compared with the revisions seen on the Board: a revision whose card never
;; arrived is restored once and its start followed; one that was seen and is gone
;; may have been removed by hand, so it is handed to the Owner instead.

(def card-recovery-settle-seconds 600)
(def card-recovery-max-age-seconds 86400)
(def card-recovery-gap-seconds 3600)
(def card-recovery-start-seconds 1800)
(def card-recovery-max-restore 10)
(def card-recovery-max-stop 3)
(def card-recovery-required-lanes ["Backlog" "Ready" "In Progress" "Waiting" "Blocked" "Done"])

(defn card-recovery-mode []
  (case (str/lower-case (str/trim (env "CODEX_TASK_BOARD_CARD_RECOVERY" "on")))
    ("on" "") :on
    "off" :off
    ;; An unknown value never writes.
    :observe))

(defn card-recovery-path [] (fs/path (root) "card-recovery.edn"))
(defn read-card-recovery-state
  "{} before the first sweep. An unreadable file throws: restoring without the
  record of what was seen or restored could start work twice (C4)."
  []
  (let [path (card-recovery-path)]
    (if (fs/exists? path)
      (let [v (edn/read-string (slurp (str path)))]
        (if (map? v) v (throw (ex-info "card recovery state is not a map" {}))))
      {})))
(defn write-card-recovery-state! [state] (write-edn-atomically! (card-recovery-path) state))

(defn card-recovery-checkpoint!
  "Test hook: an interruption between two writes."
  [_point] nil)

(defn- epoch-seconds [s] (some-> s java.time.Instant/parse .getEpochSecond))
(defn- blank-value? [s] (str/blank? (str s)))

(defn board-complete?
  "C1: every lane heading and at least one card (not a half-synced Board)."
  [lines cards]
  (and (seq cards) (every? #(section-index lines (str "## " %)) card-recovery-required-lanes)))

(defn linked-ticket-ids
  "Tickets linked from the Board (any section) or its archive."
  [lines]
  (let [dir (fs/path (vault) "Boards" "Task Board Archive")
        archive (when (fs/directory? dir) (map #(slurp (str %)) (fs/glob dir "*.md")))]
    (into #{} (mapcat #(map second (re-seq #"\[\[Tickets/(BOXP-\d+)\|" %))) (cons (str/join "\n" lines) archive))))

(defn- newest-rev [cards] (or (last (sort-by #(or (rev-epoch %) 0) (keep card-rev cards))) ""))

(defn- newer-rev [a b] (if (> (or (rev-epoch a) 0) (or (rev-epoch b) 0)) a b))

(defn- run-started-second [run-id]
  (try (.toEpochSecond (java.time.LocalDateTime/parse (subs run-id 0 16) (java.time.format.DateTimeFormatter/ofPattern "yyyyMMdd'T'HHmmss'Z'"))
                       java.time.ZoneOffset/UTC)
       (catch Exception _ nil)))

(defn run-started-since
  "The latest run when it started at or after `second-at`. A run whose start
  cannot be read counts as such (fail-closed)."
  [ticket-id second-at]
  (when-let [run (latest-run-id ticket-id)]
    (let [at (run-started-second run)] (when (or (nil? at) (>= at second-at)) run))))

(defn- latest-run-finished? [ticket-id]
  (or (nil? (latest-run-id ticket-id))
      (let [summary (try (read-edn-file (fs/path (run-dir ticket-id (latest-run-id ticket-id)) "summary.edn") nil)
                         (catch Exception _ nil))]
        (and (some? (:finished-at summary)) (not= :transition-pending (:status summary))))))

(defn- ticket-active?
  "C3-4: something still owns the ticket; it is judged after that ends."
  [ticket-id fm rechecks]
  (or (fs/exists? (lock-path ticket-id))
      (contains? @in-flight-futures ticket-id)
      (transition-pending? ticket-id)
      (contains? #{:pending :firing} (:state (get rechecks ticket-id)))
      (wait-request-holds? fm (now))))

(defn- conflict-copy? [ticket-names ticket-id]
  (some #(re-matches (re-pattern (str ticket-id "[ (.].*\\.md")) %) (remove #{(str ticket-id ".md")} ticket-names)))

(defn card-recovery-decision
  "What a ticket without a card gets once the settle window is over (C3, C5, C6)."
  [{:keys [id fm seen since recovered active? conflict? run-since-rev? finished? at]}]
  (let [{:keys [status assignee board_rev closed]} fm
        issued (some-> (rev-epoch board_rev) (quot 1000))
        seen-at (some-> (rev-epoch seen) (quot 1000))
        agent? (supported-assignee? assignee)]
    (cond
      (or (contains? #{"done" "cancelled" "canceled" "archived"} status) (not (blank-value? closed))) :final
      (= "waiting" status) :listed
      active? :active
      (and issued (> issued since) (not= seen board_rev) (or (nil? seen-at) (> issued seen-at))
           (<= (- at issued) card-recovery-max-age-seconds)
           (or (and (contains? #{"ready" "backlog"} status) (or agent? (= "boxp" assignee)))
               (and (= "blocked" status) (= "boxp" assignee)))
           (= id (:id fm)) (not conflict?) finished? (not run-since-rev?) (not= recovered board_rev)) :restore
      (and (contains? #{"ready" "in-progress"} status) agent?) :stop
      :else :listed)))

(defn card-recovery-record-event! [ticket-id event-id from-status]
  (when (= "true" (env "CODEX_TASK_BOARD_EVENTS_ENABLED" "true"))
    (when-not @events-module-loaded? (throw (ex-info "event outbox module unavailable" {})))
    ((resolve 'task-board-events/record-event!)
     {:event-id event-id :ticket-id ticket-id :run-id nil :from-status from-status :to-status "blocked"
      :result "blocked" :source "task-board-runner"})))

(defn card-recovery-start-hold
  "Why the normal dispatch may rightly not have started the ticket yet, or nil."
  [ticket-id assignee]
  (cond
    (= :hold (:decision (when (provider-quota-hold-enabled?) (provider-quota-status assignee)))) "利用枠"
    (some stagnation-review-open? (stagnation-reviews-for ticket-id)) "停滞レビュー"
    (let [{:keys [low? soft?]} (disk-guard)] (or low? soft?)) "空き容量"))

(defn with-card-write-locks
  "Ticket mutex, board mutex, vault lock, ticket file lock (the order of
  `move-card!`), so the re-read and the card write are one step for every writer
  of this vault. The file locks are not reentrant: `move-card!`,
  `update-frontmatter!` and `append-note-once!` must be called outside."
  [ticket-id f]
  @todo-module-loaded?
  (locking (ticket-mutex ticket-id)
    (locking board-mutex
      (with-vault-writer-lock
       (fn [] ((or (resolve 'task-board-todos/with-lock) (fn [_ g] (g))) (ticket-path ticket-id) f))))))

(defn recovery-card-line [ticket-id fm status assignee rev]
  (let [title (or (some (fn [l] (second (re-matches #"#\s+BOXP-\d+:\s*(.*\S)\s*" l))) (read-lines (ticket-path ticket-id))) ticket-id)
        title (-> title (str/replace "\\" "\\\\") (str/replace "]" "\\]"))]
    (str "- [ ] [[Tickets/" ticket-id "|" ticket-id ": " title "]] #ticket status::" status
         " priority::" (if (blank-value? (:priority fm)) "medium" (:priority fm)) " assignee::" assignee
         (apply str (for [r (str/split (str (:repo fm)) #",") :when (not (blank-value? r))] (str " repo::" (str/trim r))))
         " rev::" rev)))

(defn- insert-recovery-card!
  "Under the write locks. False when the Board is incomplete; an existing card is kept."
  [ticket-id line status]
  (let [lines (vec (read-lines (board-path)))
        cards (parse-board-cards lines)]
    (cond
      (not (board-complete? lines cards)) false
      (some #(= ticket-id (:ticket-id %)) cards) true
      :else (do (write-lines! (board-path) (insert-after-heading lines (status->lane status) line)) true))))

(defn- save-record! [state ticket-id record]
  (let [state (assoc-in state [:recoveries ticket-id] record)]
    (write-card-recovery-state! state)
    state))

(defn- card-returned
  "C2: a card came back before the write. The write is dropped, the window starts
  again, and what was restored before (C4) stays known."
  [state ticket-id previous]
  (let [state (-> state
                  (update :missing dissoc ticket-id)
                  (update :mass-held dissoc ticket-id)
                  (update :recoveries #(if (seq previous) (assoc % ticket-id previous) (dissoc % ticket-id))))]
    (log! (str "card recovery: the card of " ticket-id " came back before the write; nothing is written"))
    (write-card-recovery-state! state)
    state))

(defn- signature [fm] (mapv #(or (get fm %) "") [:board_rev :status :assignee]))

(defn- finish-restore!
  "The card is on the Board: note it once and follow the start."
  [state ticket-id]
  (let [{:keys [rev status assignee] :as record} (get-in state [:recoveries ticket-id])]
    (append-note-once! ticket-id (str "カード復元（rev=" rev "）:")
                       (str "カード復元（rev=" rev "）: 票だけがあり盤にカードが届いていなかったため、runner が "
                            (status->lane status) "／" assignee " のカードを1回だけ戻した（同期の後勝ちで消えたとみられる）。"
                            "予算・承認・待機は変えていない。仕様 task-board-card-recovery C3。"))
    (log! (str "card recovery: restored the card of " ticket-id " rev=" rev))
    (save-record! state ticket-id (assoc record :state :restored))))

(defn restore-card!
  "C3/C4. The record is written before the card, so one revision is restored once."
  [state ticket-id sig]
  (with-ticket-lock-guard ticket-id
    (fn []
      (let [[state' written?]
            (with-card-write-locks
              ticket-id
              (fn []
                (let [fm (ticket-frontmatter ticket-id)
                      lines (vec (read-lines (board-path)))]
                  (cond
                    (or (not= sig (signature fm)) (fs/exists? (lock-path ticket-id))
                        ;; C3-5: a copy that arrived after the decision; the next sweep judges it.
                        (conflict-copy? (mapv (comp str fs/file-name) (fs/list-dir (tickets-dir))) ticket-id)) [state false]
                    (contains? (linked-ticket-ids lines) ticket-id)
                    [(card-returned state ticket-id (get-in state [:recoveries ticket-id])) false]
                    :else
                    (let [state (save-record! state ticket-id {:state :restoring :rev (:board_rev fm) :status (:status fm)
                                                               :assignee (:assignee fm) :at (str (now))})]
                      (card-recovery-checkpoint! :restore-recorded)
                      [state (insert-recovery-card! ticket-id (recovery-card-line ticket-id fm (:status fm) (:assignee fm) (:board_rev fm))
                                                    (:status fm))])))))]
        (if written? (finish-restore! state' ticket-id) state')))))

(defn- finish-stop!
  "Under the ticket guard. Every step is idempotent for the revision in the
  record; a later sweep resumes an interrupted one."
  [state ticket-id]
  (let [{:keys [rev from reason had-card? previous] :as record} (get-in state [:recoveries ticket-id])
        marker (str "Blocked transition recorded: ticket=" ticket-id "; run=none; transition-id=" ticket-id "/card-recovery:" rev ";")
        blocked [rev "blocked" "boxp"]
        outcome (with-card-write-locks
                  ticket-id
                  (fn []
                    (let [fm (ticket-frontmatter ticket-id)
                          lines (vec (read-lines (board-path)))
                          card (first (filter #(= ticket-id (:ticket-id %)) (parse-board-cards lines)))]
                      (cond
                        ;; Stopped for a missing card, which is there again (also in the archive).
                        (and (not had-card?) (= from (signature fm)) (not= rev (some-> card card-rev))
                             (contains? (linked-ticket-ids lines) ticket-id)) :returned
                        ;; A newer assignment arrived: it wins and nothing is stopped.
                        (or (not (contains? #{from blocked} (signature fm)))
                            (and card (not (contains? #{rev (first from)} (or (card-rev card) ""))))) :superseded
                        card (if (= rev (card-rev card)) :done [:move (:status card) (card-rev card)])
                        (insert-recovery-card! ticket-id (recovery-card-line ticket-id fm "blocked" "boxp" rev) "blocked") :done
                        :else :incomplete-board))))]
    (case outcome
      :superseded (save-record! state ticket-id (assoc record :state :superseded))
      :returned (card-returned state ticket-id previous)
      :incomplete-board state
      (do
        (when (vector? outcome)
          (binding [*expect-card* (subvec outcome 1)] (move-card! ticket-id "blocked" "boxp" rev)))
        (card-recovery-checkpoint! :stop-card)
        (when (not= blocked (signature (ticket-frontmatter ticket-id)))
          (binding [*expect-card* [(second from) (not-empty (first from))]]
            (update-frontmatter! ticket-id {:status "blocked" :assignee "boxp" :board_rev rev})))
        (card-recovery-checkpoint! :stop-ticket)
        (append-note-once! ticket-id marker
                           (str marker " action=card-recovery; at=" (now-str) "; category=card-missing; reason=" reason
                                "; needed-input=この作業を続けるか、取り下げるか; resolver=boxp; next-action=続けるなら担当を戻して Ready へ、取り下げるなら Done へ"
                                "; 元担当=" (nth from 2) "。仕様 task-board-card-recovery C5。"))
        (card-recovery-checkpoint! :stop-note)
        (card-recovery-record-event! ticket-id (str ticket-id "-card-recovery-" rev "-blocked") (second from))
        (card-recovery-checkpoint! :stop-event)
        (log! (str "card recovery: stopped " ticket-id ": " reason))
        (save-record! state ticket-id (assoc record :state :stopped))))))

(defn stop-ticket!
  "C5: hand the ticket to the Owner once. No run starts. `had-card?`: the card is
  on the Board and its run did not start (C9); otherwise the card is missing."
  [state ticket-id sig reason had-card?]
  (with-ticket-lock-guard ticket-id
    (fn []
      (if (or (not= sig (signature (ticket-frontmatter ticket-id))) (fs/exists? (lock-path ticket-id)))
        state
        (let [state (save-record! state ticket-id {:state :stopping :rev (new-rev) :from sig :reason reason :had-card? had-card?
                                                    :previous (dissoc (get-in state [:recoveries ticket-id]) :previous) :at (str (now))})]
          (card-recovery-checkpoint! :stop-recorded)
          (finish-stop! state ticket-id))))))

(defn- follow-start!
  "C9: from the restored card to the start of its run."
  [state ticket-id card]
  (let [state (if (= :restoring (get-in state [:recoveries ticket-id :state])) (finish-restore! state ticket-id) state)
        {:keys [rev status assignee at] :as record} (get-in state [:recoveries ticket-id])
        restored (epoch-seconds at)
        run (run-started-since ticket-id restored)
        fm (ticket-frontmatter ticket-id)
        done! #(save-record! state ticket-id (merge record %))]
    (cond
      ;; The dispatch starts no run for this card, so there is no start to miss.
      (nil? (candidate-action {:status status} assignee)) (done! {:state :closed})
      run (do (append-note-once! ticket-id (str "カード復元後の run 開始確認（rev=" rev "）:")
                                 (str "カード復元後の run 開始確認（rev=" rev "）: run " run " が始まった。追跡を終える。"))
              (done! {:state :started :run run}))
      (not= rev (:board_rev fm)) (done! {:state :superseded})
      (or (nil? card) (fs/exists? (lock-path ticket-id)) (contains? @in-flight-futures ticket-id)) state
      (< (- (.getEpochSecond (now)) restored) card-recovery-start-seconds) state
      (card-recovery-start-hold ticket-id assignee) state
      :else (stop-ticket! state ticket-id (signature fm)
                          (str "カードを戻して" (quot card-recovery-start-seconds 60) "分たっても run が始まらず、保留の理由も見つからない")
                          true))))

(defn- stop-reason [{:keys [fm seen recovered]}]
  (cond
    (and recovered (= recovered (:board_rev fm))) "一度戻したカードがまた消えた"
    (= seen (:board_rev fm)) "盤にあったカードが消えた（手で消したのか同期で消えたのか区別できない）"
    :else "盤にカードがなく、自動で戻してよい条件を確かめられない"))

(defn- observe-missing
  "The :missing map of this tick: the window of an unchanged ticket goes on, and a
  baseline lasts until the ticket gets another revision (C7)."
  [state ids first-start? fm-of]
  (into {} (for [id ids
                 :let [fm (fm-of id) sig (signature fm) old (get-in state [:missing id])]]
             [id (cond
                   (= sig (:sig old)) old
                   (and (:baseline? old) (= (first sig) (first (:sig old)))) (assoc old :sig sig)
                   :else (cond-> {:sig sig :since (str (now))} first-start? (assoc :baseline? true)))])))

(defn- each-ticket
  "Fold over tickets; a failure on one is logged and leaves the others alone."
  [state ids f]
  (reduce (fn [state id]
            (try (f state id)
                 (catch Exception e
                   (log! (str "card recovery failed for " id ": " (.getMessage e)))
                   ;; What the failed step saved is what the next sweep resumes.
                   (assoc state :recoveries (:recoveries (read-card-recovery-state))))))
          state ids))

(defn sweep-card-recovery!* [mode]
  (let [lines (vec (read-lines (board-path)))
        cards (parse-board-cards lines)
        state (read-card-recovery-state)
        at (.getEpochSecond (now))]
    (if-not (board-complete? lines cards)
      (when (seq (:missing state))
        (log! "card recovery: incomplete Board, waiting for a complete one")
        ;; Baselines stay baselines; every other window starts again.
        (write-card-recovery-state! (update state :missing #(into {} (filter (comp :baseline? val)) %))))
      (let [logged (:logged state)
            first-start? (nil? (:since state))
            gap? (and (:last-at state) (> (- at (epoch-seconds (:last-at state))) card-recovery-gap-seconds))
            names (mapv (comp str fs/file-name) (fs/list-dir (tickets-dir)))
            linked (linked-ticket-ids lines)
            ;; BOXP-1434 U2: what is known about an unreadable ticket stays as it is.
            unlinked (->> names (keep #(second (re-matches #"(BOXP-\d+)\.md" %))) (remove linked))
            unreadable (set (filter ticket-problem unlinked))
            ids (->> unlinked (remove unreadable)
                     (sort-by #(parse-long (subs % 5))))
            by-ticket (group-by :ticket-id cards)
            fms (into {} (map (juxt identity ticket-frontmatter)) ids)
            state (-> state
                      (assoc :last-at (str (now)))
                      (cond-> (or first-start? gap?) (assoc :since (str (now))))
                      ;; A Board rolled back to an older card does not undo what was seen.
                      (update :seen #(merge-with newer-rev % (update-vals by-ticket newest-rev)))
                      (assoc :missing (merge (select-keys (:missing state) unreadable) (observe-missing state ids first-start? fms))))
            rechecks (with-recheck-lock read-rechecks)
            judged (for [id ids
                         :let [{:keys [since baseline?]} (get-in state [:missing id])]
                         :when (and (not baseline?) (>= (- at (epoch-seconds since)) card-recovery-settle-seconds))
                         :let [fm (fms id) issued (some-> (rev-epoch (:board_rev fm)) (quot 1000))
                               record (get-in state [:recoveries id])
                               facts {:id id :fm fm :seen (get-in state [:seen id]) :since (epoch-seconds (:since state)) :at at
                                      ;; An interrupted restore is resumed, not a second one.
                                      :recovered (when (not= :restoring (:state record)) (:rev record))
                                      :active? (ticket-active? id fm rechecks) :conflict? (conflict-copy? names id)
                                      :finished? (latest-run-finished? id)
                                      :run-since-rev? (boolean (and issued (run-started-since id issued)))}]]
                     (assoc facts :decision (card-recovery-decision facts)))
            held (set (keep (fn [[id sig]] (when (= sig (get-in state [:missing id :sig])) id)) (:mass-held state)))
            due (group-by :decision (remove (comp held :id) judged))
            restores (:restore due) stops (:stop due)
            mass? (or (> (count restores) card-recovery-max-restore) (> (count stops) card-recovery-max-stop))
            state (-> state
                      (assoc :mass-held (into {} (for [id (if mass? (into held (map :id) (concat restores stops)) held)]
                                                   [id (get-in state [:missing id :sig])])))
                      (assoc :logged (into {} (map (juxt :id :decision)) (concat restores stops)))
                      (update :missing #(reduce (fn [m {:keys [id decision]}] (assoc-in m [id :decision] decision)) % judged)))]
        (write-card-recovery-state! state)
        (doseq [{:keys [id decision]} (concat restores stops)]
          (when-not (= decision (get logged id))
            (log! (str "card recovery: " id " has no card; decision=" (name decision) (when mass? " (too many at once)")
                       (when (not= :on mode) " (observe only)")))))
        (when (= :on mode)
          (card-recovery-checkpoint! :decided)
          (let [stop! (fn [state {:keys [id fm] :as facts} extra] (stop-ticket! state id (signature fm) (str (stop-reason facts) extra) false))
                facts-of (into {} (map (juxt :id identity)) judged)
                resume (for [[id r] (:recoveries state) :when (= :stopping (:state r))] id)
                follow (for [[id r] (:recoveries state)
                             :when (or (= :restored (:state r)) (and (= :restoring (:state r)) (by-ticket id)))] id)
                exists (fn [ids] (filter #(and (fs/exists? (ticket-path %)) (not (ticket-problem %))) ids))]
            (as-> state s
              (each-ticket s (exists resume) (fn [s id] (with-ticket-lock-guard id #(finish-stop! s id))))
              (each-ticket s (exists follow) (fn [s id] (follow-start! s id (first (by-ticket id)))))
              (if mass?
                (let [all (map :id (concat stops restores))
                      {:keys [id] :as first-one} (first (or (seq stops) restores))]
                  (each-ticket s [id] (fn [s _] (stop! s first-one (str "。同時に " (count all) " 件のカードがなく、盤の巻き戻りの疑いがあるため自動では戻していない: "
                                                                          (str/join ", " (sort-by #(parse-long (subs % 5)) all)))))))
                (-> s
                    (each-ticket (map :id restores) (fn [s id] (restore-card! s id (signature (:fm (facts-of id))))))
                    ;; A ticket stopped or resumed above has a card by now.
                    (each-ticket (remove (set resume) (map :id stops)) (fn [s id] (stop! s (facts-of id) ""))))))))))))

(defn sweep-card-recovery!
  "Called once per tick, before the candidates are read. Never throws."
  []
  (let [mode (card-recovery-mode)]
    (when (and (not= :off mode) (nil? @only-ticket))
      (try (sweep-card-recovery!* mode)
           nil
           (catch Exception e (log! (str "card recovery sweep failed: " (.getMessage e))))))))

(defn card-audit
  "Read-only list for the weekly audit: tickets without a card and what the
  sweep decided, and the restores whose start is still followed."
  []
  (let [state (read-card-recovery-state)]
    {:mode (card-recovery-mode) :since (:since state) :last-at (:last-at state)
     :tickets (vec (for [[id {:keys [sig since baseline? decision]}] (sort-by #(parse-long (subs (key %) 5)) (:missing state))
                         :let [[rev status assignee] sig]
                         :when (not (or (= :final decision) (contains? #{"done" "cancelled" "canceled" "archived"} status)))]
                     {:ticket id :status status :assignee assignee :rev rev :missing-since since
                      :state (cond baseline? :baseline (contains? (:mass-held state) id) :mass-held :else (or decision :settling))}))
     :following (vec (for [[id r] (:recoveries state) :when (contains? #{:restoring :restored :stopping} (:state r))]
                       (assoc (select-keys r [:state :rev :at]) :ticket id)))}))
