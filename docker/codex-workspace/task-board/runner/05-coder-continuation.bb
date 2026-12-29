
(defn localllm-coder-sandbox-args
  "setsid keeps the whole sandbox (helper, namespace side, pi) in one process
  group, so the idle timeout still stops all of it."
  [{:keys [sock pid-file status-file fs-watch fs-limits upstream llm-path-prefix llm-model rw ro rx]} cmd]
  (vec (concat ["setsid" "python3" "-I" localllm-coder-sandbox-path
                "--sock" sock "--upstream" upstream "--listen-port" (str localllm-coder-listen-port)]
               ;; Without both the helper refuses to start (fail closed).
               (when llm-path-prefix ["--llm-path-prefix" llm-path-prefix])
               (when llm-model ["--llm-model" llm-model])
               (when pid-file ["--pid-file" pid-file])
               (when status-file ["--status-file" status-file])
               (mapcat #(vector "--fs-watch" %) fs-watch)
               (when-let [{:keys [budget-bytes budget-inodes reserve-bytes reserve-inode-percent reserve-inodes]} fs-limits]
                 ["--fs-budget-bytes" (str budget-bytes) "--fs-budget-inodes" (str budget-inodes)
                  "--fs-reserve-bytes" (str reserve-bytes) "--fs-reserve-inode-percent" (str reserve-inode-percent)
                  "--fs-reserve-inodes" (str (or reserve-inodes 0))])
               (mapcat #(vector "--rw" %) rw)
               (mapcat #(vector "--ro" %) ro)
               (mapcat #(vector "--rx" %) rx)
               ["--"] cmd)))

(defn localllm-coder-git-common-dir [path]
  (let [r @(p/process ["git" "-C" path "rev-parse" "--path-format=absolute" "--git-common-dir"] {:out :string :err :string})]
    (when (zero? (:exit r)) (not-empty (str/trim (:out r))))))

(defn localllm-coder-sandbox-paths
  "Landlock rules for one run: write only the worktrees and the run-local home
  and tmp, read the shared git dirs (so pi cannot commit or touch hooks/config)."
  [workspace home tmp]
  (let [paths (vec (keep :path (:repo-worktrees workspace)))
        commons (mapv localllm-coder-git-common-dir paths)]
    (if (some nil? commons)
      {:ok? false :category "sandbox-git-dir-unknown"}
      {:ok? true :rw (into paths [(str home) (str tmp)]) :ro (into ["/proc" "/sys"] (distinct (cond-> commons (:workspace-dir workspace) (conj (str (:workspace-dir workspace)))))) :rx ["/usr" "/etc"]})))

;; The worktree `.git` file decides which git dir (and so which config, hooks,
;; fsmonitor) the runner's own git commands use. pi can write the worktree, so
;; the runner compares the file with its pre-run content and puts it back before
;; running git outside the sandbox (spec 公開の条件 4).
(defn localllm-coder-git-file-snapshot [workspace]
  (into {} (for [{:keys [path]} (:repo-worktrees workspace) :when path
                 :let [f (fs/path path ".git")]]
             ;; spec 閉じ込め 7: only a regular file of at most 4 KiB is read.
             [path (localllm-coder-read-small f 4096)])))

(defn localllm-coder-git-file-restore!
  "Returns the repos whose `.git` changed; each is put back first. spec 閉じ込め
  7「成果を消さない」(2026-12-07 codex review P0): whatever stands at `.git`
  (a directory with the model's own commits, a large file, a link) is never
  deleted but renamed into keep-dir/tampered-git/<n>-<repo> (same volume, no
  copy). When that rename fails nothing is put back and the entry is
  \"preserve-failed:<repo>\": the caller then runs no git in that worktree."
  [workspace snapshot keep-dir]
  (vec (for [[i {:keys [repo path]}] (map-indexed vector (:repo-worktrees workspace)) :when path
             :let [f (fs/path path ".git")
                   before (get snapshot path)
                   now (localllm-coder-read-small f 4096)]
             :when (not= before now)]
         (if (try (when (or (fs/exists? f {:nofollow-links true}) (fs/sym-link? f))
                    (let [dest (fs/path keep-dir "tampered-git" (str i "-" (str/replace (str repo) #"[^A-Za-z0-9_.-]" "_")))]
                      (fs/create-dirs (fs/parent dest))
                      (java.nio.file.Files/move f dest (into-array java.nio.file.CopyOption
                                                                   [java.nio.file.StandardCopyOption/ATOMIC_MOVE]))))
                  true
                  (catch Exception _ false))
           (do (when before (spit (str f) before)) repo)
           (str "preserve-failed:" repo)))))

(defn localllm-coder-proc-stat-fields
  "Fields after the comm of /proc/<pid>/stat (state first), or nil when the
  process does not exist. slurp cannot read procfs files (Invalid argument)."
  [pid]
  (try
    (let [stat (with-open [in (java.io.FileInputStream. (str "/proc/" pid "/stat"))] (String. (.readAllBytes in)))]
      (str/split (str/trim (subs stat (inc (str/last-index-of stat ")")))) #"\s+"))
    (catch java.io.FileNotFoundException _ nil)
    ;; Reaped between open and read: the kernel answers ESRCH, i.e. gone too.
    (catch java.io.IOException e
      (if (re-find #"No such process" (str (.getMessage e))) nil (throw e)))))

(defn localllm-coder-pid1-alive?
  "PID 1 of the sandbox namespace (outer pid + starttime from --pid-file) is
  still running. A zombie or a reused pid counts as gone: the kernel kills and
  waits for every other process of the namespace before PID 1 turns zombie."
  [pid starttime]
  ;; Only a missing /proc entry means gone; any other read error propagates
  ;; (the caller then reports it instead of assuming the namespace is empty).
  (let [fields (localllm-coder-proc-stat-fields pid)]
    (boolean (and fields (= starttime (nth fields 19 nil)) (not= "Z" (first fields))))))

(defn localllm-coder-sandbox-status
  "The helper's --status-file: nil when it is ok or missing (the helper did not
  get that far), else {:category ...} for a capacity stop or refusal."
  [path]
  (let [text (try (str/trim (slurp (str path))) (catch Exception _ ""))]
    (cond (str/starts-with? text "fs-budget-exceeded") {:category "sandbox-fs-budget-exceeded" :detail text}
          (str/starts-with? text "fs-headroom-low") {:category "sandbox-fs-headroom-low" :detail text})))

(defn localllm-coder-sandbox-stop-verdict
  "BOXP-1121: what the helper's --status-file says about how the namespace
  ended, for a run the runner stopped at its limit. :stopped = the helper
  wrote \"ok stopped\" (capacity ok, and after the TERM the command died of
  PID 1's KILL while still running, read from the command's own wait status);
  :natural = \"ok\" (capacity ok, the command ended on its own, so a later
  TERM was not the runner's stop); nil = missing, unreadable,
  a capacity stop or an unknown end."
  [path]
  (case (try (str/trim (slurp (str path))) (catch Exception _ nil))
    "ok stopped" :stopped
    "ok" :natural
    nil))

(defn localllm-coder-tail-lines
  "BOXP-1093 spec 閉じ込め 6 (後処理): the model fills events.jsonl (up to the
  capacity budget), so the runner, which shares one memory limit with every
  ticket, reads at most the last max-bytes of it. The first, possibly cut,
  line of that window is dropped."
  [path max-bytes]
  (try
    (if (fs/regular-file? path {:nofollow-links true})
      (with-open [f (java.io.RandomAccessFile. (str path) "r")]
        (let [size (.length f)
              start (max 0 (- size max-bytes))
              buf (byte-array (- size start))]
          (.seek f start)
          (.readFully f buf)
          (let [lines (str/split-lines (String. buf "UTF-8"))]
            (vec (if (pos? start) (rest lines) lines)))))
      [])
    (catch Exception _ [])))

(defn localllm-coder-truncate-file!
  "Keeps the first max-bytes of a log the model filled (spec 閉じ込め 6)."
  [path max-bytes]
  (try (when (and (fs/regular-file? path {:nofollow-links true}) (> (fs/size path) max-bytes))
         (with-open [f (java.io.RandomAccessFile. (str path) "rw")] (.setLength f max-bytes)))
       (catch Exception _ nil)))

(defn localllm-coder-await-sandbox-empty!
  "BOXP-1093: no process of the model may outlive pi before the runner reads
  pr.md or runs git outside the sandbox. Waits for the namespace's PID 1 to end,
  kills it when it does not (the kernel then kills the rest) and reports
  {:ok? false} when that cannot be confirmed. No pid file means PID 1 was never
  started (it waits for the file before running the command)."
  ([pid-file] (localllm-coder-await-sandbox-empty! pid-file 30000))
  ([pid-file wait-ms]
   (let [[pid starttime] (some-> (try (slurp (str pid-file)) (catch Exception _ nil)) str/trim (str/split #"\s+"))
         gone? (fn [ms] (loop [left ms]
                          (cond (not (localllm-coder-pid1-alive? pid starttime)) true
                                (neg? left) false
                                :else (do (Thread/sleep 100) (recur (- left 100))))))]
     (try
     (cond
       (nil? pid) {:ok? true :pid1 nil}
       (not (re-matches #"\d+" pid)) {:ok? false :category "sandbox-pid-file-invalid"}
       (gone? wait-ms) {:ok? true :pid1 pid}
       :else (do (when (localllm-coder-pid1-alive? pid starttime)
                   @(p/process ["kill" "-KILL" pid] {:out :string :err :string}))
                 (if (gone? 10000)
                   {:ok? true :pid1 pid :killed? true}
                   {:ok? false :category "sandbox-processes-remain" :pid1 pid})))
     (catch Exception _ {:ok? false :category "sandbox-processes-unknown" :pid1 pid})))))

(defn localllm-coder-nested-git? [path]
  (let [r @(p/process ["find" path "-mindepth" "2" "-name" ".git" "-print" "-quit"] {:out :string :err :string})]
    (or (not (zero? (:exit r))) (not (str/blank? (:out r))))))

(defn localllm-coder-branch [ticket-id]
  (when (and (string? ticket-id) (re-matches #"BOXP-\d+" ticket-id))
    (str "localllm-coder/" ticket-id)))

(def localllm-coder-pr-md-max-bytes 65536)

(defn localllm-coder-read-pr-md
  "pr.md from the run-local home, only as a regular, single-link file (not a
  symlink or hard link the model could point at another file)."
  [path]
  (try
    (let [f (fs/path path)
          ok? (fn [] (and (fs/regular-file? f {:nofollow-links true})
                          (not (fs/sym-link? f))
                          (= 1 (fs/get-attribute f "unix:nlink" {:nofollow-links true}))
                          (<= (fs/size f) localllm-coder-pr-md-max-bytes)))
          file-key (fn [] (fs/get-attribute f "basic:fileKey" {:nofollow-links true}))]
      ;; Read once through a no-follow channel; the attributes must hold before
      ;; and after with the same inode, so the bytes used are the bytes checked.
      (when (ok?)
        (let [k0 (file-key)
              bytes (with-open [ch (java.nio.file.Files/newByteChannel
                                    f (into-array java.nio.file.OpenOption
                                                  [java.nio.file.StandardOpenOption/READ
                                                   java.nio.file.LinkOption/NOFOLLOW_LINKS]))]
                      (let [buf (java.nio.ByteBuffer/allocate (inc localllm-coder-pr-md-max-bytes))]
                        (while (and (.hasRemaining buf) (pos? (.read ch buf))))
                        (java.util.Arrays/copyOf (.array buf) (.position buf))))]
          (when (and (<= (alength bytes) localllm-coder-pr-md-max-bytes) (ok?) (= k0 (file-key)))
            (String. bytes java.nio.charset.StandardCharsets/UTF_8)))))
    (catch Exception _ nil)))

(defn localllm-coder-mute-mentions [s]
  (str/replace s #"@(?=[A-Za-z0-9])" "＠"))

(defn localllm-coder-pr-text
  "PR title/body: the model's pr.md (first line title) or a fixed fallback,
  capped, mentions neutralised, under a runner header."
  [ticket-id ticket-title model pr-md]
  (let [lines (when-not (str/blank? pr-md) (str/split-lines (str/trim pr-md)))
        model-title (some-> (first lines) (str/replace #"^#+\s*" "") str/trim not-empty)
        title (-> (or model-title (str ticket-id ": " (or (not-empty ticket-title) "localllm-coder change") " (localllm-coder)"))
                  (str/replace #"[\r\n\t]+" " ")
                  localllm-coder-mute-mentions)
        title (if (> (count title) 120) (subs title 0 120) title)
        body (if model-title (str/trim (str/join "\n" (rest lines))) "")
        body (localllm-coder-mute-mentions body)
        body (if (> (count body) 20000) (str (subs body 0 20000) "\n\n(以下省略)") body)]
    {:title title
     :body (str "> この PR は Task Board の `localllm-coder`（ローカルモデル `" model "`）が " ticket-id
                " の作業として作成しました。runner が固定手順で commit・push・PR 作成を行い、マージ権限はありません。"
                "マージと本番反映は本人の確認が必要です。\n"
                "> この経路専用の CI 起動抑止はなく、通常の必須 CI とレビューがそのまま動きます。\n\n"
                (if (str/blank? body) "(本文はモデルから提供されませんでした。差分を確認してください。)" body)
                "\n")}))

(defn localllm-coder-ticket-title [ticket-id]
  (try (some->> (slurp (str (ticket-path ticket-id)))
                (re-find #"(?m)^# [A-Z]+-\d+:\s*(.+)$") second str/trim)
       (catch Exception _ nil)))

(def localllm-coder-ci-definition-paths
  "BOXP-1093 公開の条件 7. The route never publishes a change to what judges or
  confines it. 2026-12-07 codex review P0 (.regomark/ was missed by the list):
  instead of naming CI files one by one the refusal is a default over three
  classes — (1) every path with a dot-named component anywhere (.github/,
  .regomark/, .regomark.yaml, linter and scanner configs such as
  .shellcheckrc / .gitleaks.toml / .pre-commit-config.yaml, .gitignore),
  (2) the fixed checker and tooling roots below (CI definition, tool pins,
  policies, shared CI scripts, the top-level tests/ checkers, the route's own
  jail and runner) and (3) every file the base revision's .github/ names by
  path (see localllm-coder-ci-referenced-pathspecs), with the whole directory
  of a referenced script. Such a change is left as the patch."
  [":(glob)**/.*" ":(glob)**/.*/**"
   "tfaction-root.yaml" "aqua" "policy" "scripts" "renovate.json5"
   "tests" "docker/codex-workspace"])

(def localllm-coder-ci-script-extensions #{"sh" "bash" "bb" "clj" "py" "rego" "mjs" "cjs"})

(defn localllm-coder-ci-referenced-pathspecs
  "Literal pathspecs for the repository files named by path in the base
  revision's .github/ (workflows, actions, CI scripts). `grep-out` is the
  output of `git grep -h -o -I -E <re> <base> -- .github` on the trusted base.
  Only tokens that are files of the base tree (`base-files`, a set) count,
  so fixture strings in CI tests do not refuse unrelated trees. A referenced
  script (shell, bb, python, rego …) also refuses its directory, since it may
  run its siblings."
  [grep-out base-files]
  (->> (str/split-lines (str grep-out))
       (map str/trim)
       (keep (fn [t]
               (let [t (str/replace t #"^(\./)+" "")
                     parts (str/split t #"/")]
                 (when (and (re-matches #"[A-Za-z0-9_][A-Za-z0-9_./-]*/[A-Za-z0-9_.-]+\.[A-Za-z0-9]+" t)
                            (not-any? #{"." ".." ""} parts)
                            (contains? base-files t))
                   (let [ext (second (re-matches #".*\.([A-Za-z0-9]+)" t))]
                     (if (contains? localllm-coder-ci-script-extensions ext)
                       (str/join "/" (butlast parts))
                       t))))))
       distinct
       sort
       (mapv #(str ":(literal)" %))))

(def localllm-coder-ci-reference-regex
  "[A-Za-z0-9_.][A-Za-z0-9_./-]*/[A-Za-z0-9_.-]+\\.[A-Za-z0-9]+")

(defn localllm-coder-publish-repo!
  "Commit, push and create/update the PR for one repo. `sh` runs a command
  vector with options and returns {:exit :out :err}; it is injected in tests.
  Every push targets refs/heads/<branch>; no merge / auto-merge / close."
  [sh {:keys [repo path base default-branch branch run-dir title body commit-message]}]
  (let [git (fn [& args] (sh (into ["git" "-C" path "-c" "core.hooksPath=/dev/null" "-c" "commit.gpgsign=false"
                                    "-c" "core.fsmonitor=false"] args) {}))
        gh (fn [& args] (sh (into ["gh"] args) {:dir run-dir}))
        fail (fn [step r] {:repo repo :ok? false :category (str "publish-" step "-failed")
                           :detail (sanitize-blocker-reason (str/trim (str (:err r))))})
        dest (str "refs/heads/" branch)]
    (cond
      (or (not (re-matches #"localllm-coder/BOXP-\d+" (str branch)))
          (str/blank? default-branch) (= branch default-branch))
      {:repo repo :ok? false :category "publish-bad-branch"}
      (not (re-matches #"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+" (str repo)))
      {:repo repo :ok? false :category "publish-bad-repo"}
      :else
      (let [add (git "add" "-A")
            ;; The trusted base names the files its CI runs; exit 1 = no match.
            refs (when (zero? (:exit add))
                   (git "grep" "-h" "-o" "-I" "-E" localllm-coder-ci-reference-regex base "--" ".github"))
            tree (when (and refs (contains? #{0 1} (:exit refs)))
                   (git "ls-tree" "-r" "-z" "--name-only" base))
            refs-ok? (and tree (zero? (:exit tree)))
            ;; Exit 1 = the staged content (model commits included) differs from
            ;; the base under a checker path; nothing is read.
            ci (when refs-ok?
                 (apply git "diff" "--cached" "--quiet" "--no-ext-diff" base "--"
                        (concat localllm-coder-ci-definition-paths
                                (localllm-coder-ci-referenced-pathspecs
                                 (when (zero? (:exit refs)) (:out refs))
                                 (set (str/split (str (:out tree)) #"\u0000"))))))]
        (cond
          (not (zero? (:exit add))) (fail "add" add)
          (not refs-ok?) (fail "ci-check" (or tree refs))
          (= 1 (:exit ci)) {:repo repo :ok? false :category "publish-ci-definition"
                            :detail "changes to CI definitions, checkers or dot-named paths are left as the patch"}
          (not (zero? (:exit ci))) (fail "ci-check" ci)
          :else
          (let [commit (git "commit" "--no-verify" "-q" "-m" commit-message)]
            (if-not (zero? (:exit commit))
              (fail "commit" commit)
              (let [sha (str/trim (:out (git "rev-parse" "HEAD")))
                    remote (git "ls-remote" "origin" dest)
                    current (when (zero? (:exit remote)) (or (first (str/split (str/trim (:out remote)) #"\s+")) ""))]
                (cond
                  (= sha base) {:repo repo :ok? false :category "publish-nothing-committed"}
                  (nil? current) (fail "ls-remote" remote)
                  :else
                  (let [push (git "push" "--no-verify" "--porcelain"
                                  (str "--force-with-lease=" dest ":" current)
                                  "origin" (str sha ":" dest))]
                    (if-not (zero? (:exit push))
                      (fail "push" push)
                      (let [body-file (str (fs/path run-dir (str "pr-body-" (str/replace repo "/" "__") ".md")))
                            _ (spit body-file body)
                            listed (gh "pr" "list" "--repo" repo "--head" branch "--state" "open" "--json" "number,url" "--limit" "5")
                            existing (when (zero? (:exit listed))
                                       (first (try (json/parse-string (:out listed) true) (catch Exception _ nil))))]
                        (cond
                          (not (zero? (:exit listed))) (fail "pr-list" listed)
                          existing
                          (let [edit (gh "pr" "edit" (str (:number existing)) "--repo" repo "--title" title "--body-file" body-file)]
                            (if (zero? (:exit edit))
                              {:repo repo :ok? true :pr-url (:url existing) :updated? true :commit sha :branch branch}
                              (fail "pr-edit" edit)))
                          :else
                          (let [create (gh "pr" "create" "--repo" repo "--base" default-branch "--head" branch
                                           "--title" title "--body-file" body-file)
                                url (re-find #"https://github\.com/[^\s]+/pull/\d+" (str (:out create)))]
                            (if (and (zero? (:exit create)) url)
                              {:repo repo :ok? true :pr-url url :updated? false :commit sha :branch branch}
                              (fail "pr-create" create))))))))))))))))

(defn localllm-coder-command-timeout-ms []
  (* 1000 (env-long "CODEX_TASK_BOARD_LOCALLLM_CODER_COMMAND_TIMEOUT_SECONDS" "120")))

(defn localllm-coder-sh
  "One git / gh command of the publish. Bounded, because the publish runs while
  this run holds the ticket guard (`localllm-coder-publish-as-owner!`)."
  [cmd {:keys [dir]}]
  ;; spec 閉じ込め 7: git over the model's files runs under an address-space
  ;; limit (one pack thread so the limit holds for push).
  (let [cmd (if (= "git" (first cmd)) (localllm-coder-limited (into ["git" "-c" "pack.threads=1"] (rest cmd))) cmd)
        proc (p/process cmd (cond-> {:out :string :err :string
                                     :extra-env {"GIT_TERMINAL_PROMPT" "0" "GH_PROMPT_DISABLED" "1"}}
                              dir (assoc :dir dir)))
        r (deref proc (localllm-coder-command-timeout-ms) ::timeout)]
    (if (= ::timeout r)
      (do (p/destroy-tree proc)
          {:exit 124 :out "" :err (str "timeout: " (first cmd))})
      r)))

(defn localllm-coder-publish-as-owner!
  "BOXP-1093: push / PR only while this run still owns the ticket lock. The check
  and the whole publish are one ticket-guard critical section, so a runner that
  took the lock over (after this run paused past the heartbeat timeout) cannot
  interleave, and a run that lost its lock publishes nothing (a later rejection
  could not take back a push). The heartbeat is refreshed before the guard is
  released, so the publish time itself never makes the lock look stale."
  [ticket-id lock publish-fn]
  (let [result (atom nil)
        owned? (call-as-lock-owner! ticket-id lock
                                    (fn []
                                      (reset! result (try (publish-fn)
                                                          (finally (heartbeat-once! ticket-id lock))))))]
    (if owned?
      @result
      [{:repo "*" :ok? false :category "publish-lock-lost"}])))

(defn localllm-coder-effective-limit-stop
  "BOXP-1121 (spec 「止め方と止めた後」6): the runner's limit stop as the rest of
  the run sees it. A planned shutdown that raced the limit stays a shutdown
  (also when its flag was raised after the limit stop), and a namespace the
  helper reports as ended on its own (:natural) is a natural exit decided by
  the model's own exit; otherwise the stop as recorded."
  [limit-stop shutdown? stop-verdict]
  (when-not (or shutdown? (= :natural stop-verdict))
    limit-stop))

(defn localllm-coder-limit-publish-unless-shutdown!
  "BOXP-1121 (spec 「止め方と止めた後」6 計画停止): a limit-stopped run publishes
  only if no planned shutdown began. The flag check and the entry into the
  commit section are one step under `lifecycle-commit-lock`, the monitor the
  shutdown hook takes to raise the flag: either the flag is seen first (nothing
  is pushed, the run is interrupted and resumed) or the publish is counted in
  `committing-cards` and the hook waits for it (bounded) like any lifecycle
  commit that already began."
  [publish-fn]
  (if (locking lifecycle-commit-lock
        (when-not @shutdown-requested?
          (swap! committing-cards inc)
          true))
    (try (publish-fn)
         (finally (swap! committing-cards dec)))
    [{:repo "*" :ok? false :category "publish-shutdown"}]))

(defn localllm-coder-publish-enabled? []
  (not= "0" (env "CODEX_TASK_BOARD_LOCALLLM_CODER_PUBLISH" "1")))

(defn localllm-coder-publish!
  "Publish every changed repo. Returns per-repo results (skipped repos carry a
  category). Pure decision on the inputs; side effects go through `sh`."
  [sh {:keys [ticket-id model workspace base-sync diff-stat run-dir pr-md]}]
  (let [branch (localllm-coder-branch ticket-id)
        defaults (into {} (for [{:keys [repo ref]} (:bases base-sync)]
                            [repo (some->> ref (re-find #"^refs/heads/(.+)$") second)]))
        text (localllm-coder-pr-text ticket-id (localllm-coder-ticket-title ticket-id) model pr-md)
        paths (into {} (keep (fn [{:keys [repo path]}] (when path [repo path])) (:repo-worktrees workspace)))]
    (vec (for [{:keys [repo base head dirty? committed?]} diff-stat
               :let [path (get paths repo)
                     changed? (or committed? dirty? (not= base head))]]
           (cond
             (not changed?) {:repo repo :ok? false :category "publish-no-change"}
             (localllm-coder-nested-git? path) {:repo repo :ok? false :category "nested-git-dir"}
             :else
             (localllm-coder-publish-repo!
              sh {:repo repo :path path :base base :default-branch (get defaults repo)
                  :branch branch :run-dir (str run-dir) :title (:title text) :body (:body text)
                  :commit-message (str (:title text) "\n\nTicket: " ticket-id "\nGenerated-by: localllm-coder (" model ")\n")}))))))

(defn localllm-coder-publish-message
  "Final message: the model's PR URLs are removed; runner-made PR URLs are
  listed. Without any PR the skip marker keeps the gate from looking for one."
  [last-message publish patch-path]
  (let [cleaned (str/replace (str last-message) #"https://github\.com/[^/\s]+/[^/\s]+/pull/\d+" "[PR URL omitted]")
        made (filter :ok? publish)
        failed (remove :ok? publish)]
    (str cleaned "\n"
         (apply str (for [{:keys [repo pr-url updated?]} made]
                      (str "localllm-coder PR (" repo ", " (if updated? "更新" "作成") "): " pr-url "\n")))
         (apply str (for [{:keys [repo category detail]} failed]
                      (str "localllm-coder PR 未作成 (" repo "): " category (when-not (str/blank? detail) (str " " detail)) "\n")))
         (when (empty? made)
           (str "差分は patch として残っています: " patch-path "\nTASK_BOARD_REVIEW_PR: none\n")))))

;; ---------------------------------------------------------------------------
;; BOXP-1110: the review PR record (spec Projects/localllm-coder-pr-route/spec.md
;; 「確認用PRの記録」). The runner writes, from its own publish result (never the
;; model's output), one Notes line per run before the finished line, the lane
;; move and the Kohako event, so the Owner can open the PR from Notes alone.

(def localllm-coder-review-pr-unverifiable
  "Failures after the push succeeded (or anywhere, for an exception): the runner
  cannot tell whether a PR exists or carries this run's head."
  #{"publish-pr-list-failed" "publish-pr-create-failed" "publish-pr-edit-failed" "publish-failed"})

(defn localllm-coder-verified-pr-url
  "The PR URL when it is exactly https://github.com/<repo>/pull/<n> of the repo
  that was published (case-insensitive), else nil."
  [repo url]
  (when-let [[_ owner name] (re-matches #"https://github\.com/([A-Za-z0-9_.-]+)/([A-Za-z0-9_.-]+)/pull/\d+" (str url))]
    (when (= (str/lower-case (str repo)) (str/lower-case (str owner "/" name)))
      url)))

(defn localllm-coder-review-pr-note
  "One Notes line for the run: per repo 作成 / 既存PRを更新 with the URL,
  未作成 (this run touched no PR) or 確認不能 (no URL). Only category names, no
  stderr detail."
  [run-id result publish publish-enabled?]
  (str "確認用PR記録 run=" run-id ": "
       (cond
         (and (nil? publish) (not= "owner-acceptance" result)) (str "未作成 (公開対象外: 結果 " result ")")
         (and (nil? publish) (not publish-enabled?)) "未作成 (公開無効)"
         (empty? publish) "未作成 (差分なし)"
         :else
         (str/join "; "
                   (for [{:keys [repo ok? pr-url updated? category]} publish
                         :let [url (when ok? (localllm-coder-verified-pr-url repo pr-url))]]
                     (cond
                       url (str (if updated? "既存PRを更新" "作成") " " url " (" repo ")")
                       ok? (str "確認不能 (" repo ": publish-pr-url-unverified)")
                       (contains? localllm-coder-review-pr-unverifiable category) (str "確認不能 (" repo ": " category ")")
                       :else (str "未作成 (" repo ": " category ")")))))))

(defn record-localllm-coder-review-pr!
  "Append the record once per run (marker `確認用PR記録 run=<run-id>`), only while
  this run owns the ticket lock. Returns :recorded, :duplicate or :lock-lost."
  [ticket-id lock run-id note]
  (let [result (atom nil)
        owned? (call-as-lock-owner! ticket-id lock
                                    #(reset! result (append-note-once! ticket-id (str "確認用PR記録 run=" run-id ":") note)))]
    (if owned? @result :lock-lost)))

;; ---------------------------------------------------------------------------
;; BOXP-1121: a localllm-coder run that never ends (spec
;; Projects/localllm-coder-pr-route/spec.md 「終わらない run の停止」). Output
;; that keeps coming defeats the idle timeout, so the runner itself stops the
;; run on a wall-clock limit, a total tool-call limit or a repeated-operation
;; window, and then publishes what is there or blocks for the Owner without an
;; automatic retry.

(def localllm-coder-limit-defaults
  {:max-seconds 7200 :max-tool-calls 250 :repeat-window 20 :repeat-max-distinct 8})

(defn localllm-coder-limits
  "Limits from the environment map. 0 disables one; an unreadable or negative
  value keeps the default (a typo never removes a limit)."
  [env-map]
  (let [value (fn [k d] (let [n (some-> (get env-map k) str/trim parse-long)]
                          (if (and n (not (neg? n))) n d)))
        {:keys [max-seconds max-tool-calls repeat-window repeat-max-distinct]} localllm-coder-limit-defaults]
    {:max-seconds (value "CODEX_TASK_BOARD_LOCALLLM_CODER_MAX_SECONDS" max-seconds)
     :max-tool-calls (value "CODEX_TASK_BOARD_LOCALLLM_CODER_MAX_TOOL_CALLS" max-tool-calls)
     :repeat-window (value "CODEX_TASK_BOARD_LOCALLLM_CODER_REPEAT_WINDOW" repeat-window)
     :repeat-max-distinct (value "CODEX_TASK_BOARD_LOCALLLM_CODER_REPEAT_MAX_DISTINCT" repeat-max-distinct)}))

(def localllm-coder-tool-line-cap
  "Bytes of one events.jsonl line the runner keeps (spec 閉じ込め 7: never an
  unbounded model line in the runner's memory)."
  65536)

(def localllm-coder-tool-start-prefix
  (.getBytes "{\"type\":\"tool_execution_start\"" "UTF-8"))

(defn localllm-coder-tool-scan-init []
  {:calls 0 :recent [] :line (java.io.ByteArrayOutputStream.) :over? false})

(defn- localllm-coder-tool-signature [^bytes line]
  (let [e (try (json/parse-string (String. line "UTF-8") true) (catch Exception _ nil))]
    (when (and (map? e) (= "tool_execution_start" (:type e)))
      ;; toolCallId differs on every call, so only the tool and its arguments count.
      (let [digest (java.security.MessageDigest/getInstance "SHA-256")]
        (format "%064x" (BigInteger. 1 (.digest digest (.getBytes (str (:toolName e) "\u0000" (json/generate-string (:args e))) "UTF-8"))))))))

(defn- localllm-coder-tool-line [state ^bytes line over? window]
  (let [prefix-ok? (and (>= (alength line) (alength ^bytes localllm-coder-tool-start-prefix))
                        (java.util.Arrays/equals ^bytes localllm-coder-tool-start-prefix
                                                 (java.util.Arrays/copyOf line (alength ^bytes localllm-coder-tool-start-prefix))))
        sig (cond
              ;; Too long to keep: counted, but never equal to another call.
              over? (when prefix-ok? (str "large-" (:calls state)))
              :else (localllm-coder-tool-signature line))]
    (if sig
      (-> state
          (update :calls inc)
          (update :recent #(if (pos? window) (vec (take-last window (conj % sig))) [])))
      state)))

(defn localllm-coder-tool-scan
  "Feeds n bytes of events.jsonl into the scan state. Only the first
  `localllm-coder-tool-line-cap` bytes of a line are kept; a line is judged at
  its newline."
  [state ^bytes buf n window]
  (let [^java.io.ByteArrayOutputStream acc (:line state)]
    (loop [state state i 0]
      (if (>= i n)
        state
        (let [nl (loop [j i] (cond (>= j n) -1 (= 10 (aget buf j)) j :else (recur (inc j))))
              end (if (neg? nl) n nl)
              room (- localllm-coder-tool-line-cap (.size acc))
              take-n (max 0 (min room (- end i)))
              _ (.write acc buf (int i) (int take-n))
              state (if (> (- end i) take-n) (assoc state :over? true) state)]
          (if (neg? nl)
            state
            (let [line (.toByteArray acc)
                  state (localllm-coder-tool-line state line (:over? state) window)]
              (.reset acc)
              (recur (assoc state :over? false) (inc nl)))))))))

(defn localllm-coder-limit-check
  "nil, or {:kind :detail} for the first limit reached (spec table order)."
  [{:keys [max-seconds max-tool-calls repeat-window repeat-max-distinct]} elapsed-ms {:keys [calls recent]}]
  (let [window (when (and (pos? repeat-window) (>= (count recent) repeat-window)) (take-last repeat-window recent))
        distinct-n (when window (count (distinct window)))]
    (cond
      (and (pos? max-seconds) (>= elapsed-ms (* 1000 max-seconds)))
      {:kind "wall-clock" :detail (str max-seconds "秒")}
      (and (pos? max-tool-calls) (> calls max-tool-calls))
      {:kind "tool-calls" :detail (str calls "回（上限" max-tool-calls "回）")}
      (and window (<= distinct-n repeat-max-distinct))
      {:kind "tool-repeat" :detail (str "直近" repeat-window "回で" distinct-n "種類")})))

(def localllm-coder-scan-max-read-bytes
  "At most this much of events.jsonl is read per scan; the rest waits."
  16777216)

(defn localllm-coder-limit-fn
  "(fn [elapsed-ms]) for `await-agent!`: reads the new part of events-path
  (bounded, at most every scan-interval-ms) and checks the limits. The last
  scan state is kept in the returned fn's metadata atom."
  [limits events-path scan-interval-ms]
  (let [st (atom {:scan (localllm-coder-tool-scan-init) :offset 0 :scanned-at nil})
        buf (byte-array 1048576)
        scan! (fn []
                (when (fs/regular-file? events-path {:nofollow-links true})
                  (with-open [f (java.io.RandomAccessFile. (str events-path) "r")]
                    (let [size (.length f)]
                      (when (< size (:offset @st)) (swap! st assoc :offset size))
                      (.seek f (long (:offset @st)))
                      (loop [left (min localllm-coder-scan-max-read-bytes (- size (:offset @st)))]
                        (when (pos? left)
                          (let [n (.read f buf 0 (int (min left (alength buf))))]
                            (when (pos? n)
                              (swap! st #(-> % (update :scan localllm-coder-tool-scan buf n (:repeat-window limits))
                                             (update :offset + n)))
                              (recur (- left n))))))))))
        check (fn [elapsed-ms]
                (let [now (System/currentTimeMillis)]
                  (when (or (nil? (:scanned-at @st)) (>= (- now (:scanned-at @st)) scan-interval-ms))
                    (swap! st assoc :scanned-at now)
                    (try (scan!) (catch Exception e (log! (str "localllm-coder limit scan failed: " (.getMessage e))))))
                  (localllm-coder-limit-check limits elapsed-ms (:scan @st))))]
    (with-meta check {:state st})))

(defn localllm-coder-limit-stop-category
  "BOXP-1121: what, after a limit stop, keeps the run from the publish path
  (nil when nothing did). Fail closed: an unconfirmed sandbox, a capacity stop
  or an unknown capacity verdict, a TERM that could not be sent, a failed patch
  or a tampered .git all block."
  [{:keys [sandbox-empty fs-stop status-ok? post-stop tampered patch signal-failed?]}]
  (cond (not (:ok? sandbox-empty)) (:category sandbox-empty)
        fs-stop (:category fs-stop)
        (not status-ok?) "sandbox-status-unknown"
        signal-failed? "limit-signal-failed"
        post-stop (:category post-stop)
        (seq tampered) "worktree-git-tampered"
        (not (:ok? patch)) "patch-failed"))

(defn localllm-coder-limit-outcome
  "After a limit stop: publish (owner-acceptance) only when nothing else
  stopped the run, only the default model answered, there is a diff and pr.md
  has text; else blocked with what is missing."
  [{:keys [stop-category fallback? diff-stat pr-md]}]
  (let [missing (if stop-category
                  [stop-category]
                  (cond-> []
                    fallback? (conj "既定モデル以外の応答")
                    (nil? diff-stat) (conj "差分なし")
                    (str/blank? pr-md) (conj "pr.md なし")))]
    {:result (if (empty? missing) "owner-acceptance" "blocked") :missing missing}))

(defn localllm-coder-limit-message
  "The runner's own final message for a limit stop (the model's last words are
  not used: it was stopped mid-way). A blocked one waits for the Owner."
  [{:keys [kind detail]} {:keys [result missing]} worktree-paths patch-path]
  (str "localllm-coder-limit-" kind ": " detail "\n"
       (if (= "owner-acceptance" result)
         "runner が上限で localllm-coder を止めました。成果（差分・pr.md）が揃っていたため通常の公開経路へ進めました。\n"
         (str "runner が上限で localllm-coder を止めました。成果が揃っていないため公開しません（" (str/join "・" missing) "）。"
              "worktree はそのまま残します: " (str/join ", " worktree-paths) "\n"
              (when (fs/exists? (str patch-path)) (str "patch: " patch-path "\n"))
              "同じ反復を避けるため自動再試行はしません。担当や範囲を本人が判断してください。\n"
              "TASK_BOARD_RESULT: blocked\nTASK_BOARD_WAIT_REASON: owner-decision\n"))))

(defn localllm-coder-limit-note [run-id {:keys [kind detail]} {:keys [result missing]}]
  (str "上限停止 run=" run-id ": " kind " (" detail ") → "
       (if (= "owner-acceptance" result)
         "公開経路へ"
         (str "Blocked（本人判断待ち、自動再試行なし）: " (str/join "・" missing)))))

(defn run-localllm-coder! [ticket-id action lane agent lock]
  (let [run (:run-id lock) dir (run-dir ticket-id run)
        workspace (binding [*workspace-carryover-allowed?* false] (prepare-run-workspace! ticket-id run))
        prompt-path (fs/path dir "prompt.md") events-path (fs/path dir "events.jsonl")
        stderr-path (fs/path dir "stderr.log") last-path (fs/path dir "last-message.md")
        patch-path (fs/path dir "localllm-coder.patch")
        model (env "CODEX_TASK_BOARD_LOCALLLM_CODER_MODEL" "qwen4-35b-a3b")
        provider (env "CODEX_TASK_BOARD_LOCALLLM_CODER_PROVIDER" "llama.cpp")
        models-text (try (slurp (localllm-coder-models-src)) (catch Exception _ nil))
        pi-provider (if-let [config (try (json/parse-string models-text true) (catch Exception _ nil))]
                      (localllm-coder-pi-provider config provider model)
                      {:ok? false :category "pi-models-config-unreadable"})
        base-url (:base-url pi-provider)
        started-at (now-str) start-ms (System/currentTimeMillis)
        base-sync (localllm-coder-sync-base! workspace)
        ;; HEAD before the restore and pi, so the new patch is cumulative.
        base-shas (localllm-coder-base-shas workspace)
        restore (localllm-coder-restore! workspace (localllm-coder-previous-patch ticket-id run))]
    (fs/create-dirs dir)
    ;; The workspace pruner keeps this run's worktrees while they hold ignored
    ;; files (spec 閉じ込め 7): the patch and the commit do not carry them.
    (spit (str (fs/path dir localllm-coder-route-marker)) "")
    (spit (str prompt-path) (str (prompt-for action ticket-id lane workspace agent)
                                 (when (:restored-from restore)
                                   (str "\nThe uncommitted changes of the previous run " (:restored-from restore)
                                        " are already applied in the workspace. Continue from them.\n"))
                                 "\nYou are a local model. Work only inside the workspace repositories. Run relevant tests. You run in a sandbox without network (only the model endpoint) and without credentials: do not git commit, push or create PRs yourself. After you finish, the runner commits your working-tree changes, pushes them to the branch " (or (localllm-coder-branch ticket-id) "localllm-coder/<ticket>") " and creates or updates its PR (it cannot merge). Write the PR title on the first line and the PR description (Japanese: what changed and how it was tested) below it in $HOME/pr.md. $HOME and $TMPDIR (except $HOME/pr.md) are deleted after the run: keep anything worth keeping, including logs, in the workspace repositories. Do not run codex, claude, delegate.py or any other agent / cloud CLI. End with a TASK_BOARD_RESULT marker.\n"))
    (mark-run! ticket-id run :running {:action action :agent agent :lane lane :started-at started-at})
    (let [ws-check (localllm-coder-workspace-check workspace)
          readback (cond
                     (not (:ok? ws-check)) ws-check
                     (not (:ok? base-sync)) base-sync
                     (not (:ok? restore)) restore
                     (not (:ok? pi-provider)) pi-provider
                     :else
                     (try
                     (let [response @(p/process ["curl" "--fail" "--silent" "--show-error" "--max-time" "10" (str base-url "/models")] {:out :string :err :string})]
                       (if (zero? (:exit response))
                         (localllm-coder-match-model (json/parse-string (:out response) true) model)
                         {:ok? false :category "preflight-request-failed"}))
                     (catch Exception _ {:ok? false :category "preflight-request-failed"})))
          ;; BOXP-1093: pi only runs inside the sandbox; any failure to set it
          ;; up is a blocked run, never an unsandboxed one.
          home (fs/path dir "coder-home") tmp (fs/path dir "coder-tmp")
          sandbox (when (:ok? readback)
                    (try
                      (let [upstream (localllm-coder-upstream base-url)
                            sandbox-models (localllm-coder-sandbox-models models-text provider)
                            paths (do (fs/create-dirs tmp)
                                      (localllm-coder-env! dir model sandbox-models)
                                      (localllm-coder-sandbox-paths workspace home tmp))]
                        (cond (not upstream) {:ok? false :category "sandbox-llm-upstream-unknown"}
                              (not (fs/exists? localllm-coder-sandbox-path)) {:ok? false :category "sandbox-helper-missing"}
                              (not (:ok? paths)) paths
                              :else (assoc paths :upstream upstream :llm-model model
                                           :llm-path-prefix (localllm-coder-llm-path-prefix base-url))))
                      (catch Exception e {:ok? false :category (or (:category (ex-data e)) "sandbox-setup-failed")})))
          readback (if (and (:ok? readback) (not (:ok? sandbox))) sandbox readback)
          git-files (localllm-coder-git-file-snapshot workspace)
          ;; Outside the model's write rules (only coder-home of the run dir is writable).
          pid-file (fs/path dir "sandbox-pid1")
          status-file (fs/path dir "sandbox-status")
          _ (fs/delete-if-exists pid-file)
          _ (fs/delete-if-exists status-file)
          ;; BOXP-1121: wall-clock / tool-call / repeat limits (spec 「終わらない run の停止」).
          limits (localllm-coder-limits (into {} (System/getenv)))
          limit-fn (localllm-coder-limit-fn limits events-path 5000)
          execution (if (:ok? readback)
                      (let [sock-dir (fs/create-temp-dir {:prefix "llc-"})]
                        (try
                          (let [paths (keep :path (:repo-worktrees workspace))
                                cwd (if (= 1 (count paths)) (first paths) (:workspace-dir workspace))
                                child-env (assoc (localllm-coder-base-env (into {} (System/getenv)) (str home)) "TMPDIR" (str tmp))
                                proc (p/process (localllm-coder-sandbox-args (assoc sandbox :sock (str (fs/path sock-dir "llm.sock"))
                                                                                    :pid-file (str pid-file) :status-file (str status-file)
                                                                                    :fs-watch [(str dir)] :fs-limits (localllm-coder-fs-limits))
                                                                             (localllm-coder-args provider model))
                                                {:dir cwd :env child-env :in (io/file (str prompt-path))
                                                 :out (io/file (str events-path)) :err (io/file (str stderr-path))})]
                            (register-agent-process! run (:proc proc))
                            (try (await-agent! proc [events-path stderr-path (ticket-path ticket-id)] (agent-idle-timeout-seconds) nil {:limit-fn limit-fn})
                                 (finally (unregister-agent-process! run))))
                          (catch Exception e (spit (str stderr-path) (.getMessage e)) {:proc {:exit 1}})
                          (finally (try (fs/delete-tree sock-dir) (catch Exception _ nil)))))
                      {:proc {:exit 1}})
          ;; Every process of the model has ended before the runner touches the
          ;; worktree, pr.md or git again; otherwise nothing is read or published.
          sandbox-empty (localllm-coder-await-sandbox-empty! pid-file)
          fs-stop (when (:ok? sandbox-empty) (localllm-coder-sandbox-status status-file))
          ;; Put back a `.git` file pi changed before any git runs outside the sandbox.
          tampered (if (:ok? sandbox-empty)
                     (localllm-coder-git-file-restore! workspace git-files dir)
                     [(:category sandbox-empty)])
          tamper-kept? (not-any? #(str/starts-with? (str %) "preserve-failed:") tampered)
          exit (get-in execution [:proc :exit])
          parsed (localllm-coder-events (localllm-coder-tail-lines events-path 4194304))
          ;; Logs stay bounded even when the sandbox could not be confirmed empty:
          ;; later readers (provider limit detection) stream them line by line.
          _ (doseq [f [events-path stderr-path]] (localllm-coder-truncate-file! f 1048576))
          fallback? (or (empty? (:models-seen parsed))
                        (boolean (some #(not= model %) (:models-seen parsed))))
          ;; BOXP-1093 spec 閉じ込め 6 (後処理): once the sandbox is empty, pr.md is
          ;; read, moved to the run dir (pr-draft.md, spec 閉じ込め 7: the draft is
          ;; not lost when the publish stops or fails), home / tmp deleted and its
          ;; logs cut to 1 MiB. The worktrees stay as the model left them.
          pr-md (when (and (:ok? sandbox-empty) (not fs-stop)) (localllm-coder-read-pr-md (fs/path home "pr.md")))
          {pr-draft-kept? :kept? home-kept? :home-kept?} (when (:ok? sandbox-empty) (localllm-coder-clean-home! home tmp dir))
          ;; No patch when the restore failed, so the next run still picks the
          ;; earlier complete patch instead of this run's partial state.
          ;; spec 閉じ込め 7: bounded children write the patch; the room for it and
          ;; for the commit was reserved before the start, so nothing is measured
          ;; or thrown away here. A failure keeps the worktree as it is.
          patch (when (and (:ok? restore) (:ok? sandbox-empty) (not fs-stop) tamper-kept?)
                  (try (localllm-coder-diff! workspace base-shas patch-path)
                       (catch Exception e {:ok? false :category "patch-failed" :detail (sanitize-blocker-reason (.getMessage e))})))
          post-stop (when (and patch (not (:ok? patch))) (select-keys patch [:category :detail :repo]))
          diff-stat (when (:ok? patch) (:diff-stat patch))
          ;; A planned shutdown that raced the limit stays a shutdown (resumed
          ;; later), also when its flag was raised after the limit stop.
          stop-verdict (when (:limit-stop execution) (localllm-coder-sandbox-stop-verdict status-file))
          ;; The namespace ended on its own before the TERM reached it (the
          ;; helper was still finishing): the model's own exit decides.
          limit-stop (some-> (localllm-coder-effective-limit-stop (:limit-stop execution)
                                                                  (or (:shutdown? execution) @shutdown-requested?)
                                                                  stop-verdict)
                             (assoc :tool-calls (get-in @(:state (meta limit-fn)) [:scan :calls])))
          limit-outcome (when limit-stop
                          (localllm-coder-limit-outcome
                           {:stop-category (localllm-coder-limit-stop-category
                                            {:sandbox-empty sandbox-empty :fs-stop fs-stop
                                             :status-ok? (= :stopped stop-verdict)
                                             :signal-failed? (:signal-failed? limit-stop)
                                             :post-stop post-stop :tampered tampered :patch patch})
                            :fallback? fallback?
                            :diff-stat (when (some (fn [{:keys [base head dirty? committed?]}] (or committed? dirty? (not= base head))) diff-stat) diff-stat)
                            :pr-md pr-md}))
          result (cond limit-outcome (:result limit-outcome)
                       (or (seq tampered) fs-stop post-stop) "blocked"
                       :else (localllm-coder-result exit (result-marker (:last-message parsed)) fallback?))
          ;; The runner stopped it on purpose: not a process failure (no 1h retry).
          process-exit exit
          exit (if limit-stop 0 exit)
          ;; BOXP-1093: the runner, not pi, commits / pushes / opens the PR.
          publish (when (and (= "owner-acceptance" result) diff-stat (not (:shutdown? execution))
                             (not (and limit-stop @shutdown-requested?))
                             (localllm-coder-publish-enabled?))
                    (try (localllm-coder-publish-as-owner!
                          ticket-id lock
                          (let [publish #(localllm-coder-publish! localllm-coder-sh
                                                                  {:ticket-id ticket-id :model model :workspace workspace :base-sync base-sync
                                                                   :diff-stat diff-stat :run-dir dir :pr-md pr-md})]
                            (if limit-stop
                              #(localllm-coder-limit-publish-unless-shutdown! publish)
                              publish)))
                         (catch Exception e [{:repo "*" :ok? false :category "publish-failed"
                                              :detail (sanitize-blocker-reason (.getMessage e))}])))
          ;; Model-supplied PR URLs never stand in for the runner's own.
          limit-text (when limit-stop
                       (localllm-coder-limit-message limit-stop limit-outcome (keep :path (:repo-worktrees workspace)) (str patch-path)))
          last-message (cond
                         (and limit-stop (= "owner-acceptance" result))
                         (localllm-coder-publish-message limit-text publish (str patch-path))
                         limit-stop limit-text
                         (not (:ok? sandbox-empty))
                         (str (:last-message parsed) "\n" (:category sandbox-empty)
                              ": 閉じ込めのプロセスが終わったことを確認できないため、worktree の読取・patch 作成・公開をしません。\n")
                         fs-stop
                         (str (:last-message parsed) "\n" (:category fs-stop) ": " (:detail fs-stop)
                              "\n共有ボリュームの容量予算を超えた（または余裕が無い）ため閉じ込めを止め、patch 作成・公開をしません。worktree はそのまま残します: "
                              (str/join ", " (keep :path (:repo-worktrees workspace))) "\n")
                         post-stop
                         (str (:last-message parsed) "\n" (:category post-stop) ": " (:repo post-stop) " " (:detail post-stop)
                              "\npatch を上限内で作れなかったため、公開せず worktree をそのまま残します: "
                              (str/join ", " (keep :path (:repo-worktrees workspace))) "\n")
                         (seq tampered)
                         (str (:last-message parsed) "\nworktree-git-tampered: " (str/join ", " tampered)
                              " の .git が書き換えられたため、置かれていたものを " (str (fs/path dir "tampered-git"))
                              " へ移して保全し（移せなかったものは worktree に残し patch も作りません）、公開しません。\n")
                         (= "owner-acceptance" result)
                         (localllm-coder-publish-message (:last-message parsed) publish (str patch-path))
                         :else (:last-message parsed))
          finished-at (now-str)
          evidence {:model model :provider provider :base-url base-url :router-readback readback :base-sync base-sync :restore restore
                    :models-seen (:models-seen parsed) :fallback? fallback? :started-at started-at
                    :finished-at finished-at :elapsed-ms (- (System/currentTimeMillis) start-ms)
                    :exit exit :process-exit process-exit :limits limits :limit-stop limit-stop :limit-outcome limit-outcome
                    :idle-timeout? (boolean (:idle-timeout? execution)) :diff-stat diff-stat :pr-draft-kept? (boolean pr-draft-kept?) :home-kept? (boolean home-kept?)
                    :sandbox (select-keys sandbox [:ok? :category :upstream]) :sandbox-empty sandbox-empty :fs-stop fs-stop :post-stop post-stop :patch-bytes (:bytes patch)
                    :tampered tampered :publish publish
                    :patch-path (str patch-path) :result result}]
      (spit (str last-path) last-message)
      (spit (str (fs/path dir "localllm-coder.edn")) (pr-str evidence))
      ;; BOXP-1110: before the finished line, the lane move and the event. A
      ;; planned shutdown publishes nothing and is resumed, so it records nothing.
      (when limit-stop
        (try (when-not (call-as-lock-owner! ticket-id lock
                                            #(append-note-once! ticket-id (str "上限停止 run=" run ":")
                                                                (localllm-coder-limit-note run limit-stop limit-outcome)))
               (log! (str "run " run " for " ticket-id ": limit stop note skipped, the ticket lock is no longer this run's")))
             (catch Exception e
               (log! (str "run " run " for " ticket-id ": limit stop note failed: " (sanitize-blocker-reason (.getMessage e)))))))
      (when-not (:shutdown? execution)
        (try (let [recorded (record-localllm-coder-review-pr!
                             ticket-id lock run
                             (localllm-coder-review-pr-note run result publish (localllm-coder-publish-enabled?)))]
               (when (= :lock-lost recorded)
                 (log! (str "run " run " for " ticket-id ": review PR record skipped, the ticket lock is no longer this run's"))))
             (catch Exception e
               (log! (str "run " run " for " ticket-id ": review PR record failed: " (sanitize-blocker-reason (.getMessage e)))))))
      (if (:shutdown? execution)
        (mark-run! ticket-id run :interrupted {:action action :agent agent :lane lane :reason "planned workspace shutdown"
                                                :shutdown {:owner-id (owner-id) :instance-id runner-instance-id :agent-exit-code exit :agent-stopped-at finished-at}})
        (mark-run! ticket-id run (if (= "blocked" result) :failed :succeeded)
                   {:action action :agent agent :lane lane :exit-code exit :idle-timeout? (:idle-timeout? execution)
                    :result result :finished-at finished-at
                    :limit-stop (:kind limit-stop)
                    :category (or (:category readback) (when (and limit-stop (= "blocked" result)) (str "localllm-coder-limit-" (:kind limit-stop)))
                                  (when-not (:ok? sandbox-empty) (:category sandbox-empty)) (:category fs-stop) (:category post-stop)
                                  (when (seq tampered) "worktree-git-tampered"))}))
      {:exit exit :result result :run-id run :dir (str dir) :last-message last-message
       :idle-timeout? (boolean (:idle-timeout? execution)) :shutdown? (boolean (:shutdown? execution))})))

;; ---------------------------------------------------------------------------
;; localllm document-update route (BOXP-277)
;;
;; No CLI agent, no shell, no vault-wide write. The module reads the declared
;; targets, asks the local model for a structured change proposal and applies it
;; only after runner-side validation. The run always ends in Review (changes
;; applied, human verifies) or Blocked (nothing applied, concrete reason). The
;; synthetic last message carries the regular markers so the existing review
;; gate / final-status / Notes path is reused unchanged.
;; ---------------------------------------------------------------------------

(declare sanitize-blocker-reason)

;; BOXP-306: a localllm write is reflected in the note directly (no review
;; marker, no accept step, no operator rollback). Notes point at the audit only;
;; the owner reverts through Obsidian's own history when needed.
(def localllm-revert-hint "戻す場合は Obsidian の履歴機能で（runner の専用 rollback はありません）")

(defn localllm-research-note
  "Staged-research summary for Notes (adapter v4): how the evidence was
  collected, so a reviewer can judge the search effort and coverage."
  [result]
  (when-let [r (:research result)]
    (str "; 調査: corpus " (:corpus-notes r) " ノート/" (:corpus-chars r) " 字, "
         (:rounds r) " 回 (search " (:searches r) ", list " (:lists r 0) ", read " (:reads r) "), 根拠 " (:evidence-chars r) " 字"
         (when (pos? (:corpus-redacted-lines r 0)) (str ", 秘匿行の除去 " (:corpus-redacted-lines r) " 行"))
         (when-let [stop (:stop r)] (when (not= :finish stop) (str ", 打ち切り=" (name stop))))
         (when (seq (:read-paths r)) (str "; 読んだ資料: " (str/join ", " (map #(str "[[" (str/replace % #"\.md$" "") "]]") (:read-paths r))))))))

(defn localllm-prior-applied?
  "An earlier localllm run of this ticket applied a change that now waits for
  the Owner. Matches both the current note and the pre-BOXP-395 wording."
  [ticket-text]
  (boolean (re-find #"localllm docs run \S+ .*(?:本人確認待ち|Review )で停止しました" (or ticket-text ""))))

(defn localllm-review-note [ticket-id run-id result]
  (let [applied (:applied result)
        usage (:usage result)
        propose? (= "propose" (:mode result))
        create? (= "create" (:mode result))
        amend? (= "amend" (:mode result))
        p (:propose result)
        c (:create result)
        a (:amend result)]
    (str "localllm docs run " run-id
         (cond
           ;; Amend mode (BOXP-296 / BOXP-306): additions / edits inside the
           ;; canon notes a confirmed groom plan named, saved as plain Markdown.
           ;; Facts / conflicts / questions stay in the run directory report.
           amend?
           (str " が groom 計画の対象ノートへ追記・編集を " (:changes a 0) " 件適用し 本人確認待ちで停止しました（通常の本文として直接反映。内容は Obsidian で確認し、" localllm-revert-hint "。Done にはしません）。"
                " 操作: " (str/join ", " (map (fn [[op n]] (str op "×" n)) (:ops a)))
                "、参照した既存設定 " (:facts a 0) " 件、矛盾・要確認 " (+ (:conflicts a 0) (:auto-conflicts a 0)) " 件（うち自動検査 " (:auto-conflicts a 0) " 件）、質問 " (:questions a 0) " 件"
                (when (pos? (:facts-dropped a 0)) (str "、出典不明で除外した既存設定 " (:facts-dropped a 0) " 件"))
                (when (pos? (:links-dropped a 0)) (str "、未解決の wikilink を平文化 " (:links-dropped a 0) " 件"))
                (when (:report-path result) (str "; report: " (:report-path result)))
                ".")
           ;; Create mode (BOXP-282): one new unapproved note under the
           ;; proposal root (or the ticket's own earlier note, body replaced).
           ;; The model's name / text never reach Notes; the path (ASCII slug)
           ;; is the only model-chosen token here.
           create?
           (str " が新規" (case (:kind c) "monster" "魔物" "setting" "" "キャラクター") "設定の"
                (if (:canon? c) "ノート（groom 計画で確認した設定フォルダ内）を " "提案ノートを ")
                (if (= "replace-note" (:op c)) "改稿（置換）" "作成")
                (if (:canon? c)
                  (str " し 本人確認待ちで停止しました（既存のノートは変更していません。通常のノートとして保存。内容は Obsidian で確認し、" localllm-revert-hint "。Done にはしません）。")
                  " し 本人確認待ちで停止しました（既存の設定ノートは変更していません。未承認の案で、採用は人が判断し正式フォルダへ移してください。Done にはしません）。")
                " 参照した既存設定 " (:facts c 0) " 件、矛盾・要確認 " (+ (:conflicts c 0) (:auto-conflicts c 0) (:near-names c 0)) " 件（うち自動検査 " (+ (:auto-conflicts c 0) (:near-names c 0)) " 件、名前が近い既存ノート " (:near-names c 0) " 件）、質問 " (:questions c 0) " 件"
                (when (pos? (:facts-dropped c 0)) (str "、出典不明で除外した既存設定 " (:facts-dropped c 0) " 件"))
                (when (pos? (:links-dropped c 0)) (str "、未解決の wikilink を平文化 " (:links-dropped c 0) " 件"))
                ".")
           propose?
           ;; Propose mode never touches the canon: one clearly marked section
           ;; was added or replaced, adoption is the reviewer's decision.
           (str " が『提案（未承認）" ticket-id "』節を " (if (= "replace-section" (:op p)) "改稿（置換）" "追加")
                " し 本人確認待ちで停止しました（canon 本文は変更していません。採用は人が判断し、採用時は本文へ反映して節を削除してください。Done にはしません）。"
                " 参照した既存設定 " (:facts p 0) " 件、矛盾・要確認 " (+ (:conflicts p 0) (:auto-conflicts p 0)) " 件（うち自動検査 " (:auto-conflicts p 0) " 件）、質問 " (:questions p 0) " 件"
                (when (pos? (:facts-dropped p 0)) (str "、出典不明で除外した既存設定 " (:facts-dropped p 0) " 件"))
                (when (pos? (:links-dropped p 0)) (str "、未解決の wikilink を平文化 " (:links-dropped p 0) " 件"))
                ".")
           :else
           (str " が " (count applied) " ファイルを更新し 本人確認待ちで停止しました（Done にはしません）。"))
         " 対象: " (str/join ", " (map #(str "[[" (str/replace (:path %) #"\.md$" "") "]]" (when (:created? %) "（新規）")) applied))
         "; 操作: " (str/join ", " (map (fn [a] (str/join "/" (map :op (:ops a)))) applied))
         (when (seq (:sources result)) (str "; 出典: " (str/join ", " (map #(str "[[" (str/replace (str %) #"\.md$" "") "]]") (:sources result)))))
         (localllm-research-note result)
         "; model=" (:model result "localllm")
         (when usage (str "; tokens prompt=" (:prompt_tokens usage) " completion=" (:completion_tokens usage)))
         (when-let [ms (:llm-elapsed-ms result)] (str "; llm " (quot ms 1000) "s"))
         ;; The model's free-text summary may restate note content, so it stays
         ;; in the audit file (same run directory) rather than in Notes.
         (when (seq (:summary result)) "; 要確認事項: audit の :summary を参照")
         "; audit: " (:audit-path result))))

(defn localllm-stop-note [ticket-id run-id result]
  (str "localllm docs run " run-id " は変更を適用せず停止しました（cloud への切替はしません）。"
       " category=" (:category result "unknown")
       "; 理由: " (sanitize-blocker-reason (:reason result))
       (localllm-research-note result)
       (when-let [u (:usage result)] (str "; tokens prompt=" (:prompt_tokens u) " completion=" (:completion_tokens u)))
       "; audit: " (:audit-path result (str (run-dir ticket-id run-id) "/localllm-audit.edn"))))

(defn localllm-last-message [run-id result]
  (let [review? (= :review (:status result))]
    (str "localllm docs-edit run " run-id "\n"
         "status: " (name (:status result :blocked)) "\n"
         "category: " (:category result) "\n"
         (when (:reason result) (str "reason: " (sanitize-blocker-reason (:reason result)) "\n"))
         (when (seq (:applied result)) (str "applied: " (str/join ", " (map :path (:applied result))) "\n"))
         "TASK_BOARD_REVIEW_PR: none\n"
         "TASK_BOARD_RESULT: " (if review? "continue" "blocked") "\n")))

(defn run-localllm-docs! [ticket-id action lane origin-lane agent lock]
  (let [run (:run-id lock)
        dir (run-dir ticket-id run)
        last-message-path (fs/path dir "last-message.md")]
    (fs/create-dirs dir)
    (mark-run! ticket-id run :running {:action action :agent agent :lane lane :started-at (now-str)})
    (let [{ticket-text :text frontmatter :frontmatter} (read-ticket ticket-id)
          result (if @localllm-docs-module-loaded?
                   (try
                     ((resolve 'localllm-docs/run-docs-edit!)
                      {:vault (vault)
                       :ticket-id ticket-id
                       :run-dir (str dir)
                       :ticket-text ticket-text
                       :frontmatter frontmatter
                       :action (if (or (= "Review" origin-lane)
                                     ;; BOXP-395: revising an applied result now
                                     ;; restarts from the Blocked (owner-acceptance)
                                     ;; card or from Ready.
                                     (and (#{"Blocked" "Ready"} origin-lane)
                                          (localllm-prior-applied? ticket-text)))
                                 :revise
                                 :edit)
                       :stop-requested? (fn [] @shutdown-requested?)
                       ;; The document write is deferred into process-card!'s
                       ;; lifecycle commit (under the shutdown monitor, together
                       ;; with Notes / lane), so a TERM can never leave a note
                       ;; updated with the card still In Progress.
                       :defer-commit? true
                       :lock-path (str (fs/path (root) "locks" "localllm-docs-write.lock"))
                       :log-fn log!})
                     (catch Exception e
                       {:status :blocked :category "localllm-runner-error"
                        :reason (str "runner 内部エラー: " (sanitize-blocker-reason (.getMessage e)))}))
                   {:status :blocked :category "localllm-module-unavailable"
                    :reason "localllm_docs.bb を読み込めないため実行しません"})
          shutdown? (boolean (:shutdown? result))
          staged? (= :staged (:status result))
          ;; Writes the final Notes entry and run summary for a committed
          ;; (or never-staged) result. Returns the result string.
          record-final! (fn [result]
                          (let [review? (= :review (:status result))]
                            ;; Specific, sanitized reason first; the generic blocked audit note
                            ;; written by block-ticket! follows it.
                            (append-note! ticket-id (if review?
                                                      (localllm-review-note ticket-id run result)
                                                      (localllm-stop-note ticket-id run result)))
                            (mark-run! ticket-id run :succeeded
                                       {:action action :agent agent :lane lane :exit-code 0
                                        :result (if review? "owner-acceptance" "blocked")
                                        :localllm (select-keys result [:category :model :usage :llm-elapsed-ms :applied :mode :propose :create])
                                        :finished-at (now-str)})
                            (if review? "owner-acceptance" "blocked")))
          ;; A staged result is reported as the intended owner-acceptance until the
          ;; deferred commit decides; its last-message is rewritten then.
          message (localllm-last-message run (if staged? (assoc result :status :review) result))]
      (spit (str last-message-path) message)
      (cond
        shutdown?
        (mark-run! ticket-id run :interrupted
                   {:action action :agent agent :lane lane
                    :reason "planned workspace shutdown"
                    :shutdown {:owner-id (owner-id) :instance-id runner-instance-id :agent-stopped-at (now-str)}})

        ;; Blocked results are not finalized here either: Notes and the run
        ;; summary are written by the deferred commit below, inside the
        ;; lifecycle commit, so a TERM between here and that boundary leaves
        ;; nothing final (card In Progress, lock kept, no "stopped" note).
        :else
        (mark-run! ticket-id run :running
                   {:action action :agent agent :lane lane :started-at (now-str)
                    :localllm (select-keys result [:category :model :usage :llm-elapsed-ms :staged-paths :mode])
                    :decided-at (now-str)}))
      (cond-> {:exit 0
               :result (if (or staged? (= :review (:status result))) "owner-acceptance" "blocked")
               :run-id run
               :dir (str dir)
               :last-message message
               :idle-timeout? false
               :shutdown? shutdown?}
        (not shutdown?) (assoc :deferred-commit!
                               ;; `on-applied!` runs right after the notes were
                               ;; written and before any Notes / summary write,
                               ;; so the caller can roll back even when those
                               ;; later writes throw.
                               (fn [& [on-applied!]]
                                 (let [final (if staged? ((:commit! result)) result)
                                       applied? (boolean (seq (:applied final)))
                                       _ (when (and applied? on-applied!) (on-applied!))
                                       ;; The acceptance note below is the first
                                       ;; user-visible claim that the document
                                       ;; was updated. Journal the transition
                                       ;; before it, so a crash between this
                                       ;; note and the lane move is completed by
                                       ;; `recover-localllm-write!` instead of
                                       ;; rolled back under a note that says
                                       ;; the opposite (codex review).
                                       _ (when (and applied? (= :review (:status final)))
                                           (record-localllm-commit! ticket-id run :committing "blocked"))
                                       message (localllm-last-message run final)]
                                   (spit (str last-message-path) message)
                                   (when (= "true" (System/getenv "CODEX_TASK_BOARD_TEST_EXIT_AFTER_LOCALLLM_REVIEW_NOTE"))
                                     ;; Deterministic black-box crash hook (unset in
                                     ;; deployment): die right after the acceptance note.
                                     (record-final! final)
                                     (System/exit 137))
                                   {:result (record-final! final) :last-message message
                                    :applied? applied?})))))))

;; ---------------------------------------------------------------------------
;; localllm Backlog groom (BOXP-290)
;;
;; Runner-side, deterministic: `localllm-docs/groom-ticket` decides the purpose
;; from the frontmatter or the request wording, validates the corpus the run
;; would use, and renders Acceptance Criteria / Context / Plan items plus the
;; frontmatter values to pin. No model call, no document write, no external
;; action. The ticket edit happens inside the lifecycle commit, and the card
;; ends in Ready + assignee boxp (the owner approves by setting the assignee
;; back to localllm) or Blocked with one concrete question.
;; ---------------------------------------------------------------------------

(defn ticket-section-range
  "[start end) of the body lines of `heading` (exact `## ...` line) in a
  ticket: start is the line after the heading, end the next `## ` heading or
  the end of the file. nil when the heading is absent."
  [lines heading]
  (when-let [idx (first (keep-indexed (fn [i l] (when (= heading (str/trim l)) i)) lines))]
    (let [end (or (first (keep-indexed (fn [i l] (when (and (> i idx) (re-matches #"##\s+.*" l)) i)) lines))
                  (count lines))]
      [(inc idx) end])))

(defn merge-section-items
  "Ticket lines with `items` placed in the section `heading`: a section whose
  body is only template placeholders is replaced, a filled section keeps its
  content and gets the items appended; a missing section is added before
  `## Notes` (or at the end)."
  [lines heading items]
  (let [lines (vec lines)
        block (vec (concat [""] items [""]))]
    (if-let [[start end] (ticket-section-range lines heading)]
      (let [body (subvec lines start end)
            template? ((resolve 'localllm-docs/template-section?) body)
            kept (if template?
                   []
                   (vec (reverse (drop-while str/blank? (reverse body)))))]
        (vec (concat (subvec lines 0 start)
                     (if (seq kept) (concat kept [""] items [""]) block)
                     (subvec lines end))))
      (let [notes-idx (or (section-index lines "## Notes") (count lines))]
        (vec (concat (subvec lines 0 notes-idx) [heading] block (subvec lines notes-idx)))))))

(defn update-ticket-sections!
  "Write groom items into the ticket's sections ({heading [items]}), under the
  same ticket mutex / vault writer lock as the frontmatter and Notes writes."
  [ticket-id sections]
  @todo-module-loaded?
  (locking (ticket-mutex ticket-id)
    (with-vault-writer-lock
     (fn []
       ((or (resolve 'task-board-todos/with-lock) (fn [_ f] (f))) (ticket-path ticket-id)
        (fn []
       (let [path (ticket-path ticket-id)
             lines (vec (read-lines path))
             new-lines (reduce (fn [acc [heading items]] (merge-section-items acc heading items)) lines sections)]
         (when (not= lines new-lines)
           (write-lines! path new-lines)))))))))

(defn- localllm-groom-model-note
  "BOXP-296: a content-search groom calls the model; say so (and how much)."
  [result]
  (if (:model-called? result)
    (str "対象選定のためモデル " (:model result "localllm") " を呼び出しました（文書の書込・外部操作はありません）"
         (when-let [r (:research result)]
           (str "。調査: corpus " (:corpus-notes r) " ノート, " (:rounds r) " 回 (search " (:searches r) ", list " (:lists r 0) ", read " (:reads r) "), 根拠 " (:evidence-chars r) " 字"
                (when (seq (:read-paths r)) (str "; 読んだ資料: " (str/join ", " (map #(str "[[" (str/replace % #"\.md$" "") "]]") (:read-paths r)))))))
         (when-let [u (:usage result)] (str "; tokens prompt=" (:prompt_tokens u) " completion=" (:completion_tokens u)))
         (when-let [ms (:llm-elapsed-ms result)] (str "; llm " (quot ms 1000) "s")))
    "runner の決定的な整理で、モデル呼出・文書の書込・外部操作はありません"))

(defn localllm-groom-note [ticket-id run-id result]
  (str "localllm groom run " run-id " が票を整理し Ready に置きました（" (localllm-groom-model-note result) "）。"
       " " (:summary result)
       "。実行するにはこの票の assignee を localllm に戻してください（Ready のまま）。用途や対象が違えば Summary / frontmatter を直してから戻してください。"
       (when (:model-called? result)
         (str " 計画の全文: " (str (fs/path (run-dir ticket-id run-id) "localllm-groom.edn"))))))

(defn localllm-groom-stop-note [ticket-id run-id result]
  (str "localllm groom run " run-id " は票を整理できず停止しました（" (if (:model-called? result) (localllm-groom-model-note result) "モデル呼出・文書の書込なし") "）。"
       " category=" (:category result "unknown")
       "; 質問: " (sanitize-blocker-reason (:reason result))
       " — Summary か frontmatter を直し、Backlog（再整理）か Ready（実行）に置いて assignee を localllm に戻してください"
       "; record: " (str (fs/path (run-dir ticket-id run-id) "localllm-groom.edn"))))

(defn run-localllm-groom! [ticket-id action lane origin-lane agent lock]
  (let [run (:run-id lock)
        dir (run-dir ticket-id run)
        last-message-path (fs/path dir "last-message.md")]
    (fs/create-dirs dir)
    (mark-run! ticket-id run :running {:action action :agent agent :lane lane :started-at (now-str)})
    (let [{ticket-text :text frontmatter :frontmatter} (read-ticket ticket-id)
          result (if @localllm-docs-module-loaded?
                   (try
                     ((resolve 'localllm-docs/groom-ticket)
                      ((resolve 'localllm-docs/config)) (vault) ticket-id
                      frontmatter ticket-text
                      ;; BOXP-296: a content-search groom calls the model
                      ;; (bounded research + one selection call); it needs the
                      ;; run directory for audit / evidence and honours the
                      ;; shutdown request like the docs-edit route.
                      {:run-dir (str dir)
                       :stop-requested? (fn [] @shutdown-requested?)
                       :log-fn log!})
                     (catch Exception e
                       {:status :blocked :category "localllm-runner-error"
                        :reason (str "runner 内部エラー: " (sanitize-blocker-reason (.getMessage e)))}))
                   {:status :blocked :category "localllm-module-unavailable"
                    :reason "localllm_docs.bb を読み込めないため整理しません"})
          ready? (= :ready (:status result))
          shutdown? (boolean (:shutdown? result))
          record (merge {:ticket-id ticket-id :run-id run :action action :status (:status result) :origin-lane origin-lane
                         :decided-at (now-str)}
                        (select-keys result [:category :reason :mode :mode-resolution :kind :target :sources :sources-origin
                                             :corpus :required :frontmatter :summary
                                             ;; BOXP-296: the plan the owner confirms (targets / sections /
                                             ;; hashes or destination folder), the model and the research summary.
                                             :plan :model :model-resolution :model-called? :research :usage :llm-elapsed-ms]))
          message (str "localllm groom run " run "\n"
                       "status: " (if ready? "ready" "blocked") "\n"
                       (when (:category result) (str "category: " (:category result) "\n"))
                       (when (:reason result) (str "reason: " (sanitize-blocker-reason (:reason result)) "\n"))
                       "TASK_BOARD_REVIEW_PR: none\n"
                       "TASK_BOARD_RESULT: " (if ready? "continue" "blocked") "\n")]
      (write-edn-file! (fs/path dir "localllm-groom.edn") record)
      (spit (str last-message-path) message)
      (when shutdown?
        (mark-run! ticket-id run :interrupted
                   {:action action :agent agent :lane lane
                    :reason "planned workspace shutdown"
                    :shutdown {:owner-id (owner-id) :instance-id runner-instance-id :agent-stopped-at (now-str)}}))
      (cond-> {:exit 0
       :result (if ready? "ready" "blocked")
       :run-id run
       :dir (str dir)
       :last-message message
       :idle-timeout? false
       :shutdown? shutdown?}
       ;; The ticket edit (sections + pinned frontmatter) and the Notes entry
       ;; happen inside the caller's lifecycle commit, together with the lane
       ;; move, so a TERM never leaves a half-groomed card.
       (not shutdown?) (assoc :deferred-commit! (fn [& _]
                           (when ready?
                             (update-ticket-sections! ticket-id (:sections result))
                             (when (seq (:frontmatter result))
                               (update-frontmatter! ticket-id (:frontmatter result))))
                           (append-note! ticket-id (if ready?
                                                     (localllm-groom-note ticket-id run result)
                                                     (localllm-groom-stop-note ticket-id run result)))
                           (mark-run! ticket-id run :succeeded
                                      {:action action :agent agent :lane lane :exit-code 0
                                       :result (if ready? "ready" "blocked")
                                       :localllm-groom (select-keys result [:category :mode :mode-resolution :kind :target :sources-origin :required :model])
                                       :finished-at (now-str)})
                           {:result (if ready? "ready" "blocked") :last-message message :applied? false}))))))

(defn candidate-action [{:keys [lane status]} assignee]
  (cond
    ;; BOXP-883 (spec R2): a Waiting card never starts a run, whoever it is
    ;; assigned to. The wait sweep hands it back through Ready.
    (= "waiting" status) nil

    ;; localllm (BOXP-277) only updates declared vault documents and never runs
    ;; a CLI agent. Every lane with work maps to the single docs-edit action
    ;; (a legacy Review card re-runs with the latest Notes). A Backlog card gets the
    ;; deterministic runner-side groom (BOXP-290: no model call, no document
    ;; write), which ends in Ready + assignee boxp like every other groom.
    (localllm-assignee? assignee)
    (case status
      "backlog" :docs-groom
      ("ready" "in-progress" "review" "blocked") :docs-edit
      nil)

    ;; The owner/cloud writes the plan and moves this ticket to Ready.
    (= localllm-coder-assignee assignee)
    (case status
      ("ready" "in-progress") :implement
      "review" :review-fix
      "blocked" :blocked-retry
      nil)

    (supported-assignee? assignee)
    (case status
      "backlog" :groom
      "ready" :implement
      "in-progress" :implement
      "review" :review-fix
      "blocked" :blocked-retry
      nil)))

(defn intended-outcome
  "What the run itself asked for, before the PR gates are considered. `continue`
  (also a legacy `review`, or no marker) runs the gates; `owner-acceptance` is a
  localllm result already applied and waiting for the Owner, without PR gates."
  [action result exit]
  (let [result (normalize-result result)]
    (cond
      (not (zero? exit)) "blocked"
      (= :groom action) "ready"
      ;; localllm groom (BOXP-290): Ready when the ticket was
      ;; clarified, Blocked when it stopped with a question.
      (= :docs-groom action) (if (= "blocked" result) "blocked" "ready")
      (#{"done" "continue" "blocked" "owner-acceptance"} result) result
      ;; BOXP-883 (S3): a wait is a stop without PR gates, like blocked; the
      ;; blocked branch of the lifecycle commit decides Waiting or Blocked.
      (= "waiting" result) "blocked"
      :else "continue")))

(defn final-status [action result exit review-gate]
  (let [intended (intended-outcome action result exit)]
    (cond
      (and (= "continue" intended)
           (not (:ok? review-gate))
           (:retryable? review-gate)
           (not (:retry-exhausted? review-gate))
           (not (:budget-exhausted? review-gate)))
      "in-progress"

      (and (= "continue" intended) (not (:ok? review-gate)))
      "blocked"

      ;; Gates passed: approved work remains, so the card goes back to the
      ;; normal Ready scheduler with the same assignee.
      (= "continue" intended)
      "ready"

      (= "owner-acceptance" intended)
      "blocked"

      :else
      intended)))

(def owner-acceptance-contract
  (str " 理由: 成果は適用済みで内容の受入は本人にしかできない; 必要入力: 内容確認と採否; 解消責任者: boxp;"
       " 解除後: 問題なければ Done へ、改稿は Notes へ指示して担当を戻す。"))

(defn continuation-budget-path []
  (fs/path (root) "continuation-budget.edn"))

(defn continuation-limit []
  (env-long "CODEX_TASK_BOARD_CONTINUATION_LIMIT" "8"))

(declare clear-continuation-state!)
(defn clear-continuation-budget!
  "Done and the Owner's blocked-retry: the fixed-limit count and the progress
  counts (BOXP-1200) of the ticket start again."
  [ticket-id]
  (with-gate-failure-budget-lock
   (fn []
     (let [budget (read-edn-file (continuation-budget-path) {})]
       (when (contains? budget ticket-id)
         (write-edn-file! (continuation-budget-path) (dissoc budget ticket-id))))
     (try (clear-continuation-state! ticket-id)
          (catch Exception e (log! (str "continuation state clear failed for " ticket-id ": " (.getMessage e))))))))

;; BOXP-1200: continuation policy (vault spec
;; Projects/task-board-continuation-policy/spec.md). `count` keeps the fixed
;; limit above; `observe` keeps it and records the new counts; `progress`
;; replaces it with the progress / stagnation rule: no-progress and probe
;; streaks, runs without an external check, a stagnation gate before any Owner
;; stop, and the existing stagnation review as the way to reset the counts.
(def continuation-policies #{"count" "observe" "progress"})

(defn continuation-policy []
  (let [v (str/lower-case (str/trim (or (System/getenv "CODEX_TASK_BOARD_CONTINUATION_POLICY") "")))]
    (if (contains? continuation-policies v) v "count")))

(defn continuation-config
  "Thresholds (spec 6). A value that is not a positive integer uses the default."
  []
  (let [pos (fn [k d] (let [n (try (Long/parseLong (str/trim (str (env k (str d))))) (catch Exception _ nil))]
                        (if (and n (pos? n)) n d)))]
    {:stall (pos "CODEX_TASK_BOARD_STALL_GATE_AT" 3)
     :probe (pos "CODEX_TASK_BOARD_PROBE_GATE_AT" 5)
     :unverified (pos "CODEX_TASK_BOARD_UNVERIFIED_GATE_AT" 16)
     :note-every (pos "CODEX_TASK_BOARD_CONTINUATION_NOTE_EVERY" 8)
     :max-reviews 2
     :max-misses 2
     :recent 8}))

(def continuation-stage-order ["作成" "検証" "配備" "本人受入"])

(defn- progress-field [line k]
  (some-> (re-find (re-pattern (str "(?:^|;)\\s*" k "\\s*[=＝]([^;]*)")) line) second str/trim))

(defn- normalize-progress-text [s]
  (str/replace (str/trim (or s "")) #"\s+" " "))

(defn progress-class
  "Spec 4: classify one progress line against the ticket's recent
  [進展 根拠] pairs. Returns {:class :progress|:probe|:none, :reason, :pair, :stage}."
  [line recent]
  (if (str/blank? line)
    {:class :none :reason :missing}
    (let [kind (progress-field line "区分")
          prog (normalize-progress-text (progress-field line "進展"))
          basis (normalize-progress-text (progress-field line "根拠"))
          stage (let [s (progress-field line "段階")] (when (some #{s} continuation-stage-order) s))
          pair [prog basis]
          base {:pair pair :stage stage}]
      (merge base
             (cond
               (and (or (seq prog) (seq basis)) (some #{pair} recent)) {:class :none :reason :same}
               (= "進展なし" kind) {:class :none :reason :no-progress}
               (and (= "進展" kind) (seq prog) (seq basis)) {:class :progress :reason :progress}
               :else {:class :probe :reason :probe})))))

(def continuation-zero {:hard 0 :soft 0 :unverified 0 :reviews 0 :total 0 :gate nil})

(defn continuation-owner-reset
  "Spec 5 (Owner input): every count and the gate are cleared and a new
  section starts. Decided reviews stay decided."
  [state]
  (-> (merge state continuation-zero)
      (dissoc :max-stage :last-run-id :last-result :todo-hold :todo-done)))

(defn continuation-gate-condition [{:keys [hard soft unverified]} cfg]
  (cond (>= hard (:stall cfg)) [:hard hard]
        (>= (+ hard soft) (:probe cfg)) [:probe (+ hard soft)]
        (>= unverified (:unverified cfg)) [:unverified unverified]))

(defn continuation-step
  "Spec 6, steps 1-8, for one continuation run. Pure.
  facts: {:run-id, :class (:progress|:probe|:none), :external? bool, :dep? bool,
          :receipt review-id-or-nil, :review-hold? bool, :review-ticket? bool,
          :review-unknown? bool}. :review-unknown? (the scan failed) keeps a
  review ticket from stopping: spec 8 never makes a Blocked of an unknown.
  Returns {:state, :outcome (:continue|:gate-opened|:stop), :reason, :milestone?, :review}."
  [state facts cfg]
  (let [state (merge continuation-zero state)]
    (if (and (:run-id facts) (= (:run-id facts) (:last-run-id state)))
      (assoc (:last-result state) :state state)
      (let [{:keys [class external? dep? receipt review-hold? review-ticket? review-unknown?]} facts
            s (update state :total inc)
            s (case class
                :progress (assoc s :hard 0 :soft 0)
                :probe (update s :soft inc)
                (update s :hard inc))
            s (if (or external? dep?) (assoc s :unverified 0) (update s :unverified inc))
            s (cond-> s dep? (-> (assoc :reviews 0) (dissoc :max-stage)))
            decided? (and receipt (contains? (:decided-reviews s) receipt))
            review (when (and receipt (not decided?))
                     (if (< (:reviews s) (:max-reviews cfg))
                       {:id receipt :applied? true}
                       {:id receipt :applied? false :reason :review-limit}))
            s (cond-> s
                review (assoc-in [:decided-reviews receipt] (dissoc review :id))
                (:applied? review) (-> (assoc :hard 0 :soft 0 :unverified 0 :gate nil) (update :reviews inc)))
            cond* (continuation-gate-condition s cfg)
            [s outcome] (cond
                          (and cond* review-ticket? review-unknown?) [s :continue]
                          (and cond* review-ticket?) [s :stop]
                          (and (:gate s) (not cond*)) [(assoc s :gate nil) :continue]
                          (and (:gate s) review-hold?) [s :continue]
                          (:gate s) (let [m (inc (get-in s [:gate :misses] 0))]
                                      (if (>= m (:max-misses cfg))
                                        [(assoc-in s [:gate :misses] m) :stop]
                                        [(assoc-in s [:gate :misses] m) :continue]))
                          (and cond* (>= (:reviews s) (:max-reviews cfg))) [s :stop]
                          cond* [(assoc s :gate {:misses 0 :reason (first cond*)}) :gate-opened]
                          :else [s :continue])
            result {:outcome outcome
                    :reason (when cond* cond*)
                    :milestone? (zero? (mod (:total s) (:note-every cfg)))
                    :review review}
            s (assoc s :last-run-id (:run-id facts) :last-result result)]
        (assoc result :state s)))))

(defn continuation-observe
  "Spec 5: which external checks the runner saw for this run, compared with
  what the ticket's state remembers. Pure. raw: {:heads #{\"url@sha\"}
  :merged #{url} :stage str :todo-done n}. Returns {:kinds [...] :state s}."
  [state {:keys [heads merged stage todo-done]}]
  (let [state (or state {})
        new-heads (remove (set (:heads state)) heads)
        new-merged (remove (set (:merged state)) merged)
        rank (fn [s] (when s (.indexOf ^java.util.List continuation-stage-order s)))
        stage-up? (and stage (:max-stage state) (> (rank stage) (rank (:max-stage state))))
        todo-up? (and (number? todo-done) (number? (:todo-done state)) (> todo-done (:todo-done state)))
        kinds (cond-> []
                (seq new-heads) (conj :pr-head)
                (seq new-merged) (conj :pr-merged)
                stage-up? (conj :stage)
                todo-up? (conj :todo))]
    {:kinds kinds
     :state (cond-> (assoc state
                           ;; spec 5 / 16: every earlier record of the ticket, not cut by count
                           :heads (vec (distinct (concat (:heads state) heads)))
                           :merged (vec (distinct (concat (:merged state) merged))))
              (and stage (or (nil? (:max-stage state)) (> (rank stage) (rank (:max-stage state))))) (assoc :max-stage stage)
              (number? todo-done) (assoc :todo-done todo-done))}))

(defn continuation-state-path []
  (fs/path (root) "continuation-state.edn"))

(defn- write-edn-atomically! [path value]
  (fs/create-dirs (fs/parent path))
  (let [tmp (fs/path (fs/parent path) (str "." (fs/file-name path) "." (random-uuid) ".tmp"))]
    (spit (str tmp) (str (pr-str value) "\n"))
    (fs/move tmp path {:replace-existing true :atomic-move true})))

(defn- continuation-summary-of [state]
  (select-keys state [:hard :soft :unverified :reviews :gate :total :last-external]))

(defn continuation-restore
  "Spec 12: the counts of a ticket missing from the state file come from its
  latest summary.edn (`:review-gate :continuation`), otherwise zero. The
  duplicate checks are rebuilt from every summary of a continuation run under
  observe / progress (one with `:review-gate :continuation`), oldest first:
  the reviews decided there (spec 8: never decided twice), the PR heads and
  merges the gate checked (spec 5: not a new external check again) and the
  last progress pairs (spec 4: the same text stays the same). Only those
  summaries are read, so nothing is remembered that the state file would not
  have held. What cannot be rebuilt (the highest stage, the TODO count, the
  last run id) is left out: a missing value only makes a gate come earlier."
  [ticket-id]
  (try
    (let [dir (fs/path (root) "runs" ticket-id)
          cfg (continuation-config)
          sums (when (fs/exists? dir)
                 (->> (fs/list-dir dir)
                      (map #(fs/path % "summary.edn"))
                      (filter fs/exists?)
                      (sort-by #(fs/file-time->millis (fs/last-modified-time %)))
                      (keep #(try (let [m (read-edn-file % nil)]
                                    (when (map? (get-in m [:review-gate :continuation])) m))
                                  (catch Exception _ nil)))
                      vec))]
      (if-let [latest (peek sums)]
        (let [heads (mapcat (fn [m] (map (fn [[u h]] (str u "@" h)) (get-in m [:review-gate :checked-pr-heads]))) sums)
              merged (mapcat #(get-in % [:review-gate :merged-pr-urls]) sums)
              decided (into {} (keep (fn [m] (when-let [{:keys [id] :as r} (get-in m [:review-gate :continuation :review])]
                                               (when id [id (dissoc r :id)])))
                                     sums))
              recent (keep (fn [m] (when (string? (:progress m))
                                     (let [{:keys [pair]} (progress-class (:progress m) [])]
                                       ;; spec 4 / 16: a record with both fields empty is still one of the last 8
                                       pair)))
                           sums)]
          (cond-> (select-keys (get-in latest [:review-gate :continuation]) [:hard :soft :unverified :reviews :gate :total])
            (seq heads) (assoc :heads (vec (distinct heads)))
            (seq merged) (assoc :merged (vec (distinct merged)))
            (seq decided) (assoc :decided-reviews decided)
            (seq recent) (assoc :recent (vec (take-last (:recent cfg) recent)))))
        {}))
    (catch Exception _ {})))

(defn read-continuation-state
  "The whole state file. An unreadable file is kept under another name and
  logged; its tickets are restored one by one from their summaries (spec 12)."
  []
  (let [path (continuation-state-path)]
    (if-not (fs/exists? path)
      {}
      (try (let [v (edn/read-string (slurp (str path)))] (if (map? v) v (throw (ex-info "not a map" {}))))
           (catch Exception e
             (let [kept (fs/path (fs/parent path) (str "continuation-state.edn.unreadable-" (System/currentTimeMillis)))]
               (try (fs/move path kept) (catch Exception _ nil))
               (log! (str "continuation state unreadable, kept as " (fs/file-name kept) ": " (.getMessage e)))
               (try (record-ai-ops-event! "-" "-" "-" :continuation "continuation_state_unreadable" {:event_type "continuation.state_unreadable"})
                    (catch Throwable _ nil))
               {}))))))

(defn- ticket-continuation-state [all ticket-id]
  (or (get all ticket-id) (continuation-restore ticket-id)))

(defn update-continuation-state!
  "Apply f to one ticket's state under the budget lock; returns f's result.
  f gets the current state and returns {:state new :value v}."
  [ticket-id f]
  (with-gate-failure-budget-lock
   (fn []
     (let [all (read-continuation-state)
           {:keys [state value]} (f (ticket-continuation-state all ticket-id))]
       (write-edn-atomically! (continuation-state-path) (assoc all ticket-id state))
       value))))

(defn continuation-state-of [ticket-id]
  (try (ticket-continuation-state (read-continuation-state) ticket-id)
       (catch Exception _ nil)))

(defn clear-continuation-state!
  "Owner input (blocked-retry) and done: every count is cleared; the ticket
  keeps the reviews it has decided and the PR heads it has seen."
  [ticket-id]
  (when (fs/exists? (continuation-state-path))
    (update-continuation-state! ticket-id (fn [s] {:state (continuation-owner-reset s)}))))

(defn continuation-step!
  "Run spec 6 for one continuation run under the budget lock and persist it.
  `facts` carries :progress-line and the raw external observations."
  [ticket-id run-id facts]
  (let [cfg (continuation-config)]
    (update-continuation-state!
     ticket-id
     (fn [state]
       (if (and (= run-id (:last-run-id state)) (:last-result state))
         {:state state :value (assoc (:last-result state) :state state)}
         (let [;; observe: a run that would have stopped stands for the
               ;; Owner's retry, so the next one starts from zero.
               state (if (and (:observe? facts) (:observed-stop? state))
                       (dissoc (continuation-owner-reset state) :observed-stop?)
                       state)
               cls (progress-class (:progress-line facts) (:recent state))
               {:keys [kinds] :as obs} (continuation-observe (if (:dep? facts) (dissoc state :max-stage) state) facts)
               res (continuation-step (:state obs)
                                      {:run-id run-id :class (:class cls)
                                       :external? (boolean (seq kinds)) :dep? (boolean (:dep? facts))
                                       :receipt (:receipt facts) :review-hold? (boolean (:review-hold? facts))
                                       :review-ticket? (boolean (:review-ticket? facts))
                                       :review-unknown? (boolean (:review-unknown? facts))}
                                      cfg)
               res (assoc res :class (:reason cls) :external kinds)
               s (cond-> (:state res)
                   (:pair cls) (update :recent #(vec (take-last (:recent cfg) (conj (vec %) (:pair cls)))))
                   (seq kinds) (assoc :last-external kinds)
                   ;; spec 9: a run that ends without a TODO hold ends the hold streak.
                   true (dissoc :todo-hold)
                   (and (:observe? facts) (= :stop (:outcome res))) (-> (assoc :observed-stop? true) (update :observed-stops (fnil inc 0)))
                   true (assoc :last-result (dissoc res :state) :updated-at (now-str)))]
           {:state s :value (assoc res :state s)}))))))

(declare read-rechecks stagnation-reviews-for received-stagnation-review-ids stagnation-review-of stagnation-review-received? progress-marker)

(defn continuation-facts
  "The runner's observations for spec 4, 5 and 8 at the end of a run. Every
  read that fails is treated as unknown: no external check, the review hold
  kept (never a stop because of a failed read)."
  [ticket-id run-id review-gate last-message]
  (let [text (try (slurp (str (ticket-path ticket-id))) (catch Exception _ nil))
        state (continuation-state-of ticket-id)
        decided (set (keys (:decided-reviews state)))
        reviews (when text (try (stagnation-reviews-for ticket-id) (catch Exception _ ::unknown)))
        received (when text (received-stagnation-review-ids ticket-id decided))
        rec (try (get (read-rechecks) ticket-id) (catch Exception _ nil))
        todo (try (todo-view ticket-id) (catch Throwable _ nil))]
    {:progress-line (progress-marker last-message)
     :heads (set (map (fn [[u h]] (str u "@" h)) (:checked-pr-heads review-gate)))
     :merged (set (:merged-pr-urls review-gate))
     :stage (:stage (progress-class (progress-marker last-message) []))
     :todo-done (when todo (count (filter #(= :done (:state %)) (:items todo))))
     :dep? (boolean (and (= :consumed (:state rec)) (= run-id (:consumed-run-id rec)) (= :waiting (:lane rec))
                         (not (:late rec)) (some #(= :ticket (:kind %)) (:conditions rec))))
     :receipt (first received)
     :review-hold? (boolean (or (nil? text) (= ::unknown reviews) (nil? received)
                                (some #(or (contains? #{"ready" "in-progress"} (:status %))
                                           (and (= "done" (:status %)) (not (stagnation-review-received? text (:id %)))))
                                      (when (sequential? reviews) reviews))))
     :review-ticket? (boolean (and text (stagnation-review-of text)))
     :review-unknown? (boolean (or (nil? text) (= ::unknown reviews) (nil? received)))}))

(defn continuation-reason-text [[kind n]]
  (case kind :hard (str "無進展 " n " 連続") :probe (str "無進展と仮説検証 " n " 連続") :unverified (str "外の確認なし " n " 連続") nil))

(defn continuation-gate-summary [res]
  (let [s (:state res)]
    (cond-> (assoc (continuation-summary-of s) :class (:class res) :external (:external res) :outcome (:outcome res))
      (= :gate-opened (:outcome res)) (assoc :gate-opened? true)
      (:reason res) (assoc :reason (first (:reason res)))
      (:milestone? res) (assoc :milestone? true)
      (:review res) (assoc :review (:review res)))))

(defn- count-continuation!
  "The fixed limit (policy count and observe), unchanged since BOXP-395."
  [ticket-id run-id review-gate]
  (with-gate-failure-budget-lock
   (fn []
     (let [budget (read-edn-file (continuation-budget-path) {})
           {:keys [count last-run-id]} (get budget ticket-id {:count 0})
           n (if (= last-run-id run-id) count (inc count))
           limit (continuation-limit)]
       (write-edn-file! (continuation-budget-path)
                        (assoc budget ticket-id {:count n :last-run-id run-id :updated-at (now-str)}))
       (if (> n limit)
         (assoc review-gate
                :ok? false :retryable? false :continuation-exhausted? true
                :message (str "Automatic continuation limit reached (" limit " runs without done or blocked)."))
         (assoc review-gate :continuation-count n))))))

(defn consume-continuation!
  "Count one automatic continuation for the ticket and return the gate result.
  Policy count: unchanged with :continuation-count, or failed non-retryably
  past the limit. Policy observe: the same, plus the progress counts recorded
  under :continuation (never a stop by them). Policy progress: the spec 6
  decision; a stagnation stop fails the gate non-retryably with
  :stagnation-stop?. A repeat for the same run is not counted again."
  ([ticket-id run-id review-gate] (consume-continuation! ticket-id run-id review-gate nil))
  ([ticket-id run-id review-gate facts]
   (with-gate-failure-budget-lock
    (fn []
      (case (continuation-policy)
        "count" (count-continuation! ticket-id run-id review-gate)
        "observe" (let [g (count-continuation! ticket-id run-id review-gate)
                        res (try (continuation-step! ticket-id run-id (assoc (or facts {}) :observe? true))
                                 (catch Exception e (log! (str "continuation observe failed for " ticket-id ": " (.getMessage e))) nil))]
                    (cond-> g
                      res (assoc :continuation (cond-> (continuation-gate-summary res)
                                                 (= :stop (:outcome res)) (assoc :would-stop? true)))))
        "progress" (let [res (continuation-step! ticket-id run-id (or facts {}))
                         summary (continuation-gate-summary res)]
                     (if (= :stop (:outcome res))
                       (assoc review-gate
                              :ok? false :retryable? false :continuation-exhausted? true :stagnation-stop? true
                              :continuation summary
                              :message (str "Stagnation stop: " (or (continuation-reason-text (:reason res)) "no progress")
                                            " and the stagnation gate was not passed (total " (:total summary) " continuations)."))
                       (assoc review-gate :continuation summary :continuation-count (:total summary)))))))))

(defn todo-ack-rev-of [ticket-id]
  (try (:todo_ack_rev (ticket-frontmatter ticket-id)) (catch Exception _ nil)))

(def todo-hold-limit 3)

(defn consume-todo-hold!
  "A result held for unreceived required TODO items (spec 9). Policy count and
  observe keep using the continuation budget; policy progress counts its own
  streak, cleared by a new acknowledged revision, an Owner retry or done."
  ([ticket-id run-id review-gate] (consume-todo-hold! ticket-id run-id review-gate (todo-ack-rev-of ticket-id)))
  ([ticket-id run-id review-gate ack-rev]
   (if (not= "progress" (continuation-policy))
     (consume-continuation! ticket-id run-id review-gate)
     (let [n (update-continuation-state!
              ticket-id
              (fn [s]
                (let [{:keys [count run ack]} (:todo-hold s)
                      n (cond (= run run-id) count
                              (not= ack ack-rev) 1
                              :else (inc (or count 0)))]
                  {:state (assoc s :todo-hold {:count n :run run-id :ack ack-rev}) :value n})))]
       (if (>= n todo-hold-limit)
         (assoc review-gate :ok? false :retryable? false :continuation-exhausted? true :todo-gate-exhausted? true
                :todo-hold-count n
                :message (str "Results held for unreceived required TODO items " n " times in a row."))
         (assoc review-gate :todo-hold-count n))))))

(defn continuation-counts-text [{:keys [total hard soft unverified]}]
  (str "継続 通算 " total "・無進展 " hard "・仮説検証 " soft "・外の確認なし " unverified))

(defn continuation-label
  "The count shown in the final note and the handoff note."
  [review-gate]
  (if-let [c (when (= "progress" (continuation-policy)) (:continuation review-gate))]
    (continuation-counts-text c)
    (str "自動継続 " (:continuation-count review-gate) "/" (continuation-limit))))

(def continuation-kind-labels {:pr-head "PR の版" :pr-merged "PR の merge" :stage "段階" :todo "TODO"})

(defn continuation-note-extra
  "Policy progress: the gate, the milestone and the review decision as fixed
  text after the final note (spec 6 steps 7-8, 8). Never the agent's words."
  [review-gate]
  (when-let [c (when (= "progress" (continuation-policy)) (:continuation review-gate))]
    (str (when-let [{:keys [id applied?]} (:review c)]
           (if applied?
             (str " 停滞レビュー " id " の受領で数えを戻した（戻した回数 " (:reviews c) "）。")
             (str " 停滞レビュー " id " は戻せる回数の上限のため数えを戻さない。")))
         (when (:gate-opened? c)
           (str " 停滞関門: 理由="
                (continuation-reason-text [(:reason c) (case (:reason c) :hard (:hard c) :probe (+ (:hard c) (:soft c)) (:unverified c))])
                "（次 run は 証拠を示す／停滞レビューを頼む／waiting／本人に聞く のどれかを選ぶ。本人通知なし）。"))
         (when (:milestone? c)
           (str " 節目の記録: " (continuation-counts-text c) "・直近の外の確認 "
                (if (seq (:last-external c)) (str/join "・" (map continuation-kind-labels (:last-external c))) "なし") "。")))))

(defn continuation-note-tail
  "The final note's continuation part. A handoff keeps its own bullet for the
  move, but the gate, milestone and review lines (spec 6 steps 7-8, 8) are
  written on it as well (codex review of arch#16630)."
  [continuing? handoff-to assignee review-gate]
  (when continuing?
    (if handoff-to
      (continuation-note-extra review-gate)
      (str " Ready継続: 担当 " assignee " のまま次 run へ（"
           (continuation-label review-gate)
           "）。次action: 残作業を確認し、gate 通過済みなら承認範囲内で merge・配備・検証を進める。"
           (continuation-note-extra review-gate)))))


(defn final-note [run-id next-status result last-message review-gate idle-timeout?]
  (let [base (str "Codex task-board run " run-id " finished with result " next-status ".")
        pr-urls (github-pr-urls last-message)]
    (cond
      idle-timeout?
      (str base " No agent progress was logged before the idle timeout; "
           "the run was stopped and will be retried automatically.")

      (and (= "blocked" next-status)
           (not (#{"done" "blocked" "waiting"} result))
           (not (:ok? review-gate)))
      (str base " Review gate failed"
           (when-let [gate (:gate review-gate)]
             (str " (" (name gate) ")"))
           (when-let [url (:url review-gate)]
             (str " for " url))
           ": " (persisted-review-gate-reason review-gate)
           (when-let [diagnostic (:diagnostic review-gate)]
             (str " Safe diagnostic: " (:path diagnostic)
                  " (category=" (:category diagnostic) "; detail=" (:detail diagnostic) ").")))

      (and (= "in-progress" next-status)
           (not (:ok? review-gate))
           (:retryable? review-gate))
      (str base " Review gate failed"
           (when-let [gate (:gate review-gate)]
             (str " (" (name gate) ")"))
           (when-let [url (:url review-gate)]
             (str " for " url))
           ": " (persisted-review-gate-reason review-gate)
           (when-let [diagnostic (:diagnostic review-gate)]
             (str " Safe diagnostic: " (:path diagnostic)
                  " (category=" (:category diagnostic) "; detail=" (:detail diagnostic) ")."))
           " Retrying with Codex instruction "
           (:retry-count review-gate) "/" (:retry-limit review-gate) ".")

      (and (= "ready" next-status) (seq pr-urls))
      (str base " PR: " (str/join ", " pr-urls) ". "
           (persisted-review-gate-reason review-gate))

      :else
      base)))

(declare wait-blocker-contracts)
(defn blocker-contract
  "BOXP-395: every Blocked transition names the input it needs, who resolves it
  and what happens next. Fixed strings per category; never agent output."
  [category]
  (let [[needed resolver next-action]
        (case category
          "agent-reported-blocked" ["担当が Notes に記した判断点・必要入力" "Notes 記載の解消責任者" "解消後に担当を戻すと blocked-retry で再開"]
          "todo-gate-exhausted" ["未受領 TODO の確認と続行可否" "boxp" "担当を戻して再開"]
          "stagnation-stop" ["停滞の原因確認と方針（続行・やり方の変更・中止）の判断" "boxp" "続行するなら Blocked のまま担当を戻す（blocked-retry で数えを新しくする）"]
          "continuation-limit" ["自動継続上限の原因確認と続行可否" "boxp" "続行するなら Blocked のまま担当を戻す（blocked-retry で継続回数を再設定）"]
          "gate-failure-budget-exhausted" ["Owner の ticket gate-budget-grant" "boxp" "ticket grant 後に担当を戻すと再開"]
          ("assignment-invalid" "assignment-unapproved" "assignment-handoff-refused")
          ["Owner の担当指示（helper の update --assignee、または Conditions の【承認】引き継ぎ先: 担当名）" "boxp" "Owner が helper で担当と lane を割り当てると、その担当が 1 回着手"]
          (if-let [[needed next-action] (get wait-blocker-contracts category)]
            [needed "boxp" next-action]
            ["参照先の run artifacts を確認し原因を解消" "boxp" "解消後に担当を戻すと blocked-retry で再開"]))]
    (str "; needed-input=" needed "; resolver=" resolver "; next-action=" next-action)))

(defn sanitize-blocker-reason [reason]
  ;; Notes are user-visible. Keep a compact diagnosis while never copying agent
  ;; output or stderr verbatim, because either can contain credentials.
  (let [value (-> (or reason "reason unavailable")
                  str
                  redact-secret-lines
                  (str/replace #"[\r\n\t]+" " ")
                  redact-secret-text)]
    (if (str/blank? (str/trim value))
      "reason unavailable"
      (subs value 0 (min 600 (count value))))))

;; ---------------------------------------------------------------------------
;; BOXP-775: PR gate review findings in the ticket Notes
;; (spec: Projects/task-board-review-findings/spec.md in the vault)
;;
;; The runner, not the agent, writes one marked line per PR whenever codex
;; review produced findings, could not be judged, or a previously recorded
;; PR passed. Only structured fields are used: descriptions are one line,
;; redacted and bounded; P0 descriptions are never written. A failed write is
;; kept in review-findings-pending.edn and retried; the marker keeps every
;; retry and reprocessing from adding a second line.

(def review-findings-mutex (Object.))

(defn review-findings-pending-path [] (fs/path (root) "review-findings-pending.edn"))

(defn with-review-findings-lock [f]
  (locking review-findings-mutex
    (let [path (fs/path (root) "locks" "review-findings.lock")]
      (fs/create-dirs (fs/parent path))
      (with-open [file (java.io.RandomAccessFile. (str path) "rw") channel (.getChannel file)]
        (let [_lock (lock-channel! channel)] (with-inner-lock-hold :review-findings f))))))

(defn write-edn-atomically! [path value]
  (let [tmp (fs/path (fs/parent path) (str "." (fs/file-name path) "." (random-uuid) ".tmp"))]
    (write-edn-file! tmp value)
    (fs/move tmp path {:replace-existing true :atomic-move true})))

(defn read-edn-safely [path fallback]
  (try (read-edn-file path fallback)
       (catch Exception e
         (log! (str "review findings: unreadable " path ": " (.getMessage e)))
         fallback)))

(defn review-findings-text [s limit]
  (let [v (sanitize-blocker-reason s)]
    (if (> (count v) limit) (str (subs v 0 limit) "…") v)))

(defn review-findings-id [parts]
  (let [digest (java.security.MessageDigest/getInstance "SHA-256")]
    (->> (.digest digest (.getBytes (str/join "\n" (map str parts)) "UTF-8"))
         (take 6)
         (map #(format "%02x" (bit-and 0xff %)))
         (apply str))))

(defn review-findings-stop-state [g]
  (cond (:budget-exhausted? g) "budget-exhausted"
        (:retry-exhausted? g) "retry-exhausted"
        (:continuation-exhausted? g) "continuation-exhausted"
        (:retryable? g) "retrying"
        :else "stopped"))

(defn review-findings-stop-text [g]
  (case (review-findings-stop-state g)
    "budget-exhausted" "gate 失敗予算枯渇で自動再試行は停止（Owner の grant 待ち）"
    "retry-exhausted" (str "再試行 " (:retry-count g) "/" (:retry-limit g) "・自動再試行は停止（Owner 判断待ち）")
    "continuation-exhausted" (if (:stagnation-stop? g) "停滞関門を通れず停止" "自動継続上限で停止")
    "retrying" (if (:retry-count g) (str "再試行 " (:retry-count g) "/" (:retry-limit g)) "再試行予定")
    "自動再試行なし"))

(defn review-findings-short-head [h]
  (if (and (string? h) (re-matches #"[0-9a-f]{7,40}" h)) (subs h 0 7) "不明"))

(defn review-findings-severity-rank [sev]
  (get {"P0" 0 "P1" 1 "P2" 2 "P3" 3 "nit" 4} sev 5))

(defn review-findings-item [{:keys [severity location description]}]
  (str "[" (review-findings-text severity 8) "] " (review-findings-text location 120) " — "
       (if (= "P0" severity)
         ;; P0 may describe a leak or an exploitable hole: location only.
         "(詳細は証跡を参照)"
         (review-findings-text description 160))))

(defn review-findings-entries
  "Pure: the records a gate result produces. prior maps a PR URL to the last
  unresolved record {:id :kind} of this ticket."
  [ticket-id run-id g prior]
  (let [heads (or (:checked-pr-heads g) {})
        resolved (for [u (:checked-pr-urls g)
                       :let [p (get prior u)]
                       :when (#{:blocking :unavailable} (:kind p))
                       :let [h (get heads u)
                             id (review-findings-id ["resolved" u h (:id p)])]]
                   {:id id :kind :resolved :pr-url u :prior-id (:id p)
                    :note (str "review-findings:" id " レビュー所見解消 PR " u " head " (review-findings-short-head h)
                               " run " run-id ": 前回の所見 " (:id p) " は今回の head で未検出")})
        failed (when (and (not (:ok? g)) (= :codex-review (:gate g)))
                 (let [u (:url g) h (:head g) stop (review-findings-stop-state g)
                       ;; A recurrence after a resolution is a new record: its id
                       ;; also hashes the last resolution of this PR.
                       after (some->> (get-in prior [u :after]) (vector "after"))]
                   (case (:failure-kind g)
                     :findings
                     (let [items (sort-by (juxt #(review-findings-severity-rank (:severity %)) :location :description)
                                          (:blocking-items g))
                           id (review-findings-id (concat ["blocking" u h stop]
                                                          (map #(str (:severity %) "|" (:location %) "|" (:description %)) items)
                                                          after))]
                       {:id id :kind :blocking :pr-url u
                        :note (str "review-findings:" id " レビュー未解決所見 PR " u " head " (review-findings-short-head h)
                                   " run " run-id ": P0/P1 " (or (get-in g [:blocking-findings :count]) (count items)) "件・P2/P3/nit "
                                   (get-in g [:low-priority-findings :count] 0) "件; "
                                   ;; Every P0/P1 item: each one is bounded, none is dropped.
                                   (str/join "; " (map review-findings-item items))
                                   "; " (review-findings-stop-text g)
                                   "; 証跡 " (or (get-in g [:blocking-findings :path]) (str (run-dir ticket-id run-id))))})
                     (:command-error :invalid-output)
                     (let [reason (if (= :command-error (:failure-kind g))
                                    ;; BOXP-1141 (spec rule 6): the enumerated value only.
                                    (str "command-error:" (review-findings-text (or (:review-failure-code g) "unknown") 64))
                                    (str "invalid-output:" (review-findings-text (or (:review-judgment-failure g) "unknown") 40)))
                           id (review-findings-id (concat ["unavailable" u h reason stop] after))]
                       {:id id :kind :unavailable :pr-url u
                        :note (str "review-findings:" id " レビュー所見を取得できず（実指摘なしではない） PR " u
                                   " head " (review-findings-short-head h) " run " run-id ": 理由 " reason
                                   "; " (review-findings-stop-text g)
                                   "; 証跡 " (or (:review-artifact g) (str (run-dir ticket-id run-id))))})
                     nil)))
        ;; One record per PR that has low-priority findings, with its own
        ;; count and evidence; a PR without findings is not listed.
        ;; On a failed gate only the PRs that passed before the failing one
        ;; are listed (:passed-low-priority-findings); the failing PR's own
        ;; P2/P3/nit count is part of its blocking record.
        low-by-pr (let [lp (if (:ok? g) (:low-priority-findings g) (:passed-low-priority-findings g))
                        urls (:checked-pr-urls g)]
                    (cond
                      (and (not (:ok? g)) (not (map? (:by-pr lp)))) nil
                      (map? (:by-pr lp)) (for [u urls :let [x (get-in lp [:by-pr u])] :when (pos? (:count x 0))] [u x])
                      ;; Older result shape without :by-pr: attributable only to a single PR.
                      (and (pos? (:count lp 0)) (= 1 (count urls))) [[(first urls) (select-keys lp [:count :paths])]]
                      :else nil))
        low (for [[u {n :count paths :paths}] low-by-pr
                  :let [h (get heads u)
                        id (review-findings-id ["low-only" u h n])]]
              {:id id :kind :low-only :pr-url u
               :note (str "review-findings:" id " レビュー非ブロッキング所見 PR " u " head " (review-findings-short-head h)
                          " run " run-id ": P2/P3/nit " n "件（gate 通過・対応は任意）; 証跡 " (str/join ", " paths))})]
    (vec (concat resolved (keep identity [failed]) low))))
