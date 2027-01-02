
(defn ticket-assignee [ticket-id]
  (let [path (ticket-path ticket-id)]
    (if (fs/exists? path)
      (:assignee (ticket-frontmatter ticket-id))
      (do
        (log! (str "ticket file not found, skipping card: " ticket-id))
        nil))))

(def only-ticket
  ;; `tick --ticket BOXP-N` (operator use, e.g. a pre-deployment E2E of one card
  ;; from a shell): restrict a single tick to one ticket so no other candidate is
  ;; claimed by the ad-hoc process. The `loop` never sets it.
  (atom nil))

(defn process-card! [card]
  (binding [*run-revisions* (atom #{})]
    (process-card-inner! card)))

(defn latest-run-id [ticket-id]
  (let [dir (fs/path (root) "runs" ticket-id)]
    (when (fs/directory? dir)
      (some->> (fs/list-dir dir) (filter fs/directory?) (map (comp str fs/file-name)) sort last))))

(defn held-result-run
  "BOXP-847 (spec D3): the run id when the latest run of the ticket is a hold
  (`held-summary?`). Resuming it from In Progress would run finished work
  again; only the card leaving In Progress (Owner / helper: Done, Blocked,
  Ready, Backlog) releases it."
  [ticket-id]
  (when-let [run-id (latest-run-id ticket-id)]
    (when (held-summary? ticket-id run-id (read-edn-file (fs/path (run-dir ticket-id run-id) "summary.edn") {}))
      run-id)))

(def held-result-notices (atom {}))
(declare returned-result-step note-held-result! settle-applied-wait!)

;; Holds born before this runner version, or while no runner process wrote
;; them through `mark-run!`, are not in the index. Seed it once per process from
;; the latest run of every ticket, so that their release is observed too.
(def held-result-index-seeded? (atom false))
(defn seed-held-result-index! []
  (when (compare-and-set! held-result-index-seeded? false true)
    (let [dir (fs/path (root) "runs")]
      (when (fs/directory? dir)
        (doseq [ticket-id (->> (fs/list-dir dir) (filter fs/directory?) (map (comp str fs/file-name)))
                :let [run-id (try (held-result-run ticket-id) (catch Exception _ nil))]
                :when run-id]
          (update-held-result-index! #(if (contains? % ticket-id) % (assoc % ticket-id run-id))))))))

(defn release-held-result-run!
  "Record the release on the held run, so that a later return to In Progress is
  a new request and is dispatched, and drop it from the index."
  [ticket-id run-id lanes]
  (let [path (fs/path (run-dir ticket-id run-id) "summary.edn")
        summary (try (read-edn-file path nil) (catch Exception _ nil))]
    (when (and summary (not (:hold-released-at summary)))
      (write-edn-atomically! path (assoc summary :hold-released-at (now-str) :hold-released-lanes (vec lanes))))
    (update-held-result-index! dissoc ticket-id)
    (swap! held-result-notices dissoc ticket-id)
    (log! (str "released hold of " ticket-id " run " run-id ": card in " (str/join ", " lanes)))))

(defn held-ticket-ids!
  "BOXP-847 (spec D3). Observes every card of the Board, duplicates included,
  and returns the ticket ids that must not be dispatched from In Progress.
  - an indexed hold whose ticket has at least one card and none in In Progress
    is released (a ticket with no card at all stays held: the card may only be
    missing while a sync is in flight);
  - an indexed run that is no longer the latest run is dropped;
  - a ticket with an In Progress card whose latest run is a hold is held (and
    indexed, which also covers holds born before this runner version)."
  ([cards] (seed-held-result-index!) (held-ticket-ids! cards (read-held-result-index)))
  ([cards index]
   (let [by-ticket (group-by :ticket-id cards)
         in-progress? (fn [cs] (some #(= "in-progress" (:status %)) cs))]
     (doseq [[ticket-id run-id] index
             :let [cs (get by-ticket ticket-id)]]
       (cond
         (not= run-id (latest-run-id ticket-id)) (update-held-result-index! dissoc ticket-id)
         (and (seq cs) (not (in-progress? cs)))
         ;; BOXP-1553 (spec R3): a cut end that did move the card is finished, not released:
         ;; its committed target by the resume check, its wait here.
         (when-not (or (:apply (read-assignment-run ticket-id))
                       (try (settle-applied-wait! ticket-id run-id)
                            (catch Exception e
                              (log! (str "wait of " ticket-id " run " run-id " not settled: " (.getMessage e)))
                              true)))
           (release-held-result-run! ticket-id run-id (distinct (map :lane cs))))))
     (set
      (for [[ticket-id cs] by-ticket
            :when (in-progress? cs)
            :let [run-id (held-result-run ticket-id)]
            :when run-id]
        (do
          (when-not (= run-id (get index ticket-id)) (update-held-result-index! assoc ticket-id run-id))
          (when-not (or (= run-id (get @held-result-notices ticket-id)) (ticket-problem ticket-id))
            (try
              (let [{:keys [step reason]} (returned-result-step ticket-id run-id)]
                (when (= :hold step)
                  (log! (str "holding " ticket-id ": latest run " run-id " already returned its result; not re-dispatching from In Progress"))
                  (note-held-result! ticket-id run-id reason)
                  (swap! held-result-notices assoc ticket-id run-id)))
              (catch Exception e (log! (str "held-result note failed: " (.getMessage e))))))
          ticket-id))))))

(defn candidate-cards []
  (let [cards (parse-board-cards (vec (read-lines (board-path))))
        duplicates (duplicate-ids! cards)
        held (held-ticket-ids! cards)
        ;; A wait transition written ahead but not finished yet (the sweep of this
        ;; tick failed on it) must not start a run: a wait-cancel over a card the
        ;; hand-back had already put in Ready (review P1, 6th), or a wait-reserve
        ;; of a Ready card whose move to Waiting did not land (review P1, 7th).
        ;; Any unfinished write-ahead (:reserve, :cancel, :blocking) counts. The
        ;; next sweep finishes it; the reserved conditions then decide.
        ;; BOXP-903 R6' (review P1, 2nd): a pending record whose card and
        ;; frontmatter a sync put back on the lines before the reservation (a
        ;; Ready card of an agent) holds the ticket during the settle time too;
        ;; the wait condition has not held yet. After the settle time the record
        ;; is superseded and the card is read as it stands.
        by-ticket (group-by :ticket-id cards)
        rolled-back (fn [t r]
                      (let [cs (get by-ticket t) card (when (= 1 (count cs)) (first cs))
                            fm (when (and card (fs/exists? (ticket-path t))) (ticket-frontmatter t))]
                        (and card fm
                             (wait-rolled-back? r (wait-side r :card (:status card) (attr-value (:line card) "assignee") (card-rev card))
                                                (wait-side r :fm (:status fm) (:assignee fm) (:board_rev fm)) card fm))))
        cancelling (with-recheck-lock
                     #(set (for [[t r] (read-rechecks) :when (and (wait-valid? r) (or (some r [:reserve :cancel :blocking :revert]) (when-readable true (fn [] (rolled-back t r)))))] t)))]
    (->> cards
         (keep (fn [{:keys [ticket-id status] :as card}]
                 (when (and (not (duplicates ticket-id)) (not (cancelling ticket-id)) (or (nil? @only-ticket) (= @only-ticket ticket-id))
                            (not (ticket-problem ticket-id)))
                   (let [held? (and (= "in-progress" status) (held ticket-id))
                         returned (when (and held? (not= (held-result-run ticket-id) (get @held-result-notices ticket-id)))
                                    (try (returned-result-step ticket-id (held-result-run ticket-id))
                                         (catch Exception e (log! (str "returned result of " ticket-id " not read: " (.getMessage e))) nil)))
                         pending? (pending-assignment-check? ticket-id)]
                     (cond
                       ;; BOXP-1553 (spec R2): only the returned result is applied, without an agent.
                       (= :apply (:step returned)) (assoc card :returned-result returned)
                       ;; BOXP-918 (codex review of arch#16000): a held result
                       ;; whose run left a start record (an interrupted run that
                       ;; returned its result) still gets the resume check, but
                       ;; only the check: the held work is not run again.
                       (and held? pending?) (assoc card :assignment-check-only? true)
                       held? nil
                       pending? card
                       :else (when-readable nil (fn [] (let [assignee (ticket-assignee ticket-id)]
                               (when (and assignee (not (rev-mismatch? card (ticket-frontmatter ticket-id)))
                                          (not (wait-request-holds? (ticket-frontmatter ticket-id) (now)))
                                          (some? (candidate-action card assignee)))
                                 card)))))))))
         vec)))
;; ---------------------------------------------------------------------------
;; Run workspace pruning (BOXP-209)
;;
;; Runs leave workspace directories and may reuse a previous run worktree.
;; The loop periodically prunes the run workspaces of
;; tickets that have been done for longer than the retention period. A run is
;; only deleted when every checkout in it is clean and all of its local commits
;; exist on GitHub; anything that cannot be verified is kept and logged.
;; ---------------------------------------------------------------------------

(def default-workspace-retention-days 3)
(def default-workspace-prune-interval-seconds 3600)
(def max-unpushed-commits-per-checkout 200)

(defn parse-prune-enabled [value]
  (let [v (some-> value str/trim str/lower-case)]
    (cond
      (or (nil? v) (= "" v)) {:value true}
      (contains? #{"1" "true" "yes" "on"} v) {:value true}
      (contains? #{"0" "false" "no" "off"} v) {:value false}
      :else {:value true :invalid? true})))

(defn parse-bounded-long [value default minimum]
  (if (str/blank? value)
    {:value default}
    (let [parsed (try
                   (Long/parseLong (str/trim value))
                   (catch Exception _ nil))]
      (if (and parsed (>= parsed minimum))
        {:value parsed}
        {:value default :invalid? true}))))

(def warned-prune-settings (atom #{}))

(defn prune-setting [k parse]
  ;; Unlike CODEX_TASK_BOARD_AGENT_IDLE_TIMEOUT_SECONDS, a bad value here must
  ;; not stop the runner: fall back to the default and warn once per value.
  (let [raw (System/getenv k)
        {:keys [value invalid?]} (parse raw)]
    (when (and invalid? (not (contains? @warned-prune-settings [k raw])))
      (swap! warned-prune-settings conj [k raw])
      (log! (str "prune: warning invalid " k "=" (pr-str raw) ", using default " value)))
    value))

(defn workspace-prune-enabled? []
  (prune-setting "CODEX_TASK_BOARD_WORKSPACE_PRUNE" parse-prune-enabled))

(defn workspace-retention-days []
  (prune-setting "CODEX_TASK_BOARD_WORKSPACE_RETENTION_DAYS"
                 #(parse-bounded-long % default-workspace-retention-days 0)))

(defn workspace-prune-interval-seconds []
  (prune-setting "CODEX_TASK_BOARD_WORKSPACE_PRUNE_INTERVAL_SECONDS"
                 #(parse-bounded-long % default-workspace-prune-interval-seconds 1)))

(defn stale-prune-enabled? []
  (prune-setting "CODEX_TASK_BOARD_WORKSPACE_STALE_PRUNE" parse-prune-enabled))
(defn stale-retention-hours []
  (prune-setting "CODEX_TASK_BOARD_WORKSPACE_STALE_RUN_RETENTION_HOURS" #(parse-bounded-long % 12 1)))
(defn keep-latest-runs []
  (prune-setting "CODEX_TASK_BOARD_WORKSPACE_KEEP_LATEST_RUNS" #(parse-bounded-long % 2 1)))

(defn workspaces-dir []
  (fs/path (root) "workspaces"))

(def run-id-timestamp-formatter
  (java.time.format.DateTimeFormatter/ofPattern "yyyyMMdd'T'HHmmss'Z'"))

(defn run-id-instant [run-id]
  ;; Runs created before unique-run-id have no UUID suffix.
  (when-let [[_ timestamp] (re-matches #"^(\d{8}T\d{6}Z)(?:-.+)?$" (str run-id))]
    (try
      (.toInstant (java.time.LocalDateTime/parse timestamp run-id-timestamp-formatter)
                  java.time.ZoneOffset/UTC)
      (catch Exception _ nil))))

(defn stale-run-decision [run-id run-ids now-instant hours keep-latest]
  (let [started (run-id-instant run-id)
        ;; Unparseable run ids are always held separately, so they never consume
        ;; the keep-latest slots of known runs.
        protected (set (take (max 1 keep-latest)
                             (sort-by (juxt run-id-instant str) #(compare %2 %1)
                                      (filter run-id-instant run-ids))))]
    (cond
      (nil? started) {:eligible? false :reason "run-id-timestamp-unparseable"}
      (contains? protected run-id) {:eligible? false :reason "latest-run"}
      (not (.isBefore started (.minus now-instant (java.time.Duration/ofHours hours))))
      {:eligible? false :reason "within-stale-retention"}
      :else {:eligible? true})))

(declare command-result one-line child-directories localllm-coder-run?)

(def regenerable-components
  #{"node_modules" ".terraform" ".cpcache" "__pycache__" ".pytest_cache"
    ".mypy_cache" ".ruff_cache" ".venv" ".next" ".turbo" ".gradle"
    "target" ".shadow-cljs" ".eslintcache"})
(defn ignored-allowed? [path]
  (let [parts (str/split path #"/")]
    (or (some regenerable-components parts)
        (some #{[".clj-kondo" ".cache"] [".lsp" ".cache"]} (partition 2 1 parts)))))

(def studio-dist "apps/kohako-studio/web/dist/")
(def studio-web "apps/kohako-studio/web/")
(def studio-public "apps/kohako-studio/web/public/")
(def studio-inputs ["apps/kohako-studio/web/package.json"
                    "apps/kohako-studio/web/package-lock.json"
                    "apps/kohako-studio/web/vite.config.ts"])

(defn studio-dist-hold [checkout]
  (try
    (let [result (command-result (into ["git" "-C" (str checkout) "ls-files" "-z" "--"]
                                       (conj studio-inputs (subs studio-public 0 (dec (count studio-public)))
                                             (str ":(glob)" studio-web "*.html"))))]
      (if-not (zero? (:exit result))
        "studio-dist-scan-failed git-ls-files"
        (let [tracked (set (str/split (:out result) #"\u0000"))
              missing (some #(when-not (contains? tracked %) %) studio-inputs)
              root (fs/path checkout studio-dist)
              nofollow (into-array java.nio.file.LinkOption [java.nio.file.LinkOption/NOFOLLOW_LINKS])
              comparisons (atom [])
              unknown (fn [rel] (str "ignored-unknown path=" (one-line (str studio-dist rel))))]
          (if missing
            (str "studio-dist-build-input-untracked path=" (one-line missing))
            (letfn [(visit [path rel]
                      (cond
                        (java.nio.file.Files/isDirectory path nofollow)
                        (some (fn [entry]
                                (visit entry (str rel (when-not (empty? rel) "/") (fs/file-name entry))))
                              (sort-by str (fs/list-dir path)))

                        (not (java.nio.file.Files/isRegularFile path nofollow)) (unknown rel)
                        (> (long (java.nio.file.Files/getAttribute path "unix:nlink" nofollow)) 1) (unknown rel)
                        ;; Top-level HTML is a Vite entry output when the same-named
                        ;; entry source is tracked next to vite.config.ts (e.g. a new
                        ;; candidates.html page); any other HTML stays unknown.
                        (or (contains? #{"index.html" "studio.html" "live2d.html"} rel)
                            (and (re-matches #"[^/]+\.html" rel)
                                 (contains? tracked (str studio-web rel)))
                            (re-matches #"assets/[^/]+-[A-Za-z0-9_-]{8}\.[A-Za-z0-9]+" rel)) nil
                        :else
                        (let [public (fs/path checkout (str studio-public rel))]
                          (if (and (contains? tracked (str studio-public rel))
                                   (java.nio.file.Files/isRegularFile public nofollow)
                                   (= (java.nio.file.Files/size path) (java.nio.file.Files/size public)))
                            (do (swap! comparisons conj [path public rel]) nil)
                            (unknown rel)))))]
              (or (visit root "")
                  (some (fn [[path public rel]]
                          (when (not= -1 (java.nio.file.Files/mismatch path public)) (unknown rel)))
                        @comparisons)))))))
    (catch Exception e (str "studio-dist-scan-failed " (one-line (.getMessage e))))))

(def bff-dist "apps/kohako-studio/bff/dist/")
(def bff-src "apps/kohako-studio/bff/src/")
(def bff-web "apps/kohako-studio/bff/")
(def bff-inputs ["apps/kohako-studio/bff/package.json"
                 "apps/kohako-studio/bff/package-lock.json"
                 "apps/kohako-studio/bff/tsconfig.json"])

(def bff-tsconfig-top-keys #{:compilerOptions :include :exclude})
;; compilerOptions that do not change which files tsc writes under outDir.
(def bff-tsconfig-option-keys
  #{:target :module :moduleResolution :strict :skipLibCheck :outDir :rootDir :types
    :esModuleInterop :forceConsistentCasingInFileNames :lib})
(def bff-tsconfig-excludes #{"src/**/*.test.ts" "src/**/*.fixture.ts"})

(defn bff-dist-hold [checkout]
  (try
    (let [result (command-result (into ["git" "-C" (str checkout) "ls-files" "-z" "--"]
                                       (conj bff-inputs (subs bff-src 0 (dec (count bff-src))))))]
      (if-not (zero? (:exit result))
        "bff-dist-scan-failed git-ls-files"
        (let [tracked (set (str/split (:out result) #"\u0000"))
              missing (some #(when-not (contains? tracked %) %) bff-inputs)
              nofollow (into-array java.nio.file.LinkOption [java.nio.file.LinkOption/NOFOLLOW_LINKS])
              unknown (fn [rel] (str "ignored-unknown path=" (one-line (str bff-dist rel))))]
          (if missing
            (str "bff-dist-build-input-untracked path=" (one-line missing))
            (let [config (json/parse-string (slurp (str (fs/path checkout (last bff-inputs)))) true)
                  opts (:compilerOptions config)]
              ;; Fail closed: only a config whose emit set is exactly the
              ;; tracked src/**/*.ts (minus test/fixture/.d.ts, which the scan
              ;; below rejects) is accepted. Unknown keys such as noEmit,
              ;; extends, files or a narrower include could mean an existing
              ;; dist file is not reproducible by tsc.
              (if (or (not (map? config)) (not (map? opts))
                      (not (every? bff-tsconfig-top-keys (keys config)))
                      (not (every? bff-tsconfig-option-keys (keys opts)))
                      (not= "dist" (:outDir opts)) (not= "src" (:rootDir opts))
                      (not= ["src/**/*.ts"] (:include config))
                      (not (every? bff-tsconfig-excludes (:exclude config []))))
                "bff-dist-tsconfig-unsupported"
                (letfn [(visit [path rel]
                          (cond
                            (java.nio.file.Files/isDirectory path nofollow)
                            (some (fn [entry] (visit entry (str rel (when-not (empty? rel) "/") (fs/file-name entry))))
                                  (sort-by str (fs/list-dir path)))
                            (not (java.nio.file.Files/isRegularFile path nofollow)) (unknown rel)
                            (not= 1 (long (java.nio.file.Files/getAttribute path "unix:nlink" nofollow))) (unknown rel)
                            :else (let [stem (second (re-matches #"(.+)\.js" rel))]
                                    (when-not (and stem (not (re-find #"\.(test|fixture|d)$" stem))
                                                   (contains? tracked (str bff-src stem ".ts")))
                                      (unknown rel)))))]
                  (visit (fs/path checkout bff-dist) ""))))))))
    (catch Exception e (str "bff-dist-scan-failed " (one-line (.getMessage e))))))

(defn bff-dist-orphan-at?
  "True when an output under bff/dist has no matching source in `rev`, or the
  check cannot be made."
  [checkout rev]
  (try
    (let [tree (command-result ["git" "-C" (str checkout) "ls-tree" "-r" "-z" "--name-only" rev "--" bff-src])
          sources (set (str/split (:out tree) #"\u0000"))
          root (fs/path checkout bff-dist)]
      (or (not (zero? (:exit tree)))
          (boolean (some (fn [f]
                           (let [rel (str (fs/relativize root f))
                                 stem (second (re-matches #"(.+)\.js" rel))]
                             (not (and stem (contains? sources (str bff-src stem ".ts"))))))
                         (filter #(fs/regular-file? % {:nofollow-links true})
                                 (file-seq (fs/file root)))))))
    (catch Exception _ true)))

(defn checkout-in-localllm-coder-run?
  "BOXP-1093 spec 閉じ込め 7 (2026-12-07 codex review P0): true when `checkout`
  lies in <workspaces>/<ticket>/<run>/ of a localllm-coder run. Unknown
  (unresolvable path) counts as true, so the stricter rule applies."
  [checkout]
  (try
    (let [ws (fs/real-path (workspaces-dir))
          real (fs/real-path checkout)]
      (if-not (fs/starts-with? real ws)
        false
        (let [[ticket run] (map str (seq (fs/relativize ws real)))]
          (if (and ticket run) (localllm-coder-run? ticket run) true))))
    (catch Exception _ true)))

(defn inspect-ignored [checkout repo]
  ;; NUL output avoids ambiguity from quoted names and embedded newlines.
  (let [result (command-result ["git" "-C" (str checkout) "status" "--porcelain" "-z" "--ignored=matching"])]
    (if-not (zero? (:exit result))
      "git-error"
      (let [paths (keep #(when (str/starts-with? % "!! ") (subs % 3))
                        (str/split (:out result) #"\u0000"))
            ;; BOXP-1093 spec 閉じ込め 7 (2026-12-07 codex review P0): in a
            ;; localllm-coder run no ignored name is known regenerable — the
            ;; model may keep its only diagnostics under target/ or
            ;; node_modules/ — so every ignored entry keeps the checkout, in
            ;; every caller (done/stale prune, salvage, dist drop).
            coder? (and (seq paths) (checkout-in-localllm-coder-run? checkout))
            unknown (if coder?
                      (first paths)
                      (some #(when-not (or (ignored-allowed? %) (= studio-dist %) (= bff-dist %)) %) paths))]
        (cond
          unknown (str "ignored-unknown path=" (one-line unknown))
          :else (or (when (some #{studio-dist} paths)
                      (if (= repo "boxp/arch") (studio-dist-hold checkout)
                          (str "ignored-unknown path=" studio-dist)))
                    (when (some #{bff-dist} paths)
                      (if (= repo "boxp/arch") (bff-dist-hold checkout)
                          (str "ignored-unknown path=" bff-dist)))))))))

(defn outside-checkout-hold
  "First file, symlink or special entry in the run directory that does not
  belong to any checkout. Agents sometimes leave notes or outputs next to the
  checkouts; git cannot vouch for them, so a stale run holding one is kept."
  [run-path checkout-paths]
  (let [checkouts (set (map str checkout-paths))]
    (letfn [(visit [dir]
              (some (fn [entry]
                      (cond
                        (contains? checkouts (str entry)) nil
                        (fs/directory? entry {:nofollow-links true}) (visit entry)
                        :else (str "outside-checkout path=" (one-line (str (fs/relativize run-path entry))))))
                    (sort-by str (fs/list-dir dir))))]
      (try (visit run-path)
           (catch Exception e (str "outside-checkout-scan-failed " (one-line (.getMessage e))))))))

(defn stale-process-hold
  ;; Fail closed: when mountinfo or the process table cannot be read, or a
  ;; live process cwd cannot be resolved, hold the run instead of deleting.
  ;; CODEX_TASK_BOARD_PRUNE_PROC_ROOT / _MOUNTINFO only redirect the scan for
  ;; fixture tests; the decision logic and fail-closed rules are unchanged.
  ([run-real] (stale-process-hold run-real {}))
  ([run-real opts] (stale-process-hold run-real
                                  (or (not-empty (System/getenv "CODEX_TASK_BOARD_PRUNE_MOUNTINFO")) "/proc/self/mountinfo")
                                  (or (not-empty (System/getenv "CODEX_TASK_BOARD_PRUNE_PROC_ROOT")) "/proc")
                                  opts))
  ([run-real mountinfo-path proc-root] (stale-process-hold run-real mountinfo-path proc-root {}))
  ([run-real mountinfo-path proc-root {:keys [deep?]}]
   (let [inside? (fn [path] (try (fs/starts-with? (fs/path path) run-real) (catch Exception _ false)))
         unescape (fn [s] (str/replace s #"\\([0-7]{3})" (fn [[_ oct]] (str (char (Integer/parseInt oct 8))))))
         ;; procfs reports size 0; bb slurp fails on it with "Invalid argument",
         ;; so read the bytes directly.
         mountinfo (try (String. (java.nio.file.Files/readAllBytes (fs/path mountinfo-path)) "UTF-8")
                        (catch Exception _ nil))
         mounts (when mountinfo
                  (map #(nth (str/split % #" ") 4 nil) (str/split-lines mountinfo)))
         procs (try (doall (filter #(re-matches #"[0-9]+" (fs/file-name %)) (fs/list-dir proc-root)))
                    (catch Exception _ nil))
         ;; BOXP-1136 §6.3 (H13): for Archive runs also the process root, its
         ;; open files and its arguments. A part the fixture or a gone process
         ;; lacks counts as empty; any other read failure is unknown.
         run-str (str run-real)
         deep-inside? (fn [entry]
                        (let [opt (fn [f] (try (f) (catch java.nio.file.NoSuchFileException _ nil)))
                              root (opt #(str (fs/real-path (fs/path entry "root"))))
                              fds (opt #(doall (keep (fn [fd] (opt (fn [] (str (java.nio.file.Files/readSymbolicLink fd)))))
                                                     (fs/list-dir (fs/path entry "fd")))))
                              args (opt #(str/split (String. (java.nio.file.Files/readAllBytes (fs/path entry "cmdline")) "UTF-8") #"\x00"))]
                          (or (and root (inside? root))
                              (some #(and (str/starts-with? % "/") (inside? %)) fds)
                              (some #(str/includes? % run-str) args))))
         proc-state (fn [entry]
                      (try (if (or (inside? (str (fs/real-path (fs/path entry "cwd"))))
                                   (and deep? (deep-inside? entry))) :inside :outside)
                           (catch java.nio.file.NoSuchFileException _
                             ;; Process exited, or its cwd was deleted.
                             (if (fs/exists? entry) :outside :gone))
                           (catch Exception _ :unknown)))]
     (cond
       (or (nil? mountinfo) (str/blank? mountinfo)) "mount-info-unavailable"
       (some nil? mounts) "mount-info-unparseable"
       (some #(inside? (unescape %)) mounts) "mount-present"
       (or (nil? procs) (empty? procs)) "process-scan-unavailable"
       :else (let [states (map proc-state procs)]
               (cond
                 (some #{:inside} states) "process-active"
                 (some #{:unknown} states) "process-cwd-unreadable"
                 :else nil))))))

(defn parse-closed-date [value]
  (try
    (java.time.LocalDate/parse (str/replace (str/trim (str value)) #"^[\"']|[\"']$" ""))
    (catch Exception _ nil)))

(defn prune-ticket-decision
  "Ticket-level eligibility from frontmatter. `closed` alone is not trusted:
  reopened tickets keep a stale `closed`, so it only counts with status done."
  [frontmatter today-date retention-days]
  (let [status (some-> (:status frontmatter) str/trim)
        closed (parse-closed-date (:closed frontmatter))]
    (cond
      (nil? frontmatter) {:eligible? false :reason "ticket-missing"}
      (not= "done" status) {:eligible? false :reason "not-done"}
      (nil? closed) {:eligible? false :reason "closed-missing"}
      (.isAfter closed (.minusDays today-date retention-days))
      {:eligible? false :reason "within-retention"}
      :else {:eligible? true})))

(defn prune-run-decision
  "Run-level eligibility. The run-id timestamp keeps the grace period for a
  ticket that was reopened and finished again while `closed` stayed old."
  [run-id now-instant retention-days]
  (let [started (run-id-instant run-id)]
    (cond
      (nil? started) {:eligible? false :reason "run-id-timestamp-unparseable"}
      (.isAfter started (.minus now-instant (java.time.Duration/ofDays retention-days)))
      {:eligible? false :reason "within-retention"}
      :else {:eligible? true})))

(defn github-repo-from-remote-url [url]
  (when-let [[_ owner repo]
             (re-find #"^(?:(?:https?|ssh|git)://(?:[^@/\s]+@)?|[^@/\s]+@)github\.com[:/]([A-Za-z0-9_.-]+)/([A-Za-z0-9_.-]+?)(?:\.git)?/?$"
                      (str/trim (str url)))]
    (str owner "/" repo)))

(defn command-result
  "Runs a command without throwing. Timeouts and spawn failures are reported
  as a non-zero exit so callers treat them as `could not verify`."
  ([args] (command-result args {}))
  ([args {:keys [timeout-seconds] :or {timeout-seconds 120}}]
   (try
     (let [proc (p/process args {:out :string
                                 :err :string
                                 :extra-env {"GIT_OPTIONAL_LOCKS" "0"}})
           result (deref proc (* 1000 timeout-seconds) ::timeout)]
       (if (= ::timeout result)
         (do
           (p/destroy-tree proc)
           {:exit -1 :out "" :err (str "timed out after " timeout-seconds "s")})
         {:exit (:exit result) :out (or (:out result) "") :err (or (:err result) "")}))
     (catch Exception e
       {:exit -1 :out "" :err (str (.getMessage e))}))))

(defn workspace-metrics-enabled? []
  (prune-setting "CODEX_TASK_BOARD_WORKSPACE_METRICS" parse-prune-enabled))

(defn workspace-metrics-write! [event]
  (when (workspace-metrics-enabled?)
    (try
      (let [path (fs/path (root) "metrics" "workspace-capacity.edn")]
        (fs/create-dirs (fs/parent path))
        (spit (str path) (str (pr-str (assoc event :at (now-str))) "\n") :append true))
      (catch Exception e (log! (str "workspace-metrics: warning " (.getMessage e)))))))

(defn record-workspace-prepare! [ticket-id run-id worktree]
  (when (workspace-metrics-enabled?)
    (try
      (let [mode (cond (:carryover worktree) :carryover (:reused-from worktree) :reuse
                       (:missing worktree) :missing (:worktree-failed worktree) :failed :else :new-checkout)
            tree (when (= mode :new-checkout)
                   (command-result ["git" "-C" (:path worktree) "ls-tree" "-r" "-l" "-z" "HEAD"] {:timeout-seconds 60}))
            sizes (when (and tree (zero? (:exit tree)))
                    (map #(when-let [[_ n] (re-find #"^\d+ blob [0-9a-f]+\s+(\d+)\t" %)] (Long/parseLong n))
                         (filter #(re-find #"^\d+ blob " %) (str/split (:out tree) #"\u0000"))))
            bytes (cond (contains? #{:carryover :reuse} mode) 0
                        (and tree (zero? (:exit tree)) (every? some? sizes)) (reduce + 0 sizes)
                        :else nil)]
        (let [metrics {:mode mode :new-bytes-est bytes :new-bytes-basis (cond (contains? #{:carryover :reuse} mode) "worktree-move-no-copy" (some? bytes) "git-ls-tree-blob-sum" :else "unavailable")
                       :moved (boolean (:reused-from worktree))}]
          (workspace-metrics-write! (merge {:event :workspace-prepare :ticket ticket-id :run run-id :repo (:repo worktree)
                                           :reason (:reuse-fallback worktree) :reused-from (:reused-from worktree)}
                                          (when-let [r (:reuse-base-reason worktree)] {:reuse-base-reason r}) metrics))
          metrics))
      (catch Exception e (log! (str "workspace-metrics: warning " (.getMessage e)))))))

(defn one-line [text]
  ;; Keeps every prune log entry on a single line.
  (str/trim (str/replace (str text) #"\s+" " ")))

(defn github-commit-status
  "Returns :exists, :missing or :unknown. Local remote-tracking refs are often
  stale, so GitHub is asked directly; results are cached for one prune pass."
  [cache repo sha]
  (let [k [repo sha]]
    (or (get @cache k)
        (let [{:keys [exit out err]} (command-result
                                      ["gh" "api" (str "repos/" repo "/commits/" sha) "--jq" ".sha"]
                                      {:timeout-seconds 60})
              status (cond
                       (and (zero? exit) (= sha (str/trim out))) :exists
                       (re-find #"HTTP (404|422)" (str err out)) :missing
                       :else :unknown)]
          (swap! cache assoc k status)
          status))))

(defn github-default-branch
  "GitHub's default branch name for `repo`, or nil when it cannot be read.
  Cached for one prune pass."
  [cache repo]
  (let [k [:default-branch repo]]
    (if (contains? @cache k)
      (get @cache k)
      (let [{:keys [exit out]} (command-result ["gh" "api" (str "repos/" repo) "--jq" ".default_branch"]
                                               {:timeout-seconds 60})
            branch (str/trim (str out))
            v (when (and (zero? exit) (re-matches #"[A-Za-z0-9._/-]+" branch) (not (str/includes? branch ".."))) branch)]
        (when v (swap! cache assoc k v))
        v))))

(defn github-on-default-branch
  "Returns :yes when `sha` is an ancestor of (or equal to) the tip of GitHub's
  `branch`, so a fresh clone contains it; :no when GitHub says otherwise
  (diverged, behind or unknown commit); :unknown when GitHub cannot be asked."
  [cache repo branch sha]
  (let [k [:on-default repo branch sha]]
    (or (get @cache k)
        (let [{:keys [exit out err]} (command-result
                                      ["gh" "api" (str "repos/" repo "/compare/" sha "..." branch) "--jq" ".status"]
                                      {:timeout-seconds 60})
              status (cond
                       (and (zero? exit) (#{"ahead" "identical"} (str/trim out))) :yes
                       (and (zero? exit) (#{"behind" "diverged"} (str/trim out))) :no
                       (re-find #"HTTP (404|422)" (str err out)) :no
                       :else :unknown)]
          (swap! cache assoc k status)
          status))))

(declare localllm-coder-run?)

(defn localllm-coder-workspace-run
  "[ticket run] when `dir` lies in the workspace of a localllm-coder run."
  [dir]
  (try
    (let [ws (fs/real-path (workspaces-dir))
          real (fs/real-path dir)]
      (when (and (fs/starts-with? real ws) (not= real ws))
        (let [[ticket run] (map str (seq (fs/relativize ws real)))]
          (when (and ticket run (localllm-coder-run? ticket run)) [ticket run]))))
    (catch Exception _ nil)))

(defn localllm-coder-checkout-untrusted
  "BOXP-1093 spec 閉じ込め 7「runner はモデルの git 設定で git を動かさない」
  (2026-12-07 codex review P0): in a localllm-coder workspace a checkout is
  trusted only when its `.git` is a small regular file (no symlink, decided
  without running git) naming a git dir outside the runner root, i.e. one the
  runner made in the shared clone and the sandbox cannot write (every writable
  path of the sandbox is under the root). Anything else (a repository the model
  created, a `.git` it replaced) carries configuration the model controls
  (core.fsmonitor, filters, ...), so git must not run there. Returns the
  reason, or nil when trusted."
  [checkout]
  (let [entry (fs/path checkout ".git")]
    (cond
      (fs/sym-link? entry) "git-entry-symlink"
      (fs/directory? entry {:nofollow-links true}) "git-dir-in-workspace"
      :else
      (let [text (localllm-coder-read-small entry 4096)
            [_ target] (when text (re-matches #"gitdir: (/[^\n]*)\n?" text))
            real (when target (try (fs/real-path target) (catch Exception _ nil)))]
        (cond
          (nil? target) "gitfile-unreadable"
          (or (nil? real) (not (fs/directory? real))) "gitdir-missing"
          (fs/starts-with? real (fs/real-path (root))) "gitdir-inside-runner-root"
          :else nil)))))

(defn find-checkouts
  "Directories under `dir` that contain `.git` (file or directory), deepest
  first. Symlinks are not followed and `.git` itself is not descended into,
  but the rest of a checkout is: a clone nested inside another checkout (for
  example one the parent gitignores) is invisible to the parent's
  `git status` and has to be inspected on its own."
  [dir]
  (let [found (volatile! [])]
    (letfn [(git-entry? [entry] (= ".git" (fs/file-name entry)))
            (visit [current]
              (let [entries (fs/list-dir current)]
                (when (some git-entry? entries)
                  (vswap! found conj current))
                ;; Keep walking below a checkout; only `.git` is skipped.
                (doseq [entry entries
                        :when (and (not (git-entry? entry))
                                   (fs/directory? entry {:nofollow-links true}))]
                  (visit entry))))]
      (visit dir))
    ;; Every pass that runs git on a run's checkouts finds them here first, so
    ;; a localllm-coder workspace holding an untrusted checkout stops each of
    ;; them before any git runs (callers hold or skip the run on the throw).
    (when (localllm-coder-workspace-run dir)
      (doseq [co @found]
        (when-let [reason (localllm-coder-checkout-untrusted co)]
          (throw (ex-info (str "localllm-coder-untrusted-checkout reason=" reason
                               " path=" (one-line (str (fs/relativize dir co))))
                          {:category "localllm-coder-untrusted-checkout"})))))
    ;; Deepest first so a nested worktree is detached before its parent goes.
    (vec (sort-by (fn [path] [(- (count (seq (fs/path path)))) (str path)]) @found))))

(declare dehydrated-marker dehydrated-present?)

(defn inspect-checkout
  "Returns {:hold reason} when the checkout must be kept, otherwise its repo
  and, for a worktree of a repository outside the run, :external-common-dir."
  [run-real checkout gh-cache]
  (let [git (fn [& args] (command-result (into ["git" "-C" (str checkout)] args)))
        toplevel (git "rev-parse" "--show-toplevel")
        git-dir (git-path checkout "--git-dir")
        common-dir (git-path checkout "--git-common-dir")]
    (cond
      (or (not (zero? (:exit toplevel))) (nil? git-dir) (nil? common-dir))
      {:hold "git-error"}

      (not= (fs/real-path (str/trim (:out toplevel))) (fs/real-path checkout))
      {:hold "git-toplevel-mismatch"}

      (let [marker (dehydrated-marker checkout)]
        (and marker (fs/exists? marker {:nofollow-links true}) (dehydrated-present? checkout marker)))
      {:hold "dehydrated-path-present"}

      :else
      (let [git-dir (fs/real-path git-dir)
            common-dir (fs/real-path common-dir)
            linked? (not= git-dir common-dir)
            ;; A clone whose git dir lives in the run loses every local ref
            ;; and reflog when the run is deleted, so all of them count. A
            ;; worktree only loses its own HEAD and that HEAD's reflog.
            owned-clone? (and (not linked?) (fs/starts-with? git-dir run-real))
            status (git "status" "--porcelain")
            origin (git "remote" "get-url" "origin")
            repo (when (zero? (:exit origin))
                   (github-repo-from-remote-url (:out origin)))
            stash (when owned-clone?
                    (git "rev-parse" "--verify" "--quiet" "refs/stash"))
            ;; Commits dropped by reset, amend or rebase stay recoverable
            ;; through the reflog until the run is deleted.
            reflog (apply git "log" "-g" "--format=%H" (if owned-clone? ["--all"] ["HEAD"]))
            reflog-shas (distinct (remove str/blank? (str/split-lines (:out reflog))))
            rev-list (apply git "rev-list"
                            (str "--max-count=" (inc max-unpushed-commits-per-checkout))
                            (concat ["HEAD"]
                                    (if owned-clone? ["--all" "--reflog"] reflog-shas)
                                    ["--not" "--remotes"]))
            ;; Remote-tracking refs can be stale or belong to another remote,
            ;; so they are no proof by themselves: the tips are always checked
            ;; on GitHub, which also covers every ancestor.
            tips (apply git "rev-parse" "HEAD"
                        (when owned-clone? ["--branches"]))
            shas (distinct (remove str/blank? (concat (str/split-lines (:out tips))
                                                      reflog-shas
                                                      (str/split-lines (:out rev-list)))))]
        (cond
          (not (zero? (:exit status))) {:hold "git-error"}
          (not (str/blank? (:out status))) {:hold "uncommitted-changes"}
          (nil? repo) {:hold "origin-not-github"}
          (and stash (zero? (:exit stash))) {:hold "stash-present"}
          (some #(not (zero? (:exit %))) [tips reflog rev-list]) {:hold "git-error"}
          (> (count shas) max-unpushed-commits-per-checkout) {:hold "too-many-unpushed-commits"}
          :else
          (or (some (fn [sha]
                      (case (github-commit-status gh-cache repo sha)
                        :exists nil
                        ;; BOXP-1135: what the hold class needs; the hold itself
                        ;; is decided here alone.
                        :missing {:hold (str "commit-not-on-github sha=" sha)
                                  :unpushed {:repo repo :shas (vec shas)}}
                        {:hold (str "github-check-failed sha=" sha)}))
                    shas)
              {:repo repo
               :external-common-dir (when (and linked?
                                               (not (fs/starts-with? common-dir run-real)))
                                      (str common-dir))}))))))

;; BOXP-1135 (spec codex-workspace-cleanup §3, design C3): the class of a
;; checkout held by commit-not-on-github. A record only: nothing below changes
;; whether a run is held, and any failure gives "unknown".
(def hold-class-max-candidates 50)
;; Git work for one checkout's class stops here (record only: never stall prune).
(def hold-class-git-seconds 60)
(def hold-class-rank {"U1" 1 "U2" 2 "unknown" 3 "U3" 4})

(defn hold-class-max-lookups []
  (prune-setting "CODEX_TASK_BOARD_HOLD_CLASS_MAX_LOOKUPS" #(parse-bounded-long % 300 0)))

(defn github-repo-status
  "Returns :exists, :missing (HTTP 404) or :unknown for `repo` itself. Cached
  for one prune pass; a readable default branch also seeds its cache."
  [cache repo]
  (let [k [:repo-status repo]]
    (or (get @cache k)
        (let [{:keys [exit out err]} (command-result ["gh" "api" (str "repos/" repo) "--jq" ".default_branch"]
                                                     {:timeout-seconds 60})
              branch (str/trim (str out))
              status (cond (zero? exit) :exists
                           (re-find #"HTTP 404" (str err out)) :missing
                           :else :unknown)]
          (when (and (= :exists status) (re-matches #"[A-Za-z0-9._/-]+" branch) (not (str/includes? branch "..")))
            (swap! cache assoc [:default-branch repo] branch))
          (swap! cache assoc k status)
          status))))

(defn hold-class-fixture-path?
  "A checkout under the run's tmp/ or below a nested workspaces/ directory."
  [run-real checkout]
  (let [parts (map str (seq (fs/relativize run-real (fs/real-path checkout))))]
    (or (= "tmp" (first parts)) (boolean (some #{"workspaces"} parts)))))

(defn parse-ls-tree-z
  "path -> object id from `git ls-tree -r -z`."
  [out]
  (into {} (keep (fn [entry]
                   (let [[meta path] (str/split entry #"\t" 2)
                         [_ _ object] (str/split (str meta) #" ")]
                     (when (and path object) [path object]))))
        (remove str/blank? (str/split out #"\u0000"))))

(defn parse-diff-tree-z
  "[status dst-object path] from `git diff-tree -r -z --no-renames`."
  [out]
  (->> (str/split out #"\u0000")
       (remove str/blank?)
       (partition 2)
       (map (fn [[meta path]]
              (let [[_ _ _ dst status] (str/split (str meta) #" ")]
                [(subs (str status) 0 (min 1 (count (str status)))) dst path])))))

(defn unpushed-hold-class
  "fixture, U1, U2, U3 or unknown for a checkout held by commit-not-on-github.
  `unpushed` is what inspect-checkout found: {:repo :shas}."
  [{:keys [gh-cache class-budget]} run-real checkout {:keys [repo shas]}]
  (try
    (let [deadline (+ (System/nanoTime) (* hold-class-git-seconds 1000000000))
          git (fn [& args]
                (let [left (quot (- deadline (System/nanoTime)) 1000000000)]
                  (when (< left 1) (throw (ex-info "hold class time limit" {})))
                  (command-result (into ["git" "-C" (str checkout)] args) {:timeout-seconds left})))
          out! (fn [r] (if (zero? (:exit r)) (:out r) (throw (ex-info "git failed" {}))))
          budget (or class-budget (atom 0))
          ;; Only lookups not answered earlier in this pass use the budget.
          lookup (fn [k f] (cond (contains? @gh-cache k) (f)
                                 (pos? @budget) (do (swap! budget dec) (f))
                                 :else ::budget))
          status (fn [sha] (lookup [repo sha] #(github-commit-status gh-cache repo sha)))]
      (cond
        (hold-class-fixture-path? run-real checkout) "fixture"
        (or (nil? repo) (empty? shas)) "unknown"
        :else
        (let [repo-status (lookup [:repo-status repo] #(github-repo-status gh-cache repo))
              statuses (when (= :exists repo-status) (into {} (map (fn [s] [s (status s)]) shas)))
              candidates (set (remove #(= :exists (get statuses %)) shas))]
          (cond
            (= :missing repo-status) "fixture"
            (not= :exists repo-status) "unknown"
            (some #{::budget} (vals statuses)) "unknown"
            (or (empty? candidates) (> (count candidates) hold-class-max-candidates)) "unknown"
            :else
            (let [head (str/trim (out! (git "rev-parse" "--verify" "HEAD^{commit}")))
                  default (let [b (lookup [:default-branch repo] #(github-default-branch gh-cache repo))]
                            (when (string? b) b))
                  default-ref (when default (git "rev-parse" "--verify" "--quiet" (str "refs/remotes/origin/" default "^{commit}")))
                  default-sha (when (and default-ref (zero? (:exit default-ref))) (not-empty (str/trim (:out default-ref))))
                  ref-statuses (into {} (map (fn [s] [s (if (contains? statuses s) (get statuses s) (status s))]))
                                     (distinct (remove nil? [head default-sha])))]
              (if (some #{::budget} (vals ref-statuses))
                "unknown"
                (let [refs (sort (keep (fn [[s st]] (when (= :exists st) s)) ref-statuses))
                      ref-trees (set (map #(str/trim (out! (git "rev-parse" (str % "^{tree}")))) refs))
                      ref-objects (mapv #(parse-ls-tree-z (out! (git "ls-tree" "-r" "-z" "--full-tree" %))) refs)
                      classify (fn [c]
                                 (let [[_ parent] (str/split (str/trim (out! (git "rev-list" "--parents" "-n" "1" c))) #" ")
                                       tree (str/trim (out! (git "rev-parse" (str c "^{tree}"))))]
                                   (cond
                                     (and parent (not (contains? candidates parent)) (not= :exists (status parent))) "unknown"
                                     (contains? ref-trees tree) "U1"
                                     :else
                                     (let [changed (filter #(contains? #{"A" "M" "T"} (first %))
                                                           (parse-diff-tree-z
                                                            (out! (apply git "diff-tree" "-r" "-z" "--no-renames" "--no-commit-id"
                                                                         (if parent [parent c] ["--root" c])))))]
                                       (cond
                                         (empty? changed) "U2"
                                         (empty? refs) "unknown"
                                         (every? (fn [[_ object path]] (some #(= object (get % path)) ref-objects)) changed) "U2"
                                         :else "U3")))))]
                  (apply max-key hold-class-rank (map classify (sort candidates))))))))))
    (catch Exception _ "unknown")))

(defn hold-reason-with-class
  "The checkout's hold reason, with ` class=<class>` after a commit-not-on-github reason."
  [ctx run-real held]
  (let [reason (str (:hold held))]
    (if (str/starts-with? reason "commit-not-on-github ")
      (str reason " class=" (if-let [u (:unpushed held)]
                              (unpushed-hold-class ctx run-real (:path held) u)
                              "unknown"))
      reason)))

(defn localllm-coder-run?
  "True when the run dir carries the localllm-coder route marker or evidence."
  [ticket-id run-id]
  (let [d (run-dir ticket-id run-id)]
    (boolean (some #(fs/exists? (fs/path d %) {:nofollow-links true}) [localllm-coder-route-marker "localllm-coder.edn"]))))

(defn safe-run-workspace-path?
  "True only when `run-path` really is <root>/workspaces/<ticket>/<run-id>."
  [ticket-id run-id run-path]
  (and (fs/directory? run-path {:nofollow-links true})
       (= (fs/real-path run-path)
          (fs/path (fs/real-path (workspaces-dir)) ticket-id run-id))))

(defn prune-run-branch!
  "Deletes the run's own branch from the source repository only when its tip
  and every commit in its reflog (which goes away with the branch) are on
  GitHub. Branches with any other name are never touched."
  [{:keys [dry-run? gh-cache stats]} common-dir repo branch]
  (let [git (fn [& args] (command-result (into ["git" "--git-dir" common-dir] args)))
        ref (str "refs/heads/" branch)
        tip (git "rev-parse" "--verify" "--quiet" ref)
        sha (str/trim (:out tip))
        on-github? (fn [sha] (= :exists (github-commit-status gh-cache repo sha)))
        keep! (fn [reason] (log! (str "prune: keep-branch " common-dir " " branch " reason=" reason)))]
    (when (and (zero? (:exit tip)) (not (str/blank? sha)))
      (if-let [reason (if-not (on-github? sha)
                        (str "tip-not-on-github sha=" sha)
                        (let [reflog (git "log" "-g" "--format=%H" ref)
                              reflog-shas (distinct (remove str/blank? (str/split-lines (:out reflog))))]
                          (cond
                            (not (zero? (:exit reflog))) "git-error"
                            (> (count reflog-shas) max-unpushed-commits-per-checkout) "too-many-reflog-commits"
                            :else (some #(when-not (on-github? %)
                                           (str "reflog-commit-not-on-github sha=" %))
                                        reflog-shas))))]
        (keep! reason)
        (if dry-run?
          (do
            (swap! stats update :branches inc)
            (log! (str "prune: delete-branch " common-dir " " branch " (dry-run)")))
          (let [deleted (git "branch" "-D" branch)]
            (if (zero? (:exit deleted))
              (do
                (swap! stats update :branches inc)
                (log! (str "prune: delete-branch " common-dir " " branch)))
              (keep! (str "branch-delete-failed " (one-line (:err deleted)))))))))))

(defn delete-run-workspace!
  "Returns nil on success or a hold reason when the run could not be removed."
  ([ctx run-path checkouts] (delete-run-workspace! ctx run-path checkouts (constantly nil)))
  ([{:keys [affected-repos]} run-path checkouts before-delete]
  (or (some (fn [{:keys [path external-common-dir]}]
              (when external-common-dir
                (swap! affected-repos conj external-common-dir)
                (let [removed (command-result
                               ["git" "--git-dir" external-common-dir
                                "worktree" "remove" "--force" (str path)]
                               {:timeout-seconds 600})]
                  (when-not (zero? (:exit removed))
                    (str "worktree-remove-failed checkout=" path " " (one-line (:err removed)))))))
            checkouts)
      ;; BOXP-1136 §6.3 (H14): worktree removal can take up to 600s, so the
      ;; caller may look at the ticket once more before the rest goes.
      (before-delete)
      (try
        (fs/delete-tree run-path)
        nil
        (catch Exception e
          (str "delete-failed " (one-line (.getMessage e))))))))

(defn ticket-frontmatter-or-nil [ticket-id]
  ;; `ticket-frontmatter` exits the process on a missing file; pruning also
  ;; visits workspace directories whose ticket no longer exists.
  (let [path (ticket-path ticket-id)]
    (when (fs/exists? path)
      (try
        ;; BOXP-1434: nil for an unreadable ticket too, so nothing of it is pruned.
        (ticket-frontmatter ticket-id)
        (catch Exception _ nil)))))

(defn board-card-entries
  "The ticket's cards as {:lane heading :line card} (empty when it has no
  card), or nil when the board cannot be read. Unlike parse-board-cards this
  also sees lanes the runner does not manage, such as Draft and Archive."
  [ticket-id]
  (try
    (let [path (board-path)]
      (when (fs/exists? path)
        ;; board-mutex keeps a half-written board from this JVM out of the read.
        (let [lines (locking board-mutex
                      (str/split-lines (slurp (str path))))]
          (:cards (reduce (fn [{:keys [lane] :as acc} line]
                            (if-let [[_ heading] (re-matches #"##\s+(.*?)\s*" line)]
                              (assoc acc :lane heading)
                              (cond-> acc
                                (and (card-line? line) (= ticket-id (ticket-id-from-card line)))
                                (update :cards conj {:lane lane :line line}))))
                          {:lane nil :cards []}
                          lines)))))
    (catch Exception _ nil)))

(defn board-card-lanes
  "Headings of the lanes holding the ticket's cards (empty when it has no
  card), or nil when the board cannot be read."
  [ticket-id]
  (some->> (board-card-entries ticket-id) (mapv :lane)))

(defn archive-done-enabled? []
  (not= "off" (some-> (System/getenv "CODEX_TASK_BOARD_PRUNE_ARCHIVE_DONE") str/trim str/lower-case)))

(defn settled-card-lane
  "BOXP-1136 (spec codex-workspace-cleanup §6): \"Done\" for a card in the Done
  lane, \"Archive\" for a checked status::done card in the board's Archive
  lane (unless switched off), nil for any other card. A ticket whose cards are
  all settled is reclaimed like a Done ticket."
  [{:keys [lane line]}]
  (cond (= "Done" lane) "Done"
        (and (= "Archive" lane)
             (archive-done-enabled?)
             (re-matches #"\s*-\s+\[[xX]\]\s+.*" line)
             (= "done" (attr-value line "status"))) "Archive"
        :else nil))

(def stale-ticket-reasons #{"not-done" "within-retention" "locked-active"})

(defn lock-prune-info [lock ticket-id]
  (if (and (map? lock)
           (string? (:run-id lock))
           (not (str/blank? (:run-id lock)))
           (or (not (contains? lock :ticket)) (= ticket-id (:ticket lock))))
    {:reason "locked-active" :active-run-id (:run-id lock)}
    {:reason "locked"}))

;; BOXP-1179 CD-18 survives Done and expiry. Additional operator holds
;; can only extend the set. Keep it fixed for the lifetime of this runner.
(defn workspace-protected-tickets [extra]
  (into #{"BOXP-1179"} (comp (map str/trim) (remove str/blank?))
        (str/split (or extra "") #",")))

(def protected-workspaces
  (workspace-protected-tickets (System/getenv "CODEX_TASK_BOARD_WORKSPACE_PROTECTED_TICKETS")))

(defn prune-ticket-status [{:keys [today-date retention-days]} ticket-id]
  (let [lock-info (when (fs/exists? (lock-path ticket-id))
                    (if (stale-prune-enabled?)
                      (try (lock-prune-info (read-edn-file (lock-path ticket-id) nil) ticket-id)
                           (catch Exception _ {:reason "locked"}))
                      {:reason "locked"}))
        cards (board-card-entries ticket-id)
        settled (map settled-card-lane cards)
        ;; BOXP-1136 §6.3: any Archive card (settled or not, done or stale
        ;; mode) brings the reference checks; off restores the old reading.
        archive? (and (archive-done-enabled?) (some #(= "Archive" (:lane %)) cards))]
    (cond-> (cond
        (protected-workspaces ticket-id) {:eligible? false :reason "workspace-protected"}
        (= "locked" (:reason lock-info)) (assoc lock-info :eligible? false)
        (nil? cards) {:eligible? false :reason "board-unreadable"}
        ;; The board lane is the source of truth and frontmatter only follows at
        ;; the next sync, so a card moved out of Done wins over `status: done`.
        ;; Tickets without a card are judged by frontmatter alone. A checked
        ;; status::done card in Archive counts as Done (BOXP-1136).
        (nil? (ticket-frontmatter-or-nil ticket-id)) {:eligible? false :reason "ticket-missing"}
        lock-info (assoc lock-info :eligible? false)
        (some nil? settled) {:eligible? false :reason "not-done"}
        :else (prune-ticket-decision (ticket-frontmatter-or-nil ticket-id) today-date retention-days))
      archive? (assoc :archive? true))))

(def unmeasured-workspace {:apparent-bytes nil :allocated-bytes nil :measured? false :basis "unmeasured"})

(defn measure-workspace!
  ;; du allocated bytes are an upper bound on reclaimed space when files share blocks.
  ;; Callers that hold the ticket lock guard pass a short timeout so a new claim
  ;; of the ticket is never delayed for long; a timeout records `unmeasured`.
  ([ctx path cached?] (measure-workspace! ctx path cached? 120))
  ([ctx path cached? timeout-seconds]
  (try
    (let [cache-path (fs/path (root) "metrics" "workspace-size-cache.edn")
          cache (if cached? (read-edn-file cache-path {}) {})
          entry (get cache (str path))
          valid? (and entry (try (.isAfter (java.time.Instant/parse (:measured-at entry))
                                            (.minus (now) (java.time.Duration/ofHours 6)))
                                 (catch Exception _ false)))]
      (cond
        valid? {:apparent-bytes (:apparent entry) :allocated-bytes (:allocated entry) :measured? true :basis "du-sxk-cached"}
        (or (not (workspace-metrics-enabled?)) (>= @(:measure-count ctx) (:measure-limit ctx))) unmeasured-workspace
        :else
        (do
          (swap! (:measure-count ctx) inc)
          (let [prefix (if (zero? (:exit (command-result ["sh" "-c" "command -v nice >/dev/null && command -v ionice >/dev/null"]))) ["nice" "-n" "19" "ionice" "-c3"] [])
                measure (fn [apparent?]
                          (let [r (command-result (into prefix (concat ["du" "-sxk"] (when apparent? ["--apparent-size"]) [(str path)])) {:timeout-seconds timeout-seconds})]
                            (when (zero? (:exit r))
                              (when-let [[_ n] (re-find #"^(\d+)" (:out r))] (* 1024 (Long/parseLong n))))))
                apparent (measure true) allocated (measure false)]
            (if (and apparent allocated)
              (do (when cached?
                    ;; Drop entries of runs that no longer exist so the cache stays small.
                    (write-edn-file! cache-path (assoc (into {} (filter (fn [[k _]] (fs/exists? k {:nofollow-links true}))) cache)
                                                       (str path) {:apparent apparent :allocated allocated :measured-at (now-str)})))
                  {:apparent-bytes apparent :allocated-bytes allocated :measured? true :basis (if cached? "du-sxk" "du-sxk-before-delete")})
              unmeasured-workspace)))))
    (catch Exception e
      (log! (str "workspace-metrics: warning " (.getMessage e)))
      unmeasured-workspace))))

(defn record-prune-result! [ctx ticket-id run-id result reason mode measurement]
  (when (workspace-metrics-enabled?)
    (try
      (let [m (or measurement unmeasured-workspace)
            prefix (first (str/split (or reason "unknown") #" " 2))
            ;; BOXP-1135: the class of a commit-not-on-github hold (record only).
            hold-class (second (re-find #" class=(\S+)" (str reason)))
            ;; A dry-run removes nothing: never count its plan as reclaimed space.
            would-delete? (and (:dry-run? ctx) (= result :deleted))]
        (workspace-metrics-write! (merge {:event :prune-run :ticket ticket-id :run run-id
                                          :result (if would-delete? :would-delete result)
                                          :reason reason :mode mode}
                                         (when (and hold-class (= result :held)) {:hold-class hold-class})
                                         m))
        (cond
          would-delete? nil
          (= result :deleted)
          (if (:measured? m) (swap! (:capacity ctx) update :reclaimed-allocated-bytes-est + (:allocated-bytes m))
              (swap! (:capacity ctx) update :deleted-unmeasured inc))
          :else
          (if (:measured? m)
            (do (swap! (:capacity ctx) update-in [:held-bytes-by-reason prefix] (fnil + 0) (:allocated-bytes m))
                (when hold-class
                  (swap! (:capacity ctx) update :held-bytes-by-class #(update (or % (sorted-map)) hold-class (fnil + 0) (:allocated-bytes m)))))
            (swap! (:capacity ctx) update :held-unmeasured inc))))
      (catch Exception e (log! (str "workspace-metrics: warning " (.getMessage e)))))))

(declare owner-executable?)

;; BOXP-638 S4: salvage, then reclaim. A done run past retention that is held
;; only because a checkout has local changes or commits missing on GitHub is
;; archived first (patches, untracked files, a bundle of the missing commits),
;; the archive is restored into a scratch repository and compared with the
;; originals, and only then does the regular deletion path run. The archive
;; under $ROOT/salvage/<ticket>/<run>/ is never deleted by the runner.

(def warned-salvage-config (atom #{}))

(defn salvage-mode
  "`:salvage` in $ROOT/generated-reclaim.edn wins over
  CODEX_TASK_BOARD_SALVAGE_RECLAIM; the default only measures (:dry-run)."
  []
  (let [file (try (:salvage (read-edn-file (fs/path (root) "generated-reclaim.edn") nil)) (catch Exception _ nil))
        env (some-> (System/getenv "CODEX_TASK_BOARD_SALVAGE_RECLAIM") str/trim str/lower-case not-empty)
        raw (or file env)
        mode (cond (nil? raw) :dry-run
                   (contains? #{:off :dry-run :on} raw) raw
                   (contains? #{"off" "dry-run" "on"} raw) (keyword raw))]
    (or mode
        (do (when-not (contains? @warned-salvage-config raw)
              (swap! warned-salvage-config conj raw)
              (log! (str "salvage: warning invalid mode " (pr-str raw) ", using off")))
            :off))))

(defn salvage-max-bytes []
  (prune-setting "CODEX_TASK_BOARD_SALVAGE_MAX_BYTES" #(parse-bounded-long % 67108864 0)))

(defn salvage-max-runs []
  (prune-setting "CODEX_TASK_BOARD_SALVAGE_MAX_RUNS" #(parse-bounded-long % 200 0)))

(defn salvageable-hold? [reason]
  (boolean (and reason (or (= reason "uncommitted-changes")
                           (str/starts-with? reason "commit-not-on-github ")))))

(defn salvage-dir [] (fs/path (root) "salvage"))

(defn salvage-run-command
  "Like command-result, but stdout can go to a file (patches and archives are
  bytes, not text) and extra environment can be given."
  [args {:keys [out-file env dir timeout-seconds] :or {timeout-seconds 300}}]
  (try
    (let [proc (p/process args (cond-> {:err :string
                                        :extra-env (merge {"GIT_OPTIONAL_LOCKS" "0"} env)}
                                 out-file (assoc :out :write :out-file (fs/file out-file))
                                 (not out-file) (assoc :out :string)
                                 dir (assoc :dir (str dir))))
          result (deref proc (* 1000 timeout-seconds) ::timeout)]
      (if (= ::timeout result)
        (do (p/destroy-tree proc) {:exit -1 :out "" :err "timed out"})
        {:exit (:exit result) :out (if out-file "" (or (:out result) "")) :err (or (:err result) "")}))
    (catch Exception e {:exit -1 :out "" :err (str (.getMessage e))})))

(defn salvage-sha256 [path]
  (let [digest (java.security.MessageDigest/getInstance "SHA-256")
        buf (byte-array 65536)]
    (with-open [in (java.io.FileInputStream. (str path))]
      (loop []
        (let [n (.read in buf)]
          (when (pos? n) (.update digest buf 0 n) (recur)))))
    (apply str (map #(format "%02x" (bit-and 0xff %)) (.digest digest)))))

(defn salvage-same-entry?
  "True when restored and original are both absent, or both the same kind of
  entry with the same bytes (regular files, plus the owner executable bit) or
  the same link target (symlinks)."
  [original restored]
  (let [exists? #(fs/exists? % {:nofollow-links true})]
    (cond
      (and (not (exists? original)) (not (exists? restored))) true
      (not (and (exists? original) (exists? restored))) false
      (and (fs/sym-link? original) (fs/sym-link? restored))
      (= (str (fs/read-link original)) (str (fs/read-link restored)))
      (and (fs/regular-file? original {:nofollow-links true}) (fs/regular-file? restored {:nofollow-links true}))
      (and (= (fs/size original) (fs/size restored))
           (= (owner-executable? original) (owner-executable? restored))
           (zero? (:exit (command-result ["cmp" "-s" (str original) (str restored)]))))
      :else false)))

;; Only the empty string is dropped: a name made of spaces is a real file.
(defn salvage-nul-list [out] (remove #(= "" %) (str/split (str out) #"\u0000")))

(defn salvage-bundle-prerequisites
  "Commits a bundle requires (header lines starting with '-'), read from the
  text header only; nil when the header cannot be read."
  [bundle]
  (try
    (with-open [in (java.io.BufferedInputStream. (java.io.FileInputStream. (str bundle)))]
      (loop [line (java.io.ByteArrayOutputStream.) acc [] n 0]
        (let [b (.read in)]
          (cond
            (or (neg? b) (> n 4194304)) nil
            (= b 10) (let [l (.toString line "UTF-8")]
                       (if (str/blank? l)
                         acc
                         (recur (java.io.ByteArrayOutputStream.)
                                (if (str/starts-with? l "-") (conj acc (first (str/split (subs l 1) #"\s+"))) acc)
                                (inc n))))
            :else (do (.write line b) (recur line acc (inc n)))))))
    (catch Exception _ nil)))

(defn salvage-github-boundaries
  "Extra bundle boundaries for tips whose history the local default branch
  does not cut. In a shallow shared clone the default branch's history stops
  at the shallow boundary, while an old run branch still has its full local
  history, so `tip --not default-sha` counts every ancestor down to the root.
  For each such tip the first-parent ancestors are probed at exponentially
  growing distances (0, 1, 3, 7, ...), plus the last ancestor within `limit`,
  and the first one GitHub confirms is on its default branch becomes a
  boundary: a fresh clone has it and all its ancestors.
  `on-default` is called with a sha and returns :yes/:no/:unknown; the search
  for a tip stops on :unknown. Returns the boundary shas (possibly empty)."
  [git tips excludes limit on-default]
  (reduce
   (fn [found tip]
     (let [not-args (concat ["--not"] excludes found)
           counted (apply git "rev-list" "--count" tip not-args)
           n (when (zero? (:exit counted)) (parse-long (str/trim (:out counted))))]
       (if (or (nil? n) (<= n limit))
         found
         (let [listed (apply git "rev-list" "--first-parent" (str "--max-count=" (inc limit)) tip not-args)
               chain (when (zero? (:exit listed)) (vec (remove str/blank? (str/split-lines (:out listed)))))
               probes (distinct (concat (take-while #(< % (count chain)) (map #(dec (bit-shift-left 1 %)) (range 0 31)))
                                       ;; The last listed ancestor is always probed so a
                                       ;; fork point between two powers of two within the
                                       ;; limit (e.g. 128..200) is still found.
                                       (when (seq chain) [(dec (count chain))])))]
           (loop [[i & more] probes]
             (if (nil? i)
               found
               (case (on-default (nth chain i))
                 :yes (conj found (nth chain i))
                 :no (recur more)
                 found)))))))
   []
   tips))

(defn salvage-checkout!
  "Archives one checkout into `dir` and proves the archive restores it.
  Returns {:hold reason} or {:checkout {...} :bytes n}. Nothing outside the
  scratch directories is written: a scratch repository borrows the source
  objects through alternates, so the source repository is only read."
  [{:keys [gh-cache]} run-real co dir scratch budget]
  (let [git (fn [& args] (command-result (into ["git" "-C" (str co)] args)))
        git-dir (git-path co "--git-dir")
        common-dir (git-path co "--git-common-dir")
        toplevel (git "rev-parse" "--show-toplevel")
        origin (git "remote" "get-url" "origin")
        repo (when (zero? (:exit origin)) (github-repo-from-remote-url (:out origin)))]
    (cond
      (or (nil? git-dir) (nil? common-dir) (not (zero? (:exit toplevel)))
          (not= (fs/real-path (str/trim (:out toplevel))) (fs/real-path co))) {:hold "git-error"}
      (nil? repo) {:hold "origin-not-github"}
      (some #(fs/exists? (fs/path git-dir %) {:nofollow-links true})
            ["MERGE_HEAD" "rebase-merge" "rebase-apply" "CHERRY_PICK_HEAD" "REVERT_HEAD" "BISECT_LOG" "index.lock"])
      {:hold "git-operation-in-progress"}
      :else
      (let [git-dir (fs/real-path git-dir)
            common-dir (fs/real-path common-dir)
            linked? (not= git-dir common-dir)
            owned-clone? (and (not linked?) (fs/starts-with? git-dir run-real))
            ;; Fail-closed ref coverage: a repository whose refs live inside the
            ;; run (a run-owned clone, or the common directory of a worktree in
            ;; the run) loses every ref with the run, so every ref, HEAD and
            ;; every reflog entry is kept, whatever its namespace (branches,
            ;; tags, remote-tracking refs, notes, ...). A worktree of a
            ;; repository outside the run only loses HEAD, its reflog and its
            ;; per-worktree refs.
            owns-refs? (fs/starts-with? common-dir run-real)
            head (git "rev-parse" "--verify" "HEAD")
            branch (git "symbolic-ref" "-q" "--short" "HEAD")
            shallow (git "rev-parse" "--is-shallow-repository")
            stash (when owns-refs? (git "rev-parse" "--verify" "--quiet" "refs/stash"))
            refs (apply git "for-each-ref" "--format=%(objectname) %(refname)"
                        (when-not owns-refs? ["refs/worktree/" "refs/bisect/" "refs/rewritten/"]))
            reflog (apply git "log" "-g" "--format=%H" (if owns-refs? ["--all" "HEAD"] ["HEAD"]))
            ref-pairs (vec (keep #(let [[sha nm] (str/split % #" " 2)] (when (and sha nm) [nm sha]))
                                 (remove str/blank? (str/split-lines (:out refs)))))
            reflog-shas (distinct (remove str/blank? (str/split-lines (:out reflog))))]
        (cond
          (some #(not (zero? (:exit %))) [head refs reflog shallow]) {:hold "git-error"}
          (not (contains? #{0 1} (:exit branch))) {:hold "git-error"}
          ;; A shallow repository (the shared checkouts are shallow clones)
          ;; needs no hold of its own: its graph is a subgraph of the real one,
          ;; so a local ancestry answer of yes is true on GitHub too, and the
          ;; scratch repository below has no shallow list, so a bundle whose
          ;; history crosses the shallow boundary fails to build and holds.
          (and stash (zero? (:exit stash))) {:hold "stash-present"}
          :else
          (let [head-sha (str/trim (:out head))
                ;; refs/salvage/HEAD is the checked-out commit,
                ;; refs/salvage/<refname> each lost ref under its own name and
                ;; refs/salvage/reflog/<sha> each reflog entry.
                keep-refs (vec (distinct (concat [["refs/salvage/HEAD" head-sha]]
                                                 (map (fn [[nm sha]] [(str "refs/salvage/" nm) sha]) ref-pairs)
                                                 (map (fn [sha] [(str "refs/salvage/reflog/" sha) sha]) reflog-shas))))
                tips (vec (distinct (map second keep-refs)))
                verify-repo (fs/path scratch "repo")
                vgit (fn [env & args] (salvage-run-command (into ["git" "-C" (str verify-repo)] args) {:env env}))
                index-env {"GIT_INDEX_FILE" (str (fs/path scratch "index"))}
                file (fn [n] (fs/path dir n))
                init (command-result ["git" "init" "-q" (str verify-repo)])]
            (cond
              (not (zero? (:exit init))) {:hold "salvage-scratch-failed"}
              :else
                  (do
                    (spit (str (fs/path verify-repo ".git" "objects" "info" "alternates"))
                          (str (fs/path common-dir "objects") "\n"))
                    (or
                     ;; 1. Everything the tips reach that the local copy of
                     ;; GitHub's default branch does not goes into a bundle. Its
                     ;; prerequisites are then ancestors of that commit, which
                     ;; GitHub confirms is on its default branch, so a fresh
                     ;; clone always has them; no tip has to be classified.
                     (do (spit (str (file "refs.txt")) (apply str (map (fn [[r sha]] (str sha " " r "\n")) keep-refs))) nil)
                     (let [default (github-default-branch gh-cache repo)
                           default-ref (when default (str "refs/remotes/origin/" default))
                           default-local (when default-ref (git "rev-parse" "--verify" "--quiet" (str default-ref "^{commit}")))
                           default-sha (when (and default-local (zero? (:exit default-local))) (str/trim (:out default-local)))
                           ;; A shallow shared clone cuts the default branch's
                           ;; history, so old run branches get extra boundaries
                           ;; GitHub confirms are on its default branch.
                           boundaries (when default-sha
                                        (salvage-github-boundaries git tips [default-sha] max-unpushed-commits-per-checkout
                                                                   #(github-on-default-branch gh-cache repo default %)))
                           excludes (when default-sha (into [default-sha] boundaries))
                           on-boundary? (fn [sha] (some #(zero? (:exit (git "merge-base" "--is-ancestor" sha %))) excludes))
                           commits (when default-sha (apply git "rev-list" "--count" (concat tips ["--not"] excludes)))
                           objects (when (and commits (zero? (:exit commits)))
                                     (apply git "rev-list" "--objects" (concat tips ["--not"] excludes)))
                           commit-count (when (and objects (zero? (:exit objects))) (parse-long (str/trim (:out commits))))
                           bundle (str (file "commits.bundle"))]
                       (cond
                         (nil? default) {:hold "github-check-failed default-branch"}
                         (nil? default-sha) {:hold (str "salvage-default-branch-not-fetched ref=" default-ref)}
                         (nil? commit-count) {:hold "git-error"}
                         (> commit-count max-unpushed-commits-per-checkout) {:hold "too-many-unpushed-commits"}
                         :else
                         (or (case (github-on-default-branch gh-cache repo default default-sha)
                               :yes nil
                               :no {:hold (str "salvage-boundary-not-on-default-branch sha=" default-sha)}
                               {:hold (str "github-check-failed sha=" default-sha)})
                             (when-not (str/blank? (:out objects))
                               (or
                                (when-not (every? (fn [[r sha]] (zero? (:exit (vgit {} "update-ref" r sha)))) keep-refs)
                                  {:hold "salvage-bundle-failed"})
                                (let [created (apply vgit {} "bundle" "create" "-q" bundle "--all" "--not" excludes)
                                      verified (when (zero? (:exit created)) (vgit {} "bundle" "verify" "-q" bundle))
                                      heads (when (and verified (zero? (:exit verified))) (vgit {} "bundle" "list-heads" bundle))
                                      listed (set (keep #(let [[sha nm] (str/split % #"\s+" 2)] (when nm [nm sha]))
                                                        (str/split-lines (str (:out heads)))))
                                      prereqs (when (and heads (zero? (:exit heads))) (salvage-bundle-prerequisites bundle))]
                                  ;; A bundle leaves out refs whose tip the
                                  ;; default branch already reaches; refs.txt
                                  ;; keeps their names.
                                  (cond
                                    (not (and prereqs
                                              (every? on-boundary? (distinct (map second (remove listed keep-refs))))))
                                    {:hold "salvage-verify-failed bundle"}
                                    ;; Keep the source proof (even if a parent is missing).
                                    ;; The source shallow file can hide a real parent
                                    ;; even when its object is available via alternates.
                                    (not-every? (fn [sha]
                                                  (or (on-boundary? sha)
                                                      (and (= "true" (str/trim (:out shallow)))
                                                           (some #(zero? (:exit (vgit {} "merge-base" "--is-ancestor" sha %)))
                                                                 excludes))))
                                                prereqs)
                                    {:hold "salvage-verify-failed bundle-prerequisite"})))))))
                     ;; 2. Index and worktree changes as binary patches; untracked
                     ;; files (not ignored ones, as before) as a tar archive.
                     (let [diff-args ["--binary" "--full-index" "--no-color" "--no-ext-diff" "--no-textconv" "--no-renames"]
                           staged (salvage-run-command (into ["git" "-C" (str co) "diff" "--cached"] (conj diff-args "HEAD")) {:out-file (file "staged.patch")})
                           worktree (salvage-run-command (into ["git" "-C" (str co) "diff"] diff-args) {:out-file (file "worktree.patch")})
                           changed (git "diff" "--name-only" "-z" "--no-renames")
                           others (git "ls-files" "--others" "--exclude-standard" "-z")
                           ;; A nested repository is listed as "dir/"; it is a
                           ;; checkout of its own and is inspected separately.
                           untracked (vec (remove #(str/ends-with? % "/") (salvage-nul-list (:out others))))
                           untracked-bytes (reduce + 0 (map #(let [f (fs/path co %)]
                                                                (if (fs/regular-file? f {:nofollow-links true}) (fs/size f) 0)) untracked))]
                       (cond
                         (some #(not (zero? (:exit %))) [staged worktree changed others]) {:hold "git-error"}
                         (> untracked-bytes budget) {:hold "salvage-too-large"}
                         :else
                         (do
                           (spit (str (fs/path scratch "untracked.list")) (apply str (map #(str % "\u0000") untracked)))
                           (let [tar (if (empty? untracked) {:exit 0} (salvage-run-command ["tar" "--null" "--no-recursion" "-C" (str co) "-cf" (str (file "untracked.tar"))
                                                           "-T" (str (fs/path scratch "untracked.list"))] {}))
                                 restore-work (fs/path scratch "restore-work")
                                 restore-untracked (fs/path scratch "restore-untracked")
                                 paths (vec (salvage-nul-list (:out changed)))
                                 _ (fs/create-dirs restore-work)
                                 _ (fs/create-dirs restore-untracked)
                                 nonempty? #(pos? (fs/size (file %)))
                                 steps [(when-not (zero? (:exit tar)) "untracked")
                                        (when-not (zero? (:exit (vgit index-env "read-tree" head-sha))) "read-tree")
                                        (when (and (nonempty? "staged.patch")
                                                   (not (zero? (:exit (vgit index-env "apply" "--cached" (str (file "staged.patch")))))))
                                          "staged")]
                                 index-ok? (and (not-any? some? steps)
                                                (let [mine (vgit index-env "ls-files" "-s" "-z")
                                                      theirs (git "ls-files" "-s" "-z")]
                                                  (and (zero? (:exit mine)) (zero? (:exit theirs)) (= (:out mine) (:out theirs)))))
                                 work-ok? (and index-ok?
                                               (or (empty? paths)
                                                   (let [checkout (try @(p/process ["git" "-C" (str verify-repo) (str "--work-tree=" restore-work) "checkout-index" "-z" "-f" "--stdin"]
                                                                                   {:in (apply str (map #(str % "\u0000") paths)) :out :string :err :string
                                                                                    :extra-env index-env})
                                                                       (catch Exception _ {:exit -1}))]
                                                     (and (zero? (:exit checkout))
                                                          (or (not (nonempty? "worktree.patch"))
                                                              (zero? (:exit (salvage-run-command ["git" (str "--git-dir=" (fs/path verify-repo ".git")) (str "--work-tree=" restore-work)
                                                                                                  "apply" (str (file "worktree.patch"))] {:dir restore-work}))))))))
                                 work-same? (and work-ok? (every? #(salvage-same-entry? (fs/path co %) (fs/path restore-work %)) paths))
                                 untracked-same? (and work-same?
                                                      (or (empty? untracked) (zero? (:exit (command-result ["tar" "-C" (str restore-untracked) "-xf" (str (file "untracked.tar"))]))))
                                                      (every? #(salvage-same-entry? (fs/path co %) (fs/path restore-untracked %)) untracked))
                                 files (filter #(fs/exists? (file %)) ["refs.txt" "commits.bundle" "staged.patch" "worktree.patch" "untracked.tar"])
                                 bytes (reduce + 0 (map #(fs/size (file %)) files))]
                             (cond
                               (not index-ok?) {:hold (str "salvage-verify-failed index" (some #(when % (str " " %)) steps))}
                               (not work-same?) {:hold "salvage-verify-failed worktree"}
                               (not untracked-same?) {:hold "salvage-verify-failed untracked"}
                               (> bytes budget) {:hold "salvage-too-large"}
                               :else
                               {:bytes bytes
                                :checkout {:path (str (fs/relativize run-real (fs/real-path co)))
                                           :repo repo :head head-sha
                                           :branch (when (zero? (:exit branch)) (str/trim (:out branch)))
                                           :owned-clone owned-clone?
                                           :shallow (= "true" (str/trim (:out shallow)))
                                           :kept-refs (count keep-refs)
                                           :changed-paths (count paths) :untracked-paths (count untracked)
                                           :files (into (sorted-map) (map (fn [n] [n {:bytes (fs/size (file n)) :sha256 (salvage-sha256 (file n))}]) files))
                                           :external-common-dir (when (and linked? (not (fs/starts-with? common-dir run-real))) (str common-dir))}}))))))))))))))

(def salvage-restore-steps
  ["git clone https://github.com/<repo>.git work && cd work"
   "git fetch <dir>/commits.bundle 'refs/salvage/*:refs/salvage/*'   # only when commits.bundle exists; every lost ref is under refs/salvage/<refname>"
   "git update-ref <ref> <sha>   # for each line of <dir>/refs.txt the bundle did not carry (already on the default branch)"
   "git checkout --detach <head>"
   "git apply --index <dir>/staged.patch && git apply <dir>/worktree.patch   # skip empty patches"
   "tar -xf <dir>/untracked.tar"])

(defn salvage-run!
  "Archives every checkout of the run, held or clean: a clean run-owned
  clone can still hold refs a fresh clone lacks, so none is skipped. Returns {:hold reason},
  {:dry-run bytes} or {:salvaged dir :bytes n :checkouts updated}."
  [{:keys [dry-run?] :as ctx} mode ticket-id run-id run-path run-real checkouts]
  (let [scratch-root (fs/path (salvage-dir) ".tmp")
        _ (fs/create-dirs scratch-root)
        work (fs/create-temp-dir {:dir scratch-root :prefix (str ticket-id "-")})]
    (try
      ;; Only checkout contents are archived, so anything else in the run
      ;; (notes or outputs next to the checkouts) keeps the run.
      (or (some->> (stale-process-hold run-real) (hash-map :hold))
          (some->> (outside-checkout-hold run-path (map :path checkouts)) (hash-map :hold))
          (let [results (loop [[c & more] checkouts i 0 used 0 acc []]
                          (if-not c
                            acc
                            (let [dir (fs/path work "archive" (str i))
                                  scratch (fs/path work "scratch" (str i))
                                  _ (fs/create-dirs dir)
                                  _ (fs/create-dirs scratch)
                                  r (salvage-checkout! ctx run-real (:path c) dir scratch (- (salvage-max-bytes) used))]
                              (if (:hold r)
                                (conj acc (assoc r :path (:path c)))
                                (recur more (inc i) (+ used (:bytes r)) (conj acc (assoc r :index i :original c)))))))
                failed (first (filter :hold results))
                ;; Ignored files are not archived either: any checkout of the
                ;; run may only hold regenerable ignored data.
                failed (or failed
                           (some (fn [c]
                                   (let [repo (or (:repo c) (some #(when (= (:path c) (get-in % [:original :path])) (get-in % [:checkout :repo])) results))]
                                     (when-let [h (inspect-ignored (:path c) repo)]
                                       {:hold h :path (:path c)})))
                                 checkouts))
                bytes (reduce + 0 (keep :bytes results))]
            (cond
              failed {:hold (str (:hold failed) " checkout=" (fs/relativize run-path (:path failed)))}
              (or dry-run? (not= mode :on)) {:dry-run bytes}
              :else
              (let [target (fs/path (salvage-dir) ticket-id run-id
                                    (.format (java.time.format.DateTimeFormatter/ofPattern "yyyyMMdd'T'HHmmss'Z'")
                                             (java.time.ZonedDateTime/now java.time.ZoneOffset/UTC)))
                    manifest {:ticket ticket-id :run run-id :created-at (now-str) :bytes bytes
                              :checkouts (mapv #(assoc (dissoc (:checkout %) :external-common-dir) :archive (str (:index %))) results)
                              :restore salvage-restore-steps}]
                (spit (str (fs/path work "archive" "manifest.edn")) (str (pr-str manifest) "\n"))
                (fs/create-dirs (fs/parent target))
                (fs/move (fs/path work "archive") target {:atomic-move true})
                {:salvaged (str target) :bytes bytes
                 :checkouts (mapv (fn [c]
                                    (if-let [r (first (filter #(= (:path c) (get-in % [:original :path])) results))]
                                      {:path (:path c) :repo (get-in r [:checkout :repo])
                                       :external-common-dir (get-in r [:checkout :external-common-dir])}
                                      c))
                                  checkouts)}))))
      (catch Exception e {:hold (str "salvage-failed " (one-line (.getMessage e)))})
      (finally (try (fs/delete-tree work) (catch Exception _ nil))))))

(defn record-salvage! [ctx ticket-id run-id result reason bytes]
  (swap! (:capacity ctx) update :salvage #(-> (merge {:salvaged 0 :would-salvage 0 :held 0 :salvaged-bytes 0 :would-salvage-bytes 0} %)
                                              (update result inc)
                                              (cond-> (= result :salvaged) (update :salvaged-bytes + bytes)
                                                (= result :would-salvage) (update :would-salvage-bytes + bytes))))
  (log! (str "salvage: " (name result) " " (run-workspace-dir ticket-id run-id)
             (when bytes (str " bytes=" bytes)) (when reason (str " reason=" reason))))
  (workspace-metrics-write! {:event :salvage :ticket ticket-id :run run-id :result result :reason reason :salvage-bytes bytes}))

(defn archive-own-git-dir-hold
  "BOXP-1136 §6.3 (stagnation review BOXP-1137): a run of a ticket settled
  through an Archive card is kept when it holds a Git directory of its own,
  since only then can something outside the run borrow from it (a linked
  worktree's parent, an alternates target, a --separate-git-dir home). The
  decision is by name and shape over the whole tree, symlinks not followed:
  a `.git` directory or symlink, a `.git` file pointing inside the run (or
  unreadable), a directory holding HEAD next to objects or refs, anything
  named `objects` that is a directory or symlink, or a `*.pack` file. Nothing
  outside the run is scanned. A failed walk throws (the caller keeps the run)."
  [run-real]
  (let [run-real (fs/path run-real)
        found (volatile! nil)
        rel (fn [p] (one-line (str (fs/relativize run-real p))))
        inside? (fn [p] (let [p (.normalize (fs/path p))]
                          (or (fs/starts-with? p run-real)
                              (and (fs/exists? p) (fs/starts-with? (fs/real-path p) run-real)))))
        hit! (fn [what p] (vreset! found (str "archive-own-git-dir " what "=" (rel p))) :terminate)
        gitfile-inside? (fn [p]
                          (let [text (String. (java.nio.file.Files/readAllBytes p) "UTF-8")
                                [_ target] (re-matches #"(?s)gitdir: (.+?)\r?\n?" text)]
                            (or (nil? target)
                                (inside? (let [t (fs/path target)]
                                           (if (fs/absolute? t) t (fs/path (fs/parent p) t)))))))]
    (fs/walk-file-tree
     run-real
     {:follow-links false
      :pre-visit-dir
      (fn [dir _]
        (let [n (str (fs/file-name dir))
              sib (fn [s] (fs/exists? (fs/path dir s) {:nofollow-links true}))]
          (cond
            (and (not= dir run-real) (= ".git" n)) (hit! "git-dir" dir)
            (and (not= dir run-real) (= "objects" n)) (hit! "objects" dir)
            (and (fs/regular-file? (fs/path dir "HEAD") {:nofollow-links true})
                 (or (sib "objects") (sib "refs"))) (hit! "git-dir" dir)
            :else :continue)))
      :visit-file
      (fn [p attrs]
        (let [n (str (fs/file-name p))
              link? (.isSymbolicLink ^java.nio.file.attribute.BasicFileAttributes attrs)]
          (cond
            (and (= ".git" n) link?) (hit! "git-link" p)
            (and (= ".git" n) (gitfile-inside? p)) (hit! "git-file" p)
            (and (= "objects" n) link?) (hit! "objects" p)
            (str/ends-with? n ".pack") (hit! "pack" p)
            :else :continue)))
      :visit-file-failed
      (fn [p e] (throw (ex-info (str "walk failed path=" (rel p) " " (one-line (str e))) {})))})
    @found))

(defn archive-reference-hold
  "BOXP-1136 §6.3: only for runs of a ticket with an Archive card. Keeps a run
  that is live (mount, or a process whose cwd, root, open files or arguments
  are inside it) or that holds a Git directory of its own; a failed check
  keeps it too."
  [run-real]
  (try
    (or (stale-process-hold run-real {:deep? true})
        (archive-own-git-dir-hold run-real))
    (catch Exception e
      (str "archive-check-failed " (one-line (.getMessage e))))))


(defn prune-run-under-guard!
  "Must run inside with-ticket-lock-guard so no run of the ticket can start
  between the lock check and the deletion. Returns {:result ...}.

  With :locked-unguarded? the caller holds no guard: the ticket is locked by a
  live run whose heartbeat needs the guard every second, so GitHub lookups and
  worktree removal (up to 600s) must not hold it. Only the final recheck takes
  the guard briefly; the lock blocks new claims meanwhile, a later run always
  gets a newer run-id, and an old run that is neither the active run nor among
  the newest kept runs cannot become one again."
  [{:keys [dry-run? now-instant retention-days gh-cache planned locked-unguarded?] :as ctx} ticket-id run-id]
  (let [run-path (run-workspace-dir ticket-id run-id)
        ticket (prune-ticket-status ctx ticket-id)
        mode (if (:eligible? ticket) :done :stale)
        stale? (and (stale-prune-enabled?) (contains? stale-ticket-reasons (:reason ticket)))
        run-ids (map fs/file-name (child-directories (fs/path (workspaces-dir) ticket-id)))
        run (if (= mode :done) (prune-run-decision run-id now-instant retention-days)
                (stale-run-decision run-id run-ids now-instant (stale-retention-hours) (keep-latest-runs)))
        hold (fn [reason] {:result :held :reason reason :mode mode})]
    (cond
      (not (fs/exists? run-path {:nofollow-links true})) {:result :gone}
      ;; The lock went away or became unreadable since the caller looked; the
      ;; next pass handles the ticket under the regular guard.
      (and locked-unguarded? (not= "locked-active" (:reason ticket))) {:result :ticket-skipped :reason (:reason ticket)}
      ;; A run claimed the ticket after the caller's unguarded pre-check: never
      ;; inspect or delete under the guard while a live run needs it for its
      ;; heartbeat. The next pass takes the unguarded locked-active path.
      (and (not locked-unguarded?) (= "locked-active" (:reason ticket))) {:result :ticket-skipped :reason "locked"}
      (and (not (:eligible? ticket)) (not stale?)) {:result :ticket-skipped :reason (:reason ticket)}
      (and (= "locked-active" (:reason ticket)) (= run-id (:active-run-id ticket))) {:result :recent}
      (contains? #{"within-retention" "within-stale-retention" "latest-run"} (:reason run)) {:result :recent}
      (not (:eligible? run)) (hold (:reason run))
      (not (safe-run-workspace-path? ticket-id run-id run-path)) (hold "unsafe-path")
      :else
      (let [run-real (fs/real-path run-path)
            inspected (mapv (fn [checkout]
                              (assoc (inspect-checkout run-real checkout gh-cache) :path checkout))
                            (find-checkouts run-path))
            ;; S4: a done run held only by local changes or commits missing on
            ;; GitHub is archived and the archive verified before it is deleted.
            salvage-mode (salvage-mode)
            salvage (when (and (= mode :done) (not locked-unguarded?) (not= :off salvage-mode)
                               (some :hold inspected) (every? #(or (nil? (:hold %)) (salvageable-hold? (:hold %))) inspected)
                               (< @(:salvage-count ctx) (salvage-max-runs)))
                      (swap! (:salvage-count ctx) inc)
                      (let [r (salvage-run! ctx salvage-mode ticket-id run-id run-path run-real inspected)]
                        (cond (:salvaged r) (record-salvage! ctx ticket-id run-id :salvaged nil (:bytes r))
                              (:dry-run r) (record-salvage! ctx ticket-id run-id :would-salvage nil (:dry-run r))
                              :else (record-salvage! ctx ticket-id run-id :held (:hold r) nil))
                        r))
            checkouts (or (:checkouts salvage) inspected)
            held (first (filter :hold checkouts))
            ;; A run left untouched because the ticket changed meanwhile keeps
            ;; its originals, so the archive copy is dropped again. Once deletion
            ;; was attempted the archive always stays.
            unsalvage! (fn [] (when-let [dir (:salvaged salvage)]
                                (try (fs/delete-tree dir) (log! (str "salvage: discard " dir " (run kept)"))
                                     (catch Exception e (log! (str "salvage: warning discard " dir " " (one-line (.getMessage e))))))))
            stale-hold (when (and (= mode :stale) (not held))
                         (or (stale-process-hold run-real)
                             (outside-checkout-hold run-path (map :path checkouts))
                             (some #(inspect-ignored (:path %) (:repo %)) checkouts)))
            ;; BOXP-1093 spec 閉じ込め 7 (2026-12-07 codex review P0): a
            ;; localllm-coder run publishes only what `git add -A` takes, so
            ;; its ignored files (diagnostics of the model's work) may exist only
            ;; here; a done run is checked for them like a stale one.
            coder-hold (when (and (= mode :done) (not held) (localllm-coder-run? ticket-id run-id))
                         (some #(inspect-ignored (:path %) (:repo %)) checkouts))
            ;; BOXP-1136 §6.3: a ticket settled through an Archive card keeps
            ;; runs that are live or hold a Git directory of their own.
            archive-hold (when (and (:archive? ticket) (not held) (not stale-hold))
                           (archive-reference-hold run-real))
            branch (ticket-worktree-branch ticket-id run-id)
            branch-repos (distinct (keep (fn [{:keys [external-common-dir repo]}]
                                           (when external-common-dir
                                             [external-common-dir repo]))
                                         checkouts))
            ;; Inspection can take a while (GitHub lookups); look once more
            ;; for a reopened ticket right before anything is removed.
            measurement (delay (when (and (workspace-metrics-enabled?) (not locked-unguarded?))
                                 (measure-workspace! ctx run-path false 30)))
            recheck (delay (if locked-unguarded?
                             (with-ticket-lock-guard ticket-id #(prune-ticket-status ctx ticket-id))
                             (prune-ticket-status ctx ticket-id)))]
        (cond
          held
          (hold (str (hold-reason-with-class ctx run-real held) " checkout=" (fs/relativize run-path (:path held))))

          stale-hold (hold stale-hold)

          coder-hold (do (unsalvage!) (hold (str "localllm-coder-" coder-hold)))

          archive-hold (do (unsalvage!) (hold archive-hold))

          dry-run?
          (do
            (swap! planned conj (str run-path))
            (log! (str "prune: delete " run-path " (dry-run)"))
            (doseq [[common-dir repo] branch-repos]
              (prune-run-branch! ctx common-dir repo branch))
            {:result :deleted :mode mode :measurement @measurement})

          ;; Measure (up to 30s per du) before the final status recheck so
          ;; a ticket reopened during measurement is never deleted.
          (and (do (force measurement) true)
               (or (and (= mode :done) (not (:eligible? @recheck)))
              (and (= mode :stale)
                   (or (not (contains? stale-ticket-reasons (:reason @recheck)))
                       (and locked-unguarded? (not= "locked-active" (:reason @recheck)))
                       (and (= "locked-active" (:reason @recheck))
                            (= run-id (:active-run-id @recheck)))
                       (not (:eligible? (stale-run-decision run-id
                              (map fs/file-name (child-directories (fs/path (workspaces-dir) ticket-id)))
                              (now) (stale-retention-hours) (keep-latest-runs))))))))
          (do (unsalvage!) {:result :ticket-skipped :reason (:reason @recheck)})

          ;; BOXP-1136 §6.3: an Archive card that appeared during inspection
          ;; did not get the reference checks, which run before this final
          ;; recheck; keep the run and let the next pass check from the start.
          (and (:archive? @recheck) (not (:archive? ticket)))
          (do (unsalvage!) (hold "archive-card-appeared-during-inspection"))

          :else
          (let [measurement @measurement]
          (if-let [reason (delete-run-workspace! ctx run-path checkouts
                            (fn []
                              (when (:archive? ticket)
                                (let [r (if locked-unguarded?
                                          (with-ticket-lock-guard ticket-id #(prune-ticket-status ctx ticket-id))
                                          (prune-ticket-status ctx ticket-id))]
                                  (when-not (and (if (= mode :done)
                                                   (:eligible? r)
                                                   (contains? stale-ticket-reasons (:reason r)))
                                                 (not= run-id (:active-run-id r)))
                                    (str "archive-ticket-changed-before-delete reason=" (:reason r)))))))]
            (hold reason)
            (do
              (log! (str "prune: delete " run-path))
              (doseq [[common-dir repo] branch-repos]
                (prune-run-branch! ctx common-dir repo branch))
              {:result :deleted :mode mode :measurement measurement}))))))))

(defn child-directories [dir]
  (if (fs/directory? dir)
    (->> (fs/list-dir dir)
         (filter #(fs/directory? % {:nofollow-links true}))
         (sort-by str)
         vec)
    []))

(defn prune-ticket-workspaces! [{:keys [stats stop?] :as ctx} ticket-id]
  (let [skip-ticket! (fn [reason]
                       (swap! stats update-in [:skipped reason] (fnil inc 0)))
        pre (prune-ticket-status ctx ticket-id)
        run-ids (map fs/file-name (child-directories (fs/path (workspaces-dir) ticket-id)))]
    (cond
      (empty? run-ids) nil
      (and (not (:eligible? pre))
           (not (and (stale-prune-enabled?) (contains? stale-ticket-reasons (:reason pre))))) (skip-ticket! (:reason pre))
      :else
      (loop [[run-id & more] run-ids]
        (when (and run-id (not (stop?)))
          (let [run-path (run-workspace-dir ticket-id run-id)
                {:keys [result reason mode measurement]}
                (try
                  (if (= "locked-active" (:reason pre))
                    ;; Holding the guard here would stall the live run's
                    ;; heartbeat and let another runner reclaim its lock.
                    (prune-run-under-guard! (assoc ctx :locked-unguarded? true) ticket-id run-id)
                    (with-ticket-lock-guard
                     ticket-id
                     #(prune-run-under-guard! ctx ticket-id run-id)))
                  (catch Exception e
                    {:result :held :reason (str "error " (one-line (.getMessage e)))}))]
            (when (and (contains? #{:deleted :held} result) (workspace-metrics-enabled?))
              (record-prune-result! ctx ticket-id run-id result reason mode
                                    (if (= result :held) (measure-workspace! ctx run-path true) measurement)))
            (when-let [outcomes (:run-outcomes ctx)]
              (case result
                :deleted (swap! outcomes assoc [ticket-id run-id] "deleted")
                :held (swap! outcomes assoc [ticket-id run-id] (str "held:" (first (str/split (or reason "unknown") #" " 2))))
                nil))
            (case result
              :deleted (do (swap! stats update :deleted inc)
                           (when (= mode :stale) (swap! stats update :stale-deleted inc)))
              :recent (swap! stats update :recent inc)
              :held (do
                      (swap! stats update :held inc)
                      (when-let [c (second (re-find #" class=(\S+)" (str reason)))]
                        (swap! stats update :held-by-class #(update (or % (sorted-map)) c (fnil inc 0))))
                      (log! (str "prune: hold " run-path " reason=" reason)))
              :ticket-skipped (skip-ticket! reason)
              nil)
            (when-not (= :ticket-skipped result)
              (recur more))))))))

;; BOXP-1139 (spec codex-workspace-cleanup §7 item 5): registered ticket-dedicated
;; worktrees under the ghq root are reclaimed with the same ticket decision as
;; the run workspaces. Anything that does not match the registry and git, or
;; holds changes that are not on GitHub, is kept.
(defn prune-ghq-entry!
  "Must run inside the ticket guard. Returns [:deleted|:gone|:held|:ticket-skipped reason]."
  [{:keys [dry-run? gh-cache] :as ctx} ticket-id {:keys [repo path]}]
  (let [expected (ghq-ticket-worktree-path ticket-id repo)
        branch (ghq-ticket-branch ticket-id)
        source (local-repo-path repo)
        listed (when (and source (fs/directory? source {:nofollow-links true}))
                 (command-result ["git" "-C" (str source) "worktree" "list" "--porcelain"] {:timeout-seconds 60}))
        entries (when (and listed (zero? (:exit listed))) (parse-worktree-porcelain (:out listed)))
        own (some #(when (= expected (ghq-normal-path (:path %))) %) entries)
        common-dir (when entries (some-> (git-path source "--git-common-dir") fs/real-path str))
        exists? (fs/exists? path {:nofollow-links true})]
    (cond
      (not= expected (ghq-normal-path path)) [:held "ghq-worktree-mismatch path-not-named"]
      (nil? source) [:held "ghq-worktree-mismatch repo-invalid"]
      (nil? listed) [:held "source-missing"]
      (or (nil? entries) (nil? common-dir)) [:held "git-error"]
      (and (nil? own) (not exists?))
      (do (when-not dry-run? (prune-run-branch! ctx common-dir repo branch))
          [:gone nil])
      (nil? own) [:held "ghq-worktree-mismatch not-a-worktree"]
      (not= (str "refs/heads/" branch) (:branch own)) [:held "ghq-worktree-mismatch other-branch"]
      (or (fs/sym-link? path) (not (fs/directory? path {:nofollow-links true}))) [:held "ghq-worktree-mismatch not-a-directory"]
      :else
      (let [real (fs/real-path path)
            inspected (inspect-checkout real path gh-cache)
            process (when-not (:hold inspected) (stale-process-hold real))
            ;; git status hides ignored files; removing the worktree would
            ;; lose them, so only regenerable ignored outputs may remain.
            ignored (when-not (:hold inspected) (inspect-ignored real repo))]
        (cond
          (:hold inspected) [:held (:hold inspected)]
          ignored [:held ignored]
          process [:held process]
          (not (:eligible? (prune-ticket-status ctx ticket-id))) [:ticket-skipped "ticket-changed"]
          dry-run? (do (log! (str "prune: ghq-delete " path " (dry-run)"))
                       (prune-run-branch! ctx common-dir repo branch)
                       [:deleted nil])
          :else
          (let [removed (command-result ["git" "--git-dir" common-dir "worktree" "remove" "--force" (str path)]
                                        {:timeout-seconds 600})]
            (if-not (zero? (:exit removed))
              [:held (str "worktree-remove-failed " (one-line (:err removed)))]
              (do (log! (str "prune: ghq-delete " path))
                  (prune-run-branch! ctx common-dir repo branch)
                  [:deleted nil]))))))))
