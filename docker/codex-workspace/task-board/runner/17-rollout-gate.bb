;; BOXP-1547 (spec: R7-R17 of Projects/codex-workspace-restart/spec.md in the vault).
;; An ordinary codex-workspace update waits at the gate, a Job of the Argo CD sync
;; (argoproj/codex-workspace/rollout-gate.yaml in boxp/lolice), before it replaces the
;; Pod. Every tick of the production loop tells the gate to wait, opens it at a break
;; between runs, or gives its image up for a newer one. A gate that hears nothing for
;; five minutes opens by itself, so nothing in this file can hold an update for good.

(def rollout-gate-namespace "codex-workspace")
(def rollout-gate-name "codex-workspace-rollout-gate")
(def rollout-gate-limit-minutes 240)
(def rollout-gate-start-hold-minutes 5)
(def rollout-gate-urgent-minutes 60)
(def resume-first-seconds 120)

(defn rollout-gate-path [] (fs/path (root) "rollout-gate.edn"))
(defn rollout-gate-urgent-path [] (fs/path (root) "rollout-gate-urgent.edn"))

(defn- minutes-passed? [since at minutes]
  (>= (seconds-between (java.time.Instant/parse since) at) (* 60 minutes)))

;; ---- the decision (R8-R10, R12-R14). Pure; tests/codex-workspace/rollout-gate-model/
;; states the same rules in Lean and generates the sequences this is replayed against.

(defn rollout-gate-allowed-running
  "How many runs may be going on when an update that waits since `since` goes in."
  [since at]
  (cond (minutes-passed? since at 180) 2 (minutes-passed? since at 60) 1 :else 0))

(defn rollout-gate-judge
  "The answer to a gate that has none yet. The first match wins."
  [since given-up? {:keys [at running restart? stale? newer? manual? urgent?]}]
  (cond
    ;; `restart?` compares with the newest commit; the sync of an older one may still
    ;; replace the Pod although no difference shows (its change was taken back).
    (not (or restart? stale?)) [:open :no-restart]
    urgent? [:open :urgent]
    manual? [:open :manual-sync]
    (minutes-passed? since at rollout-gate-limit-minutes) [:open :limit]
    (and newer? (not given-up?)) [:supersede :newer-image]
    (not (or restart? newer?)) [:supersede :newest-no-restart]
    (<= running (rollout-gate-allowed-running since at)) [:open :break]
    :else [:hold :busy]))

(defn rollout-gate-holds-starts?
  "R14: this Pod is about to be replaced; a run started now would be cut."
  [{:keys [sent]} {:keys [at owner]}]
  (boolean (and (= :open (:act sent)) (:restart? sent) (= owner (:owner sent))
                (not (minutes-passed? (:at sent) at rollout-gate-start-hold-minutes)))))

(defn rollout-gate-step
  "One look. `state` is what the file keeps: `:since` (when the first gate of the
  update that is not in yet stood), `:given-up` images and `:sent`, the last answer.
  `:gate` is the standing gate {:id :image :created}, :none or :unreadable."
  [{:keys [sent] :as state} {:keys [at owner gate restart? stale?] :as in}]
  (let [same? (boolean (and sent (map? gate) (= (:gate sent) (:id gate))))
        ;; The opened update went in (another Pod runs now) or replaced nothing.
        done? (and (= :open (:act sent)) (not same?) (or (not= owner (:owner sent)) (not (:restart? sent))))
        state (if (and done? (not= :unreadable gate)) {} state)
        out (fn [state act reason] {:state state :act act :reason reason :hold-starts? (rollout-gate-holds-starts? state in)})]
    (cond
      (= :unreadable gate) (out state nil nil)
      (= :none gate) (if (or restart? (rollout-gate-holds-starts? state in)) (out state nil nil) (out {} nil nil))
      ;; The same gate gets the same answer; starts are held from the last time it was sent.
      same? (out (update state :sent assoc :at (str at) :owner owner) (:act sent) (:reason sent))
      :else
      (let [since (or (:since state) (:created gate))
            [act reason] (rollout-gate-judge since (contains? (set (:given-up state)) (:image gate)) in)]
        (out (cond-> (-> state (assoc :since since) (dissoc :sent))
               (= :newer-image reason) (update :given-up #(vec (cons (:image gate) %)))
               (not= :hold act) (assoc :sent {:gate (:id gate) :act act :reason reason :at (str at) :owner owner
                                              :restart? (boolean (or restart? stale?))}))
             act reason)))))

;; ---- what the cluster says, with the rights the workspace already has (R16)

(defn- rollout-gate-kubectl [namespace & args]
  (command-result (into ["kubectl" "-n" namespace "--request-timeout=8s"] args) {:timeout-seconds 10}))

(defn- kubectl-json [& args]
  (let [{:keys [exit out]} (apply rollout-gate-kubectl args)]
    (when (zero? exit) (try (json/parse-string out true) (catch Exception _ nil)))))

(defn read-rollout-gate
  "The gate Pod that waits now, :none, or :unreadable when the cluster did not say."
  []
  (if-let [answer (kubectl-json rollout-gate-namespace "get" "pods" "-l" (str "app=" rollout-gate-name) "-o" "json")]
    (let [pod (->> (:items answer)
                   (filter #(and (= "Running" (:phase (:status %))) (nil? (:deletionTimestamp (:metadata %)))))
                   (sort-by (comp :creationTimestamp :metadata)) last)
          {:keys [uid name creationTimestamp]} (:metadata pod)]
      (if pod
        {:id uid :pod name :created creationTimestamp :image (:image (first (:containers (:spec pod))))}
        :none))
    :unreadable))

(defn rollout-app-facts
  "`:restart?` the Deployment differs from what the newest commit wants, `:stale?` the
  running sync is for an older commit, `:newer?` the newest one wants another image,
  `:manual?` a person started the sync. When the commits are not known the comparison
  says nothing about the sync: it counts as an ordinary update."
  [app]
  (let [{:keys [sync resources operationState]} (:status app)
        revision #(or (not-empty (:revision %)) (first (:revisions %)))
        newest (revision sync)
        syncing (revision (:syncResult operationState))
        status-of (fn [kind name] (:status (first (filter #(= [kind name] [(:kind %) (:name %)]) resources))))
        running? (= "Running" (:phase operationState))
        known? (boolean (and newest syncing))
        stale? (and running? known? (not= newest syncing))]
    {:restart? (or (not= "Synced" (status-of "Deployment" "codex-workspace")) (and running? (not known?)))
     :stale? stale?
     :newer? (and stale? (= "OutOfSync" (status-of "DaemonSet" "codex-workspace-image-prepull")))
     :manual? (and running? (not (true? (get-in operationState [:operation :initiatedBy :automated]))))}))

(defn read-rollout-app-facts
  "Unknown counts as an ordinary update that replaces the Pod."
  []
  (if-let [app (kubectl-json "argocd" "get" "application" "codex-workspace" "-o" "json")]
    (rollout-app-facts app)
    {:restart? true}))

(defn rollout-gate-send!
  "Writes the answer into the gate Pod. rollout-gate.yaml reads these three files."
  [{:keys [pod]} act reason]
  (let [{:keys [exit err]} (apply rollout-gate-kubectl rollout-gate-namespace "exec" pod "-c" "gate" "--"
                                  (case act
                                    :hold ["touch" "/gate/hold"]
                                    :supersede ["touch" "/gate/superseded"]
                                    :open ["sh" "-c" (str "echo " (name reason) " > /gate/open")]))]
    (when-not (zero? exit) (log! (str "rollout-gate: " (name act) " did not reach " pod ": " (one-line err))))))

;; ---- one look per tick of the production loop (R17)

(def loop-started-at
  "Set by `loop!`. nil in one-shot ticks and in tests."
  (atom nil))

(defn rollout-gate-live? []
  (boolean (and @loop-started-at (nil? @only-ticket) (= default-root (str (root))))))

(defn rollout-gate-request-open!
  "R13: every gate of the next 60 minutes opens without waiting."
  [by reason]
  (let [at (.truncatedTo ^java.time.Instant (now) java.time.temporal.ChronoUnit/SECONDS)
        request {:by by :reason reason :at (str at) :until (str (.plusSeconds at (* 60 rollout-gate-urgent-minutes)))}]
    (ensure-root!)
    (write-edn-atomically! (rollout-gate-urgent-path) request)
    request))

(defn rollout-gate-urgent [at]
  (let [{:keys [until] :as request} (read-edn-safely (rollout-gate-urgent-path) nil)]
    (when (some-> until instant-or-nil (.isAfter at)) request)))

(def rollout-gate-logged (atom nil))

(defn- log-rollout-gate! [{:keys [since]} {:keys [gate at running]} act reason]
  (let [allowed (rollout-gate-allowed-running since at)
        line [(:id gate) act reason (when (= :hold act) allowed)]]
    (when (not= line @rollout-gate-logged)
      (reset! rollout-gate-logged line)
      (log! (str "rollout-gate: " (name act) " reason=" (name reason) " waited-minutes=" (quot (seconds-between (java.time.Instant/parse since) at) 60)
                 " running=" running " image=" (:image gate)
                 (when (= :hold act) (str " ; opens at " allowed " running run(s) or less")))))))

(defn observe-rollout-gate!
  "Answers the standing gate. True while no new run may start (R14). Never throws:
  a gate that gets no answer opens by itself (R11)."
  [running]
  (if-not (rollout-gate-live?)
    false
    (try
      (let [at (now)
            prev (read-edn-safely (rollout-gate-path) {})
            gate (read-rollout-gate)
            in (merge {:at at :owner (owner-id) :running running :gate gate :urgent? (boolean (rollout-gate-urgent at))}
                      (if (or (map? gate) (:since prev)) (read-rollout-app-facts) {:restart? true}))
            {:keys [state act reason hold-starts?]} (rollout-gate-step prev in)
            ;; Recorded first, then opened: a runner that stops in between still knows it.
            saved? (or (= prev state)
                       (try (write-edn-atomically! (rollout-gate-path) state) true
                            (catch Exception e (log! (str "rollout-gate: state not written: " (.getMessage e))) false)))]
        (when act
          (log-rollout-gate! state in act reason)
          (when (or saved? (= :hold act)) (rollout-gate-send! gate act reason)))
        hold-starts?)
      (catch Exception e
        (log! (str "rollout-gate: no answer this time: " (.getMessage e)))
        false))))

(defn rollout-gate-status
  "What waits at the gate, for people and agents. Reads only."
  []
  (let [at (now)
        {:keys [since given-up sent]} (read-edn-safely (rollout-gate-path) {})
        gate (read-rollout-gate)
        since (or since (:created gate))]
    (cond-> (merge {:gate gate :urgent (rollout-gate-urgent at)} (read-rollout-app-facts))
      since (assoc :since since :waited-minutes (quot (seconds-between (java.time.Instant/parse since) at) 60)
                   :opens-at-running-or-less (rollout-gate-allowed-running since at)
                   :latest (str (.plusSeconds (java.time.Instant/parse since) (* 60 rollout-gate-limit-minutes))))
      sent (assoc :sent sent)
      (seq given-up) (assoc :given-up given-up))))

;; ---- R15: after a restart the interrupted tickets start first

(defn- last-run-interrupted? [ticket-id]
  (when-let [run (latest-run-id ticket-id)]
    (= :interrupted (:status (read-edn-safely (fs/path (run-dir ticket-id run) "summary.edn") {})))))

(defn resume-interrupted-first
  "For two minutes after the loop started, only the interrupted tickets among `cards`
  if there are any: they take their PR reservations back before another ticket does.
  A new run is on disk only after its reservation, so a started ticket whose last run
  is still the interrupted one keeps the others waiting too."
  [cards in-flight-ids]
  (let [began @loop-started-at
        first? (and began (< (seconds-between began (now)) resume-first-seconds))
        interrupted (if first? (filterv #(last-run-interrupted? (:ticket-id %)) cards) [])]
    (if (or (seq interrupted) (and first? (some last-run-interrupted? in-flight-ids)))
      (do (when (< (count interrupted) (count cards))
            (log! (str "resume-first: " (str/join "," (map :ticket-id interrupted)) " ; "
                       (- (count cards) (count interrupted)) " other candidate(s) wait for the next tick")))
          interrupted)
      cards)))
