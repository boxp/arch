;; BOXP-1439 (spec: Projects/lolice-incident-recovery/spec.md 13.1 and 13.3 in the vault).
;; Which starts the disk guard held back, written for the two detection paths
;; (incident-watch and Prometheus), and a finite number of early prunes while it
;; does. Reads tickets and writes start-guard.json only; the guard itself, the
;; thresholds and what a prune may delete are unchanged.

(def start-guard-max-prunes 3)
(def start-guard-prune-gap-seconds 600)
(def capacity-incident-key "codex-task-board-runner/new-work-blocked")

(defn start-guard-path [] (fs/path (root) "start-guard.json"))

(defn incident-fields
  "Frontmatter of an incident record, or nil. Values may be JSON strings."
  [id]
  (let [path (fs/path (vault) "Incidents" "Tickets" (str id ".md"))]
    (try (when (fs/regular-file? path)
           (update-vals (frontmatter-map (vec (str/split-lines (slurp (str path)))))
                        #(let [v (str/trim %)] (if (str/starts-with? v "\"") (json/parse-string v) v))))
         (catch Exception _ nil))))

(defn capacity-incident-response?
  "True for the response ticket of an open capacity incident: the runner would
  otherwise hold it back for the very shortage it has to resolve."
  [ticket-id]
  (let [text (try (slurp (str (ticket-path ticket-id))) (catch Exception _ ""))]
    (boolean
     (some (fn [[_ id]]
             (let [{:keys [schema dedupe_key duplicate_of closed]} (incident-fields id)]
               (and (= "incident/v1" schema) (= capacity-incident-key dedupe_key)
                    (str/blank? duplicate_of) (str/blank? closed))))
           (re-seq #"(?m)^[ \t]*incident-response-of:: (INC-\d+)[ \t]*\r?$" text)))))

(defn provider-quota-held? [_ticket-id action assignee]
  (and (provider-quota-hold-actions action) (provider-quota-hold-enabled?)
       (= :hold (:decision (provider-quota-status assignee)))))

(defn stagnation-review-held? [ticket-id action]
  (and (stagnation-review-hold-actions action)
       (not (stagnation-review-of (slurp (str (ticket-path ticket-id)))))
       (some stagnation-review-open? (stagnation-reviews-for ticket-id))))

(defn held-for-another-cause?
  "True when the ticket would not start with free space either. What cannot be
  read counts as held back by the guard, which did hold it back."
  [{:keys [ticket-id assignment-check-only?] :as card}]
  (or (boolean assignment-check-only?)
      (try (let [assignee (:assignee (ticket-frontmatter-or-nil ticket-id))
                 action (candidate-action card assignee)]
             (boolean (or (provider-quota-held? ticket-id action assignee)
                          (stagnation-review-held? ticket-id action)
                          (and (#{:implement :review-fix :blocked-retry} action) (fs/exists? (gate-failure-budget-path))
                               (gate-budget-exhausted-for-ticket? ticket-id (slurp (str (ticket-path ticket-id))))))))
           (catch Exception _ false))))

(defn- seconds-between [from to]
  (- (.getEpochSecond ^java.time.Instant to) (.getEpochSecond ^java.time.Instant from)))

(defn- instant-or-nil [s] (try (java.time.Instant/parse s) (catch Exception _ nil)))

(defn start-guard-step
  "The next state from the previous one and one decision (13.1). `at`: Instant,
  `waiting`: ticket ids, `decided?` false when all starts were held for another
  reason. Pure; the early prune is asked for by `start-guard-prune-due?`."
  [prev {:keys [at stage waiting decided? free-bytes free-inode-percent]}]
  (let [t (str at)]
    (if-not decided?
      (assoc (merge {:waiting []} prev) :decided false :heartbeat t)
      (let [episode (:episode prev)
            base (assoc prev :decided true :heartbeat t :stage stage :waiting (vec waiting)
                        :free_bytes free-bytes :free_inode_percent free-inode-percent)]
        (cond
          (seq waiting)
          (let [ep (or episode {:started_at t :start_free_bytes free-bytes :start_free_inode_percent free-inode-percent
                                :waited [] :prunes 0})
                known (into (array-map) (map (juxt :ticket identity)) (:waited ep))
                waited (reduce (fn [m id] (assoc m id (assoc (get m id {:ticket id :since t}) :last t))) known waiting)]
            (assoc base :episode (assoc ep :waited (vec (vals waited)))))
          episode
          (assoc base :episode nil
                 :last_episode (assoc episode :ended_at t :end_free_bytes free-bytes
                                      :end_free_inode_percent free-inode-percent :started []))
          :else base)))))

(defn start-guard-prune-due? [{:keys [decided episode last_prune_at]} at]
  (let [last-prune (instant-or-nil last_prune_at)]
    (boolean (and decided episode (< (:prunes episode) start-guard-max-prunes)
                  (or (nil? last-prune) (>= (seconds-between last-prune at) start-guard-prune-gap-seconds))))))

(defn start-guard-note-starts
  "Adds the first run of each waited ticket after its last wait (the evidence of
  the real start) to the last episode."
  [{:keys [last_episode] :as state} at]
  (if-not last_episode
    state
    (let [done (set (map :ticket (:started last_episode)))
          fresh (for [{:keys [ticket last]} (:waited last_episode)
                      :let [since (instant-or-nil last)
                            run (when (and since (not (done ticket))) (latest-run-id ticket))
                            began (some-> run run-id-instant)]
                      :when (and began (not (.isBefore began (.truncatedTo since java.time.temporal.ChronoUnit/SECONDS))))]
                  {:ticket ticket :run run :seen_at (str at)})]
      (update-in state [:last_episode :started] (fnil into []) fresh))))

(defn read-start-guard []
  (let [s (try (json/parse-string (slurp (str (start-guard-path))) true) (catch Exception _ nil))
        episode? #(and (map? %) (string? (:started_at %)) (sequential? (:waited %)) (every? map? (:waited %)))]
    (if (map? s)
      (cond-> s
        (not (sequential? (:waiting s))) (assoc :waiting [])
        (not (and (episode? (:episode s)) (nat-int? (:prunes (:episode s))))) (assoc :episode nil)
        (not (episode? (:last_episode s))) (assoc :last_episode nil))
      {})))

(defn write-start-guard! [state]
  (let [tmp (fs/path (root) (str ".start-guard." (random-uuid) ".tmp"))]
    (try (spit (str tmp) (json/generate-string state))
         (fs/move tmp (start-guard-path) {:replace-existing true :atomic-move true})
         (finally (fs/delete-if-exists tmp)))))

(defn observe-start-guard!
  "Called once per tick after the guard decided. `held` are the cards it did not
  start. Never throws: a failure here must not stop a start."
  [{:keys [guard held hold-starts?]}]
  (when (nil? @only-ticket)
    (try
      (let [at (.truncatedTo ^java.time.Instant (now) java.time.temporal.ChronoUnit/SECONDS)
            prev (read-start-guard)
            {:keys [free-bytes free-inode-percent]} (or guard (when (:episode prev) (disk-guard-measure)))
            state (-> (start-guard-step prev {:at at :decided? (not hold-starts?) :free-bytes free-bytes :free-inode-percent free-inode-percent
                                              :stage (cond (nil? guard) "none" (:low? guard) "hard" (:soft? guard) "soft" :else "ok")
                                              :waiting (map :ticket-id (remove held-for-another-cause? held))})
                      (start-guard-note-starts at))
            pruned? (and (start-guard-prune-due? state at) (maybe-start-workspace-prune! true))
            state (cond-> state pruned? (-> (update-in [:episode :prunes] inc) (assoc :last_prune_at (str at))))]
        (when (not= (boolean (:episode prev)) (boolean (:episode state)))
          (log! (if (:episode state)
                  (str "start-guard: starts held back by free space, stage=" (:stage state) " waiting=" (str/join "," (:waiting state)))
                  (str "start-guard: no start is held back by free space any more, since=" (get-in state [:last_episode :started_at])))))
        (when pruned? (log! (str "start-guard: early prune " (get-in state [:episode :prunes]) "/" start-guard-max-prunes)))
        (write-start-guard! state))
      (catch Exception e (log! (str "start-guard: state not written: " (.getMessage e)))))))
