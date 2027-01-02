
(defn prune-ghq-worktrees!
  [{:keys [dry-run? stats stop?] :as ctx}]
  (let [dir (fs/path (root) "ghq-worktrees")]
    (doseq [file (if (fs/directory? dir) (sort-by str (fs/list-dir dir)) [])
            :let [n (str (fs/file-name file))
                  ticket-id (second (re-matches #"([A-Za-z0-9][A-Za-z0-9_-]*)\.edn" n))]
            :when (and ticket-id (not (stop?)) (fs/regular-file? file {:nofollow-links true}))]
      (try
        (let [pre (prune-ticket-status ctx ticket-id)]
          (if-not (:eligible? pre)
            (swap! stats update-in [:ghq-skipped (:reason pre)] (fnil inc 0))
            (with-ticket-lock-guard
             ticket-id
             (fn []
               (let [status (prune-ticket-status ctx ticket-id)]
                 (if-not (:eligible? status)
                   (swap! stats update-in [:ghq-skipped (:reason status)] (fnil inc 0))
                   (let [entries (ghq-registry ticket-id)
                         kept (vec (for [entry entries
                                         :let [[result reason] (try (prune-ghq-entry! ctx ticket-id entry)
                                                                    (catch Exception e [:held (str "error " (one-line (.getMessage e)))]))]
                                         :when (case result
                                                 :deleted (do (swap! stats update :ghq-deleted (fnil inc 0)) dry-run?)
                                                 :gone (do (log! (str "prune: ghq-gone " (:path entry)))
                                                           (swap! stats update :ghq-deleted (fnil inc 0)) dry-run?)
                                                 :held (do (swap! stats update :ghq-held (fnil inc 0))
                                                           (log! (str "prune: ghq-hold " (:path entry) " reason=" reason))
                                                           true)
                                                 true)]
                                     entry))]
                     (when (and (not dry-run?) (not= kept entries))
                       (write-ghq-registry! ticket-id kept)))))))))
        (catch Exception e
          (log! (str "prune: ghq-hold ticket=" ticket-id " reason=error " (one-line (.getMessage e)))))))))

(defn prune-empty-ticket-dir!
  "Removes workspaces/<ticket>/ once no run is left, whatever the ticket status.
  The delete is non-recursive, so a directory that is not empty is never touched."
  [{:keys [dry-run? planned stats]} ticket-dir]
  (let [ticket-id (fs/file-name ticket-dir)]
    (with-ticket-lock-guard
     ticket-id
     (fn []
       (when (and (not (protected-workspaces ticket-id))
                  (fs/directory? ticket-dir {:nofollow-links true})
                  (not (fs/exists? (lock-path ticket-id))))
         (let [entries (fs/list-dir ticket-dir)]
           (cond
             (and dry-run? (every? #(contains? @planned (str %)) entries))
             (do
               (swap! stats update :empty-dirs inc)
               (log! (str "prune: delete-empty " ticket-dir " (dry-run)")))

             (and (not dry-run?) (empty? entries))
             (do
               (fs/delete ticket-dir)
               (swap! stats update :empty-dirs inc)
               (log! (str "prune: delete-empty " ticket-dir))))))))))

(def generated-reclaim-warnings (atom #{}))

(defn generated-reclaim-mode []
  (let [path (fs/path (root) "generated-reclaim.edn")
        file? (fs/exists? path {:nofollow-links true})
        raw (if file? (try (:mode (read-edn-file path nil)) (catch Exception _ ::invalid))
                (let [s (some-> (System/getenv "CODEX_TASK_BOARD_GENERATED_RECLAIM") str/trim str/lower-case)]
                  (if (str/blank? s) :on (keyword s))))]
    (if (contains? #{:off :dry-run :on} raw) raw
        (do (when-not (contains? @generated-reclaim-warnings [file? raw])
              (swap! generated-reclaim-warnings conj [file? raw])
              (log! "generated-reclaim: warning invalid mode, using off"))
            :off))))

(defn reuse-drop-dist-enabled? []
  (try
    (let [path (fs/path (root) "generated-reclaim.edn")
          file? (fs/exists? path {:nofollow-links true})
          settings (if file? (read-edn-file path ::invalid) {})]
      ;; Only an effective :on mode deletes; :dry-run, :off and invalid modes keep dist.
      (and (map? settings)
           (= :on (generated-reclaim-mode))
           (true? (get settings :reuse-drop-dist true))))
    (catch Exception _ false)))

(defn reuse-drop-dist! [old repo path verifier reason ticket-id]
  (try
    (let [dir (fs/path old path)
          hold (or (when-not (fs/directory? dir {:nofollow-links true}) "not-a-directory")
                   (verifier old)
                   (inspect-ignored old repo))]
      (if hold
        (do (log! (str "workspace-reuse: dist-drop-held ticket=" ticket-id " repo=" repo " reason=" reason " hold=" hold)) reason)
        (do (fs/delete-tree dir)
            (log! (str "workspace-reuse: dist-dropped ticket=" ticket-id " repo=" repo " path=" path))
            nil)))
    (catch Exception e
      (log! (str "workspace-reuse: dist-drop-failed ticket=" ticket-id " repo=" repo " reason=" reason " error=" (one-line (.getMessage e))))
      reason)))

(defn generated-ticket-hold [ticket-id]
  (let [cards (board-card-entries ticket-id)
        ticket (ticket-frontmatter-or-nil ticket-id)]
    (cond (protected-workspaces ticket-id) "workspace-protected"
          (fs/exists? (lock-path ticket-id) {:nofollow-links true}) "locked"
          (nil? cards) "board-unreadable"
          (nil? ticket) "ticket-missing"
          ;; One Done card or one checked status::done Archive card (BOXP-1136).
          (not (and (= 1 (count cards)) (settled-card-lane (first cards)))) "not-single-done-card"
          (not= "done" (str/trim (str (:status ticket)))) "not-done")))

(defn retained-done-latest-enabled? []
  (and (not= "off" (some-> (System/getenv "CODEX_TASK_BOARD_GENERATED_RECLAIM_RETAINED_DONE") str/trim str/lower-case))
       (not= false (try (:retained-done-latest (read-edn-file (fs/path (root) "generated-reclaim.edn") nil)) (catch Exception _ false)))))

(defn retained-done-run?
  "True when the ticket is unlocked, has a single Done card, status done and
  its `closed` date and the run start are both past the workspace retention:
  the window in which the prune already deletes a clean run outright, latest
  run included. Only then may the content-proven reclaim passes ignore the
  latest-run protection; every other proof and hold still applies."
  [ticket-id run-id]
  (boolean
   (and (retained-done-latest-enabled?)
        (nil? (generated-ticket-hold ticket-id))
        (:eligible? (prune-ticket-decision (ticket-frontmatter-or-nil ticket-id)
                                           (java.time.LocalDate/now java.time.ZoneOffset/UTC)
                                           (workspace-retention-days)))
        (:eligible? (prune-run-decision run-id (now) (workspace-retention-days))))))

(defn content-proof-run-decision
  "stale-run-decision, except that the latest-run protection is lifted for a
  run of a ticket whose Done retention has passed (retained-done-run?)."
  [ticket-id run-id ids hours]
  (let [decision (stale-run-decision run-id ids (now) hours (keep-latest-runs))]
    (if (and (= "latest-run" (:reason decision)) (retained-done-run? ticket-id run-id))
      ;; Only the latest-run slot is lifted: the minimum age (hours) is still
      ;; evaluated by re-running the decision with no competing run ids.
      (let [aged (stale-run-decision run-id [] (now) hours (keep-latest-runs))]
        (if (:eligible? aged)
          {:eligible? true :basis :retained-done-latest}
          aged))
      decision)))

(defn generated-run-hold [ticket-id run-id hours]
  (let [path (run-workspace-dir ticket-id run-id)
        ids (map fs/file-name (child-directories (fs/path (workspaces-dir) ticket-id)))
        decision (content-proof-run-decision ticket-id run-id ids hours)]
    (cond (not (:eligible? decision)) (:reason decision)
          (not (safe-run-workspace-path? ticket-id run-id path)) "unsafe-path"
          :else (stale-process-hold (fs/real-path path)))))

(defn generated-git [co & args]
  (command-result (into ["git" "-C" (str co)] args) {:timeout-seconds 60}))

(defn generated-input-hold [co paths required-lock?]
  (let [tracked (apply generated-git co (concat ["ls-files" "-z" "--"] paths))
        names (set (str/split (:out tracked) #"\u0000"))
        status (apply generated-git co (concat ["status" "--porcelain" "-z" "--"] paths))]
    (cond (or (not (zero? (:exit tracked))) (not (zero? (:exit status)))) "git-error"
          (and required-lock? (or (not (contains? names (first paths)))
                                  (not-any? names (rest paths)))) "inputs-untracked"
          (not (str/blank? (:out status))) "inputs-modified")))

(defn generated-candidate-hold [run-real co rel checkouts]
  (let [path (fs/path co rel)
        nofollow (into-array java.nio.file.LinkOption [java.nio.file.LinkOption/NOFOLLOW_LINKS])
        tracked (generated-git co "ls-files" "-z" "--" rel)]
    (cond
      (not (java.nio.file.Files/isDirectory path nofollow)) "not-real-directory"
      (not= (fs/real-path path) (fs/path (fs/real-path co) rel)) "unsafe-path"
      (not (fs/starts-with? (fs/real-path path) run-real)) "unsafe-path"
      (not (zero? (:exit tracked))) "git-error"
      (not (str/blank? (:out tracked))) "tracked-files"
      (some #(fs/starts-with? (fs/real-path %) (fs/real-path path)) checkouts) "nested-checkout"
      :else
      (let [scan (command-result ["find" "-P" (str path) "(" "-name" ".git" "-o" "(" "-type" "f" "-links" "+1" ")" ")" "-print0"] {:timeout-seconds 60})
            links (command-result ["find" "-P" (str run-real) "(" "-name" ".git" "-o" "-path" (str path) ")" "-prune" "-o" "-type" "l" "-print0"] {:timeout-seconds 60})]
        (cond (or (not (zero? (:exit scan))) (not (zero? (:exit links)))) "walk-failed"
              (not (str/blank? (:out scan))) "nested-git-or-hardlink"
              (some (fn [link] (try (fs/starts-with? (fs/real-path link) (fs/real-path path))
                                    (catch java.nio.file.NoSuchFileException _ false)))
                    (remove str/blank? (str/split (:out links) #"\u0000"))) "symlink-dependency")))))

(defn generated-measure [path]
  (let [prefix (if (zero? (:exit (command-result ["sh" "-c" "command -v nice >/dev/null && command -v ionice >/dev/null"]))) ["nice" "-n" "19" "ionice" "-c3"] [])
        result (command-result (into prefix ["du" "-sxk" (str path)]) {:timeout-seconds 60})]
    (when (zero? (:exit result))
      (when-let [[_ n] (re-find #"^(\d+)" (:out result))] (* 1024 (Long/parseLong n))))))

(defn generated-recheck [ticket-id run-id hours path]
  (or (generated-ticket-hold ticket-id)
      (generated-run-hold ticket-id run-id hours)
      (when-not (fs/directory? path {:nofollow-links true}) "not-real-directory")))

(defn dehydrated-marker [co]
  (when-let [dir (git-path co "--git-dir")]
    (fs/path dir "codex-task-board-dehydrated")))

(defn dehydrated-paths [marker]
  (remove str/blank? (str/split (slurp (str marker)) #"\u0000")))

(defn dehydrated-index-entries
  "Map of path -> {:mode :sha} for stage-0 index entries."
  [co]
  (let [index (generated-git co "ls-files" "-s" "-z")]
    (when (zero? (:exit index))
      (into {} (keep #(when-let [[_ mode sha rel] (re-matches #"(?s)(\d+) ([0-9a-f]+) 0\t(.*)" %)]
                        [rel {:mode mode :sha sha}]))
            (str/split (:out index) #"\u0000")))))

(defn owner-executable? [path]
  (contains? (fs/posix-file-permissions path {:nofollow-links true})
             java.nio.file.attribute.PosixFilePermission/OWNER_EXECUTE))

(defn worktree-matches-blob?
  "True only when the worktree bytes at rel are exactly the indexed blob
  (no clean filter / eol conversion applied while hashing) and checkout of
  that blob reproduces the same bytes (smudge/eol/ident/encoding leave it
  unchanged). This guarantees deleting and later restoring is lossless."
  [co rel sha]
  (try
    (let [raw @(p/process ["git" "-C" (str co) "hash-object" "--no-filters" "--" rel] {:out :string :err :string})
          smudged @(p/process ["bash" "-c" "set -o pipefail; git -C \"$1\" cat-file --filters --path=\"$2\" \"$3\" | git -C \"$1\" hash-object --no-filters --stdin" "bash" (str co) rel sha]
                              {:out :string :err :string})]
      (and (zero? (:exit raw)) (= sha (str/trim (:out raw)))
           (zero? (:exit smudged)) (= sha (str/trim (:out smudged)))))
    (catch Exception _ false)))

(defn dehydrated-present?
  "True when a dehydrated path exists with content that is not the indexed
  blob (new local data) or whose executable bit differs from the indexed
  mode (a local chmod that checkout-index -f would overwrite). Paths already
  restored to the exact blob and mode are not a conflict, so a partially or
  fully restored checkout stays reusable/prunable."
  [co marker]
  (let [present (filter #(fs/exists? (fs/path co %) {:nofollow-links true}) (dehydrated-paths marker))
        entries (when (seq present) (dehydrated-index-entries co))]
    (boolean
     (some (fn [rel]
             (let [path (fs/path co rel)
                   {:keys [mode sha]} (get entries rel)
                   same (and sha (fs/regular-file? path {:nofollow-links true})
                             (worktree-matches-blob? co rel sha))]
               (not (and same
                         (#{"100644" "100755"} mode)
                         (= (= mode "100755") (owner-executable? path))))))
           present))))

(defn git-with-paths [co args paths]
  (try
    @(p/process (into ["git" "-C" (str co)] args)
                {:in (str (str/join "\u0000" paths) "\u0000") :out :string :err :string})
    (catch Exception _ {:exit -1})))

(defn rehydrate-checkout! [co]
  (try
    (when-let [marker (dehydrated-marker co)]
      (when (fs/exists? marker {:nofollow-links true})
        (let [paths (vec (dehydrated-paths marker))]
          (if (dehydrated-present? co marker)
            "dehydrated-path-present"
            (if (and (zero? (:exit (git-with-paths co ["update-index" "-z" "--no-skip-worktree" "--stdin"] paths)))
                     (zero? (:exit (git-with-paths co ["checkout-index" "-z" "-f" "--stdin"] paths)))
                     (every? #(fs/exists? (fs/path co %) {:nofollow-links true}) paths)
                     ;; Verify only the restored paths: unrelated local
                     ;; changes elsewhere must not leave the marker behind.
                     (let [status (generated-git co "status" "--porcelain" "-z" "--untracked-files=no")
                           wanted (set paths)]
                       (and (zero? (:exit status))
                            (not-any? #(and (> (count %) 3) (wanted (subs % 3)))
                                      (str/split (:out status) #"\u0000")))))
              (do (fs/delete marker) nil)
              "rehydrate-failed verification")))))
    (catch Exception e (str "rehydrate-failed " (one-line (.getMessage e))))))

(defn dehydrate-run-hold [ticket-id run-id hours]
  (let [started (run-id-instant run-id) path (run-workspace-dir ticket-id run-id)]
    (cond (nil? started) "run-id-timestamp-unparseable"
          (.isAfter started (.minus (now) (java.time.Duration/ofHours hours))) "within-stale-retention"
          (not (safe-run-workspace-path? ticket-id run-id path)) "unsafe-path"
          :else (stale-process-hold (fs/real-path path)))))

(defn dehydrate-scan
  "With allow-dirty? a checkout holding local changes is still scanned, but
  every path git status reports (modified, staged, renamed, untracked) is
  left alone: only tracked files identical to their index blob are listed."
  [run co checkouts min-bytes allow-dirty?]
  (let [marker (dehydrated-marker co)
        status (generated-git co "status" "--porcelain" "-z" "--untracked-files=all")
        ;; -z entries are "XY path"; a rename adds the bare source path.
        changed (into #{} (mapcat #(if (and (> (count %) 3) (= \space (nth % 2))) [% (subs % 3)] [%]))
                      (remove str/blank? (str/split (str (:out status)) #"\u0000")))
        nested? (some #(and (not= (str %) (str co))
                            (or (fs/starts-with? % co) (fs/starts-with? co %))) checkouts)]
    (cond
      (nil? marker) {:hold "git-error"}
      nested? {:hold "nested-checkout"}
      (fs/exists? marker {:nofollow-links true}) {:already true}
      (not (zero? (:exit status))) {:hold "git-error"}
      (and (not allow-dirty?) (not (str/blank? (:out status)))) {:hold "uncommitted-changes"}
      (some #(fs/exists? (fs/path (fs/parent marker) %) {:nofollow-links true})
            ["MERGE_HEAD" "rebase-merge" "rebase-apply" "CHERRY_PICK_HEAD" "REVERT_HEAD" "BISECT_LOG" "index.lock"]) {:hold "git-operation-in-progress"}
      :else
      (let [index (generated-git co "ls-files" "-s" "-z")
            tags (generated-git co "ls-files" "-t" "-z")
            links (command-result ["find" "-P" (str run) "-name" ".git" "-prune" "-o" "-type" "l" "-print0"] {:timeout-seconds 60})]
        (if (some #(not (zero? (:exit %))) [index tags links])
          {:hold "git-error"}
          (let [mismatches (volatile! 0)
                skipped (set (map #(subs % 2) (filter #(or (str/starts-with? % "S ") (re-find #"^[a-z] " %)) (str/split (:out tags) #"\u0000"))))
                ;; Symlink targets may be files or directories; a link to a
                ;; directory protects every tracked file underneath it.
                targets (vec (distinct (keep #(try (fs/real-path %) (catch java.nio.file.NoSuchFileException _ nil)) (remove str/blank? (str/split (:out links) #"\u0000")))))
                files (keep (fn [entry]
                              (when-let [[_ mode sha stage rel] (re-matches #"(?s)(100644|100755) ([0-9a-f]+) ([0-9])\t(.*)" entry)]
                                (let [path (fs/path co rel)]
                                  (when (and (= stage "0") (not (skipped rel)) (not (changed rel))
                                             (fs/regular-file? path {:nofollow-links true})
                                             (>= (fs/get-attribute path "basic:size" {:nofollow-links true}) min-bytes)
                                             (= 1 (fs/get-attribute path "unix:nlink" {:nofollow-links true}))
                                             (fs/starts-with? (fs/real-path path) (fs/real-path co))
                                             (let [real (fs/real-path path)] (not-any? #(fs/starts-with? real %) targets))
                                             (if (worktree-matches-blob? co rel sha) true
                                                 (do (vswap! mismatches inc) false)))
                                    rel)))) (str/split (:out index) #"\u0000"))
                bytes (reduce (fn [n rel] (let [v (generated-measure (fs/path co rel))] (if (and n v) (+ n v) (reduced nil)))) 0 files)]
            (if (nil? bytes) {:hold "measurement-failed"} {:files (vec files) :bytes bytes :marker marker :hash-mismatches @mismatches :status (:out status) :dirty (not (str/blank? (:out status)))})))))))

(defn dehydrate-pass! [mode hours cap stop? stats count-done]
  (let [flag (fs/path (root) "generated-reclaim.edn")
        enabled? (and (not= "off" (some-> (System/getenv "CODEX_TASK_BOARD_GENERATED_RECLAIM_DEHYDRATE") str/trim str/lower-case))
                      (not= false (try (:dehydrate (read-edn-file flag nil)) (catch Exception _ false))))
        allow-dirty? (and (not= "off" (some-> (System/getenv "CODEX_TASK_BOARD_DEHYDRATE_DIRTY") str/trim str/lower-case))
                          (not= false (try (:dehydrate-dirty (read-edn-file flag nil)) (catch Exception _ false))))
        min-bytes (prune-setting "CODEX_TASK_BOARD_DEHYDRATE_MIN_BYTES" #(parse-bounded-long % 262144 1))]
    (when enabled?
      (doseq [ticket-dir (child-directories (workspaces-dir)) :while (and (not (stop?)) (< (count-done) cap))
              :let [ticket (fs/file-name ticket-dir)] :when (nil? (generated-ticket-hold ticket))
              run (child-directories ticket-dir) :while (and (not (stop?)) (< (count-done) cap))
              :let [run-id (fs/file-name run)] :when (nil? (dehydrate-run-hold ticket run-id hours))]
        (try
          (let [checkouts (find-checkouts run)]
            (doseq [co checkouts :while (and (not (stop?)) (< (count-done) cap))]
              (let [{:keys [hold already files bytes hash-mismatches dirty]} (dehydrate-scan run co checkouts min-bytes allow-dirty?)
                    display (str (fs/relativize run co))
                    recheck (when (and (not hold) (seq files) (= mode :on))
                              (with-ticket-lock-guard ticket
                                #(or (generated-ticket-hold ticket) (dehydrate-run-hold ticket run-id hours)
                                     (let [fresh (dehydrate-scan run co (find-checkouts run) min-bytes allow-dirty?)]
                                       (cond (:hold fresh) (:hold fresh)
                                             (not= files (:files fresh)) "candidates-changed"
                                             :else (try
                                                     (let [marker (:marker fresh)
                                                           temp (fs/create-temp-file {:dir (fs/parent marker) :prefix "dehydrate-"})]
                                                       (spit (str temp) (str (str/join "\u0000" files) "\u0000"))
                                                       (fs/move temp marker {:replace-existing true :atomic-move true})
                                                       (if-not (zero? (:exit (git-with-paths co ["update-index" "-z" "--skip-worktree" "--stdin"] files)))
                                                         "update-index-failed"
                                                         (do (doseq [rel files] (fs/delete (fs/path co rel)))
                                                             ;; Local changes must read exactly as before.
                                                             (let [status (generated-git co "status" "--porcelain" "-z" "--untracked-files=all")]
                                                               (when (or (not (zero? (:exit status))) (not= (:out status) (:status fresh))) "post-verify-failed")))))
                                                     (catch Exception e (str "dehydrate-failed " (one-line (.getMessage e))))))))))
                    result (cond hold :held (= recheck "post-verify-failed") :held recheck :skipped-recheck (and (seq files) (= mode :on)) :reclaimed (seq files) :would-reclaim :else nil)
                    reason (or hold recheck)]
                (when already (swap! stats update :already-dehydrated inc))
                (when hash-mismatches (swap! stats update :dehydrate-hash-mismatches + hash-mismatches))
                (when result
                  (workspace-metrics-write! {:event :generated-reclaim :kind :tracked-dehydrate :ticket ticket :run run-id :path display :files (count files) :allocated-bytes bytes :result result :reason reason :dirty (boolean dirty)})
                  (if reason
                    (do (swap! stats update :held inc) (swap! stats update-in [:held-by-reason reason] (fnil inc 0)) (log! (str "generated-reclaim: hold " display " reason=" reason)))
                    (do (swap! stats update result inc)
                        (swap! stats update :dehydrated-files + (count files))
                        (swap! stats update (if (= result :reclaimed) :reclaimed-allocated-bytes :would-reclaim-allocated-bytes) + bytes)
                        (log! (str "generated-reclaim: dehydrate " display " files=" (count files) " bytes=" bytes (when (= result :would-reclaim) " (dry-run)")))))))))
          (catch Exception e (log! (str "generated-reclaim: dehydrate error " run " " (one-line (.getMessage e))))))))))

(defn outside-copy-enabled? []
  ;; Eligibility is the stale prune's own, so the pass follows its switch.
  (and (stale-prune-enabled?)
       (not= "off" (some-> (System/getenv "CODEX_TASK_BOARD_OUTSIDE_COPY_RECLAIM") str/trim str/lower-case))
       (not= false (try (:outside-copies (read-edn-file (fs/path (root) "generated-reclaim.edn") nil)) (catch Exception _ false)))))

(defn outside-copy-active-run
  "Run id of the live run holding the ticket lock, :unreadable when the lock
  does not name one, nil when the ticket is not locked."
  [ticket-id]
  (when (fs/exists? (lock-path ticket-id) {:nofollow-links true})
    (let [info (try (lock-prune-info (read-edn-file (lock-path ticket-id) nil) ticket-id) (catch Exception _ nil))]
      (or (:active-run-id info) :unreadable))))

(defn outside-copy-ticket-hold
  "Unlike generated-ticket-hold the ticket may be in any lane: only runs the
  stale prune already treats as deletable are touched. A ticket locked by a
  live run is handled like the stale prune's locked-active path when
  allow-active? is set: its other stale runs stay eligible."
  ([ticket-id] (outside-copy-ticket-hold ticket-id false))
  ([ticket-id allow-active?]
   (let [active (outside-copy-active-run ticket-id)]
     (cond (protected-workspaces ticket-id) "workspace-protected"
           (and active (or (not allow-active?) (= :unreadable active))) "locked"
           (nil? (board-card-lanes ticket-id)) "board-unreadable"
           (nil? (ticket-frontmatter-or-nil ticket-id)) "ticket-missing"))))

(defn outside-copy-run-hold [ticket-id run-id]
  (let [path (run-workspace-dir ticket-id run-id)
        ids (map fs/file-name (child-directories (fs/path (workspaces-dir) ticket-id)))
        decision (content-proof-run-decision ticket-id run-id ids (stale-retention-hours))]
    (cond (= run-id (outside-copy-active-run ticket-id)) "active-run"
          (not (:eligible? decision)) (:reason decision)
          (not (safe-run-workspace-path? ticket-id run-id path)) "unsafe-path"
          :else (stale-process-hold (fs/real-path path)))))

(defn outside-copy-git
  "Git against common-dir, bounded by the seconds the pass may still run (left)
  and by cap. Not started once the budget ran out: reported as a failure."
  [common-dir left cap & args]
  (if (pos? (left))
    (command-result (into ["git" (str "--git-dir=" common-dir)] args) {:timeout-seconds (max 1 (min cap (left)))})
    {:exit -1 :out "" :err "outside-copy budget exhausted"}))

(defn outside-copy-origin-blobs
  "sha -> true for every blob in the remote-tracking default branch of the
  repository behind common-dir, or nil when it cannot be read. Only
  remote-tracking refs count: their content is known to exist on GitHub.
  :commit holds the commit the tree was listed from. left returns the
  seconds the pass may still run."
  [common-dir left]
  (let [git (fn [& args] (apply outside-copy-git common-dir left 120 args))
        commit (some #(let [r (git "rev-parse" "--verify" "-q" (str % "^{commit}"))
                            sha (str/trim (:out r))]
                        (when (and (zero? (:exit r)) (re-matches #"[0-9a-f]{40,64}" sha)) sha))
                     ["refs/remotes/origin/HEAD" "refs/remotes/origin/main" "refs/remotes/origin/master"])
        tree (when commit (git "ls-tree" "-r" "-z" commit))]
    (when (and tree (zero? (:exit tree)))
      (into {:commit commit} (keep #(when-let [[_ sha] (re-matches #"(?s)(?:100644|100755) blob ([0-9a-f]+)\t.*" %)] [sha true]))
            (str/split (:out tree) #"\u0000")))))

(defn outside-copy-pin!
  "Keeps commit (and so every blob the ledger restores from) reachable in the
  shared clone after origin's branch moves on and Git collects garbage.
  Returns the ref name, or nil when the ref could not be written and read back."
  [common-dir commit left]
  (let [ref (str "refs/codex-task-board/outside-copy-reclaim/" commit)
        git (fn [& args] (apply outside-copy-git common-dir left 30 args))]
    (when (and commit
               (zero? (:exit (git "update-ref" ref commit)))
               (= commit (str/trim (:out (git "rev-parse" "--verify" "-q" (str ref "^{commit}"))))))
      ref)))

(defn outside-copy-link-targets
  "Real paths (strings) that symlinks anywhere under the task-board state and
  the workspaces resolve to, so a copy referenced from another run or from the
  run records is kept. nil when the scan did not complete."
  [timeout-seconds]
  (let [all (vec (distinct (keep #(try (str (fs/real-path %)) (catch Exception _ nil)) [(root) (workspaces-dir)])))
        roots (remove (fn [r] (some #(and (not= r %) (fs/starts-with? (fs/path r) (fs/path %))) all)) all)
        scan (command-result (vec (concat ["find" "-P"] roots ["-type" "l" "-print0"])) {:timeout-seconds timeout-seconds})]
    (when (and (seq roots) (zero? (:exit scan)))
      (into #{} (keep #(try (str (fs/real-path %)) (catch Exception _ nil)))
            (remove str/blank? (str/split (:out scan) #"\u0000"))))))

(defn outside-copy-hashes
  "path -> raw blob sha (no clean filter). Files that vanish or cannot be
  hashed are simply absent from the result. left returns the seconds the pass
  may still run: every git call is bounded by it and hashing stops at zero."
  [common-dir paths left]
  (let [prefix (if (zero? (:exit (command-result ["sh" "-c" "command -v nice >/dev/null && command -v ionice >/dev/null"] {:timeout-seconds (max 1 (min 10 (left)))}))) ["nice" "-n" "19" "ionice" "-c2" "-n7"] [])
        one (fn [path] (let [r (command-result (into prefix ["git" (str "--git-dir=" common-dir) "hash-object" "--no-filters" "--" (str path)]) {:timeout-seconds (max 1 (min 60 (left)))})]
                         (when (zero? (:exit r)) (str/trim (:out r)))))]
    (into {}
          (mapcat (fn [chunk]
                    (let [r (if-not (pos? (left))
                              {:exit -1}
                              (try (let [proc (p/process (into prefix ["git" (str "--git-dir=" common-dir) "hash-object" "--no-filters" "--stdin-paths"])
                                                         {:in (str (str/join "\n" (map str chunk)) "\n") :out :string :err :string})
                                         res (deref proc (* 1000 (max 1 (left))) ::timeout)]
                                     (if (= ::timeout res) (do (p/destroy-tree proc) {:exit -1}) res))
                                   (catch Exception _ {:exit -1})))
                          lines (when (zero? (:exit r)) (str/split-lines (:out r)))]
                      (if (= (count lines) (count chunk))
                        (map vector chunk lines)
                        (keep (fn [path] (when (pos? (left)) (when-let [sha (one path)] [path sha]))) chunk)))))
          (partition-all 200 paths))))

(defn outside-copy-files
  "Regular single-link files of at least min-bytes in the run that belong to
  no checkout (nested repositories included) and are not reachable through a
  symlink, neither one inside the run nor one in external-targets (real paths
  of link targets found elsewhere). Each is {:path :rel :blocks-bytes :size
  :mtime}; nil on scan error or once left (seconds the pass may still run) ran out."
  [run-path min-bytes external-targets left]
  (let [run-real (fs/real-path run-path)
        limit #(max 1 (min 300 (left)))
        linked? (fn [path] (loop [p path]
                             (cond (nil? p) false
                                   (contains? external-targets (str p)) true
                                   (= p run-real) false
                                   :else (recur (fs/parent p)))))
        checkouts (mapv fs/real-path (find-checkouts run-path))
        scan (command-result ["find" "-P" (str run-real) "-name" ".git" "-prune" "-o" "-type" "f" "-links" "1" "-size" (str "+" (max 0 (dec min-bytes)) "c") "-printf" "%b\\t%s\\t%T@\\t%p\\0"] {:timeout-seconds (limit)})
        links (command-result ["find" "-P" (str run-real) "-name" ".git" "-prune" "-o" "-type" "l" "-print0"] {:timeout-seconds (limit)})]
    (when (and (pos? (left)) (zero? (:exit scan)) (zero? (:exit links)))
      (let [targets (vec (distinct (keep #(try (fs/real-path %) (catch Exception _ nil)) (remove str/blank? (str/split (:out links) #"\u0000")))))]
        (vec (keep (fn [entry]
                     (when-let [[_ blocks size mtime file] (re-matches #"(?s)(\d+)\t(\d+)\t([0-9.]+)\t(.*)" entry)]
                       (let [path (fs/path file) rel (str (fs/relativize run-real path))]
                         (when (and (not (re-find #"[\t\n\r]" rel))
                                    (not-any? #(fs/starts-with? path %) checkouts)
                                    (not-any? #(fs/starts-with? path %) targets)
                                    (not (linked? path)))
                           {:path path :rel rel :blocks-bytes (* 512 (Long/parseLong blocks)) :size (Long/parseLong size) :mtime mtime}))))
                   (str/split (:out scan) #"\u0000")))))))

(defn outside-copy-common-dirs
  "Absolute common git dirs of the shared clones behind the ticket's run checkouts."
  [ticket-dir left]
  (vec (distinct
        (for [run (child-directories ticket-dir)
              co (try (find-checkouts run) (catch Exception _ []))
              :while (pos? (left))
              :let [r (command-result ["git" "-C" (str co) "rev-parse" "--path-format=absolute" "--git-common-dir"] {:timeout-seconds (max 1 (min 60 (left)))})]
              :let [dir (str/trim (:out r))]
              ;; A clone living inside a run can vanish with it; only shared
              ;; clones outside the workspaces are a durable restore source.
              :when (and (zero? (:exit r)) (not (str/blank? dir))
                         (try (not (fs/starts-with? (fs/real-path dir) (fs/real-path (workspaces-dir)))) (catch Exception _ false)))]
          dir))))

(defn outside-copy-reclaim-pass!
  "Stale runs are kept whole when anything lies outside their checkouts. Most
  of those bytes are verification copies of tracked assets, so files there
  that are byte-identical to a blob on origin's default branch are removed
  (ledger first, restorable with git cat-file). Unique files, directories,
  checkouts and the retention rules are left as they are."
  [mode stop? stats]
  (when (outside-copy-enabled?)
    (let [min-bytes (prune-setting "CODEX_TASK_BOARD_OUTSIDE_COPY_MIN_BYTES" #(parse-bounded-long % 65536 1))
          budget (prune-setting "CODEX_TASK_BOARD_OUTSIDE_COPY_BUDGET_SECONDS" #(parse-bounded-long % 600 1))
          deadline (.plusSeconds (java.time.Instant/now) budget)
          ;; Seconds the pass may still run: every scan, hash and delete is bounded by it.
          left #(if (stop?) 0 (.getSeconds (java.time.Duration/between (java.time.Instant/now) deadline)))
          done? #(not (pos? (left)))
          link-targets (outside-copy-link-targets (max 1 (min 300 (left))))
          pins (atom {})
          pin-of (fn [dir commit] (if (contains? @pins dir) (get @pins dir)
                                      (let [v (outside-copy-pin! dir commit left)] (swap! pins assoc dir v) v)))
          cache-path (fs/path (root) "metrics" "outside-copy-scan-cache.edn")
          loaded (let [v (try (read-edn-file cache-path {}) (catch Exception _ {}))] (if (map? v) v {}))
          cache (atom (into {} (filter (fn [[k v]] (and (string? k) (set? v) (fs/directory? (fs/path (workspaces-dir) k)))) loaded)))
          blobs (atom {})
          blobs-of (fn [dir] (if (contains? @blobs dir) (get @blobs dir)
                                 (let [v (outside-copy-origin-blobs dir left)] (swap! blobs assoc dir v) v)))
          ledger (fs/path (root) "metrics" "outside-copy-reclaim-ledger.tsv")
          skip! (fn [reason] (swap! stats update-in [:outside-copy-skipped reason] (fnil inc 0)))]
      (when (nil? link-targets) (skip! "link-scan-failed"))
      (doseq [ticket-dir (when link-targets (child-directories (workspaces-dir))) :while (not (done?))
              :let [ticket (fs/file-name ticket-dir)]]
        (try
          (if-let [reason (outside-copy-ticket-hold ticket true)]
            (skip! reason)
            (let [active? (some? (outside-copy-active-run ticket))
                  sources (delay (vec (keep (fn [dir] (when-let [m (blobs-of dir)] [dir m])) (outside-copy-common-dirs ticket-dir left))))]
              (doseq [run (child-directories ticket-dir) :while (not (done?))
                      :let [run-id (fs/file-name run) key (str ticket "/" run-id)]]
                (try
                  (if-let [reason (outside-copy-run-hold ticket run-id)]
                    (skip! (first (str/split reason #" ")))
                    (let [files (outside-copy-files run min-bytes link-targets left)
                          basis (:basis (content-proof-run-decision ticket run-id (map fs/file-name (child-directories ticket-dir)) (stale-retention-hours)))
                          known (get @cache key #{})
                          fresh (remove #(known [(:rel %) (:size %) (:mtime %)]) files)]
                      (cond
                        (nil? files) (skip! "scan-failed")
                        (empty? fresh) nil
                        (empty? @sources) (skip! "no-origin-blobs")
                        :else
                        (let [hashes (outside-copy-hashes (ffirst @sources) (map :path fresh) left)
                              source-of (fn [sha] (some (fn [[dir m]] (when (get m sha) dir)) @sources))
                              matched (vec (keep (fn [f] (when-let [sha (get hashes (:path f))]
                                                           (when-let [dir (source-of sha)]
                                                             (assoc f :sha sha :source dir :commit (some (fn [[d m]] (when (= d dir) (:commit m))) @sources))))) fresh))
                              misses (into #{} (keep (fn [f] (when (and (get hashes (:path f)) (not (source-of (get hashes (:path f)))))
                                                               [(:rel f) (:size f) (:mtime f)]))) fresh)
                              bytes (reduce + 0 (map :blocks-bytes matched))
                              removed (volatile! 0) removed-bytes (volatile! 0)
                              ;; A live run needs the guard for its heartbeat, so for
                              ;; its ticket only the status is rechecked under the guard
                              ;; and the files go outside it, as the stale prune does.
                              status #(or (cond (not active?) (outside-copy-ticket-hold ticket)
                                                (nil? (outside-copy-active-run ticket)) "lock-changed"
                                                :else (outside-copy-ticket-hold ticket true))
                                          (outside-copy-run-hold ticket run-id))
                              recheck (when (and (seq matched) (= mode :on))
                                        ((if active? (fn [_ f] (or (with-ticket-lock-guard ticket status) (f))) with-ticket-lock-guard) ticket
                                          #(or (status)
                                               (let [again (into {} (map (juxt :path identity)) (or (outside-copy-files run min-bytes link-targets left) []))
                                                     still (filterv (fn [f] (contains? again (:path f))) matched)
                                                     rehash (outside-copy-hashes (ffirst @sources) (map :path still) left)]
                                                 (fs/create-dirs (fs/parent ledger))
                                                 (doseq [f still :while (pos? (left))
                                                         ;; The restore source must outlive origin's branch: pin its commit first.
                                                         :let [pin (pin-of (:source f) (:commit f))]]
                                                   (if (and pin
                                                            (= (:sha f) (get rehash (:path f)))
                                                            (zero? (:exit (outside-copy-git (:source f) left 30 "cat-file" "-e" (str (:sha f) "^{blob}")))))
                                                     (try
                                                       (spit (str ledger)
                                                             (str (str/join "\t" [(str (now)) ticket run-id (:rel f) (:sha f) (:source f) (:blocks-bytes f)
                                                                                  (if (owner-executable? (:path f)) "100755" "100644") pin]) "\n")
                                                             :append true)
                                                       (fs/delete (:path f))
                                                       (vswap! removed inc) (vswap! removed-bytes + (:blocks-bytes f))
                                                       (catch Exception e
                                                         (log! (str "generated-reclaim: outside-copy delete-failed " key "/" (:rel f) " " (one-line (.getMessage e))))))
                                                     (swap! stats update :outside-copy-changed inc)))
                                                 nil))))
                              result (cond recheck :skipped-recheck (empty? matched) nil (= mode :on) :reclaimed :else :would-reclaim)]
                          (when (seq misses) (swap! cache update key (fnil into #{}) misses))
                          (when result
                            (workspace-metrics-write! (cond-> {:event :generated-reclaim :kind :outside-copy :ticket ticket :run run-id
                                                        :files (if (= result :reclaimed) @removed (count matched))
                                                        :allocated-bytes (if (= result :reclaimed) @removed-bytes bytes) :result result :reason recheck}
                                                       basis (assoc :basis basis)))
                            (when (and basis (= result :reclaimed))
                              (swap! stats update :retained-done-latest-allocated-bytes (fnil + 0) @removed-bytes))
                            (case result
                              :skipped-recheck (skip! (first (str/split recheck #" ")))
                              :reclaimed (do (swap! stats update :outside-copy-runs inc)
                                             (swap! stats update :outside-copy-files + @removed)
                                             (swap! stats update :outside-copy-allocated-bytes + @removed-bytes))
                              :would-reclaim (do (swap! stats update :outside-copy-runs inc)
                                                 (swap! stats update :outside-copy-files + (count matched))
                                                 (swap! stats update :outside-copy-would-allocated-bytes + bytes)))
                            (log! (str "generated-reclaim: outside-copy " key " result=" (name result) " files=" (count matched) " bytes=" bytes
                                       (when recheck (str " reason=" (one-line recheck))))))))))
                  (catch Exception e (log! (str "generated-reclaim: outside-copy run error " key " " (one-line (.getMessage e)))))))))
          (catch Exception e (log! (str "generated-reclaim: outside-copy ticket error " ticket " " (one-line (.getMessage e)))))))
      (try
        (fs/create-dirs (fs/parent cache-path))
        (let [temp (fs/create-temp-file {:dir (fs/parent cache-path) :prefix "outside-copy-cache-"})]
          (spit (str temp) (pr-str @cache))
          (fs/move temp cache-path {:replace-existing true :atomic-move true}))
        (catch Exception e (log! (str "generated-reclaim: outside-copy cache write failed " (one-line (.getMessage e)))))))))

(defn reclaim-generated-outputs! [{:keys [dry-run? stop?] :or {stop? (constantly false)}}]
  (let [configured (generated-reclaim-mode)
        mode (if (and dry-run? (not= :off configured)) :dry-run configured)
        hours (prune-setting "CODEX_TASK_BOARD_GENERATED_RECLAIM_MIN_AGE_HOURS" #(parse-bounded-long % 1 0))
        cap (prune-setting "CODEX_TASK_BOARD_GENERATED_RECLAIM_MAX_PER_PASS" #(parse-bounded-long % 50 1))
        free #(try (.getUsableSpace (java.io.File. (str (workspaces-dir)))) (catch Exception _ nil))
        before (free)
        stats (atom {:reclaimed 0 :would-reclaim 0 :held 0 :reclaimed-allocated-bytes 0 :would-reclaim-allocated-bytes 0 :dehydrated-files 0 :already-dehydrated 0 :dehydrate-hash-mismatches 0 :held-by-reason {} :skipped-tickets {} :skipped-runs {}
                     :outside-copy-runs 0 :outside-copy-files 0 :outside-copy-allocated-bytes 0 :outside-copy-would-allocated-bytes 0 :outside-copy-changed 0 :outside-copy-skipped {}})
        count-done #(+ (:reclaimed @stats) (:would-reclaim @stats))]
    (when (not= mode :off)
      (doseq [ticket-dir (child-directories (workspaces-dir)) :while (and (not (stop?)) (< (count-done) cap))]
        (let [ticket-id (fs/file-name ticket-dir)]
          (try
            (if-let [reason (generated-ticket-hold ticket-id)]
              (swap! stats update-in [:skipped-tickets reason] (fnil inc 0))
              (doseq [run-path (child-directories ticket-dir) :while (and (not (stop?)) (< (count-done) cap))]
                (try
                  (let [run-id (fs/file-name run-path)]
                    (if-let [run-reason (generated-run-hold ticket-id run-id hours)]
                      (swap! stats update-in [:skipped-runs run-reason] (fnil inc 0))
                      (let [run-real (fs/real-path run-path) checkouts (find-checkouts run-path)
                            basis (:basis (content-proof-run-decision ticket-id run-id (map fs/file-name (child-directories ticket-dir)) hours))]
                        (doseq [co checkouts :while (and (not (stop?)) (< (count-done) cap))]
                          (let [status (generated-git co "status" "--porcelain" "-z" "--ignored=matching")
                                origin (generated-git co "remote" "get-url" "origin")
                                repo (when (zero? (:exit origin)) (github-repo-from-remote-url (:out origin)))]
                            (when-not (zero? (:exit status)) (throw (ex-info "git status failed" {})))
                            (doseq [entry (str/split (:out status) #"\u0000")
                                    :while (and (not (stop?)) (< (count-done) cap))
                                    :when (str/starts-with? entry "!! ")]
                              (let [rel (subs entry 3)
                                    node (re-matches #"((?:.*/)?)(node_modules/)" rel)
                                    prefix (first (rest node))
                                    kind (cond (and node (not (some #{"node_modules"} (str/split prefix #"/")))) :node-modules
                                               (and (= repo "boxp/arch") (= rel studio-dist)) :studio-dist
                                               (and (= repo "boxp/arch") (= rel bff-dist)) :bff-dist)]
                                (when kind
                                  (let [path (fs/path co rel)
                                        display (str (fs/relativize run-path path))
                                        ;; Re-run in full under the ticket lock right before delete so
                                        ;; inputs, tracked files, hardlinks, nested Git and external
                                        ;; symlinks added after the first scan still protect the path.
                                        ;; Studio/BFF watch the whole package dir (HTML entries, src,
                                        ;; scripts, configs); ignored dist/node_modules are not listed.
                                        safety-hold #(or (case kind
                                                           :node-modules (generated-input-hold co (mapv (fn [n] (str prefix n)) ["package.json" "package-lock.json" "npm-shrinkwrap.json" "pnpm-lock.yaml" "yarn.lock"]) true)
                                                           :studio-dist (or (studio-dist-hold co) (generated-input-hold co [studio-web] false))
                                                           :bff-dist (or (bff-dist-hold co) (generated-input-hold co [bff-web] false)))
                                                         (generated-candidate-hold run-real co rel (find-checkouts run-path)))
                                        hold (safety-hold)
                                        bytes (when-not hold (generated-measure path))
                                        hold (or hold (when (nil? bytes) "measurement-failed"))
                                        recheck (when-not hold (with-ticket-lock-guard ticket-id
                                                   #(if-let [reason (or (generated-recheck ticket-id run-id hours path) (safety-hold))] reason
                                                        (when (= mode :on)
                                                          (try (fs/delete-tree path) nil
                                                               (catch Exception e (str "delete-failed " (one-line (.getMessage e)))))))))
                                        result (cond hold :held recheck :skipped-recheck (= mode :on) :reclaimed :else :would-reclaim)
                                        reason (or hold recheck)]
                                    (workspace-metrics-write! (cond-> {:event :generated-reclaim :ticket ticket-id :run run-id :path display :kind kind :result result :reason reason :allocated-bytes bytes}
                                                                 basis (assoc :basis basis)))
                                    (when (and basis (= result :reclaimed))
                                      (swap! stats update :retained-done-latest-allocated-bytes (fnil + 0) bytes))
                                    (if (contains? #{:held :skipped-recheck} result)
                                      (do (swap! stats update :held inc) (swap! stats update-in [:held-by-reason reason] (fnil inc 0))
                                          (log! (str "generated-reclaim: hold " display " reason=" (one-line reason))))
                                      (do (swap! stats update result inc)
                                          (swap! stats update (if (= result :reclaimed) :reclaimed-allocated-bytes :would-reclaim-allocated-bytes) + bytes)
                                          (log! (str "generated-reclaim: reclaim " display (when (= result :would-reclaim) " (dry-run)"))))))))))))))
                  (catch Exception e (log! (str "generated-reclaim: run error " run-path " " (one-line (.getMessage e))))))))
            (catch Exception e (log! (str "generated-reclaim: ticket error " ticket-id " " (one-line (.getMessage e))))))))
      (dehydrate-pass! mode hours cap stop? stats count-done)
      (outside-copy-reclaim-pass! mode stop? stats)
      (workspace-metrics-write! (merge {:event :generated-reclaim-summary :mode mode :fs-free-bytes-before before :fs-free-bytes-after (free)} @stats))
      (log! (str "generated-reclaim: summary " (one-line (pr-str (assoc @stats :mode mode))))))))

(defn capacity-events []
  (let [path (fs/path (root) "metrics" "workspace-capacity.edn")]
    (if (fs/exists? path)
      (with-open [reader (clojure.java.io/reader (str path))]
        (doall (keep (fn [line]
                       (when (str/includes? line ":capacity-attribution")
                         (try (let [e (edn/read-string line)]
                                (when (= :capacity-attribution (:event e))
                                  (assoc e ::instant (java.time.Instant/parse (:at e)))))
                              (catch Throwable _ nil))))
                     (line-seq reader))))
      [])))

(defn capacity-top-fresh [areas]
  (take 5 (sort-by (fn [[name data]] [(- (:fresh-bytes data)) name]) areas)))

(defn workspace-ticket-budget
  "BOXP-638 S3b: summarizes per-ticket workspace bytes for the bytes-budget
  observation. Only the 30 largest tickets are kept by name; the distribution
  covers every ticket. Budgets are decided from a week of these records."
  [tickets]
  (let [rows (map (fn [[t v]] [t {:bytes (:bytes v 0) :fresh-bytes (:fresh-bytes v 0) :runs (count (:runs v))}]) tickets)
        sorted (vec (sort (map (comp :bytes second) rows)))
        n (count sorted)
        pct (fn [q] (when (pos? n) (nth sorted (min (dec n) (long (Math/floor (* q n)))))))]
    {:workspace-tickets (into {} (take 30 (sort-by (fn [[t v]] [(- (:bytes v)) t]) rows)))
     :workspace-ticket-stats {:count n :total-bytes (reduce + 0 sorted)
                              :p50-bytes (pct 0.5) :p90-bytes (pct 0.9) :p99-bytes (pct 0.99) :max-bytes (when (pos? n) (peek sorted))
                              :fresh-total-bytes (reduce + 0 (map (comp :fresh-bytes second) rows))}}))

(def default-ticket-budget-bytes 4294967296)
(def default-workspaces-budget-bytes 60129542144)

(defn workspace-budget-status
  "BOXP-638 S3c: compares per-ticket and total workspace bytes against their
  budgets (warning only; never stops a run). Budgets come from the week of S3b
  records (2026-11-20..27): per-ticket 4GiB sits between the usual p99
  (3.35-3.75GB) and the outliers; total 56GiB was crossed only in the
  2026-11-27 surge (week range 38-69GB). A budget of 0 disables it.
  A partial scan (timeout / non-zero find) gives lower bounds: an over-budget
  finding still holds, but being within budget is unknown, so :complete? false
  is recorded and the caller warns instead of staying silent."
  [tickets total-bytes ticket-budget total-budget complete?]
  {:ticket-budget-bytes ticket-budget :total-budget-bytes total-budget :total-bytes total-bytes
   :complete? (boolean complete?)
   :total-over? (boolean (and (pos? total-budget) (> total-bytes total-budget)))
   :over-tickets (if (pos? ticket-budget)
                   (into {} (keep (fn [[t v]] (let [b (:bytes v 0)] (when (> b ticket-budget) [t b])))) tickets)
                   {})})

;; BOXP-781: a measure-only 24h trial of the BOXP-780 criteria B/D.
;; Spec: Projects/codex-workspace-disk-growth/criteria-trial-spec.md (vault).
;; It rides on the capacity-attribution find (no new scan), never deletes,
;; and never changes a prune, salvage, reclaim or disk-guard decision.

(def criteria-trial-max-hours 25)
(def criteria-trial-classes [:generated :download :git-internal :checkout-other :outside-ghq])
(def criteria-trial-generated-names #{"node_modules" "dist" "target" ".next" "__pycache__" ".venv" "venv" ".gradle" ".cpcache" ".shadow-cljs" ".lake"})
(def criteria-trial-download-names #{".tools" ".cache" "uv-cache" "huggingface" ".npm" "pip-cache"})

(defn criteria-trial-config
  "Parsed {:id :from :until} (instant strings) of a valid config: both times
  parse, from < until and the window is at most criteria-trial-max-hours."
  [config]
  (try
    (when (map? config)
      (let [from (java.time.Instant/parse (str (:from config)))
            until (java.time.Instant/parse (str (:until config)))]
        (when (and (.isBefore from until)
                   (not (.isAfter until (.plus from (java.time.Duration/ofHours criteria-trial-max-hours)))))
          {:id (str (or (:id config) "criteria-trial")) :from (str from) :until (str until)})))
    (catch Exception _ nil)))

(defn criteria-trial-window-of
  "The trial window when config is valid and from <= at < until."
  [config at]
  (when-let [{:keys [from until] :as w} (criteria-trial-config config)]
    (when (and (not (.isBefore at (java.time.Instant/parse from))) (.isBefore at (java.time.Instant/parse until)))
      w)))

(def criteria-trial-warnings (atom #{}))

(defn criteria-trial-window [at]
  (let [path (fs/path (root) "criteria-trial.edn")]
    (when (fs/exists? path {:nofollow-links true})
      (let [config (try (read-edn-file path nil) (catch Exception _ ::invalid))]
        (if (criteria-trial-config config)
          (criteria-trial-window-of config at)
          (do (when-not (contains? @criteria-trial-warnings (pr-str config))
                (swap! criteria-trial-warnings conj (pr-str config))
                (log! "criteria-trial: warning invalid config"))
              nil))))))

(defn criteria-trial-class
  "Class of a file from its path parts below the run directory (names only)."
  [parts]
  (let [dirs (butlast parts)]
    (cond (some #{".git"} parts) :git-internal
          (some criteria-trial-generated-names dirs) :generated
          (some criteria-trial-download-names dirs) :download
          (= "ghq" (first parts)) :checkout-other
          :else :outside-ghq)))

(defn criteria-trial-summary
  "runs: {[ticket run] {class bytes}}; outcomes: {[ticket run] \"held:<reason>\" | \"deleted\"}."
  [runs outcomes]
  (let [zero (zipmap criteria-trial-classes (repeat 0))
        rows (map (fn [[k v]] (let [v (merge zero v)]
                                {:key k :status (get outcomes k "not-judged") :classes v
                                 :bytes (reduce + 0 (vals v))
                                 :candidate-bytes (reduce + 0 (vals (dissoc v :git-internal)))}))
                  runs)
        by-status (reduce (fn [m {:keys [status classes bytes]}]
                            (update m status (fn [s] (merge-with + (or s (assoc zero :runs 0 :bytes 0)) (assoc classes :runs 1 :bytes bytes)))))
                          {} rows)
        held (filter #(str/starts-with? (:status %) "held:") rows)
        sum (fn [k] (reduce + 0 (map #(get-in % [:classes k]) held)))]
    {:by-status by-status
     :candidate {:b-named (sum :generated) :b-download (sum :download) :b-git-check (sum :checkout-other)
                 :d-outside (sum :outside-ghq) :keep (sum :git-internal)}
     :top-held-runs (vec (map (fn [{[t r] :key :keys [status candidate-bytes]}] {:ticket t :run r :status status :candidate-bytes candidate-bytes})
                              (take 20 (sort-by (fn [{[t r] :key c :candidate-bytes}] [(- c) t r]) held))))}))

(defn criteria-trial-alerts [free soft-guard hours-to-soft]
  (cond-> #{}
    (and free (< free (+ soft-guard 4294967296))) (conj :near-guard)
    (and hours-to-soft (< hours-to-soft 24.0)) (conj :fast-drop)))

(defn criteria-trial-drop
  "Free-space drop per hour since the previous trial record (>= 30 minutes apart),
  timed between scan starts (:scan-at; old records only have :at) since free
  space is measured when a scan starts."
  [free soft-guard at previous]
  (let [hours (when (and previous (number? (:fs-free-bytes previous)) free)
                (/ (double (.toMillis (java.time.Duration/between (java.time.Instant/parse (str (or (:scan-at previous) (:at previous)))) at))) 3600000.0))
        rate (when (and hours (>= hours 0.5)) (long (Math/round (/ (- (:fs-free-bytes previous) free) hours))))]
    {:free-drop-bytes-per-hour rate
     :hours-to-soft-guard (when (and rate (pos? rate))
                            (/ (double (Math/round (* 10.0 (max 0.0 (/ (double (- free soft-guard)) rate))))) 10.0))}))

(defn criteria-trial-previous [window]
  (let [path (fs/path (root) "metrics" "workspace-capacity.edn")]
    (when (fs/exists? path)
      (with-open [reader (clojure.java.io/reader (str path))]
        (last (keep (fn [line]
                      (when (str/includes? line ":criteria-trial")
                        (try (let [e (edn/read-string line)]
                               (when (and (= :criteria-trial (:event e)) (= (:id window) (:trial-id e))
                                          (= (:from window) (:from e))) e))
                             (catch Throwable _ nil))))
                    (line-seq reader)))))))

(defn criteria-trial-record! [window at runs outcomes {:keys [free used complete]}]
  (try
    (let [soft (prune-setting "CODEX_TASK_BOARD_SOFT_MIN_FREE_BYTES" #(parse-bounded-long % 17179869184 0))
          hard (prune-setting "CODEX_TASK_BOARD_MIN_FREE_BYTES" #(parse-bounded-long % 8589934592 0))
          drop (criteria-trial-drop free soft at (criteria-trial-previous window))
          alerts (criteria-trial-alerts free soft (:hours-to-soft-guard drop))
          summary (criteria-trial-summary runs outcomes)]
      (workspace-metrics-write! (merge {:event :criteria-trial :trial-id (:id window) :from (:from window) :until (:until window) :scan-at (str at)
                                        :scan-complete (boolean complete) :fs-free-bytes free :fs-used-bytes used
                                        :soft-guard-bytes soft :hard-guard-bytes hard :alert (vec (sort alerts))}
                                       drop summary))
      (log! (str "criteria-trial: record free=" free " candidate=" (pr-str (:candidate summary))
                 " hours-to-soft-guard=" (:hours-to-soft-guard drop) " scan-complete=" (boolean complete)))
      (when (seq alerts)
        (log! (str "criteria-trial: warning alert=" (str/join "," (map name (sort alerts))) " free=" free " soft-guard=" soft
                   " hours-to-soft-guard=" (:hours-to-soft-guard drop)))))
    (catch Throwable e (log! (str "criteria-trial: warning " (one-line (.getMessage e)))))))

(defn criteria-trial-report
  "Read-only aggregate of one trial window from the metrics lines (spec: 集計コマンド)."
  [events {:keys [id from until]}]
  (let [from-i (java.time.Instant/parse from) until-i (java.time.Instant/parse until)
        ;; A trial record belongs to the window by when its scan started (:scan-at; old
        ;; records only have :at): a scan started just before until is written after it.
        t-of (fn [e] (try (java.time.Instant/parse (str (or (:scan-at e) (:at e)))) (catch Exception _ nil)))
        in? (fn [e] (if-let [t (t-of e)] (and (not (.isBefore t from-i)) (.isBefore t until-i)) false))
        window (filter in? events)
        trials (filter #(and (= :criteria-trial (:event %)) (= id (:trial-id %)) (= from (:from %))) window)
        reclaim-bytes (fn [e] (when (or (and (= :prune-run (:event e)) (= :deleted (:result e)))
                                        (and (= :generated-reclaim (:event e)) (= :reclaimed (:result e))))
                                (:allocated-bytes e)))
        run-deleted (reduce + 0 (keep #(when (and (= :prune-run (:event %)) (= :deleted (:result %))) (:allocated-bytes %)) window))
        generated-reclaimed (reduce + 0 (keep #(when (and (= :generated-reclaim (:event %)) (= :reclaimed (:result %))) (:allocated-bytes %)) window))
        reclaimed (+ run-deleted generated-reclaimed)
        frees (keep :fs-free-bytes trials)
        first-t (first trials) last-t (last trials)
        used-delta (when (and first-t last-t (number? (:fs-used-bytes first-t)) (number? (:fs-used-bytes last-t)))
                     (- (:fs-used-bytes last-t) (:fs-used-bytes first-t)))
        ;; Only reclaim in (first scan, last scan] shows up in used-delta.
        between (when used-delta
                  (let [a (t-of first-t) b (t-of last-t)]
                    (reduce + 0 (keep (fn [e] (when-let [t (try (java.time.Instant/parse (str (:at e))) (catch Exception _ nil))]
                                                (when (and (.isAfter t a) (not (.isAfter t b))) (reclaim-bytes e))))
                                      events))))]
    {:trial-id id :from from :until until :records (count trials)
     :incomplete-scans (count (remove :scan-complete trials))
     :free {:first (first frees) :last (last frees) :min (when (seq frees) (apply min frees))
            :series (mapv (fn [e] [(or (:scan-at e) (:at e)) (:fs-free-bytes e)]) trials)}
     :existing-reclaim {:run-deleted-bytes run-deleted :generated-reclaimed-bytes generated-reclaimed :total-bytes reclaimed
                        :deleted-unmeasured (count (filter #(and (= :prune-run (:event %)) (= :deleted (:result %)) (not (:measured? %))) window))}
     :used-delta-bytes used-delta
     :reclaimed-between-records-bytes between
     :generated-bytes-est (when used-delta (+ used-delta between))
     :alerts (frequencies (mapcat :alert trials))
     :last (select-keys last-t [:at :candidate :by-status :top-held-runs :hours-to-soft-guard :free-drop-bytes-per-hour])}))

(defn print-criteria-trial-report! []
  (let [window (criteria-trial-config (try (read-edn-file (fs/path (root) "criteria-trial.edn") nil) (catch Exception _ nil)))
        path (fs/path (root) "metrics" "workspace-capacity.edn")]
    (when-not window (fail "criteria-trial.edn is missing or invalid"))
    (let [events (if (fs/exists? path)
                   (with-open [reader (clojure.java.io/reader (str path))]
                     (doall (keep (fn [line]
                                    (when (some #(str/includes? line %) [":criteria-trial" ":prune-run" ":generated-reclaim"])
                                      (try (let [e (edn/read-string line)] (when (map? e) e)) (catch Throwable _ nil))))
                                  (line-seq reader))))
                   [])]
      (prn (criteria-trial-report events window)))))

(defn capacity-headroom [free hard soft budget]
  ;; Advisory only. Two simultaneous ticket budgets can exhaust this margin.
  (let [reserve (max hard soft)
        remaining (when (some? free) (- free reserve))]
    {:reserve reserve :remaining remaining
     :level (cond (nil? remaining) :unknown
                  (<= remaining (*' 2 budget)) :warning
                  :else :normal)}))

(defn storage-headroom []
  (let [store (java.io.File. (str (root)))
        free (try (when (pos? (.getTotalSpace store)) (.getUsableSpace store))
                  (catch Exception _ nil))]
    (capacity-headroom free
                       (prune-setting "CODEX_TASK_BOARD_MIN_FREE_BYTES" #(parse-bounded-long % 8589934592 0))
                       (prune-setting "CODEX_TASK_BOARD_SOFT_MIN_FREE_BYTES" #(parse-bounded-long % 17179869184 0))
                       (prune-setting "CODEX_TASK_BOARD_TICKET_BUDGET_BYTES" #(parse-bounded-long % default-ticket-budget-bytes 0)))))

(defn capacity-attribution!
  ([] (capacity-attribution! {}))
  ([outcomes]
  (try
    (when (prune-setting "CODEX_TASK_BOARD_CAPACITY_ATTRIBUTION" parse-prune-enabled)
      (let [instant (now)
            events (capacity-events)
            latest (last (sort-by ::instant events))
            interval (prune-setting "CODEX_TASK_BOARD_CAPACITY_ATTRIBUTION_MIN_INTERVAL_MINUTES" #(parse-bounded-long % 50 0))]
        (when (or (nil? latest) (not (.isAfter (::instant latest) (.minus instant (java.time.Duration/ofMinutes interval)))))
          (let [root-path (or (not-empty (System/getenv "CODEX_TASK_BOARD_CAPACITY_ROOT")) "/home/boxp")
                trial (criteria-trial-window instant)
                guard (prune-setting "CODEX_TASK_BOARD_CAPACITY_GUARD_BYTES" #(parse-bounded-long % 8589934592 0))
                store (java.io.File. root-path)
                total (.getTotalSpace store) free (.getUsableSpace store) used (- total free)
                baseline (last (sort-by ::instant (filter #(and (not (.isAfter (::instant %) (.minus instant (java.time.Duration/ofHours 20))))
                                                                  (not (.isBefore (::instant %) (.minus instant (java.time.Duration/ofDays 8))))
                                                                  (number? (:fs-used-bytes %))
                                                                  ;; Another root is another filesystem, and a scan that timed out or
                                                                  ;; exited non-zero has partial per-area sums: neither is a valid
                                                                  ;; baseline. Records written before :scan-complete existed are
                                                                  ;; judged by their exit status (-1 = timed out).
                                                                  (= root-path (:root %))
                                                                  (if (contains? % :scan-complete) (true? (:scan-complete %)) (= 0 (:scan-exit %)))) events)))
                hours (when baseline (/ (double (.toMillis (java.time.Duration/between (::instant baseline) instant))) 3600000.0))
                delta (when baseline (- used (:fs-used-bytes baseline)))
                rate (when baseline (long (Math/round (/ (* delta 24.0) hours))))
                days (when (and rate (pos? rate)) (/ (double (Math/round (* 10.0 (max 0.0 (/ (double (- free guard)) rate))))) 10.0))
                prefix (if (zero? (:exit (command-result ["sh" "-c" "command -v nice >/dev/null && command -v ionice >/dev/null"]))) ["nice" "-n" "19" "ionice" "-c2" "-n7"] [])
                ;; Lowest best-effort priority, not the idle class: an idle-class scan gets no
                ;; I/O while runs are busy, times out, and leaves no usable record.
                scan-timeout (prune-setting "CODEX_TASK_BOARD_CAPACITY_ATTRIBUTION_TIMEOUT_SECONDS" #(parse-bounded-long % 900 1))
                args (into prefix ["find" "-P" root-path "-xdev" "-ignore_readdir_race" "-type" "f" "-printf" "%b\t%T@\t%n\t%i\t%P\\0"])
                started (System/nanoTime)
                builder (java.lang.ProcessBuilder. ^java.util.List args)
                _ (.redirectError builder java.lang.ProcessBuilder$Redirect/DISCARD)
                proc (.start builder)
                result (atom {:areas {} :subareas {} :workspaces {:bytes 0 :fresh-bytes 0 :by-kind {"node_modules" 0 "dist" 0 "git" 0 "other" 0}} :outside-workspaces {:bytes 0 :fresh-bytes 0} :scanned-bytes 0 :scanned-files 0})
                seen (java.util.HashSet.)
                ;; BOXP-781: the trial counts each inode once per run, independent of the
                ;; overall dedup above (its per-run sizes are upper bounds; spec: hardlink).
                trial-seen (java.util.HashSet.)
                fresh-cutoff (- (/ (.toEpochMilli instant) 1000.0) 86400.0)
                scan (future
                      ;; Killing a timed-out find closes this stream under the reader; the
                      ;; partial sums are still recorded, marked incomplete below.
                      (try
                       (with-open [in (java.io.BufferedInputStream. (.getInputStream proc))]
                         (let [record (java.io.ByteArrayOutputStream.)]
                           (loop []
                             (let [b (.read in)]
                               (when (not= -1 b)
                                 (if (zero? b)
                                   (let [line (.toString record "UTF-8")
                                         [blocks mtime links inode path] (str/split line #"\t" 5)
                                         bytes (* 512 (Long/parseLong blocks))
                                         fresh? (>= (Double/parseDouble mtime) fresh-cutoff)
                                         parts (str/split path #"/")
                                         area (if (> (count parts) 1) (first parts) "(root files)")
                                         subarea (when (> (count parts) 1) (str (first parts) "/" (second parts)))
                                         workspace? (str/starts-with? path ".codex-task-board/workspaces/")
                                         kind (cond (some #{"node_modules"} (butlast parts)) "node_modules"
                                                    (some #{"dist"} (butlast parts)) "dist"
                                                    (some #{".git"} (butlast parts)) "git" :else "other")
                                         fresh (if fresh? bytes 0)
                                         ticket (when (and workspace? (> (count parts) 3)) (nth parts 2))
                                         run-id (when (and ticket (> (count parts) 4)) (nth parts 3))]
                                     (.reset record)
                                     (when (and trial run-id (> (count parts) 4) (or (= "1" links) (.add trial-seen [ticket run-id inode])))
                                       (swap! result update-in [:trial-runs [ticket run-id] (criteria-trial-class (drop 4 parts))] (fnil + 0) bytes))
                                     (when (or (= "1" links) (.add seen inode))
                                       (swap! result (fn [r]
                                                       (cond-> (-> r (update :scanned-bytes + bytes) (update :scanned-files inc)
                                                                   (update-in [:areas area :bytes] (fnil + 0) bytes)
                                                                   (update-in [:areas area :fresh-bytes] (fnil + 0) fresh)
                                                                   (update-in [(if workspace? :workspaces :outside-workspaces) :bytes] + bytes)
                                                                   (update-in [(if workspace? :workspaces :outside-workspaces) :fresh-bytes] + fresh))
                                                         subarea (update-in [:subareas subarea :bytes] (fnil + 0) bytes)
                                                         subarea (update-in [:subareas subarea :fresh-bytes] (fnil + 0) fresh)
                                                         workspace? (update-in [:workspaces :by-kind kind] + bytes)
                                                         ;; BOXP-638 S3b: per-ticket workspace bytes (observation only).
                                                         ticket (update-in [:tickets ticket :bytes] (fnil + 0) bytes)
                                                         ticket (update-in [:tickets ticket :fresh-bytes] (fnil + 0) fresh)
                                                         run-id (update-in [:tickets ticket :runs] (fnil conj #{}) run-id))))))
                                   (.write record b))
                                 (recur))))))
                       (catch java.io.IOException _ nil)))
                completed (.waitFor proc scan-timeout java.util.concurrent.TimeUnit/SECONDS)
                _ (when-not completed (.destroyForcibly proc))
                _ @scan
                exit (if completed (.exitValue proc) -1)
                ;; A find that ends in time but non-zero (unreadable directory, I/O error) has
                ;; skipped files, so its per-area sums are as partial as a timed-out scan.
                complete (boolean (and completed (zero? exit)))
                r @result
                subareas (into (sorted-map-by (fn [a b] (let [c (compare (get-in r [:subareas b :bytes]) (get-in r [:subareas a :bytes]))] (if (zero? c) (compare a b) c))))
                               (take 40 (sort-by (comp - :bytes val) (filter #(>= (:bytes (val %)) 536870912) (:subareas r)))))
                area-deltas (if (and baseline complete) (into {} (keep (fn [area] (let [d (- (get-in r [:areas area :bytes] 0) (get-in baseline [:areas area :bytes] 0))] (when (>= (abs d) 268435456) [area d]))) (into (set (keys (:areas r))) (keys (:areas baseline))))) {})
                ticket-budget (workspace-ticket-budget (:tickets r))
                budget (workspace-budget-status (:tickets r) (get-in r [:workspaces :bytes] 0)
                                                (prune-setting "CODEX_TASK_BOARD_TICKET_BUDGET_BYTES" #(parse-bounded-long % default-ticket-budget-bytes 0))
                                                (prune-setting "CODEX_TASK_BOARD_WORKSPACES_BUDGET_BYTES" #(parse-bounded-long % default-workspaces-budget-bytes 0))
                                                complete)
                headroom (storage-headroom)
                event (merge {:start-headroom headroom} (dissoc r :tickets :trial-runs) ticket-budget {:workspace-budget budget} {:event :capacity-attribution :root root-path :fs-total-bytes total :fs-free-bytes free :fs-used-bytes used
                                :scan-ms (quot (- (System/nanoTime) started) 1000000) :scan-exit exit :scan-complete complete :fresh-window-hours 24 :subareas subareas
                                :baseline-at (:at baseline) :baseline-hours hours :used-delta-bytes delta :used-bytes-per-day rate :area-delta-bytes area-deltas :days-to-guard days})]
            (workspace-metrics-write! event)
            (when (not= :normal (:level headroom))
              (log! (str "capacity-headroom: " (name (:level headroom))
                         " reserve-bytes=" (:reserve headroom) " remaining-bytes=" (or (:remaining headroom) "unknown")
                         " check workspace-budget and area-delta-bytes before large writes")))
            (when (or (:total-over? budget) (seq (:over-tickets budget)))
              (log! (str "capacity-budget: warning over-tickets="
                         (str/join "," (map (fn [[t v]] (str t ":" v)) (sort-by (fn [[t v]] [(- v) t]) (:over-tickets budget))))
                         " ticket-budget=" (:ticket-budget-bytes budget)
                         " workspaces=" (:total-bytes budget) " workspaces-budget=" (:total-budget-bytes budget)
                         " total-over=" (:total-over? budget))))
            (when-not complete
              (log! (str "capacity-budget: unknown scan-incomplete scan-exit=" exit " workspaces>=" (:total-bytes budget)
                         " (sums are lower bounds; within-budget cannot be confirmed)")))
            (when trial (criteria-trial-record! trial instant (:trial-runs r) outcomes {:free free :used used :complete complete}))
            (log! (str "capacity-attribution: used=" used " free=" free " outside-workspaces=" (get-in r [:outside-workspaces :bytes])
                       " fresh24h=" (reduce + 0 (map :fresh-bytes (vals (:areas r)))) " days-to-guard=" days
                       " top-fresh=" (str/join "," (map (fn [[a v]] (str (one-line a) ":" (:fresh-bytes v))) (capacity-top-fresh (:areas r))))))))))
    (catch Throwable e (log! (str "capacity-attribution: warning " (one-line (.getMessage e))))))))

(declare reclaim-scratch!)

(defn prune-workspaces!
  ([] (prune-workspaces! {}))
  ([{:keys [dry-run? stop?] :or {dry-run? false stop? (constantly false)}}]
   (let [started-nanos (System/nanoTime)
         retention-days (workspace-retention-days)
         ctx {:dry-run? dry-run?
              :stop? stop?
              :retention-days retention-days
              :today-date (java.time.LocalDate/now java.time.ZoneOffset/UTC)
              :now-instant (now)
              :gh-cache (atom {})
              :class-budget (atom (hold-class-max-lookups))
              :affected-repos (atom #{})
              :planned (atom #{})
              :measure-count (atom 0)
              :salvage-count (atom 0)
              :measure-limit (if (workspace-metrics-enabled?) (prune-setting "CODEX_TASK_BOARD_WORKSPACE_METRICS_MAX_MEASURE" #(parse-bounded-long % 20 0)) 0)
              :run-outcomes (atom {})
              :capacity (atom {:reclaimed-allocated-bytes-est 0 :deleted-unmeasured 0 :held-bytes-by-reason {} :held-unmeasured 0})
              :stats (atom {:stale-deleted 0 :deleted 0 :held 0 :recent 0 :branches 0 :empty-dirs 0 :skipped {}})}
         guarded (fn [label path f]
                   (try
                     (f)
                     (catch Exception e
                       (log! (str "prune: error " label " " path " " (one-line (.getMessage e)))))))]
     (log! (str "prune: start retention-days=" retention-days " dry-run=" dry-run?))
     (doseq [ticket-dir (child-directories (workspaces-dir))
             :when (not (stop?))]
       (guarded "ticket" ticket-dir
                #(prune-ticket-workspaces! ctx (fs/file-name ticket-dir))))
     (doseq [ticket-dir (child-directories (workspaces-dir))
             :when (not (stop?))]
       (guarded "empty-dir" ticket-dir
                #(prune-empty-ticket-dir! ctx ticket-dir)))
     (when-not (stop?)
       (guarded "ghq-worktrees" (root) #(prune-ghq-worktrees! ctx)))
     (when-not (stop?)
       (guarded "scratch" (root) #(reclaim-scratch! ctx)))
     (doseq [common-dir (sort @(:affected-repos ctx))]
       (let [pruned (command-result ["git" "--git-dir" common-dir "worktree" "prune"])]
         (when-not (zero? (:exit pruned))
           (log! (str "prune: error worktree-prune " common-dir " " (one-line (:err pruned)))))))
     (when-not (stop?)
       (try (reclaim-generated-outputs! ctx)
            (catch Exception e (log! (str "generated-reclaim: error " (one-line (.getMessage e)))))))
     (when (stop?)
       (log! "prune: stopped early because the runner is draining"))
     (let [{:keys [deleted stale-deleted held recent branches empty-dirs skipped]} @(:stats ctx)]
       (when (workspace-metrics-enabled?)
         (try
           (let [store (let [dir (java.io.File. (str (workspaces-dir)))] (when (.isDirectory dir) dir))
                 capacity (assoc @(:capacity ctx) :fs-free-bytes (when store (.getUsableSpace store)) :fs-total-bytes (when store (.getTotalSpace store))
                                 :duration-ms (quot (- (System/nanoTime) started-nanos) 1000000))]
             (workspace-metrics-write! (merge {:event :prune-summary} @(:stats ctx) capacity))
             (when (and (not dry-run?) (not (stop?))) (capacity-attribution! @(:run-outcomes ctx))))
           (catch Exception e (log! (str "workspace-metrics: warning " (.getMessage e))))))
       (log! (str "prune: summary deleted=" deleted
                  " stale-deleted=" stale-deleted
                  " held=" held
                  " skipped=" (reduce + 0 (vals skipped))
                  " recent-runs=" recent
                  " branches=" branches
                  " empty-dirs=" empty-dirs
                  " dry-run=" dry-run?
                  (when (seq skipped)
                    (str " skipped-detail="
                         (str/join "," (map (fn [[reason n]] (str reason ":" n))
                                            (sort-by key skipped)))))
                  (when (workspace-metrics-enabled?)
                    (str " reclaimed-est-bytes=" (:reclaimed-allocated-bytes-est @(:capacity ctx))
                         " held-bytes=" (reduce + 0 (vals (:held-bytes-by-reason @(:capacity ctx))))))))
       (when-let [salvage (:salvage @(:capacity ctx))]
         (log! (str "salvage: summary mode=" (name (salvage-mode)) " " (str/join " " (map (fn [[k v]] (str (name k) "=" v)) (sort-by key salvage))))))
       @(:stats ctx)))))

(defn print-workspace-metrics! [hours]
  (let [path (fs/path (root) "metrics" "workspace-capacity.edn")
        cutoff (.minus (now) (java.time.Duration/ofHours hours))
        events (if (fs/exists? path)
                 (keep (fn [line] (try (let [event (edn/read-string line)]
                                          (when (and (map? event) (not (.isBefore (java.time.Instant/parse (:at event)) cutoff))) event))
                                       (catch Exception _ nil))) (str/split-lines (slurp (str path)))) [])
        prepares (filter #(= :workspace-prepare (:event %)) events)
        runs (filter #(= :prune-run (:event %)) events)
        latest (last (filter #(= :prune-summary (:event %)) events))
        attribution (last (sort-by ::instant (capacity-events)))
        generated (reduce + 0 (keep #(when (= :new-checkout (:mode %)) (:new-bytes-est %)) prepares))
        reclaimed (reduce + 0 (keep #(when (= :deleted (:result %)) (:allocated-bytes %)) runs))]
    (when attribution
      (println "capacity-used-bytes=" (:fs-used-bytes attribution) "free-bytes=" (:fs-free-bytes attribution))
      (println "capacity-days-to-guard=" (:days-to-guard attribution) "used-bytes-per-day=" (:used-bytes-per-day attribution))
      (println "capacity-top-fresh=" (pr-str (capacity-top-fresh (:areas attribution))))
      (when-let [stats (:workspace-ticket-stats attribution)]
        (println "workspace-ticket-stats=" (pr-str stats))
        (when-let [budget (:workspace-budget attribution)]
          (println "workspace-budget=" (pr-str budget)))
        (println "workspace-top-tickets=" (pr-str (take 5 (sort-by (fn [[t v]] [(- (:bytes v)) t]) (:workspace-tickets attribution)))))))
    (println "prepare-by-mode=" (pr-str (frequencies (map :mode prepares))))
    (println "fallback-by-reason=" (pr-str (frequencies (keep :reason prepares))))
    (println "generated-bytes-est=" generated)
    (println "moved-count=" (count (filter :moved prepares)))
    (println "reclaimed-allocated-bytes-est=" reclaimed)
    (println "net-bytes-est=" (- generated reclaimed))
    (println "held-bytes-by-reason=" (pr-str (or (:held-bytes-by-reason latest) {})))
    (println "held-bytes-by-class=" (pr-str (or (:held-bytes-by-class latest) {})))
    (println "fs-free-bytes=" (pr-str (:fs-free-bytes latest)))
    (println "deleted-unmeasured=" (count (filter #(and (= :deleted (:result %)) (not (:measured? %))) runs)))
    (println "held-unmeasured=" (count (filter #(and (= :held (:result %)) (not (:measured? %))) runs)))))

(defn workspace-reuse-enabled? []
  (prune-setting "CODEX_TASK_BOARD_WORKSPACE_REUSE" parse-prune-enabled))

(def warned-carryover-config (atom #{}))

(defn workspace-carryover-mode [ticket-id]
  (let [path (fs/path (root) "workspace-carryover.edn")
        file? (fs/exists? path)
        raw (if file? (str path) (System/getenv "CODEX_TASK_BOARD_WORKSPACE_CARRYOVER"))]
    (try
      (let [config (if file?
                     (edn/read-string (slurp (str path)))
                     {:mode (keyword (str/lower-case (or raw "off")))
                      :tickets (remove str/blank? (map str/trim (str/split (or (System/getenv "CODEX_TASK_BOARD_WORKSPACE_CARRYOVER_TICKETS") "") #",")))})
            mode (:mode config) tickets (:tickets config)]
        (when-not (and (map? config) (contains? #{:off :on :canary} mode)
                       (or (nil? tickets) (and (sequential? tickets) (every? string? tickets))))
          (throw (ex-info "invalid config" {})))
        (if (or (= mode :on) (and (= mode :canary) (some #{ticket-id} tickets))) :on :off))
      (catch Exception _
        (when-not (contains? @warned-carryover-config raw)
          (swap! warned-carryover-config conj raw)
          (log! (str "workspace-carryover: warning invalid config " (pr-str raw))))
        :off))))

(defn carryover-worktree! [source target ticket-id run-id repo previous old-run old reject failed moved?]
  (let [git (fn [& args] (command-result (into ["git" "-C" (str old)] args)))
        top (git "rev-parse" "--show-toplevel")
        head (git "rev-parse" "HEAD")
        status (git "status" "--porcelain=v1" "-z" "--untracked-files=all")
        ignored (git "ls-files" "--others" "--ignored" "--exclude-standard" "-z")
        remote (git "remote" "get-url" "origin")
        branch-result (git "symbolic-ref" "--short" "-q" "HEAD")
        common-path (git-path old "--git-common-dir")
        git-dir (git-path old "--git-dir")
        source-common (git-path source "--git-common-dir")
        hold (stale-process-hold (fs/real-path old-run))
        entries (loop [[entry & more] (str/split (:out status) #"\u0000") acc []]
                  (if (str/blank? entry) acc
                    (recur (if (and (>= (count entry) 2) (some #{\R \C} (take 2 entry))) (rest more) more) (conj acc entry))))
        ignored-entries (str/split (:out ignored) #"\u0000")
        venv? (some #(some #{".venv"} (str/split % #"/")) ignored-entries)
        common (when (and common-path (fs/exists? common-path)) (str (fs/real-path common-path)))
        source-real (when (and source-common (fs/exists? source-common)) (str (fs/real-path source-common)))
        remote-repo (github-repo-from-remote-url (:out remote))]
    (cond
      (or (some #(not (zero? (:exit %))) [top head status ignored remote])
          (not (contains? #{0 1} (:exit branch-result)))) (reject "git-error")
      venv? (reject "path-bound-ignored")
      hold (reject hold)
      (or (nil? git-dir) (nil? common) (nil? source-real)
          (not (fs/regular-file? (fs/path old ".git")))
          (not= (str (fs/real-path old)) (str/trim (:out top)))
          (not= common source-real)) (reject "common-dir-mismatch")
      (nil? remote-repo) (reject "origin-not-github")
      (not= repo remote-repo) (reject "repo-mismatch")
      (some #(fs/exists? (fs/path git-dir %) {:nofollow-links true}) ["MERGE_HEAD" "rebase-merge" "rebase-apply" "CHERRY_PICK_HEAD" "REVERT_HEAD" "BISECT_LOG" "index.lock"]) (reject "git-operation-in-progress")
      :else
      (let [sha (str/trim (:out head))
            branch (when (zero? (:exit branch-result)) (str/trim (:out branch-result)))
            unpushed (git "rev-list" "--count" "HEAD" "--not" "--remotes")
            dirty {:modified (count (filter #(and (>= (count %) 3) (not (str/starts-with? % "?? "))) entries))
                   :untracked (count (filter #(str/starts-with? % "?? ") entries))
                   :ignored-present (boolean (some (complement str/blank?) ignored-entries))
                   :unpushed (if (zero? (:exit unpushed)) (try (Long/parseLong (str/trim (:out unpushed))) (catch Exception _ :unknown)) :unknown)}]
        (fs/create-dirs (fs/parent target))
        (let [move (with-ticket-lock-guard ticket-id
                     #(cond
                        (not= run-id (:run-id (try (read-edn-file (lock-path ticket-id) nil) (catch Exception _ nil)))) {:reason "lock-not-owned"}
                        (fs/exists? target {:nofollow-links true}) {:reason "target-exists"}
                        :else (let [r (command-result ["git" "--git-dir" common "worktree" "move" (str old) (str target)] {:timeout-seconds 30})]
                                (if (zero? (:exit r)) {:moved true} {:reason "move-failed"}))))]
          (if-not (:moved move) (reject (:reason move))
            (do (reset! moved? true)
                (let [new-head (command-result ["git" "-C" (str target) "rev-parse" "HEAD"])
                      new-status (command-result ["git" "-C" (str target) "status" "--porcelain=v1" "-z" "--untracked-files=all"])]
                  (if-not (and (zero? (:exit new-head)) (= sha (str/trim (:out new-head)))
                               (zero? (:exit new-status)) (= (:out status) (:out new-status)))
                    (let [back (with-ticket-lock-guard ticket-id #(command-result ["git" "--git-dir" common "worktree" "move" (str target) (str old)] {:timeout-seconds 30}))]
                      (if (zero? (:exit back)) (do (reset! moved? false) (reject "verification-failed"))
                        (failed "Could not roll back carryover worktree move")))
                    (do (log! (str "workspace-reuse: carryover ticket=" ticket-id " repo=" repo " from=" previous " to=" run-id " head=" sha " modified=" (:modified dirty) " untracked=" (:untracked dirty) " unpushed=" (:unpushed dirty)))
                        {:repo repo :path (str target) :branch branch :detached? (nil? branch) :reused-from previous :carryover true :carryover-head sha :carryover-dirty dirty
                         :git-dirs (vec (distinct (remove str/blank? [(git-path target "--git-dir") (git-path target "--git-common-dir")]))) }))))))))))

;; The shared source checkout can sit far behind the default branch. Switching a
;; reused worktree back to it deletes tracked files that the run re-expands when
;; it follows the default branch, so a base the previous run already had on that
;; branch wins when it is newer than source HEAD.
(defn reuse-switch-base [old source-head]
  (let [git (fn [& args] (command-result (into ["git" "-C" (str old)] args)))
        default-ref (some #(when (zero? (:exit (git "rev-parse" "--verify" "-q" (str % "^{commit}")))) %)
                          ["refs/remotes/origin/HEAD" "refs/remotes/origin/main" "refs/remotes/origin/master"])
        merge-base (when default-ref (git "merge-base" "HEAD" default-ref))
        run-base (when (and merge-base (zero? (:exit merge-base))) (str/trim (:out merge-base)))]
    (if (and (not (str/blank? run-base))
             (not= run-base source-head)
             (zero? (:exit (git "merge-base" "--is-ancestor" source-head run-base))))
      run-base
      source-head)))

(defn try-reuse-repo-worktree! [source target ticket-id run-id repo branch fallback]
  (let [moved? (atom false)
        reject (fn [reason]
                 (reset! fallback (one-line reason))
                 (log! (str "workspace-reuse: fallback ticket=" ticket-id " repo=" repo " reason=" @fallback))
                 nil)
        failed (fn [message]
                 (log! (str "workspace-reuse: fallback ticket=" ticket-id " repo=" repo " reason=" (one-line message)))
                 {:repo repo :worktree-failed true :message message})]
    (try
      (let [current (run-id-instant run-id)
            previous (when current
                       (first (sort-by (juxt run-id-instant str) #(compare %2 %1)
                                       (filter #(and (not= run-id %) (run-id-instant %)
                                                     (.isBefore (run-id-instant %) current))
                                               (map fs/file-name (child-directories (fs/path (workspaces-dir) ticket-id)))))))
            old-run (when previous (run-workspace-dir ticket-id previous))
            old (when old-run (fs/path old-run "ghq/github.com" repo))]
        (cond
          (protected-workspaces ticket-id) (reject "workspace-protected")
          (not (workspace-reuse-enabled?)) (reject "disabled")
          (< (keep-latest-runs) 2) (reject "keep-latest-too-low")
          (nil? previous) (reject "no-previous-run")
          (not (and (fs/directory? old) (fs/exists? (fs/path old ".git")))) (reject "no-previous-checkout")
          (not (safe-run-workspace-path? ticket-id previous old-run)) (reject "unsafe-path")
          (not (and (fs/directory? old {:nofollow-links true})
                    (= (fs/real-path old) (fs/path (fs/real-path old-run) "ghq/github.com" repo)))) (reject "unsafe-path")
          (fs/exists? target {:nofollow-links true}) (reject "target-exists")
          ;; Before rehydrate runs git there (spec 閉じ込め 7).
          (some? (reset! fallback (try (find-checkouts old) nil (catch Exception e (one-line (.getMessage e)))))) (reject @fallback)
          (some? (reset! fallback (rehydrate-checkout! old))) (reject @fallback)
          (not= [(str old)] (mapv str (find-checkouts old))) (reject "nested-checkout")
          (and *workspace-carryover-allowed?* (= :on (workspace-carryover-mode ticket-id))) (carryover-worktree! source target ticket-id run-id repo previous old-run old reject failed moved?)
          :else
          (let [real-run (fs/real-path old-run)
                ignored (inspect-ignored old repo)
                ignored-status (command-result ["git" "-C" (str old) "status" "--porcelain" "-z" "--ignored=matching"])
                ignored-files (command-result ["git" "-C" (str old) "ls-files" "--others" "--ignored" "--exclude-standard" "-z"])
                venv? (some #(some #{".venv"} (str/split % #"/"))
                            (concat (map #(subs % 3) (filter #(str/starts-with? % "!! ") (str/split (:out ignored-status) #"\u0000")))
                                    (str/split (:out ignored-files) #"\u0000")))
                hold (when (and (nil? ignored) (not venv?)) (stale-process-hold real-run))
                cache (atom {})]
            (cond
              ignored (reject ignored)
              (or (not (zero? (:exit ignored-status))) (not (zero? (:exit ignored-files)))) (reject "git-error")
              venv? (reject "path-bound-ignored")
              hold (reject hold)
              :else
              (let [inspection (inspect-checkout real-run old cache)
                    common (some-> (git-path source "--git-common-dir") fs/real-path str)
                    base-result (command-result ["git" "-C" (str source) "rev-parse" "HEAD"])
                    source-head (str/trim (:out base-result))
                    base (if (or (not (zero? (:exit base-result))) (str/blank? source-head))
                           source-head
                           (reuse-switch-base old source-head))
                    public-diff? (and (not (str/blank? base))
                                      (fs/exists? (fs/path old studio-dist) {:nofollow-links true})
                                      (not (zero? (:exit (command-result ["git" "-C" (str old) "diff" "--quiet" "HEAD" base "--" studio-public])))))
                    ;; Edited sources only leave a stale but still regenerable
                    ;; output; a tsconfig change or a source missing at the base
                    ;; would turn the existing dist into unknown files.
                    bff-diff? (and (not (str/blank? base))
                                   (fs/exists? (fs/path old bff-dist) {:nofollow-links true})
                                   (or (not (zero? (:exit (command-result ["git" "-C" (str old) "diff" "--quiet" "HEAD" base "--" (last bff-inputs)]))))
                                       (bff-dist-orphan-at? old base)))
                    keep-head? (and (or public-diff? bff-diff?) (zero? (:exit (command-result ["git" "-C" (str old) "merge-base" "--is-ancestor" base "HEAD"]))))
                    old-head-result (when keep-head? (command-result ["git" "-C" (str old) "rev-parse" "HEAD"]))
                    old-head (some-> old-head-result :out str/trim)
                    base (if keep-head? old-head base)
                    drop-studio? (and public-diff? (not keep-head?))
                    drop-bff? (and bff-diff? (not keep-head?))
                    reuse-base-reason (cond keep-head? (if public-diff? "studio-dist-keep-head" "bff-dist-keep-head")
                                            drop-studio? "studio-dist-dropped"
                                            drop-bff? "bff-dist-dropped")]
                (cond
                  (:hold inspection) (reject (:hold inspection))
                  (not= repo (:repo inspection)) (reject "repo-mismatch")
                  (or (nil? common) (not= common (:external-common-dir inspection))) (reject "common-dir-mismatch")
                  (or (not (zero? (:exit base-result))) (str/blank? base)) (reject "git-error")
                  (and keep-head? (or (not (zero? (:exit old-head-result))) (str/blank? old-head))) (reject "git-error")
                  ;; Keep the run's HEAD when its own commits account for the
                  ;; difference; otherwise switching would make the verified dist stale.
                  (and drop-studio? (not (reuse-drop-dist-enabled?))) (reject "studio-dist-public-diff")
                  (and drop-bff? (not (reuse-drop-dist-enabled?))) (reject "bff-dist-src-diff")
                  :else
                  (do
                    (fs/create-dirs (fs/parent target))
                    (let [move (with-ticket-lock-guard ticket-id
                                 #(cond
                                    (not= run-id (:run-id (try (read-edn-file (lock-path ticket-id) nil) (catch Exception _ nil)))) {:reason "lock-not-owned"}
                                    (fs/exists? target {:nofollow-links true}) {:reason "target-exists"}
                                    :else (if-let [reason (or (when drop-studio? (reuse-drop-dist! old repo studio-dist studio-dist-hold "studio-dist-public-diff" ticket-id))
                                                             (when drop-bff? (reuse-drop-dist! old repo bff-dist bff-dist-hold "bff-dist-src-diff" ticket-id)))]
                                            {:reason reason}
                                            (let [r (command-result ["git" "--git-dir" common "worktree" "move" (str old) (str target)] {:timeout-seconds 30})]
                                              (if (zero? (:exit r)) {:moved true} {:reason (str "move-failed " (:err r))})))))]
                      (if-not (:moved move)
                        (reject (:reason move))
                        (do
                          (reset! moved? true)
                          (let [old-branch (str/trim (:out (command-result ["git" "-C" (str target) "symbolic-ref" "--short" "-q" "HEAD"])))
                                switch (command-result ["git" "-C" (str target) "switch" "-c" branch base] {:timeout-seconds 300})]
                            (if-not (zero? (:exit switch))
                              (let [back (with-ticket-lock-guard ticket-id #(command-result ["git" "--git-dir" common "worktree" "move" (str target) (str old)] {:timeout-seconds 30}))]
                                (if (zero? (:exit back))
                                  (do (reset! moved? false) (reject (str "switch-failed " (:err switch))))
                                  (failed (str "Could not roll back worktree move: " (:err back)))))
                              (let [head (command-result ["git" "-C" (str target) "rev-parse" "HEAD"])
                                    status (command-result ["git" "-C" (str target) "status" "--porcelain"])]
                                (if-not (and (zero? (:exit head)) (= base (str/trim (:out head)))
                                             (zero? (:exit status)) (str/blank? (:out status)))
                                  (failed "Reused worktree verification failed")
                                  (do
                                    (let [expire (command-result ["git" "-C" (str target) "reflog" "expire" "--expire=all" "HEAD"])]
                                      (when-not (zero? (:exit expire)) (log! (str "workspace-reuse: reflog-expire-failed " (one-line (:err expire))))))
                                    (let [prefix (str "codex-task-board/" ticket-id "-")]
                                      (when (and (str/starts-with? old-branch prefix) (not= branch old-branch)
                                                 (run-id-instant (subs old-branch (count prefix))))
                                        (prune-run-branch! {:dry-run? false :gh-cache cache :stats (atom {:branches 0})} common repo old-branch)))
                                    (log! (str "workspace-reuse: reuse ticket=" ticket-id " repo=" repo " from=" previous " to=" run-id (when reuse-base-reason (str " reuse-base-reason=" reuse-base-reason))))
                                    (cond-> {:repo repo :path (str target) :branch branch :reused-from previous :reuse-base base
                                             :git-dirs (vec (distinct (remove str/blank? [(git-path target "--git-dir") (git-path target "--git-common-dir")]))) }
                                      reuse-base-reason (assoc :reuse-base-reason reuse-base-reason)))))))))))))))))
      (catch Exception e
        (if @moved?
          (failed (str "Worktree reuse failed after move: " (one-line (.getMessage e))))
          (reject (str "exception " (.getMessage e))))))))

;; Background prune started by `loop!`. The last start time lives only in this
;; JVM: state.edn is shared with pr-gate-retries and is not written atomically,
;; and one extra idempotent pass after a pod restart is harmless.
(def workspace-prune-run (atom {:future nil :last-started-nanos nil}))

(defn workspace-prune-due? [{:keys [future last-started-nanos]} now-nanos interval-seconds]
  (and (or (nil? future) (realized? future))
       (or (nil? last-started-nanos)
           (>= (- now-nanos last-started-nanos) (* interval-seconds 1000000000)))))

(defn maybe-start-workspace-prune!
  ([] (maybe-start-workspace-prune! false))
  ([force?]
   (locking workspace-prune-run
     (when (and (workspace-prune-enabled?)
                (workspace-prune-due? @workspace-prune-run (System/nanoTime)
                                      (if force? 0 (workspace-prune-interval-seconds)))
                (not (draining?)))
       (reset! workspace-prune-run
               {:last-started-nanos (System/nanoTime)
                :future (future
                          (try
                            (prune-workspaces! {:stop? draining?})
                            (catch Throwable t
                              (log! (str "prune: failed: " (.getMessage t))))))})))))

;; Map of ticket-id -> future for currently running process-card! calls.
;; Persists across tick! invocations so the loop can detect new candidates
;; without blocking on already-running tickets.
(def in-flight-futures (atom {}))

(defn collect-completed-futures! []
  (let [snapshot @in-flight-futures
        completed (filter (fn [[_id f]] (future-done? f)) snapshot)
        completed-ids (mapv first completed)]
    (doseq [[ticket-id f] completed]
      (try @f
           (catch Exception e
             (log! (str "in-flight future for " ticket-id " completed with error: " (.getMessage e))))))
    (when (seq completed-ids)
      (swap! in-flight-futures #(apply dissoc % completed-ids)))
    completed-ids))

(defn disk-low? [free-bytes free-inode-percent min-bytes min-inode-percent]
  (or (and (some? free-bytes) (< free-bytes min-bytes))
      (and (some? free-inode-percent) (< free-inode-percent min-inode-percent))))

(defn disk-guard-measure []
  (let [bytes (try (let [file (java.io.File. (str (root)))]
                     (when (pos? (.getTotalSpace file)) (.getUsableSpace file)))
                   (catch Exception _ nil))
        df (command-result ["df" "-Pi" (str (root))])
        fields (when (and (zero? (:exit df)) (seq (str/split-lines (:out df))))
                 (str/split (str/trim (last (str/split-lines (:out df)))) #"\s+"))
        inode (try (when (>= (count fields) 6)
                     (- 100 (Long/parseLong (str/replace (nth fields (- (count fields) 2)) "%" ""))))
                   (catch Exception _ nil))]
    {:free-bytes bytes :free-inode-percent inode}))

(defn disk-guard []
  ;; BOXP-638 S3a: two stages. Below MIN_FREE_BYTES (hard, unchanged) no normal run
  ;; starts; only a ticket marked `capacity_relief: true` may start, without a
  ;; repository checkout, while free space stays above RELIEF_MIN_FREE_BYTES.
  ;; Below SOFT_MIN_FREE_BYTES (soft) tickets with no run workspace yet wait while
  ;; continuing tickets go on. SOFT <= MIN disables the soft stage and
  ;; RELIEF >= MIN disables relief starts (rollback without a redeploy of logic).
  (let [{:keys [free-bytes free-inode-percent] :as measured} (disk-guard-measure)
        min-bytes (prune-setting "CODEX_TASK_BOARD_MIN_FREE_BYTES" #(parse-bounded-long % 8589934592 0))
        min-inode (prune-setting "CODEX_TASK_BOARD_MIN_FREE_INODE_PERCENT" #(parse-bounded-long % 3 0))
        soft-bytes (prune-setting "CODEX_TASK_BOARD_SOFT_MIN_FREE_BYTES" #(parse-bounded-long % 17179869184 0))
        relief-bytes (prune-setting "CODEX_TASK_BOARD_RELIEF_MIN_FREE_BYTES" #(parse-bounded-long % 4294967296 0))
        low? (disk-low? free-bytes free-inode-percent min-bytes min-inode)]
    (when (and (nil? free-bytes) (nil? free-inode-percent))
      (log! "disk-guard: measurement failed; allowing new runs"))
    (assoc measured
           :low? low?
           :soft? (and (not low?) (> soft-bytes min-bytes) (some? free-bytes) (< free-bytes soft-bytes))
           :relief-ok? (and low? (< relief-bytes min-bytes) (some? free-bytes) (>= free-bytes relief-bytes)
                            (not (and (some? free-inode-percent) (< free-inode-percent min-inode)))))))

(declare capacity-incident-response?)
(defn capacity-relief-ticket? [ticket-id]
  (or (contains? #{"true" "yes" "on"}
                 (some-> (:capacity_relief (ticket-frontmatter-or-nil ticket-id)) str/trim str/lower-case))
      ;; BOXP-1439: the response ticket of an open capacity incident.
      (capacity-incident-response? ticket-id)))

;; codex review P1: localllm-coder (pi) cannot work without a repository
;; worktree (localllm-coder-workspace-check fails with no-repo-worktree), so
;; such a ticket is not started without a checkout; it waits like other tickets.
(defn capacity-relief-startable-without-checkout? [ticket-id]
  (and (capacity-relief-ticket? ticket-id)
       (not= "localllm-coder" (assignee-runtime (:assignee (ticket-frontmatter-or-nil ticket-id))))))

(defn ticket-has-run-workspace? [ticket-id]
  (let [dir (fs/path (root) "workspaces" ticket-id)]
    (boolean (and (fs/directory? dir) (seq (fs/list-dir dir))))))

(defn disk-guard-admit
  "Splits new candidates by the disk guard stage into {:start [...] :relief #{ids} :waiting n}."
  [new-candidates {:keys [low? soft? relief-ok?]}]
  (cond
    low? (let [relief (if relief-ok? (filterv #(capacity-relief-startable-without-checkout? (:ticket-id %)) new-candidates) [])]
           {:start relief :relief (set (map :ticket-id relief)) :waiting (- (count new-candidates) (count relief))})
    soft? (let [start (filterv #(or (ticket-has-run-workspace? (:ticket-id %)) (capacity-relief-ticket? (:ticket-id %))) new-candidates)]
            {:start start :relief #{} :waiting (- (count new-candidates) (count start))})
    :else {:start new-candidates :relief #{} :waiting 0}))

;; BOXP-976 (spec Projects/task-board-archive/spec.md): once per UTC day the
;; runner, the only production writer, moves done cards older than the
;; retention out of the board. Order: archive file first, read back, then the
;; board only when it is unchanged since the plan (I1/I2); otherwise retried on
;; the next loop. No notification.
(defn board-archive-enabled? []
  (not= "off" (some-> (env "CODEX_TASK_BOARD_ARCHIVE" "on") str/trim str/lower-case)))
(defn board-archive-state-path [] (fs/path (root) "board-archive" "last.edn"))

(defn archive-board!
  "One pass. Returns the summary map (also written to last.edn), or
  {:aborted reason} when the board changed under it."
  [today]
  (let [plan (board-archive-fn 'plan) apply-board (board-archive-fn 'apply-board)
        merge-archive (board-archive-fn 'merge-archive) archive-path (board-archive-fn 'archive-path)
        summary (board-archive-fn 'summary) retain-days (board-archive-fn 'retain-days)
        readme (board-archive-fn 'readme-lines)]
    (when-not plan (fail "board archive module unavailable"))
    (locking board-mutex
      (with-vault-writer-lock
        (fn []
          (let [lines (vec (read-lines (board-path)))
                p (plan lines {:today today :retain (retain-days (env "CODEX_TASK_BOARD_ARCHIVE_RETAIN_DAYS" ""))}
                        (fn [id] (when (fs/exists? (ticket-path id)) (when-readable nil #(ticket-frontmatter id)))))
                moves (:move p)
                new-lines (apply-board lines moves)
                result (summary lines new-lines p)]
            (if (or (empty? moves) (= new-lines lines))
              (assoc result :written false)
              (do
                (doseq [[month ms] (group-by :month moves)]
                  (let [path (archive-path (vault) month)
                        existing (when (fs/exists? path) (vec (read-lines path)))
                        {merged :lines added :added} (merge-archive existing month (map :line ms))]
                    (when (seq added) (write-lines! path merged))
                    (let [back (set (read-lines path))]
                      (when-not (every? back (map :line ms))
                        (fail (str "board archive: " month " does not hold every moved card after write"))))))
                (let [readme-path (fs/path (vault) "Boards" "Task Board Archive" "README.md")]
                  (when-not (fs/exists? readme-path) (write-lines! readme-path @readme)))
                (if (not= lines (vec (read-lines (board-path))))
                  {:aborted "board-changed" :moved 0}
                  (do (write-lines! (board-path) new-lines)
                      (assoc result :written true)))))))))))

(def board-archive-last-day (atom nil))

(defn board-archive-recorded-day
  "UTC day of the last completed pass recorded in last.edn (survives restarts)."
  []
  (try (let [m (edn/read-string (slurp (str (board-archive-state-path))))]
         (when-not (:aborted m) (:day m)))
       (catch Exception _ nil)))

(defn maybe-archive-board! []
  (let [day (today)]
    (when (nil? @board-archive-last-day) (reset! board-archive-last-day (or (board-archive-recorded-day) "")))
    (when (and (board-archive-enabled?) (not= day @board-archive-last-day))
      (try
        (let [r (archive-board! day)]
          (fs/create-dirs (fs/parent (board-archive-state-path)))
          (spit (str (board-archive-state-path)) (pr-str (assoc r :day day :at (now-str))))
          (when-not (:aborted r) (reset! board-archive-last-day day))
          (log! (str "board archive: " (if (:aborted r) (str "aborted " (:aborted r) ", retry next loop")
                                          (str "moved=" (:moved r) " skipped=" (pr-str (:skipped r))
                                               " lines " (get-in r [:before :lines]) "->" (get-in r [:after :lines])
                                               " bytes " (get-in r [:before :bytes]) "->" (get-in r [:after :bytes]))))))
        (catch Exception e
          (log! (str "board archive failed: " (.getMessage e))))))))

(declare sweep-card-recovery! observe-unreadable-tickets! observe-start-guard!
         observe-rollout-gate! resume-interrupted-first loop-started-at)
(defn tick! []
  (recover-locks!)
  (if (draining?)
    (log! (str "runner owner " (owner-id) " is draining; not accepting new tickets"))
    (do
      (observe-unreadable-tickets!)
      (sync-all!)
      (let [done (collect-completed-futures!)
            _ (apply-wait-requests!)
            _ (sweep-rechecks!)
            _ (sweep-waits!)
            _ (sweep-card-recovery!)
            _ (flush-all-pending-review-findings!)
            in-flight-ids (set (keys @in-flight-futures))
            ;; BOXP-1547: opens the update gate at a break between runs. Once it is
            ;; open, a run started here would be cut by the new Pod.
            replaced-soon? (observe-rollout-gate! (count in-flight-ids))
            ;; Again right before the starts: the files may have changed since the tick began.
            unreadable? (:hold? (observe-unreadable-tickets!))
            hold-starts? (or unreadable? replaced-soon?)
            candidates (if hold-starts? [] (candidate-cards))
            new-candidates (resume-interrupted-first (vec (remove #(contains? in-flight-ids (:ticket-id %)) candidates)) in-flight-ids)
            {:keys [low? soft? free-bytes free-inode-percent] :as guard} (when (seq new-candidates) (disk-guard))
            ;; BOXP-1553: a returned result is applied without a workspace or an agent.
            returned (filterv :returned-result new-candidates)
            {:keys [start relief waiting]} (disk-guard-admit (vec (remove :returned-result new-candidates)) guard)
            start (into returned start)
            _ (when low?
                (log! (str "disk-guard: low free space free-bytes=" free-bytes
                           " free-inode-percent=" free-inode-percent " ; not starting " waiting " candidate(s)"
                           (when (seq relief) (str ", starting capacity-relief without checkout: " (str/join "," (sort relief)))))))
            _ (when (and soft? (pos? waiting))
                (log! (str "disk-guard: soft stage free-bytes=" free-bytes " ; " waiting
                           " candidate(s) without a run workspace wait, continuing tickets start")))
            ;; BOXP-1439: records what waits and starts the finite early prunes.
            _ (observe-start-guard! {:guard guard :hold-starts? hold-starts?
                                     :held (remove (set start) new-candidates)})
            new-candidates start]
        (doseq [card new-candidates]
          (let [relief? (contains? relief (:ticket-id card))
                f (future
                    (log! (str "processing " (:ticket-id card) " from " (:lane card) (when relief? " (capacity-relief, no checkout)")))
                    (let [started? (binding [*capacity-relief-no-checkout?* relief?] (process-card! card))]
                      (when-not started?
                        (log! (str "candidate could not start, leaving it for a future tick: " (:ticket-id card))))
                      {:ticket-id (:ticket-id card)
                       :started? (boolean started?)}))]
            (swap! in-flight-futures assoc (:ticket-id card) f)))
        (sync-all!)
        (when (seq done)
          (log! (str "collected " (count done) " completed ticket(s): " (str/join ", " done))))
        (log! (cond
                (empty? candidates)
                "no supported-agent-assigned Task Board tickets"

                (and (empty? new-candidates) (seq in-flight-ids))
                (str (count in-flight-ids) " ticket(s) already in flight, no new candidates this tick")

                (empty? new-candidates)
                "no supported-agent-assigned Task Board tickets could start"

                :else
                (str "started " (count new-candidates) " new ticket(s), "
                     (count @in-flight-futures) " total in flight")))))))

(defn loop! []
  ;; Register before recovery or owner activation so direct SIGTERM during startup
  ;; can still persist the planned-shutdown marker.
  (install-shutdown-hook!)
  (recover-locks! true)
  (activate-owner!)
  (reset! loop-started-at (now))
  (log! (str "codex task-board runner started, vault=" (vault) ", root=" (root)
             ", owner=" (owner-id) ", instance=" runner-instance-id))
  (log! (if (workspace-prune-enabled?)
          (str "workspace prune enabled, retention-days=" (workspace-retention-days)
               ", interval-seconds=" (workspace-prune-interval-seconds))
          "workspace prune disabled by CODEX_TASK_BOARD_WORKSPACE_PRUNE"))
  (loop []
    (try
      (tick!)
      (catch Exception e
        (binding [*out* *err*]
          (println (str "task-board tick failed: " (.getMessage e))))))
    ;; After the tick so the first pass never delays startup; one-shot `tick`
    ;; does not prune.
    (maybe-write-ai-ops-metrics!)
    (maybe-archive-board!)
    (try
      (maybe-start-workspace-prune!)
      (catch Exception e
        (log! (str "prune: failed to start: " (.getMessage e)))))
    (Thread/sleep (* 1000 (Long/parseLong (env "CODEX_TASK_BOARD_POLL_SECONDS" "60"))))
    (recur)))

(defn recheck-reserve! [ticket at assignee by]
  (let [due (try (str (java.time.Instant/parse at)) (catch Exception _ (fail "invalid instant")))]
    (when-not (supported-assignee? assignee) (fail "unsupported assignee"))
    (with-recheck-lock
      (fn []
        (let [db (read-rechecks) fm (ticket-frontmatter ticket)
              cards (filter #(= ticket (:ticket-id %)) (parse-board-cards (vec (read-lines (board-path)))))
              card (when (= 1 (count cards)) (first cards))]
          (when (contains? #{:pending :firing} (:state (get db ticket))) (fail "pending reservation exists"))
          (when-not (and (= "blocked" (:status fm)) (= "boxp" (:assignee fm))
                         (= "blocked" (:status card)) (= "boxp" (attr-value (:line card) "assignee"))
                         (not (str/blank? (:board_rev fm)))
                         (= (:board_rev fm) (card-rev card)))
            (fail "ticket must be Blocked and assigned to boxp with matching revision"))
          (save-recheck! db ticket {:id (str "rc-" (random-uuid)) :ticket ticket :due due
                                   :resume-assignee assignee :kind :manual :chain 1 :board-rev (:board_rev fm)
                                   :run-id nil :created-at (now-str) :state :pending :reason (str "by " by)}))))))
(defn recheck-cancel! [ticket by]
  (with-recheck-lock
    (fn [] (let [db (read-rechecks) r (get db ticket)]
             (when-not (= :pending (:state r)) (fail "no pending reservation"))
             (let [r (assoc r :state :cancelled :reason (str "by " by))]
               (write-rechecks! (assoc db ticket r))
               (update-frontmatter! ticket {:recheck_state "cancelled"})
               (append-note! ticket (str "再確認予約 " (:id r) " を " by " が取消"))
               r)))))
(defn recheck-audit []
  (let [db (with-recheck-lock read-rechecks)]
    (->> (parse-board-cards (vec (read-lines (board-path))))
         (keep (fn [{:keys [ticket-id status]}]
                 (when (and (= "blocked" status) (fs/exists? (ticket-path ticket-id))
                            (= "boxp" (when-readable nil #(:assignee (ticket-frontmatter ticket-id))))
                            (not (contains? #{:pending :firing} (:state (get db ticket-id)))))
                   (let [lines (str/split-lines (slurp (str (ticket-path ticket-id))))
                         line (last (filter #(str/includes? % "Blocked transition recorded:") lines))
                         run-id (some-> (re-find #"(?:^|;\s*)run=([^;\s]+)" (or line "")) second)]
                     (when (and run-id (str/includes? line "category=agent-reported-blocked"))
                       {:ticket ticket-id :run-id run-id
                        :wait-reason (:wait-reason (read-edn-file (fs/path (run-dir ticket-id run-id) "summary.edn") {}))}))))) vec)))

(defn usage []
  (println "usage: task_board_runner.bb <wait-list|wait-audit|wait-reserve BOXP-N (--until ISO|--for BOXP-M[,..]) [--deadline ISO] --assignee AGENT --by NAME|wait-cancel BOXP-N --by NAME [--to blocked|ready]|waiting-migrate [--revert] [--apply] [--ticket BOXP-N]... [--limit N]|card-audit|recheck-list|recheck-reserve BOXP-N --at ISO --assignee AGENT --by NAME|recheck-cancel BOXP-N --by NAME|recheck-audit|tick [--ticket BOXP-N]|loop|sync|prepare-shutdown|recover|prune-workspaces [--dry-run]|reclaim-generated [--dry-run]|workspace-metrics [--since-hours N]|criteria-trial-report|localllm-migrate-markers [--apply]|gate-budget-status BOXP-N|gate-budget-exclude-pr BOXP-N owner/repo#N --by NAME|gate-budget-grant <BOXP-N|owner/repo#N> --amount N --by NAME|quota-reprobe ROUTE|rollout-gate-status|rollout-gate-open --by NAME --reason TEXT>")
  (System/exit 2))

(defn arg-value [args flag]
  (let [idx (.indexOf args flag)]
    (when (>= idx 0) (nth args (inc idx)))))

(declare run-tests*! record-result-hold-event!)

(defn run-tests! []
  ;; BOXP-270: the lifecycle self-tests below drive the real finish path, whose
  ;; outbox hook would otherwise write TEST-* events into the operator's live
  ;; CODEX_TASK_BOARD_ROOT when the suite runs on a host. Keep the suite pure.
  (with-redefs [root (let [dir (str (fs/create-temp-dir))] (constantly dir))
                vault (let [dir (str (fs/create-temp-dir))] (constantly dir))
                record-task-board-event! (fn [& _] nil)
                record-result-hold-event! (fn [& _] nil)
                record-task-board-event-strict! (fn [& _] nil)
                record-ai-ops-event! (fn [& _] nil)
                record-ai-ops-gate! (fn [& _] nil)
                ;; The live quota snapshot must not decide whether self-test cards start.
                provider-quota-status (fn [_] nil)
                ;; BOXP-708: self-tests never start the real CLI for a re-observation.
                quota-reprobe! (fn [& _] nil)
                quota-reprobe-sync? (atom true)]
    (run-tests*!)))
