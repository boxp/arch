;; BOXP-1387 (spec codex-workspace-cleanup §8): what a run finds when the one
;; before it was interrupted, and where regenerable intermediates go.

;; §8.1 -----------------------------------------------------------------------
;; A worktree is registered when the run that made it ends. A run that is
;; interrupted with its runner never gets there, and every later run would see
;; the ticket's own worktree as foreign and clone again. The records that run
;; left prove who made it; anything unproven stays foreign.

(defn ghq-adopt-enabled? []
  (not= "off" (some-> (System/getenv "CODEX_TASK_BOARD_GHQ_ADOPT") str/trim str/lower-case)))

(defn ghq-worktree-created-at
  "Creation time of the worktree's `.git` file, which git writes once."
  [path]
  (.toInstant (fs/creation-time (fs/path path ".git") {:nofollow-links true})))

(defn interrupted-run-window
  "[start end] in which an interrupted run was certainly alive, or nil. The end
  is when the runner recorded that the agent stopped, else the last heartbeat."
  [ticket-id run-id summary]
  (let [instant #(try (some-> % str java.time.Instant/parse) (catch Exception _ nil))
        lock (:previous-lock summary)
        start (or (instant (:started-at lock)) (run-id-instant run-id))
        end (or (instant (get-in summary [:shutdown :agent-stopped-at])) (instant (:heartbeat-at lock)))]
    (when (and (= :interrupted (:status summary)) (= ticket-id (:ticket summary)) (= run-id (:run-id summary)) start end)
      [start end])))

(defn ghq-maker-run
  "The interrupted run of the ticket that made `worktree`, or nil when the
  records do not prove one."
  [ticket-id run-id {:keys [path locked?]}]
  (when (and (not locked?) (fs/directory? path {:nofollow-links true}) (not (fs/sym-link? path))
             (fs/regular-file? (fs/path path ".git") {:nofollow-links true}))
    (let [created (ghq-worktree-created-at path)]
      (some (fn [dir]
              (let [r (str (fs/file-name dir))
                    start-paths (try (:paths (read-edn-file (ghq-start-snapshot-path ticket-id r) nil)) (catch Exception _ nil))
                    [start end] (when (and (not= r run-id) (sequential? start-paths) (not (some #{path} start-paths)))
                                  (interrupted-run-window ticket-id r (try (read-edn-file (fs/path dir "summary.edn") nil) (catch Exception _ nil))))]
                (when (and start (not (.isBefore created start)) (not (.isAfter created end))) r)))
            (child-directories (fs/path (root) "runs" ticket-id))))))

(defn adopt-interrupted-ghq-worktrees!
  "Registers the ticket's worktrees that an interrupted run made. Called by the
  run that holds the ticket's lock; writes the registry only. Returns the
  registry entries."
  [ticket-id run-id found registered]
  (let [known (set (map :path registered))
        fresh (when (and (ghq-adopt-enabled?) (not (protected-workspaces ticket-id)))
                (vec (for [w found
                           :when (and (:named? w) (not (known (:path w))))
                           :let [maker (try (ghq-maker-run ticket-id run-id w)
                                            (catch Exception e
                                              (log! (str "ghq-worktree: adopt-check-failed ticket=" ticket-id " path=" (:path w) " " (one-line (.getMessage e))))
                                              nil))]
                           :when maker]
                       (assoc (select-keys w [:repo :path :branch])
                              :registered-run maker :registered-at (now-str) :adopted-by run-id))))]
    (if (empty? fresh)
      registered
      (let [entries (into (vec registered) fresh)]
        (write-ghq-registry! ticket-id entries)
        (doseq [w fresh] (log! (str "ghq-worktree: adopt ticket=" ticket-id " path=" (:path w) " made-by=" (:registered-run w))))
        entries))))

;; §8.2 -----------------------------------------------------------------------

(defn earlier-run-ids
  "Runs of the ticket before `run-id` that have a workspace, newest first."
  [ticket-id run-id]
  (when-let [current (run-id-instant run-id)]
    (sort-by (juxt run-id-instant str) #(compare %2 %1)
             (filter #(and (not= run-id %) (run-id-instant %) (.isBefore (run-id-instant %) current))
                     (map (comp str fs/file-name) (child-directories (fs/path (workspaces-dir) ticket-id)))))))

(defn earlier-run-workspaces [ticket-id run-id]
  (->> (earlier-run-ids ticket-id run-id)
       (map #(run-workspace-dir ticket-id %))
       (filter #(try (seq (fs/list-dir %)) (catch Exception _ false)))
       (take 3)
       (mapv str)))

(defn previous-run-linked-repos
  "Repositories the previous run checked out in its workspace as linked
  worktrees of the shared checkouts. Clones with a `.git` of their own are not
  listed: moving those is not `git worktree move`."
  [ticket-id run-id]
  (when-let [previous (first (earlier-run-ids ticket-id run-id))]
    (vec (for [owner (child-directories (fs/path (run-workspace-dir ticket-id previous) "ghq/github.com"))
               co (child-directories owner)
               :let [repo (str (fs/file-name owner) "/" (fs/file-name co))
                     source (local-repo-path repo)]
               :when (and (fs/regular-file? (fs/path co ".git") {:nofollow-links true})
                          source (fs/exists? source))]
           repo))))

(defn linked-worktree-command [{:keys [ticket run-id workspace-dir]} {:keys [repo source default-ref]}]
  (let [q #(str "'" (str/replace (str %) "'" "'\"'\"'") "'")]
    (str "git -C " (q source) " fetch origin && git -C " (q source) " worktree add -b " (ticket-worktree-branch ticket run-id) " "
         (q (fs/path workspace-dir "ghq/github.com" repo)) " " (or default-ref "origin/<default-branch>"))))

(defn earlier-runs-prompt [paths]
  (when (seq paths)
    (str "Workspaces of this ticket's earlier runs (newest first): " (str/join ", " paths) ". "
         "Before fetching or generating something again, look there for the same input, checkout or intermediate and read it in place. "
         "Do not change or delete them; they can be reclaimed later, so what must last belongs in a commit or a deliverable.\n")))

;; §8.3 -----------------------------------------------------------------------
;; Regenerable intermediates and caches go to the container's own disk, one
;; directory per ticket. It disappears with the Pod, so nothing that recovery
;; needs may live only there.

(def scratch-marker ".task-board-scratch.edn")
(def scratch-idle-hours 6)
(def scratch-ticket-bytes (* 20 1073741824))

(defn scratch-enabled? []
  (not= "off" (some-> (System/getenv "CODEX_TASK_BOARD_SCRATCH") str/trim str/lower-case)))

(defn scratch-root
  "One place per runner root, so a runner under test never sees the live one's."
  []
  (str (fs/path "/tmp" (str "codex-task-board-scratch-" (format "%08x" (hash (str (root))))))))

(defn scratch-store []
  (let [base (fs/parent (scratch-root))
        dev #(fs/get-attribute % "unix:dev")
        file (java.io.File. (str base))]
    {:same-store? (= (dev base) (dev (root))) :free (.getUsableSpace file) :total (.getTotalSpace file)}))

(defn scratch-space-ok?
  "The node evicts the Pod, and every run with it, when its disk runs short."
  [{:keys [same-store? free total]}]
  (boolean (and (false? same-store?) free total (pos? total)
                (>= free (+ (quot total 5) scratch-ticket-bytes)))))

(defn scratch-dir-of [ticket-id] (fs/path (scratch-root) ticket-id))

(defn own-directory? [path]
  (and (not (fs/sym-link? path)) (fs/directory? path {:nofollow-links true})))

(defn scratch-mark-in
  "The runner's mark in `dir`, or nil when the directory is not provably this
  runner's for this ticket."
  [ticket-id dir]
  (let [marker (fs/path dir scratch-marker)]
    (when (and (own-directory? (scratch-root)) (own-directory? dir) (fs/regular-file? marker {:nofollow-links true}))
      (let [m (try (edn/read-string (slurp (str marker))) (catch Exception _ nil))]
        (when (and (map? m) (= ticket-id (:ticket m)) (= (str (root)) (:root m))) m)))))

(defn scratch-mark [ticket-id] (scratch-mark-in ticket-id (scratch-dir-of ticket-id)))

(defn write-scratch-mark! [ticket-id run-id]
  (let [dir (scratch-dir-of ticket-id) tmp (fs/path dir (str scratch-marker ".tmp"))]
    (spit (str tmp) (str (pr-str {:ticket ticket-id :root (str (root)) :last-run run-id :last-used (now-str)}) "\n"))
    (fs/move tmp (fs/path dir scratch-marker) {:replace-existing true :atomic-move true})))

(defn prepare-scratch!
  "The ticket's scratch directory, or nil when the run has to use its workspace.
  The caller holds the ticket's lock."
  [ticket-id run-id]
  (try
    (let [dir (scratch-dir-of ticket-id)
          skip (fn [reason] (log! (str "scratch: not-offered ticket=" ticket-id " reason=" reason)) nil)]
      (cond
        (not (scratch-enabled?)) nil
        (not (re-matches #"[A-Za-z0-9][A-Za-z0-9_-]*" ticket-id)) (skip "ticket-id")
        (not (scratch-space-ok? (scratch-store))) (skip "store-or-space")
        :else
        (do
          (when-not (fs/exists? (scratch-root) {:nofollow-links true})
            (fs/create-dirs (scratch-root) {:posix-file-permissions "rwx------"}))
          (cond
            (not (own-directory? (scratch-root))) (skip "root-not-a-directory")
            (and (fs/exists? dir {:nofollow-links true}) (nil? (scratch-mark ticket-id))) (skip "not-ours")
            :else (do (fs/create-dirs dir)
                      (write-scratch-mark! ticket-id run-id)
                      (str dir))))))
    (catch Exception e
      (log! (str "scratch: not-offered ticket=" ticket-id " reason=error " (one-line (.getMessage e))))
      nil)))

(defn finish-scratch!
  "At the end of a run: the last use, and how much the ticket holds there."
  [ticket-id run-id dir]
  (when dir
    (try
      (when (scratch-mark ticket-id)
        (write-scratch-mark! ticket-id run-id)
        (let [du (when-not (draining?) (command-result ["du" "-sB1" (str dir)] {:timeout-seconds 30}))
              bytes (when (and du (zero? (:exit du))) (parse-long (or (re-find #"^[0-9]+" (:out du)) "")))]
          (log! (str "scratch: run-end ticket=" ticket-id " run=" run-id " bytes=" (or bytes "unknown")
                     (when (and bytes (> bytes scratch-ticket-bytes)) " over-budget")))))
      (catch Exception e
        (log! (str "scratch: run-end-failed ticket=" ticket-id " " (one-line (.getMessage e))))))))

(defn scratch-git-entries
  "Checkouts and bare repositories below `dir`; symlinks are not followed. An
  empty `.git` file is the mark uv leaves in its cache, not a checkout."
  [dir]
  (let [found (volatile! {:checkouts [] :bare []})]
    (letfn [(visit [current]
              (let [entries (fs/list-dir current)
                    names (set (map (comp str fs/file-name) entries))
                    dot-git (fs/path current ".git")]
                (when (and (names ".git") (not (and (fs/regular-file? dot-git {:nofollow-links true}) (zero? (fs/size dot-git)))))
                  (vswap! found update :checkouts conj current))
                (when (and (names "HEAD") (names "objects"))
                  (vswap! found update :bare conj current))
                (doseq [e entries :when (and (not= ".git" (str (fs/file-name e))) (own-directory? e))]
                  (visit e))))]
      (visit dir))
    @found))

(defn scratch-unknown-content
  "The first entry of `dir` that is not known to be regenerable, or nil. A run
  declares what it can make again by the place it puts it in, and the content
  has to match the place. Empty directories count for nothing."
  [dir]
  (let [entries #(sort-by str (fs/list-dir %))
        file? #(fs/regular-file? % {:nofollow-links true})
        any-in (fn any-in [e] (if (own-directory? e) (some any-in (entries e)) e))
        only (fn [extensions]
               (fn walk [e]
                 (cond
                   (own-directory? e) (some walk (entries e))
                   (and (file? e) (extensions (some-> (fs/extension e) str/lower-case))) nil
                   :else e)))
        each (fn [proof] #(if (and (own-directory? %) (proof %)) nil (any-in %)))
        rules {"cache" (constantly nil)
               "venv" (each #(file? (fs/path % "pyvenv.cfg")))
               "arrays" (only #{"npy" "npz" "pkl"})
               "frames" (only #{"png" "jpg" "jpeg" "webp" "bmp" "ppm"})
               ;; What a checkout holds is judged by scratch-hold.
               "clones" (each #(fs/exists? (fs/path % ".git") {:nofollow-links true}))}]
    (some (fn [e]
            (let [n (str (fs/file-name e)) rule (rules n)]
              (cond
                (and (file? e) (#{scratch-marker (str scratch-marker ".tmp")} n)) nil
                (and rule (own-directory? e)) (some rule (entries e))
                :else (any-in e))))
          (entries dir))))

(defn scratch-hold
  "Why the ticket's scratch directory has to stay, or nil. Unknown means stay.
  Without `contents?` only ownership and use are checked, not what is in it."
  [ticket-id gh-cache contents?]
  (try
    (let [mark (scratch-mark ticket-id)
          used (try (java.time.Instant/parse (str (:last-used mark))) (catch Exception _ nil))]
      (cond
        (nil? mark) "not-ours"
        (protected-workspaces ticket-id) "workspace-protected"
        (fs/exists? (lock-path ticket-id) {:nofollow-links true}) "locked"
        (nil? used) "last-use-unknown"
        (.isAfter (.plus used (java.time.Duration/ofHours scratch-idle-hours)) (now)) "recent"
        :else
        (let [real (fs/real-path (scratch-dir-of ticket-id))]
          (or (stale-process-hold real {:deep? true})
              (when contents?
               (let [{:keys [checkouts bare]} (scratch-git-entries real)]
                (or (when-let [e (scratch-unknown-content real)]
                      (str "unknown-content path=" (one-line (str (fs/relativize real e)))))
                    (when (seq bare) "bare-repository")
                    (some (fn [co]
                            (let [i (inspect-checkout real co gh-cache)]
                              (or (:hold i) (when (:external-common-dir i) "linked-worktree") (inspect-ignored co (:repo i)))))
                          checkouts))))))))
    (catch Exception e (str "error " (one-line (.getMessage e))))))

(defn delete-scratch-trash!
  "The mark goes last: what an interrupted removal leaves can still be proven
  the runner's."
  [path]
  (try (doseq [e (fs/list-dir path) :when (not= scratch-marker (str (fs/file-name e)))]
         (fs/delete-tree e {:force true}))
       (fs/delete-tree path {:force true})
       (catch Exception e (log! (str "scratch: delete-failed " path " " (one-line (.getMessage e)))))))

(defn reclaim-scratch!
  "Removes scratch directories nobody uses. The decision and the rename happen
  under the ticket guard, where no run can take the ticket's lock; the slow
  delete follows outside it."
  [{:keys [dry-run? stop? gh-cache]}]
  (when (and (scratch-enabled?) (own-directory? (scratch-root)))
    (doseq [dir (child-directories (scratch-root))
            :let [n (str (fs/file-name dir))]
            :when (not (stop?))]
      (cond
        (str/starts-with? n ".trash-")
        (when-let [[_ ticket] (re-matches #"\.trash-([A-Za-z0-9][A-Za-z0-9_-]*)-[0-9]+" n)]
          (cond
            (nil? (scratch-mark-in ticket dir)) (log! (str "scratch: hold leftover=" n " reason=not-ours"))
            (not dry-run?) (delete-scratch-trash! dir)))

        (re-matches #"[A-Za-z0-9][A-Za-z0-9_-]*" n)
        (let [trash (fs/path (scratch-root) (str ".trash-" n "-" (System/currentTimeMillis)))
              hold (scratch-hold n gh-cache true)
              ;; Reading the contents can take long and a guard also holds up other
              ;; tickets, so under it only ownership and use are checked again:
              ;; without a lock or a process nobody changed the contents since.
              result (cond
                       hold hold
                       dry-run? "dry-run"
                       :else (with-ticket-lock-guard n
                               #(or (scratch-hold n gh-cache false)
                                    (do (fs/move dir trash {:atomic-move true}) :moved))))]
          (when-not (contains? #{"recent" "locked"} result)
            (log! (str "scratch: " (if (= :moved result) "delete" "hold") " ticket=" n (when-not (= :moved result) (str " reason=" result)))))
          (when (= :moved result) (delete-scratch-trash! trash)))
        :else nil))))

(defn scratch-prompt [dir]
  (str "Regenerable scratch for this ticket: " dir " (also in $CODEX_TASK_BOARD_SCRATCH_DIR). It is on the container's own disk, not on the PVC, and takes precedence over the placement rule above for what can be made again: "
       "cache/ for tool caches (set UV_CACHE_DIR, PIP_CACHE_DIR, npm_config_cache, HF_HOME, GRADLE_USER_HOME and the like to a directory in it), venv/<name>/ for virtualenvs, arrays/ for .npy/.npz/.pkl, frames/ for intermediate images, clones/<name>/ for temporary clones of third-party repositories. "
       "Putting something there declares that it can be made again; anything elsewhere or of another kind counts as unknown and keeps the whole directory from being reclaimed. "
       "It is erased without notice when the Pod is replaced, which can happen several times a day, and by the runner after " scratch-idle-hours " hours without a run. "
       "So never keep there: deliverables, evidence, trained weights, hand-edited files, uncommitted or unpushed changes, the only copy of anything, or what takes more than about 30 minutes to make again. Keep those in the run workspace or their proper place, and keep the scripts and parameters that regenerate the scratch content there too. "
       "Stay below about " (quot scratch-ticket-bytes 1073741824) " GiB. A later run of this ticket finds the same directory: reuse what is still there, and check that a file is complete before using it. "
       "Containers started through docker cannot mount it. When intermediates of this run had to go to the run workspace, delete the ones you created once the adopted output is saved and verified.\n"))
