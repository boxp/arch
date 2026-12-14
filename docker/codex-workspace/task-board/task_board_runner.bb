#!/usr/bin/env bb

(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.edn :as edn]
         '[clojure.java.io :as io]
         '[clojure.string :as str])

;; Keep the entry path stable when definitions later move into loaded files.
(def runner-entry-file *file*)

;; BOXP-1246: load definitions in their original order in the current namespace.
(let [dir (fs/path (fs/parent (fs/canonicalize runner-entry-file)) "runner")]
  (doseq [part [
                "01-board-lock.bb"
                "02-recovery-workspace.bb"
                "03-quota-review.bb"
                "04-agents.bb"
  ]]
    (load-file (str (fs/path dir part)))))
;; BOXP-1246: end of ordered runner parts.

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
        (let [_lock (.lock channel)] (with-inner-lock-hold :review-findings f))))))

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
                                      (keys @review-findings-memory-pending)))]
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
        (let [_lock (.lock channel)] (with-inner-lock-hold :recheck f))))))
(defn read-rechecks [] (read-edn-file (recheck-path) {}))
(defn write-rechecks! [db]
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
  (write-rechecks! (assoc db ticket r))
  (update-frontmatter! ticket {:recheck_id (:id r) :recheck_at (:due r)
                               :recheck_assignee (:resume-assignee r) :recheck_state "pending"})
  (append-note! ticket (recheck-note r))
  r)
(defn create-agent-recheck! [ticket run-id assignee rev message]
  (with-recheck-lock
    (fn []
      (let [db (read-rechecks) plan (recheck-plan (get db ticket) run-id (wait-reason-marker message)
                                                   (recheck-at-marker message) (java.time.Instant/now))]
        (if-let [note (:note plan)]
          (do (when (= :pending (:state (get db ticket)))
                (write-rechecks! (assoc db ticket (assoc (get db ticket) :state :superseded :reason "new blocked transition")))
                (update-frontmatter! ticket {:recheck_state "superseded"}))
              (append-note! ticket note))
          (save-recheck! db ticket (merge plan {:id (str "rc-" (random-uuid)) :ticket ticket
                                               :resume-assignee assignee :board-rev rev :run-id run-id
                                               :created-at (now-str) :state :pending})))))))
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
          :when (and (not= :waiting (:lane r0)) (recheck-due? r0)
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
        :else :waiting))))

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
  A record made before `:from` was kept (the reservations re-made on
  2026-12-02) has no `:from`: there a side counts as back when its revision
  was made before the record's own revision, since an Owner or helper move
  always writes a newer one."
  [r card-side fm-side card fm]
  (let [older? (fn [rev] (let [t (rev-instant rev) t0 (rev-instant (:board-rev r))]
                           (boolean (and t t0 (.isBefore t t0)))))
        back? (fn [side status assignee rev]
                (if (:from r)
                  (= (get-in r [:from side]) [status assignee rev])
                  (older? rev)))
        sides [(or card-side (when (and card (back? :card (:status card) (attr-value (:line card) "assignee") (card-rev card))) :back))
               (or fm-side (when (and fm (back? :fm (:status fm) (:assignee fm) (:board_rev fm))) :back))]]
    (boolean (and (blocked-owner-only?) (= :pending (:state r))
                  (not (:reserve r)) (not (:blocking r)) (not (:cancel r)) (not (:revert r))
                  (every? #{:original :back} sides) (some #{:back} sides)))))

(defn sweep-wait-record!
  "Spec R3-R6 and R9 for one ticket's valid wait record. Called with the
  ticket guard and the recheck lock held, `r` re-read under them."
  [ticket r]
  (let [now (now)
        fm (when (fs/exists? (ticket-path ticket)) (ticket-frontmatter ticket))
        cards (board-cards-of ticket)
        card (when (= 1 (count cards)) (first cards))
        fm-side (when fm (wait-side r :fm (:status fm) (:assignee fm) (:board_rev fm)))
        card-side (when card (wait-side r :card (:status card) (attr-value (:line card) "assignee") (card-rev card)))
        pending? (= :pending (:state r))
        blocking (:blocking r)
        rolled-back? (and card fm (wait-rolled-back? r card-side fm-side card fm))
        ;; R6': back on the record's line within the settle time: the watch is dropped.
        r (if (and (:rollback-seen-at r) (= [:original :original] [card-side fm-side]))
            (let [r (dissoc r :rollback-seen-at)] (write-rechecks! (assoc (read-rechecks) ticket r)) r)
            r)
        changed (cond (nil? fm) "票なし" (nil? card) "カードなし/重複"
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
      rolled-back?
      (if-let [seen (some-> (:rollback-seen-at r) java.time.Instant/parse)]
        (when-not (.isBefore now (.plusSeconds seen (wait-orphan-settle-seconds)))
          (put! (assoc r :state :superseded :reason "登録前の行のまま"))
          (update-frontmatter! ticket {:wait_state "superseded"})
          (let [note (str "待機記録 " (:id r) " は登録前の行へ戻ったまま settle を超えたため取消（自動再開しない）")]
            (append-note-once! ticket note note)))
        (put! (assoc r :rollback-seen-at (str now))))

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

(defn write-wait-metrics!
  "Write `<root>/ai-ops/wait.prom` atomically. Never throws."
  []
  (try
    (write-lines! (fs/path (root) "ai-ops" "wait.prom")
                  (str/split-lines (wait-metrics-text (with-recheck-lock read-rechecks) (now))))
    (catch Exception e (log! (str "wait metrics write failed: " (.getMessage e))))))

(defn sweep-waits!
  "Every tick (not while draining): first the valid wait records (R3-R6, R9),
  then Waiting cards without a record (R8). Locks: read the records under the
  recheck lock, release it, then ticket guard -> recheck lock per ticket (R13)."
  []
  (doseq [[ticket r0] (with-recheck-lock read-rechecks)
          :when (and (wait-valid? r0) (or (nil? @only-ticket) (= @only-ticket ticket)))]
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
    (doseq [ticket waiting]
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
                       (fs/exists? (ticket-path ticket-id)))]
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
        fm-of #(when (fs/exists? (ticket-path %)) (ticket-frontmatter %))]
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
          (try (create-agent-recheck! ticket-id run-id resume-assignee rev last-message)
               (catch Exception e
                 (log! (str "recheck reservation failed: " (.getMessage e)))
                 (try (append-note! ticket-id "再確認予約の保存に失敗しました。Owner 確認が必要") (catch Exception _ nil))))))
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
  "H4 from Conditions: {:forbid? :narrow :unreadable?}. `引き継ぎ不可` in a
  【制約】/【承認】/【要確認】 forbids; a 【制約】/【要確認】 `引き継ぎ先: <name>` narrows to
  that name (any source: it can only narrow). An unreadable, hand-written or
  rewritten line that mentions 引き継ぎ refuses (fail-closed). The Owner's
  approved targets are `handoff-basis`."
  [text]
  (if-not @todo-module-loaded?
    {:forbid? false :narrow [] :unreadable? (boolean (re-find #"引き継ぎ" (or text "")))}
    (let [parse (resolve 'task-board-todos/parse-conditions)
          problems (resolve 'task-board-todos/condition-problems)
          seal-problems (resolve 'task-board-todos/seal-problems)
          sealed (resolve 'task-board-todos/sealed)
          conditions (parse text)
          sealp (when (sealed text) (seal-problems text conditions))
          bad (set (map #(first (str/split % #":" 2))
                        (concat (problems conditions) sealp)))
          ;; A sealed item removed or rewritten by hand: its sealed text is
          ;; only a hash, so it may have been 引き継ぎ不可 / 引き継ぎ先 (codex
          ;; review of arch#16000). Fail-closed for any such item.
          hand-edited? (some #(re-find #":(removed|changed)-outside-commands$" %) sealp)
          about? #(re-find #"引き継ぎ" (str (:line %) " " (:text %)))
          live (remove #(or (contains? bad (:id %)) (#{:cancelled :invalid} (:kind %))) conditions)]
      {:forbid? (boolean (some #(and (#{:constraint :approval :unconfirmed} (:kind %))
                                     (re-find #"引き継ぎ不可" (:text %)))
                               live))
       :narrow (vec (distinct (for [c live
                                    :when (#{:constraint :unconfirmed} (:kind c))
                                    :let [[_ t] (re-find #"引き継ぎ先[:：][ \t]*([A-Za-z0-9._@-]+)" (:text c))]
                                    :when t]
                                t)))
       :unreadable? (boolean (or hand-edited?
                                 (some #(and (or (contains? bad (:id %)) (= :invalid (:kind %))) (about? %))
                                       conditions)))})))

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
  `引き継ぎ先: <name>`. Only an 【承認】 the commands wrote (the ticket is sealed,
  no seal or condition problem for the item) counts; TODO items never do."
  [text]
  (if-not @todo-module-loaded?
    {}
    (let [parse (resolve 'task-board-todos/parse-conditions)
          problems (resolve 'task-board-todos/condition-problems)
          seal-problems (resolve 'task-board-todos/seal-problems)
          sealed (resolve 'task-board-todos/sealed)
          owner-path? (resolve 'task-board-todos/owner-derived?)
          owner-reply? (resolve 'task-board-todos/owner-reply?)
          conditions (parse text)
          bad (set (map #(first (str/split % #":" 2))
                        (concat (problems conditions) (seal-problems text conditions))))]
      (if-not (sealed text)
        {}
        (let [approvals (for [c (reverse conditions)
                              :when (and (= :approval (:kind c)) (owner-path? c) (owner-reply? c)
                                         (not (contains? bad (:id c))))
                              :let [[_ target] (re-find #"引き継ぎ先[:：][ \t]*([A-Za-z0-9._@-]+)" (:text c))]
                              :when target]
                          [target (:id c)])]
          ;; Every approval id is kept (metadata :ids): a new approval of a
          ;; target that already had one starts the chain again (H5; codex
          ;; review of arch#16000).
          (with-meta (into {} approvals) {:ids (set (map second approvals))}))))))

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
  happen: its target is removed (the chain stays)."
  [ticket-id run-id]
  (update-transition-record! ticket-id #(if (and (= run-id (get-in % [:run :run-id])) (= :done (get-in % [:apply :kind])))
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

(declare resume-done-hold-target!)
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
  (if (= :done (:kind target))
    ;; Spec T6 (codex review of arch#16048): as on the normal end, the TODO
    ;; gate is read again after the card and the ticket moved, and the record
    ;; is finished inside that same lock. A required item that came in before
    ;; it turns the Done into the held result.
    (when-let [held (resume-done-hold-target! ticket-id (assoc record :apply target)
                                              #(finish-run-record! ticket-id (:run-id record)))]
      (when (= :held (:kind held))
        (record-todo-gate-hold! ticket-id (:run-id record) (:todo held)))
      (apply-resume-transition! ticket-id (assoc (dissoc record :apply) :apply held) held))
    (finish-run-record! ticket-id (:run-id record))))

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

(defn process-card-inner! [{:keys [ticket-id lane status assignment-check-only?] :as card}]
  (when-not (or (resume-assignment-gate! ticket-id lane) assignment-check-only?)
  (let [fm (ticket-frontmatter ticket-id)
        assignee (:assignee fm)
        start-rev (:board_rev fm)
        candidate (candidate-action card assignee)
        ;; BOXP-369: once the cumulative gate-failure budget is spent, no
        ;; automatic run may start again, even when the card or assignee was
        ;; moved back.  Only an Owner `gate-budget-grant` reopens it.
        ticket-text (when (#{:implement :review-fix :blocked-retry} candidate)
                      (try (slurp (str (ticket-path ticket-id)))
                           (catch Exception _ nil)))
        action (if (and (#{:implement :review-fix :blocked-retry} candidate)
                        (fs/exists? (gate-failure-budget-path))
                        (gate-budget-exhausted-for-ticket? ticket-id ticket-text))
                 (do (log! (str "gate failure budget exhausted; not starting " ticket-id
                                " until an Owner gate-budget-grant"))
                     ;; A card left outside Blocked (interrupted transition, or
                     ;; moved back without a grant) is stopped formally here.
                     (stop-exhausted-ticket! ticket-id candidate status assignee lane ticket-text)
                     nil)
                 candidate)
        action (when-not (provider-quota-hold! ticket-id action assignee) action)
        action (when-not (stagnation-review-hold! ticket-id action) action)]
    (when action
      (let [effective-lane (if (#{"ready" "review" "blocked"} status) "In Progress" lane)
            lock (when-let [lock (acquire-lock! ticket-id action effective-lane)]
                   ;; BOXP-369: the pre-check above is not atomic with the
                   ;; start; reserve under the budget lock before any
                   ;; lane/Notes transition and back out if it is refused.
                   ;; BOXP-826: first the resume check of an interrupted run.
                   (cond
                     (resume-assignment-check! ticket-id lock)
                     (do (release-lock! ticket-id lock) nil)
                     (not (start-state-current? card fm))
                     (do (log! (str "not starting " ticket-id ": its card or assignment changed before the lock was taken"))
                         (release-lock! ticket-id lock) nil)
                     ;; BOXP-826 (fail-closed): no durable start record, no run.
                     ;; BOXP-950 (spec T5): the chain is started again in the same write.
                     (not (write-assignment-run! ticket-id (:run-id lock) assignee start-rev
                                                 (try (basis-ids (handoff-basis (slurp (str (ticket-path ticket-id)))))
                                                      (catch Exception e
                                                        (log! (str "WARN: approvals of " ticket-id " not read at the start; the chain is kept: " (.getMessage e)))
                                                        nil))))
                     (do (release-lock! ticket-id lock) nil)
                     (or (not (#{:implement :review-fix :blocked-retry} action))
                           (reserve-gate-budget-run!
                            ticket-id (:run-id lock)
                            (try (slurp (str (ticket-path ticket-id)))
                                 (catch Exception _ nil))))
                     lock
                     :else
                     (do (clear-assignment-run! ticket-id (:run-id lock))
                         (release-lock! ticket-id lock) nil)))]
        (when lock
          (let [stop? (atom false)
                hb (heartbeat! ticket-id lock stop?)
                ;; Set when this runner is shutting down: the lock is left in place
                ;; so the next owner recovers it through the planned-shutdown
                ;; marker, and no lane / frontmatter / Notes change is made here.
                keep-lock? (atom false)
                ;; Set once `begin-lifecycle-commit!` succeeded, so the finally
                ;; block releases the `committing-cards` slot exactly once.
                committing? (atom false)
                ;; BOXP-737 (spec R10): true while this thread holds the ticket guard
                ;; of the lifecycle commit (released first in the finally below).
                commit-guard-held? (atom false)
                ;; BOXP-737 (spec R11): true while this thread holds the budget
                ;; lock taken before that ticket guard (released after it).
                commit-budget-held? (atom false)
                ;; BOXP-737 (spec R8): delivered true once this run passed the
                ;; ownership check of its lifecycle commit, false when it did
                ;; not (lock lost, exception, shutdown). The asynchronous PR
                ;; conflict observation writes its record only after a true.
                commit-owned (promise)
                ;; BOXP-737 (spec R9): the PR conflict observation future, so
                ;; the lock release can wait for it (bounded) before releasing.
                pr-observation (atom nil)
                ;; BOXP-775: the gate result once it is known (with the retry
                ;; state once recorded), so the exception path can still write
                ;; the review findings record; whether it was written already.
                findings-gate (atom nil)
                findings-recorded? (atom false)
                ;; Set once a localllm docs-edit wrote its target notes inside
                ;; this commit; a later failure of the lane / frontmatter /
                ;; Notes transition rolls that write back (Blocked == unapplied).
                docs-applied? (atom false)
                ;; BOXP-826 (fail-closed): set only by a path that judged the
                ;; assignment at the end and wrote its result. Otherwise the
                ;; start record stays and the next tick repeats the judgement.
                assignment-settled? (atom false)
                ;; BOXP-826: an unapproved assignee whose Blocked write failed
                ;; was planned into the start record; that record stays.
                assignment-planned? (atom false)
                end-block-planned (atom nil)
                ;; The normal end's Blocked judgement (a refused handoff
                ;; included), carried to the exception path when its plan
                ;; could not be saved (spec (aa)).
                end-assignment-block (atom nil)]
            (try
              ;; The start transition (lane, frontmatter, start Note) is a
              ;; lifecycle commit as well: a TERM that lands right after the
              ;; lock was taken must not move the card to In Progress, and a
              ;; TERM during the transition lets it complete (the hook waits).
              (begin-lifecycle-commit!)
              (reset! committing? true)
              (try
                ;; BOXP-996 (spec 15, codex review of arch#16091): the first
                ;; write of the start is the ticket's in-progress status, made
                ;; only while no wait request is pending under the ticket lock
                ;; the Hermes helper writes requests under. A request that
                ;; arrived after the candidates were read stops the start here
                ;; (before any other write); a later one is refused by the helper.
                (when (#{"ready" "review" "blocked"} status)
                  (claim-run-start! ticket-id))
                ;; The runner hands a stopped card to boxp, so seeing it with a
                ;; worker again means someone explicitly resumed it.
                (when (= :blocked-retry action)
                  (prepare-blocked-retry! ticket-id start-rev (:run-id lock)))
                ;; BOXP-883 (spec R3.4): a card the wait sweep handed back to Ready
                ;; starts as a normal :implement run; its record is consumed here.
                ;; The continuation budget is kept (spec R11).
                (when (= :implement action)
                  (consume-recheck! ticket-id start-rev (:run-id lock)))
                (when (#{"ready" "review" "blocked"} status)
                  (move-card! ticket-id "in-progress"))
                (append-note! ticket-id (str "Codex task-board run " (:run-id lock) " started from " lane " with action " (name action) " using " assignee "."))
                (record-ai-ops-event! ticket-id (:run-id lock) assignee action "started"
                                      {:event_type "run.started" :lane_from status :lane_to (ai-ops-run-lane status)})
                (try (when (conflict-observe! 'task-board-conflict/enabled?)
                       (conflict-observe! 'task-board-conflict/record-pre! (env "CODEX_TASK_BOARD_ROOT" default-root)
                                          {:ticket ticket-id :run (:run-id lock) :agent assignee :action (name action)
                                           :repos (ticket-repos ticket-id) :text (slurp (str (ticket-path ticket-id)))}))
                     (catch Throwable e (log! (str "conflict observation pre failed: " (.getMessage e)))))
                ;; The card actually moved: record the start transition as well so
                ;; the ledger lane history matches the board (run.started is not a
                ;; state transition for the aggregator).
                (when (#{"ready" "review" "blocked"} status)
                  (record-ai-ops-event! ticket-id (:run-id lock) assignee action "lane-start"
                                        {:event_type "lane.changed" :lane_from status :lane_to "in-progress"}))
                (finally
                  (end-run-start! ticket-id)
                  (reset! committing? false)
                  (swap! committing-cards dec)))
              ;; Do not start an agent the hook would only have to stop again
              ;; (a TERM after this check is covered by `register-agent-process!`).
              (ensure-not-shutting-down! "before agent start")
              (let [agent-run (case action
                                :docs-edit (run-localllm-docs! ticket-id action effective-lane lane assignee lock)
                                :docs-groom (run-localllm-groom! ticket-id action effective-lane lane assignee lock)
                                (if (= localllm-coder-assignee assignee)
                                  (run-localllm-coder! ticket-id action effective-lane assignee lock)
                                  (run-agent! ticket-id action effective-lane assignee lock)))
                    {:keys [exit result run-id dir last-message idle-timeout? shutdown?]} agent-run
                    _ (when shutdown?
                        ;; `run-agent!` already recorded the interrupted run.
                        (throw (ex-info "agent stopped by planned workspace shutdown"
                                        {:type ::planned-shutdown :recorded? true})))
                    ;; The flag may have been raised after the agent exited
                    ;; normally; do not start the review gate in that case.
                    _ (ensure-not-shutting-down! "after agent exit")
                    _ (when (= "true" (System/getenv "CODEX_TASK_BOARD_TEST_FORCE_RUNNER_EXCEPTION"))
                        ;; Deterministic black-box failure hook; unset in deployment.
                        (throw (ex-info (env "CODEX_TASK_BOARD_TEST_RUNNER_EXCEPTION_MESSAGE"
                                             "forced runner internal error token=super-secret-token") {})))
                    intended (intended-outcome action result exit)
                    ;; The gate can take minutes (PR checks, codex review); it
                    ;; writes nothing itself. Everything that persists state
                    ;; (gate diagnostic / retry counter, summary, lane,
                    ;; frontmatter, Notes, lock) happens after the single
                    ;; commit boundary below.
                    gate-result (when (= "continue" intended)
                                  (review-gate! dir last-message ticket-id assignee))
                    _ (when gate-result
                        (try (reset! pr-observation (future
                               (try (doseq [url (:pr-urls gate-result)]
                                      (when (conflict-observe! 'task-board-conflict/enabled?)
                                        (if-let [pr (conflict-observe! 'task-board-conflict/fetch-pr url)]
                                          (if-not (and (deref commit-owned)
                                                       ;; R9: the check and the write share the ticket guard.
                                                       (call-as-lock-owner!
                                                        ticket-id lock
                                                        #(conflict-observe! 'task-board-conflict/record-pr! (env "CODEX_TASK_BOARD_ROOT" default-root)
                                                                            (merge pr {:ticket ticket-id :run run-id :pr url
                                                                                       :gate-ok (:ok? gate-result)
                                                                                       :gate (when-not (:ok? gate-result) (some-> (:gate gate-result) name))}))))
                                            (log! (str "conflict observation PR record skipped: run " run-id " does not own the lock: " url)))
                                          (log! (str "conflict observation PR fetch failed or timed out: " url)))))
                                    (catch Throwable e (log! (str "conflict observation PR failed: " (.getMessage e)))))))
                             (catch Throwable e (log! (str "conflict observation future failed: " (.getMessage e))))))
                    _ (do (begin-lifecycle-commit!)
                          (reset! committing? true))
                    ;; BOXP-737 (spec R10): the ownership check and every write of
                    ;; the lifecycle commit (and of the exception path below) run
                    ;; in one ticket-guard critical section, so a run paused after
                    ;; the check cannot write after a takeover (`acquire-lock!`
                    ;; and stale-lock recovery take the same guard). Released
                    ;; first in the finally.
                    ;; R11: budget lock first, then the ticket guard (the global
                    ;; lock order), because the commit writes the gate and
                    ;; continuation budgets under the budget lock.
                    _ (do (acquire-gate-failure-budget-lock!)
                          (reset! commit-budget-held? true)
                          (acquire-ticket-guard! ticket-id)
                          (reset! commit-guard-held? true))
                    ;; BOXP-737: before anything below persists state, make sure
                    ;; this run still owns the ticket lock.
                    _ (when-not (lifecycle-commit-owner? ticket-id lock)
                        (throw (ex-info "ticket lock ownership lost before lifecycle commit"
                                        {:type ::lock-lost})))
                    _ (deliver commit-owned true)
                    ;; BOXP-737 (spec R6/R12): the gate counters and the failure
                    ;; correction event are written in the commit's single
                    ;; critical section, after its ownership check. A separate,
                    ;; earlier section would let a takeover land between the two
                    ;; checks and leave a record from a run that ends lock-lost.
                    _ (when gate-result
                        (record-ai-ops-gate! ticket-id run-id assignee action gate-result))
                    ;; localllm docs-edit: the document write was staged, not
                    ;; applied. Commit it here, inside the same lifecycle commit
                    ;; as Notes / lane / lock, so a planned shutdown either
                    ;; leaves the note untouched (flag seen above) or lets the
                    ;; write and the transition complete together.
                    committed (when-let [commit! (:deferred-commit! agent-run)]
                                (commit! (fn [] (reset! docs-applied? true))))
                    result (if committed (:result committed) result)
                    last-message (if committed (:last-message committed) last-message)
                    ;; A deferred localllm commit can still end in blocked.
                    outcome (intended-outcome action result exit)
                    _ (reset! findings-gate gate-result)
                    _ (when gate-result (record-gate-pr-registrations! ticket-id run-id gate-result))
                    _ (when gate-result (try (record-same-file-review-streak! ticket-id run-id gate-result) (catch Throwable e (log! (str "same-file review streak recording failed: " (.getMessage e))))))
                    review-gate (if gate-result
                                  (let [gate-result (assoc gate-result :diagnostic
                                                           (persist-pr-gate-diagnostic! ticket-id run-id gate-result))]
                                    (if (and (not (:ok? gate-result))
                                             (:retryable? gate-result))
                                      (record-pr-gate-failure! ticket-id run-id assignee gate-result)
                                      gate-result))
                                  {:ok? true})
                    ;; BOXP-775: after the ownership check, before lane / final
                    ;; note / event. Write failures are kept pending inside.
                    _ (when gate-result
                        (reset! findings-gate review-gate)
                        (try (record-review-findings! ticket-id run-id review-gate)
                             (reset! findings-recorded? true)
                             (catch Throwable e (log! (str "review findings recording failed: " (sanitize-blocker-reason (.getMessage e)))))))
                    ;; BOXP-395: a passed gate returns the card to Ready, so a
                    ;; finite budget keeps a run that never finishes from
                    ;; looping forever. Persisted first: a crash can only
                    ;; over-count, and a rollout never resets it.
                    review-gate (if (and (= "continue" intended) (:ok? review-gate) (not idle-timeout?))
                                  ;; BOXP-1200: observe / progress also read the run's
                                  ;; progress line and the external checks (spec 4, 5, 8).
                                  (if (= "count" (continuation-policy))
                                    (consume-continuation! ticket-id run-id review-gate)
                                    (consume-continuation! ticket-id run-id review-gate
                                                           (try (continuation-facts ticket-id run-id review-gate last-message)
                                                                (catch Exception e
                                                                  (log! (str "continuation facts unavailable for " ticket-id ": " (.getMessage e)))
                                                                  {:progress-line (progress-marker last-message) :review-hold? true :review-unknown? true}))))
                                  review-gate)
                    next-status (if idle-timeout?
                                  "in-progress"
                                  (final-status action result exit review-gate))]
                (when idle-timeout?
                  (mark-run! ticket-id run-id :retrying
                             {:action action
                              :agent assignee
                              :lane effective-lane
                              :exit-code exit
                              :result result
                              :idle-timeout? true
                              :finished-at (now-str)}))
                ;; A non-retryable review-gate failure reaches block-ticket!.
                ;; Let that function write :blocked only after the card and
                ;; frontmatter transition have both succeeded.  Writing it
                ;; here would leave summary.edn at :blocked when a later
                ;; blocked-state failure restores the original lane.
                (when (or (= "owner-acceptance" outcome)
                          (and (= "continue" intended)
                               (not= "blocked" next-status)))
                  (mark-run! ticket-id run-id (cond
                                                (:ok? review-gate) :succeeded
                                                (= "in-progress" next-status) :retrying
                                                :else :succeeded)
                             {:action action
                              :agent assignee
                              :lane effective-lane
                              :exit-code exit
                              ;; No marker still means continue on the board.
                              :result (if (= "continue" intended) "continue" result)
                              :review-gate (persisted-review-gate review-gate)
                              :finished-at (now-str)}))
                (let [;; BOXP-826: who gets the ticket (spec 「run 終了時の担当引き継ぎ」).
                      seen (resume-revisions ticket-id)
                      transition (cond->> (end-assignment-transition
                                           ticket-id assignee (superseded-revision ticket-id start-rev)
                                           {:seen seen
                                            :handoffs (when-not idle-timeout? (handoff-markers last-message))
                                            :handoff-reason (handoff-reason-marker last-message)
                                            ;; H2 needs an explicit `TASK_BOARD_RESULT: continue`:
                                            ;; a missing marker is only defaulted to continue
                                            ;; for the lane (codex review of arch#16000).
                                            :continue-ready? (and (= "continue" intended) (explicit-continue-marker? last-message)
                                                                  (= "ready" next-status)
                                                                  (not idle-timeout?) (:ok? review-gate)
                                                                  (handoff-todo-clear? (read-edn-file (fs/path dir "todo-start.edn") nil)
                                                                                       (todo-view ticket-id)))})
                                   @docs-applied? (docs-applied-transition assignee))
                      ;; BOXP-950 (spec T2, codex review of arch#16048): a worker's
                      ;; handoff is committed here, under the ticket lock the Owner's
                      ;; Conditions / TODO commands write with, H2 and H4 read again
                      ;; inside it. A refusal that landed before the commit turns the
                      ;; handoff into a refused one (Blocked / boxp).
                      handoff-commit (when (and (= :handoff (:kind transition)) (not (:direct? transition)))
                                       (plan-handoff! ticket-id run-id (new-rev)
                                                      (assoc transition :continuation (continuation-label review-gate))
                                                      (read-edn-file (fs/path dir "todo-start.edn") nil)))
                      transition (if-let [rules (:refused handoff-commit)]
                                   (-> transition
                                       (dissoc :chain :reason :basis)
                                       (assoc :kind :handoff-refused :rules rules))
                                   transition)
                      handoff-commit (when-not (:refused handoff-commit) handoff-commit)
                      ;; A handoff keeps the PR gate retry history with the
                      ;; ticket (spec H7); every other passed gate clears it
                      ;; (codex review of arch#16000).
                      _ (when (and (:ok? review-gate) (not= :handoff (:kind transition)))
                          (clear-pr-gate-retries! ticket-id))
                      assignment-block (when (#{:invalid :unapproved :handoff-refused :docs-assignee-changed} (:kind transition)) transition)
                      handoff-to (when (and (= :handoff (:kind transition)) (not (:direct? transition))) (:to transition))
                      review-gate (cond-> review-gate assignment-block (assoc :assignment-block assignment-block))
                      next-status (if assignment-block "blocked" next-status)
                      _ (reset! end-assignment-block assignment-block)]
                (cond
                  (= :unchecked (:kind transition))
                  (throw (ex-info "the end-of-run assignment could not be checked" {}))
                  (= :superseded (:kind transition))
                  (do (record-superseded! ticket-id run-id action assignee effective-lane result exit review-gate (:revision transition))
                      ;; BOXP-918 (H4-1): the Owner's update during the run wins.
                      (when-let [h (seq (remove #(= assignee %) (handoff-markers last-message)))]
                        (append-note! ticket-id (str "本人の再割当てを優先し HANDOFF（→ " (str/join "," (map handoff-name-label h))
                                                     "）は使わない（run " run-id "）。"))))
                  (:direct? transition)
                  ;; A refused direct change (approval gone before the commit) was
                  ;; planned as Blocked: its record is kept until that write is done.
                  (when (= :refused (record-direct-handoff! ticket-id run-id action assignee effective-lane result exit review-gate transition))
                    (reset! assignment-planned? true))
                  :else
                                    (let [start-todo (read-edn-file (fs/path dir "todo-start.edn") nil)
                        view (when start-todo (todo-view ticket-id))
                        decision (when (and view (not assignment-block) (zero? (long (or exit 1))) (not idle-timeout?) (:ok? review-gate) (#{"done" "blocked" "waiting"} result))
                                   ((resolve 'task-board-todos/gate-decision) {:view view :start-rev (:rev start-todo) :result result}))
                        held? (:hold? decision)
                        review-gate (if held? (let [g (consume-todo-hold! ticket-id run-id review-gate)]
                                                (cond-> g (:continuation-exhausted? g) (assoc :todo-gate-exhausted? true))) review-gate)
                        next-status (if held? (if (:continuation-exhausted? review-gate) "blocked" "ready") next-status)
                        intended (if held? "continue" intended)
                        result (if held? "continue" result)]
                    (when view
                      (refresh-todo-state! ticket-id)
                      (let [states (frequencies (map :state (:items view)))
                            summary (read-edn-file (fs/path dir "summary.edn") {})]
                        (mark-run! ticket-id run-id (:status summary) (cond-> (assoc (dissoc summary :status) :todo {:rev (:rev view) :mode (:mode view) :unreceived (get states :unreceived 0) :open (get states :received 0) :gate (if held? "held" "clear")})
                          held? (assoc :result "continue")))))
                    (when held? (append-note! ticket-id (str "runの結果を保留: " (str/join ", " (:blocking-ids decision)))))
                  (if (and (= "blocked" next-status) (or assignment-block (not= "owner-acceptance" outcome)))
                  ;; BOXP-883 S3 (spec 2 C3-C6, R1, R10): with the flag on, a stop
                  ;; the runner can check by itself enters Waiting (no Owner event);
                  ;; a wait it cannot accept goes to Blocked with its own category.
                  (let [run-wait (cond assignment-block nil
                                   (and (waiting-lane-enabled?) (not held?)
                                        (#{"waiting" "blocked"} result)
                                        (#{"agent-reported-blocked" "wait-condition-invalid"}
                                         (blocker-category result exit review-gate nil))
                                        (or (nil? review-gate) (:ok? review-gate)))
                                   (wait-result-plan (with-recheck-lock read-rechecks) ticket-id run-id result last-message (now))
                                   ;; BOXP-903 T1: a process failure retries with
                                   ;; the same assignee (after the limit's reset).
                                   (and (waiting-lane-enabled?) (not held?)
                                        (= "agent-process-error" (blocker-category result exit review-gate nil)))
                                   (process-error-wait-plan (with-recheck-lock read-rechecks) ticket-id run-id
                                                            (run-provider-rate-limit (fs/path dir "events.jsonl")) (now)))
                        entered (when-let [wait (:wait run-wait)]
                                  (try (enter-wait-from-run! ticket-id run-id assignee wait)
                                       (catch Exception e
                                         (log! (str "wait entry failed for " ticket-id "/" run-id ": " (.getMessage e)))
                                         (try (abandon-wait-entry! ticket-id run-id)
                                              (catch Exception ae (log! (str "wait entry cleanup failed: " (.getMessage ae)))))
                                         (when (= :board-conflict (:type (ex-data e))) (throw e))
                                         ::wait-entry-failed)))]
                  (if (map? entered)
                    (do (mark-run! ticket-id run-id :waiting
                                   {:action action :agent assignee :lane effective-lane :exit-code exit
                                    :result "waiting" :review-gate (persisted-review-gate review-gate)
                                    :wait (select-keys entered [:id :conditions :deadline :source :chain])
                                    :finished-at (now-str)})
                        (append-note! ticket-id (str (final-note run-id "waiting" "waiting" last-message review-gate false)
                                                     " 待機記録 " (:id entered) "（" (wait-summary entered) "）。"
                                                     (when-let [progress (progress-marker last-message)]
                                                       (str " 進展記録: " progress))))
                        ;; No Owner notification: entering Waiting never notifies (spec 5).
                        ;; BOXP-903 N6: a fallback (time-less external hold) records one
                        ;; run event for the outside party, never for the Owner.
                        (when (= :fallback (:source entered))
                          (record-fallback-waiting-event! ticket-id run-id status))
                        (record-ai-ops-finish! ticket-id run-id assignee action (ai-ops-run-lane status) "waiting" "waiting"
                                               {:result "waiting" :exit_code exit}))
                  (binding [*wait-blocker* (cond (= ::wait-entry-failed entered)
                                                 {:category "wait-record-failed" :reason "待機記録の保存またはWaitingへの移動に失敗しました"}
                                                 :else (:block run-wait))]
                  (if (let [planned (when assignment-block (plan-end-block! ticket-id run-id status assignment-block))]
                        (reset! end-block-planned planned)
                        (binding [*planned-block-rev* (:rev planned)
                                  *expect-revs* (cond planned (expected-revs planned)
                                                      (:seen assignment-block) (expected-revs assignment-block))]
                        (block-ticket! ticket-id run-id action result exit review-gate nil last-message)))
                    ;; Same re-read as Done: a required item added while the card was
                    ;; moving must not stay unreceived behind this Blocked result.
                    (let [_ (when decision (todo-recheck-rendezvous!))
                          latest (when (and decision (not held?)) (todo-view ticket-id))
                          recheck (when latest ((resolve 'task-board-todos/gate-decision)
                                                {:view latest :start-rev (:rev start-todo) :result "blocked"}))]
                      (if (:hold? recheck)
                        (let [gate (consume-todo-hold! ticket-id run-id review-gate)
                              exhausted? (:continuation-exhausted? gate)
                              final (if exhausted? "blocked" "ready")
                              final-result (if exhausted? result "continue")
                              states (frequencies (map :state (:items latest)))
                              todo {:rev (:rev latest) :mode (:mode latest) :unreceived (get states :unreceived 0)
                                    :open (get states :received 0) :gate "held"}
                              summary (dissoc (read-edn-file (fs/path dir "summary.edn") {}) :status)]
                          ;; A held result is not a terminal transition: the
                          ;; assignment (and its revision) stays as it was.
                          (when-not exhausted?
                            (record-todo-gate-hold! ticket-id run-id todo)
                            (move-card! ticket-id "ready" assignee)
                            (update-frontmatter! ticket-id {:status "ready" :assignee assignee}))
                          (mark-run! ticket-id run-id (if exhausted? :blocked :succeeded)
                                     (assoc (if exhausted? summary (dissoc summary :blocker-category :blocker-reason :wait-reason))
                                            :result final-result :todo todo))
                          (append-note! ticket-id (str "判定直後の追加: "
                                                       (if exhausted?
                                                         "継続予算切れのためBlockedのまま。未受領: "
                                                         "Blockedを保留して担当の次runへ継続: ")
                                                       (str/join ", " (:blocking-ids recheck))))
                          (record-task-board-event! ticket-id run-id status final final-result)
                          (record-ai-ops-finish! ticket-id run-id assignee action (ai-ops-run-lane status) final
                                                 (if exhausted? "blocked" "succeeded")
                                                 {:result final-result :exit_code exit}))
                        (do (when-not (record-planned-block-event! ticket-id run-id status result @end-block-planned)
                              (reset! assignment-planned? true))
                            (record-ai-ops-finish! ticket-id run-id assignee action (ai-ops-run-lane status) "blocked" "blocked"
                                                   {:result result :exit_code exit}))))
                    (if assignment-block
                      (do (reset! assignment-planned? true)
                          (plan-block-after-failed-end-block! ticket-id run-id status assignment-block))
                      (restore-card-state! ticket-id status assignee))))))
                  (let [;; A continuation stays with its worker; a groom or a
                        ;; result waiting for the Owner goes to the Owner.
                        continuing? (and (= "ready" next-status) (= "continue" intended))
                        next-assignee (cond handoff-to handoff-to
                                            (or continuing? (= "in-progress" next-status)) assignee
                                            :else "boxp")
                        ;; Terminal (done / blocked) transitions issue a fresh
                        ;; revision so a stale synced Board copy cannot project
                        ;; the earlier lane back. A continuation keeps the
                        ;; assignment and its revision.
                        ;; BOXP-826: a handoff is a new assignment: new revision.
                        rev (cond handoff-to (:rev handoff-commit)
                                  (#{"done" "blocked"} next-status) (new-rev))
                        planned-target (atom nil)]
                    ;; localllm docs-edit: journal the transition before it
                    ;; starts so a crash in the middle is completed (not rolled
                    ;; back) by `recover-localllm-write!`.
                    (when @docs-applied?
                      (record-localllm-commit! ticket-id run-id :committing next-status))
                    (when handoff-to
                      (reset! planned-target handoff-commit)
                      (mark-run! ticket-id run-id :succeeded
                                 (assoc (dissoc (read-edn-file (fs/path dir "summary.edn") {}) :status)
                                        :handoff {:from assignee :to handoff-to :reason (handoff-reason-text (:reason transition))
                                                  :chain (:chain transition)})))
                    ;; BOXP-950 (spec T6): Done is committed, with the end of the chain,
                    ;; before the card and the ticket move; a stop after either write is
                    ;; finished by the exception path or the next lock (a failed commit
                    ;; keeps the chain: safe side).
                    (when (= "done" next-status)
                      (try (commit-transition! ticket-id run-id
                                               (merge {:kind :done :rev rev :status "done" :assignee next-assignee
                                                       :closed (today) :clear-chain? true}
                                                      (plan-revisions ticket-id transition)))
                           (catch Exception e
                             (log! (str "WARN: Done of " ticket-id " not committed to the transition record; the chain is kept: "
                                        (sanitize-blocker-reason (.getMessage e)))))))
                    (binding [*expect-revs* (some-> @planned-target expected-revs)]
                    (move-card! ticket-id next-status next-assignee rev)
                    (when (= "true" (System/getenv "CODEX_TASK_BOARD_TEST_FORCE_POST_COMMIT_EXCEPTION"))
                      ;; Deterministic black-box failure hook after the document
                      ;; write and the lane move; unset in deployment.
                      (throw (ex-info "forced failure after the lane move" {})))
                    (update-frontmatter! ticket-id (cond-> {:status next-status
                                                             :assignee next-assignee}
                                                      rev (assoc :board_rev rev)
                                                      (= "done" next-status) (assoc :closed (today)))))
                    (todo-recheck-rendezvous!)
                    ;; Re-read after the move; a concurrent addition must also consume
                    ;; the continuation budget and determine every later record.
                    (let [[next-status review-gate]
                          (if (= "done" next-status)
                            (let [latest (when start-todo (todo-view ticket-id))
                                  recheck (when latest ((resolve 'task-board-todos/gate-decision)
                                                        {:view latest :start-rev (:rev start-todo) :result "done"}))]
                              (if (:hold? recheck)
                                (let [gate (consume-todo-hold! ticket-id run-id review-gate)
                                      exhausted? (:continuation-exhausted? gate)
                                      gate (cond-> gate exhausted? (assoc :todo-gate-exhausted? true))
                                      final (if exhausted? "blocked" "ready")
                                      states (frequencies (map :state (:items latest)))
                                      ;; BOXP-950 (spec T6, BOXP-960 A'-1): the Done did not
                                      ;; happen. One write replaces its target with the held
                                      ;; result (the chain stays), the same write the resume
                                      ;; check makes: a stop anywhere leaves the Done or the
                                      ;; held result in the record, never neither.
                                      rec (read-assignment-run ticket-id)
                                      held (when (and (= run-id (:run-id rec)) (= :done (get-in rec [:apply :kind])))
                                             (let [t (done-held-target {:ticket-id ticket-id :run-id run-id :agent assignee
                                                                        :start-rev start-rev :done (:apply rec)
                                                                        :latest latest :recheck recheck :exhausted? exhausted?
                                                                        :marker-prefix "判定直後の追加"})]
                                               (replace-done-with-held! ticket-id run-id t)
                                               t))]
                                  ;; Recorded before the move: a Board conflict in it must
                                  ;; see continue, not the raw done marker (spec D3).
                                  (record-todo-gate-hold! ticket-id run-id
                                                          {:rev (:rev latest) :mode (:mode latest)
                                                           :unreceived (get states :unreceived 0) :open (get states :received 0) :gate "held"})
                                  (if exhausted?
                                    (if (binding [*planned-block-rev* (:rev held)]
                                          (block-ticket! ticket-id run-id action "continue" exit gate nil last-message))
                                      (update-frontmatter! ticket-id {:closed ""})
                                      (throw (ex-info "could not record TODO gate block" {})))
                                    ;; The Done stamp is withdrawn: the held result keeps
                                    ;; the run's starting assignment revision.
                                    (let [rev (or (:rev held) (if (str/blank? start-rev) (new-rev) start-rev))]
                                      (move-card! ticket-id final assignee rev)
                                      (update-frontmatter! ticket-id {:status final :assignee assignee :closed "" :board_rev rev})))
                                  (mark-run! ticket-id run-id (if exhausted? :blocked :succeeded)
                                             (merge (dissoc (read-edn-file (fs/path dir "summary.edn") {}) :status)
                                                    {:result "continue" :todo {:rev (:rev latest) :mode (:mode latest)
                                                     :unreceived (get states :unreceived 0) :open (get states :received 0) :gate "held"}}))
                                  (if held
                                    (append-note-once! ticket-id (:note-marker held) (:note held))
                                    (append-note! ticket-id (str "判定直後の追加: runの結果を保留 " (str/join ", " (:blocking-ids recheck)))))
                                  [final gate])
                                (do (clear-continuation-budget! ticket-id) [next-status review-gate])))
                            [next-status review-gate])
                          result (if (and (= "done" result) (not= "done" next-status)) "continue" result)]
                    ;; localllm docs-edit: lane and frontmatter are durable, so
                    ;; a crash from here on must not roll the note write back
                    ;; (crash recovery reads this run-specific record, see
                    ;; `recover-localllm-write!`).
                    (when @docs-applied?
                      (record-localllm-commit! ticket-id run-id :committed next-status))
                    (append-note! ticket-id (str (final-note run-id next-status result last-message review-gate idle-timeout?)
                                                 (when-let [progress (when-not idle-timeout? (progress-marker last-message))]
                                                   (str " 進展記録: " progress))
                                                 (continuation-note-tail continuing? handoff-to assignee review-gate)
                                                 (when (= "owner-acceptance" outcome)
                                                   owner-acceptance-contract)))
                    ;; The handoff record is its own bullet that starts with its
                    ;; marker, the same one the resume path writes, so a stop
                    ;; before the start record is removed never records it twice
                    ;; (codex review of arch#16000).
                    (when handoff-to
                      (let [planned (get-in (read-assignment-run ticket-id) [:apply])]
                        (when (= :handoff (:kind planned))
                          (append-note-once! ticket-id (:note-marker planned) (:note planned)))))
                    ;; After lane, frontmatter and Notes are durable: wake Kohako.
                    (record-task-board-event! ticket-id run-id status next-status result)
                    (record-ai-ops-finish! ticket-id run-id assignee action (ai-ops-run-lane status) next-status
                                           (cond
                                             (= "in-progress" next-status) "retrying"
                                             (= "blocked" next-status) "blocked"
                                             :else "succeeded")
                                           {:result (if (= "done" next-status) result (if (= "held" (get-in (read-edn-file (fs/path dir "summary.edn") {}) [:todo :gate])) "continue" result)) :exit_code exit :idle_timeout (boolean idle-timeout?)})))))))
                (when-not @assignment-planned?
                  (reset! assignment-settled? true))
                true)
              (catch Exception e
                ;; BOXP-737 (spec R10): the ownership check and the writes of the
                ;; exception path share one ticket-guard critical section as well.
                (with-lifecycle-commit-locks
                 ticket-id
                 (fn []
                (cond
                  ;; BOXP-737 (spec R2-R5): a run that lost its lock writes only
                  ;; its own summary and a log line, also when a shutdown was
                  ;; requested meanwhile (no interrupted event, no lane change).
                  ;; The lock now belongs to someone else: leave it alone.
                  (or (= ::lock-lost (:type (ex-data e)))
                      (not (try (lifecycle-commit-owner? ticket-id lock)
                                (catch Exception _ false))))
                  (do (reset! keep-lock? true)
                      (record-lock-lost-run! ticket-id (:run-id lock) action assignee effective-lane))

                  (or (= ::planned-shutdown (:type (ex-data e)))
                      @shutdown-requested?)
                  (do
                    ;; Planned shutdown: keep the run attributable as interrupted and
                    ;; leave the card, frontmatter and lock untouched for the next owner.
                    (reset! keep-lock? true)
                    (when-not (:recorded? (ex-data e))
                      (mark-run! ticket-id (:run-id lock) :interrupted
                                 {:action action
                                  :agent assignee
                                  :lane effective-lane
                                  :reason "planned workspace shutdown"
                                  :shutdown {:owner-id (owner-id)
                                             :instance-id runner-instance-id
                                             :error (.getMessage e)
                                             :agent-stopped-at (now-str)}}))
                    (record-ai-ops-event! ticket-id (:run-id lock) assignee action "interrupted"
                                          {:event_type "run.interrupted" :status "interrupted"})
                    (log! (str "run " (:run-id lock) " for " ticket-id
                               " interrupted by planned workspace shutdown; lock kept for the next owner")))

                  ;; BOXP-996 (codex review of arch#16091): the start claim met a
                  ;; pending wait request. Nothing was written; the run lock and
                  ;; the start record are dropped and the next tick applies it.
                  (= :wait-request-pending (:type (ex-data e)))
                  (do (log! (str "not starting " ticket-id ": a wait request arrived before the start; the next tick applies it"))
                      (reset! assignment-settled? true))

                  ;; BOXP-847 (spec D2): the agent returned its result but the
                  ;; Board cannot take the transition (duplicate / missing card).
                  ;; Blocking or restoring would hit the same conflict, so the
                  ;; card and ticket stay as they are and the run is recorded as
                  ;; transition-pending; `held-result-run` keeps it from being
                  ;; dispatched again from In Progress when the result is final (done /
                  ;; blocked); a `continue` resumes once the card is single again.
                  (and (= :board-conflict (:type (ex-data e)))
                       (not @docs-applied?)
                       (result-marker (try (slurp (str (fs/path (run-dir ticket-id (:run-id lock)) "last-message.md")))
                                           (catch Exception _ nil))))
                  (let [run-id (:run-id lock)
                        ;; BOXP-950 (spec T6): the Owner settles a result the Board could
                        ;; not take (D2), so a Done committed by this run is not finished
                        ;; by the resume check either: its target goes (the chain stays).
                        _ (try (drop-done-target! ticket-id run-id)
                               (catch Exception de
                                 (log! (str "WARN: the Done target of " ticket-id " could not be removed: "
                                            (sanitize-blocker-reason (.getMessage de))))))
                        summary-path (fs/path (run-dir ticket-id run-id) "summary.edn")
                        previous (read-edn-file summary-path {})
                        ;; The applied result (a TODO gate may have turned done /
                        ;; blocked into continue before the move), not the raw marker.
                        result (if (= "held" (get-in previous [:todo :gate]))
                                 "continue"
                                 (result-marker (slurp (str (fs/path (run-dir ticket-id run-id) "last-message.md")))))
                        _ (mark-run! ticket-id run-id :transition-pending
                                     {:action action :agent assignee :lane effective-lane :result result
                                      :target-status (:target-status (ex-data e))
                                      :reason (sanitize-blocker-reason (.getMessage e))
                                      :finished-at (now-str)})
                        result (applied-run-result ticket-id run-id (read-edn-file summary-path {}))]
                    (log! (str "run " run-id " for " ticket-id " returned " result
                               " but the board transition failed: " (.getMessage e) "; card left as is" (when (held-final-results result) ", not re-dispatched")))
                    (try (append-note-once! ticket-id (str "結果未適用: run " run-id)
                                            (str "結果未適用: run " run-id " は結果 " result " を返したが、盤の遷移ができなかった（"
                                                 (sanitize-blocker-reason (.getMessage e)) "）。カード・票は変えず、"
                                                 (if (held-final-results result)
                                                   "In Progress からは再実行しない。重複が解けたら Owner / helper で Done（受入）か Ready（再依頼）へ移す。"
                                                   "結果は最終ではないため、カードが1枚に戻れば In Progress から続行する。")))
                         (catch Exception ne (log! (str "transition-pending note failed: " (.getMessage ne))))))

                  ;; BOXP-918 / BOXP-950 (spec T3): a handoff committed before the
                  ;; writes is finished with the same target and revision (never
                  ;; judged again, never written back to the start assignee).
                  (let [rec (read-assignment-run ticket-id)]
                    (and (= (:run-id lock) (:run-id rec)) (= :handoff (get-in rec [:apply :kind]))))
                  (do (log! (str "run " (:run-id lock) " for " ticket-id " failed (" (sanitize-blocker-reason (.getMessage e))
                                 ") after its handoff was planned; finishing the handoff"))
                      (when (finish-planned-handoff! ticket-id (:run-id lock))
                        (reset! assignment-settled? true)))

                  :else
                  (let [;; BOXP-950 (spec T6): a failure of the completion is Blocked as
                        ;; before, so a Done committed by this run did not happen: its
                        ;; target goes first (the chain stays). A failed write keeps the
                        ;; record for the resume check.
                        _ (try (drop-done-target! ticket-id (:run-id lock))
                               (catch Exception de
                                 (log! (str "WARN: the Done target of " ticket-id " could not be removed: "
                                            (sanitize-blocker-reason (.getMessage de))))))
                        ;; BOXP-826 (codex review of arch#15920): a newer revision
                        ;; does not end the run as superseded on its own; the
                        ;; assignee is compared with the one written with that
                        ;; revision first, as on the normal end.
                        ;; The assignee is compared also without a newer
                        ;; revision: a rev-less change made during the run is
                        ;; judged here as on the normal end, so a failed Blocked
                        ;; write never restores the start assignee over it
                        ;; (codex review of arch#15920).
                        seen (resume-revisions ticket-id)
                        revision (when-not @docs-applied? (superseded-revision ticket-id start-rev))
                        ;; A judgement the normal end already made (a refused
                        ;; handoff, an unapproved assignee) is kept: judging
                        ;; again without the HANDOFF lines would lose the
                        ;; refusal (spec (aa), codex review of arch#16000).
                        ;; A final message that exists but cannot be read is
                        ;; not "no request": nothing is written and the start
                        ;; record stays for the resume check (spec (ad)).
                        request (when-not (or @end-assignment-block @docs-applied?)
                                  (try (run-handoff-request ticket-id (:run-id lock))
                                       (catch Exception re
                                         (log! (str "run " (:run-id lock) " for " ticket-id
                                                    ": the final message cannot be read on the exception path: "
                                                    (sanitize-blocker-reason (.getMessage re))))
                                         ::unreadable)))
                        transition (cond
                                     @end-assignment-block @end-assignment-block
                                     (= ::unreadable request) {:kind :unchecked :revision revision :unreadable-request? true}
                                     :else
                                     (cond->> (end-assignment-transition ticket-id assignee revision
                                                                         (assoc (if @docs-applied? {:handoffs []} request)
                                                                                :continue-ready? false :seen seen))
                                       @docs-applied? (docs-applied-transition assignee)))
                        assignment-block (when (#{:invalid :unapproved :handoff-refused :docs-assignee-changed} (:kind transition)) transition)
                        unreadable-request? (:unreadable-request? transition)
                        unchecked? (= :unchecked (:kind transition))]
                  (cond
                    (= :superseded (:kind transition))
                    (do (record-superseded! ticket-id (:run-id lock) action assignee effective-lane nil nil nil revision)
                        (reset! assignment-settled? true))
                    (:direct? transition)
                    (do (log! (str "run " (:run-id lock) " for " ticket-id " failed (" (sanitize-blocker-reason (.getMessage e))
                                   ") after an approved handoff to " (:to transition) "; handing it over"))
                        (when-not (= :refused (record-direct-handoff! ticket-id (:run-id lock) action assignee effective-lane nil nil nil transition))
                          (reset! assignment-settled? true)))
                    :else
                    (do
                    (when assignment-block
                      (log! (str "run " (:run-id lock) " for " ticket-id " failed (" (sanitize-blocker-reason (.getMessage e))
                                 ") after an unapproved assignee change; blocking it as " (name (:kind assignment-block)))))
                    (when @docs-applied?
                      ;; The target notes were written but the transition did
                      ;; not complete: restore them from this run's backup
                      ;; (only while their content is still what the run wrote)
                      ;; so Blocked keeps meaning "nothing applied".
                      (let [restored (try ((resolve 'localllm-docs/rollback!) (vault) (str (run-dir ticket-id (:run-id lock))))
                                          (catch Exception re [{:status :error :reason (sanitize-blocker-reason (.getMessage re))}]))]
                        (log! (str "run " (:run-id lock) " for " ticket-id ": rolled back localllm docs write after a failed transition: " (pr-str restored)))
                        ;; A `:committing` journal may already exist (written
                        ;; before the acceptance note); mark the run as restored so
                        ;; no later recovery "completes" a rolled-back write.
                        (record-localllm-commit! ticket-id (:run-id lock) :rolled-back nil)
                        (append-note! ticket-id (str "localllm docs run " (:run-id lock)
                                                     " は文書を更新した後の状態遷移に失敗したため、backup から復元しました（未適用扱い）: "
                                                     (str/join "; " (map #(str (:path %) " " (name (:status %)) " " (:reason %)) restored))))))
                    ;; BOXP-775: a crash after the gate still leaves the review
                    ;; findings in the Notes (the marker prevents a duplicate).
                    (when (and @findings-gate (not @findings-recorded?))
                      (try (record-review-findings! ticket-id (:run-id lock) @findings-gate)
                           (catch Throwable re (log! (str "review findings recording failed: " (sanitize-blocker-reason (.getMessage re)))))))
                    (if (let [;; Saved before the card is written, as on the normal
                              ;; end: a stop right after the card write is finished
                              ;; with the same revision by the next lock (codex
                              ;; review of arch#16000).
                              planned (when assignment-block
                                        (try (or ;; A plan the normal end already saved is kept.
                                                 (let [rec (read-assignment-run ticket-id)]
                                                   (when (and (= (:run-id lock) (:run-id rec)) (= "blocked" (get-in rec [:apply :status])))
                                                     (:apply rec)))
                                                 (plan-end-block! ticket-id (:run-id lock) status assignment-block))
                                             (catch Exception pe
                                               (log! (str "could not plan the Blocked transition of " ticket-id
                                                          "; not writing the card: " (sanitize-blocker-reason (.getMessage pe))))
                                               ::plan-failed)))]
                          (if (or (= ::plan-failed planned) unreadable-request?)
                            false
                            (do (reset! end-block-planned planned)
                                (binding [*planned-block-rev* (:rev planned)
                                          *expect-revs* (cond planned (expected-revs planned)
                                                              (:seen assignment-block) (expected-revs assignment-block))]
                                  (block-ticket! ticket-id (:run-id lock) action nil nil
                                                 (when assignment-block {:assignment-block assignment-block})
                                                 (when-not assignment-block e) nil)))))
                      (do (reset! assignment-settled? true)
                          (when-not (record-planned-block-event! ticket-id (:run-id lock) status nil @end-block-planned)
                            (reset! assignment-settled? false))
                          (record-ai-ops-finish! ticket-id (:run-id lock) assignee action (ai-ops-run-lane status) "blocked" "blocked" {}))
                      (cond
                        assignment-block
                        (plan-block-after-failed-end-block! ticket-id (:run-id lock) status assignment-block)
                        ;; The assignee could not be read: do not write the
                        ;; start one back; the start record stays and the
                        ;; next lock's resume check judges the ticket again.
                        unchecked?
                        (log! (str "run " (:run-id lock) " for " ticket-id
                                   ": the assignee could not be checked after a failure; keeping the start record for the resume check"))
                        :else
                        (restore-card-state! ticket-id status assignee)))))))))
                true)
              (finally
                ;; R10: leave the commit's critical section before waiting for the
                ;; PR observation (which needs the guard) and releasing the lock.
                (when @commit-guard-held?
                  (reset! commit-guard-held? false)
                  (release-ticket-guard! ticket-id))
                (when @commit-budget-held?
                  (reset! commit-budget-held? false)
                  (release-gate-failure-budget-lock!))
                ;; No-op after a true; releases a pending PR observation otherwise.
                (deliver commit-owned false)
                ;; R9: an owner run lets its pending observation write while it
                ;; still holds the lock; past the bound the record is dropped.
                (when-let [obs @pr-observation]
                  (when (= ::pending (deref obs pr-observation-release-wait-ms ::pending))
                    (log! (str "conflict observation still pending at lock release: run " (:run-id lock) "; a late record is dropped"))))
                (reset! stop? true)
                @hb
                (when-not @keep-lock?
                  (when @assignment-settled?
                    (clear-assignment-run! ticket-id (:run-id lock)))
                  (release-lock! ticket-id lock))
                (when @committing?
                  (swap! committing-cards dec)))))))))))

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
         (and (seq cs) (not (in-progress? cs))) (release-held-result-run! ticket-id run-id (distinct (map :lane cs)))))
     (set
      (for [[ticket-id cs] by-ticket
            :when (in-progress? cs)
            :let [run-id (held-result-run ticket-id)]
            :when run-id]
        (do
          (when-not (= run-id (get index ticket-id)) (update-held-result-index! assoc ticket-id run-id))
          (when-not (= run-id (get @held-result-notices ticket-id))
            (swap! held-result-notices assoc ticket-id run-id)
            (log! (str "holding " ticket-id ": latest run " run-id " already returned its result; not re-dispatching from In Progress"))
            (try (append-note-once! ticket-id (str "結果返却済みの保留: run " run-id)
                                    (str "結果返却済みの保留: run " run-id " は最新の run で、結果を返し終えているため、In Progress からは再実行しない。"
                                         "受入なら Done、やり直しなら Ready（再依頼）へ Owner / helper で移す。"))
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
                     #(set (for [[t r] (read-rechecks) :when (and (wait-valid? r) (or (some r [:reserve :cancel :blocking :revert]) (rolled-back t r)))] t)))]
    (->> cards
         (keep (fn [{:keys [ticket-id status] :as card}]
                 (when (and (not (duplicates ticket-id)) (not (cancelling ticket-id)) (or (nil? @only-ticket) (= @only-ticket ticket-id)))
                   (let [held? (and (= "in-progress" status) (held ticket-id))
                         pending? (pending-assignment-check? ticket-id)]
                     (cond
                       ;; BOXP-918 (codex review of arch#16000): a held result
                       ;; whose run left a start record (an interrupted run that
                       ;; returned its result) still gets the resume check, but
                       ;; only the check: the held work is not run again.
                       (and held? pending?) (assoc card :assignment-check-only? true)
                       held? nil
                       pending? card
                       :else (let [assignee (ticket-assignee ticket-id)]
                               (when (and assignee (not (rev-mismatch? card (ticket-frontmatter ticket-id)))
                                          (not (wait-request-holds? (ticket-frontmatter ticket-id) (now)))
                                          (some? (candidate-action card assignee)))
                                 card)))))))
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
        (frontmatter-map (vec (str/split-lines (slurp (str path)))))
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
                                    (not-every? on-boundary? prereqs)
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
       (when (and (fs/directory? ticket-dir {:nofollow-links true})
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
    (cond (fs/exists? (lock-path ticket-id) {:nofollow-links true}) "locked"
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
     (cond (and active (or (not allow-active?) (= :unreadable active))) "locked"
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
                event (merge (dissoc r :tickets :trial-runs) ticket-budget {:workspace-budget budget} {:event :capacity-attribution :root root-path :fs-total-bytes total :fs-free-bytes free :fs-used-bytes used
                                :scan-ms (quot (- (System/nanoTime) started) 1000000) :scan-exit exit :scan-complete complete :fresh-window-hours 24 :subareas subareas
                                :baseline-at (:at baseline) :baseline-hours hours :used-delta-bytes delta :used-bytes-per-day rate :area-delta-bytes area-deltas :days-to-guard days})]
            (workspace-metrics-write! event)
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

(defn capacity-relief-ticket? [ticket-id]
  (contains? #{"true" "yes" "on"}
             (some-> (:capacity_relief (ticket-frontmatter-or-nil ticket-id)) str/trim str/lower-case)))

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
                        (fn [id] (when (fs/exists? (ticket-path id)) (ticket-frontmatter id))))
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

(defn tick! []
  (recover-locks!)
  (if (draining?)
    (log! (str "runner owner " (owner-id) " is draining; not accepting new tickets"))
    (do
      (sync-all!)
      (let [done (collect-completed-futures!)
            _ (apply-wait-requests!)
            _ (sweep-rechecks!)
            _ (sweep-waits!)
            _ (flush-all-pending-review-findings!)
            in-flight-ids (set (keys @in-flight-futures))
            candidates (candidate-cards)
            new-candidates (vec (remove #(contains? in-flight-ids (:ticket-id %)) candidates))
            {:keys [low? soft? free-bytes free-inode-percent] :as guard} (when (seq new-candidates) (disk-guard))
            {:keys [start relief waiting]} (disk-guard-admit new-candidates guard)
            _ (when low?
                (log! (str "disk-guard: low free space free-bytes=" free-bytes
                           " free-inode-percent=" free-inode-percent " ; not starting " waiting " candidate(s)"
                           (when (seq relief) (str ", starting capacity-relief without checkout: " (str/join "," (sort relief))))))
                (maybe-start-workspace-prune! true))
            _ (when (and soft? (pos? waiting))
                (log! (str "disk-guard: soft stage free-bytes=" free-bytes " ; " waiting
                           " candidate(s) without a run workspace wait, continuing tickets start")))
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
                            (= "boxp" (:assignee (ticket-frontmatter ticket-id)))
                            (not (contains? #{:pending :firing} (:state (get db ticket-id)))))
                   (let [lines (str/split-lines (slurp (str (ticket-path ticket-id))))
                         line (last (filter #(str/includes? % "Blocked transition recorded:") lines))
                         run-id (some-> (re-find #"(?:^|;\s*)run=([^;\s]+)" (or line "")) second)]
                     (when (and run-id (str/includes? line "category=agent-reported-blocked"))
                       {:ticket ticket-id :run-id run-id
                        :wait-reason (:wait-reason (read-edn-file (fs/path (run-dir ticket-id run-id) "summary.edn") {}))}))))) vec)))

(defn usage []
  (println "usage: task_board_runner.bb <wait-list|wait-audit|wait-reserve BOXP-N (--until ISO|--for BOXP-M[,..]) [--deadline ISO] --assignee AGENT --by NAME|wait-cancel BOXP-N --by NAME [--to blocked|ready]|waiting-migrate [--revert] [--apply] [--ticket BOXP-N]... [--limit N]|recheck-list|recheck-reserve BOXP-N --at ISO --assignee AGENT --by NAME|recheck-cancel BOXP-N --by NAME|recheck-audit|tick [--ticket BOXP-N]|loop|sync|prepare-shutdown|recover|prune-workspaces [--dry-run]|reclaim-generated [--dry-run]|workspace-metrics [--since-hours N]|criteria-trial-report|localllm-migrate-markers [--apply]|gate-budget-status BOXP-N|gate-budget-exclude-pr BOXP-N owner/repo#N --by NAME|gate-budget-grant <BOXP-N|owner/repo#N> --amount N --by NAME|quota-reprobe ROUTE>")
  (System/exit 2))

(defn arg-value [args flag]
  (let [idx (.indexOf args flag)]
    (when (>= idx 0) (nth args (inc idx)))))

(declare run-tests*!)

(defn run-tests! []
  ;; BOXP-270: the lifecycle self-tests below drive the real finish path, whose
  ;; outbox hook would otherwise write TEST-* events into the operator's live
  ;; CODEX_TASK_BOARD_ROOT when the suite runs on a host. Keep the suite pure.
  (with-redefs [root (let [dir (str (fs/create-temp-dir))] (constantly dir))
                vault (let [dir (str (fs/create-temp-dir))] (constantly dir))
                record-task-board-event! (fn [& _] nil)
                record-ai-ops-event! (fn [& _] nil)
                record-ai-ops-gate! (fn [& _] nil)
                ;; The live quota snapshot must not decide whether self-test cards start.
                provider-quota-status (fn [_] nil)
                ;; BOXP-708: self-tests never start the real CLI for a re-observation.
                quota-reprobe! (fn [& _] nil)
                quota-reprobe-sync? (atom true)]
    (run-tests*!)))

(defn run-tests*! []
  (let [failures (atom [])]
    (let [now (java.time.Instant/parse "2026-11-13T00:00:00Z")
          check (fn [label ok] (if ok (println (str "PASS: " label)) (do (println (str "FAIL: " label)) (swap! failures conj label))))
          plan #(recheck-plan %1 %2 %3 %4 now)]
      (check "recheck marker offset" (= "2026-11-13T01:00:00Z" (recheck-at-marker "task_board_recheck_at: 2026-11-13T10:00:00+09:00")))
      (check "recheck marker duplicate" (nil? (recheck-at-marker "TASK_BOARD_RECHECK_AT: 2026-11-13T01:00:00Z\nTASK_BOARD_RECHECK_AT: invalid")))
      (check "recheck marker invalid" (nil? (recheck-at-marker "TASK_BOARD_RECHECK_AT: bad")))
      (check "recheck agent" (= :agent (:kind (plan nil "run" "agent-recoverable" "2026-11-13T01:00:00Z"))))
      (check "recheck fallback" (= :fallback (:kind (plan nil "run" "external-hold" nil))))
      (check "recheck owner" (some? (:note (plan nil "run" "owner-decision" "2026-11-13T01:00:00Z"))))
      (check "recheck chain" (= 2 (:chain (plan {:state :consumed :chain 1 :consumed-run-id "run"} "run" "external-hold" nil))))
      (check "recheck limit" (some? (:note (plan {:state :consumed :chain (recheck-max-chain) :consumed-run-id "run"} "run" "external-hold" nil)))))
    (let [db (atom {}) fm (atom {:status "blocked" :assignee "boxp" :board_rev "r1"})
          card (atom {:ticket-id "BOXP-1" :status "blocked" :line "assignee::boxp rev::r1"})
          locked (atom false) notes (atom [])
          check (fn [label ok] (if ok (println (str "PASS: " label)) (do (println (str "FAIL: " label)) (swap! failures conj label))))
          reset-reservation #(reset! db {"BOXP-1" {:id "rc-test" :ticket "BOXP-1" :state :pending :due % :board-rev "r1" :resume-assignee "codex"}})]
      (with-redefs [with-ticket-lock-guard (fn [_ f] (f)) with-recheck-lock (fn [f] (f)) read-rechecks (fn [] @db) write-rechecks! #(reset! db %)
                    ticket-path (constantly "ticket") lock-path (constantly "lock") board-path (constantly "board")
                    fs/exists? (fn [p] (if (= "lock" (str p)) @locked true))
                    ticket-frontmatter (fn [_] @fm) read-lines (constantly []) parse-board-cards (fn [_] [@card])
                    move-card! (fn [& _] nil) update-frontmatter! (fn [_ values] (swap! fm merge values))
                    append-note! (fn [_ note] (swap! notes conj note)) new-rev (constantly "r2")
                    in-flight-futures (atom {})]
        (reset-reservation "2999-01-01T00:00:00Z") (sweep-rechecks!)
        (check "recheck future untouched" (= :pending (get-in @db ["BOXP-1" :state])))
        (reset-reservation "2020-01-01T00:00:00Z") (reset! locked true) (sweep-rechecks!)
        (check "recheck lock waits" (= :pending (get-in @db ["BOXP-1" :state])))
        (reset! locked false) (sweep-rechecks!)
        (check "recheck fires" (= :fired (get-in @db ["BOXP-1" :state])))
        (check "recheck consumed matching revision" (consume-recheck! "BOXP-1" "r2" "run-2"))
        (check "recheck mismatch does not consume" (not (consume-recheck! "BOXP-1" "r1" "run-3")))
        (doseq [[label new-fm new-card] [["revision" {:board_rev "changed"} {}]
                                          ["assignee" {:assignee "other"} {}]
                                          ["lane" {:status "ready"} {}]]]
          (reset! fm (merge {:status "blocked" :assignee "boxp" :board_rev "r1"} new-fm))
          (reset! card (merge {:ticket-id "BOXP-1" :status "blocked" :line "assignee::boxp rev::r1"} new-card))
          (reset-reservation "2020-01-01T00:00:00Z") (sweep-rechecks!)
          (check (str "recheck superseded " label) (= :superseded (get-in @db ["BOXP-1" :state]))))))
    (let [clears (atom 0) fired (atom true)]
      (with-redefs [consume-recheck! (fn [& _] @fired) clear-continuation-budget! (fn [_] (swap! clears inc))]
        (prepare-blocked-retry! "BOXP-1" "rev" "run")
        (when-not (zero? @clears) (swap! failures conj "reserved retry clears budget"))
        (reset! fired false)
        (prepare-blocked-retry! "BOXP-1" "rev" "run")
        (if (= 1 @clears) (println "PASS: blocked retry budget behavior") (swap! failures conj "manual retry does not clear budget"))))
    ;; BOXP-883: Waiting lane, cases from the spec (vault Projects/task-board-waiting-lane/spec.md 4).
    ;; The orders of the state machine are replayed from the Lean model
    ;; (tests/codex-workspace/task-board-wait-trace-test.bb); these are the cases outside it.
    (let [check (fn [label ok] (if ok (println (str "PASS: " label)) (do (println (str "FAIL: " label)) (swap! failures conj label))))
          t0 (java.time.Instant/parse "2026-12-01T00:00:00Z")
          clk (atom t0) events (atom [])
          hrs #(str (.plusSeconds @clk (* 3600 %)))
          fm-text (fn [id status assignee rev] (str "---\nid: " id "\nstatus: " status "\nassignee: " assignee "\nboard_rev: " rev "\n---\n\n# " id "\n\n## Notes\n\n"))
          card-line (fn [id status assignee rev] (str "- [ ] [[Tickets/" id "|" id ": t]] #ticket status::" status " assignee::" assignee " rev::" rev))
          setup! (fn [waiting-heading? cards]
                   (fs/delete-tree (str (fs/path (vault) "Tickets"))) (fs/create-dirs (fs/path (vault) "Tickets")) (fs/create-dirs (fs/path (vault) "Boards"))
                   (with-recheck-lock #(write-rechecks! {}))
                   (fs/delete-if-exists (run-epoch-path))
                   (reset! clk t0) (reset! events []) (reset! waiting-orphans {})
                   (doseq [[id status assignee rev] cards] (spit (str (ticket-path id)) (fm-text id status assignee rev)))
                   (spit (str (board-path))
                         (str/join "\n" (concat ["# Task Board" ""]
                                                (mapcat (fn [[lane status]]
                                                          (when (or waiting-heading? (not= "Waiting" lane))
                                                            (concat [(str "## " lane) ""]
                                                                    (for [[id s a r] cards :when (= s status)] (card-line id s a r)) [""])))
                                                        [["Ready" "ready"] ["In Progress" "in-progress"] ["Waiting" "waiting"] ["Blocked" "blocked"] ["Done" "done"]])))))
          card-of #(first (board-cards-of %))
          rec-of #(get (with-recheck-lock read-rechecks) %)
          refusal (fn [f] (try (f) nil (catch clojure.lang.ExceptionInfo e (when (= :wait-refused (:type (ex-data e))) (.getMessage e)))))
          notes-of #(slurp (str (ticket-path %)))
          ;; The real record-wait-event! over an outbox that fails `fail` times first.
          real-record-wait-event! record-wait-event!
          with-event-record! (fn [fail thunk]
                               (when-not @events-module-loaded? (throw (ex-info "events module not loaded" {})))
                               (with-redefs-fn {#'record-wait-event! real-record-wait-event!
                                                (resolve 'task-board-events/record-event!)
                                                (fn [{:keys [ticket-id event-id]}]
                                                  (if (pos? @fail)
                                                    (do (swap! fail dec) (throw (ex-info "outbox down" {})))
                                                    (swap! events conj [ticket-id event-id])))}
                                 thunk))]
      (with-redefs [now (fn [] @clk)
                    record-wait-event! (fn [ticket id] (swap! events conj [ticket id]))]
        (check "waiting: candidate-action never starts a Waiting card"
               (every? nil? (map #(candidate-action {:lane "Waiting" :status "waiting"} %)
                                 (concat (keys assignee->model) claude-roles ["localllm" "boxp"]))))
        (check "waiting: leaving Waiting drops the wait summary"
               (let [l (normalize-card-line "- [ ] x status::waiting wait::BOXP-2 rev::a" "ready")]
                 (and (not (str/includes? l "wait::")) (str/includes? l "status::ready"))))
        (check "waiting: the summary stays in Waiting"
               (str/includes? (normalize-card-line "- [ ] x status::waiting wait::BOXP-2" "waiting") "wait::BOXP-2"))
        ;; E9 / E10 / spec 3: conditions the runner cannot accept are refused (Blocked side).
        (setup! true [["BOXP-1" "blocked" "boxp" "r0"] ["BOXP-2" "in-progress" "boxp" "d0"] ["BOXP-3" "blocked" "boxp" "c0"]])
        (let [plan #(wait-plan (with-recheck-lock read-rechecks) "BOXP-1" % @clk)]
          (check "E9 too soon" (:error (plan {:until (str (.plusSeconds @clk 180))})))
          (check "E9 too late" (:error (plan {:until (hrs (* 24 30))})))
          (check "E9 unreadable" (:error (plan {:until "tomorrow"})))
          (check "E9 offset accepted" (= [{:kind :time :at "2026-12-01T03:00:00Z"}] (:conditions (plan {:until "2026-12-01T12:00:00+09:00"}))))
          (check "spec 3: no condition" (:error (plan {})))
          (check "spec 3: deadline without a dependency" (:error (plan {:until (hrs 1) :deadline (hrs 3)})))
          (check "spec 3: self dependency" (:error (plan {:for "BOXP-1"})))
          (check "spec 3: missing dependency" (:error (plan {:for "BOXP-99"})))
          (check "spec 3: more than 5 dependencies" (:error (plan {:for "BOXP-2,BOXP-3,BOXP-4,BOXP-5,BOXP-6,BOXP-7"})))
          (check "spec 3: default deadline is 14 days" (= (hrs (* 24 14)) (:deadline (plan {:for "BOXP-2"}))))
          (check "spec 3: deadline at least 1 hour" (:error (plan {:for "BOXP-2" :deadline (str (.plusSeconds @clk 1800))})))
          (check "spec 3: deadline after the time condition" (:error (plan {:for "BOXP-2" :until (hrs 5) :deadline (hrs 4)}))))
        (check "R7: refused without a board Waiting heading"
               (do (setup! false [["BOXP-1" "blocked" "boxp" "r0"]])
                   (some? (refusal #(wait-reserve! "BOXP-1" {:until (hrs 1) :assignee "claude-opus" :by "t"})))))
        (check "R7: refused for an In Progress ticket"
               (do (setup! true [["BOXP-1" "in-progress" "claude-opus" "r0"]])
                   (some? (refusal #(wait-reserve! "BOXP-1" {:until (hrs 1) :assignee "claude-opus" :by "t"})))))
        ;; E10: the later of two tickets waiting for each other is refused.
        (setup! true [["BOXP-1" "blocked" "boxp" "r0"] ["BOXP-2" "blocked" "boxp" "d0"]])
        (wait-reserve! "BOXP-2" {:for "BOXP-1" :assignee "claude-opus" :by "t"})
        (check "E10 cycle refused" (some? (refusal #(wait-reserve! "BOXP-1" {:for "BOXP-2" :assignee "claude-opus" :by "t"}))))
;; BOXP-996 (spec 15): a wait request a Hermes conversation wrote into the
        ;; frontmatter is applied once by the runner's own wait-reserve.
        (let [request! (fn [id kvs] (update-frontmatter! id {:wait_request (str/join ";" (for [[k v] kvs] (str k "=" v)))}))
              result-of #(task-board-kv (:wait_request_result (ticket-frontmatter %)))
              at (str @clk)]
          (setup! true [["BOXP-1" "blocked" "boxp" "r0"] ["BOXP-2" "ready" "claude-opus" "s0"] ["BOXP-3" "in-progress" "boxp" "c0"]])
          (request! "BOXP-1" [["id" "wr-1"] ["until" (hrs 2)] ["assignee" "claude-opus"] ["by" "hermes-agent"] ["reply" "x1"] ["rev" "r0"] ["at" at]])
          (request! "BOXP-2" [["id" "wr-2"] ["for" "BOXP-3"] ["assignee" "claude-sonnet"] ["by" "hermes-agent"] ["rev" "s0"] ["at" at]])
          (check "BOXP-996: a pending request on a Ready card holds it from the run candidates"
                 (wait-request-holds? (ticket-frontmatter "BOXP-2") @clk))
          (apply-wait-requests!)
          (check "BOXP-996: a Blocked (boxp) request enters Waiting with the resume assignee"
                 (let [c (card-of "BOXP-1") r (rec-of "BOXP-1")]
                   (and (= "waiting" (:status c)) (= "claude-opus" (attr-value (:line c) "assignee"))
                        (= "wr-1" (:request r)) (= [{:kind :time :at (hrs 2)}] (:conditions r)) (= :pending (:state r)))))
          (check "BOXP-996: the result names the wait record"
                 (let [res (result-of "BOXP-1")] (and (= "wr-1" (get res "id")) (= "applied" (get res "state")) (= (:id (rec-of "BOXP-1")) (get res "wait")))))
          (check "BOXP-996: a Ready dependency request enters Waiting"
                 (and (= "waiting" (:status (card-of "BOXP-2"))) (= [{:kind :ticket :id "BOXP-3"}] (:conditions (rec-of "BOXP-2")))
                      (= "applied" (get (result-of "BOXP-2") "state"))))
          (check "BOXP-996: a resolved request no longer holds the card" (not (wait-request-holds? (ticket-frontmatter "BOXP-2") @clk)))
          (check "BOXP-996: the Notes line is written once and a second tick changes nothing"
                 (let [before [(notes-of "BOXP-1") (rec-of "BOXP-1") (slurp (str (board-path)))]]
                   (apply-wait-requests!)
                   (and (= before [(notes-of "BOXP-1") (rec-of "BOXP-1") (slurp (str (board-path)))])
                        (= 1 (count (re-seq #"待機登録依頼 wr-1 を適用" (notes-of "BOXP-1")))))))
          ;; refusals: the card stays, the result says why
          (setup! true [["BOXP-1" "blocked" "boxp" "r0"] ["BOXP-2" "ready" "claude-opus" "s0"] ["BOXP-4" "blocked" "boxp" "d0"]
                        ["BOXP-5" "blocked" "claude-opus" "e0"] ["BOXP-6" "blocked" "boxp" "f0"]])
          (request! "BOXP-1" [["id" "wr-3"] ["until" (hrs 2)] ["assignee" "claude-opus"] ["by" "h"] ["rev" "old"] ["at" at]])
          (request! "BOXP-2" [["id" "wr-4"] ["until" (str (.plusSeconds @clk 180))] ["assignee" "claude-opus"] ["by" "h"] ["rev" "s0"] ["at" at]])
          (request! "BOXP-4" [["id" "wr-5"] ["until" (hrs 5)] ["assignee" "claude-opus"] ["by" "h"] ["rev" "d0"] ["at" (str (.minusSeconds @clk 7200))]])
          (request! "BOXP-5" [["id" "wr-6"] ["until" (hrs 5)] ["assignee" "claude-opus"] ["by" "h"] ["rev" "e0"] ["at" at]])
          (request! "BOXP-6" [["id" "wr-7"] ["until" (hrs 5)] ["assignee" "boxp"] ["by" "h"] ["rev" "f0"] ["at" at]])
          (let [before (slurp (str (board-path)))]
            (apply-wait-requests!)
            (check "BOXP-996: refused requests leave the board as it was" (= before (slurp (str (board-path))))))
          (check "BOXP-996: a request older than the card's revision is refused as stale" (= ["refused" "stale"] (map (result-of "BOXP-1") ["state" "reason"])))
          (check "BOXP-996: a condition wait-plan refuses is refused" (= "refused" (get (result-of "BOXP-2") "state")))
          (check "BOXP-996: a request past its TTL is refused as expired" (= ["refused" "expired"] (map (result-of "BOXP-4") ["state" "reason"])))
          (check "BOXP-996: a Blocked card of an agent is refused (R7)" (= "refused" (get (result-of "BOXP-5") "state")))
          (check "BOXP-996: an unsupported resume assignee is refused" (= "refused" (get (result-of "BOXP-6") "state")))
          (check "BOXP-996: no wait record is made for a refused request" (every? #(nil? (rec-of %)) ["BOXP-1" "BOXP-2" "BOXP-4" "BOXP-5" "BOXP-6"]))
          (check "BOXP-996: a refusal is written to Notes once"
                 (do (apply-wait-requests!) (= 1 (count (re-seq #"待機登録依頼 wr-3 を拒否" (notes-of "BOXP-1"))))))
          ;; interrupted after wait-reserve and before the result: the next tick only records it
          (setup! true [["BOXP-1" "blocked" "boxp" "r0"]])
          (request! "BOXP-1" [["id" "wr-8"] ["until" (hrs 2)] ["assignee" "claude-opus"] ["by" "h"] ["rev" "r0"] ["at" at]])
          (wait-reserve! "BOXP-1" {:until (hrs 2) :assignee "claude-opus" :by "h" :request "wr-8"})
          (let [r (rec-of "BOXP-1")]
            (apply-wait-requests!)
            (check "BOXP-996: an applied request interrupted before its result is recorded as applied, not twice"
                   (and (= r (rec-of "BOXP-1")) (= ["applied" (:id r)] (map (result-of "BOXP-1") ["state" "wait"]))
                        (= 1 (count (re-seq #"待機記録: id=" (notes-of "BOXP-1")))))))
          ;; codex review of arch#16091: a request written after the candidates were
          ;; read (before the run lock) wins over the start; the start claim and the
          ;; helper's request exclude each other under the shared ticket lock.
          (setup! true [["BOXP-2" "ready" "claude-opus" "s0"] ["BOXP-7" "ready" "claude-opus" "g0"]])
          (let [stale-card (card-of "BOXP-2")
                calls (atom [])]
            (request! "BOXP-2" [["id" "wr-10"] ["until" (hrs 2)] ["assignee" "claude-opus"] ["by" "h"] ["rev" "s0"] ["at" at]])
            (check "BOXP-996: the start claim refuses a ticket with a pending request and writes nothing"
                   (let [before (slurp (str (ticket-path "BOXP-2")))]
                     (and (= :wait-request-pending (try (claim-run-start! "BOXP-2") nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))
                          (= before (slurp (str (ticket-path "BOXP-2")))))))
            (check "BOXP-996: the start claim of a ticket without a request marks it in-progress"
                   (and (do (claim-run-start! "BOXP-7") true) (= "in-progress" (:status (ticket-frontmatter "BOXP-7")))))
            (with-redefs [resume-assignment-gate! (fn [& _] false)
                          provider-quota-hold! (fn [& _] false)
                          stagnation-review-hold! (fn [& _] false)
                          acquire-lock! (fn [& _] {:run-id "run-x"})
                          resume-assignment-check! (fn [& _] false)
                          write-assignment-run! (fn [& _] true)
                          reserve-gate-budget-run! (fn [& _] true)
                          clear-assignment-run! (fn [& _] (swap! calls conj :clear))
                          release-lock! (fn [& _] (swap! calls conj :release))
                          heartbeat! (fn [& _] (future nil))
                          lifecycle-commit-owner? (fn [& _] true)
                          run-agent! (fn [& _] (swap! calls conj :started) (throw (ex-info "started" {})))
                          log! (fn [& _] nil)]
              (try (process-card-inner! stale-card) (catch Exception e (swap! calls conj [:thrown (.getMessage e)]))))
            (check "BOXP-996: a run whose card was read before the request does not start"
                   (and (= [:clear :release] @calls) (= "ready" (:status (card-of "BOXP-2")))
                        (= "ready" (:status (ticket-frontmatter "BOXP-2")))))
            (apply-wait-requests!)
            (check "BOXP-996: the next tick applies that request"
                   (and (= "waiting" (:status (card-of "BOXP-2"))) (= "applied" (get (result-of "BOXP-2") "state")))))
          (setup! true [["BOXP-2" "ready" "claude-opus" "s0"]])
          (request! "BOXP-2" [["id" "wr-11"] ["until" (hrs 2)] ["assignee" "claude-opus"] ["by" "h"] ["rev" "s0"] ["at" (str (.minusSeconds @clk 7200))]])
          (check "BOXP-996: an expired request does not hold the start"
                 (do (claim-run-start! "BOXP-2") (= "in-progress" (:status (ticket-frontmatter "BOXP-2")))))
          ;; codex review of arch#16091 head 211e18c (spec 15「P0/P1 への対応」).
          ;; P0: an `at` that cannot be read, overflows with the TTL or lies in the
          ;; future neither throws nor holds the card, and is refused as invalid-at.
          (setup! true [["BOXP-2" "ready" "claude-opus" "s0"] ["BOXP-4" "ready" "claude-opus" "d0"]
                        ["BOXP-5" "ready" "claude-opus" "e0"] ["BOXP-6" "ready" "claude-opus" "f0"]])
          (request! "BOXP-2" [["id" "wr-12"] ["until" (hrs 2)] ["assignee" "claude-opus"] ["by" "h"] ["rev" "s0"] ["at" "+1000000000-12-31T23:59:59Z"]])
          (request! "BOXP-4" [["id" "wr-13"] ["until" (hrs 2)] ["assignee" "claude-opus"] ["by" "h"] ["rev" "d0"] ["at" (str (.plusSeconds @clk 3600))]])
          (request! "BOXP-5" [["id" "wr-14"] ["until" (hrs 2)] ["assignee" "claude-opus"] ["by" "h"] ["rev" "e0"] ["at" "yesterday"]])
          (request! "BOXP-6" [["id" "wr-15"] ["until" (hrs 2)] ["assignee" "claude-opus"] ["by" "h"] ["rev" "f0"] ["at" (str (.plusSeconds @clk 60))]])
          (check "BOXP-996: an at past the Instant range neither throws nor holds the card"
                 (false? (try (wait-request-holds? (ticket-frontmatter "BOXP-2") @clk) (catch Exception _ :thrown))))
          (check "BOXP-996: an at an hour ahead does not hold the card" (false? (wait-request-holds? (ticket-frontmatter "BOXP-4") @clk)))
          (check "BOXP-996: an unreadable at does not hold the card" (false? (wait-request-holds? (ticket-frontmatter "BOXP-5") @clk)))
          (check "BOXP-996: an at within the clock skew still holds the card" (wait-request-holds? (ticket-frontmatter "BOXP-6") @clk))
          (check "BOXP-996: the start claim does not throw for an at past the Instant range"
                 (= "in-progress" (try (claim-run-start! "BOXP-2") (:status (ticket-frontmatter "BOXP-2")) (catch Exception _ :thrown))))
          (end-run-start! "BOXP-2")
          (update-frontmatter! "BOXP-2" {:status "ready"})
          (apply-wait-requests!)
          (check "BOXP-996: requests with a bad at are refused as invalid-at"
                 (every? #(= ["refused" "invalid-at"] (map (result-of %) ["state" "reason"])) ["BOXP-2" "BOXP-4" "BOXP-5"]))
          (check "BOXP-996: a request with a bad at leaves the card in Ready"
                 (every? #(and (= "ready" (:status (card-of %))) (nil? (rec-of %))) ["BOXP-2" "BOXP-4" "BOXP-5"]))
          ;; P1 (replicas): a request made before the run started (an older run
          ;; epoch, e.g. on another replica) is refused as run-started once, and is
          ;; not applied after the run.
          (setup! true [["BOXP-3" "ready" "claude-opus" "c0"]])
          (claim-run-start! "BOXP-3") (move-card! "BOXP-3" "in-progress") (end-run-start! "BOXP-3")
          (check "BOXP-996: the start claim gives the ticket a new run epoch"
                 (let [e (:run_epoch (ticket-frontmatter "BOXP-3"))]
                   (and (str/starts-with? (str e) "re-") (= e (get (read-run-epochs) "BOXP-3")))))
          (request! "BOXP-3" [["id" "wr-16"] ["until" (hrs 2)] ["assignee" "claude-opus"] ["by" "h"] ["rev" "c0"] ["at" at]])
          (let [before (slurp (str (board-path)))]
            (apply-wait-requests!)
            (apply-wait-requests!)
            (check "BOXP-996: a request of an older run epoch is refused as run-started"
                   (and (= ["refused" "run-started"] (map (result-of "BOXP-3") ["state" "reason"]))
                        (= before (slurp (str (board-path)))) (nil? (rec-of "BOXP-3"))
                        (= 1 (count (re-seq #"待機登録依頼 wr-16 を拒否" (notes-of "BOXP-3")))))))
          ;; codex review of arch#16091 head ea0887e: the lane of a board snapshot
          ;; read before the run returned the card to Ready (same revision) never
          ;; closes a request made after that run; it carries the current epoch.
          (let [epoch (:run_epoch (ticket-frontmatter "BOXP-3"))]
            (move-card! "BOXP-3" "ready") (update-frontmatter! "BOXP-3" {:status "ready"})
            (request! "BOXP-3" [["id" "wr-17"] ["for" "BOXP-9"] ["assignee" "claude-opus"] ["by" "h"] ["rev" "c0"] ["epoch" epoch] ["at" at]])
            (spit (str (ticket-path "BOXP-9")) (fm-text "BOXP-9" "ready" "claude-opus" "z0"))
            (check "BOXP-996: a current-epoch request read with a stale In Progress lane stays pending"
                   (and (nil? (apply-wait-request! "BOXP-3" "in-progress"))
                        (= "wr-16" (get (result-of "BOXP-3") "id")) (wait-request-holds? (ticket-frontmatter "BOXP-3") @clk)))
            (apply-wait-requests!)
            (check "BOXP-996: the next tick applies the request made after the run"
                   (and (= ["wr-17" "applied"] (map (result-of "BOXP-3") ["id" "state"]))
                        (= "waiting" (:status (card-of "BOXP-3"))) (= [{:kind :ticket :id "BOXP-9"}] (:conditions (rec-of "BOXP-3"))))))
          ;; a sync that rolls the ticket back (no run_epoch) cannot revive an old
          ;; request: the runner-local epoch is compared and written back.
          (setup! true [["BOXP-3" "ready" "claude-opus" "c0"]])
          (claim-run-start! "BOXP-3") (end-run-start! "BOXP-3")
          (spit (str (ticket-path "BOXP-3")) (fm-text "BOXP-3" "ready" "claude-opus" "c0"))
          (request! "BOXP-3" [["id" "wr-18"] ["until" (hrs 2)] ["assignee" "claude-opus"] ["by" "h"] ["rev" "c0"] ["at" at]])
          (apply-wait-requests!)
          (check "BOXP-996: a ticket rolled back by a sync still refuses a request of the old epoch"
                 (and (= ["refused" "run-started"] (map (result-of "BOXP-3") ["state" "reason"])) (nil? (rec-of "BOXP-3"))
                      (= (get (read-run-epochs) "BOXP-3") (:run_epoch (ticket-frontmatter "BOXP-3")))))
          (setup! true [["BOXP-7" "ready" "claude-opus" "g0"]])
          (request! "BOXP-7" [["id" "wr-19"] ["until" (hrs 2)] ["assignee" "claude-opus"] ["by" "h"] ["rev" "g0"] ["at" at]])
          (check "BOXP-996: a refused start claim makes no run epoch"
                 (and (= :wait-request-pending (try (claim-run-start! "BOXP-7") nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))
                      (nil? (get (read-run-epochs) "BOXP-7")) (nil? (:run_epoch (ticket-frontmatter "BOXP-7")))))
          (end-run-start! "BOXP-7")
          ;; P1 (sync during the start): between the start claim and the card move the
          ;; status sync does not project the Ready card back onto the ticket.
          (setup! true [["BOXP-7" "ready" "claude-opus" "g0"]])
          (claim-run-start! "BOXP-7")
          (sync-ticket-statuses!)
          (check "BOXP-996: the status sync keeps a ticket the start has claimed in-progress"
                 (= "in-progress" (:status (ticket-frontmatter "BOXP-7"))))
          (end-run-start! "BOXP-7")
          (sync-ticket-statuses!)
          (check "BOXP-996: after the start window the sync projects the card again"
                 (= "ready" (:status (ticket-frontmatter "BOXP-7"))))
          ;; the flag off leaves requests unread
          (setup! true [["BOXP-1" "blocked" "boxp" "r0"]])
          (request! "BOXP-1" [["id" "wr-9"] ["until" (hrs 2)] ["assignee" "claude-opus"] ["by" "h"] ["rev" "r0"] ["at" at]])
          (with-redefs [wait-requests-enabled? (constantly false)]
            (apply-wait-requests!)
            (check "BOXP-996: with the flag off the request is not read"
                   (and (nil? (rec-of "BOXP-1")) (nil? (:wait_request_result (ticket-frontmatter "BOXP-1")))
                        (not (wait-request-holds? (ticket-frontmatter "BOXP-1") @clk)))))
          ;; codex review of arch#16091 head d169164 (P1): a refusal that may be a
          ;; passing observation (a finished run whose future is not yet reaped, a
          ;; sync between card and ticket) keeps the request pending; only the TTL
          ;; closes it (fail-closed default for the whole class).
          (setup! true [["BOXP-1" "ready" "claude-opus" "r0"] ["BOXP-2" "ready" "claude-opus" "s0"] ["BOXP-3" "in-progress" "boxp" "c0"]])
          (request! "BOXP-1" [["id" "wr-20"] ["for" "BOXP-3"] ["assignee" "claude-opus"] ["by" "h"] ["rev" "r0"] ["at" at]])
          (swap! in-flight-futures assoc "BOXP-1" (future :done))
          (apply-wait-requests!)
          (check "BOXP-996: a request read while a finished run is not yet reaped stays pending"
                 (and (nil? (:wait_request_result (ticket-frontmatter "BOXP-1"))) (nil? (rec-of "BOXP-1"))
                      (wait-request-holds? (ticket-frontmatter "BOXP-1") @clk)))
          (swap! in-flight-futures dissoc "BOXP-1")
          (apply-wait-requests!)
          (check "BOXP-996: the next tick after the reap applies it"
                 (and (= ["wr-20" "applied"] (map (result-of "BOXP-1") ["id" "state"])) (= "waiting" (:status (card-of "BOXP-1")))))
          (request! "BOXP-2" [["id" "wr-21"] ["until" (hrs 2)] ["assignee" "claude-opus"] ["by" "h"] ["rev" "s0"] ["at" at]])
          (update-frontmatter! "BOXP-2" {:status "blocked"})
          (apply-wait-requests!)
          (check "BOXP-996: a request read while card and ticket disagree (a sync) stays pending"
                 (and (nil? (:wait_request_result (ticket-frontmatter "BOXP-2"))) (nil? (rec-of "BOXP-2"))))
          (reset! clk (.plusSeconds @clk 7200))
          (apply-wait-requests!)
          (check "BOXP-996: a request kept pending is closed by its TTL"
                 (and (= ["refused" "expired"] (map (result-of "BOXP-2") ["state" "reason"])) (nil? (rec-of "BOXP-2"))))
          (reset! clk (.minusSeconds @clk 7200))
          ;; codex review of arch#16091 head d169164 (P0): an unreadable run-epochs
          ;; file never exits the runner; the epoch is not guessed.
          (setup! true [["BOXP-3" "ready" "claude-opus" "c0"] ["BOXP-4" "ready" "claude-opus" "d0"]])
          (claim-run-start! "BOXP-3") (end-run-start! "BOXP-3")
          (spit (str (run-epoch-path)) "{\"BOXP-3\" ")
          (let [epoch (:run_epoch (ticket-frontmatter "BOXP-3"))]
            (request! "BOXP-3" [["id" "wr-22"] ["until" (hrs 2)] ["assignee" "claude-opus"] ["by" "h"] ["rev" "c0"] ["epoch" epoch] ["at" at]])
            (check "BOXP-996: an unreadable run-epochs file reads as :unreadable" (= :unreadable (read-run-epochs)))
            (apply-wait-requests!)
            (check "BOXP-996: with an unreadable run-epochs file a request stays pending"
                   (and (nil? (:wait_request_result (ticket-frontmatter "BOXP-3"))) (nil? (rec-of "BOXP-3"))))
            (check "BOXP-996: a start claim with an unreadable run-epochs file succeeds and starts the file anew"
                   (and (nil? (try (claim-run-start! "BOXP-4") nil (catch Throwable e e)))
                        (map? (read-run-epochs)) (:reset-at (read-run-epochs))
                        (= (get (read-run-epochs) "BOXP-4") (:run_epoch (ticket-frontmatter "BOXP-4")))
                        (seq (filter #(str/includes? (str (fs/file-name %)) "run-epochs.unreadable-") (fs/list-dir (fs/parent (run-epoch-path)))))))
            (end-run-start! "BOXP-4")
            (apply-wait-requests!)
            (check "BOXP-996: a ticket that ran before the file was started anew keeps its request pending"
                   (and (nil? (current-run-epoch "BOXP-3" (ticket-frontmatter "BOXP-3")))
                        (nil? (:wait_request_result (ticket-frontmatter "BOXP-3"))) (nil? (rec-of "BOXP-3")))))
          (check "BOXP-996: a ticket never started keeps the empty epoch after the file was started anew"
                 (= "" (current-run-epoch "BOXP-9" {})))
          (fs/delete-if-exists (run-epoch-path)))
        ;; BOXP-883 S3: classification of a run's own result (spec 2 C2-C7, R10).
        (setup! true [["BOXP-1" "in-progress" "claude-opus" "r0"] ["BOXP-2" "in-progress" "boxp" "d0"]])
        (let [plan (fn [db result msg] (wait-result-plan db "BOXP-1" "run-2" result msg @clk))
              msg (fn [& ls] (str/join "\n" ls))]
          (check "S3 C3: waiting + until" (= [{:kind :time :at (hrs 1)}] (get-in (plan {} "waiting" (str "TASK_BOARD_WAIT_UNTIL: " (hrs 1))) [:wait :conditions])))
          (check "S3 C3: waiting + for gets the 14 day deadline"
                 (let [w (:wait (plan {} "waiting" "TASK_BOARD_WAIT_FOR: BOXP-2"))]
                   (and (= [{:kind :ticket :id "BOXP-2"}] (:conditions w)) (= (hrs (* 24 14)) (:deadline w)) (= :agent (:source w)))))
          (check "S3 C6: waiting without a condition" (= "wait-condition-invalid" (get-in (plan {} "waiting" "") [:block :category])))
          (check "S3 C6: a duplicated line is not guessed"
                 (= "wait-condition-invalid" (get-in (plan {} "waiting" (msg (str "TASK_BOARD_WAIT_UNTIL: " (hrs 1)) (str "TASK_BOARD_WAIT_UNTIL: " (hrs 2)))) [:block :category])))
          (check "S3 C6/E10: a cycle"
                 (= "wait-condition-invalid" (get-in (plan {"BOXP-2" {:lane :waiting :state :pending :conditions [{:kind :ticket :id "BOXP-1"}]}}
                                                           "waiting" "TASK_BOARD_WAIT_FOR: BOXP-2") [:block :category])))
          (check "S3 C4/E12: blocked + external-hold + recheck time"
                 (= :agent (get-in (plan {} "blocked" (msg "TASK_BOARD_WAIT_REASON: external-hold" (str "TASK_BOARD_RECHECK_AT: " (hrs 2)))) [:wait :source])))
          (check "S3 C4: blocked + agent-recoverable + recheck time"
                 (some? (:wait (plan {} "blocked" (msg "TASK_BOARD_WAIT_REASON: agent-recoverable" (str "TASK_BOARD_RECHECK_AT: " (hrs 2)))))))
          (check "S3 C2/E13: owner-decision wins" (nil? (plan {} "blocked" (msg "TASK_BOARD_WAIT_REASON: owner-decision" (str "TASK_BOARD_RECHECK_AT: " (hrs 2))))))
          (check "S3 C5 (review P1): external-hold without a time stays legacy Blocked"
                 (nil? (plan {} "blocked" "TASK_BOARD_WAIT_REASON: external-hold")))
          (check "S3 C7: other blocked stays legacy" (nil? (plan {} "blocked" "TASK_BOARD_WAIT_REASON: agent-recoverable")))
          (let [consumed {"BOXP-1" {:lane :waiting :state :consumed :consumed-run-id "run-2" :chain (recheck-max-chain)}}]
            (check "S3 R10: chain grows only from the run that consumed the record"
                   (and (= 2 (get-in (plan {"BOXP-1" {:state :consumed :consumed-run-id "run-2" :chain 1}} "waiting" (str "TASK_BOARD_WAIT_UNTIL: " (hrs 1))) [:wait :chain]))
                        (= 1 (get-in (plan {"BOXP-1" {:state :consumed :consumed-run-id "other" :chain 1}} "waiting" (str "TASK_BOARD_WAIT_UNTIL: " (hrs 1))) [:wait :chain]))))
            (check "S3 R10/E11: over the limit"
                   (and (= "wait-chain-limit" (get-in (plan consumed "waiting" (str "TASK_BOARD_WAIT_UNTIL: " (hrs 1))) [:block :category]))
                        (nil? (plan consumed "blocked" "TASK_BOARD_WAIT_REASON: external-hold")))))
          ;; BOXP-903 (spec 14, flag CODEX_TASK_BOARD_BLOCKED_OWNER_ONLY): expected
          ;; values come from the spec 14 table, not from the implementation.
          (check "BOXP-903: flag is off by default" (not (blocked-owner-only?)))
          ;; BOXP-903 第6段 (spec 14): the agent contract follows the flag. Expected
          ;; phrases come from the spec example, not from the implementation.
          (let [off-s3 (with-redefs [waiting-lane-enabled? (constantly true)] (str (result-marker-contract) (lane-contract)))
                on-s3 (with-redefs [waiting-lane-enabled? (constantly true) blocked-owner-only? (constantly true)]
                        (str (result-marker-contract) (lane-contract)))
                legacy (with-redefs [waiting-lane-enabled? (constantly false) blocked-owner-only? (constantly true)]
                         (result-marker-contract))]
            (check "BOXP-903 第6段: flag on says an overdue dependency returns to the agent as Ready"
                   (and (str/includes? on-s3 "hands the card back to you as Ready")
                        (not (str/includes? on-s3 "goes to the Owner instead"))))
            (check "BOXP-903 第6段: flag on reserves blocked for what only the Owner can clear"
                   (and (str/includes? on-s3 "only the Owner can act")
                        (not (str/includes? on-s3 "an external dependency,"))
                        (str/includes? on-s3 "TASK_BOARD_RESULT: waiting")
                        (str/includes? on-s3 "TASK_BOARD_WAIT_REASON: owner-decision")))
            (check "BOXP-903 第6段: flag on sends a timeless external wait to blocked external-hold (C5 24h), never a conditionless waiting"
                   (and (str/includes? on-s3 "TASK_BOARD_WAIT_REASON: external-hold and no time")
                        (str/includes? on-s3 "24-hour recheck")
                        (str/includes? on-s3 "Never return waiting without a time or ticket condition")
                        (not (str/includes? on-s3 "is waiting, not blocked: give a time if you know one"))))
            (check "BOXP-903 第6段: flag off keeps the S3 wording"
                   (and (str/includes? off-s3 "goes to the Owner instead")
                        (str/includes? off-s3 "an external dependency,")
                        (str/includes? off-s3 "the Owner or an outside person must act")
                        (not (str/includes? off-s3 "hands the card back to you as Ready"))))
            (check "BOXP-903 第6段: Waiting off keeps the legacy wording" (= legacy-result-marker-contract legacy)))
          (with-redefs [blocked-owner-only? (constantly true)]
            (let [consumed {"BOXP-1" {:lane :waiting :state :consumed :consumed-run-id "run-2" :chain (recheck-max-chain)}}]
              (check "BOXP-903 C5'/例(a): external-hold without a time waits 24h as fallback"
                     (= {:wait {:conditions [{:kind :time :at (hrs 24)}] :deadline nil :source :fallback :chain 1}}
                        (plan {} "blocked" "TASK_BOARD_WAIT_REASON: external-hold")))
              (check "BOXP-903 C5': external-hold with an out-of-range time also waits 24h"
                     (= [:fallback [{:kind :time :at (hrs 24)}]]
                        ((juxt :source :conditions) (:wait (plan {} "blocked" (msg "TASK_BOARD_WAIT_REASON: external-hold" (str "TASK_BOARD_RECHECK_AT: " (hrs (* 24 30)))))))))
              (check "BOXP-903 C5': external-hold with a valid time keeps the agent's time"
                     (= [:agent [{:kind :time :at (hrs 2)}]]
                        ((juxt :source :conditions) (:wait (plan {} "blocked" (msg "TASK_BOARD_WAIT_REASON: external-hold" (str "TASK_BOARD_RECHECK_AT: " (hrs 2))))))))
              (check "BOXP-903 C5'/例(a): the 6th consecutive fallback is wait-chain-limit"
                     (= "wait-chain-limit" (get-in (plan consumed "blocked" "TASK_BOARD_WAIT_REASON: external-hold") [:block :category])))
              (check "BOXP-903 T2: an unreadable waiting condition retries in 1h"
                     (= {:wait {:conditions [{:kind :time :at (hrs 1)}] :deadline nil :source :retry :chain 1}}
                        (plan {} "waiting" "")))
              (check "BOXP-903 T2: duplicated lines and a cycle also retry in 1h"
                     (= [:retry :retry]
                        [(get-in (plan {} "waiting" (msg (str "TASK_BOARD_WAIT_UNTIL: " (hrs 1)) (str "TASK_BOARD_WAIT_UNTIL: " (hrs 2)))) [:wait :source])
                         (get-in (plan {"BOXP-2" {:lane :waiting :state :pending :conditions [{:kind :ticket :id "BOXP-1"}]}}
                                       "waiting" "TASK_BOARD_WAIT_FOR: BOXP-2") [:wait :source])]))
              (check "BOXP-903 T2: over the limit stays wait-chain-limit"
                     (= "wait-chain-limit" (get-in (plan consumed "waiting" "") [:block :category])))
              (check "BOXP-903 据置/例(d): owner-decision and new-scope stay Blocked"
                     (every? nil? [(plan {} "blocked" "TASK_BOARD_WAIT_REASON: owner-decision")
                                   (plan {} "blocked" "TASK_BOARD_WAIT_REASON: new-scope")]))
              (check "BOXP-903 据置: agent-recoverable or no reason without a time stays Blocked"
                     (every? nil? [(plan {} "blocked" "TASK_BOARD_WAIT_REASON: agent-recoverable")
                                   (plan {} "blocked" "")]))
              (check "BOXP-903: a valid waiting result is unchanged"
                     (= :agent (get-in (plan {} "waiting" (str "TASK_BOARD_WAIT_UNTIL: " (hrs 1))) [:wait :source])))
              ;; T1/例(b): exit≠0 retries with the same assignee; a provider limit
              ;; that stopped it is never retried before its reset.
              (let [t1 (fn [db limit] (process-error-wait-plan db "BOXP-1" "run-2" limit @clk))
                    epoch (fn [h] (+ (.getEpochSecond @clk) (* 3600 h)))]
                (check "BOXP-903 T1/例(b): exit≠0 waits 1h as :retry"
                       (= {:wait {:conditions [{:kind :time :at (hrs 1)}] :deadline nil :source :retry :chain 1}}
                          (t1 {} nil)))
                (check "BOXP-903 T1: a rejected limit waits until its reset"
                       (= [{:kind :time :at (hrs 5)}] (get-in (t1 {} {:limit "five_hour" :scope :shared :resets-at (epoch 5)}) [:wait :conditions])))
                (check "BOXP-903 T1: a reset sooner than 1h (or unknown) still waits 1h"
                       (= [[{:kind :time :at (hrs 1)}] [{:kind :time :at (hrs 1)}]]
                          [(get-in (t1 {} {:limit "five_hour" :scope :shared :resets-at (epoch 0)}) [:wait :conditions])
                           (get-in (t1 {} {:limit "unknown" :scope :unknown}) [:wait :conditions])]))
                (check "BOXP-903 T1: a reset beyond 14 days stays legacy Blocked"
                       (nil? (t1 {} {:limit "seven_day" :scope :shared :resets-at (epoch (* 24 15))})))
                (check "BOXP-903 T1: the 6th consecutive failure is wait-chain-limit"
                       (= "wait-chain-limit" (get-in (t1 consumed nil) [:block :category])))
                (check "BOXP-903 T1: the chain grows only from the run that consumed the record"
                       (= [2 1] [(get-in (t1 {"BOXP-1" {:state :consumed :consumed-run-id "run-2" :chain 1}} nil) [:wait :chain])
                                 (get-in (t1 {"BOXP-1" {:state :consumed :consumed-run-id "other" :chain 1}} nil) [:wait :chain])])))))
          (check "BOXP-903 T1: flag off keeps exit≠0 on the legacy Blocked path"
                 (nil? (process-error-wait-plan {} "BOXP-1" "run-2" nil @clk))))
        ;; S3 R1: an entry interrupted after the write-ahead is finished by the
        ;; sweep only once the run's lock is gone, and never starts a run meanwhile.
        (setup! true [["BOXP-1" "in-progress" "claude-opus" "r0"]])
        (let [lock (lock-path "BOXP-1")]
          (fs/create-dirs (fs/parent lock)) (spit (str lock) "{}")
          (try (with-redefs [wait-fire-checkpoint! (fn [k] (when (= k :run-entry-write-ahead) (throw (ex-info "crash" {}))))]
                 (enter-wait-from-run! "BOXP-1" "run-1" "claude-opus" {:conditions [{:kind :time :at (hrs 1)}] :source :agent :chain 1}))
               (catch Exception _ nil))
          (check "S3 R1 interrupted: card left In Progress, record written ahead"
                 (and (= "in-progress" (:status (card-of "BOXP-1"))) (:reserve (rec-of "BOXP-1"))))
          (check "S3 R1 interrupted: not a run candidate" (not-any? #(= "BOXP-1" (:ticket-id %)) (candidate-cards)))
          (sweep-waits!)
          (check "S3 R1 interrupted: the sweep waits for the run's lock" (= "in-progress" (:status (card-of "BOXP-1"))))
          (fs/delete-if-exists lock)
          (sweep-waits!)
          (check "S3 R1 interrupted: finished to Waiting after the lock is gone"
                 (and (= "waiting" (:status (card-of "BOXP-1")) (:status (ticket-frontmatter "BOXP-1")))
                      (= "claude-opus" (attr-value (:line (card-of "BOXP-1")) "assignee"))
                      (= :pending (:state (rec-of "BOXP-1"))) (nil? (:reserve (rec-of "BOXP-1")))))
          (check "S3 R1: no notification" (empty? @events)))
        ;; S3: a failed entry leaves no valid record behind.
        (setup! true [["BOXP-1" "in-progress" "claude-opus" "r0"]])
        (try (with-redefs [wait-fire-checkpoint! (fn [k] (when (= k :reserve-card) (throw (ex-info "crash" {}))))]
               (enter-wait-from-run! "BOXP-1" "run-1" "claude-opus" {:conditions [{:kind :time :at (hrs 1)}] :source :agent :chain 1}))
             (catch Exception _ (abandon-wait-entry! "BOXP-1" "run-1")))
        (check "S3: abandoned entry is superseded" (= :superseded (:state (rec-of "BOXP-1"))))
        ;; BOXP-883 S4 (spec 12): waiting-migrate / --revert, examples (a)-(g).
        (let [legacy (fn [id kind due rev] {:id (str "rc-" id) :ticket id :kind kind :due due :chain 2
                                            :resume-assignee "claude-opus" :board-rev rev :run-id "run-1"
                                            :created-at "2026-11-30T00:00:00Z" :state :pending})
              seed! (fn [recs] (with-recheck-lock #(write-rechecks! (into {} (map (juxt :ticket identity)) recs))))
              snapshot (fn [] [(slurp (str (board-path))) (with-recheck-lock read-rechecks) (mapv #(when (fs/exists? (ticket-path %)) (slurp (str (ticket-path %)))) ["BOXP-1" "BOXP-2" "BOXP-3" "BOXP-4"])])]
          (setup! true [["BOXP-1" "blocked" "boxp" "r0"] ["BOXP-2" "blocked" "boxp" "r2"] ["BOXP-3" "blocked" "boxp" "other"] ["BOXP-4" "blocked" "boxp" "r4"]])
          (seed! [(legacy "BOXP-1" :agent (hrs 2) "r0") (legacy "BOXP-2" :fallback (hrs 20) "r2")
                  (legacy "BOXP-3" :agent (hrs 2) "r3") (legacy "BOXP-4" :agent (hrs 2) "r4")])
          (let [lock (lock-path "BOXP-4")] (fs/create-dirs (fs/parent lock)) (spit (str lock) "{}"))
          (let [before (snapshot) dry (waiting-migrate! {})]
            (check "S4 (a) dry-run lists the target and writes nothing"
                   (and (= ["BOXP-1"] (:migrate dry)) (not (:apply? dry)) (= before (snapshot))))
            (check "S4 (b)(c)(d) skipped with reasons"
                   (= {"BOXP-2" "fallback" "BOXP-3" "revision" "BOXP-4" "running"}
                      (into {} (map (juxt :ticket :reason)) (:skip dry))))
            (let [applied (waiting-migrate! {:apply? true}) r (rec-of "BOXP-1") c (card-of "BOXP-1") fm (ticket-frontmatter "BOXP-1")]
              (check "S4 A8 apply moves the same set as the dry-run" (= (:migrate dry) (:migrate applied)))
              (check "S4 (a) Waiting with the resume assignee, same id, time condition = old due"
                     (and (= "waiting" (:status c) (:status fm)) (= "claude-opus" (attr-value (:line c) "assignee") (:assignee fm))
                          (= "rc-BOXP-1" (:id r) (:wait_id fm)) (= :pending (:state r)) (wait-record? r) (= :migrated (:source r))
                          (= [{:kind :time :at (hrs 2)}] (:conditions r)) (nil? (:reserve r)) (= 2 (:chain r))
                          (= (:board-rev r) (card-rev c) (:board_rev fm)) (not= "r0" (:board-rev r))
                          (= "migrated" (:recheck_state fm))
                          (str/includes? (notes-of "BOXP-1") "[BOXP-883 移行]")))
              (check "S4 (a) untouched tickets stay as they were"
                     (and (= :pending (:state (rec-of "BOXP-2"))) (nil? (:lane (rec-of "BOXP-2"))) (= "blocked" (:status (card-of "BOXP-2")))
                          (= "blocked" (:status (card-of "BOXP-3"))) (= "blocked" (:status (card-of "BOXP-4")))))
              (check "S4 (a) no event, wait-audit clean" (and (empty? @events) (empty? (wait-audit))))
              (check "S4 (a) the log keeps before and after"
                     (str/includes? (slurp (str (fs/path (root) "metrics" "waiting-migrate.log"))) "rc-BOXP-1")))
            (check "S4 (e) a second apply changes nothing" (let [s (snapshot)] (and (empty? (:migrate (waiting-migrate! {:apply? true}))) (= s (snapshot)))))
            (reset! clk (.plusSeconds t0 (* 3 3600)))
            (sweep-waits!)
            (check "S4 (a) the old due resumes it once" (and (= :fired (:state (rec-of "BOXP-1"))) (= "ready" (:status (card-of "BOXP-1"))) (empty? @events))))
          (fs/delete-if-exists (lock-path "BOXP-4"))
          ;; --ticket / --limit: small batches.
          (setup! true [["BOXP-1" "blocked" "boxp" "r0"] ["BOXP-2" "blocked" "boxp" "r2"]])
          (seed! [(legacy "BOXP-1" :agent (hrs 2) "r0") (legacy "BOXP-2" :agent (hrs 2) "r2")])
          (check "S4 --ticket narrows" (= ["BOXP-2"] (:migrate (waiting-migrate! {:tickets #{"BOXP-2"}}))))
          (check "S4 --limit narrows" (= 1 (count (:migrate (waiting-migrate! {:limit 1})))))
          ;; An apply interrupted after the write-ahead is finished by the sweep.
          (try (with-redefs [wait-fire-checkpoint! (fn [k] (when (= k :migrate-write-ahead) (throw (ex-info "crash" {}))))]
                 (waiting-migrate! {:apply? true :tickets #{"BOXP-1"}}))
               (catch Exception _ nil))
          (check "S4 interrupted: not a run candidate" (not-any? #(= "BOXP-1" (:ticket-id %)) (candidate-cards)))
          (sweep-waits!)
          (check "S4 interrupted: the sweep finishes the move to Waiting"
                 (and (= "waiting" (:status (card-of "BOXP-1")) (:status (ticket-frontmatter "BOXP-1")))
                      (= :pending (:state (rec-of "BOXP-1"))) (nil? (:reserve (rec-of "BOXP-1")))))
          ;; (f) revert of a migrated record; (g) a ticket condition goes to the Owner.
          (setup! true [["BOXP-1" "blocked" "boxp" "r0"] ["BOXP-2" "blocked" "boxp" "r2"] ["BOXP-3" "in-progress" "codex" "c0"]])
          (seed! [(legacy "BOXP-1" :agent (hrs 2) "r0")])
          (waiting-migrate! {:apply? true})
          (wait-reserve! "BOXP-2" {:for "BOXP-3" :assignee "claude-opus" :by "t"})
          (let [before (snapshot) dry (waiting-migrate! {:revert? true})]
            (check "S4 revert dry-run writes nothing" (and (= ["BOXP-1"] (:revert dry)) (= ["BOXP-2"] (:owner dry)) (= before (snapshot))))
            (let [out (waiting-migrate! {:revert? true :apply? true}) r1 (rec-of "BOXP-1") c1 (card-of "BOXP-1") fm1 (ticket-frontmatter "BOXP-1")]
              (check "S4 (f) back to Blocked boxp and a legacy pending record, same id and due"
                     (and (= ["BOXP-1"] (:revert out)) (= "blocked" (:status c1) (:status fm1)) (= "boxp" (attr-value (:line c1) "assignee") (:assignee fm1))
                          (= "rc-BOXP-1" (:id r1)) (not (wait-record? r1)) (= :pending (:state r1)) (= :agent (:kind r1)) (= (hrs 2) (:due r1))
                          (= (:board-rev r1) (card-rev c1) (:board_rev fm1)) (= "pending" (:recheck_state fm1))))
              (check "S4 (g) a ticket condition goes to the Owner"
                     (and (= ["BOXP-2"] (:owner out)) (= "blocked" (:status (card-of "BOXP-2")) (:status (ticket-frontmatter "BOXP-2")))
                          (= :superseded (:state (rec-of "BOXP-2"))) (str/includes? (notes-of "BOXP-2") "[BOXP-883 切戻し]")))
              (check "S4 (j) only the Owner-bound revert notifies, once; nothing left in Waiting"
                     (and (= 1 (count @events)) (= "BOXP-2" (ffirst @events)) (empty? (wait-audit))
                          (str/includes? (notes-of "BOXP-2") "category=wait-reverted")))
              (waiting-migrate! {:revert? true :apply? true})
              (check "S4 (j) a second revert does not notify again" (= 1 (count @events)))
              (reset! clk (.plusSeconds t0 (* 3 3600)))
              (sweep-rechecks!)
              (check "S4 (f) the legacy rule resumes it" (and (= :fired (:state (rec-of "BOXP-1"))) (= "claude-opus" (:assignee (ticket-frontmatter "BOXP-1")))))))
          ;; An interrupted revert is finished by running it again.
          (setup! true [["BOXP-1" "blocked" "boxp" "r0"]])
          (seed! [(legacy "BOXP-1" :agent (hrs 2) "r0")])
          (waiting-migrate! {:apply? true})
          (try (with-redefs [wait-fire-checkpoint! (fn [k] (when (= k :revert-card) (throw (ex-info "crash" {}))))]
                 (waiting-migrate! {:revert? true :apply? true}))
               (catch Exception _ nil))
          (sweep-waits!)
          (waiting-migrate! {:revert? true :apply? true})
          (let [r (rec-of "BOXP-1") c (card-of "BOXP-1") fm (ticket-frontmatter "BOXP-1")]
            (check "S4 interrupted revert: a second run finishes it"
                   (and (= "blocked" (:status c) (:status fm)) (= "boxp" (:assignee fm)) (not (wait-record? r)) (= :pending (:state r))
                        (nil? (:revert r)) (= (:board-rev r) (card-rev c) (:board_rev fm)))))
          ;; (h) interrupted right after the write-ahead, old due passed: the sweep
          ;; neither fires nor starts a run; it finishes the revert (review P1).
          (let [crash-after-revert-write (fn [real] (fn [db] (real db) (when (get-in db ["BOXP-1" :revert]) (throw (ex-info "crash" {})))))]
            (setup! true [["BOXP-1" "blocked" "boxp" "r0"]])
            (seed! [(legacy "BOXP-1" :agent (hrs 2) "r0")])
            (waiting-migrate! {:apply? true})
            (try (with-redefs [write-rechecks! (crash-after-revert-write write-rechecks!)]
                   (waiting-migrate! {:revert? true :apply? true}))
                 (catch Exception _ nil))
            (reset! clk (.plusSeconds t0 (* 3 3600)))
            (check "S4 (h) a half-reverted ticket is not a run candidate" (not-any? #(= "BOXP-1" (:ticket-id %)) (candidate-cards)))
            (sweep-waits!)
            (let [r (rec-of "BOXP-1") c (card-of "BOXP-1") fm (ticket-frontmatter "BOXP-1")]
              (check "S4 (h) the sweep finishes the revert instead of firing"
                     (and (= "blocked" (:status c) (:status fm)) (= "boxp" (attr-value (:line c) "assignee") (:assignee fm))
                          (not (wait-record? r)) (= :pending (:state r)) (= (str (.plusSeconds t0 7200)) (:due r)) (nil? (:revert r))
                          (= (:board-rev r) (card-rev c) (:board_rev fm)) (empty? @events))))
            ;; (i) the Owner moved the card after the write-ahead: no legacy record over it.
            (setup! true [["BOXP-1" "blocked" "boxp" "r0"]])
            (seed! [(legacy "BOXP-1" :agent (hrs 2) "r0")])
            (waiting-migrate! {:apply? true})
            (try (with-redefs [write-rechecks! (crash-after-revert-write write-rechecks!)]
                   (waiting-migrate! {:revert? true :apply? true}))
                 (catch Exception _ nil))
            (move-card! "BOXP-1" "in-progress" "claude-opus" "owner-rev")
            (waiting-migrate! {:revert? true :apply? true})
            (let [r (rec-of "BOXP-1")]
              (check "S4 (i) no legacy record over a card the Owner moved"
                     (and (wait-record? r) (= :superseded (:state r)) (nil? (:revert r))
                          (= "in-progress" (:status (card-of "BOXP-1"))))))))
        ;; E14 + R1 shape: a dependency already Done fires on the next sweep; card, frontmatter and Notes.
        (setup! true [["BOXP-1" "blocked" "boxp" "r0"] ["BOXP-2" "done" "boxp" "d0"]])
        (let [r (wait-reserve! "BOXP-1" {:for "BOXP-2" :assignee "claude-opus" :by "t"})
              c (card-of "BOXP-1") fm (ticket-frontmatter "BOXP-1")]
          (check "R1: Waiting card with assignee, rev and summary"
                 (and (= "waiting" (:status c)) (= "claude-opus" (attr-value (:line c) "assignee"))
                      (= (:board-rev r) (card-rev c)) (= "BOXP-2" (attr-value (:line c) "wait"))))
          (check "R1: frontmatter" (and (= "waiting" (:status fm)) (= (:id r) (:wait_id fm)) (= "pending" (:wait_state fm))))
          (check "R1: no notification on entering Waiting" (empty? @events))
          (sweep-waits!)
          (check "E14 fires on the next sweep" (and (= "ready" (:status (card-of "BOXP-1"))) (= :fired (:state (rec-of "BOXP-1")))
                                                    (not (str/includes? (:line (card-of "BOXP-1")) "wait::"))))
          (check "R3: no notification on resuming" (empty? @events))
          (sweep-waits!)
          (check "R3: a fired record does not move the card again" (= "ready" (:status (card-of "BOXP-1")))))
        ;; E6: interrupted between the card and the frontmatter; the next sweep finishes, once.
        (setup! true [["BOXP-1" "blocked" "boxp" "r0"]])
        (wait-reserve! "BOXP-1" {:until (hrs 1) :assignee "claude-opus" :by "t"})
        (reset! clk (.plusSeconds t0 (* 3 3600)))
        (with-redefs [update-frontmatter! (fn [& _] (throw (ex-info "crash" {})))]
          (sweep-waits!))
        (check "E6 interrupted: card moved, record firing" (and (= "ready" (:status (card-of "BOXP-1"))) (= :firing (:state (rec-of "BOXP-1")))
                                                                (= "waiting" (:status (ticket-frontmatter "BOXP-1")))))
        (sweep-waits!)
        (let [r (rec-of "BOXP-1") fm (ticket-frontmatter "BOXP-1")]
          (check "E6 resumed: both sides at the fired revision" (and (= :fired (:state r)) (= "ready" (:status fm))
                                                                    (= (:fired-rev r) (:board_rev fm) (card-rev (card-of "BOXP-1")))))
          (check "E15: lateness recorded" (str/includes? (notes-of "BOXP-1") "超過=120分"))
          (check "R3.4: start consumes once" (and (consume-recheck! "BOXP-1" (:fired-rev r) "run-1")
                                                  (not (consume-recheck! "BOXP-1" (:fired-rev r) "run-2"))))
          (check "R3.4: consumed records the run" (= "run-1" (:consumed-run-id (rec-of "BOXP-1")))))
        ;; R9: the dependency's ticket file disappears -> Blocked at once, notified once.
        (setup! true [["BOXP-1" "blocked" "boxp" "r0"] ["BOXP-2" "in-progress" "boxp" "d0"]])
        (let [r (wait-reserve! "BOXP-1" {:for "BOXP-2" :assignee "claude-opus" :by "t"})]
          (fs/delete (ticket-path "BOXP-2"))
          (sweep-waits!) (sweep-waits!)
          (check "R9: missing dependency goes to Blocked/boxp" (and (= "blocked" (:status (card-of "BOXP-1"))) (= "boxp" (attr-value (:line (card-of "BOXP-1")) "assignee"))
                                                                   (= :expired (:state (rec-of "BOXP-1")))))
          (check "R9: one notification with the record id" (= [["BOXP-1" (str "BOXP-1-wait-" (:id r) "-blocked")]] @events))
          (check "N2: Notes carry the category for Kohako" (str/includes? (notes-of "BOXP-1") "category=wait-dependency-missing"))
          (check "N3: the event id fits the notify plugin pattern" (re-matches #".*-(review|blocked|done)" (second (first @events)))))
        ;; E3/R4 in the files: overdue dependency, no run, Notes once.
        (setup! true [["BOXP-1" "blocked" "boxp" "r0"] ["BOXP-2" "in-progress" "boxp" "d0"]])
        (wait-reserve! "BOXP-1" {:for "BOXP-2" :deadline (hrs 2) :assignee "claude-opus" :by "t"})
        (reset! clk (.plusSeconds t0 (* 3 3600)))
        (sweep-waits!) (sweep-waits!)
        (check "E3: deadline -> Blocked, one note, one event, no run dir"
               (and (= "blocked" (:status (card-of "BOXP-1"))) (= 1 (count @events))
                    (= 1 (count (re-seq #"category=wait-deadline-exceeded" (notes-of "BOXP-1"))))
                    (not (fs/exists? (fs/path (root) "runs" "BOXP-1")))))
        ;; BOXP-903 R4'/R9' (spec 14, flag on): expected values from the spec table and
        ;; example (c): Ready with the resume assignee, no event, Notes once with the category.
        (with-redefs [blocked-owner-only? (constantly true)]
          (doseq [[label prep! category] [["R4' deadline" #(reset! clk (.plusSeconds t0 (* 3 3600))) "wait-deadline-exceeded"]
                                          ["R9' missing dependency" #(fs/delete (ticket-path "BOXP-2")) "wait-dependency-missing"]]]
            (setup! true [["BOXP-1" "blocked" "boxp" "r0"] ["BOXP-2" "in-progress" "boxp" "d0"]])
            (reset! events []) (reset! clk t0)
            (wait-reserve! "BOXP-1" {:for "BOXP-2" :deadline (hrs 2) :assignee "claude-opus" :by "t"})
            (prep!)
            (sweep-waits!) (sweep-waits!)
            (let [r (rec-of "BOXP-1") c (card-of "BOXP-1") fm (ticket-frontmatter "BOXP-1")]
              (check (str "BOXP-903 " label ": Ready with the resume assignee at the fired revision")
                     (and (= "ready" (:status c) (:status fm)) (= "claude-opus" (attr-value (:line c) "assignee") (:assignee fm))
                          (= :fired (:state r)) (= (:fired-rev r) (card-rev c) (:board_rev fm)) (= category (get-in r [:late :category]))))
              (check (str "BOXP-903 " label ": no Owner event, one note with the category")
                     (and (empty? @events)
                          (= 1 (count (re-seq (re-pattern (str "category=" category)) (notes-of "BOXP-1"))))))
              (check (str "BOXP-903 " label ": the resumed run consumes it once")
                     (and (consume-recheck! "BOXP-1" (:fired-rev r) "run-1") (not (consume-recheck! "BOXP-1" (:fired-rev r) "run-2"))))))
          ;; Interrupted after the write-ahead: the next sweep finishes the same hand-back
          ;; (still :late, never handed to the Owner), even if the dependency finished meanwhile.
          (setup! true [["BOXP-1" "blocked" "boxp" "r0"] ["BOXP-2" "in-progress" "boxp" "d0"]])
          (reset! events []) (reset! clk t0)
          (wait-reserve! "BOXP-1" {:for "BOXP-2" :deadline (hrs 2) :assignee "claude-opus" :by "t"})
          (reset! clk (.plusSeconds t0 (* 3 3600)))
          (with-redefs [wait-fire-checkpoint! #(when (= :write-ahead %) (throw (ex-info "crash" {})))] (sweep-waits!))
          (check "BOXP-903 R4' interrupted: the record is firing with :late"
                 (and (= :firing (:state (rec-of "BOXP-1"))) (some? (:late (rec-of "BOXP-1")))))
          (move-card! "BOXP-2" "done" "boxp" "d1")
          (update-frontmatter! "BOXP-2" {:status "done" :board_rev "d1"})
          (sweep-waits!) (sweep-waits!)
          (let [r (rec-of "BOXP-1") c (card-of "BOXP-1")]
            (check "BOXP-903 R4' resumed: Ready/claude-opus once, note says 期限超過, no event"
                   (and (= :fired (:state r)) (= "ready" (:status c)) (= (:fired-rev r) (card-rev c))
                        (= 1 (count (re-seq #"期限超過:" (notes-of "BOXP-1")))) (empty? @events)))))
        ;; BOXP-903 R8' (spec 14 表「R8 記録なし Waiting」, flag on): expected values from the
        ;; spec: an agent-assigned Waiting card without a record goes to Ready with that
        ;; assignee after the settle time (no Owner event, one note); a boxp card stays R8.
        (with-redefs [blocked-owner-only? (constantly true)]
          (doseq [[label assignee crash] [["agent" "claude-opus" nil] ["agent interrupted at the card" "codex" :card]
                                          ["agent interrupted at the note" "claude-fable" :note]]]
            (setup! true [["BOXP-3" "waiting" assignee "c0"]])
            (let [fail (atom 1) orig-move move-card! orig-note append-note-once!
                  once (fn [kind f] (fn [& a] (if (and (= crash kind) (pos? @fail)) (do (swap! fail dec) (throw (ex-info "crash" {}))) (apply f a))))]
              (sweep-waits!)
              (check (str "BOXP-903 R8' " label ": still Waiting within the settle time")
                     (= "waiting" (:status (card-of "BOXP-3"))))
              (reset! clk (.plusSeconds t0 (inc (wait-orphan-settle-seconds))))
              (with-redefs [move-card! (once :card orig-move) append-note-once! (once :note orig-note)]
                (try (sweep-waits!) (catch Exception _ nil)))
              (sweep-waits!) (sweep-waits!)
              (let [c (card-of "BOXP-3") fm (ticket-frontmatter "BOXP-3")]
                (check (str "BOXP-903 R8' " label ": Ready with the same assignee at one revision")
                       (and (= "ready" (:status c) (:status fm)) (= assignee (attr-value (:line c) "assignee") (:assignee fm))
                            (= (card-rev c) (:board_rev fm)) (not= "c0" (card-rev c))))
                (check (str "BOXP-903 R8' " label ": no Owner event, one note with the category")
                       (and (empty? @events)
                            (= 1 (count (re-seq #"category=waiting-without-record" (notes-of "BOXP-3")))))))))
          (setup! true [["BOXP-3" "waiting" "boxp" "c0"]])
          (sweep-waits!) (reset! clk (.plusSeconds t0 (inc (wait-orphan-settle-seconds)))) (sweep-waits!)
          (check "BOXP-903 R8' boxp card: Blocked/boxp with one event as before"
                 (and (= "blocked" (:status (card-of "BOXP-3"))) (= 1 (count @events)))))
        (setup! true [["BOXP-3" "waiting" "claude-opus" "c0"]])
        (sweep-waits!) (reset! clk (.plusSeconds t0 (inc (wait-orphan-settle-seconds)))) (sweep-waits!)
        (check "BOXP-903 R8' flag off: an agent card still goes to Blocked/boxp"
               (and (= "blocked" (:status (card-of "BOXP-3"))) (= "boxp" (attr-value (:line (card-of "BOXP-3")) "assignee"))))
        ;; BOXP-903 R6' (spec 14 改訂案 R6' examples, settle = R8's 10 minutes): the sync
        ;; puts only the board line back on its line from before the reservation (the
        ;; 2026-12-02 01:17 case: frontmatter still Waiting). Expected values from the spec.
        (let [rollback! (fn [] (move-card! "BOXP-1" "blocked" "boxp" "r0"))
              restore! (fn [r] (move-card! "BOXP-1" "waiting" "claude-opus" (:board-rev r) {"wait" (wait-summary r)}))
              mins #(reset! clk (.plusSeconds t0 (* 60 %)))]
          (with-redefs [blocked-owner-only? (constantly true)]
            (setup! true [["BOXP-1" "blocked" "boxp" "r0"]])
            (let [r (wait-reserve! "BOXP-1" {:until (hrs 1) :assignee "claude-opus" :by "t"})]
              (check "BOXP-903 R6': the record keeps the lines before the reservation"
                     (and (= ["blocked" "boxp" "r0"] (get-in (rec-of "BOXP-1") [:from :card]) (get-in (rec-of "BOXP-1") [:from :fm]))
                          (nil? (:reserve (rec-of "BOXP-1")))))
              (rollback!) (mins 2) (sweep-waits!) (mins 7) (sweep-waits!)
              (check "BOXP-903 R6' 例: board back on the old line within the settle time keeps the record pending, no event"
                     (and (= :pending (:state (rec-of "BOXP-1"))) (some? (:rollback-seen-at (rec-of "BOXP-1")))
                          (= "blocked" (:status (card-of "BOXP-1"))) (= "waiting" (:status (ticket-frontmatter "BOXP-1")))
                          (empty? @events) (not (str/includes? (notes-of "BOXP-1") "により取消")) (not (str/includes? (notes-of "BOXP-1") "settle を超えた"))))
              (restore! r) (mins 9) (sweep-waits!)
              (check "BOXP-903 R6' 例: back on the Waiting line, the watch is dropped and the record still points at the card"
                     (and (= :pending (:state (rec-of "BOXP-1"))) (nil? (:rollback-seen-at (rec-of "BOXP-1")))
                          (wait-armed? (rec-of "BOXP-1") (card-of "BOXP-1") (ticket-frontmatter "BOXP-1"))))
              (mins 61) (sweep-waits!)
              (check "BOXP-903 R6' 例: the time condition still resumes it once, no event"
                     (and (= :fired (:state (rec-of "BOXP-1"))) (= "ready" (:status (card-of "BOXP-1")))
                          (= "claude-opus" (:assignee (ticket-frontmatter "BOXP-1"))) (empty? @events))))
            ;; Stays on the old line past the settle time: superseded as before, the card is left as it is.
            (setup! true [["BOXP-1" "blocked" "boxp" "r0"]])
            (wait-reserve! "BOXP-1" {:until (hrs 1) :assignee "claude-opus" :by "t"})
            (rollback!) (mins 1) (sweep-waits!) (mins 6) (sweep-waits!)
            (check "BOXP-903 R6': 6 minutes on the old line is still inside the settle time"
                   (= :pending (:state (rec-of "BOXP-1"))))
            (mins 12) (sweep-waits!)
            (check "BOXP-903 R6' 例: 11 minutes on the old line supersedes the record, card untouched, no event"
                   (and (= :superseded (:state (rec-of "BOXP-1"))) (= "blocked" (:status (card-of "BOXP-1")))
                        (= "r0" (card-rev (card-of "BOXP-1"))) (empty? @events)
                        (str/includes? (notes-of "BOXP-1") "登録前の行へ戻ったまま settle を超えた")))
            ;; An Owner/helper move (a new revision) is not a rollback: superseded at once.
            (setup! true [["BOXP-1" "blocked" "boxp" "r0"]])
            (wait-reserve! "BOXP-1" {:until (hrs 1) :assignee "claude-opus" :by "t"})
            (move-card! "BOXP-1" "ready" "claude-opus" "owner-rev")
            (update-frontmatter! "BOXP-1" {:status "ready" :board_rev "owner-rev"})
            (mins 1) (sweep-waits!)
            (check "BOXP-903 R6' 例: a move to a new revision supersedes at once"
                   (= :superseded (:state (rec-of "BOXP-1"))))
            ;; Review P1: a record made before `:from` was kept (BOXP-883/745/628/888,
            ;; re-made 2026-12-02 02:35) is protected too. A side back on a line whose
            ;; revision was made before the record's own counts as back.
            (let [legacy! (fn [] (write-rechecks! (update (read-rechecks) "BOXP-1" dissoc :from)))
                  older (fn [r] (str (Long/toString (- (.toEpochMilli (rev-instant (:board-rev r))) 3600000) 36) "-ab12"))]
              (setup! true [["BOXP-1" "blocked" "boxp" "r0"]])
              (let [r (wait-reserve! "BOXP-1" {:until (hrs 1) :assignee "claude-opus" :by "t"})]
                (legacy!)
                (move-card! "BOXP-1" "blocked" "boxp" (older r))
                (mins 1) (sweep-waits!) (mins 7) (sweep-waits!)
                (check "BOXP-903 R6' legacy 例: no :from, board back on an older revision stays pending within the settle time"
                       (and (nil? (:from (rec-of "BOXP-1"))) (= :pending (:state (rec-of "BOXP-1")))
                            (some? (:rollback-seen-at (rec-of "BOXP-1"))) (empty? @events)))
                (restore! r) (mins 9) (sweep-waits!)
                (check "BOXP-903 R6' legacy 例: back on the Waiting line drops the watch, still armed"
                       (and (= :pending (:state (rec-of "BOXP-1"))) (nil? (:rollback-seen-at (rec-of "BOXP-1")))
                            (wait-armed? (rec-of "BOXP-1") (card-of "BOXP-1") (ticket-frontmatter "BOXP-1"))))
                (move-card! "BOXP-1" "blocked" "boxp" (older r))
                (mins 10) (sweep-waits!) (mins 21) (sweep-waits!)
                (check "BOXP-903 R6' legacy 例: 11 minutes on the older revision supersedes the record"
                       (= :superseded (:state (rec-of "BOXP-1"))))))
            (setup! true [["BOXP-1" "blocked" "boxp" "r0"]])
            (wait-reserve! "BOXP-1" {:until (hrs 1) :assignee "claude-opus" :by "t"})
            (write-rechecks! (update (read-rechecks) "BOXP-1" dissoc :from))
            (move-card! "BOXP-1" "ready" "claude-opus" (str (Long/toString (+ (System/currentTimeMillis) 1000) 36) "-cd34"))
            (mins 1) (sweep-waits!)
            (check "BOXP-903 R6' legacy 例: no :from, a move to a newer revision supersedes at once"
                   (= :superseded (:state (rec-of "BOXP-1"))))
            (setup! true [["BOXP-1" "blocked" "boxp" "r0"]])
            (wait-reserve! "BOXP-1" {:until (hrs 1) :assignee "claude-opus" :by "t"})
            (write-rechecks! (update (read-rechecks) "BOXP-1" dissoc :from))
            (move-card! "BOXP-1" "ready" "claude-opus" "owner-rev")
            (mins 1) (sweep-waits!)
            (check "BOXP-903 R6' legacy 例: no :from, a revision that is not a board revision is not a rollback"
                   (= :superseded (:state (rec-of "BOXP-1"))))
            ;; Review P1 (2nd): a card reserved from Ready with an agent assignee that the
            ;; sync puts back on that Ready line (card and frontmatter) is not a run
            ;; candidate during the settle time: the wait condition has not held yet.
            (setup! true [["BOXP-1" "ready" "claude-opus" "r0"]])
            (let [r (wait-reserve! "BOXP-1" {:until (hrs 1) :assignee "claude-opus" :by "t"})
                  ready-back! (fn [] (move-card! "BOXP-1" "ready" "claude-opus" "r0")
                                (update-frontmatter! "BOXP-1" {:status "ready" :assignee "claude-opus" :board_rev "r0"}))
                  candidate? #(boolean (some (fn [c] (= "BOXP-1" (:ticket-id c))) (candidate-cards)))]
              (ready-back!) (mins 1)
              (check "BOXP-903 R6' Ready 例: rolled back to the Ready line, not a candidate before any sweep"
                     (not (candidate?)))
              (sweep-waits!) (mins 7) (sweep-waits!)
              (check "BOXP-903 R6' Ready 例: still not a candidate inside the settle time, record pending"
                     (and (not (candidate?)) (= :pending (:state (rec-of "BOXP-1"))) (empty? @events)))
              (restore! r) (update-frontmatter! "BOXP-1" {:status "waiting" :assignee "claude-opus" :board_rev (:board-rev r)})
              (mins 8) (sweep-waits!)
              (check "BOXP-903 R6' Ready 例: back on the Waiting line, still armed and not a candidate"
                     (and (not (candidate?)) (nil? (:rollback-seen-at (rec-of "BOXP-1")))
                          (wait-armed? (rec-of "BOXP-1") (card-of "BOXP-1") (ticket-frontmatter "BOXP-1"))))
              (ready-back!) (mins 9) (sweep-waits!) (mins 20) (sweep-waits!)
              (check "BOXP-903 R6' Ready 例: past the settle time the record is superseded and the Ready card is a candidate as before"
                     (and (= :superseded (:state (rec-of "BOXP-1"))) (candidate?))))
            (check "BOXP-903 R6' rev-instant reads new-rev and rejects others"
                   (and (= (java.time.Instant/parse "2026-12-02T02:35:33.066Z") (rev-instant "mx5ik6ru-bd0d"))
                        (nil? (rev-instant "r0")) (nil? (rev-instant "owner-rev")) (nil? (rev-instant nil)))))
          ;; Flag off: unchanged, the first sweep supersedes a rollback.
          (setup! true [["BOXP-1" "blocked" "boxp" "r0"]])
          (wait-reserve! "BOXP-1" {:until (hrs 1) :assignee "claude-opus" :by "t"})
          (rollback!) (mins 1) (sweep-waits!)
          (check "BOXP-903 R6' flag off: the first sweep supersedes as before"
                 (and (= :superseded (:state (rec-of "BOXP-1"))) (nil? (:rollback-seen-at (rec-of "BOXP-1"))))))
        (reset! clk t0)
        ;; R4/R9 interrupted (review P1): the hand-over to the Owner is resumed by the
        ;; next sweep wherever it stopped; one Blocked move, one note, one event.
        (doseq [[label crash] [["after the write-ahead" #(when (= :blocked-write-ahead %) (throw (ex-info "crash" {})))]
                               ["after both lanes, before Notes/event" #(when (= :blocked-lane %) (throw (ex-info "crash" {})))]
                               ["between the card and the frontmatter" :fm]]]
          (setup! true [["BOXP-1" "blocked" "boxp" "r0"] ["BOXP-2" "in-progress" "boxp" "d0"]])
          (reset! events [])
          (reset! clk t0)
          (wait-reserve! "BOXP-1" {:for "BOXP-2" :deadline (hrs 2) :assignee "claude-opus" :by "t"})
          (reset! clk (.plusSeconds t0 (* 3 3600)))
          (if (= :fm crash)
            (let [orig update-frontmatter!]
              (with-redefs [update-frontmatter! (fn [t u] (if (= "blocked" (:status u)) (throw (ex-info "crash" {})) (orig t u)))]
                (sweep-waits!)))
            (with-redefs [wait-fire-checkpoint! crash] (sweep-waits!)))
          (check (str "R4 interrupted " label ": the record stays valid with the hand-over")
                 (and (= :pending (:state (rec-of "BOXP-1"))) (some? (:blocking (rec-of "BOXP-1")))))
          ;; The dependency finishing meanwhile does not turn the decided hand-over into a run.
          (move-card! "BOXP-2" "done" "boxp" "d1")
          (update-frontmatter! "BOXP-2" {:status "done" :board_rev "d1"})
          (sweep-waits!) (sweep-waits!)
          (let [r (rec-of "BOXP-1") c (card-of "BOXP-1") fm (ticket-frontmatter "BOXP-1")]
            (check (str "R4 resumed " label ": Blocked/boxp at the write-ahead revision, record expired")
                   (and (= :expired (:state r)) (= "blocked" (:status c) (:status fm))
                        (= "boxp" (attr-value (:line c) "assignee") (:assignee fm))
                        (= (get-in r [:blocking :rev]) (card-rev c) (:board_rev fm))))
            (check (str "R4 resumed " label ": one note with the category and one event")
                   (and (= 1 (count (re-seq #"category=wait-deadline-exceeded" (notes-of "BOXP-1"))))
                        (= [["BOXP-1" (str "BOXP-1-wait-" (:id r) "-blocked")]] @events)))))
        ;; Review P1 (2nd): a failed event record is not swallowed; the hand-over stays
        ;; valid and the next sweep records the event, once.
        (setup! true [["BOXP-1" "blocked" "boxp" "r0"] ["BOXP-2" "in-progress" "boxp" "d0"]])
        (wait-reserve! "BOXP-1" {:for "BOXP-2" :deadline (hrs 2) :assignee "claude-opus" :by "t"})
        (reset! clk (.plusSeconds t0 (* 3 3600)))
        (let [fail (atom 1)]
          (with-event-record! fail #(sweep-waits!))
          (check "P1 event failure: the record keeps the hand-over (not expired)"
                 (and (= :pending (:state (rec-of "BOXP-1"))) (some? (:blocking (rec-of "BOXP-1"))) (empty? @events)))
          (with-event-record! fail #(do (sweep-waits!) (sweep-waits!)))
          (check "P1 event failure: the next sweep records one event and expires the record"
                 (and (= :expired (:state (rec-of "BOXP-1"))) (= 1 (count (distinct @events))))))
        ;; Review P1 (2nd): a Waiting card without a record, interrupted anywhere in its
        ;; move to Blocked, is found again (the card is written last) and finished once.
        (doseq [[label crash] [["at the frontmatter" :fm] ["at the event" :event] ["at the card" :card]]]
          (setup! true [["BOXP-3" "waiting" "claude-opus" "c0"]])
          (let [fail (atom 1)
                orig-fm update-frontmatter! orig-move move-card!
                once (fn [kind f] (fn [& a] (if (and (= crash kind) (pos? @fail)) (do (swap! fail dec) (throw (ex-info "crash" {}))) (apply f a))))]
            (sweep-waits!)
            (reset! clk (.plusSeconds t0 (inc (wait-orphan-settle-seconds))))
            (with-redefs [update-frontmatter! (once :fm orig-fm) move-card! (once :card orig-move)]
              (with-event-record! (if (= :event crash) fail (atom 0)) #(sweep-waits!)))
            (with-event-record! (atom 0) #(do (sweep-waits!) (sweep-waits!)))
            (let [c (card-of "BOXP-3") fm (ticket-frontmatter "BOXP-3")]
              (check (str "P1 orphan interrupted " label ": card and ticket Blocked/boxp at one revision")
                     (and (= "blocked" (:status c) (:status fm)) (= "boxp" (attr-value (:line c) "assignee") (:assignee fm))
                          (= (card-rev c) (:board_rev fm))))
              (check (str "P1 orphan interrupted " label ": one note and one event id")
                     (and (= 1 (count (re-seq #"category=waiting-without-record" (notes-of "BOXP-3"))))
                          (= 1 (count (distinct @events))))))))
        ;; Review P1 (2nd): wait-reserve interrupted after saving the record is finished by
        ;; the sweep (not superseded) and the reserved conditions still resume the card.
        (doseq [[label crash] [["at the card" :card] ["at the frontmatter" :fm]]]
          (setup! true [["BOXP-1" "blocked" "boxp" "r0"]])
          (let [orig-fm update-frontmatter! orig-move move-card!]
            (try (with-redefs [update-frontmatter! (fn [t u] (if (and (= :fm crash) (= "waiting" (:status u))) (throw (ex-info "crash" {})) (orig-fm t u)))
                               move-card! (fn [t st & a] (if (and (= :card crash) (= "waiting" st)) (throw (ex-info "crash" {})) (apply orig-move t st a)))]
                   (wait-reserve! "BOXP-1" {:until (hrs 1) :assignee "claude-opus" :by "t"}))
                 (catch Exception _ nil)))
          (sweep-waits!)
          (let [r (rec-of "BOXP-1") c (card-of "BOXP-1") fm (ticket-frontmatter "BOXP-1")]
            (check (str "P1 reserve interrupted " label ": the sweep finishes the move to Waiting")
                   (and (= :pending (:state r)) (= "waiting" (:status c) (:status fm))
                        (= "claude-opus" (attr-value (:line c) "assignee") (:assignee fm))
                        (= (:board-rev r) (card-rev c) (:board_rev fm)) (= (:id r) (:wait_id fm))
                        (= 1 (count (re-seq (re-pattern (str "待機記録: id=" (:id r))) (notes-of "BOXP-1")))))))
          (reset! clk (.plusSeconds t0 (* 2 3600)))
          (sweep-waits!)
          (check (str "P1 reserve interrupted " label ": the reserved time condition still resumes the card")
                 (and (= :fired (:state (rec-of "BOXP-1"))) (= "ready" (:status (card-of "BOXP-1"))) (empty? @events))))
        ;; review P1 (7th): a Ready card whose wait-reserve was interrupted after the
        ;; record was saved (and whose sweep fails to move it too) is not a run candidate
        ;; until the move to Waiting is finished; the reserved conditions still decide.
        (doseq [[label crash] [["at the card" :card] ["at the frontmatter" :fm]]]
          (setup! true [["BOXP-1" "ready" "claude-opus" "r0"]])
          (check (str "P1 reserve from Ready interrupted " label ": a candidate before the reserve")
                 (some #(= "BOXP-1" (:ticket-id %)) (candidate-cards)))
          (let [orig-fm update-frontmatter! orig-move move-card!
                fail! (fn [] (with-redefs [update-frontmatter! (fn [t u] (if (and (= :fm crash) (= "waiting" (:status u))) (throw (ex-info "crash" {})) (orig-fm t u)))
                                           move-card! (fn [t st & a] (if (and (= :card crash) (= "waiting" st)) (throw (ex-info "crash" {})) (apply orig-move t st a)))]
                               (try (wait-reserve! "BOXP-1" {:until (hrs 1) :assignee "claude-opus" :by "t"}) (catch Exception _ nil))
                               (try (sweep-waits!) (catch Exception _ nil))))]
            (fail!))
          (check (str "P1 reserve from Ready interrupted " label ": the record keeps the write-ahead")
                 (and (= :pending (:state (rec-of "BOXP-1"))) (some? (:reserve (rec-of "BOXP-1")))))
          (check (str "P1 reserve from Ready interrupted " label ": not a run candidate while the reserve is unfinished")
                 (not-any? #(= "BOXP-1" (:ticket-id %)) (candidate-cards)))
          (sweep-waits!)
          (check (str "P1 reserve from Ready interrupted " label ": the sweep finishes it to Waiting, still not a candidate")
                 (and (= "waiting" (:status (card-of "BOXP-1")) (:status (ticket-frontmatter "BOXP-1")))
                      (nil? (:reserve (rec-of "BOXP-1")))
                      (not-any? #(= "BOXP-1" (:ticket-id %)) (candidate-cards))))
          (reset! clk (.plusSeconds t0 (* 2 3600)))
          (sweep-waits!)
          (check (str "P1 reserve from Ready interrupted " label ": the reserved time condition resumes it once")
                 (and (= :fired (:state (rec-of "BOXP-1"))) (= "ready" (:status (card-of "BOXP-1")))
                      (some #(= "BOXP-1" (:ticket-id %)) (candidate-cards)) (empty? @events))))
        ;; R6 inside one sweep: a helper move (which does not take the ticket guard)
        ;; landing between the write-ahead and the card write is not overwritten.
        (setup! true [["BOXP-1" "blocked" "boxp" "r0"]])
        (wait-reserve! "BOXP-1" {:until (hrs 1) :assignee "claude-opus" :by "t"})
        (reset! clk (.plusSeconds t0 (* 2 3600)))
        (with-redefs [wait-fire-checkpoint! (fn [stage] (when (= :write-ahead stage)
                                                          (move-card! "BOXP-1" "blocked" "boxp" "owner-rev")
                                                          (update-frontmatter! "BOXP-1" {:status "blocked" :assignee "boxp" :board_rev "owner-rev"})))]
          (sweep-waits!))
        (check "R6: a helper move during the sweep is kept" (and (= "blocked" (:status (card-of "BOXP-1"))) (= "owner-rev" (card-rev (card-of "BOXP-1")))
                                                                (= "owner-rev" (:board_rev (ticket-frontmatter "BOXP-1")))))
        (sweep-waits!)
        (check "R6: the record is then superseded, no event" (and (= :superseded (:state (rec-of "BOXP-1"))) (= "blocked" (:status (card-of "BOXP-1"))) (empty? @events)))
        ;; wait-cancel and wait-audit.
        (setup! true [["BOXP-1" "blocked" "boxp" "r0"] ["BOXP-3" "waiting" "boxp" "c0"]])
        (wait-reserve! "BOXP-1" {:until (hrs 2) :assignee "claude-opus" :by "t"})
        (check "W0 audit: a Waiting card without a record is listed, a reserved one is not"
               (= [{:ticket "BOXP-3" :problem :waiting-without-record}] (wait-audit)))
        (wait-cancel! "BOXP-1" "t" "blocked")
        (check "wait-cancel: Blocked/boxp, record cancelled, no event"
               (and (= "blocked" (:status (card-of "BOXP-1"))) (= :cancelled (:state (rec-of "BOXP-1"))) (empty? @events)))
        (check "wait-cancel refuses without a valid record" (some? (refusal #(wait-cancel! "BOXP-1" "t" "blocked"))))
        ;; wait-cancel interrupted (review P1): the destination is written ahead on the
        ;; still-valid record, so the next sweep finishes the cancel with --to ready even
        ;; after the time condition and the orphan settle time have passed.
        (doseq [[label crash] [["after the write-ahead" #(when (= :cancel-write-ahead %) (throw (ex-info "crash" {})))]
                               ["after the card" #(when (= :cancel-card %) (throw (ex-info "crash" {})))]
                               ["between the card and the frontmatter" :fm]]]
          (setup! true [["BOXP-1" "blocked" "boxp" "r0"]])
          (wait-reserve! "BOXP-1" {:until (hrs 1) :assignee "claude-opus" :by "t"})
          (if (= :fm crash)
            (let [orig update-frontmatter!]
              (with-redefs [update-frontmatter! (fn [t u] (if (= "ready" (:status u)) (throw (ex-info "crash" {})) (orig t u)))]
                (refusal #(try (wait-cancel! "BOXP-1" "t" "ready") (catch clojure.lang.ExceptionInfo e (if (= "crash" (.getMessage e)) nil (throw e)))))))
            (with-redefs [wait-fire-checkpoint! crash]
              (try (wait-cancel! "BOXP-1" "t" "ready") (catch clojure.lang.ExceptionInfo _ nil))))
          (check (str "wait-cancel interrupted " label ": the record stays valid with the cancel")
                 (and (= :pending (:state (rec-of "BOXP-1"))) (= "ready" (get-in (rec-of "BOXP-1") [:cancel :status]))))
          (check (str "wait-cancel interrupted " label ": a second cancel is refused")
                 (some? (refusal #(wait-cancel! "BOXP-1" "t" "blocked"))))
          (reset! clk (.plusSeconds t0 (* 3 3600)))
          (sweep-waits!) (reset! clk (.plusSeconds t0 (* 4 3600))) (sweep-waits!) (sweep-waits!)
          (let [r (rec-of "BOXP-1") c (card-of "BOXP-1") fm (ticket-frontmatter "BOXP-1")]
            (check (str "wait-cancel resumed " label ": Ready/claude-opus at the write-ahead revision, record cancelled")
                   (and (= :cancelled (:state r)) (= "ready" (:status c) (:status fm))
                        (= "claude-opus" (attr-value (:line c) "assignee") (:assignee fm))
                        (= (get-in r [:cancel :rev]) (card-rev c) (:board_rev fm))
                        (= "cancelled" (:wait_state fm))))
            (check (str "wait-cancel resumed " label ": one note, no event, not fired")
                   (and (= 1 (count (re-seq #"を t が取消" (notes-of "BOXP-1"))))
                        (not (str/includes? (notes-of "BOXP-1") "条件成立"))
                        (not (str/includes? (notes-of "BOXP-1") "waiting-without-record"))
                        (empty? @events)))))
        ;; review P1 (5th): a cancel of a record whose hand-back was interrupted (:firing)
        ;; and that is itself interrupted is finished as a cancel by the next sweep, never
        ;; as the hand-back (the record is not :pending there).
        (doseq [[label fire-stop cancel-stop expect-lane]
                [["firing before the card, after the cancel write-ahead" :write-ahead :cancel-write-ahead "blocked"]
                 ["firing before the card, after the cancel card" :write-ahead :cancel-card "blocked"]
                 ["firing after the card, after the cancel write-ahead" :lane :cancel-write-ahead "blocked"]
                 ["firing after the card, after the cancel card" :lane :cancel-card "blocked"]
                 ["firing after the card, cancel not interrupted" :lane nil "blocked"]]]
          (setup! true [["BOXP-1" "blocked" "boxp" "r0"]])
          (wait-reserve! "BOXP-1" {:until (hrs 1) :assignee "claude-opus" :by "t"})
          (reset! clk (.plusSeconds t0 (* 2 3600)))
          (with-redefs [wait-fire-checkpoint! #(when (= fire-stop %) (throw (ex-info "crash" {})))]
            (sweep-waits!))
          (let [fired-rev (:fired-rev (rec-of "BOXP-1"))]
            (with-redefs [wait-fire-checkpoint! #(when (= cancel-stop %) (throw (ex-info "crash" {})))]
              (try (wait-cancel! "BOXP-1" "t" "blocked") (catch clojure.lang.ExceptionInfo _ nil)))
            ;; review P1 (6th): until the sweep finishes the cancel, the card the
            ;; hand-back put in Ready is not a candidate (no run starts on it).
            (when (= [:lane :cancel-write-ahead] [fire-stop cancel-stop])
              (check "wait-cancel written ahead over a fired Ready card: not a run candidate before the sweep"
                     (and (= "ready" (:status (card-of "BOXP-1")))
                          (not-any? #(= "BOXP-1" (:ticket-id %)) (candidate-cards)))))
            (sweep-waits!) (sweep-waits!)
            (let [r (rec-of "BOXP-1") c (card-of "BOXP-1") fm (ticket-frontmatter "BOXP-1")]
              (check (str "wait-cancel of a firing record resumed (" label "): record cancelled, not fired")
                     (and (= :cancelled (:state r)) (= "cancelled" (:wait_state fm))
                          (not (str/includes? (notes-of "BOXP-1") "条件成立"))
                          (= 1 (count (re-seq #"を t が取消" (notes-of "BOXP-1"))))
                          (empty? @events)))
              (check (str "wait-cancel of a firing record resumed (" label "): card and ticket " expect-lane)
                     (and (= expect-lane (:status c) (:status fm)) (= (card-rev c) (:board_rev fm))
                          (if (= "blocked" expect-lane)
                            (and (= "boxp" (attr-value (:line c) "assignee") (:assignee fm))
                                 (= (get-in r [:cancel :rev]) (card-rev c)))
                            (= fired-rev (card-rev c))))))))
        (setup! true [["BOXP-1" "blocked" "boxp" "r0"]])
        (wait-reserve! "BOXP-1" {:until (hrs 2) :assignee "claude-opus" :by "t"})
        (wait-cancel! "BOXP-1" "t" "ready")
        (check "wait-cancel --to ready: Ready/claude-opus, record cancelled, no event"
               (and (= "ready" (:status (card-of "BOXP-1")) (:status (ticket-frontmatter "BOXP-1")))
                    (= "claude-opus" (attr-value (:line (card-of "BOXP-1")) "assignee"))
                    (= :cancelled (:state (rec-of "BOXP-1"))) (empty? @events)))
        ;; review P1: a card the Owner put in Waiting at another revision (before the
        ;; cancel, or between its write-ahead and the card write) is the Owner's change
        ;; and is not moved by wait-cancel; only the record is cancelled.
        (doseq [[label before? hook] [["before the cancel" true nil]
                                      ["after the write-ahead" false :cancel-write-ahead]]]
          (setup! true [["BOXP-1" "blocked" "boxp" "r0"]])
          (wait-reserve! "BOXP-1" {:until (hrs 2) :assignee "claude-opus" :by "t"})
          (let [owner! (fn [] (move-card! "BOXP-1" "waiting" "claude-opus" "owner-rev")
                         (update-frontmatter! "BOXP-1" {:status "waiting" :assignee "claude-opus" :board_rev "owner-rev"}))]
            (when before? (owner!))
            (with-redefs [wait-fire-checkpoint! (fn [stage] (when (= hook stage) (owner!)))]
              (wait-cancel! "BOXP-1" "t" "ready")))
          (let [c (card-of "BOXP-1") fm (ticket-frontmatter "BOXP-1")]
            (check (str "wait-cancel keeps an Owner move to Waiting at another revision (" label ")")
                   (and (= "waiting" (:status c) (:status fm)) (= "owner-rev" (card-rev c) (:board_rev fm))
                        (= :cancelled (:state (rec-of "BOXP-1"))) (empty? @events)))))
        (check "flag: creating Waiting from run results is off by default" (not (waiting-lane-enabled?)))
        ;; spec 7 "Waiting の観測": the example from the spec, expected values from the spec.
        (setup! true [["BOXP-2" "done" "boxp" "d0"] ["BOXP-3" "in-progress" "boxp" "d1"]])
        (let [at #(str (.plusSeconds t0 (* 3600 %)))
              db {"BOXP-10" {:lane :waiting :state :pending :created-at (at 9) :conditions [{:kind :time :at (at 13)}]}
                  "BOXP-11" {:lane :waiting :state :pending :created-at (at 11) :conditions [{:kind :ticket :id "BOXP-2"}]}
                  "BOXP-12" {:lane :waiting :state :firing :created-at (at 10) :conditions [{:kind :time :at (at 11)}]}
                  "BOXP-13" {:lane :waiting :state :expired :created-at (at 1) :blocking {:category "wait-deadline-exceeded"}
                             :conditions [{:kind :ticket :id "BOXP-3"}]}
                  "BOXP-14" {:lane :waiting :state :fired :created-at (at 2) :conditions [{:kind :time :at (at 3)}]}
                  "BOXP-15" {:state :pending :due (at 1)}
                  "BOXP-16" {:lane :waiting :state :pending :created-at (at 11) :deadline (at 11)
                             :conditions [{:kind :ticket :id "BOXP-3"}]}}
              text (wait-metrics-text db (.plusSeconds t0 (* 3600 12)))
              has? #(str/includes? text (str % "\n"))]
          (check "wait metrics: records by state" (and (has? "codex_task_board_wait_records{state=\"pending\"} 3")
                                                       (has? "codex_task_board_wait_records{state=\"firing\"} 1")))
          (check "wait metrics: oldest valid record age" (has? "codex_task_board_wait_oldest_age_seconds 10800"))
          (check "wait metrics: met or past-deadline records the sweep has not handled" (has? "codex_task_board_wait_due_unprocessed 3"))
          (check "wait metrics: expired by category" (has? "codex_task_board_wait_expired{category=\"wait-deadline-exceeded\"} 1"))
          (check "wait metrics: generated timestamp" (has? (str "codex_task_board_wait_generated_timestamp_seconds " (.getEpochSecond (.plusSeconds t0 (* 3600 12))))))
          (check "wait metrics: no ticket ids in the exposition" (not (str/includes? text "BOXP-")))
          (with-recheck-lock #(write-rechecks! db))
          (write-wait-metrics!)
          (check "wait metrics: written to ai-ops/wait.prom"
                 (let [p (fs/path (root) "ai-ops" "wait.prom")]
                   (and (fs/exists? p) (str/includes? (slurp (str p)) "codex_task_board_wait_records{state=\"pending\"} 3\n"))))
          (let [empty-text (wait-metrics-text {} (.plusSeconds t0 60))]
            (check "wait metrics: zeros without records" (and (str/includes? empty-text "codex_task_board_wait_records{state=\"pending\"} 0\n")
                                                              (str/includes? empty-text "codex_task_board_wait_records{state=\"firing\"} 0\n")
                                                              (str/includes? empty-text "codex_task_board_wait_oldest_age_seconds 0\n")
                                                              (str/includes? empty-text "codex_task_board_wait_due_unprocessed 0\n")))))))
    ;; BOXP-933: the ticket pool is unit 20 per PR (max(1, N)); expected values
    ;; come from the examples in the vault spec Projects/task-board-gate-budget/spec.md.
    ;; The PR's historical (audit-only) limit stays min(10, unit) + PR grants.
    (let [check (fn [label ok] (if ok (println (str "PASS: " label))
                                   (do (println (str "FAIL: " label)) (swap! failures conj label))))
          with-env (fn [value f] (let [orig env]
                                   (with-redefs [env (fn [k default]
                                                       (if (= k "CODEX_TASK_BOARD_GATE_FAILURE_BUDGET")
                                                         (or value default)
                                                         (orig k default)))]
                                     (f))))
          regs (fn [ticket n] (into {} (for [i (range n)] [(str ticket i) {:ticket ticket :pr (str "o/r#" i) :registered-at "1"}])))
          fails (fn [ticket pr n] (into {} (for [i (range n)] [(str ticket pr i) {:ticket ticket :pr pr :run-id (str i)}])))
          lim (fn [b] (:limit (gate-budget-status b :ticket "BOXP-1")))]
      (with-env nil
        (fn []
          (check "933 default unit is 20" (= 20 (gate-failure-budget-limit)))
          (check "933 no PR yet keeps max(1, N): 20" (= 20 (lim {})))
          (check "933 one PR: 20" (= 20 (lim {:pr-registrations (regs "BOXP-1" 1)})))
          (check "933 two PRs: 40" (= 40 (lim {:pr-registrations (regs "BOXP-1" 2)})))
          (check "933 other ticket's PR is not counted"
                 (= 20 (lim {:pr-registrations (assoc (regs "BOXP-1" 1)
                                                      "x" {:ticket "BOXP-2" :pr "o/r#9" :registered-at "0"}
                                                      "y" {:ticket "BOXP-1" :pr "o/r#9" :registered-at "1"})})))
          (check "933 legacy grant 5 with one PR: max(20, 25)"
                 (= 25 (lim {:pr-registrations (regs "BOXP-1" 1) :grants [{:scope :ticket :key "BOXP-1" :amount 5}]})))
          (check "933 legacy grant 5 with two PRs: max(40, 25)"
                 (= 40 (lim {:pr-registrations (regs "BOXP-1" 2) :grants [{:scope :ticket :key "BOXP-1" :amount 5}]})))
          (check "933 additive grant 3 on top: 43"
                 (= 43 (lim {:pr-registrations (regs "BOXP-1" 2)
                             :grants [{:scope :ticket :key "BOXP-1" :amount 5}
                                      {:scope :ticket :key "BOXP-1" :amount 3 :kind :additive}]})))
          (let [stopped {:pr-registrations (regs "BOXP-1" 1) :failures (fails "BOXP-1" "o/r#0" 10)}
                st (gate-budget-status stopped :ticket "BOXP-1")
                pr (gate-budget-status stopped :pr "o/r#0")]
            (check "933 a ticket stopped at 10/10 before is 10/20 without a new grant"
                   (and (= 10 (:used st)) (= 20 (:limit st)) (not (:exhausted? st))
                        (= stopped {:pr-registrations (regs "BOXP-1" 1) :failures (fails "BOXP-1" "o/r#0" 10)})))
            (check "933 PR historical limit stays 10 and is audit-only"
                   (and (= 10 (:limit pr)) (:legacy-limit-reached? pr) (not (:exhausted? pr)))))
          (let [b {:pr-registrations (regs "BOXP-1" 1) :failures (fails "BOXP-1" "o/r#0" 10)
                   :grants [{:scope :ticket :key "BOXP-1" :amount 10 :kind :additive}]}]
            (check "933 BOXP-918 shape: existing additive 10 gives 30, not re-granted" (= 30 (lim b))))
          (check "933 20 failures on one PR exhausts the ticket"
                 (:exhausted? (gate-budget-status {:pr-registrations (regs "BOXP-1" 1) :failures (fails "BOXP-1" "o/r#0" 20)}
                                                  :ticket "BOXP-1")))
          (check "933 stop report shows N x 20"
                 (with-redefs [read-gate-failure-budget (constantly {})]
                   (str/includes? (gate-budget-report "BOXP-1" nil
                                                      [(gate-budget-status {:pr-registrations (regs "BOXP-1" 2)} :ticket "BOXP-1")])
                                  "ticket BOXP-1 0/40 (PR数N=2×20)")))))
      (with-env "50" (fn [] (check "933 env cannot loosen above 20" (= 20 (gate-failure-budget-limit)))))
      (with-env "3" (fn [] (check "933 env can tighten; PR audit follows" (and (= 3 (gate-failure-budget-limit))
                                                                                  (= 6 (lim {:pr-registrations (regs "BOXP-1" 2)}))
                                                                                  (= 3 (:limit (gate-budget-status {} :pr "o/r#0"))))))))
    ;; BOXP-448: isolated in-memory persistence, including duplicate and merged registrations.
    (let [db (atom {:failures {} :grants [] :pr-registrations {} :pr-exclusions []})
          check (fn [label ok] (if ok (println (str "PASS: " label))
                                   (do (println (str "FAIL: " label)) (swap! failures conj label))))
          status #(gate-budget-status @db :ticket "BOXP-1")
          url #(str "https://github.com/Owner/Repo/pull/" %)]
      (with-redefs [with-gate-failure-budget-lock (fn [f] (f))
                    read-gate-failure-budget (fn [] @db)
                    write-gate-failure-budget! (fn [b] (reset! db b))
                    gate-failure-budget-limit (constantly 10)]
        (check "budget N=0" (= 10 (:limit (status))))
        (record-gate-pr-registrations! "BOXP-1" "first" {:ok? true :checked-pr-urls [(url 1)]})
        (record-gate-pr-registrations! "BOXP-1" "second" {:ok? true :merged-pr-urls [(str (url 1) "/files")] :pr-urls [(url 99)]})
        (check "budget N=1 duplicate and notes ignored" (and (= 1 (:n (status))) (= 10 (:limit (status)))
                                                               (= "first" (get-in @db [:pr-registrations "BOXP-1|owner/repo#1" :run-id]))))
        (record-gate-pr-registrations! "BOXP-2" "other" {:ok? true :checked-pr-urls [(url 4)]})
        (swap! db assoc-in [:pr-registrations "BOXP-2|owner/repo#4" :registered-at] "0000")
        (record-gate-pr-registrations! "BOXP-1" "third" {:ok? false :url (url 3) :merged-pr-urls [(url 2) (url 4)]})
        (check "budget N=3 and earlier owner" (and (= 3 (:n (status))) (= 30 (:limit (status)))))
        (check "PR legacy limit retained" (= 10 (:limit (gate-budget-status @db :pr "owner/repo#1"))))
        ;; A pre-448 ledger with 17 PR failures and a legacy PR grant is read
        ;; unchanged; its threshold cannot exhaust a ticket with a 20 pool.
        (let [legacy {:failures (into {} (for [i (range 17)] [(str i) {:ticket "BOXP-1" :pr "owner/repo#1" :run-id (str i)}]))
                      :grants [{:scope :pr :key "owner/repo#1" :amount 7}]
                      :pr-registrations {"one" {:ticket "BOXP-1" :pr "owner/repo#1" :registered-at "1"}
                                         "two" {:ticket "BOXP-1" :pr "owner/repo#2" :registered-at "1"}}}
              pr (gate-budget-status legacy :pr "owner/repo#1")]
          (check "legacy PR 17/17 remains audit-only" (and (= 17 (:used pr) (:limit pr)) (:legacy-limit-reached? pr)
                                                            (not (:exhausted? pr))
                                                            (= 20 (:limit (gate-budget-status legacy :ticket "BOXP-1")))
                                                            (not (gate-budget-exhausted-in? legacy "BOXP-1" ["owner/repo#1"])))))
        (let [before (count (:failures @db))
              gate {:url (url 1) :gate :ci}]
          (record-gate-failure-budget! "BOXP-1" "repeat" "agent" gate)
          (let [recorded (:failures @db)]
            (record-gate-failure-budget! "BOXP-1" "repeat" "agent" gate)
            (check "same run is idempotent and preserves event" (and (= (inc before) (count (:failures @db)))
                                                                       (= recorded (:failures @db))))))
        (with-redefs [gate-failure-budget-limit (constantly 2)]
          (check "tightened unit" (= 6 (:limit (status)))))
        (let [history (:failures @db)]
          (gate-budget-exclude-pr! "BOXP-1" "owner/repo#3" "owner")
          (gate-budget-exclude-pr! "BOXP-1" "owner/repo#3" "owner")
          (check "exclusion idempotent preserves history" (and (= history (:failures @db)) (= 1 (count (:pr-exclusions @db))) (= 2 (:n (status))))))
        (swap! db assoc :grants [{:scope :ticket :key "BOXP-1" :amount 5}])
        (check "legacy floor below base" (= 20 (:limit (status))))
        (swap! db assoc :grants [{:scope :ticket :key "BOXP-1" :amount 50} {:scope :ticket :key "BOXP-1" :amount 3 :kind :additive}])
        (check "legacy floor and additive" (= 63 (:limit (status))))
        (let [rng (java.util.Random. 448)]
          (check "seeded legacy floor and monotonicity"
                 (every? true? (for [_ (range 200)
                                     :let [legacy (.nextInt rng 100) additive (.nextInt rng 10)
                                           grants [{:scope :ticket :key "BOXP-1" :amount legacy}
                                                   {:scope :ticket :key "BOXP-1" :amount additive :kind :additive}]
                                           limits (for [n (range 7)]
                                                    (:limit (gate-budget-status
                                                             {:grants grants :pr-registrations
                                                              (into {} (for [i (range n)] [i {:ticket "BOXP-1" :pr (str "o/r#" i) :registered-at "1"}]))}
                                                             :ticket "BOXP-1")))]]
                                 (and (every? #(>= % (+ 10 legacy additive)) limits)
                                      (apply <= limits))))))))
    ;; BOXP-753: refresh after a received stagnation review.  Expected values come
    ;; from the examples of rule 11 in the vault spec Projects/task-board-gate-budget/spec.md.
    (let [tmp-vault (str (fs/create-temp-dir {:prefix "boxp-753-vault-"}))
          db (atom nil)
          check (fn [label ok] (if ok (println (str "PASS: " label))
                                   (do (println (str "FAIL: " label)) (swap! failures conj label))))
          url "https://github.com/o/r/pull/1"
          tdir (str tmp-vault "/Tickets")
          write-ticket! (fn [id body] (spit (str tdir "/" id ".md") body))
          original! (fn [id] (write-ticket! id (str "---\nid: " id "\nstatus: in-progress\n---\n\n# " id "\n\n## Notes\n")))
          review! (fn [id original status]
                    (write-ticket! id (str "---\nid: " id "\nstatus: " status "\n---\n\n# " id "\n\n## Summary\n\nstagnation-review-of:: " original "\n")))
          receive! (fn [id review] (spit (str tdir "/" id ".md") (str "- 2026-11-28 06:28:00 UTC [claude-opus]: 停滞レビュー受領: " review " — 反映: 案A\n") :append true))
          runs (atom 0)
          fail! (fn [id] (:exhausted? (record-gate-failure-budget! id (str "run-" (swap! runs inc)) "agent" {:url url :gate :codex-review})))
          fails! (fn [id n] (dotimes [_ n] (fail! id)))
          status (fn [id] (gate-budget-status @db :ticket id))
          lim (fn [id] (:limit (status id)))]
      (fs/create-dirs tdir)
      (try
        (with-redefs [vault (constantly tmp-vault)
                      with-gate-failure-budget-lock (fn [f] (f))
                      read-gate-failure-budget (fn [] (merge {:failures {} :grants [] :reservations {} :pr-registrations {} :pr-exclusions []} @db))
                      write-gate-failure-budget! (fn [b] (reset! db b))
                      gate-budget-reservation-live? (constantly false)
                      gate-failure-budget-limit (constantly 10)]
          ;; BOXP-749 shape: 9/10, the review is received inside the run, the run fails.
          (reset! db {})
          (original! "BOXP-701")
          (fails! "BOXP-701" 9)
          (review! "BOXP-702" "BOXP-701" "done")
          (receive! "BOXP-701" "BOXP-702")
          (check "753 receipt mid-run refreshes before counting" (and (not (fail! "BOXP-701")) (= 10 (:used (status "BOXP-701"))) (= 19 (lim "BOXP-701"))))
          (check "753 next run starts after refresh" (reserve-gate-budget-run! "BOXP-701" "run-next" ""))
          (receive! "BOXP-701" "BOXP-702")
          (fail! "BOXP-701")
          (check "753 redelivered receipt does not refresh again" (and (= 19 (lim "BOXP-701")) (= 1 (:review-refreshes (status "BOXP-701")))))
          (fail! "BOXP-701")
          (review! "BOXP-703" "BOXP-701" "done")
          (receive! "BOXP-701" "BOXP-703")
          (reserve-gate-budget-run! "BOXP-701" "run-r2" "")
          (check "753 second review after new failures refreshes to used + base" (and (= 12 (:used (status "BOXP-701"))) (= 22 (lim "BOXP-701"))))
          (fail! "BOXP-701")
          (review! "BOXP-704" "BOXP-701" "done")
          (receive! "BOXP-701" "BOXP-704")
          (reserve-gate-budget-run! "BOXP-701" "run-r3" "")
          (check "753 third review is past the cap" (and (= 22 (lim "BOXP-701")) (= 2 (:review-refreshes (status "BOXP-701")))))
          (check "753 failure history is kept" (= 13 (count (filter #(= "BOXP-701" (:ticket %)) (vals (:failures @db))))))
          ;; No failure since the previous refresh: the same policy again.
          (reset! db {})
          (original! "BOXP-711")
          (fails! "BOXP-711" 3)
          (review! "BOXP-712" "BOXP-711" "done")
          (receive! "BOXP-711" "BOXP-712")
          (reserve-gate-budget-run! "BOXP-711" "run-a" "")
          (check "753 refresh at run start" (= 13 (lim "BOXP-711")))
          (review! "BOXP-713" "BOXP-711" "done")
          (receive! "BOXP-711" "BOXP-713")
          (reserve-gate-budget-run! "BOXP-711" "run-b" "")
          (check "753 no refresh without a failure since the last refresh" (and (= 13 (lim "BOXP-711")) (= 1 (:review-refreshes (status "BOXP-711")))))
          ;; The receipt string outside Notes, or quoted mid-sentence in Notes, is not a receipt.
          (reset! db {})
          (write-ticket! "BOXP-761" (str "---\nid: BOXP-761\nstatus: in-progress\n---\n\n# BOXP-761\n\n## Summary\n\n"
                                         "例: 停滞レビュー受領: BOXP-762\n\n## Plan\n\n- [ ] 停滞レビュー受領: BOXP-762 を書く\n\n## Notes\n\n"
                                         "- 2026-11-28 06:00:00 UTC [claude-opus]: 調査: Notes の『停滞レビュー受領: BOXP-762』で判定する\n"))
          (fails! "BOXP-761" 5)
          (review! "BOXP-762" "BOXP-761" "done")
          (reserve-gate-budget-run! "BOXP-761" "run-q" "")
          (check "753 receipt text outside a Notes receipt line does not refresh"
                 (and (= 10 (lim "BOXP-761")) (empty? (:stagnation-refreshes @db))))
          (receive! "BOXP-761" "BOXP-762")
          (reserve-gate-budget-run! "BOXP-761" "run-q2" "")
          (check "753 receipt line in Notes still refreshes" (= 15 (lim "BOXP-761")))
          ;; Only requested, or finished without a receipt.
          (reset! db {})
          (original! "BOXP-721")
          (fails! "BOXP-721" 5)
          (review! "BOXP-722" "BOXP-721" "ready")
          (receive! "BOXP-721" "BOXP-722")
          (review! "BOXP-723" "BOXP-721" "done")
          (reserve-gate-budget-run! "BOXP-721" "run-c" "")
          (check "753 open review or missing receipt does not refresh" (and (= 10 (lim "BOXP-721")) (empty? (:stagnation-refreshes @db))))
          ;; Exhausted before the receipt: only the Owner grant counts, and the review stays decided.
          (reset! db {})
          (original! "BOXP-731")
          (fails! "BOXP-731" 10)
          (review! "BOXP-732" "BOXP-731" "done")
          (receive! "BOXP-731" "BOXP-732")
          (check "753 exhausted ticket does not start" (not (reserve-gate-budget-run! "BOXP-731" "run-d" "")))
          (gate-budget-grant! :ticket "BOXP-731" 1 "owner")
          (check "753 grant after exhaustion adds only the grant" (= 11 (lim "BOXP-731")))
          (check "753 decided-while-exhausted review never refreshes later" (and (fail! "BOXP-731") (= 11 (lim "BOXP-731"))))
          ;; Remaining already at least the base: not refreshed, cap not used.
          (reset! db {})
          (original! "BOXP-741")
          (fails! "BOXP-741" 1)
          (gate-budget-grant! :ticket "BOXP-741" 5 "owner")
          (review! "BOXP-742" "BOXP-741" "done")
          (receive! "BOXP-741" "BOXP-742")
          (reserve-gate-budget-run! "BOXP-741" "run-e" "")
          (check "753 remaining not below base is not refreshed" (and (= 15 (lim "BOXP-741")) (nil? (:review-refreshes (status "BOXP-741")))
                                                                         (= 1 (count (:grants @db)))))
          ;; Unreadable original: nothing is decided.
          (reset! db {})
          (review! "BOXP-752" "BOXP-751" "done")
          (dotimes [i 3] (record-gate-failure-budget! "BOXP-751" (str "x" i) "agent" {:url url :gate :ci}))
          (check "753 missing original ticket decides nothing" (and (= 10 (lim "BOXP-751")) (empty? (:stagnation-refreshes @db)))))
        (finally (fs/delete-tree tmp-vault))))
    (doseq [[input verdict reason blocking low]
            [["CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P2 | x | a\n- real P1 defect in prose" :invalid :unstructured-findings 0 1]
             ["CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P1 | x | a\n- extra prose" :invalid :unstructured-findings 1 0]
             ["CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P0 | x | a\n- extra prose" :invalid :unstructured-findings 1 0]
             ["CODEX_REVIEW_RESULT: clean\nNo issues found." :invalid :unstructured-findings 0 0]
             ["CODEX_REVIEW_RESULT: clean" :clean nil 0 0]
             ["CODEX_REVIEW_RESULT: clean\n\n" :clean nil 0 0]
             ["CODEX_REVIEW_RESULT: clean\n- real defect in prose" :invalid :unstructured-findings 0 0]
             ["CODEX_REVIEW_RESULT: clean\nCODEX_REVIEW_FINDING: P2 | x | a\n- real defect in prose" :invalid :unstructured-findings 0 1]
             ["CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P2 | x | a\nCODEX_REVIEW_FINDING: | x | b" :invalid :missing-severity 0 1]
             ["CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING:" :invalid :missing-severity 0 0]
             ["CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P2" :invalid :malformed-finding 0 1]
             ["CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P2 | x" :invalid :malformed-finding 0 1]
             ["CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P2 | | a" :invalid :malformed-finding 0 1]
             ["CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P1" :invalid :malformed-finding 1 0]
             ["CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P1 | x | a | b" :blocking nil 1 0]
             ["CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P2 | x | a\nCODEX_REVIEW_FINDING: P9 | x | b" :invalid :unknown-severity 0 1]
             ["CODEX_REVIEW_RESULT: issues\n\nCODEX_REVIEW_FINDING: P2 | x | a\n" :pass-low nil 0 1]
             ["CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P1 | x | defect" :blocking nil 1 0]
             ["CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P2 | x | a\nCODEX_REVIEW_FINDING: P3 | x | b\nCODEX_REVIEW_FINDING: NIT | x | c" :pass-low nil 0 3]
             ["CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P1 | x | a\nCODEX_REVIEW_FINDING: P2 | x | b" :blocking nil 1 1]
             ["CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P0 | x | a" :blocking nil 1 0]
             ["CODEX_REVIEW_RESULT: issues\n- missing regression test" :invalid :missing-severity 0 0]
             ["CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P9 | x | y" :invalid :unknown-severity 0 0]
             ["CODEX_REVIEW_RESULT: clean\nCODEX_REVIEW_RESULT: issues" :invalid :conflicting-result-marker 0 0]
             ["CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P2 | x | a" :invalid :conflicting-result-marker 0 1]
             ["CODEX_REVIEW_RESULT: clean\nCODEX_REVIEW_RESULT: clean" :invalid :conflicting-result-marker 0 0]
             ["CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_RESULT: clean\nCODEX_REVIEW_FINDING: P1 | x | a" :invalid :conflicting-result-marker 1 0]
             ["no marker" :invalid :missing-result-marker 0 0]
             ["" :invalid :empty-output 0 0]
             ["CODEX_REVIEW_RESULT: clean\nCODEX_REVIEW_FINDING: P1 | x | a" :blocking nil 1 0]
             ["CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: nit | x | a\nCODEX_REVIEW_FINDING: NIT | x | b" :pass-low nil 0 2]]]
      (let [result (classify-codex-review input)]
        (when-not (= [verdict reason blocking low] [(:verdict result) (:reason result) (count (:blocking result)) (count (:low result))])
          (swap! failures conj (str "codex review classification: " input)))))
    (doseq [[url expected] [["https://github.com/boxp/example/pull/123" "codex-review-boxp__example-123"]
                            ["https://github.com/a-b/c/pull/123" "codex-review-a-b__c-123"]
                            ["https://github.com/a/b-c/pull/123" "codex-review-a__b-c-123"]
                            ["https://example.test/pr/123" "codex-review-123"]]]
      (when-not (= expected (codex-review-artifact-base url))
        (swap! failures conj (str "codex review artifact base: " url))))
    (let [gate {:url "https://example.test/pr/1" :gate :codex-review :fingerprint-key "P1 finding" :message "first"}
          fingerprint (retry-fingerprint gate)]
      (when-not (and (= fingerprint (retry-fingerprint (assoc gate :message "second")))
                     (not= fingerprint (retry-fingerprint (assoc gate :fingerprint-key "another P1 finding"))))
        (swap! failures conj "codex review retry fingerprint")))
    ;; Route additions or model changes require an explicit delegation-policy review.
    (when-not (= assignee->model {"codex" "gpt-6.1-terra" "codex-terra" "gpt-6.1-terra"
                                  "codex-sol" "gpt-6.2-sol" "codex-full" "gpt-6.2-sol"
                                  "codex-mini" "gpt-5.6-luna" "codex-astra" "gpt-6.3-astra"})
      (swap! failures conj "review delegation policy for changed Codex routes"))
    ;; BOXP-881: the delegation helper accepts the same Sol model as codex-sol.
    (when-not (str/includes? (slurp delegation-helper) (str "SOL_MODEL = '" (get assignee->model "codex-sol") "'"))
      (swap! failures conj "delegate.py SOL_MODEL differs from codex-sol route"))
    ;; BOXP-1221: only a coding delegation on the Sol route runs on gpt-6.3-astra.
    (when-not (str/includes? (slurp delegation-helper) "CODING_SOL_MODEL = 'gpt-6.3-astra'")
      (swap! failures conj "delegate.py CODING_SOL_MODEL must be gpt-6.3-astra (BOXP-1221)"))
    (when-not (and (= claude-roles #{"claude-fable" "claude-opus" "claude-sonnet"})
                   (= claude-roles (set (keys claude-builtin-models)))
                   (every? (fn [[role model]] (re-matches (re-pattern (str "^" role "-[0-9]+-[0-9]+$")) model)) claude-builtin-models)
                   (every? (fn [role] (re-matches (re-pattern (str "^" role "-[0-9]+-[0-9]+$")) (:model (resolve-claude-model role)))) claude-roles))
      (swap! failures conj "review delegation policy for changed Claude routes"))
    ;; BOXP-360: draft / conflict are output defects; a missing or unknown
    ;; mergeStateStatus could not be evaluated and is classified unknown.
    (doseq [[pr expected] [[{:isDraft true :mergeStateStatus "CLEAN"} "agent-system"]
                           [{:mergeStateStatus "DIRTY"} "agent-system"]
                           [{} "unknown"]
                           [{:mergeStateStatus "SOMETHING_NEW"} "unknown"]]]
      (let [merge (merge-state pr)]
        (when-not (and (= :failed (:state merge))
                       (= expected (:correction_origin
                                    (gate-correction (select-keys merge [:gate :failure-kind])))))
          (swap! failures conj (str "merge-state classification for " pr)))))
    ;; BOXP-360: only gate failures that show an output defect are agent-system
    ;; corrections; a gate that could not evaluate stays unknown.
    (doseq [[gate-result expected] [[{:gate :ci :failure-kind :check-failure} "agent-system"]
                                    [{:gate :codex-review :failure-kind :findings} "agent-system"]
                                    [{:gate :conflict :failure-kind :merge-state} "agent-system"]
                                    [{:gate :pr-url} "agent-system"]
                                    [{:gate :mergeability :failure-kind :merge-state-unknown} "unknown"]
                                    [{:gate :ci :failure-kind :timeout} "unknown"]
                                    [{:gate :mergeability :failure-kind :timeout} "unknown"]
                                    [{:gate :codex-review :failure-kind :command-error} "unknown"]
                                    [{:gate :codex-review :failure-kind :invalid-output} "unknown"]
                                    [{:gate :pr-gate} "unknown"]
                                    [{:gate :ci} "unknown"]]]
      (when-not (= expected (:correction_origin (gate-correction gate-result)))
        (swap! failures conj (str "gate-correction origin for " gate-result))))
    ;; BOXP-360: each individual gate is counted pass / fail / skip, so the
    ;; per-gate failure rate has its successes in the denominator.
    (doseq [[gate-result expected] [[{:ok? true :gate-results [["pr-url" "pass"] ["ci" "pass"] ["codex-review" "pass"]]}
                                     [["pr-url" "pass"] ["ci" "pass"] ["codex-review" "pass"]]]
                                    [{:ok? false :gate :codex-review :gate-results [["ci" "pass"] ["codex-review" "fail"]]}
                                     [["ci" "pass"] ["codex-review" "fail"]]]
                                    [{:ok? false :gate :pr-url} [["pr-url" "fail"]]]
                                    [{:ok? true :skipped? true} nil]]]
      (when-not (= expected (gate-results gate-result))
        (swap! failures conj (str "gate-results for " gate-result))))
    ;; BOXP-360: the conflict gate counts a pass when no conflict is found,
    ;; so its failure rate is not 100% after a single conflict.
    (doseq [[pr expected] [[{:mergeStateStatus "CLEAN" :statusCheckRollup [{:name "t" :status "COMPLETED" :conclusion "SUCCESS"}]}
                            [["mergeability" "pass"] ["conflict" "pass"] ["ci" "pass"]]]
                           [{:mergeStateStatus "CLEAN" :statusCheckRollup [{:name "t" :status "COMPLETED" :conclusion "FAILURE"}]}
                            [["mergeability" "pass"] ["conflict" "pass"] ["ci" "fail"]]]
                           [{:mergeStateStatus "DIRTY" :statusCheckRollup []}
                            [["mergeability" "pass"] ["conflict" "fail"]]]
                           [{:isDraft true :mergeStateStatus "DIRTY" :statusCheckRollup []}
                            [["mergeability" "fail"]]]]]
      (with-redefs [pr-view (fn [_] pr)
                    no-ci-repo? (constantly false)]
        (when-not (= expected (gate-results (wait-for-pr-state! "https://github.com/boxp/test/pull/1")))
          (swap! failures conj (str "conflict gate-results for " pr)))))
    (when (autonomy-v2-enabled?)
      (swap! failures conj "I1 autonomy v2 must remain disabled"))
    ;; Versioned projections cannot affect legacy candidate selection while off.
    ;; Include every existing route and lane, plus unsupported/new v2 routes.
    (doseq [[lane status] lane->status
            assignee (concat (keys assignee->model) claude-roles
                             ["fable" "codex-sol-high" "claude-fable" "unknown"])
            intent ["run" "pause" "cancel" "wait-human"]]
      (let [expected (when (supported-assignee? assignee)
                       (get {"backlog" :groom "ready" :implement
                             "in-progress" :implement "review" :review-fix
                             "blocked" :blocked-retry} status))
            action (candidate-action {:lane lane :status status
                                      :autonomy_version 2 :execution_intent intent
                                      :control_revision "malformed"}
                                     assignee)]
        (when (not= expected action)
          (swap! failures conj "feature-off candidate compatibility"))))
    (println "PASS: autonomy v2 remains off; legacy lane/route/intent matrix is unchanged")
    ;; The shared vault writer lock is opt-in; unset, it must be a pass-through.
    (when (and (nil? (vault-writer-lock-dir))
               (not= :value (with-vault-writer-lock (fn [] (if *vault-writer-lock-held* :locked :value)))))
      (swap! failures conj "vault writer lock must be a pass-through when not opted in"))
    (let [calls (atom [])]
      (try
        (with-redefs [install-shutdown-hook! #(swap! calls conj :install-shutdown-hook)
                      recover-locks! (fn [& _] (swap! calls conj :recover-locks))
                      activate-owner! #(do
                                         (swap! calls conj :activate-owner)
                                         (throw (ex-info "stop loop startup test" {})))]
          (loop!))
        (catch Exception _))
      (if (= [:install-shutdown-hook :recover-locks :activate-owner] @calls)
        (println "PASS: loop installs shutdown hook before recovery and owner activation")
        (do
          (println (str "FAIL: loop startup order expected hook/recover/activate got=" @calls))
          (swap! failures conj "loop startup shutdown hook order"))))

    (let [timestamp "20260710T000000Z"
          first-id (unique-run-id timestamp)
          second-id (unique-run-id timestamp)
          expected-pattern #"^20260710T000000Z-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$"]
      (if (and (not= first-id second-id)
               (re-matches expected-pattern first-id)
               (re-matches expected-pattern second-id))
        (println "PASS: run IDs remain unique within the same second")
        (do
          (println (str "FAIL: same-second run IDs must be unique: " first-id " / " second-id))
          (swap! failures conj "same-second run ID uniqueness"))))

    (doseq [[assignee expected-model] claude-builtin-models]
      (let [args (claude-model-args assignee)
            actual-model (arg-value args "--model")]
        (if (and (= (:model (resolve-claude-model assignee)) actual-model)
                 (supported-assignee? assignee)
                 (not-any? #{"--agent"} args))
          (println (str "PASS: " assignee " -> " actual-model " without legacy fable agent"))
          (do
            (println (str "FAIL: " assignee " expected=" expected-model " args=" args))
            (swap! failures conj assignee)))))
    (if (and (claude-assignee? "fable")
             (not (contains? claude-roles "fable")))
      (println "PASS: legacy fable remains a separate Claude route")
      (do
        (println "FAIL: legacy fable must remain separate from explicit Claude model mappings")
        (swap! failures conj "legacy fable route")))

    (doseq [[assignee expected-model] [["codex-astra" "gpt-6.3-astra"]
                                       ["codex"       "gpt-6.1-terra"]
                                       ["codex-sol"   "gpt-6.2-sol"]
                                       ["codex-full"  "gpt-6.2-sol"]
                                       ["codex-terra" "gpt-6.1-terra"]
                                       ["codex-mini"  "gpt-5.6-luna"]]]
      (let [actual-model (get-codex-model assignee nil)]
        (if (= actual-model expected-model)
          (println (str "PASS: " assignee " -> " actual-model))
          (do
            (println (str "FAIL: " assignee " expected=" expected-model " actual=" actual-model))
            (swap! failures conj assignee)))))
    ;; Only iterate levels allowed per assignee (e.g. no minimal for sol/astra); rejected suffixes are checked below.
    (doseq [[base-assignee expected-model] assignee->model
            reasoning-effort (get assignee->reasoning-levels base-assignee reasoning-levels)]
      (let [assignee (str base-assignee "-" reasoning-effort)
            args (codex-model-profile-args assignee nil nil)
            actual-model (arg-value args "--model")
            actual-reasoning (arg-value args "-c")]
        (if (and (= actual-model expected-model)
                 (= actual-reasoning (str "model_reasoning_effort=" reasoning-effort))
                 (supported-assignee? assignee))
          (println (str "PASS: " assignee " -> " actual-model ", " actual-reasoning))
          (do
            (println (str "FAIL: " assignee " expected model=" expected-model " reasoning level=" reasoning-effort " args=" args))
            (swap! failures conj assignee)))))
    (doseq [assignee (keys assignee->model)]
      (let [args (codex-model-profile-args assignee nil nil)]
        (if (nil? (arg-value args "-c"))
          (println (str "PASS: " assignee " keeps Codex reasoning default"))
          (do
            (println (str "FAIL: " assignee " unexpectedly overrides reasoning: " args))
            (swap! failures conj assignee)))))
    (doseq [[lane status expected-action] [["Backlog" "backlog" :groom]
                                           ["Ready" "ready" :implement]
                                           ["In Progress" "in-progress" :implement]
                                           ["Review" "review" :review-fix]
                                           ["Blocked" "blocked" :blocked-retry]]]
      (let [action (candidate-action {:lane lane :status status} "codex-sol-high")]
        (if (= action expected-action)
          (println (str "PASS: " lane " recognizes codex-sol-high"))
          (do
            (println (str "FAIL: " lane " expected action=" expected-action " actual=" action))
            (swap! failures conj lane)))))
    (doseq [assignee ["codex-invalid" "codex-terra-ultra" "unknown-high" "fable-high"
                      "claude-opus-high" "claude-sonnet-5-5" "claude-unknown"
                      "codex-astra-minimal" "codex-astra-xhigh"
                      "codex-sol-minimal" "codex-full-minimal"]]
      (if (not (supported-assignee? assignee))
        (println (str "PASS: unsupported assignee ignored: " assignee))
        (do
          (println (str "FAIL: invalid assignee was supported: " assignee))
          (swap! failures conj assignee))))
    ;; Test: codex-astra suffix assignees (valid levels only) resolve to codex-astra base for policy injection
    (doseq [assignee ["codex-astra" "codex-astra-low" "codex-astra-medium" "codex-astra-high"]]
      (let [base (:base-assignee (parse-codex-assignee assignee))]
        (if (= "codex-astra" base)
          (println (str "PASS: " assignee " -> base-assignee=" base " (astra policy applies)"))
          (do
            (println (str "FAIL: " assignee " expected base-assignee=codex-astra actual=" base))
            (swap! failures conj (str "astra-base:" assignee))))))
    (let [args (codex-model-profile-args "codex-full" "gpt-test-override" nil)
          actual-model (arg-value args "--model")]
      (if (= actual-model "gpt-test-override")
        (println (str "PASS: CODEX_TASK_BOARD_MODEL overrides assignee model -> " actual-model))
        (do
          (println (str "FAIL: CODEX_TASK_BOARD_MODEL override expected=gpt-test-override actual=" actual-model))
          (swap! failures conj "CODEX_TASK_BOARD_MODEL override"))))
    ;; BOXP-1153: the PR review gate is back on gpt-6.1-terra by default (BOXP-919 had used
    ;; gpt-6.2-sol); the direct/delegation default route (codex) is gpt-6.1-terra too;
    ;; CODEX_TASK_BOARD_MODEL/PROFILE still override.
    (doseq [[label env-model env-profile expected]
            [["default" nil nil ["--model" "gpt-6.1-terra"]]
             ["empty env model" "" nil ["--model" "gpt-6.1-terra"]]
             ["env override" "gpt-test" "review-profile" ["--model" "gpt-test" "--profile" "review-profile"]]]]
      (let [args (codex-review-model-profile-args env-model env-profile)]
        (if (= args expected)
          (println (str "PASS: codex-review gate model (" label ") -> " args))
          (do
            (println (str "FAIL: codex-review gate model (" label ") expected=" expected " actual=" args))
            (swap! failures conj (str "codex-review model " label))))))
    (let [actual-model (arg-value (codex-model-profile-args "codex" nil nil) "--model")]
      (if (= actual-model "gpt-6.1-terra")
        (println (str "PASS: default codex route unchanged by review gate model -> " actual-model))
        (do
          (println (str "FAIL: default codex route expected=gpt-6.1-terra actual=" actual-model))
          (swap! failures conj "default codex route"))))

    ;; Test: collect-completed-futures! collects done futures and leaves pending ones
    (reset! in-flight-futures {})
    (let [p (promise)
          f-pending (future @p)
          f-done (future 42)]
      (Thread/sleep 50)
      (swap! in-flight-futures assoc "TEST-DONE" f-done "TEST-PENDING" f-pending)
      (let [done (collect-completed-futures!)]
        (cond
          (not= ["TEST-DONE"] done)
          (do (println (str "FAIL: collect-completed-futures! done expected=[TEST-DONE] got=" done))
              (swap! failures conj "collect-completed-futures! done list"))

          (not (contains? @in-flight-futures "TEST-PENDING"))
          (do (println "FAIL: collect-completed-futures! removed pending future")
              (swap! failures conj "collect-completed-futures! pending kept"))

          (contains? @in-flight-futures "TEST-DONE")
          (do (println "FAIL: collect-completed-futures! kept done future")
              (swap! failures conj "collect-completed-futures! done removed"))

          :else
          (println "PASS: collect-completed-futures! collects done and keeps pending")))
      (deliver p :done)
      @f-pending)
    (reset! in-flight-futures {})

    ;; Test: tick! starts new candidates alongside already in-flight tickets
    ;; and does NOT restart in-flight tickets
    (reset! in-flight-futures {})
    (let [p-a (promise)
          f-a (future @p-a)
          started-ids (atom [])
          test-candidates [{:ticket-id "TEST-A" :lane "In Progress" :status "in-progress"}
                           {:ticket-id "TEST-B" :lane "In Progress" :status "in-progress"}]]
      (swap! in-flight-futures assoc "TEST-A" f-a)
      (with-redefs [candidate-cards (fn [] test-candidates)
                    recover-locks! (fn [] nil)
                    draining? (fn [] false)
                    sync-all! (fn [] nil)
                    process-card! (fn [{:keys [ticket-id]}]
                                    (swap! started-ids conj ticket-id)
                                    true)]
        (tick!)
        ;; Wait for started futures to complete within the with-redefs scope
        ;; so process-card! is still redefined when futures execute
        (Thread/sleep 200))
      (doseq [[_ f] @in-flight-futures]
        (when (future-done? f) (try @f (catch Exception _))))
      (cond
        (not (contains? (set @started-ids) "TEST-B"))
        (do (println "FAIL: tick! did not start new candidate TEST-B while TEST-A was in flight")
            (swap! failures conj "tick! starts new candidate alongside in-flight"))

        (contains? (set @started-ids) "TEST-A")
        (do (println "FAIL: tick! restarted in-flight ticket TEST-A")
            (swap! failures conj "tick! skips in-flight ticket"))

        :else
        (println "PASS: tick! starts new candidates without restarting in-flight tickets"))
      (deliver p-a :done)
      @f-a)
    (reset! in-flight-futures {})

    ;; Test: concurrent update-frontmatter! and append-note! on the same ticket do not lose writes.
    ;; Uses a CountDownLatch hook inside write-lines! to force update-frontmatter! to pause
    ;; AFTER its read and BEFORE its write, while append-note! runs concurrently.
    ;; A separate releaser thread delivers write-proceed after a short delay so there is no
    ;; deadlock even when append-note! blocks on the mutex.  Without the mutex this test would
    ;; deterministically lose the appended note; with the mutex both writes are preserved.
    (let [tmp-dir (fs/create-temp-dir)
          ticket-id "TEST-RACE"
          ticket-file (fs/path tmp-dir (str ticket-id ".md"))
          initial-content "---\nstatus: init\nassignee: codex\n---\n\n## Notes\n"]
      (spit (str ticket-file) initial-content)
      (with-redefs [tickets-dir (fn [] tmp-dir)]
        (let [first-write-latch (java.util.concurrent.CountDownLatch. 1)
              write-proceed (promise)
              first-write? (atom true)
              orig-write write-lines!]
          (with-redefs [write-lines! (fn [path lines]
                                       ;; On the first write call (from update-frontmatter!),
                                       ;; signal that the read is done and pause before writing.
                                       ;; This creates a deterministic race window.
                                       (when (compare-and-set! first-write? true false)
                                         (.countDown first-write-latch)
                                         @write-proceed)
                                       (orig-write path lines))]
            ;; f1: update-frontmatter! -- will pause inside write-lines! hook
            (let [f1 (future (update-frontmatter! ticket-id {:status "updated"}))
                  ;; Releaser thread: delivers write-proceed after a delay so f1 can finish
                  ;; regardless of whether the main thread is blocked on the mutex.
                  f-release (future
                              (.await first-write-latch)
                              (Thread/sleep 50)
                              (deliver write-proceed :go))]
              ;; Wait for f1 to have completed its read (inside its lock window)
              (.await first-write-latch)
              ;; Call append-note! now: with mutex it blocks until f1 finishes;
              ;; without mutex it reads the stale file and its write gets overwritten by f1.
              (append-note! ticket-id "important-note")
              @f-release
              @f1)))
        (let [content (slurp (str ticket-file))
              has-update (str/includes? content "status: updated")
              has-note   (str/includes? content "important-note")]
          (cond
            (not has-update)
            (do (println "FAIL: concurrent write lost frontmatter update")
                (swap! failures conj "ticket-file-race: frontmatter update preserved"))
            (not has-note)
            (do (println "FAIL: concurrent write lost appended note")
                (swap! failures conj "ticket-file-race: appended note preserved"))
            :else
            (println "PASS: mutex prevented concurrent write race; both frontmatter and note preserved")))))

    ;; Test: workspace prune eligibility, settings and scheduling (pure functions)
    (let [today-date (java.time.LocalDate/parse "2026-10-01")
          now-instant (java.time.Instant/parse "2026-10-01T12:00:00Z")
          cases [["prune: missing ticket is not eligible"
                  (prune-ticket-decision nil today-date 3)
                  {:eligible? false :reason "ticket-missing"}]
                 ["prune: done ticket closed exactly retention days ago is eligible"
                  (prune-ticket-decision {:status "done" :closed "2026-09-28"} today-date 3)
                  {:eligible? true}]
                 ["prune: done ticket inside retention is not eligible"
                  (prune-ticket-decision {:status "done" :closed "2026-09-29"} today-date 3)
                  {:eligible? false :reason "within-retention"}]
                 ["prune: stale closed on a non-done ticket is not eligible"
                  (prune-ticket-decision {:status "blocked" :closed "2026-07-15"} today-date 3)
                  {:eligible? false :reason "not-done"}]
                 ["prune: done ticket without closed is not eligible"
                  (prune-ticket-decision {:status "done" :closed ""} today-date 3)
                  {:eligible? false :reason "closed-missing"}]
                 ["prune: old run is eligible"
                  (prune-run-decision "20260928T120000Z-a8f301d6-92b8-4218-b605-b9680d35ff4a" now-instant 3)
                  {:eligible? true}]
                 ["prune: run inside retention is not eligible"
                  (prune-run-decision "20260928T120001Z-a8f301d6-92b8-4218-b605-b9680d35ff4a" now-instant 3)
                  {:eligible? false :reason "within-retention"}]
                 ["prune: legacy run id without UUID suffix is eligible"
                  (prune-run-decision "20260709T124714Z" now-instant 3)
                  {:eligible? true}]
                 ["prune: run without timestamp is not eligible"
                  (prune-run-decision "manual-run" now-instant 3)
                  {:eligible? false :reason "run-id-timestamp-unparseable"}]
                 ["prune: ssh origin maps to owner/repo"
                  (github-repo-from-remote-url "git@github.com:boxp/arch.git\n")
                  "boxp/arch"]
                 ["prune: https origin maps to owner/repo"
                  (github-repo-from-remote-url "https://github.com/boxp/is01-linux")
                  "boxp/is01-linux"]
                 ["prune: non-GitHub origin is rejected"
                  (github-repo-from-remote-url "https://notgithub.com/boxp/arch.git")
                  nil]
                 ["prune: local path origin is rejected"
                  (github-repo-from-remote-url "/tmp/github.com/boxp/arch")
                  nil]
                 ["prune: enabled by default" (parse-prune-enabled nil) {:value true}]
                 ["prune: 0 disables" (parse-prune-enabled "0") {:value false}]
                 ["prune: invalid enabled flag falls back to default"
                  (parse-prune-enabled "maybe") {:value true :invalid? true}]
                 ["prune: retention days parsed" (parse-bounded-long "7" 3 0) {:value 7}]
                 ["prune: negative retention falls back to default"
                  (parse-bounded-long "-1" 3 0) {:value 3 :invalid? true}]
                 ["prune: non-numeric interval falls back to default"
                  (parse-bounded-long "6h" 21600 1) {:value 21600 :invalid? true}]
                 ["prune: first pass is due"
                  (workspace-prune-due? {:future nil :last-started-nanos nil} 0 21600) true]
                 ["prune: not due before the interval"
                  (workspace-prune-due? {:future (doto (promise) (deliver :done)) :last-started-nanos 0}
                                        (* 21599 1000000000) 21600)
                  false]
                 ["prune: due after the interval"
                  (workspace-prune-due? {:future (doto (promise) (deliver :done)) :last-started-nanos 0}
                                        (* 21600 1000000000) 21600)
                  true]
                 ["prune: not due while the previous pass is running"
                  (workspace-prune-due? {:future (promise) :last-started-nanos 0}
                                        (* 99999 1000000000) 21600)
                  false]]]
      (doseq [[label actual expected] cases]
        (if (= expected actual)
          (println (str "PASS: " label))
          (do
            (println (str "FAIL: " label " expected=" (pr-str expected) " actual=" (pr-str actual)))
            (swap! failures conj label)))))

    (let [tmp (fs/create-temp-dir {:prefix "stale-proc-hold"})
          run-real (fs/real-path (fs/create-dirs (fs/path tmp "run")))
          outside (fs/create-dirs (fs/path tmp "elsewhere"))
          mi (fs/path tmp "mountinfo")
          mi-inside (fs/path tmp "mountinfo-inside")
          proc-ok (fs/create-dirs (fs/path tmp "proc-ok"))
          proc-in (fs/create-dirs (fs/path tmp "proc-in"))
          proc-empty (fs/create-dirs (fs/path tmp "proc-empty"))
          proc-bad (fs/create-dirs (fs/path tmp "proc-bad"))]
      (try
        (spit (str mi) "22 1 0:1 / / rw - overlay overlay rw\n")
        (spit (str mi-inside) (str "22 1 0:1 / / rw - overlay overlay rw\n"
                                   "23 22 0:2 / " (str run-real) "/m rw - tmpfs tmpfs rw\n"))
        (fs/create-dirs (fs/path proc-ok "1"))
        (fs/create-sym-link (fs/path proc-ok "1" "cwd") outside)
        (fs/create-dirs (fs/path proc-in "1"))
        (fs/create-sym-link (fs/path proc-in "1" "cwd") run-real)
        (fs/create-dirs (fs/path proc-bad "1"))
        (fs/create-sym-link (fs/path proc-bad "1" "cwd") (fs/path proc-bad "1" "cwd"))
        (doseq [[label actual expected]
                [["proc hold clean" (stale-process-hold run-real (str mi) (str proc-ok)) nil]
                 ["proc hold mountinfo missing" (stale-process-hold run-real (str (fs/path tmp "nope")) (str proc-ok)) "mount-info-unavailable"]
                 ["proc hold mountinfo empty" (stale-process-hold run-real (str proc-empty) (str proc-ok)) "mount-info-unavailable"]
                 ["proc hold mount inside" (stale-process-hold run-real (str mi-inside) (str proc-ok)) "mount-present"]
                 ["proc hold proc missing" (stale-process-hold run-real (str mi) (str (fs/path tmp "noproc"))) "process-scan-unavailable"]
                 ["proc hold proc empty" (stale-process-hold run-real (str mi) (str proc-empty)) "process-scan-unavailable"]
                 ["proc hold cwd inside" (stale-process-hold run-real (str mi) (str proc-in)) "process-active"]
                 ["proc hold cwd unreadable" (stale-process-hold run-real (str mi) (str proc-bad)) "process-cwd-unreadable"]
                 ;; Real procfs mountinfo must be readable (bb slurp fails on it).
                 ["proc hold real procfs mountinfo"
                  (when (fs/exists? "/proc/self/mountinfo")
                    (stale-process-hold run-real "/proc/self/mountinfo" (str proc-ok)))
                  nil]]]
          (if (= actual expected) (println (str "PASS: " label))
              (do (println (str "FAIL: " label " actual=" (pr-str actual))) (swap! failures conj label))))
        (finally (fs/delete-tree tmp))))

    (let [ids ["20260928T000000Z" "20260929T000000Z" "20260930T000000Z" "bad"]
          instant (java.time.Instant/parse "2026-10-01T12:00:00Z")
          cases [["valid lock" (lock-prune-info {:ticket "BOXP-1" :run-id "run"} "BOXP-1") {:reason "locked-active" :active-run-id "run"}]
                 ["lock without ticket" (lock-prune-info {:run-id "run"} "BOXP-1") {:reason "locked-active" :active-run-id "run"}]
                 ["nil lock" (lock-prune-info nil "BOXP-1") {:reason "locked"}]
                 ["blank lock run" (lock-prune-info {:run-id " "} "BOXP-1") {:reason "locked"}]
                 ["missing lock run" (lock-prune-info {} "BOXP-1") {:reason "locked"}]
                 ["non-string lock run" (lock-prune-info {:run-id 1} "BOXP-1") {:reason "locked"}]
                 ["mismatched lock ticket" (lock-prune-info {:ticket "BOXP-2" :run-id "run"} "BOXP-1") {:reason "locked"}]
                 ["stale old" (:eligible? (stale-run-decision (first ids) ids instant 12 2)) true]
                 ["stale latest" (:reason (stale-run-decision (nth ids 2) ids instant 12 2)) "latest-run"]
                 ["stale unknown" (:reason (stale-run-decision "bad" ids instant 12 2)) "run-id-timestamp-unparseable"]
                 ["unknown does not consume slot" (:reason (stale-run-decision (nth ids 1) ids instant 12 2)) "latest-run"]
                 ["latest survives unknowns" (:reason (stale-run-decision (nth ids 2) (concat ids ["bad2"]) instant 12 2)) "latest-run"]
                 ["second latest survives unknowns" (:reason (stale-run-decision (nth ids 1) (concat ids ["bad2"]) instant 12 2)) "latest-run"]
                 ["stale hours" (:reason (stale-run-decision (first ids) ids instant 100 1)) "within-stale-retention"]
                 ["ignored cache" (boolean (ignored-allowed? "x/.clj-kondo/.cache/a")) true]
                 ["ignored node" (boolean (ignored-allowed? "x/node_modules/a")) true]
                 ["disk low bytes" (boolean (disk-low? 9 50 10 3)) true]
                 ["disk low inodes" (boolean (disk-low? 10 2 10 3)) true]
                 ["disk equal" (boolean (disk-low? 10 3 10 3)) false]
                 ["stale default hours" (parse-bounded-long nil 12 1) {:value 12}]
                 ["stale invalid keep" (parse-bounded-long "0" 2 1) {:value 2 :invalid? true}]]]
      (doseq [[label actual expected] (concat cases (map #(vector (str "ignored " %) (boolean (ignored-allowed? %)) false)
                                                          ["dist/" "out.csv" ".env" "results/" ".lsp/other"]))]
        (if (= actual expected) (println (str "PASS: " label))
            (do (println (str "FAIL: " label)) (swap! failures conj label)))))
    (let [started (atom []) pruned (atom false)]
      (with-redefs [candidate-cards (fn [] [{:ticket-id "TEST-DISK" :lane "Ready"}])
                    recover-locks! (fn [] nil) draining? (fn [] false) sync-all! (fn [] nil)
                    disk-guard (fn [] {:low? true :free-bytes 1 :free-inode-percent 1})
                    maybe-start-workspace-prune! (fn [& _] (reset! pruned true))
                    process-card! (fn [card] (swap! started conj card))]
        (tick!))
      (if (and (empty? @started) @pruned) (println "PASS: disk guard blocks tick")
          (swap! failures conj "disk guard blocks tick")))

    ;; BOXP-638 S3a: two-stage guard and capacity-relief starts.
    (let [gib 1073741824
          check (fn [label actual expected]
                  (if (= actual expected) (println (str "PASS: " label))
                      (do (println (str "FAIL: " label " actual=" (pr-str actual))) (swap! failures conj label))))
          stage (fn [free inode] (with-redefs [disk-guard-measure (fn [] {:free-bytes free :free-inode-percent inode})]
                                   (select-keys (disk-guard) [:low? :soft? :relief-ok?])))]
      (check "guard ok above soft" (stage (* 20 gib) 50) {:low? false :soft? false :relief-ok? false})
      (check "guard soft between" (stage (* 12 gib) 50) {:low? false :soft? true :relief-ok? false})
      (check "guard hard relief ok" (stage (* 6 gib) 50) {:low? true :soft? false :relief-ok? true})
      (check "guard hard below relief" (stage (* 3 gib) 50) {:low? true :soft? false :relief-ok? false})
      (check "guard hard inode no relief" (stage (* 20 gib) 1) {:low? true :soft? false :relief-ok? false})
      (check "guard unmeasured allows" (stage nil nil) {:low? false :soft? false :relief-ok? false})
      (with-redefs [ticket-frontmatter-or-nil (fn [id] (case id "R" {:capacity_relief " True "} "N" {:capacity_relief "false"}
                                                          "L" {:capacity_relief "true" :assignee "localllm-coder"} nil))
                    ticket-has-run-workspace? (fn [id] (= id "C"))]
        (let [cards [{:ticket-id "R"} {:ticket-id "N"} {:ticket-id "C"} {:ticket-id "X"}]
              ids (fn [r] (update r :start #(mapv :ticket-id %)))]
          (check "admit ok" (ids (disk-guard-admit cards {})) {:start ["R" "N" "C" "X"] :relief #{} :waiting 0})
          (check "admit soft continuing+relief" (ids (disk-guard-admit cards {:soft? true})) {:start ["R" "C"] :relief #{} :waiting 2})
          (check "admit hard relief only" (ids (disk-guard-admit cards {:low? true :relief-ok? true})) {:start ["R"] :relief #{"R"} :waiting 3})
          (check "admit hard below relief" (ids (disk-guard-admit cards {:low? true :relief-ok? false})) {:start [] :relief #{} :waiting 4})
          (check "admit hard coder relief waits" (ids (disk-guard-admit [{:ticket-id "L"} {:ticket-id "R"}] {:low? true :relief-ok? true}))
                 {:start ["R"] :relief #{"R"} :waiting 1})
          (check "admit soft coder relief starts with checkout" (ids (disk-guard-admit [{:ticket-id "L"}] {:soft? true}))
                 {:start ["L"] :relief #{} :waiting 0})))
      (let [seen (atom []) pruned (atom false)]
        (with-redefs [candidate-cards (fn [] [{:ticket-id "TEST-RELIEF" :lane "Ready"} {:ticket-id "TEST-NORMAL" :lane "Ready"}])
                      recover-locks! (fn [] nil) draining? (fn [] false) sync-all! (fn [] nil)
                      disk-guard (fn [] {:low? true :relief-ok? true :free-bytes (* 6 gib) :free-inode-percent 50})
                      capacity-relief-startable-without-checkout? (fn [id] (= id "TEST-RELIEF"))
                      maybe-start-workspace-prune! (fn [& _] (reset! pruned true))
                      process-card! (fn [card] (swap! seen conj [(:ticket-id card) *capacity-relief-no-checkout?*]) true)]
          (tick!)
          (doseq [[_ f] @in-flight-futures] (deref f 5000 nil))
          (reset! in-flight-futures {}))
        (check "hard stage starts relief only without checkout" [@seen @pruned] [[["TEST-RELIEF" true]] true]))
      (let [tmp (fs/create-temp-dir {:prefix "s3a-relief"})
            called (atom 0)]
        (with-redefs [run-workspace-dir (fn [_ _] (fs/path tmp "ws"))
                      run-dir (fn [_ _] (fs/path tmp "run"))
                      ticket-repos (fn [_] ["boxp/arch"])
                      prepare-repo-worktree! (fn [& _] (swap! called inc) {:repo "boxp/arch" :path "/x"})
                      record-workspace-prepare! (fn [& _] {})]
          (let [w (binding [*capacity-relief-no-checkout?* true] (prepare-run-workspace! "T" "r"))]
            (check "relief workspace has no checkout" [@called (:repo-worktrees w) (:capacity-relief w)] [0 [] true])
            (check "relief prompt explains" (str/includes? (workspace-prompt w) "capacity-relief run") true))
          (let [w (prepare-run-workspace! "T" "r2")]
            (check "normal workspace checks out" [@called (boolean (:capacity-relief w))] [1 false])))
        (fs/delete-tree tmp)))

    ;; Shutdown race: an agent registered while `stop-in-flight-agents!` is
    ;; waiting, and one registered after it finished, must both be killed.
    (let [wait-for-file! (fn [path]
                           (let [deadline (+ (System/currentTimeMillis) 5000)]
                             (while (and (not (fs/exists? path)) (< (System/currentTimeMillis) deadline))
                               (Thread/sleep 20))))
          start-resistant! (fn []
                             ;; Only return once the trap is installed, otherwise a
                             ;; TERM sent right after start would still kill it.
                             (let [ready (str (fs/create-temp-file {:prefix "shutdown-ready"}))]
                               (fs/delete ready)
                               (let [proc (:proc (p/process ["setsid" "sh" "-c"
                                                             (str "trap '' TERM; : > " ready "; exec sleep 60")]
                                                            {:out :string :err :string}))]
                                 (wait-for-file! ready)
                                 (fs/delete-if-exists ready)
                                 proc)))
          early (start-resistant!)
          late (atom nil)
          after (atom nil)
          orphaning (atom nil)
          ;; Created by the child itself; `wait-for-file!` must not see an empty file.
          orphan-pid-file (let [path (str (fs/create-temp-file {:prefix "shutdown-orphan" :suffix ".pid"}))]
                            (fs/delete path)
                            path)
          orphan-pid (fn [] (when (fs/exists? orphan-pid-file)
                              (some-> (slurp orphan-pid-file) str/trim not-empty)))
          ;; A killed orphan may linger as a zombie until init reaps it, so
          ;; treat zombies as stopped and allow a short settle time.
          orphan-alive? (fn []
                          (when-let [pid (orphan-pid)]
                            (let [deadline (+ (System/currentTimeMillis) 3000)]
                              (loop []
                                (let [stat (str/trim (:out @(p/process ["ps" "-o" "stat=" "-p" pid] {:out :string :err :string})))
                                      alive (and (seq stat) (not (str/starts-with? stat "Z")))]
                                  (if (and alive (< (System/currentTimeMillis) deadline))
                                    (do (Thread/sleep 50) (recur))
                                    alive))))))]
      (try
        (reset! shutdown-requested? true)
        (register-agent-process! "shutdown-race-early" early)
        (let [stopper (future (with-redefs [shutdown-agent-grace-seconds (constantly 2)]
                                (stop-in-flight-agents!)))]
          (Thread/sleep 500)
          (reset! late (start-resistant!))
          (register-agent-process! "shutdown-race-late" @late)
          ;; Agent that exits on TERM but leaves a TERM-ignoring child behind,
          ;; and is unregistered (as `run-agent!` does) before the final KILL.
          (reset! orphaning (:proc (p/process ["setsid" "sh" "-c"
                                               (str "sh -c 'trap \"\" TERM; echo $$ > " orphan-pid-file "; exec sleep 60' & wait")]
                                              {:out :string :err :string})))
          ;; Wait for the child's trap before the registration TERMs the group.
          (wait-for-file! orphan-pid-file)
          (register-agent-process! "shutdown-race-orphaning" @orphaning)
          (.waitFor ^java.lang.Process @orphaning 3 java.util.concurrent.TimeUnit/SECONDS)
          (unregister-agent-process! "shutdown-race-orphaning")
          @stopper)
        (reset! after (start-resistant!))
        (register-agent-process! "shutdown-race-after" @after)
        (doseq [p [early @late @after]]
          (try (.waitFor ^java.lang.Process p 3 java.util.concurrent.TimeUnit/SECONDS)
               (catch Exception _ nil)))
        (if (and @in-flight-agents-stopped?
                 (not (.isAlive ^java.lang.Process early))
                 (not (.isAlive ^java.lang.Process @late))
                 (not (.isAlive ^java.lang.Process @after))
                 (some? (orphan-pid))
                 (not (orphan-alive?)))
          (println "PASS: agents registered during or after shutdown are killed")
          (do
            (println (str "FAIL: shutdown race: early-alive=" (.isAlive ^java.lang.Process early)
                          " late-alive=" (some-> @late (.isAlive))
                          " after-alive=" (some-> @after (.isAlive))
                          " orphan-pid=" (orphan-pid) " orphan-alive=" (orphan-alive?)))
            (swap! failures conj "agents registered during shutdown are killed")))
        (finally
          (when-let [pid (orphan-pid)]
            @(p/process ["/bin/kill" "-KILL" pid] {:out :string :err :string}))
          (fs/delete-if-exists orphan-pid-file)
          (doseq [p (remove nil? [early @late @after @orphaning])]
            (kill-process-group! p "KILL"))
          (reset! in-flight-agent-processes {})
          (reset! in-flight-agents-stopped? false)
          (reset! shutdown-requested? false))))

    ;; Shutdown after the lock was taken or after the agent exited normally:
    ;; `run-agent!` reports the stale `shutdown?` it observed at exit, so
    ;; `process-card!` must consult the live flag before the start transition,
    ;; before the review gate and before committing lane / frontmatter / lock
    ;; changes. Each window must record the run as interrupted and keep the
    ;; lock for the next owner; a transition already begun runs to completion.
    (doseq [[label raise-at] [["shutdown raised before the start transition" :before-start]
                              ["shutdown raised during the start transition" :during-start]
                              ["shutdown raised after agent exit" :after-agent]
                              ["shutdown raised during the review gate" :during-gate]
                              ;; Once the commit section was entered the flag no
                              ;; longer interrupts it: the lane / frontmatter /
                              ;; Notes / lock transition runs to completion
                              ;; (the hook waits for it instead), so the card is
                              ;; never left half moved.
                              ["shutdown raised during the lifecycle commit" :during-commit]]]
      (let [calls (atom [])
            record! (fn [k & args] (swap! calls conj (into [k] args)) nil)
            lock {:run-id (str "shutdown-commit-" (name raise-at)) :owner-id "test-owner"}
            ;; The start cases drive a Ready card so the start transition itself
            ;; moves the lane; the others start from In Progress.
            start-case? (#{:before-start :during-start} raise-at)
            card (if start-case?
                   {:ticket-id "TEST-SHUTDOWN" :lane "Ready" :status "ready"}
                   {:ticket-id "TEST-SHUTDOWN" :lane "In Progress" :status "in-progress"})]
        (try
          (with-redefs [ticket-frontmatter (fn [_] {:assignee "claude-fable"})
                        candidate-action (fn [& _] :implement)
                        acquire-lock! (fn [& _]
                                        (when (= :before-start raise-at)
                                          (request-shutdown!))
                                        lock)
                        heartbeat! (fn [& _] (future nil))
                        ;; The fake lock has no file; ownership is not what
                        ;; this case is about (BOXP-737 has its own cases).
                        lifecycle-commit-owner? (fn [& _] true)
                        move-card! (fn [& args]
                                     (apply record! :move-card! args)
                                     (when (#{:during-start :during-commit} raise-at)
                                       (request-shutdown!)))
                        update-frontmatter! (partial record! :update-frontmatter!)
                        append-note! (partial record! :append-note!)
                        mark-run! (fn [_ _ status _] (record! :mark-run! status))
                        release-lock! (partial record! :release-lock!)
                        block-ticket! (fn [& _] (record! :block-ticket!) true)
                        restore-card-state! (partial record! :restore-card-state!)
                        persist-pr-gate-diagnostic! (fn [& _] (record! :persist-pr-gate-diagnostic!) nil)
                        record-gate-pr-registrations! (fn [& _] nil)
                        record-pr-gate-failure! (fn [& _] (record! :record-pr-gate-failure!) nil)
                        clear-pr-gate-retries! (partial record! :clear-pr-gate-retries!)
                        reserve-gate-budget-run! (fn [& _] true)
                        ;; BOXP-826: these harnesses test the lifecycle order, not the assignment check.
                        end-assignment-transition (fn [_ _ revision _] (if revision {:kind :superseded :revision revision} {:kind :normal}))
                        pending-assignment-check? (fn [_] false)
                        start-state-current? (fn [& _] true)
                        log! (fn [& _] nil)
                        run-agent! (fn [& _]
                                     (record! :run-agent!)
                                     (when (= :after-agent raise-at)
                                       (reset! shutdown-requested? true))
                                     {:exit 0 :result "review" :run-id (:run-id lock)
                                      :dir "/nonexistent" :last-message "https://github.com/boxp/arch/pull/1"
                                      :idle-timeout? false :shutdown? false})
                        review-gate! (fn [& _]
                                       (record! :review-gate!)
                                       (when (= :during-gate raise-at)
                                         (reset! shutdown-requested? true))
                                       {:ok? true :pr-urls ["https://github.com/boxp/arch/pull/1"]})
                        ;; The real one writes under the deployed state root.
                        consume-continuation! (fn [_ _ gate] gate)
                        clear-continuation-budget! (fn [_] nil)]
            (process-card! card))
          (finally
            (reset! shutdown-requested? false)))
        (let [kinds (set (map first @calls))
              count-of (fn [k] (count (filter #(= k (first %)) @calls)))
              agent-ran? (contains? kinds :run-agent!)
              gate-ran? (contains? kinds :review-gate!)
              expected-agent? (not start-case?)
              expected-gate? (#{:during-gate :during-commit} raise-at)
              interrupted? (some #{[:mark-run! :interrupted]} @calls)
              committed? (and (some #{[:mark-run! :succeeded]} @calls)
                              (every? kinds [:move-card! :update-frontmatter! :release-lock!
                                             :persist-pr-gate-diagnostic! :clear-pr-gate-retries!])
                              (= 2 (count-of :append-note!)))
              ;; Nothing after the start transition was written.
              untouched? (and (not-any? #{[:mark-run! :succeeded] [:mark-run! :retrying]} @calls)
                              (not-any? kinds [:release-lock! :block-ticket! :restore-card-state!
                                               :persist-pr-gate-diagnostic! :record-pr-gate-failure!
                                               :clear-pr-gate-retries!])
                              (case raise-at
                                ;; Lock taken, flag already up: no lane / frontmatter / Note at all.
                                :before-start (and (zero? (count-of :move-card!))
                                                   (zero? (count-of :update-frontmatter!))
                                                   (zero? (count-of :append-note!)))
                                ;; Start transition completes; nothing else.
                                :during-start (and (= [[:move-card! "TEST-SHUTDOWN" "in-progress"]] (filter #(= :move-card! (first %)) @calls))
                                                   (= 1 (count-of :update-frontmatter!))
                                                   (= 1 (count-of :append-note!)))
                                (and (zero? (count-of :move-card!))
                                     (zero? (count-of :update-frontmatter!))
                                     (= 1 (count-of :append-note!)))))
              ok? (and (= (boolean expected-agent?) agent-ran?)
                       (= (boolean expected-gate?) gate-ran?)
                       (zero? @committing-cards)
                       (if (= :during-commit raise-at)
                         (and committed? (not interrupted?))
                         (and interrupted? untouched?)))]
          (if ok?
            (println (str "PASS: " label
                          (case raise-at
                            :during-commit " completes the commit and releases the lock"
                            :during-start " completes the start transition, skips the agent and keeps the lock"
                            " keeps the lock and records an interrupted run")))
            (do
              (println (str "FAIL: " label " committing=" @committing-cards " calls=" (pr-str @calls)))
              (swap! failures conj label))))))

    ;; BOXP-737 (spec R1-R5): a run that lost its lock while the review gate ran
    ;; writes only its own summary, also when the gate failed (no gate counters
    ;; or correction event) and when a shutdown was requested meanwhile (no
    ;; run.interrupted event). It neither moves the card nor touches the lock.
    (doseq [[label shutdown? gate-ok?]
            [["lock lost during a failed review gate records nothing but the summary" false false]
             ["lock lost and shutdown requested during the review gate records nothing but the summary" true true]]]
      (let [calls (atom [])
            record! (fn [k & args] (swap! calls conj (into [k] args)) nil)
            lock {:run-id "lock-lost-run" :owner-id "test-owner"}]
        (try
          (with-redefs [ticket-frontmatter (fn [_] {:assignee "claude-fable"})
                        candidate-action (fn [& _] :implement)
                        acquire-lock! (fn [& _] lock)
                        heartbeat! (fn [& _] (future nil))
                        lifecycle-commit-owner? (fn [& _] false)
                        move-card! (partial record! :move-card!)
                        update-frontmatter! (partial record! :update-frontmatter!)
                        append-note! (partial record! :append-note!)
                        mark-run! (fn [_ _ status m] (record! :mark-run! status (:reason m)))
                        release-lock! (partial record! :release-lock!)
                        block-ticket! (fn [& _] (record! :block-ticket!) true)
                        restore-card-state! (partial record! :restore-card-state!)
                        record-ai-ops-gate! (partial record! :record-ai-ops-gate!)
                        record-ai-ops-event! (fn [_ _ _ _ word _]
                                               (when-not (= "started" word)
                                                 (record! :record-ai-ops-event! word)))
                        record-ai-ops-finish! (partial record! :record-ai-ops-finish!)
                        record-task-board-event! (partial record! :record-task-board-event!)
                        persist-pr-gate-diagnostic! (fn [& _] (record! :persist-pr-gate-diagnostic!) nil)
                        record-gate-pr-registrations! (fn [& _] (record! :record-gate-pr-registrations!))
                        record-pr-gate-failure! (fn [& _] (record! :record-pr-gate-failure!) nil)
                        clear-pr-gate-retries! (partial record! :clear-pr-gate-retries!)
                        reserve-gate-budget-run! (fn [& _] true)
                        ;; BOXP-826: these harnesses test the lifecycle order, not the assignment check.
                        end-assignment-transition (fn [_ _ revision _] (if revision {:kind :superseded :revision revision} {:kind :normal}))
                        pending-assignment-check? (fn [_] false)
                        start-state-current? (fn [& _] true)
                        log! (fn [& _] nil)
                        run-agent! (fn [& _]
                                     {:exit 0 :result "continue" :run-id (:run-id lock)
                                      :dir "/nonexistent" :last-message "https://github.com/boxp/arch/pull/1"
                                      :idle-timeout? false :shutdown? false})
                        review-gate! (fn [& _]
                                       (record! :review-gate!)
                                       (when shutdown? (reset! shutdown-requested? true))
                                       {:ok? gate-ok? :gate (when-not gate-ok? :ci) :failure-kind (when-not gate-ok? :check-failure)
                                        :pr-urls ["https://github.com/boxp/arch/pull/1"]})
                        consume-continuation! (fn [_ _ gate] gate)
                        clear-continuation-budget! (fn [_] nil)]
            (process-card! {:ticket-id "TEST-LOCK-LOST" :lane "In Progress" :status "in-progress"}))
          (finally
            (reset! shutdown-requested? false)))
        (let [expected [[:append-note! "TEST-LOCK-LOST"
                         "Codex task-board run lock-lost-run started from In Progress with action implement using claude-fable."]
                        [:review-gate!]
                        [:mark-run! :interrupted "lock ownership lost before lifecycle commit"]]]
          (if (and (= expected @calls) (zero? @committing-cards))
            (println (str "PASS: " label))
            (do
              (println (str "FAIL: " label " committing=" @committing-cards " calls=" (pr-str @calls)))
              (swap! failures conj label))))))

    ;; BOXP-737 (spec R12): a takeover may land before any ownership check of
    ;; the run end. Whatever the point, a run that ends lock-lost has written
    ;; nothing after the agent except its summary (no gate counters, correction
    ;; event, diagnostic, lane or Notes), and a run that passed a check commits.
    (doseq [takeover-at (range 0 4)]
      (let [label (str "takeover before ownership check #" (inc takeover-at)
                       " leaves either a full commit or only the summary")
            calls (atom [])
            checks (atom 0)
            record! (fn [k & args] (swap! calls conj (into [k] args)) nil)
            lock {:run-id "takeover-point-run" :owner-id "test-owner"}]
        (with-redefs [ticket-frontmatter (fn [_] {:assignee "claude-fable"})
                      candidate-action (fn [& _] :implement)
                      acquire-lock! (fn [& _] lock)
                      heartbeat! (fn [& _] (future nil))
                      lifecycle-commit-owner? (fn [& _] (< (dec (swap! checks inc)) takeover-at))
                      move-card! (partial record! :move-card!)
                      update-frontmatter! (partial record! :update-frontmatter!)
                      append-note! (fn [_ note] (when-not (str/starts-with? note "Codex task-board run takeover-point-run started")
                                                  (record! :append-note!)))
                      mark-run! (fn [_ _ status m] (record! :mark-run! status (:reason m)))
                      release-lock! (partial record! :release-lock!)
                      block-ticket! (fn [& _] (record! :block-ticket!) true)
                      restore-card-state! (partial record! :restore-card-state!)
                      record-ai-ops-gate! (partial record! :record-ai-ops-gate!)
                      record-ai-ops-event! (fn [_ _ _ _ word _]
                                             (when-not (= "started" word)
                                               (record! :record-ai-ops-event! word)))
                      record-ai-ops-finish! (partial record! :record-ai-ops-finish!)
                      record-task-board-event! (partial record! :record-task-board-event!)
                      persist-pr-gate-diagnostic! (fn [& _] (record! :persist-pr-gate-diagnostic!) nil)
                      record-gate-pr-registrations! (fn [& _] (record! :record-gate-pr-registrations!))
                      record-same-file-review-streak! (fn [& _] nil)
                      record-pr-gate-failure! (fn [_ _ _ gate] (record! :record-pr-gate-failure!) gate)
                      clear-pr-gate-retries! (partial record! :clear-pr-gate-retries!)
                      reserve-gate-budget-run! (fn [& _] true)
                      ;; BOXP-826: these harnesses test the lifecycle order, not the assignment check.
                      end-assignment-transition (fn [_ _ revision _] (if revision {:kind :superseded :revision revision} {:kind :normal}))
                      pending-assignment-check? (fn [_] false)
                      start-state-current? (fn [& _] true)
                      log! (fn [& _] nil)
                      run-agent! (fn [& _]
                                   {:exit 0 :result "continue" :run-id (:run-id lock)
                                    :dir "/nonexistent" :last-message "https://github.com/boxp/arch/pull/1"
                                    :idle-timeout? false :shutdown? false})
                      review-gate! (fn [& _]
                                     {:ok? false :gate :ci :failure-kind :check-failure :retryable? true
                                      :pr-urls ["https://github.com/boxp/arch/pull/1"]})
                      consume-continuation! (fn [_ _ gate] gate)
                      clear-continuation-budget! (fn [_] nil)]
          (process-card! {:ticket-id "TEST-TAKEOVER-POINT" :lane "In Progress" :status "in-progress"}))
        (let [c @calls
              lost? (some #{[:mark-run! :interrupted "lock ownership lost before lifecycle commit"]} c)
              ok? (if lost?
                    (= [[:mark-run! :interrupted "lock ownership lost before lifecycle commit"]] c)
                    (and (some #(= :record-ai-ops-gate! (first %)) c)
                         (some #(= :release-lock! (first %)) c)))]
          (if (and ok? (zero? @committing-cards) (= (boolean lost?) (zero? takeover-at)))
            (println (str "PASS: " label))
            (do
              (println (str "FAIL: " label " committing=" @committing-cards " calls=" (pr-str c)))
              (swap! failures conj label))))))

    ;; BOXP-737 (spec R9): `call-as-lock-owner!` runs its write only while the
    ;; lock file still is this run's lock (checked under the ticket guard).
    (let [dir (str (fs/create-temp-dir {:prefix "boxp737-owner-write"}))
          mine {:ticket "TEST-OWNER-WRITE" :run-id "old-run" :owner-id "o1" :owner-instance-id "i1"}
          theirs (assoc mine :run-id "new-run" :owner-instance-id "i2")
          writes (atom [])]
      (with-redefs [root (constantly dir)]
        (fs/create-dirs (fs/parent (lock-path "TEST-OWNER-WRITE")))
        (write-edn-file! (lock-path "TEST-OWNER-WRITE") mine)
        (let [owned (call-as-lock-owner! "TEST-OWNER-WRITE" mine #(swap! writes conj :owned))
              _ (write-edn-file! (lock-path "TEST-OWNER-WRITE") theirs)
              taken (call-as-lock-owner! "TEST-OWNER-WRITE" mine #(swap! writes conj :taken))
              _ (fs/delete-if-exists (lock-path "TEST-OWNER-WRITE"))
              released (call-as-lock-owner! "TEST-OWNER-WRITE" mine #(swap! writes conj :released))
              label "owner-guarded write runs only while the lock is this run's lock"]
          (if (and (= [true false false] [owned taken released]) (= [:owned] @writes)
                   (not (fs/exists? (lock-path "TEST-OWNER-WRITE"))))
            (println (str "PASS: " label))
            (do (println (str "FAIL: " label " results=" (pr-str [owned taken released]) " writes=" (pr-str @writes)))
                (swap! failures conj label)))))
      (fs/delete-tree dir))

    ;; BOXP-1093: the runner publishes (push / PR) only while this run owns the
    ;; ticket lock, inside the ticket guard; a run that lost its lock publishes nothing,
    ;; and a takeover attempted during the publish waits until it ends.
    (let [dir (str (fs/create-temp-dir {:prefix "boxp1093-publish-owner"}))
          t "TEST-PUBLISH-OWNER"
          mine {:ticket t :run-id "old-run" :owner-id "o1" :owner-instance-id "i1" :heartbeat-at "2000-01-01T00:00:00Z"}
          theirs (assoc mine :run-id "new-run" :owner-instance-id "i2")
          pushes (atom [])
          label "coder publish runs only as the lock owner, fenced against takeover"]
      (with-redefs [root (constantly dir)]
        (fs/create-dirs (fs/parent (lock-path t)))
        (write-edn-file! (lock-path t) mine)
        (let [takeover-ran (promise)
              owned (localllm-coder-publish-as-owner!
                     t mine
                     (fn []
                       ;; another runner tries to take the lock over while we publish
                       (let [f (future (with-ticket-lock-guard t #(do (write-edn-file! (lock-path t) theirs)
                                                                       (deliver takeover-ran (count @pushes)))))]
                         (Thread/sleep 200)
                         (swap! pushes conj :owned)
                         [{:repo "o/r" :ok? true}])))
              takeover-after (deref takeover-ran 5000 :timeout)
              refreshed? (not= "2000-01-01T00:00:00Z" (:heartbeat-at (read-edn-file (lock-path t) nil)))
              lost (localllm-coder-publish-as-owner! t mine (fn [] (swap! pushes conj :lost) [{:repo "o/r" :ok? true}]))]
          (if (and (= [{:repo "o/r" :ok? true}] owned)
                   (= 1 takeover-after)
                   (= [:owned] @pushes)
                   (= ["publish-lock-lost"] (mapv :category lost))
                   (not-any? :ok? lost))
            (println (str "PASS: " label))
            (do (println (str "FAIL: " label " owned=" (pr-str owned) " takeover-after=" (pr-str takeover-after)
                              " pushes=" (pr-str @pushes) " lost=" (pr-str lost) " refreshed=" refreshed?))
                (swap! failures conj label)))))
      (fs/delete-tree dir))

    ;; BOXP-1110: the review PR record is written once per run, only while this
    ;; run owns the ticket lock (spec 確認用PRの記録 3, 4).
    (let [dir (str (fs/create-temp-dir {:prefix "boxp1110-review-pr"}))
          tv (str (fs/path dir "vault"))
          t "TEST-REVIEW-PR"
          mine {:ticket t :run-id "R1" :owner-id "o1" :owner-instance-id "i1" :heartbeat-at (now-str)}
          theirs (assoc mine :run-id "R2" :owner-instance-id "i2")
          note "確認用PR記録 run=R1: 作成 https://github.com/o/r/pull/9 (o/r)"
          label "coder review PR record is written once per run and only by the lock owner"]
      (fs/create-dirs (fs/path tv "Tickets"))
      (spit (str (fs/path tv "Tickets" (str t ".md"))) (str "---\nid: " t "\nstatus: in-progress\n---\n\n# " t "\n\n## Notes\n\n"))
      (with-redefs [root (constantly dir) vault (constantly tv)]
        (fs/create-dirs (fs/parent (lock-path t)))
        (write-edn-file! (lock-path t) mine)
        (let [first-write (record-localllm-coder-review-pr! t mine "R1" note)
              again (record-localllm-coder-review-pr! t mine "R1" note)
              _ (write-edn-file! (lock-path t) theirs)
              lost (record-localllm-coder-review-pr! t mine "R1" (str/replace note "R1" "R1x"))
              text (slurp (str (ticket-path t)))
              lines (filter #(str/includes? % "確認用PR記録 run=R1") (str/split-lines text))]
          (if (and (= :recorded first-write) (= :duplicate again) (= :lock-lost lost)
                   (= 1 (count lines)) (str/includes? (first lines) "https://github.com/o/r/pull/9")
                   (not (str/includes? text "R1x")))
            (println (str "PASS: " label))
            (do (println (str "FAIL: " label " results=" (pr-str [first-write again lost]) " lines=" (pr-str lines)))
                (swap! failures conj label)))))
      (fs/delete-tree dir))

    ;; BOXP-737 (spec R10): the ownership check and the writes of the lifecycle
    ;; commit form one ticket-guard critical section. A takeover attempted after
    ;; the check (here: while the card moves) waits until every commit write of
    ;; the old owner is done, on the normal path and on the exception path.
    (doseq [[label fail-move?]
            [["takeover during the lifecycle commit waits until the owner's writes are done" false]
             ["takeover during the exception path waits until the owner's writes are done" true]]]
      (let [dir (str (fs/create-temp-dir {:prefix "boxp737-commit-guard"}))
            ticket "TEST-COMMIT-GUARD"
            mine {:ticket ticket :run-id "old-run" :owner-id "o1" :owner-instance-id "i1"
                  :heartbeat-at (now-str)}
            theirs (assoc mine :run-id "new-run" :owner-instance-id "i2")
            takeover (atom nil)
            seen (atom [])
            write! (fn [k & _]
                     (when-let [t @takeover] (swap! seen conj [k (realized? t)]))
                     nil)]
        (with-redefs [root (constantly dir)
                      ticket-frontmatter (fn [_] {:assignee "claude-fable"})
                      candidate-action (fn [& _] :implement)
                      acquire-lock! (fn [& _]
                                      (fs/create-dirs (fs/parent (lock-path ticket)))
                                      (write-edn-file! (lock-path ticket) mine)
                                      mine)
                      heartbeat! (fn [& _] (future nil))
                      move-card! (fn [_ next-status & _]
                                   (when (not= "in-progress" next-status)
                                     (reset! takeover (future
                                                        (with-ticket-lock-guard
                                                         ticket
                                                         #(do (write-edn-file! (lock-path ticket) theirs) :taken))))
                                     (Thread/sleep 300)
                                     (write! :move-card!)
                                     (when fail-move? (throw (ex-info "forced move failure" {})))))
                      update-frontmatter! (partial write! :update-frontmatter!)
                      append-note! (partial write! :append-note!)
                      mark-run! (partial write! :mark-run!)
                      block-ticket! (fn [& _] (write! :block-ticket!) true)
                      restore-card-state! (partial write! :restore-card-state!)
                      record-ai-ops-gate! (fn [& _] nil)
                      record-ai-ops-event! (fn [& _] nil)
                      record-ai-ops-finish! (partial write! :record-ai-ops-finish!)
                      record-task-board-event! (partial write! :record-task-board-event!)
                      persist-pr-gate-diagnostic! (fn [& _] nil)
                      record-gate-pr-registrations! (fn [& _] nil)
                      record-same-file-review-streak! (fn [& _] nil)
                      record-pr-gate-failure! (fn [_ _ _ gate] gate)
                      clear-pr-gate-retries! (fn [& _] nil)
                      reserve-gate-budget-run! (fn [& _] true)
                      ;; BOXP-826: these harnesses test the lifecycle order, not the assignment check.
                      end-assignment-transition (fn [_ _ revision _] (if revision {:kind :superseded :revision revision} {:kind :normal}))
                      pending-assignment-check? (fn [_] false)
                      start-state-current? (fn [& _] true)
                      superseded-revision (fn [& _] nil)
                      final-status (fn [& _] "ready")
                      log! (fn [& _] nil)
                      conflict-observe! (fn [& _] nil)
                      run-agent! (fn [& _]
                                   {:exit 0 :result "continue" :run-id (:run-id mine)
                                    :dir "/nonexistent" :last-message "https://github.com/boxp/arch/pull/1"
                                    :idle-timeout? false :shutdown? false})
                      review-gate! (fn [& _] {:ok? true :pr-urls []})
                      consume-continuation! (fn [_ _ gate] gate)
                      clear-continuation-budget! (fn [_] nil)]
          (process-card! {:ticket-id ticket :lane "In Progress" :status "in-progress"})
          (let [taken (some-> @takeover (deref 5000 ::timeout))
                final-lock (read-edn-file (lock-path ticket) nil)
                ok? (and (= :taken taken)
                         (seq @seen)
                         (every? (comp false? second) @seen)
                         (if fail-move?
                           (some #{[:block-ticket! false]} @seen)
                           (some #{[:append-note! false]} @seen))
                         (same-ticket-lock? theirs final-lock)
                         (zero? @committing-cards))]
            (if ok?
              (println (str "PASS: " label))
              (do (println (str "FAIL: " label " taken=" (pr-str taken) " seen=" (pr-str @seen)
                                " committing=" @committing-cards))
                  (swap! failures conj label)))))
        (fs/delete-tree dir)))

    ;; BOXP-737 (spec R11): lock order is budget lock -> ticket guard. A run that
    ;; holds the budget lock and waits for the ticket guard (budget reservation,
    ;; gate budget stop) must not deadlock with a lifecycle commit that writes the
    ;; gate / continuation budgets.
    (let [dir (str (fs/create-temp-dir {:prefix "boxp737-lock-order"}))
          ticket "TEST-LOCK-ORDER"
          mine {:ticket ticket :run-id "old-run" :owner-id "o1" :owner-instance-id "i1"
                :heartbeat-at (now-str)}
          other (atom nil)
          label "lifecycle commit and a budget-then-guard run do not deadlock"]
      (with-redefs [root (constantly dir)
                    ticket-frontmatter (fn [_] {:assignee "claude-fable"})
                    candidate-action (fn [& _] :implement)
                    acquire-lock! (fn [& _]
                                    (fs/create-dirs (fs/parent (lock-path ticket)))
                                    (write-edn-file! (lock-path ticket) mine)
                                    mine)
                    heartbeat! (fn [& _] (future nil))
                    move-card! (fn [& _] nil)
                    update-frontmatter! (fn [& _] nil)
                    append-note! (fn [& _] nil)
                    mark-run! (fn [& _] nil)
                    block-ticket! (fn [& _] true)
                    restore-card-state! (fn [& _] nil)
                    record-ai-ops-gate! (fn [& _] nil)
                    record-ai-ops-event! (fn [& _] nil)
                    record-ai-ops-finish! (fn [& _] nil)
                    record-task-board-event! (fn [& _] nil)
                    persist-pr-gate-diagnostic! (fn [& _] nil)
                    ;; The commit's budget write: another run first takes the
                    ;; budget lock and then wants this ticket's guard.
                    record-gate-pr-registrations! (fn [& _]
                                                    (reset! other (future
                                                                    (with-gate-failure-budget-lock
                                                                     (fn []
                                                                       (Thread/sleep 200)
                                                                       (with-ticket-lock-guard ticket (constantly :reserved))))))
                                                    (Thread/sleep 100)
                                                    (with-gate-failure-budget-lock (constantly nil)))
                    record-same-file-review-streak! (fn [& _] nil)
                    record-pr-gate-failure! (fn [_ _ _ gate] gate)
                    clear-pr-gate-retries! (fn [& _] nil)
                    reserve-gate-budget-run! (fn [& _] true)
                    ;; BOXP-826: these harnesses test the lifecycle order, not the assignment check.
                    end-assignment-transition (fn [_ _ revision _] (if revision {:kind :superseded :revision revision} {:kind :normal}))
                    pending-assignment-check? (fn [_] false)
                    start-state-current? (fn [& _] true)
                    superseded-revision (fn [& _] nil)
                    final-status (fn [& _] "ready")
                    log! (fn [& _] nil)
                    conflict-observe! (fn [& _] nil)
                    run-agent! (fn [& _]
                                 {:exit 0 :result "continue" :run-id (:run-id mine)
                                  :dir "/nonexistent" :last-message "https://github.com/boxp/arch/pull/1"
                                  :idle-timeout? false :shutdown? false})
                    review-gate! (fn [& _] {:ok? true :pr-urls []})
                    consume-continuation! (fn [_ _ gate] gate)
                    clear-continuation-budget! (fn [_] nil)]
        (let [run (future (process-card! {:ticket-id ticket :lane "In Progress" :status "in-progress"}) :done)
              finished (deref run 10000 ::deadlock)
              reserved (some-> @other (deref 5000 ::deadlock))]
          (if (and (= :done finished) (= :reserved reserved))
            (println (str "PASS: " label))
            (do (println (str "FAIL: " label " commit=" (pr-str finished) " other=" (pr-str reserved)))
                (swap! failures conj label)))))
      (fs/delete-tree dir))

    ;; BOXP-737 (spec R11): the inverse order is refused instead of waiting; the
    ;; budget lock re-enters on the same thread.
    (let [dir (str (fs/create-temp-dir {:prefix "boxp737-lock-order-check"}))
          label "budget lock under a ticket guard is refused; budget then guard and re-entry work"]
      (with-redefs [root (constantly dir)]
        (let [inverse (try (with-ticket-lock-guard "TEST-ORDER"
                             #(with-gate-failure-budget-lock (constantly :entered)))
                           (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))
              forward (with-lifecycle-commit-locks "TEST-ORDER"
                        #(with-gate-failure-budget-lock (constantly :entered)))
              after (with-gate-failure-budget-lock (constantly :free))]
          (if (and (= ::lock-order-violation inverse) (= :entered forward) (= :free after)
                   (not (current-thread-holds-ticket-guard?)))
            (println (str "PASS: " label))
            (do (println (str "FAIL: " label " " (pr-str [inverse forward after])))
                (swap! failures conj label)))))
      (fs/delete-tree dir))

    ;; BOXP-737 (spec R13): the lifecycle commit holds the ticket guard and then
    ;; creates a recheck reservation (guard -> recheck lock) while the recheck
    ;; sweep handles a due reservation of the same ticket. Neither may wait for
    ;; the other forever.
    (let [dir (str (fs/create-temp-dir {:prefix "boxp737-recheck-order"}))
          ticket "TEST-RECHECK-ORDER"
          label "lifecycle commit creating a recheck and the recheck sweep of the same ticket do not deadlock"
          db (atom {ticket {:id "rc-1" :ticket ticket :state :pending :due "2020-01-01T00:00:00Z"}})]
      (with-redefs [root (constantly dir)
                    read-rechecks (fn [] @db)
                    write-rechecks! (fn [v] (reset! db v))
                    ticket-path (fn [_] (fs/path dir "no-such-ticket.md"))
                    read-lines (fn [_] [])
                    log! (fn [& _] nil)]
        (let [commit (future (with-lifecycle-commit-locks ticket
                               (fn []
                                 (Thread/sleep 300)
                                 (with-recheck-lock (constantly :created)))))
              _ (Thread/sleep 100)
              sweep (future (sweep-rechecks!) :swept)
              c (deref commit 5000 ::deadlock)
              s (deref sweep 5000 ::deadlock)]
          (if (and (= :created c) (= :swept s) (= :superseded (get-in @db [ticket :state])))
            (println (str "PASS: " label))
            (do (println (str "FAIL: " label " commit=" (pr-str c) " sweep=" (pr-str s)))
                (swap! failures conj label)))))
      (fs/delete-tree dir))

    ;; BOXP-737 (spec R13): outer locks -> ticket guard -> inner locks. Every
    ;; inverse acquisition is refused instead of waiting; forward order and
    ;; same-thread re-entry work.
    (let [dir (str (fs/create-temp-dir {:prefix "boxp737-lock-layers"}))
          label "lock layers: inverse acquisitions are refused, forward order and re-entry work"
          refused (fn [f] (try (f) :entered
                               (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))]
      (with-redefs [root (constantly dir)]
        (let [results
              {:guard-under-recheck (refused #(with-recheck-lock
                                                (fn [] (with-ticket-lock-guard "TEST-LAYER" (constantly nil)))))
               :guard-under-same-file (refused #(with-same-file-review-lock
                                                  (fn [] (with-ticket-lock-guard "TEST-LAYER" (constantly nil)))))
               :owner-under-guard (refused #(with-ticket-lock-guard "TEST-LAYER"
                                              (fn [] (with-owner-lock-guard "test-owner" (constantly nil)))))
               :budget-under-recheck (refused #(with-recheck-lock
                                                 (fn [] (with-gate-failure-budget-lock (constantly nil)))))
               :owner-then-guard (refused #(with-owner-lock-guard "test-owner"
                                             (fn [] (with-ticket-lock-guard "TEST-LAYER" (constantly nil)))))
               :guard-then-inner (refused #(with-ticket-lock-guard "TEST-LAYER"
                                             (fn [] (with-recheck-lock
                                                      (fn [] (with-same-file-review-lock (constantly nil)))))))
               :guard-reentry-under-inner (refused #(with-ticket-lock-guard "TEST-LAYER"
                                                      (fn [] (with-recheck-lock
                                                               (fn [] (with-ticket-lock-guard "TEST-LAYER" (constantly nil)))))))
               :free-after (refused #(with-recheck-lock
                                       (fn [] nil)))}
              expected {:guard-under-recheck ::lock-order-violation
                        :guard-under-same-file ::lock-order-violation
                        :owner-under-guard ::lock-order-violation
                        :budget-under-recheck ::lock-order-violation
                        :owner-then-guard :entered
                        :guard-then-inner :entered
                        :guard-reentry-under-inner :entered
                        :free-after :entered}]
          (if (and (= expected results) (not (current-thread-holds-ticket-guard?)))
            (println (str "PASS: " label))
            (do (println (str "FAIL: " label " " (pr-str results)))
                (swap! failures conj label)))))
      (fs/delete-tree dir))

    ;; BOXP-737 (spec R8): the PR conflict observation runs in a future after
    ;; the review gate. It may write its record only once this run passed the
    ;; ownership check of its lifecycle commit; a run whose lock was taken over
    ;; before the commit check records nothing. R9: also a
    ;; run that committed as owner but lost the lock while the PR fetch ran
    ;; records nothing, because the write itself is guarded by ownership.
    (doseq [[label owner-answers owner-at-write? expect-record?]
            [["PR conflict observation is not recorded after the lock was lost before the commit" [false] true false]
             ["PR conflict observation is not recorded when the lock was lost during the PR fetch" [true] false false]
             ["PR conflict observation is recorded when the run committed as lock owner" [true] true true]]]
      (let [calls (atom [])
            answers (atom owner-answers)
            settled (promise)
            lock {:run-id "pr-observe-run" :owner-id "test-owner"}]
        (with-redefs [ticket-frontmatter (fn [_] {:assignee "claude-fable"})
                      candidate-action (fn [& _] :implement)
                      acquire-lock! (fn [& _] lock)
                      heartbeat! (fn [& _] (future nil))
                      lifecycle-commit-owner? (fn [& _] (let [[a & more] @answers]
                                                          (reset! answers (vec more))
                                                          (boolean a)))
                      call-as-lock-owner! (fn [_ _ f] (if owner-at-write? (do (f) true) false))
                      move-card! (fn [& _] nil)
                      update-frontmatter! (fn [& _] nil)
                      append-note! (fn [& _] nil)
                      mark-run! (fn [& _] nil)
                      release-lock! (fn [& _] nil)
                      block-ticket! (fn [& _] true)
                      restore-card-state! (fn [& _] nil)
                      record-ai-ops-gate! (fn [& _] nil)
                      record-ai-ops-event! (fn [& _] nil)
                      record-ai-ops-finish! (fn [& _] nil)
                      record-task-board-event! (fn [& _] nil)
                      persist-pr-gate-diagnostic! (fn [& _] nil)
                      record-gate-pr-registrations! (fn [& _] nil)
                      record-same-file-review-streak! (fn [& _] nil)
                      record-pr-gate-failure! (fn [_ _ _ gate] gate)
                      clear-pr-gate-retries! (fn [& _] nil)
                      reserve-gate-budget-run! (fn [& _] true)
                      ;; BOXP-826: these harnesses test the lifecycle order, not the assignment check.
                      end-assignment-transition (fn [_ _ revision _] (if revision {:kind :superseded :revision revision} {:kind :normal}))
                      pending-assignment-check? (fn [_] false)
                      start-state-current? (fn [& _] true)
                      final-status (fn [& _] "ready")
                      log! (fn [msg]
                             (when (str/includes? (str msg) "conflict observation PR record skipped")
                               (swap! calls conj :skipped)
                               (deliver settled true)))
                      conflict-observe! (fn [f & _]
                                          (case f
                                            task-board-conflict/enabled? true
                                            task-board-conflict/fetch-pr {:head "abc"}
                                            task-board-conflict/record-pr! (do (swap! calls conj :record-pr!)
                                                                               (deliver settled true))
                                            nil))
                      run-agent! (fn [& _]
                                   {:exit 0 :result "continue" :run-id (:run-id lock)
                                    :dir "/nonexistent" :last-message "https://github.com/boxp/arch/pull/1"
                                    :idle-timeout? false :shutdown? false})
                      review-gate! (fn [& _] {:ok? true :pr-urls ["https://github.com/boxp/arch/pull/1"]})
                      consume-continuation! (fn [_ _ gate] gate)
                      clear-continuation-budget! (fn [_] nil)]
          (try (process-card! {:ticket-id "TEST-PR-OBSERVE" :lane "In Progress" :status "in-progress"})
               (catch Throwable _ nil))
          (deref settled 5000 nil))
        (if (= (if expect-record? [:record-pr!] [:skipped]) @calls)
          (println (str "PASS: " label))
          (do
            (println (str "FAIL: " label " calls=" (pr-str @calls)))
            (swap! failures conj label)))))

    ;; The hook's finalize wait must cover a lifecycle commit that began before
    ;; the flag was raised, not only `in-flight-futures`. A commit is waited for
    ;; up to the shutdown commit budget (measured from the hook start), not only
    ;; the short finalize window, and is given up at the budget so the Pod
    ;; still exits inside terminationGracePeriodSeconds.
    (doseq [{:keys [label finalize budget hold-ms probe-ms expect-early? expect-log]}
            [{:label "shutdown finalize wait covers an in-progress lifecycle commit"
              :finalize 3 :budget 10 :hold-ms 500 :probe-ms 500
              :expect-early? false
              :expect-log "shutdown: in-flight card processing finalized"}
             {:label "shutdown finalize wait covers a lifecycle commit longer than the finalize window"
              :finalize 1 :budget 10 :hold-ms 2500 :probe-ms 2000
              :expect-early? false
              :expect-log "shutdown: in-flight card processing finalized"}
             {:label "shutdown finalize wait gives up a lifecycle commit at the shutdown commit budget"
              :finalize 1 :budget 2 :hold-ms 5000 :probe-ms 3500
              :expect-early? true
              :expect-log "shutdown: 1 lifecycle commit(s) still in progress 2s after the shutdown started; exiting to stay inside terminationGracePeriodSeconds, the next owner recovers the card through the planned-shutdown marker"}]]
      (let [logs (atom [])]
        (try
          (reset! shutdown-started-at-ms nil)
          (swap! committing-cards inc)
          (let [waiter (future (with-redefs [shutdown-finalize-seconds (constantly finalize)
                                             shutdown-commit-budget-seconds (constantly budget)
                                             log! (fn [m] (swap! logs conj m))]
                                 (await-in-flight-finalization!)))
                releaser (future (Thread/sleep hold-ms) (swap! committing-cards dec))]
            (Thread/sleep probe-ms)
            (let [returned-early? (future-done? waiter)]
              @releaser
              (deref waiter 5000 :timeout)
              (if (and (= (boolean expect-early?) returned-early?)
                       (future-done? waiter)
                       (some #(= expect-log %) @logs))
                (println (str "PASS: " label))
                (do
                  (println (str "FAIL: " label " early=" returned-early? " logs=" (pr-str @logs)))
                  (swap! failures conj label)))))
          (finally
            (reset! committing-cards 0)
            (reset! shutdown-started-at-ms nil)))))

    (doseq [[label actual expected]
            (concat
             (for [[status expected] {"backlog" nil "ready" :implement "in-progress" :implement
                                      "review" :review-fix "blocked" :blocked-retry "done" nil}]
               [(str "coder route " status) (candidate-action {:status status} "localllm-coder") expected])
             ;; BOXP-630: Antigravity CLI worker.
             (for [[status expected] {"backlog" :groom "ready" :implement "in-progress" :implement
                                      "review" :review-fix "blocked" :blocked-retry "done" nil}]
               [(str "antigravity route " status) (candidate-action {:status status} "antigravity") expected])
             (let [ws {:workspace-dir "/ws/repo" :repos []}
                   args (with-redefs [vault (constantly "/vault") workspace-add-dirs (constantly ["/ws"])]
                          (antigravity-args "/runs/r/prompt.md" "/runs/r" ws nil))
                   pinned (with-redefs [vault (constantly "/vault") workspace-add-dirs (constantly [])]
                            (antigravity-args "/runs/r/prompt.md" "/runs/r" ws "gemini-4-argon"))
                   choice (fn [fm env-model] (with-redefs [antigravity-model (constantly env-model)] (antigravity-model-choice fm)))
                   list-dir (fs/create-temp-dir)
                   fake-agy (fs/path list-dir "agy")
                   _ (spit (str fake-agy) (str "#!/bin/sh\n"
                                               "[ \"$1\" = models ] || exit 9\n"
                                               "printf 'gemini-4-neon-xhigh            Gemini 4 Neon (XHigh)\\n'\n"
                                               "printf 'gemini-4-neon-high             Gemini 4 Neon (High)\\n...\\n'\n"))
                   _ (fs/set-posix-file-permissions fake-agy "rwx------")
                   listing (fn [model bin] (with-redefs [env (fn [k d] (if (= k "CODEX_TASK_BOARD_ANTIGRAVITY_BIN") bin d))]
                                             (dissoc (antigravity-model-listing! model list-dir {"PATH" (System/getenv "PATH")}) :model-list)))
                   init-tmp (fs/create-temp-file)
                   _ (spit (str init-tmp) (str "{\"event\":\"init\",\"conversation_id\":\"c\",\"init\":{\"cwd\":\"/ws\",\"model\":\"gemini-4-neon-high\"}}\n"
                                               "{\"event\":\"result\",\"result\":{\"status\":\"SUCCESS\"}}\n"))
                   init (antigravity-stream-init init-tmp)
                   neon {:model "gemini-4-neon-high" :model-source :ticket}
                   after (fn [xs flag] (second (drop-while #(not= flag %) xs)))
                   tmp (fs/create-temp-file)
                   _ (spit (str tmp) (str "{\"event\":\"init\",\"cwd\":\"/ws\"}\n"
                                          "not json\n"
                                          "{\"event\":\"result\",\"result\":{\"status\":\"SUCCESS\",\"response\":\"done\\nTASK_BOARD_RESULT: done\",\"usage\":{\"total_tokens\":3}}}\n"))
                   parsed (antigravity-stream-result tmp)]
               [["antigravity supported" (supported-assignee? "antigravity") true]
                ["antigravity not claude" (claude-assignee? "antigravity") false]
                ["antigravity runtime" (assignee-runtime "antigravity") "antigravity-cli"]
                ["antigravity no delegation" ((juxt delegation-required? delegation-optional-for?) "antigravity") [false false]]
                ["antigravity todo contract" (todo-contract-agent? "antigravity") true]
                ["antigravity binary" (first args) "agy"]
                ["antigravity headless prompt points at file" (boolean (str/includes? (after args "--print") "/runs/r/prompt.md")) true]
                ["antigravity stream output" (after args "--output-format") "stream-json"]
                ["antigravity never uses AI credits" (json/parse-string (after args "--settings")) {"useG1Credits" false}]
                ["antigravity add dirs" (->> args (partition 2 1) (filter #(= "--add-dir" (first %))) (mapv second)) ["/vault" "/runs/r" "/ws"]]
                ["antigravity default model" (some #{"--model"} args) nil]
                ["antigravity pinned model" (after pinned "--model") "gemini-4-argon"]
                ;; BOXP-640: ticket slug, then the env var, then the CLI default.
                ["antigravity model from ticket" (choice {:antigravity-model "gemini-4-neon-high"} "gemini-4-argon") neon]
                ["antigravity quoted ticket model" (:model (choice {:antigravity-model "\"gemini-4-neon-high\""} nil)) "gemini-4-neon-high"]
                ["antigravity model from env" (choice {} "gemini-4-argon") {:model "gemini-4-argon" :model-source :env}]
                ["antigravity cli default" (choice {:antigravity-model ""} nil) {:model "agy-default" :model-source :cli-default}]
                ["antigravity flag-like ticket model refused" (choice {:antigravity-model "--agent x"} nil)
                 {:model "agy-default" :model-source :cli-default :model-request-invalid true}]
                ["antigravity default is not pinned" (antigravity-pinned-model {:model "agy-default" :model-source :cli-default}) nil]
                ["antigravity listed slugs" (antigravity-listed-models "gemini-4-neon-high             Gemini 4 Neon (High)\n...\n\ngemini-pro-orchestrator  Orchestrator (Carbon)")
                 #{"gemini-4-neon-high" "gemini-pro-orchestrator"}]
                ["antigravity models listing has neon" (listing "gemini-4-neon-high" (str fake-agy)) {:model-listed true}]
                ["antigravity models listing lacks slug" (listing "gemini-4-neon-max" (str fake-agy)) {:model-listed false}]
                ["antigravity models listing kept" (str/includes? (slurp (str (fs/path list-dir "agy-models.txt"))) "gemini-4-neon-high") true]
                ["antigravity models listing failure" (listing "gemini-4-neon-high" "/bin/false") {:model-list-exit 1}]
                ["antigravity init event" init {:cwd "/ws" :model "gemini-4-neon-high"}]
                ["antigravity init without model" (antigravity-stream-init tmp) {:cwd "/ws"}]
                ["antigravity pinned model confirmed" (antigravity-model-evidence neon init {:status "SUCCESS"})
                 {:init-model "gemini-4-neon-high" :model-confirmed true}]
                ["antigravity failed run not confirmed" (:model-confirmed (antigravity-model-evidence neon init {:status "ERROR"})) false]
                ["antigravity other init model not confirmed" (:model-confirmed (antigravity-model-evidence {:model "gemini-4-neon-xhigh" :model-source :env} init {:status "SUCCESS"})) false]
                ["antigravity cli default never confirmed" (antigravity-model-evidence {:model "agy-default" :model-source :cli-default} {:cwd "/ws"} {:status "SUCCESS"})
                 {:model-confirmed false}]
                ["antigravity bypass" (some #{"--dangerously-skip-permissions"} args) "--dangerously-skip-permissions"]
                ["antigravity env drops api billing"
                 (antigravity-env {"PATH" "/bin" "GEMINI_API_KEY" "k" "GOOGLE_API_KEY" "k" "AGY_ADC_AUTH" "true" "GOOGLE_APPLICATION_CREDENTIALS" "/c"} {"CODEX_TASK_BOARD_RUN_ID" "r"})
                 {"PATH" "/bin" "CODEX_TASK_BOARD_RUN_ID" "r"}]
                ["antigravity result event" (select-keys parsed [:status :response]) {:status "SUCCESS" :response "done\nTASK_BOARD_RESULT: done"}]
                ["antigravity success message" (antigravity-last-message parsed) "done\nTASK_BOARD_RESULT: done"]
                ["antigravity missing result" (antigravity-stream-result (str tmp ".missing")) nil]
                ["antigravity failure kinds" (mapv antigravity-failure-kind [{:status "SUCCESS"} {:status "ERROR" :error "RESOURCE_EXHAUSTED: quota"} {:status "ERROR" :error "authentication failed or timed out"} {:status "ERROR" :error "boom"}])
                 [nil :quota :auth :error]]
                ["antigravity auth outcomes" (mapv antigravity-auth-outcome [{:status "SUCCESS"} {:status "ERROR" :error "RESOURCE_EXHAUSTED: quota"} {:status "ERROR" :error "authentication failed or timed out"} {:status "ERROR" :error "boom"}])
                 [:success nil :auth nil]]
                ["antigravity quota message has no marker" (let [m (antigravity-last-message {:status "ERROR" :error "429 quota" :response ""})]
                                                             [(result-marker m) (boolean (str/includes? m "does not fall back"))]) [nil true]]
                ["antigravity no result message" (boolean (str/includes? (antigravity-last-message nil) "no result event")) true]])
             [["coder supported" (supported-assignee? "localllm-coder") true]
              ["coder runtime" (assignee-runtime "localllm-coder") "localllm-coder"]
              ["coder delegation" (delegation-required? "localllm-coder") false]
              ;; BOXP-1121 (spec Projects/localllm-coder-pr-route/spec.md 「終わらない run の停止」):
              ;; expected values come from the spec's table and examples.
              ["coder limits: defaults, 0 disables, invalid or negative falls back"
               [(localllm-coder-limits {})
                (localllm-coder-limits {"CODEX_TASK_BOARD_LOCALLLM_CODER_MAX_SECONDS" "0"
                                        "CODEX_TASK_BOARD_LOCALLLM_CODER_MAX_TOOL_CALLS" "-3"
                                        "CODEX_TASK_BOARD_LOCALLLM_CODER_REPEAT_WINDOW" "x"
                                        "CODEX_TASK_BOARD_LOCALLLM_CODER_REPEAT_MAX_DISTINCT" "5"})]
               [{:max-seconds 7200 :max-tool-calls 250 :repeat-window 20 :repeat-max-distinct 8}
                {:max-seconds 0 :max-tool-calls 250 :repeat-window 20 :repeat-max-distinct 5}]]
              ["coder tool scan: counts tool starts only, ignores toolCallId, survives chunk splits"
               (let [ev (fn [id tool args] (str (json/generate-string {"type" "tool_execution_start" "toolCallId" id "toolName" tool "args" args}) "\n"))
                     text (str (ev "a1" "write" {"path" "/h/pr.md" "content" "題\n本文"})
                               (json/generate-string {"type" "message_update" "text" "\"type\":\"tool_execution_start\""}) "\n"
                               (ev "b2" "bash" {"command" "git status"})
                               (ev "c3" "write" {"path" "/h/pr.md" "content" "題\n本文"})
                               (str/trim-newline (ev "d4" "bash" {"command" "cat /h/pr.md"})))
                     bs (.getBytes text "UTF-8")
                     feed (fn [st chunk] (localllm-coder-tool-scan st chunk (alength ^bytes chunk) 20))
                     st (reduce feed (localllm-coder-tool-scan-init)
                                (map #(java.util.Arrays/copyOfRange bs (int %) (int (min (alength bs) (+ % 7)))) (range 0 (alength bs) 7)))
                     st2 (feed st (.getBytes "\n" "UTF-8"))
                     r (:recent st2)]
                 [(:calls st) (:calls st2) (count (distinct r)) (= (nth r 0) (nth r 2))])
               [3 4 3 true]]
              ["coder tool scan: a tool line over 64 KiB is counted but never equal to another"
               (let [line (str (json/generate-string {"type" "tool_execution_start" "toolCallId" "x" "toolName" "write"
                                                      "args" {"path" "/w/f" "content" (apply str (repeat 70000 "a"))}}) "\n")
                     bs (.getBytes (str line line) "UTF-8")
                     st (localllm-coder-tool-scan (localllm-coder-tool-scan-init) bs (alength bs) 20)]
                 [(:calls st) (count (distinct (:recent st)))])
               [2 2]]
              ["coder tool scan keeps only the last W operations"
               (let [ev (fn [i cmd] (str (json/generate-string {"type" "tool_execution_start" "toolCallId" (str i) "toolName" "bash" "args" {"command" cmd}}) "\n"))
                     bs (.getBytes (str (apply str (map #(ev % (str "ls " %)) (range 25))) (apply str (map #(ev (+ 100 %) "git status") (range 20)))) "UTF-8")
                     st (localllm-coder-tool-scan (localllm-coder-tool-scan-init) bs (alength bs) 20)]
                 [(:calls st) (count (:recent st)) (count (distinct (:recent st)))])
               [45 20 1]]
              ["coder limit check follows the spec table"
               (let [L {:max-seconds 7200 :max-tool-calls 250 :repeat-window 20 :repeat-max-distinct 8}
                     cyc (vec (take 20 (cycle ["w" "s" "c"])))
                     k (fn [lim ms scan] (:kind (localllm-coder-limit-check lim ms scan)))]
                 [(k L 7199999 {:calls 0 :recent []})
                  (k L 7200000 {:calls 0 :recent []})
                  (k L 0 {:calls 250 :recent []})
                  (k L 0 {:calls 251 :recent []})
                  (k L 0 {:calls 20 :recent cyc})
                  (:detail (localllm-coder-limit-check L 0 {:calls 20 :recent cyc}))
                  (k L 0 {:calls 19 :recent (vec (repeat 19 "w"))})
                  (k L 0 {:calls 20 :recent (vec (take 20 (cycle (range 9))))})
                  (k L 0 {:calls 20 :recent (vec (take 20 (cycle (range 8))))})
                  (k {:max-seconds 0 :max-tool-calls 0 :repeat-window 0 :repeat-max-distinct 8} 999999999 {:calls 9999 :recent (vec (repeat 20 "w"))})
                  (:detail (localllm-coder-limit-check L 7200000 {:calls 0 :recent []}))])
               [nil "wall-clock" nil "tool-calls" "tool-repeat" "直近20回で3種類" nil nil "tool-repeat" nil "7200秒"]]
              ["coder limit fn reads events.jsonl increments"
               (let [d (str (fs/create-temp-dir)) f (str d "/events.jsonl")
                     ev (fn [i cmd] (str (json/generate-string {"type" "tool_execution_start" "toolCallId" (str i) "toolName" "bash" "args" {"command" cmd}}) "\n"))]
                 (try (spit f (apply str (map #(ev % (str "echo " %)) (range 10))))
                      (let [check (localllm-coder-limit-fn {:max-seconds 7200 :max-tool-calls 250 :repeat-window 20 :repeat-max-distinct 8} f 0)
                            first-kind (:kind (check 0))
                            _ (spit f (apply str (map #(ev (+ 50 %) (["git status" "cat pr.md"] (mod % 2))) (range 20))) :append true)]
                        [first-kind (:kind (check 1000)) (:kind (check 7200000))])
                      (finally (fs/delete-tree d))))
               [nil "tool-repeat" "wall-clock"]]
              ["coder limit outcome: publish only with diff and pr.md, else the missing parts"
               (let [o (fn [m] ((juxt :result :missing) (localllm-coder-limit-outcome (merge {:stop-category nil :fallback? false :diff-stat "1 file" :pr-md "題\n本文"} m))))]
                 [(o {}) (o {:pr-md nil}) (o {:pr-md "  \n"}) (o {:diff-stat nil}) (o {:diff-stat nil :pr-md nil})
                  (o {:fallback? true}) (o {:stop-category "patch-too-large"})])
               [["owner-acceptance" []] ["blocked" ["pr.md なし"]] ["blocked" ["pr.md なし"]] ["blocked" ["差分なし"]]
                ["blocked" ["差分なし" "pr.md なし"]] ["blocked" ["既定モデル以外の応答"]] ["blocked" ["patch-too-large"]]]]
              ["coder limit blocked message: Owner decision, no automatic retry"
               (let [m (localllm-coder-limit-message {:kind "wall-clock" :detail "7200秒"} {:result "blocked" :missing ["pr.md なし"]} ["/w/arch"] "/r/p.patch")]
                 [(boolean (re-find #"localllm-coder-limit-wall-clock" m)) (boolean (str/includes? m "pr.md なし"))
                  (result-marker m) (wait-reason-marker m)
                  (intended-outcome :implement "blocked" 0) (blocker-category "blocked" 0 {:ok? true} nil)
                  (recheck-plan nil "R" (wait-reason-marker m) (recheck-at-marker m) (java.time.Instant/now))])
               [true true "blocked" "owner-decision" "blocked" "agent-reported-blocked" {:note "再確認予約なし: 本人判断/範囲外待ち"}]]
              ["coder limit notes line"
               [(localllm-coder-limit-note "R" {:kind "tool-repeat" :detail "直近20回で3種類"} {:result "owner-acceptance" :missing []})
                (localllm-coder-limit-note "R" {:kind "wall-clock" :detail "7200秒"} {:result "blocked" :missing ["pr.md なし"]})]
               ["上限停止 run=R: tool-repeat (直近20回で3種類) → 公開経路へ"
                "上限停止 run=R: wall-clock (7200秒) → Blocked（本人判断待ち、自動再試行なし）: pr.md なし"]]
              ["coder limit stops the process group; a natural exit is not a limit stop"
               (let [proc (p/process ["setsid" "sleep" "60"])
                     t0 (System/currentTimeMillis)
                     r (await-agent! proc [] 0 nil {:limit-fn (fn [ms] (when (>= ms 1500) {:kind "wall-clock" :detail "x"}))})
                     took (- (System/currentTimeMillis) t0)
                     natural (await-agent! (p/process ["true"]) [] 0 nil {:limit-fn (constantly nil)})]
                 [(:limit-stop r) (:idle-timeout? r) (<= 1500 took 15000) (.isAlive ^Process (:proc proc)) (:limit-stop natural)])
               [{:kind "wall-clock" :detail "x"} false true false nil]]
              ;; BOXP-1121 review: a limit stop publishes only after the helper
              ;; itself reported "ok" (a missing status file is unknown, not ok),
              ;; and a TERM that reached nothing is not the runner's stop.
              ["coder limit stop category: capacity unknown or signal failure blocks"
               (let [base {:sandbox-empty {:ok? true} :fs-stop nil :status-ok? true :post-stop nil :tampered [] :patch {:ok? true}}
                     c (fn [m] (localllm-coder-limit-stop-category (merge base m)))]
                 [(c {}) (c {:status-ok? false}) (c {:fs-stop {:category "sandbox-fs-budget-exceeded"}})
                  (c {:signal-failed? true}) (c {:sandbox-empty {:ok? false :category "sandbox-not-empty"}})
                  (c {:patch {:ok? false}}) (c {:tampered ["/w"]})])
               [nil "sandbox-status-unknown" "sandbox-fs-budget-exceeded" "limit-signal-failed" "sandbox-not-empty"
                "patch-failed" "worktree-git-tampered"]]
              ;; BOXP-1121 review (P0): "ok stopped" = the TERM stopped a running
              ;; namespace; plain "ok" = it ended on its own first; anything else
              ;; (missing, capacity stop, unknown end) is no verdict.
              ["coder sandbox stop verdict from the helper's status file"
               (let [d (fs/create-temp-dir) f (fs/path d "s")
                     r (fn [text] (if text (spit (str f) text) (fs/delete-if-exists f)) (localllm-coder-sandbox-stop-verdict f))]
                 (try [(r nil) (r "") (r "ok\n") (r "ok stopped\n") (r "ok unknown\n") (r "fs-budget-exceeded x\n") (r "okay\n")]
                      (finally (fs/delete-tree d))))
               [nil nil :natural :stopped nil nil nil]]
              ["coder limit stop: a namespace that ended on its own is a natural exit, a shutdown stays a shutdown"
               (let [s {:kind "wall-clock" :detail "x"}]
                 [(localllm-coder-effective-limit-stop s false :stopped)
                  (localllm-coder-effective-limit-stop s false :natural)
                  (localllm-coder-effective-limit-stop s false nil)
                  (localllm-coder-effective-limit-stop s true :stopped)
                  (localllm-coder-effective-limit-stop nil false :stopped)])
               [{:kind "wall-clock" :detail "x"} nil {:kind "wall-clock" :detail "x"} nil nil]]
              ["coder limit publish: shutdown seen before the publish blocks it, a begun publish is waited for"
               (let [before @shutdown-requested? started (atom nil)]
                 (try
                   (reset! shutdown-requested? false)
                   (let [ok (localllm-coder-limit-publish-unless-shutdown!
                             (fn [] (reset! started @committing-cards) [{:repo "r" :ok? true}]))
                         during @started
                         after-ok @committing-cards
                         _ (reset! shutdown-requested? true)
                         called (atom false)
                         refused (localllm-coder-limit-publish-unless-shutdown! (fn [] (reset! called true) [{:ok? true}]))]
                     [ok during after-ok refused @called @committing-cards])
                   (finally (reset! shutdown-requested? before))))
               [[{:repo "r" :ok? true}] 1 0 [{:repo "*" :ok? false :category "publish-shutdown"}] false 0]]
              ["coder limit stop sends TERM to the helper only, never to the group"
               (let [calls (atom [])
                     real-group signal-agent-process-group!
                     real-leader signal-agent-leader!]
                 (with-redefs [signal-agent-process-group! (fn [process signal] (swap! calls conj [:group signal]) (real-group process signal))
                               signal-agent-leader! (fn [process signal] (swap! calls conj [:leader signal]) (real-leader process signal))]
                   (await-agent! (p/process ["setsid" "sleep" "60"]) [] 0 nil {:limit-fn (constantly {:kind "wall-clock" :detail "x"})}))
                 (vec (filter #(= "TERM" (second %)) @calls)))
               [[:leader "TERM"]]]
              ["coder limit: a planned shutdown is never a limit stop"
               (let [before @shutdown-requested?]
                 (try (reset! shutdown-requested? true)
                      (let [proc (p/process ["setsid" "sleep" "2"])
                            r (await-agent! proc [] 0 nil {:limit-fn (constantly {:kind "wall-clock" :detail "x"})})]
                        [(:limit-stop r) (:shutdown? r)])
                      (finally (reset! shutdown-requested? before))))
               [nil true]]
              ["coder limit: TERM that finds the agent already gone is a natural exit"
               (let [real signal-agent-process-group!
                     gone (with-redefs [signal-agent-leader!
                                        (fn [process signal] (if (= "TERM" signal) (do (.waitFor ^Process process) false) (real process signal)))]
                            (await-agent! (p/process ["setsid" "bash" "-c" "sleep 1; exit 3"]) [] 0 nil
                                          {:limit-fn (constantly {:kind "wall-clock" :detail "x"})}))
                     alive (with-redefs [signal-agent-leader!
                                         (fn [process signal] (if (= "TERM" signal) false (real process signal)))]
                             (await-agent! (p/process ["setsid" "sleep" "60"]) [] 0 nil
                                           {:limit-fn (constantly {:kind "wall-clock" :detail "x"})}))]
                 [(:limit-stop gone) (get-in gone [:proc :exit]) (:signal-failed? (:limit-stop alive))])
               [nil 3 true]]
              ;; BOXP-604: optional mode releases only the Claude parents.
              ["delegation default mode" default-delegation-mode "optional"]
              ["delegation optional claude parents"
               (with-redefs [delegation-mode (constantly "optional")]
                 (mapv (juxt delegation-required? delegation-optional-for?) ["fable" "claude-fable" "claude-opus" "claude-sonnet" "codex-sol" "codex-astra" "codex"]))
               [[false true] [false true] [false true] [false false] [true false] [true false] [false false]]]
              ["delegation required restores contract"
               (with-redefs [delegation-mode (constantly "required")]
                 (mapv (juxt delegation-required? delegation-optional-for?) ["fable" "claude-fable" "claude-opus" "claude-sonnet"]))
               [[true false] [true false] [true false] [false false]]]
              ["delegation optional prompt drops mandatory wording"
               (with-redefs [delegation-mode (constantly "optional")]
                 (let [t (str (claude-policy-prompt "claude-opus") (fable-policy-prompt) (optional-delegation-prompt))]
                   [(str/includes? t "report blocked") (str/includes? t "whenever practical") (str/includes? t "optional for this run")]))
               [false false true]]
              ;; BOXP-1093 (spec Projects/localllm-coder-pr-route/spec.md): expected
              ;; values come from the spec's rules, not from the implementation.
              ["coder sandbox args wrap pi in setsid + helper"
               (let [a (localllm-coder-sandbox-args {:sock "/s/llm.sock" :pid-file "/r/sandbox-pid1" :upstream "h:8080" :rw ["/w"] :ro ["/g"] :rx ["/usr"]}
                                                    (localllm-coder-args "llama.cpp" "m"))]
                 [(take 3 a) (str/ends-with? (nth a 3) "localllm_coder_sandbox.py")
                  (subvec a (inc (.indexOf a "--")) (+ 3 (.indexOf a "--")))
                  (some #{"--rw"} a) (some #{"--ro"} a) (some #{"--rx"} a)
                  (second (drop-while #(not= "--pid-file" %) a))])
               [["setsid" "python3" "-I"] true ["pi" "-p"] "--rw" "--ro" "--rx" "/r/sandbox-pid1"]]
              ;; spec 閉じ込め 6 (capacity): budget 2 GiB / 50k inodes, reserve = the
              ;; disk guard soft stage (16 GiB) and min inode percent + 1.
              ;; spec 閉じ込め 6 後処理 (BOXP-1096 案 B'): the post-processing room
              ;; (patch max 64 MiB + commit max 256 MiB; 2x inode budget + 300) is
              ;; part of the reserve before start, never measured afterwards.
              ["coder fs limits defaults follow the spec"
               (with-redefs [prune-setting (fn [_ parse] (:value (parse nil)))]
                 (localllm-coder-fs-limits))
               {:budget-bytes 2147483648 :budget-inodes 50000
                :reserve-bytes (+ 17179869184 67108864 268435456) :reserve-inode-percent 4 :reserve-inodes 100300
                :patch-max-bytes 67108864 :commit-max-bytes 268435456}]
              ["coder sandbox args carry the capacity budget, status file and watched run dir"
               (let [a (localllm-coder-sandbox-args {:sock "/s" :upstream "h:1" :rw ["/w"] :status-file "/r/sandbox-status" :fs-watch ["/r"]
                                                     :fs-limits {:budget-bytes 5 :budget-inodes 6 :reserve-bytes 7 :reserve-inode-percent 8 :reserve-inodes 9}}
                                                    ["pi"])
                     opt (fn [k] (second (drop-while #(not= k %) a)))]
                 (mapv opt ["--status-file" "--fs-watch" "--fs-budget-bytes" "--fs-budget-inodes" "--fs-reserve-bytes" "--fs-reserve-inode-percent" "--fs-reserve-inodes"]))
               ["/r/sandbox-status" "/r" "5" "6" "7" "8" "9"]]
              ["coder sandbox status: capacity stop / refusal block, ok or missing does not"
               (let [d (str (fs/create-temp-dir)) f (str d "/st")
                     at (fn [text] (if text (spit f text) (fs/delete-if-exists f)) (:category (localllm-coder-sandbox-status f)))]
                 (try (mapv at ["fs-budget-exceeded /r used-bytes=9\n" "fs-headroom-low /r free-bytes=1\n" "ok\n" nil])
                      (finally (fs/delete-tree d))))
               ["sandbox-fs-budget-exceeded" "sandbox-fs-headroom-low" nil nil]]
              ["coder log truncated to the cap after a capacity stop"
               (let [d (str (fs/create-temp-dir)) f (str d "/events.jsonl")]
                 (try (spit f (apply str (repeat 3000 "x")))
                      (localllm-coder-truncate-file! f 1024)
                      (fs/size f)
                      (finally (fs/delete-tree d))))
               1024]
              ["coder LLM gate path prefix: base URL path without trailing slash, no query"
               (mapv localllm-coder-llm-path-prefix ["http://h:8080/v1" "http://h:8080/v1/" "http://h:8080" "http://h/v1?x=1" "http://h/v1#f"])
               ["/v1" "/v1" "" nil nil]]
              ["coder sandbox args carry the LLM gate rules"
               (let [a (localllm-coder-sandbox-args {:sock "/s" :upstream "h:1" :llm-path-prefix "/v1" :llm-model "m" :rw ["/w"]} ["pi"])
                     opt (fn [k] (second (drop-while #(not= k %) a)))]
                 [(opt "--llm-path-prefix") (opt "--llm-model")])
               ["/v1" "m"]]
              ["coder sandbox args without gate rules leave them out (the helper then refuses)"
               (some #{"--llm-path-prefix" "--llm-model"} (localllm-coder-sandbox-args {:sock "/s" :upstream "h:1"} ["pi"]))
               nil]
              ["coder events read only the tail window of a log larger than memory"
               (let [d (str (fs/create-temp-dir)) f (str d "/events.jsonl")]
                 (try (with-open [r (java.io.RandomAccessFile. f "rw")]
                        ;; sparse 3 GiB of NUL bytes (one cut line), then two lines
                        (.setLength r 3221225472)
                        (.seek r 3221225472)
                        (.write r (.getBytes "{\"a\":1}\n{\"b\":2}\n" "UTF-8")))
                      (localllm-coder-tail-lines f 12)
                      (finally (fs/delete-tree d))))
               ["{\"b\":2}"]]
              ["coder events tail: small file read whole, missing file empty"
               (let [d (str (fs/create-temp-dir)) f (str d "/e")]
                 (try (spit f "x\ny\n")
                      [(localllm-coder-tail-lines f 4194304) (localllm-coder-tail-lines (str d "/none") 10)]
                      (finally (fs/delete-tree d))))
               [["x" "y"] []]]
              ["coder upstream host:port"
               (mapv localllm-coder-upstream ["http://llama-server.local-llm.svc.cluster.local:8080/v1" "http://h/v1" "https://h/v1" "file:///x" "nonsense"])
               ["llama-server.local-llm.svc.cluster.local:8080" "h:80" "h:443" nil nil]]
              ["coder sandbox models point at the in-namespace forward"
               (get-in (json/parse-string (localllm-coder-sandbox-models
                                           (json/generate-string {"providers" {"llama.cpp" {"baseUrl" "http://h:8080/v1" "models" [{"id" "m"}]}}})
                                           "llama.cpp"))
                       ["providers" "llama.cpp" "baseUrl"])
               "http://127.0.0.1:18080/v1"]
              ["coder sandbox refuses https LLM"
               (try (localllm-coder-sandbox-models (json/generate-string {"providers" {"p" {"baseUrl" "https://h/v1"}}}) "p") :no-error
                    (catch Exception e (:category (ex-data e))))
               "sandbox-llm-not-http"]
              ["coder branch only for ticket ids"
               (mapv localllm-coder-branch ["BOXP-12" "BOXP-1x" "../main" "main" nil])
               ["localllm-coder/BOXP-12" nil nil nil nil]]
              ["coder pr text from pr.md"
               (let [t (localllm-coder-pr-text "BOXP-7" "題" "m" "# 修正 @boxp さん\n\n本文 @someone です\n")]
                 [(:title t) (str/starts-with? (:body t) "> この PR は Task Board の `localllm-coder`（ローカルモデル `m`）が BOXP-7 の作業として作成しました。")
                  (str/includes? (:body t) "マージと本番反映は本人の確認が必要です。")
                  ;; spec (CD-04): no route-specific CI suppression; the normal required CI and review run
                  (str/includes? (:body t) "skip-checks") (str/includes? (:body t) "通常の必須 CI とレビュー")
                  (str/ends-with? (:body t) "\n\n本文 ＠someone です\n")])
               ["修正 ＠boxp さん" true true false true true]]
              ["coder sandbox wait: gone, never started, invalid, killed when it lingers"
               (let [d (fs/create-temp-dir)
                     f (fn [n c] (let [x (fs/path d n)] (when c (spit (str x) c)) x))
                     start (fn [pid] (nth (localllm-coder-proc-stat-fields pid) 19))
                     sleeper (p/process ["sleep" "60"])
                     spid (.pid (:proc sleeper))
                     r-linger (localllm-coder-await-sandbox-empty! (f "linger" (str spid " " (start spid) "\n")) 300)]
                 [(localllm-coder-await-sandbox-empty! (f "missing" nil) 100)
                  (:ok? (localllm-coder-await-sandbox-empty! (f "reused" "1 0\n") 100))
                  (:category (localllm-coder-await-sandbox-empty! (f "bad" "x y\n") 100))
                  (select-keys r-linger [:ok? :killed?]) (.isAlive (:proc sleeper))])
               [{:ok? true :pid1 nil} true "sandbox-pid-file-invalid" {:ok? true :killed? true} false]]
              ["coder pr text fallback and caps"
               (let [t (localllm-coder-pr-text "BOXP-7" "票の題" "m" nil)
                     long (localllm-coder-pr-text "BOXP-7" nil "m" (str (apply str (repeat 200 "a")) "\nb"))]
                 [(:title t) (boolean (str/includes? (:body t) "本文はモデルから提供されませんでした")) (count (:title long))])
               ["BOXP-7: 票の題 (localllm-coder)" true 120]]
              ["coder pr.md read only as a single-link regular file"
               (let [d (fs/create-temp-dir)
                     ok (fs/path d "pr.md") _ (spit (str ok) "t\nb")
                     secret (fs/path d "secret") _ (spit (str secret) "token")
                     link (fs/path d "link.md") _ (fs/create-sym-link link secret)
                     hard (fs/path d "hard.md") _ (fs/create-link hard secret)
                     big (fs/path d "big.md") _ (spit (str big) (apply str (repeat 70000 "x")))]
                 (mapv localllm-coder-read-pr-md [ok link hard big (fs/path d "missing.md")]))
               ["t\nb" nil nil nil nil]]
              ["coder .git file tamper is detected and put back"
               (let [d (fs/create-temp-dir) a (fs/path d "a") b (fs/path d "b")
                     _ (fs/create-dirs a) _ (fs/create-dirs b)
                     _ (spit (str (fs/path a ".git")) "gitdir: /x/a\n")
                     _ (spit (str (fs/path b ".git")) "gitdir: /x/b\n")
                     ws {:repo-worktrees [{:repo "o/a" :path (str a)} {:repo "o/b" :path (str b)}]}
                     snap (localllm-coder-git-file-snapshot ws)
                     _ (fs/delete (fs/path b ".git"))
                     _ (fs/create-dirs (fs/path b ".git" "hooks"))
                     ;; the model's own repository: its only copy must survive
                     _ (spit (str (fs/path b ".git" "hooks" "only-copy")) "commit\n")
                     keep (fs/path d "run")
                     tampered (localllm-coder-git-file-restore! ws snap keep)]
                 [tampered (slurp (str (fs/path b ".git"))) (localllm-coder-git-file-restore! ws snap keep)
                  (slurp (str (fs/path keep "tampered-git" "1-o_b" "hooks" "only-copy")))])
               [["o/b"] "gitdir: /x/b\n" [] "commit\n"]]
              ;; spec 閉じ込め 7: when the tampered `.git` cannot be moved aside it is
              ;; left as it is (not deleted, not replaced) and marked preserve-failed.
              ["coder .git tamper that cannot be preserved is left in place"
               (let [d (fs/create-temp-dir) b (fs/path d "b")
                     _ (fs/create-dirs b)
                     _ (spit (str (fs/path b ".git")) "gitdir: /x/b\n")
                     ws {:repo-worktrees [{:repo "o/b" :path (str b)}]}
                     snap (localllm-coder-git-file-snapshot ws)
                     _ (fs/delete (fs/path b ".git"))
                     _ (fs/create-dirs (fs/path b ".git"))
                     _ (spit (str (fs/path b ".git" "only-copy")) "x")
                     ;; keep dir parent is a regular file: create-dirs fails
                     _ (spit (str (fs/path d "blocker")) "")
                     tampered (localllm-coder-git-file-restore! ws snap (fs/path d "blocker" "run"))]
                 (try [tampered (slurp (str (fs/path b ".git" "only-copy")))] (finally (fs/delete-tree d))))
               [["preserve-failed:o/b"] "x"]]
              ;; spec 閉じ込め 7: `.git` is read only as a regular file of at most
              ;; 4 KiB; a 3 GiB (sparse) one is not read, counts as tampering and
              ;; is put back.
              ["coder .git larger than 4 KiB is not read and is put back"
               (let [d (fs/create-temp-dir) b (fs/path d "b")
                     _ (fs/create-dirs b)
                     _ (spit (str (fs/path b ".git")) "gitdir: /x/b\n")
                     ws {:repo-worktrees [{:repo "o/b" :path (str b)}]}
                     snap (localllm-coder-git-file-snapshot ws)
                     _ (with-open [f (java.io.RandomAccessFile. (str (fs/path b ".git")) "rw")] (.setLength f 3221225472))
                     t0 (System/currentTimeMillis)
                     tampered (try (localllm-coder-git-file-restore! ws snap (fs/path d "run")) (catch Throwable e [:threw (.getName (class e))]))
                     ms (- (System/currentTimeMillis) t0)]
                 (try [tampered (slurp (str (fs/path b ".git"))) (< ms 5000)]
                      (finally (fs/delete-tree d))))
               [["o/b"] "gitdir: /x/b\n" true]]
              ["coder .git snapshot reads only small regular files"
               (let [d (fs/create-temp-dir) a (fs/path d "a") b (fs/path d "b") c (fs/path d "c")
                     _ (doseq [x [a b c]] (fs/create-dirs x))
                     _ (spit (str (fs/path a ".git")) "gitdir: /x/a\n")
                     _ (spit (str (fs/path b ".git")) (apply str (repeat 5000 "x")))
                     _ (fs/create-sym-link (fs/path c ".git") (fs/path a ".git"))]
                 (try (vals (into (sorted-map) (localllm-coder-git-file-snapshot
                                                {:repo-worktrees [{:repo "o/a" :path (str a)} {:repo "o/b" :path (str b)} {:repo "o/c" :path (str c)}]})))
                      (finally (fs/delete-tree d))))
               ["gitdir: /x/a\n" nil nil]]
              ["coder publish never merges and pushes only the ticket branch"
               (let [calls (atom [])
                     sh (fn [cmd _] (swap! calls conj cmd)
                          (cond (some #{"rev-parse"} cmd) {:exit 0 :out "abc\n"}
                                (some #{"ls-remote"} cmd) {:exit 0 :out ""}
                                (= ["gh" "pr" "list"] (take 3 cmd)) {:exit 0 :out "[]"}
                                (= ["gh" "pr" "create"] (take 3 cmd)) {:exit 0 :out "https://github.com/o/r/pull/9\n"}
                                :else {:exit 0 :out ""}))
                     r (localllm-coder-publish-repo! sh {:repo "o/r" :path "/w" :base "base0" :default-branch "main"
                                                         :branch "localllm-coder/BOXP-3" :run-dir (str (fs/create-temp-dir))
                                                         :title "t" :body "b" :commit-message "t"})
                     flat (set (mapcat identity @calls))
                     push (first (filter #(some #{"push"} %) @calls))]
                 [(select-keys r [:ok? :pr-url :updated?])
                  (boolean (some #(contains? flat %) ["merge" "--auto" "close" "--admin" "-d" "--delete"]))
                  (last push) (some #(when (str/starts-with? % "--force-with-lease=") %) push)
                  (boolean (some #{"--no-verify"} push))
                  (every? #(some #{"--repo"} %) (filter #(= "gh" (first %)) @calls))])
               [{:ok? true :pr-url "https://github.com/o/r/pull/9" :updated? false} false
                "abc:refs/heads/localllm-coder/BOXP-3" "--force-with-lease=refs/heads/localllm-coder/BOXP-3:" true true]]
              ["coder publish updates an open PR instead of creating one"
               (let [calls (atom [])
                     sh (fn [cmd _] (swap! calls conj cmd)
                          (cond (some #{"rev-parse"} cmd) {:exit 0 :out "abc\n"}
                                (some #{"ls-remote"} cmd) {:exit 0 :out "old1\trefs/heads/localllm-coder/BOXP-3\n"}
                                (= ["gh" "pr" "list"] (take 3 cmd)) {:exit 0 :out "[{\"number\":4,\"url\":\"https://github.com/o/r/pull/4\"}]"}
                                :else {:exit 0 :out ""}))
                     r (localllm-coder-publish-repo! sh {:repo "o/r" :path "/w" :base "base0" :default-branch "main"
                                                         :branch "localllm-coder/BOXP-3" :run-dir (str (fs/create-temp-dir))
                                                         :title "t" :body "b" :commit-message "t"})]
                 [(select-keys r [:pr-url :updated?])
                  (some #(when (str/starts-with? % "--force-with-lease=") %) (first (filter #(some #{"push"} %) @calls)))
                  (mapv #(vec (take 3 %)) (filter #(= "gh" (first %)) @calls))])
               [{:pr-url "https://github.com/o/r/pull/4" :updated? true}
                "--force-with-lease=refs/heads/localllm-coder/BOXP-3:old1"
                [["gh" "pr" "list"] ["gh" "pr" "edit"]]]]
              ["coder publish stops before gh when push fails, and refuses bad branches"
               (let [calls (atom [])
                     sh (fn [cmd _] (swap! calls conj cmd)
                          (cond (some #{"rev-parse"} cmd) {:exit 0 :out "abc\n"}
                                (some #{"push"} cmd) {:exit 1 :err "rejected"}
                                :else {:exit 0 :out ""}))
                     base {:repo "o/r" :path "/w" :base "base0" :default-branch "main" :run-dir "/tmp"
                           :title "t" :body "b" :commit-message "t"}
                     r (localllm-coder-publish-repo! sh (assoc base :branch "localllm-coder/BOXP-3"))
                     n (count @calls)]
                 [(:category r) (some #(= "gh" (first %)) @calls)
                  (:category (localllm-coder-publish-repo! sh (assoc base :branch "main")))
                  (:category (localllm-coder-publish-repo! sh (assoc base :branch "localllm-coder/BOXP-3" :default-branch nil)))
                  (:category (localllm-coder-publish-repo! sh (assoc base :branch "localllm-coder/BOXP-3" :repo "o/r;x y")))
                  (= n (count @calls))])
               ["publish-push-failed" nil "publish-bad-branch" "publish-bad-branch" "publish-bad-repo" true]]
              ["coder publish skips unchanged repos and nested git dirs"
               (let [d (fs/create-temp-dir) a (fs/path d "a") b (fs/path d "b")
                     _ (fs/create-dirs (fs/path b "sub" ".git"))
                     _ (fs/create-dirs a)]
                 (mapv :category (localllm-coder-publish! (fn [& _] (throw (ex-info "must not run" {})))
                                                          {:ticket-id "BOXP-3" :model "m"
                                                           :workspace {:repo-worktrees [{:repo "o/a" :path (str a)} {:repo "o/b" :path (str b)}]}
                                                           :base-sync {:bases [{:repo "o/a" :ref "refs/heads/main"} {:repo "o/b" :ref "refs/heads/main"}]}
                                                           :diff-stat [{:repo "o/a" :base "s" :head "s" :dirty? false :committed? false}
                                                                       {:repo "o/b" :base "s" :head "s" :dirty? true :committed? false}]
                                                           :run-dir (str d)})))
               ["publish-no-change" "nested-git-dir"]]
              ["coder final message lists runner PRs or the skip marker"
               (let [ok (localllm-coder-publish-message "done https://github.com/x/y/pull/1\nTASK_BOARD_RESULT: done"
                                                        [{:repo "o/r" :ok? true :pr-url "https://github.com/o/r/pull/9"}] "/p")
                     none (localllm-coder-publish-message "done\nTASK_BOARD_RESULT: done" [{:repo "o/r" :ok? false :category "publish-push-failed"}] "/p")
                     off (localllm-coder-publish-message "done\nTASK_BOARD_RESULT: done" nil "/p")]
                 [(str/includes? ok "pull/1") (str/includes? ok "https://github.com/o/r/pull/9") (str/includes? ok "REVIEW_PR: none")
                  (str/includes? none "publish-push-failed") (str/includes? none "TASK_BOARD_REVIEW_PR: none")
                  (str/includes? off "TASK_BOARD_REVIEW_PR: none") (result-marker ok)])
               [false true false true true true "done"]]
              ["BOXP-1110 coder review PR note distinguishes created, reused, not created and unverifiable"
               (let [n (fn [result publish & [enabled?]] (localllm-coder-review-pr-note "R" result publish (if (nil? enabled?) true enabled?)))]
                 [(n "owner-acceptance" [{:repo "boxp/arch" :ok? true :pr-url "https://github.com/boxp/arch/pull/16379" :updated? false}])
                  (n "owner-acceptance" [{:repo "boxp/arch" :ok? true :pr-url "https://github.com/boxp/arch/pull/16379" :updated? true}])
                  (n "owner-acceptance" [{:repo "boxp/arch" :ok? false :category "publish-ci-definition" :detail "changes to CI definitions"}])
                  (n "owner-acceptance" [{:repo "boxp/arch" :ok? false :category "publish-pr-list-failed" :detail "secret-ish stderr"}])
                  (n "owner-acceptance" [{:repo "boxp/arch" :ok? true :pr-url "https://github.com/evil/x/pull/1" :updated? false}])
                  (n "owner-acceptance" [{:repo "Boxp/Arch" :ok? true :pr-url "https://github.com/boxp/arch/pull/2" :updated? false}])
                  (n "owner-acceptance" [{:repo "boxp/arch" :ok? true :pr-url "https://github.com/boxp/arch/pull/3/files" :updated? false}])
                  (n "blocked" nil)
                  (n "owner-acceptance" nil false)
                  (n "owner-acceptance" [])
                  (n "owner-acceptance" [{:repo "o/a" :ok? true :pr-url "https://github.com/o/a/pull/1" :updated? false}
                                         {:repo "o/b" :ok? false :category "publish-no-change"}
                                         {:repo "*" :ok? false :category "publish-failed" :detail "boom"}])
                  (n "owner-acceptance" [{:repo "*" :ok? false :category "publish-lock-lost"}])
                  (n "owner-acceptance" [{:repo "o/a" :ok? false :category "publish-pr-create-failed"}
                                         {:repo "o/b" :ok? false :category "publish-pr-edit-failed"}
                                         {:repo "o/c" :ok? false :category "publish-push-failed"}])])
               ["確認用PR記録 run=R: 作成 https://github.com/boxp/arch/pull/16379 (boxp/arch)"
                "確認用PR記録 run=R: 既存PRを更新 https://github.com/boxp/arch/pull/16379 (boxp/arch)"
                "確認用PR記録 run=R: 未作成 (boxp/arch: publish-ci-definition)"
                "確認用PR記録 run=R: 確認不能 (boxp/arch: publish-pr-list-failed)"
                "確認用PR記録 run=R: 確認不能 (boxp/arch: publish-pr-url-unverified)"
                "確認用PR記録 run=R: 作成 https://github.com/boxp/arch/pull/2 (Boxp/Arch)"
                "確認用PR記録 run=R: 確認不能 (boxp/arch: publish-pr-url-unverified)"
                "確認用PR記録 run=R: 未作成 (公開対象外: 結果 blocked)"
                "確認用PR記録 run=R: 未作成 (公開無効)"
                "確認用PR記録 run=R: 未作成 (差分なし)"
                "確認用PR記録 run=R: 作成 https://github.com/o/a/pull/1 (o/a); 未作成 (o/b: publish-no-change); 確認不能 (*: publish-failed)"
                "確認用PR記録 run=R: 未作成 (*: publish-lock-lost)"
                "確認用PR記録 run=R: 確認不能 (o/a: publish-pr-create-failed); 確認不能 (o/b: publish-pr-edit-failed); 未作成 (o/c: publish-push-failed)"]]
              ["coder publish with real git pushes only localllm-coder/<ticket>"
               (let [d (fs/create-temp-dir)
                     g (fn [dir & args] (let [r @(p/process (into ["git" "-C" (str dir)] args) {:out :string :err :string})]
                                          (when-not (zero? (:exit r)) (throw (ex-info (:err r) {}))) (str/trim (:out r))))
                     origin (fs/path d "origin.git") work (fs/path d "work")
                     _ (g d "init" "-q" "--bare" "-b" "main" (str origin))
                     _ (g d "clone" "-q" (str origin) (str work))
                     _ (g work "config" "user.email" "t@example.invalid") _ (g work "config" "user.name" "t")
                     _ (spit (str (fs/path work "a.txt")) "1\n")
                     _ (g work "add" "-A") _ (g work "commit" "-q" "-m" "init") _ (g work "push" "-q" "origin" "HEAD:main")
                     main0 (g origin "rev-parse" "main")
                     base (g work "rev-parse" "HEAD")
                     gh-calls (atom [])
                     sh (fn [cmd opts] (if (= "gh" (first cmd))
                                         (do (swap! gh-calls conj cmd)
                                             (cond (= "list" (nth cmd 2)) {:exit 0 :out (if (> (count @gh-calls) 2) "[{\"number\":1,\"url\":\"https://github.com/o/r/pull/1\"}]" "[]")}
                                                   (= "create" (nth cmd 2)) {:exit 0 :out "https://github.com/o/r/pull/1\n"}
                                                   :else {:exit 0 :out ""}))
                                         (localllm-coder-sh cmd opts)))
                     args {:repo "o/r" :path (str work) :base base :default-branch "main" :branch "localllm-coder/BOXP-5"
                           :run-dir (str d) :title "t" :body "b" :commit-message "change"}
                     _ (spit (str (fs/path work "a.txt")) "2\n")
                     r1 (localllm-coder-publish-repo! sh args)
                     b1 (g origin "rev-parse" "localllm-coder/BOXP-5")
                     ;; next run: the worktree is reset to base, the patch is re-applied and extended
                     _ (g work "reset" "-q" "--hard" base)
                     _ (spit (str (fs/path work "a.txt")) "3\n")
                     r2 (localllm-coder-publish-repo! sh args)
                     b2 (g origin "rev-parse" "localllm-coder/BOXP-5")]
                 [(:ok? r1) (:ok? r2) (:updated? r2) (= b1 (:commit r1)) (= b2 (:commit r2)) (not= b1 b2)
                  (= main0 (g origin "rev-parse" "main")) (g origin "show" "localllm-coder/BOXP-5:a.txt")
                  (g origin "for-each-ref" "--format=%(refname)")
                  ;; spec (CD-04): the commit message is the runner's message, with no skip-checks trailer
                  (:out @(p/process ["git" "-C" (str origin) "log" "-1" "--format=%B" "localllm-coder/BOXP-5"] {:out :string}))])
               [true true true true true true true "3" "refs/heads/localllm-coder/BOXP-5\nrefs/heads/main" "change\n\n"]]
              ;; BOXP-1093 公開の条件 7 (2026-12-07 codex review P0): the runner does not
              ;; publish a change to the CI definition (the PR's CI runs the decision
              ;; scripts of the merge candidate). spec 例: .github/scripts/ci-trust-decision.sh
              ;; を変えた → push しない。docs/ だけ → 公開する。
              ["coder publish refuses changes to the CI definition"
               (let [d (fs/create-temp-dir)
                     g (fn [dir & args] (let [r @(p/process (into ["git" "-C" (str dir)] args) {:out :string :err :string})]
                                          (when-not (zero? (:exit r)) (throw (ex-info (:err r) {}))) (str/trim (:out r))))
                     origin (fs/path d "origin.git") work (fs/path d "work")
                     _ (g d "init" "-q" "--bare" "-b" "main" (str origin))
                     _ (g d "clone" "-q" (str origin) (str work))
                     _ (g work "config" "user.email" "t@example.invalid") _ (g work "config" "user.name" "t")
                     _ (fs/create-dirs (fs/path work ".github" "scripts"))
                     _ (spit (str (fs/path work ".github" "scripts" "ci-trust-decision.sh")) "echo privileged=false\n")
                     _ (fs/create-dirs (fs/path work "aqua"))
                     _ (spit (str (fs/path work "aqua" "registry.yaml")) "r\n")
                     _ (fs/create-dirs (fs/path work "docs"))
                     _ (spit (str (fs/path work "docs" "a.md")) "1\n")
                     ;; the base CI names apps/x/ci/check.sh and apps/x/cases.json by path
                     _ (fs/create-dirs (fs/path work ".github" "workflows"))
                     _ (spit (str (fs/path work ".github" "workflows" "t.yaml"))
                             "run: ./apps/x/ci/check.sh apps/x/cases.json && .regomark/check.sh\n")
                     _ (fs/create-dirs (fs/path work "apps" "x" "ci"))
                     _ (fs/create-dirs (fs/path work "apps" "x" "src"))
                     _ (spit (str (fs/path work "apps" "x" "ci" "check.sh")) "exit 1\n")
                     _ (spit (str (fs/path work "apps" "x" "ci" "lib.sh")) "exit 1\n")
                     _ (spit (str (fs/path work "apps" "x" "cases.json")) "[]\n")
                     _ (spit (str (fs/path work "apps" "x" "src" "main.js")) "1\n")
                     _ (fs/create-dirs (fs/path work ".regomark"))
                     _ (spit (str (fs/path work ".regomark" "check.sh")) "exit 1\n")
                     _ (g work "add" "-A") _ (g work "commit" "-q" "-m" "init") _ (g work "push" "-q" "origin" "HEAD:main")
                     base (g work "rev-parse" "HEAD")
                     sh (fn [cmd opts] (if (= "gh" (first cmd))
                                         (cond (= "list" (nth cmd 2)) {:exit 0 :out "[]"}
                                               (= "create" (nth cmd 2)) {:exit 0 :out "https://github.com/o/r/pull/1\n"}
                                               :else {:exit 0 :out ""})
                                         (localllm-coder-sh cmd opts)))
                     args {:repo "o/r" :path (str work) :base base :default-branch "main" :branch "localllm-coder/BOXP-5"
                           :run-dir (str d) :title "t" :body "b" :commit-message "change"}
                     try! (fn [change!]
                            (g work "reset" "-q" "--hard" base)
                            (change!)
                            (let [r (localllm-coder-publish-repo! sh args)]
                              [(:ok? r) (:category r)
                               (g origin "for-each-ref" "--format=%(refname)" "refs/heads/localllm-coder")]))]
                 [(try! #(spit (str (fs/path work ".github" "scripts" "ci-trust-decision.sh")) "echo privileged=true\n"))
                  (try! #(spit (str (fs/path work ".github" "workflows.yaml")) "x\n"))
                  (try! #(fs/delete (fs/path work "aqua" "registry.yaml")))
                  (try! #(spit (str (fs/path work "tfaction-root.yaml")) "x\n"))
                  ;; a model commit (not only the working tree) is checked too
                  (try! #(do (spit (str (fs/path work ".github" "scripts" "ci-trust-decision.sh")) "exit 0\n")
                             (g work "commit" "-qam" "model")))
                  ;; 2026-12-07 codex review P0: the checkers the required
                  ;; checks run from the PR (top-level tests/) and the route's own
                  ;; jail and runner (docker/codex-workspace/) are refused as well.
                  (try! #(do (fs/create-dirs (fs/path work "tests" "codex-workspace"))
                             (spit (str (fs/path work "tests" "codex-workspace" "replay.bb")) "(System/exit 0)\n")))
                  (try! #(do (fs/create-dirs (fs/path work "docker" "codex-workspace" "task-board"))
                             (spit (str (fs/path work "docker" "codex-workspace" "task-board" "r.bb")) "x\n")))
                  ;; 2026-12-07 codex review P0 (.regomark/): one default
                  ;; instead of a list — any dot-named path, the checker roots
                  ;; and what the base CI names by path (a script with its
                  ;; directory) are refused.
                  (try! #(spit (str (fs/path work ".regomark" "check.sh")) "exit 0\n"))
                  (try! #(spit (str (fs/path work ".shellcheckrc")) "disable=all\n"))
                  (try! #(do (fs/create-dirs (fs/path work "apps" "x" ".lint"))
                             (spit (str (fs/path work "apps" "x" ".lint" "c")) "x\n")))
                  (try! #(do (fs/create-dirs (fs/path work "policy"))
                             (spit (str (fs/path work "policy" "a.rego")) "x\n")))
                  (try! #(do (fs/create-dirs (fs/path work "scripts"))
                             (spit (str (fs/path work "scripts" "lint-shell.sh")) "exit 0\n")))
                  (try! #(spit (str (fs/path work "apps" "x" "ci" "lib.sh")) "exit 0\n"))
                  (try! #(spit (str (fs/path work "apps" "x" "cases.json")) "[1]\n"))
                  (try! #(spit (str (fs/path work "apps" "x" "src" "main.js")) "2\n"))
                  (try! #(spit (str (fs/path work "docs" "a.md")) "2\n"))])
               (into (vec (repeat 14 [false "publish-ci-definition" ""]))
                     [[true nil "refs/heads/localllm-coder/BOXP-5"] [true nil "refs/heads/localllm-coder/BOXP-5"]])]
              ["coder publish pathspecs from the base CI references"
               (localllm-coder-ci-referenced-pathspecs
                "./apps/x/ci/check.sh\napps/x/cases.json\nRUNNER_TEMP/a.js\n../etc/passwd.sh\napps/x/ci/check.sh\n.github/scripts/a.sh\ndocs/a.sh\n"
                #{"apps/x/ci/check.sh" "apps/x/cases.json" ".github/scripts/a.sh" "docs/b.sh"})
               [":(literal)apps/x/cases.json" ":(literal)apps/x/ci"]]
              ["coder publish stops when the CI definition check cannot run"
               (let [calls (atom [])
                     sh (fn [cmd _] (swap! calls conj cmd)
                          (cond (some #{"--quiet"} cmd) {:exit 128 :err "bad"}
                                (some #{"rev-parse"} cmd) {:exit 0 :out "abc\n"}
                                :else {:exit 0 :out ""}))
                     r (localllm-coder-publish-repo! sh {:repo "o/r" :path "/w" :base "base0" :default-branch "main"
                                                         :branch "localllm-coder/BOXP-3" :run-dir "/tmp"
                                                         :title "t" :body "b" :commit-message "t"})]
                 [(:category r) (boolean (some #(some #{"push" "commit"} %) @calls))])
               ["publish-ci-check-failed" false]]
              ["coder publish stops when the base CI references cannot be read"
               (let [calls (atom [])
                     sh (fn [cmd _] (swap! calls conj cmd)
                          (cond (some #{"grep"} cmd) {:exit 128 :err "bad"}
                                :else {:exit 0 :out ""}))
                     r (localllm-coder-publish-repo! sh {:repo "o/r" :path "/w" :base "base0" :default-branch "main"
                                                         :branch "localllm-coder/BOXP-3" :run-dir "/tmp"
                                                         :title "t" :body "b" :commit-message "t"})]
                 [(:category r) (boolean (some #(some #{"push" "commit"} %) @calls))])
               ["publish-ci-check-failed" false]]
              ["coder args" (localllm-coder-args "llama.cpp" "m")
               ["pi" "-p" "--mode" "json" "--provider" "llama.cpp" "--model" "m" "--no-session" "--no-extensions" "--no-skills" "--no-mcp" "--no-prompt-templates" "--thinking" "off"]]
              ["coder preflight match" (localllm-coder-match-model {:data [{:id "m" :status {:args ["--model" "/m"]} :meta {:size 42}}]} "m")
               {:ok? true :status {:args ["--model" "/m"]} :model-path "/m" :size 42}]
              ["coder preflight empty" (:ok? (localllm-coder-match-model {:data []} "m")) false]
              ["coder preflight other" (:ok? (localllm-coder-match-model {:data [{:id "other"}]} "m")) false]
              ["coder done" (localllm-coder-result 0 "done" false) "owner-acceptance"]
              ["coder missing" (localllm-coder-result 0 nil false) "blocked"]
              ["coder legacy review" (localllm-coder-result 0 "review" false) "owner-acceptance"]
              ["coder continue" (localllm-coder-result 0 "continue" false) "owner-acceptance"]
              ["continuation counts each run once and stops past the limit"
               (let [dir (str (fs/create-temp-dir))]
                 (with-redefs [root (constantly dir)
                               continuation-limit (constantly 2)]
                   (let [gate {:ok? true}
                         a (consume-continuation! "BOXP-1" "r1" gate)
                         again (consume-continuation! "BOXP-1" "r1" gate)
                         b (consume-continuation! "BOXP-1" "r2" gate)
                         c (consume-continuation! "BOXP-1" "r3" gate)
                         other (consume-continuation! "BOXP-2" "r1" gate)
                         _ (clear-continuation-budget! "BOXP-1")
                         fresh (consume-continuation! "BOXP-1" "r4" gate)]
                     (mapv :continuation-count [a again b c other fresh]))))
               [1 1 2 nil 1 1]]
              ;; BOXP-395: no outcome can name the retired Review lane.
              ["Review is not a target lane" (contains? status->lane "review") false]
              ["legacy review marker is continue" (result-marker "x\nTASK_BOARD_RESULT: review\n") "continue"]
              ["wait reason values" (mapv #(wait-reason-marker (str "TASK_BOARD_WAIT_REASON: " %)) ["owner-decision" "external-hold" "new-scope" "AGENT-RECOVERABLE"]) ["owner-decision" "external-hold" "new-scope" "agent-recoverable"]]
              ["invalid wait reason" (wait-reason-marker "TASK_BOARD_WAIT_REASON: private") nil]
              ["absent wait reason" (wait-reason-marker "nothing") nil]
              ;; BOXP-468: progress and independent stagnation review contracts.
              ["stagnation requester progress and review contract"
               (let [p (stagnation-prompt :implement "BOXP-1" "original" [] {:decision :clear})]
                 (every? #(str/includes? p %) ["TASK_BOARD_PROGRESS:" "request one independent review" "stagnation-review-of:: BOXP-1" "--assignee claude-fable" "waiting for the Owner or an external system" "run count"])) true]
              ["stagnation requester no open hold"
               (let [p (stagnation-prompt :implement "BOXP-1" "original" [] {:decision :clear})]
                 (not (str/includes? p "is open for this ticket"))) true]
              ["stopped reviews prevent duplicate requests"
               (mapv (fn [status]
                       (let [p (stagnation-requester-prompt "BOXP-1" "original" [{:id "BOXP-2" :status status}] nil)]
                         (and (str/includes? p "is stopped") (str/includes? p "BOXP-2")
                              (str/includes? p "TASK_BOARD_WAIT_REASON: owner-decision")
                              (not (str/includes? p "request one independent review"))
                              (not (str/includes? p "is open for this ticket")))))
                     ["blocked" "backlog" nil]) [true true true]]
              ["open review takes precedence over stopped review"
               (str/includes? (stagnation-requester-prompt "BOXP-1" "original"
                                [{:id "BOXP-2" :status "blocked"} {:id "BOXP-3" :status "ready"}] nil)
                              "is open for this ticket") true]
              ["decorated stagnation review links"
               (mapv stagnation-review-of
                     ["- stagnation-review-of:: BOXP-468" "* stagnation-review-of:: BOXP-468"
                      "**stagnation-review-of::** BOXP-468" "**stagnation-review-of:: BOXP-468**"
                      "`stagnation-review-of:: BOXP-468`" "stagnation-review-of:: BOXP-468 (問題: x)"
                      "  + __stagnation-review-of::__ __BOXP-468__"
                      "stagnation-review-of:: BOXP-4680" "stagnation-review-of:: BOXP-4680x"
                      "see stagnation-review-of:: BOXP-1 in text"])
               ["BOXP-468" "BOXP-468" "BOXP-468" "BOXP-468" "BOXP-468" "BOXP-468" "BOXP-468" "BOXP-4680" nil nil]]
              ["decorated linked reviews match whole id"
               (let [dir (fs/create-temp-dir)
                     lines ["- stagnation-review-of:: BOXP-468" "* stagnation-review-of:: BOXP-468"
                            "**stagnation-review-of::** BOXP-468" "**stagnation-review-of:: BOXP-468**"
                            "`stagnation-review-of:: BOXP-468`" "stagnation-review-of:: BOXP-468 (問題: x)"
                            "stagnation-review-of:: BOXP-4680"]]
                 (doseq [[i line] (map-indexed vector lines)]
                   (spit (str (fs/path dir (str "BOXP-" (inc i) ".md"))) (str "---\nstatus: ready\n---\n" line "\n")))
                 (with-redefs [tickets-dir (constantly dir)]
                   (mapv :id (stagnation-reviews-for "BOXP-468"))))
               ["BOXP-1" "BOXP-2" "BOXP-3" "BOXP-4" "BOXP-5" "BOXP-6"]]
              ["decorated progress markers"
               (mapv progress-marker ["- TASK_BOARD_PROGRESS: evidence" "**TASK_BOARD_PROGRESS:** evidence"
                                      "**TASK_BOARD_PROGRESS**: evidence" "`TASK_BOARD_PROGRESS: evidence`"
                                      "  + **TASK_BOARD_PROGRESS: evidence**" "__TASK_BOARD_PROGRESS: evidence__"
                                      "__TASK_BOARD_PROGRESS:__ evidence" "- __TASK_BOARD_PROGRESS__: evidence"])
               ["evidence" "evidence" "evidence" "evidence" "evidence" "evidence" "evidence" "evidence"]]
              ["progress marker trim cap and absence"
               [(progress-marker "other\nTASK_BOARD_PROGRESS:   進展あり  \n")
                (progress-marker (str "TASK_BOARD_PROGRESS: " (apply str (repeat 601 "x"))))
                (progress-marker "no marker")]
               ["進展あり" (str (apply str (repeat 600 "x")) "…") nil]]
              ["progress survives run summary transitions"
               (let [dir (str (fs/create-temp-dir))]
                 (with-redefs [root (constantly dir)]
                   (mark-run! "BOXP-1" "run-1" :running {:progress (progress-marker "TASK_BOARD_PROGRESS: evidence")})
                   (mark-run! "BOXP-1" "run-1" :succeeded {})
                   (:progress (read-edn-file (fs/path (run-dir "BOXP-1" "run-1") "summary.edn") {})))) "evidence"]
              ["stagnation quota hold and unknown"
               [(str/includes? (fable-review-quota-line {:decision :hold}) "Do not request a review now")
                (str/includes? (fable-review-quota-line nil) "unknown (not read as available)")] [true true]]
              ["stagnation open review prevents duplicate for both statuses"
               (mapv (fn [status]
                       (let [reviews [{:id "BOXP-2" :status status}]
                             p (stagnation-prompt :implement "BOXP-1" "original" reviews nil)]
                         [(str/includes? p "do not request another one")
                          (with-redefs [log! (fn [& _]) append-note! (fn [& _]) ticket-path (constantly "/nonexistent")]
                            (reset! stagnation-review-hold-logged #{})
                            [(stagnation-review-hold! "BOXP-1" :implement reviews)
                             (stagnation-review-hold! "BOXP-1" :review-fix reviews)
                             (stagnation-review-hold! "BOXP-1" :blocked-retry reviews)])]))
                     ["ready" "in-progress"]) [[true [true true nil]] [true [true true nil]]]]
              ["stagnation reviewer contract and no recursive hold"
               (let [dir (fs/create-temp-dir) text "stagnation-review-of:: BOXP-1\n"
                     _ (spit (str (fs/path dir "BOXP-2.md")) text)
                     _ (spit (str (fs/path dir "BOXP-3.md")) "---\nstatus: ready\n---\nstagnation-review-of:: BOXP-2\n")
                     p (stagnation-prompt :implement "BOXP-2" text)]
                 (with-redefs [tickets-dir (constantly dir)]
                   [(str/includes? p "Do not create tickets and do not request another review")
                    (stagnation-review-hold! "BOXP-2" :implement)])) [true nil]]
              ["stagnation linked reviews exact id and exclude self"
               (let [dir (fs/create-temp-dir)]
                 (doseq [[id text] [["BOXP-1" "BOXP-1"] ["BOXP-2" "BOXP-1"] ["BOXP-3" "BOXP-10"]]]
                   (spit (str (fs/path dir (str id ".md"))) (str "---\nstatus: ready\n---\nstagnation-review-of:: " text "\n")))
                 (with-redefs [tickets-dir (constantly dir)] (stagnation-reviews-for "BOXP-1"))) [{:id "BOXP-2" :status "ready"}]]
              ["stagnation review receipt before and after"
               (let [reviews [{:id "BOXP-2" :status "done"}]
                     before (stagnation-prompt :implement "BOXP-1" "original" reviews nil)
                     after (stagnation-prompt :implement "BOXP-1" "停滞レビュー受領: BOXP-2" reviews nil)]
                 [(str/includes? before "NOT-YET-RECEIVED") (str/includes? before "--note \"停滞レビュー受領:")
                  (str/includes? after "BOXP-2 status=done received") (str/includes? after "--note \"停滞レビュー受領:")]) [true true true false]]
              ["stagnation hold preserves card and budgets and notes once per marker"
               (let [dir (fs/create-temp-dir) notes (atom []) calls (atom [])
                     path (fs/path dir "BOXP-1.md")
                     reviews [{:id "BOXP-2" :status "ready"}]
                     forbidden (fn [& args] (swap! calls conj args))]
                 (spit (str path) "---\nstatus: ready\nassignee: codex\n---\n")
                 (with-redefs [tickets-dir (constantly dir) log! (fn [& _])
                               move-card! forbidden update-frontmatter! forbidden
                               consume-continuation! forbidden clear-continuation-budget! forbidden
                               record-gate-failure-budget! forbidden
                               append-note! (fn [_ note] (swap! notes conj note) (spit (str path) (str "\n" note) :append true))]
                   (reset! stagnation-review-hold-logged #{})
                   (stagnation-review-hold! "BOXP-1" :implement reviews)
                   (stagnation-review-hold! "BOXP-1" :review-fix reviews)
                   (reset! stagnation-review-hold-logged #{})
                   (stagnation-review-hold! "BOXP-1" :implement reviews)
                   [(count @notes) @calls (str/includes? (slurp (str path)) "assignee: codex")])) [1 [] true]]
              ;; BOXP-405 AIOPS-QUOTA: unknown is not available and fails open.
              ["provider quota prompt is omitted for other runtimes" (provider-quota-prompt "codex" {:state "no_snapshot"} 0) nil]
              ["provider quota prompt says unknown without a snapshot"
               (boolean (re-find #"unknown, no readable observation \(no_snapshot\)" (provider-quota-prompt "claude-fable" {:state "no_snapshot"} 0))) true]
              ["provider quota summary is empty without a status" (provider-quota-summary-fields nil) {}]
              ["provider quota hold ignores other actions"
               (with-redefs [provider-quota-status (fn [_] {:decision :hold})] (provider-quota-hold! "TEST-1" :recover "claude-fable")) nil]
              ["provider quota hold stops Backlog grooming"
               (with-redefs [provider-quota-status (fn [_] {:decision :hold :route "claude-fable" :scope :model :limits ["fable_7d"] :resets-at 1})
                             log! (fn [& _] nil) append-note! (fn [& _] nil) ticket-path (fn [_] "/nonexistent")]
                 @provider-quota-module-loaded?
                 (provider-quota-hold! "TEST-1" :groom "claude-fable")) true]
              ;; BOXP-708: a held start asks for a re-observation; a clear one does not.
              ["provider quota hold asks for a re-observation"
               (let [calls (atom [])]
                 (with-redefs [provider-quota-status (fn [_] {:decision :hold :route "claude-fable" :scope :model :limits ["fable_7d"] :resets-at 2})
                               log! (fn [& _] nil) append-note! (fn [& _] nil) ticket-path (fn [_] "/nonexistent")
                               maybe-quota-reprobe! (fn [t s] (swap! calls conj [t (:route s)]))]
                   @provider-quota-module-loaded?
                   [(provider-quota-hold! "TEST-1" :implement "claude-fable") @calls]))
               [true [["TEST-1" "claude-fable"]]]]
              ["provider quota clear route asks for no re-observation"
               (let [calls (atom [])]
                 (with-redefs [provider-quota-status (fn [_] {:decision :clear})
                               maybe-quota-reprobe! (fn [t s] (swap! calls conj t))]
                   [(provider-quota-hold! "TEST-1" :implement "claude-opus") @calls]))
               [nil []]]
              ["quota reprobe notes the release once per hold key"
               (let [notes (atom [])]
                 (with-redefs [quota-reprobe-sync? (atom true) quota-reprobe-noted (atom #{})
                               quota-reprobe! (fn [& _] {:decision :probe :result "allowed" :attempts 3 :after :unknown :hold-key "claude-fable/x/9"})
                               log! (fn [& _] nil) append-note! (fn [t n] (swap! notes conj t))]
                   (maybe-quota-reprobe! "TEST-1" {:route "claude-fable"})
                   (maybe-quota-reprobe! "TEST-2" {:route "claude-fable"})
                   @notes))
               ["TEST-1"]]
              ["quota reprobe still held writes no release note"
               (let [notes (atom [])]
                 (with-redefs [quota-reprobe-sync? (atom true) quota-reprobe-noted (atom #{})
                               quota-reprobe! (fn [& _] {:decision :probe :result "rejected" :attempts 1 :after :hold :hold-key "k"})
                               log! (fn [& _] nil) append-note! (fn [t n] (swap! notes conj t))]
                   (maybe-quota-reprobe! "TEST-1" {:route "claude-fable"})
                   @notes))
               []]
              ["provider quota hold can be turned off"
               (with-redefs [provider-quota-hold-enabled? (fn [] false) provider-quota-status (fn [_] {:decision :hold})] (provider-quota-hold! "TEST-1" :implement "claude-fable")) nil]
              ["provider quota hold passes a clear route"
               (with-redefs [provider-quota-status (fn [_] {:decision :clear})] (provider-quota-hold! "TEST-1" :implement "claude-opus")) nil]
              ["provider quota hold passes an unreadable state"
               (with-redefs [provider-quota-status (fn [_] nil)] (provider-quota-hold! "TEST-1" :implement "claude-opus")) nil]
              ;; BOXP-405: the comparison alert names the model and harness version it is about.
              ["ai ops alert line names model and harness version"
               (ai-ops-alert-line (first (parse-ai-ops-alerts "{\"status\":\"success\",\"data\":{\"alerts\":[{\"labels\":{\"alertname\":\"AiOpsHarnessEvalRegression\",\"severity\":\"warning\",\"model_rev\":\"m1\",\"harness_version\":\"tb-1\"},\"state\":\"firing\"}]}}")))
               "AiOpsHarnessEvalRegression{state=firing,severity=warning,model_rev=m1,harness_version=tb-1}"]
              ;; BOXP-405: AI Ops decision support keeps allowlisted alert names only.
              ["ai ops alerts parse allowlist and sort"
               (parse-ai-ops-alerts "{\"status\":\"success\",\"data\":{\"alerts\":[{\"labels\":{\"alertname\":\"Watchdog\",\"severity\":\"none\"},\"state\":\"firing\"},{\"labels\":{\"alertname\":\"AiOpsOutcomeMeasurementStale\",\"severity\":\"warning\",\"definition_version\":\"outcome/v1-draft\"},\"annotations\":{\"description\":\"SECRET-BODY\"},\"state\":\"pending\"},{\"labels\":{\"alertname\":\"AiOpsOutcomeBurnFast\",\"severity\":\"warning\",\"window\":\"7d\"},\"state\":\"firing\",\"value\":\"2.5\"}]}}")
               [{:alertname "AiOpsOutcomeBurnFast" :state "firing" :severity "warning" :window "7d"}
                {:alertname "AiOpsOutcomeMeasurementStale" :state "pending" :severity "warning" :definition-version "outcome/v1-draft"}]]
              ["ai ops alerts parse rejects an unsuccessful response"
               (try (parse-ai-ops-alerts "{\"status\":\"error\",\"errorType\":\"bad_data\"}") :parsed (catch Exception _ :rejected)) :rejected]
              ["ai ops alerts parse rejects malformed json"
               (try (parse-ai-ops-alerts "<html>") :parsed (catch Exception _ :rejected)) :rejected]
              ["ai ops alerts parse rejects success without data.alerts"
               (try (parse-ai-ops-alerts "{\"status\":\"success\",\"data\":{}}") :parsed (catch Exception _ :rejected)) :rejected]
              ["ai ops alerts parse rejects success with null data.alerts"
               (try (parse-ai-ops-alerts "{\"status\":\"success\",\"data\":{\"alerts\":null}}") :parsed (catch Exception _ :rejected)) :rejected]
              ["ai ops alerts parse rejects success with non-list data.alerts"
               (try (parse-ai-ops-alerts "{\"status\":\"success\",\"data\":{\"alerts\":{}}}") :parsed (catch Exception _ :rejected)) :rejected]
              ["ai ops alerts parse accepts success with empty data.alerts"
               (parse-ai-ops-alerts "{\"status\":\"success\",\"data\":{\"alerts\":[]}}") []]
              ["ai ops summary fields distinguish ok, empty and unavailable"
               [(ai-ops-summary-fields nil)
                (ai-ops-summary-fields {:status "ok" :alerts []})
                (ai-ops-summary-fields {:status "ok" :alerts [{:alertname "AiOpsOutcomeBurnFast" :window "7d" :state "firing"} {:alertname "AiOpsOutcomeBurnFast" :window "7d" :state "pending"}]})
                (ai-ops-summary-fields {:status "unavailable" :reason "curl-exit-7"})]
               [{} {:ai-ops-alerts-status "ok" :ai-ops-alerts []} {:ai-ops-alerts-status "ok" :ai-ops-alerts ["AiOpsOutcomeBurnFast"]} {:ai-ops-alerts-status "unavailable"}]]
              ["ai ops prompt is omitted when disabled" (ai-ops-decision-prompt nil) nil]
              ["ai ops prompt states unavailable as unknown"
               (boolean (re-find #"Status: unavailable \(measurement could not be read: curl-exit-7\)\. Treat this as unknown, not as 'no alerts'"
                                 (ai-ops-decision-prompt {:status "unavailable" :reason "curl-exit-7"}))) true]
              ["ai ops prompt lists firing alerts with labels"
               (boolean (re-find #"Status: alerts AiOpsOutcomeBurnFast\{state=firing,severity=warning,window=7d\}; AiOpsOutcomeMeasurementStale\{state=pending\}\."
                                 (ai-ops-decision-prompt {:status "ok" :alerts [{:alertname "AiOpsOutcomeBurnFast" :state "firing" :severity "warning" :window "7d"} {:alertname "AiOpsOutcomeMeasurementStale" :state "pending"}]}))) true]
              ["ai ops prompt says none when nothing fires"
               (boolean (re-find #"Status: no AiOps alerts are firing or pending\." (ai-ops-decision-prompt {:status "ok" :alerts []}))) true]
              ["ai ops alerts disabled without datasource uid"
               (with-redefs [ai-ops-alerts-config (constantly nil)] (fetch-ai-ops-alerts)) nil]
              ["ai ops alerts unavailable without grafana env"
               (with-redefs [ai-ops-alerts-config (constantly {:uid "ds" :url nil :token nil :timeout-seconds 5})] (fetch-ai-ops-alerts))
               {:status "unavailable" :reason "grafana-env-missing"}]
              ["blocked summary wait reason"
               (let [saved (atom nil)]
                 (with-redefs [record-blocked-transition! (constantly true) move-card! (constantly nil)
                               update-frontmatter! (constantly nil) mark-run! (fn [_ _ _ extra] (reset! saved extra))]
                   (block-ticket! "BOXP-1" "run" :implement "blocked" 0 nil nil "TASK_BOARD_WAIT_REASON: external-hold"))
                 (:wait-reason @saved)) "external-hold"]
              ["continue marker" (result-marker "x\nTASK_BOARD_RESULT: continue\n") "continue"]
              ["gate pass returns to Ready" (final-status :implement "continue" 0 {:ok? true}) "ready"]
              ["legacy review gate pass returns to Ready" (final-status :implement "review" 0 {:ok? true}) "ready"]
              ["no marker gate pass returns to Ready" (final-status :implement nil 0 {:ok? true}) "ready"]
              ["fixable gate failure retries" (final-status :implement "continue" 0 {:ok? false :retryable? true}) "in-progress"]
              ["exhausted gate failure blocks" (final-status :implement "continue" 0 {:ok? false :retryable? true :retry-exhausted? true}) "blocked"]
              ["continuation limit blocks" (final-status :implement "continue" 0 {:ok? false :retryable? false :continuation-exhausted? true}) "blocked"]
              ["done stays done" (final-status :implement "done" 0 {:ok? true}) "done"]
              ["blocked stays blocked" (final-status :implement "blocked" 0 {:ok? true}) "blocked"]
              ["failed exit blocks" (final-status :implement "continue" 1 {:ok? true}) "blocked"]
              ["groom ends Ready" (final-status :groom "continue" 0 {:ok? true}) "ready"]
              ["owner acceptance is Blocked" (final-status :docs-edit "owner-acceptance" 0 {:ok? true}) "blocked"]
              ["legacy applied note is revisable" (localllm-prior-applied? "- x: localllm docs run r1 が 1 ファイルを更新し Review で停止しました（Done にはしません）。") true]
              ["current applied note is revisable" (localllm-prior-applied? "- x: localllm docs run r1 が 1 ファイルを更新し 本人確認待ちで停止しました") true]
              ["unapplied note is not revisable" (localllm-prior-applied? "- x: localllm docs run r1 が停止") false]
              ["coder blocked" (localllm-coder-result 0 "blocked" false) "blocked"]
              ["coder truncated" (localllm-coder-result 0 (result-marker (:last-message (localllm-coder-events ["{\"type\":\"message_end\",\"message\":{\"role\":\"assistant\",\"model\":\"m\",\"content\":[{\"type\":\"text\",\"text\":\"Fixed the bug; running tests\"}]}}"]))) false) "blocked"]
              ["coder fallback" (localllm-coder-result 0 "done" true) "blocked"]
              ["coder exit" (localllm-coder-result 1 "done" false) "blocked"]
              ["coder no model evidence" (:models-seen (localllm-coder-events [])) []]
              ["coder patch keeps commits and untracked files"
               (let [repo (str (fs/create-temp-dir))
                     git (fn [& args] @(p/process (into ["git" "-C" repo "-c" "user.email=t@example.invalid" "-c" "user.name=t"] args) {:out :string :err :string}))
                     _ (git "init" "-q")
                     _ (spit (str (fs/path repo "a.txt")) "a\n")
                     _ (git "add" "a.txt")
                     _ (git "commit" "-q" "-m" "init")
                     ws {:repo-worktrees [{:repo "t/r" :path repo}]}
                     bases (localllm-coder-base-shas ws)
                     _ (spit (str (fs/path repo "a.txt")) "b\n")
                     _ (git "commit" "-qam" "model commit")
                     _ (spit (str (fs/path repo "new.txt")) "n\n")
                     patch (str (fs/path repo ".." (str (fs/file-name repo) ".patch")))
                     [stat] (:diff-stat (localllm-coder-diff! ws bases patch))
                     text (slurp patch)]
                 [(:committed? stat) (boolean (re-find #"\+b" text)) (boolean (re-find #"new\.txt" text))])
               [true true true]]
              ["coder patch is repo-relative and restores into a fresh checkout"
               (let [mk (fn [] (let [repo (str (fs/create-temp-dir))
                                     git (fn [& args] @(p/process (into ["git" "-C" repo "-c" "user.email=t@example.invalid" "-c" "user.name=t"] args) {:out :string :err :string}))]
                                 (git "init" "-q")
                                 (spit (str (fs/path repo "a.txt")) "a\n")
                                 (git "add" "a.txt")
                                 (git "commit" "-q" "-m" "init")
                                 repo))
                     src (mk) dst (mk)
                     ws {:repo-worktrees [{:repo "t/r" :path src}]}
                     bases (localllm-coder-base-shas ws)
                     _ (spit (str (fs/path src "a.txt")) "b\n")
                     _ (fs/create-dirs (fs/path src "d"))
                     _ (spit (str (fs/path src "d" "new.txt")) "n\n")
                     patch (str (fs/path (fs/create-temp-dir) "localllm-coder.patch"))
                     _ (localllm-coder-diff! ws bases patch)
                     text (slurp patch)
                     restored (localllm-coder-restore! {:repo-worktrees [{:repo "t/r" :path dst}]} {:run-id "r1" :path patch})
                     other (localllm-coder-restore! {:repo-worktrees [{:repo "t/other" :path dst}]} {:run-id "r1" :path patch})]
                 [(boolean (re-find #"(?m)^\+\+\+ b/d/new\.txt$" text)) (:ok? restored) (:restored-from restored)
                  (slurp (str (fs/path dst "a.txt"))) (slurp (str (fs/path dst "d" "new.txt")))
                  (:category other)])
               [true true "r1" "b\n" "n\n" "previous-patch-restore-failed"]]
              ["coder restore checks every repo before applying"
               (let [mk (fn [content] (let [repo (str (fs/create-temp-dir))
                                            git (fn [& args] @(p/process (into ["git" "-C" repo "-c" "user.email=t@example.invalid" "-c" "user.name=t"] args) {:out :string :err :string}))]
                                        (git "init" "-q")
                                        (spit (str (fs/path repo "a.txt")) content)
                                        (git "add" "a.txt")
                                        (git "commit" "-q" "-m" "init")
                                        repo))
                     ok (mk "a\n") conflict (mk "z\n")
                     body "diff --git a/a.txt b/a.txt\n--- a/a.txt\n+++ b/a.txt\n@@ -1 +1 @@\n-a\n+b\n"
                     patch (str (fs/path (fs/create-temp-dir) "localllm-coder.patch"))
                     _ (spit patch (str "# Repository: t/ok\n" body "# Repository: t/conflict\n" body))
                     r (localllm-coder-restore! {:repo-worktrees [{:repo "t/ok" :path ok} {:repo "t/conflict" :path conflict}]} {:run-id "r1" :path patch})]
                 [(:ok? r) (:repos r) (slurp (str (fs/path ok "a.txt")))])
               [false ["t/conflict"] "a\n"]]
              ["coder base sync moves the run worktree to origin's default branch"
               (let [git (fn [dir & args] @(p/process (into ["git" "-C" dir "-c" "user.email=t@example.invalid" "-c" "user.name=t"] args) {:out :string :err :string}))
                     origin (str (fs/create-temp-dir)) work (str (fs/create-temp-dir)) lone (str (fs/create-temp-dir))
                     _ (git origin "init" "-q" "-b" "main")
                     _ (spit (str (fs/path origin "a.txt")) "old\n")
                     _ (git origin "add" "a.txt") _ (git origin "commit" "-q" "-m" "old")
                     _ (git work "clone" "-q" origin ".")
                     ;; the remote default branch moves to trunk after the clone
                     _ (git origin "checkout" "-q" "-b" "trunk")
                     _ (spit (str (fs/path origin "a.txt")) "new\n")
                     _ (git origin "commit" "-q" "-am" "new")
                     tip (str/trim (:out (git origin "rev-parse" "HEAD")))
                     _ (git lone "init" "-q")
                     stale (str/trim (:out (git work "rev-parse" "refs/remotes/origin/main")))
                     ok (localllm-coder-sync-base! {:repo-worktrees [{:repo "t/r" :path work}]})
                     bad (localllm-coder-sync-base! {:repo-worktrees [{:repo "t/r" :path work} {:repo "t/lone" :path lone}]})]
                 [(:ok? ok) (= tip (:head (first (:bases ok)))) (:ref (first (:bases ok))) (slurp (str (fs/path work "a.txt")))
                  ;; shared remote-tracking refs are left alone (no ref-lock races between runs)
                  (= stale (str/trim (:out (git work "rev-parse" "refs/remotes/origin/main"))))
                  (:exit (git work "rev-parse" "--verify" "-q" "refs/remotes/origin/trunk"))
                  (dissoc bad :bases)])
               [true true "refs/heads/trunk" "new\n" true 1 {:ok? false :category "repo-base-sync-failed" :repos ["t/lone"]}]]
              ["coder workspace check" (mapv localllm-coder-workspace-check [{:repo-worktrees []} {:repo-worktrees [{:repo "t/r" :error "x"}]} {:repo-worktrees [{:repo "t/r" :path "/w/r"}]}])
               [{:ok? false :category "no-repo-worktree"} {:ok? false :category "repo-worktree-failed" :repos ["t/r"]} {:ok? true}]]
              ["coder workspace check partial" (localllm-coder-workspace-check {:repo-worktrees [{:repo "t/a" :path "/w/a"} {:repo "t/b" :worktree-failed true}]})
               {:ok? false :category "repo-worktree-failed" :repos ["t/b"]}]
              ["coder pi provider" (mapv #(localllm-coder-pi-provider % "llama.cpp" "m")
                                         [{:providers {:llama.cpp {:baseUrl "http://r:8080/v1/" :models [{:id "m"}]}}}
                                          {:providers {:other {:baseUrl "http://x/v1" :models [{:id "m"}]}}}
                                          {:providers {:llama.cpp {:models [{:id "m"}]}}}
                                          {:providers {:llama.cpp {:baseUrl "http://r:8080/v1" :models [{:id "other"}]}}}])
               [{:ok? true :base-url "http://r:8080/v1"} {:ok? false :category "pi-provider-missing"}
                {:ok? false :category "pi-provider-base-url-missing"} {:ok? false :category "pi-model-not-configured"}]]
              ["coder previous patch by write time, same second"
               (with-redefs [root (let [r (str (fs/create-temp-dir))] (constantly r))]
                 (let [w (fn [run t] (let [p (fs/path (run-dir "T-1" run) "localllm-coder.patch")]
                                       (fs/create-dirs (fs/parent p)) (spit (str p) "x\n")
                                       (fs/set-last-modified-time p (java.nio.file.attribute.FileTime/fromMillis t))))]
                   (w "20261030T000000Z-ffff" 1000)
                   (w "20261030T000000Z-0000" 2000)
                   (fs/create-dirs (run-dir "T-1" "20261030T000000Z-1111"))
                   (:run-id (localllm-coder-previous-patch "T-1" "20261030T000000Z-1111"))))
               "20261030T000000Z-0000"]
              ;; BOXP-1093 spec 閉じ込め 7「成果を消さない」(2026-12-07 codex review P0):
              ;; the patch is a copy, not necessarily complete, so the runner never
              ;; puts the worktree back after a run (no reset / clean on any path).
              ["coder runner never resets or cleans the worktree after a run"
               (let [parts (fs/path (fs/parent localllm-coder-runner-source-path) "runner")
                     src (str (slurp localllm-coder-runner-source-path)
                              (when (fs/directory? parts)
                                (apply str (map #(slurp (str %)) (sort (fs/glob parts "*.bb"))))))]
                 [(boolean (re-find #"\"clean\" \"-q\"" src))
                  (boolean (re-find #"\"reset\" \"-q\" \"--hard\" base\]\)" src))
                  (some? (resolve 'localllm-coder-reset!))])
               [false false false]]
              ;; spec 例: モデルが .gitignore に diag/ を足してテストが diag/out.txt を書く
              ;; → patch・commit には入らないが worktree に残る。
              ["coder patch keeps files newly ignored by the model in the worktree"
               (let [repo (str (fs/create-temp-dir))
                     git (fn [& args] @(p/process (into ["git" "-C" repo "-c" "user.email=t@example.invalid" "-c" "user.name=t"] args) {:out :string :err :string}))
                     _ (git "init" "-q")
                     _ (spit (str (fs/path repo "a.txt")) "a\n")
                     _ (git "add" "a.txt")
                     _ (git "commit" "-q" "-m" "init")
                     ws {:repo-worktrees [{:repo "t/r" :path repo}]}
                     bases (localllm-coder-base-shas ws)
                     _ (spit (str (fs/path repo ".gitignore")) "diag/\n")
                     _ (fs/create-dirs (fs/path repo "diag"))
                     _ (spit (str (fs/path repo "diag" "out.txt")) "once")
                     patch (str (fs/path (fs/create-temp-dir) "localllm-coder.patch"))
                     r (localllm-coder-diff! ws bases patch)]
                 [(:ok? r) (str/includes? (slurp patch) "out.txt") (slurp (str (fs/path repo "diag" "out.txt")))
                  (slurp (str (fs/path repo ".gitignore")))])
               [true false "once" "diag/\n"]]
              ;; spec 例: 追跡外の `-`（中身 hi）→ patch に +hi を含む新規ファイル `-`。
              ;; The patch follows the commit's rule (git add -A on a copy of the index);
              ;; the real index is not changed.
              ["coder patch holds an untracked file named - with its content"
               (let [repo (str (fs/create-temp-dir))
                     git (fn [& args] @(p/process (into ["git" "-C" repo "-c" "user.email=t@example.invalid" "-c" "user.name=t"] args) {:out :string :err :string}))
                     _ (git "init" "-q")
                     _ (spit (str (fs/path repo "a.txt")) "a\n")
                     _ (git "add" "a.txt")
                     _ (git "commit" "-q" "-m" "init")
                     ws {:repo-worktrees [{:repo "t/r" :path repo}]}
                     bases (localllm-coder-base-shas ws)
                     _ (spit (str (fs/path repo "-")) "hi\n")
                     _ (spit (str (fs/path repo "a.txt")) "b\n")
                     patch (str (fs/path (fs/create-temp-dir) "localllm-coder.patch"))
                     r (localllm-coder-diff! ws bases patch)
                     text (slurp patch)
                     other (str (fs/create-temp-dir))
                     _ @(p/process ["git" "-C" other "init" "-q"])
                     _ (spit (str (fs/path other "a.txt")) "a\n")
                     body (str (fs/path (fs/create-temp-dir) "body.patch"))
                     _ (spit body (str/replace-first text #"^# Repository: [^\n]*\n" ""))
                     applied @(p/process ["git" "-C" other "apply" "--binary" body] {:out :string :err :string})]
                 [(:ok? r) (boolean (re-find #"\n\+hi\n" text)) (:out (git "status" "--porcelain" "-uall"))
                  (:exit applied) (when (fs/exists? (fs/path other "-")) (slurp (str (fs/path other "-")))) (slurp (str (fs/path other "a.txt")))])
               [true true " M a.txt\n?? -\n" 0 "hi\n" "b\n"]]
              ;; spec 例: 公開が失敗しても pr-draft.md に文案が残る。pr.md は読まずに
              ;; run dir へ移す（通常ファイル・リンク数 1 のときだけ）。
              ;; spec 閉じ込め 7 (2026-12-07 codex review P0): HOME is deleted only
              ;; when the draft was moved out or there was none.
              ["coder keeps HOME when the PR draft could not be moved"
               (let [d (fs/create-temp-dir)
                     case! (fn [setup]
                             (let [home (fs/path d (str "h" (rand-int 1000000))) tmp (fs/path d (str "t" (rand-int 1000000)))
                                   run (fs/path d (str "r" (rand-int 1000000)))]
                               (fs/create-dirs home) (fs/create-dirs tmp) (fs/create-dirs run)
                               (setup home tmp)
                               (let [r (localllm-coder-clean-home! home tmp run)]
                                 [r (fs/exists? home) (fs/exists? tmp)])))]
                 (try [(case! (fn [h _] (spit (str (fs/path h "pr.md")) "# t\n")))
                       (case! (fn [_ _]))
                       (case! (fn [h _] (spit (str (fs/path h "x")) "y") (fs/create-link (fs/path h "pr.md") (fs/path h "x"))))
                       ;; 2026-12-07 codex review P0: the draft's body in TMP behind
                       ;; a symlink pr.md; neither HOME nor TMP is deleted.
                       (case! (fn [h t] (spit (str (fs/path t "draft")) "# t\n") (fs/create-sym-link (fs/path h "pr.md") (fs/path t "draft"))))]
                      (finally (fs/delete-tree d))))
               [[{:kept? true :home-kept? false} false false]
                [{:kept? false :home-kept? false} false false]
                [{:kept? false :home-kept? true} true true]
                [{:kept? false :home-kept? true} true true]]]
              ["coder keeps the PR draft in the run dir before HOME is deleted"
               (let [d (fs/create-temp-dir)
                     case! (fn [setup]
                             (let [home (fs/path d (str "h" (rand-int 1000000))) run (fs/path d (str "r" (rand-int 1000000)))]
                               (fs/create-dirs home) (fs/create-dirs run)
                               (setup home)
                               (let [r (localllm-coder-keep-pr-draft! home run)
                                     kept (fs/path run "pr-draft.md")]
                                 [r (when (fs/exists? kept {:nofollow-links true})
                                      (if (fs/sym-link? kept) :link (slurp (str kept))))])))]
                 [(case! #(spit (str (fs/path % "pr.md")) "# t\nbody\n"))
                  (case! (fn [_]))
                  (case! #(fs/create-sym-link (fs/path % "pr.md") (fs/path d "elsewhere")))
                  (case! #(do (spit (str (fs/path % "x")) "y") (fs/create-link (fs/path % "pr.md") (fs/path % "x"))))])
               [[true "# t\nbody\n"] [false nil] [false nil] [false nil]]]
              ;; spec 閉じ込め 7 (BOXP-1096 案 B'): the runner never reads model
              ;; bytes of unknown size. The patch is written by a bounded child
              ;; straight into the file; past the limit nothing is kept and the
              ;; worktree stays as the model left it.
              ["coder patch over the limit is refused and the worktree stays"
               (let [repo (str (fs/create-temp-dir))
                     git (fn [& args] @(p/process (into ["git" "-C" repo "-c" "user.email=t@example.invalid" "-c" "user.name=t"] args) {:out :string :err :string}))
                     _ (git "init" "-q")
                     _ (spit (str (fs/path repo "a.txt")) "a\n")
                     _ (git "add" "a.txt")
                     _ (git "commit" "-q" "-m" "init")
                     ws {:repo-worktrees [{:repo "t/r" :path repo}]}
                     bases (localllm-coder-base-shas ws)
                     _ (spit (str (fs/path repo "a.txt")) "b\n")
                     _ (spit (str (fs/path repo "big.txt")) (apply str (repeat 200000 "y\n")))
                     patch (str (fs/path (fs/create-temp-dir) "localllm-coder.patch"))
                     r (localllm-coder-diff! ws bases patch {:patch-max-bytes 65536 :commit-max-bytes 100000000 :list-max-bytes 4194304 :max-entries 100})]
                 ;; the child killed at the limit leaves no core dump in the worktree
                 [(:ok? r) (:category r) (fs/exists? patch) (:out (git "status" "--porcelain" "-uall")) (slurp (str (fs/path repo "a.txt")))])
               [false "patch-too-large" false " M a.txt\n?? big.txt\n" "b\n"]]
              ["coder patch within the limit: size known by stat, dirty from the change list"
               (let [repo (str (fs/create-temp-dir))
                     git (fn [& args] @(p/process (into ["git" "-C" repo "-c" "user.email=t@example.invalid" "-c" "user.name=t"] args) {:out :string :err :string}))
                     _ (git "init" "-q")
                     _ (spit (str (fs/path repo "a.txt")) "a\n")
                     _ (git "add" "a.txt")
                     _ (git "commit" "-q" "-m" "init")
                     clean-repo (str (fs/create-temp-dir))
                     _ @(p/process ["git" "-C" clean-repo "init" "-q"])
                     _ @(p/process ["git" "-C" clean-repo "-c" "user.email=t@example.invalid" "-c" "user.name=t" "commit" "-q" "--allow-empty" "-m" "init"])
                     ws {:repo-worktrees [{:repo "t/r" :path repo} {:repo "t/clean" :path clean-repo}]}
                     bases (localllm-coder-base-shas ws)
                     _ (spit (str (fs/path repo "a.txt")) "b\n")
                     patch (str (fs/path (fs/create-temp-dir) "localllm-coder.patch"))
                     r (localllm-coder-diff! ws bases patch)]
                 [(:ok? r) (= (:bytes r) (fs/size patch)) (mapv (juxt :repo :dirty?) (:diff-stat r))
                  (str/starts-with? (slurp patch) "# Repository: t/r\n")])
               [true true [["t/r" true] ["t/clean" false]] true]]
              ["coder change list: commit size and entry count are bounded"
               (let [repo (str (fs/create-temp-dir))
                     git (fn [& args] @(p/process (into ["git" "-C" repo "-c" "user.email=t@example.invalid" "-c" "user.name=t"] args) {:out :string :err :string}))
                     _ (git "init" "-q")
                     _ (spit (str (fs/path repo "a.txt")) "a\n")
                     _ (git "add" "a.txt")
                     _ (git "commit" "-q" "-m" "init")
                     ws {:repo-worktrees [{:repo "t/r" :path repo}]}
                     bases (localllm-coder-base-shas ws)
                     _ (spit (str (fs/path repo "u.bin")) (apply str (repeat 2000 "z")))
                     _ (doseq [i (range 5)] (spit (str (fs/path repo (str "f" i))) "f"))
                     run (fn [limits] (let [patch (str (fs/path (fs/create-temp-dir) "localllm-coder.patch"))
                                            r (localllm-coder-diff! ws bases patch (merge {:patch-max-bytes 1000000 :commit-max-bytes 4000000 :list-max-bytes 4194304 :max-entries 100} limits))]
                                        [(:category r) (fs/exists? patch)]))]
                 [(run {:commit-max-bytes 1000}) (run {:max-entries 3}) (run {:list-max-bytes 20}) (run {})])
               [["commit-too-large" false] ["commit-too-large" false] ["change-list-too-large" false] [nil true]]]
              ;; spec 閉じ込め 7 (2026-12-07 codex review P0, name decoding): a
              ;; name that is not valid UTF-8 cannot be measured (it decoded to a
              ;; replacement character and counted 0), so the bound is unknown and
              ;; nothing is added: no object, no patch, the file stays.
              ["coder change list refuses names it cannot decode and writes no objects"
               (let [repo (str (fs/create-temp-dir))
                     git (fn [& args] @(p/process (into ["git" "-C" repo "-c" "user.email=t@example.invalid" "-c" "user.name=t"] args) {:out :string :err :string}))
                     _ (git "init" "-q")
                     _ (spit (str (fs/path repo "a.txt")) "a\n")
                     _ (git "add" "a.txt")
                     _ (git "commit" "-q" "-m" "init")
                     ws {:repo-worktrees [{:repo "t/r" :path repo}]}
                     bases (localllm-coder-base-shas ws)
                     _ @(p/process ["sh" "-c" "head -c 300000 /dev/zero > \"$(printf 'bad\\377.bin')\""] {:dir repo})
                     objects (fn [] (count (filter #(fs/regular-file? %) (file-seq (io/file repo ".git" "objects")))))
                     before (objects)
                     patch (str (fs/path (fs/create-temp-dir) "localllm-coder.patch"))
                     r (localllm-coder-diff! ws bases patch {:patch-max-bytes 10000000 :commit-max-bytes 100000000 :list-max-bytes 4194304 :max-entries 100})]
                 [(:ok? r) (:category r) (fs/exists? patch) (= before (objects))
                  (str/trim (:out @(p/process ["sh" "-c" "find . -maxdepth 1 -type f -name 'bad*.bin' -size +200k | wc -l"] {:dir repo :out :string})))])
               [false "change-list-name-undecodable" false true "1"]]
              ["coder status entries: split as bytes, strict UTF-8, deletions marked"
               (let [b (fn [& parts] (byte-array (mapcat #(if (string? %) (seq (.getBytes ^String % "UTF-8")) [(unchecked-byte %)]) parts)))]
                 [(localllm-coder-status-entries (b "?? 日本.txt" 0 " D gone" 0))
                  (localllm-coder-status-entries (b "?? x" 0xff "y" 0))
                  (localllm-coder-status-entries (b "??x" 0))])
               [[{:xy "??" :name "日本.txt"} {:xy " D" :name "gone"}]
                {:error "change-list-name-undecodable"}
                {:error "change-list-malformed"}]]
              ;; spec 閉じ込め 7 (2026-12-07 codex review P0): the commit room counts
              ;; allocated blocks, not logical sizes, and nothing is added (no
              ;; object written) when it is over. 24 files of 5,000 bytes are
              ;; 120,000 bytes but take 2 blocks each plus the 256 fan-out dirs.
              ["coder change list counts allocated blocks and writes no objects when over"
               (let [repo (str (fs/create-temp-dir))
                     git (fn [& args] @(p/process (into ["git" "-C" repo "-c" "user.email=t@example.invalid" "-c" "user.name=t"] args) {:out :string :err :string}))
                     _ (git "init" "-q")
                     _ (spit (str (fs/path repo "a.txt")) "a\n")
                     _ (git "add" "a.txt")
                     _ (git "commit" "-q" "-m" "init")
                     ws {:repo-worktrees [{:repo "t/r" :path repo}]}
                     bases (localllm-coder-base-shas ws)
                     rnd (java.util.Random. 1)
                     _ (doseq [i (range 24)] (let [b (byte-array 5000)] (.nextBytes rnd b) (fs/write-bytes (fs/path repo (str "f" i)) b)))
                     objects (fn [] (:out (git "count-objects")))
                     before (objects)
                     block (localllm-coder-block-size repo)
                     patch (str (fs/path (fs/create-temp-dir) "localllm-coder.patch"))
                     r (localllm-coder-diff! ws bases patch {:patch-max-bytes 100000000 :commit-max-bytes 150000 :list-max-bytes 4194304 :max-entries 100})
                     ok (localllm-coder-change-list! repo (str patch ".l") {:list-max-bytes 4194304 :commit-max-bytes 100000000 :max-entries 100})]
                 ;; + one tree block per entry and depth, + the index copy
                 ;; and rewrite: 2 x blocks(index size + 160 x entries).
                 [(:category r) (fs/exists? patch) (= before (objects))
                  (= (:bytes ok) (+ (* block (+ 256 (* 24 (quot (+ 5000 5 64 block -1) block)) 24))
                                    (* 2 block (quot (+ (fs/size (fs/path repo ".git" "index")) (* 160 24) block -1) block))))])
               ["commit-too-large" false true true]]
              ;; 2026-12-07 codex review P0: the commit room is one budget for the
              ;; whole run. Two repos that each fit but together do not: the second
              ;; is refused before its `git add` writes any object.
              ["coder commit room is shared by every repo of the run"
               (let [mk (fn [seed]
                          (let [repo (str (fs/create-temp-dir))
                                git (fn [& args] @(p/process (into ["git" "-C" repo "-c" "user.email=t@example.invalid" "-c" "user.name=t"] args) {:out :string :err :string}))
                                rnd (java.util.Random. seed)]
                            (git "init" "-q") (spit (str (fs/path repo "a.txt")) "a\n") (git "add" "a.txt") (git "commit" "-q" "-m" "init")
                            [repo git rnd]))
                     [r1 _ rnd1] (mk 1) [r2 git2 rnd2] (mk 2)
                     ws {:repo-worktrees [{:repo "t/r1" :path r1} {:repo "t/r2" :path r2}]}
                     bases (localllm-coder-base-shas ws)
                     _ (doseq [[r rnd] [[r1 rnd1] [r2 rnd2]] i (range 10)]
                         (let [b (byte-array 5000)] (.nextBytes rnd b) (fs/write-bytes (fs/path r (str "f" i)) b)))
                     one (:bytes (localllm-coder-change-list! r1 (str (fs/path (fs/create-temp-dir) "l")) {:list-max-bytes 4194304 :commit-max-bytes 100000000 :max-entries 100}))
                     before (:out (git2 "count-objects"))
                     patch (str (fs/path (fs/create-temp-dir) "localllm-coder.patch"))
                     limits {:patch-max-bytes 100000000 :list-max-bytes 4194304 :max-entries 100}
                     over (localllm-coder-diff! ws bases patch (assoc limits :commit-max-bytes (quot (* 3 one) 2)))
                     after (:out (git2 "count-objects"))
                     fits (localllm-coder-diff! ws bases (str patch "2") (assoc limits :commit-max-bytes (* 3 one)))]
                 [(:category over) (:repo over) (fs/exists? patch) (= before after) (:ok? fits)])
               ["commit-too-large" "t/r2" false true true]]
              ["coder previous patch over the limit is not read"
               (let [d (fs/create-temp-dir) patch (str (fs/path d "localllm-coder.patch"))
                     _ (with-open [f (java.io.RandomAccessFile. patch "rw")] (.setLength f 3221225472))
                     r (try (localllm-coder-restore! {:repo-worktrees [{:repo "t/r" :path (str d)}]} {:run-id "r1" :path patch})
                            (catch Throwable e {:threw (.getName (class e))}))]
                 (try (select-keys r [:ok? :category]) (finally (fs/delete-tree d))))
               {:ok? false :category "previous-patch-too-large"}]
              ["coder restore without previous patch" (localllm-coder-restore! {:repo-worktrees []} nil) {:ok? true}]
              ["coder env allowlist" (localllm-coder-base-env {"PATH" "/usr/bin" "GH_TOKEN" "x" "AWS_PROFILE" "p" "KUBECONFIG" "k" "HOME" "/home/boxp" "ANTHROPIC_API_KEY" "a"} "/run/h")
               {"PATH" "/usr/bin" "HOME" "/run/h" "PI_OFFLINE" "1" "CODEX_HOME" "/run/h/.codex" "CLAUDE_CONFIG_DIR" "/run/h/.claude"}]
              ["coder events" (localllm-coder-events [(json/generate-string {:type "message_end" :message {:role "assistant" :model "m" :provider "llama.cpp" :content [{:type "text" :text "hello"}]}})
                                                        (json/generate-string {:type "message_end" :message {:role "assistant" :model "other" :content [{:type "text" :text "last"}]}})])
               {:models-seen ["m" "other"] :last-message "last"}]] )]
      (if (= actual expected) (println (str "PASS: " label))
          (do (println (str "FAIL: " label " got " (pr-str actual))) (swap! failures conj label))))
    ;; BOXP-408: only the Claude and Codex CLI workers run under the TODO contract.
    (doseq [[agent expected] {"claude-opus" true "codex" true "codex-sol" true "localllm" false "localllm-coder" false}]
      (if (= expected (todo-contract-agent? agent))
        (println (str "PASS: todo contract " agent))
        (do (println (str "FAIL: todo contract " agent)) (swap! failures conj (str "todo contract " agent)))))
    ;; BOXP-277: localllm maps to :docs-edit; BOXP-290: Backlog gets the runner-side groom.
    (doseq [[status expected] {"backlog" :docs-groom "ready" :docs-edit "in-progress" :docs-edit
                               "review" :docs-edit "blocked" :docs-edit "done" nil}]
      (let [actual (candidate-action {:lane (status->lane status) :status status} "localllm")]
        (if (= expected actual)
          (println (str "PASS: localllm " status " -> " (pr-str actual)))
          (do (println (str "FAIL: localllm " status " expected " (pr-str expected) " got " (pr-str actual)))
              (swap! failures conj (str "localllm candidate " status))))))
    (doseq [assignee ["localllm-high" "local-llm" "gemma4"]]
      (if (not (supported-assignee? assignee))
        (println (str "PASS: unsupported localllm alias ignored: " assignee))
        (do (println (str "FAIL: localllm alias was supported: " assignee))
            (swap! failures conj assignee))))
    (if @localllm-docs-module-loaded?
      (let [vault (str (fs/create-temp-dir))
            resolve-path (resolve 'localllm-docs/resolve-vault-path)
            roots ["Projects/task-board-localllm-docs/pilot"]]
        (fs/create-dirs (fs/path vault "Projects/task-board-localllm-docs/pilot"))
        (fs/create-dirs (fs/path vault "Secret"))
        (spit (str (fs/path vault "Secret/s.md")) "x")
        (spit (str (fs/path vault "Projects/task-board-localllm-docs/pilot/ok.md")) "---\na: b\n---\n\n# t\n\n## s\n\nbody\n")
        (fs/create-sym-link (fs/path vault "Projects/task-board-localllm-docs/pilot/link.md") (fs/path vault "Secret/s.md"))
        (doseq [[rel expected] [["Projects/task-board-localllm-docs/pilot/ok.md" true]
                                ["Projects/task-board-localllm-docs/pilot/new.md" true]
                                ["Projects/task-board-localllm-docs/pilot/link.md" false]
                                ["Projects/task-board-localllm-docs/pilot/../../x.md" false]
                                ["Secret/s.md" false]
                                ["/etc/passwd" false]
                                ["Projects/task-board-localllm-docs/pilot/x.txt" false]]]
          (let [actual (boolean (:ok? (resolve-path vault rel roots)))]
            (if (= expected actual)
              (println (str "PASS: localllm path " rel " -> " actual))
              (do (println (str "FAIL: localllm path " rel " expected " expected " got " actual))
                  (swap! failures conj (str "localllm path " rel))))))
        (let [apply-doc (resolve 'localllm-docs/apply-changes-to-document)
              original (slurp (str (fs/path vault "Projects/task-board-localllm-docs/pilot/ok.md")))]
          (doseq [[label changes expected] [["frontmatter protected" [{:op "replace-text" :heading "" :old_text "a: b" :new_text "a: c"}] false]
                                            ["section replace" [{:op "replace-section" :heading "## s" :old_text "" :new_text "new"}] true]
                                            ["unknown heading" [{:op "replace-section" :heading "## zz" :old_text "" :new_text "new"}] false]
                                            ["unbalanced fence" [{:op "append-section" :heading "## c" :old_text "" :new_text "```\nx"}] false]]]
            (let [actual (boolean (:ok? (apply-doc original changes true)))]
              (if (= expected actual)
                (println (str "PASS: localllm executor " label))
                (do (println (str "FAIL: localllm executor " label " expected " expected " got " actual))
                    (swap! failures conj (str "localllm executor " label))))))))
      (do (println "FAIL: localllm docs module could not be loaded")
          (swap! failures conj "localllm module")))

    ;; BOXP-296: ticket writes are atomic (no truncated file is ever visible)
    ;; and a localllm run reads text + frontmatter from one locked read.
    (let [tmp (fs/create-temp-dir)
          ticket-dir (fs/path tmp "Tickets")
          _ (fs/create-dirs ticket-dir)
          ticket-file (fs/path ticket-dir "BOXP-296.md")
          lines ["---" "id: BOXP-296" "status: ready" "assignee: localllm" "docs-mode: amend"
                 "docs-target: ひとはこさんバース/世界観設定/検証.md" "docs-plan: 20261025T071453Z-06df4146-50be-492a-86fb-79d05f2a7e2d"
                 "---" "" "# BOXP-296: t" "" "## Notes" "" "- n"]]
      (try
        (write-lines! ticket-file lines)
        (write-lines! ticket-file (conj lines "- n2"))
        (let [leftovers (filter #(str/ends-with? (fs/file-name %) ".tmp") (fs/list-dir ticket-dir))
              content (slurp (str ticket-file))
              {:keys [text frontmatter]} (with-redefs [ticket-path (fn [_] ticket-file)] (read-ticket "BOXP-296"))]
          (if (and (empty? leftovers)
                   (= content (str (str/join "\n" (conj lines "- n2")) "\n"))
                   (= text content)
                   (= "amend" (:docs-mode frontmatter))
                   (= "ひとはこさんバース/世界観設定/検証.md" (:docs-target frontmatter))
                   (= "20261025T071453Z-06df4146-50be-492a-86fb-79d05f2a7e2d" (:docs-plan frontmatter))
                   (= frontmatter (frontmatter-map (vec (str/split-lines text)))))
            (println "PASS: write-lines! replaces atomically and read-ticket derives frontmatter from the same text")
            (do (println (str "FAIL: atomic write / read-ticket leftovers=" (count leftovers) " fm=" frontmatter))
                (swap! failures conj "atomic write / read-ticket"))))
        (finally (fs/delete-tree tmp))))

    ;; BOXP-369: a heartbeat rewrite truncates the lock file before writing it
    ;; back (under the ticket guard).  A reservation check that lands in that
    ;; window must still see the run as live, otherwise another ticket on the
    ;; same PR could start while the budget has one failure left.
    (let [tmp (str (fs/create-temp-dir))]
      (try
        (with-redefs [root (constantly tmp)]
          (let [ticket "TEST-RESERVE"
                path (lock-path ticket)
                lock {:ticket ticket :run-id "r-1" :heartbeat-at (now-str)}
                _ (write-edn-file! path lock)
                in-window (promise)
                writer (future
                         (with-ticket-lock-guard
                          ticket
                          (fn []
                            (spit (str path) "")
                            (deliver in-window true)
                            (Thread/sleep 300)
                            (write-edn-file! path (assoc lock :heartbeat-at (now-str))))))
                _ @in-window
                during-rewrite (gate-budget-reservation-live? {:ticket ticket :run-id "r-1"})
                _ @writer
                ;; An existing but empty lock (no writer) still fails closed.
                _ (spit (str path) "")
                empty-lock (gate-budget-reservation-live? {:ticket ticket :run-id "r-1"})
                _ (fs/delete path)
                no-lock (gate-budget-reservation-live? {:ticket ticket :run-id "r-1"})
                _ (write-edn-file! path (assoc lock :run-id "r-2"))
                other-run (gate-budget-reservation-live? {:ticket ticket :run-id "r-1"})]
            (if (and during-rewrite empty-lock (not no-lock) (not other-run))
              (println "PASS: gate budget reservation stays live while its lock is being rewritten")
              (do (println (str "FAIL: gate budget reservation liveness during=" during-rewrite
                                " empty=" empty-lock " none=" no-lock " other=" other-run))
                  (swap! failures conj "gate budget reservation liveness")))))
        (finally (fs/delete-tree tmp))))

    (if (seq @failures)
      (do (println (str "FAILED: " (count @failures) " test(s) failed")) (System/exit 1))
      (println "All tests passed."))))

(defn drain-in-flight! []
  (doseq [[ticket-id f] @in-flight-futures]
    (try @f
         (catch Exception e
           (log! (str "error completing " ticket-id ": " (.getMessage e))))))
  (reset! in-flight-futures {}))

;; 段 2a: the home apply port (home_apply.bb). Writes go through the
;; runner's locks in the order of move-card!: ticket mutex, board mutex, vault
;; writer lock, ticket file lock. Closed unless both settings exist.
(def home-apply-module-path (str (fs/path (fs/parent (fs/canonicalize runner-entry-file)) "home_apply.bb")))
(def home-apply-loaded?
  (delay (try (load-file home-apply-module-path) true
              (catch Throwable e (log! (str "home apply module unavailable: " (.getMessage e))) false))))

(defn- with-ticket-file-lock [ticket-id f]
  (if ticket-id
    (do @todo-module-loaded?
        ((or (resolve 'task-board-todos/with-lock) (fn [_ f] (f))) (ticket-path ticket-id) f))
    (f)))

(defn- review-no-links? [root path]
  (and (.startsWith path root)
       (loop [p root parts (seq (iterator-seq (.iterator (.relativize root path))))]
         (if-let [part (first parts)]
           (let [child (.resolve p part)]
             (and (not (java.nio.file.Files/isSymbolicLink child))
                  (recur child (next parts))))
           true))))

(defn- apply-review! [source adding? sha f]
  ;; Only the derived Reviews note is ever replaced. Stay within the notes reader's limit.
  (let [root (.toAbsolutePath (.normalize (fs/path (vault))))
        original (.normalize (.resolve root source))
        target (.normalize (.resolve root (str "Reviews/" source ".review.md")))
        limit (* 2 1024 1024)]
    (cond
      (not (and (review-no-links? root original) (review-no-links? root target)))
      {:result :rejected :reason "bad_path"}
      (not (fs/regular-file? original)) {:result :rejected :reason "no_source"}
      (and sha (not= sha (salvage-sha256 original))) {:result :conflict :reason "note_changed"}
      (and (not adding?) ((resolve 'home-apply/conflict-copy?) target))
      @(resolve 'home-apply/conflict-copy-held)
      (and (fs/exists? target) (or (not (fs/regular-file? target)) (> (fs/size target) limit)))
      {:result :held :reason "invalid_review"}
      :else
      (let [lines (when (fs/exists? target) (vec (read-lines target)))]
        (if (and lines (not= "# コメント（kohako-review/v1）" (first lines)))
          {:result :held :reason "invalid_review"}
          (let [out (f (or lines []))
                next-lines (:lines out)]
            (cond
              (not next-lines) out
              (> (alength (.getBytes (str (str/join "\n" next-lines) "\n") "UTF-8")) limit)
              {:result :held :reason "review_too_large"}
              :else (do (write-lines! target next-lines) (dissoc out :lines)))))))))

(defn home-apply-env [token ledger-path]
  {:token token
   :ledger-path ledger-path
   :review! (fn [source adding? sha f]
              (binding [*fail-throws?* true]
                (with-vault-writer-lock
                  (fn [] (apply-review! source adding? sha f)))))
   :reorder! (fn [ticket-id f]
               (binding [*fail-throws?* true]
               (locking (if ticket-id (ticket-mutex ticket-id) board-mutex)
                 (locking board-mutex
                   (with-vault-writer-lock
                    (fn []
                      (with-ticket-file-lock
                       ticket-id
                       (fn []
                         (let [path (board-path)
                               out (if ((resolve 'home-apply/conflict-copy?) path)
                                     @(resolve 'home-apply/conflict-copy-held)
                                     (f (vec (read-lines path))))]
                           (when (= :applied (:result out))
                             (write-lines! path (:lines out)))
                           (dissoc out :lines))))))))))
   ;; 段 2b-1: title / priority. The ticket is written before the board; a retry of
   ;; the same op id finds the op mark in Notes and writes only the board.
   :edit! (fn [ticket-id f]
            (binding [*fail-throws?* true]
              (locking (ticket-mutex ticket-id)
                (locking board-mutex
                  (with-vault-writer-lock
                   (fn []
                     (with-ticket-file-lock
                      ticket-id
                      (fn []
                        (let [bpath (board-path)
                              tpath (ticket-path ticket-id)
                              copy? (resolve 'home-apply/conflict-copy?)]
                          (cond
                            (or (copy? bpath) (copy? tpath)) @(resolve 'home-apply/conflict-copy-held)
                            (not (fs/exists? tpath)) {:result :rejected :reason "no_ticket"}
                            :else
                            (let [out (f {:board (vec (read-lines bpath))
                                          :ticket (vec (read-lines tpath))
                                          :date (today)})]
                              (when (= :applied (:result out))
                                (when (:ticket out) (write-lines! tpath (:ticket out)))
                                (when (:board out) (write-lines! bpath (:board out))))
                              (dissoc out :board :ticket))))))))))))
   ;; 段 2b-3a: move. The same locks and checks as edit; the function gets a new rev and
   ;; whether the ticket run lock exists. Ticket first, then board; a retry of the same op
   ;; id finds the op mark in Notes and writes only the board. The ticket guard (the one
   ;; acquire-lock! creates the run lock under, e.g. for the resume check) is held from the
   ;; run-lock read to the last write, outermost per the lock layers (guard -> mutexes ->
   ;; vault writer), so no run lock can appear between the read and the write.
   :move! (fn [ticket-id f]
            (binding [*fail-throws?* true]
             (with-ticket-lock-guard
              ticket-id
              (fn []
              (locking (ticket-mutex ticket-id)
                (locking board-mutex
                  (with-vault-writer-lock
                   (fn []
                     (with-ticket-file-lock
                      ticket-id
                      (fn []
                        (let [bpath (board-path)
                              tpath (ticket-path ticket-id)
                              copy? (resolve 'home-apply/conflict-copy?)]
                          (cond
                            (or (copy? bpath) (copy? tpath)) @(resolve 'home-apply/conflict-copy-held)
                            (not (fs/exists? tpath)) {:result :rejected :reason "no_ticket"}
                            :else
                            (let [out (f {:board (vec (read-lines bpath))
                                          :ticket (vec (read-lines tpath))
                                          :date (today) :rev (new-rev)
                                          :running? (fs/exists? (lock-path ticket-id))})]
                              (when (= :applied (:result out))
                                (when (:ticket out) (write-lines! tpath (:ticket out)))
                                (when (:board out) (write-lines! bpath (:board out))))
                              (dissoc out :board :ticket))))))))))))))
   ;; 段 2b-2b: create. Board mutex, vault writer lock, then the board file lock the helper's
   ;; with-board-lock takes (task_board_todos with-lock), so a helper `create` in this pod
   ;; numbers after us. The ticket file is created only when absent (never overwritten).
   :create! (fn [op-id f]
              (binding [*fail-throws?* true]
                (locking board-mutex
                  (with-vault-writer-lock
                   (fn []
                     @todo-module-loaded?
                     ((or (resolve 'task-board-todos/with-lock) (fn [_ f] (f)))
                      (board-path)
                      (fn []
                        (let [bpath (board-path)
                              tdir (fs/path (vault) "Tickets")]
                          (if ((resolve 'home-apply/conflict-copy?) bpath)
                            @(resolve 'home-apply/conflict-copy-held)
                            (let [files (when (fs/directory? tdir)
                                          (filter #(re-matches #"BOXP-\d+\.md" (str (fs/file-name %))) (fs/list-dir tdir)))
                                  mark (str ": " ((resolve 'home-apply/create-mark) op-id))
                                  marked (some (fn [p]
                                                 (let [ls (read-lines p)]
                                                   (when (some #(and (str/starts-with? % "- ") (str/ends-with? % mark)) ls)
                                                     {:id (str/replace (str (fs/file-name p)) #"\.md$" "")
                                                      :rev (some #(second (re-matches #"board_rev:\s*(\S+)\s*" %)) ls)})))
                                               files)
                                  out (f {:board (vec (read-lines bpath))
                                          :ticket-numbers (set (keep #(some-> (re-find #"\d+" (str (fs/file-name %))) parse-long) files))
                                          :marked marked :date (today) :rev (new-rev)})]
                              (if-not (= :applied (:result out))
                                (dissoc out :board :new-ticket)
                                (let [created? (or (nil? (:new-ticket out))
                                                   (let [target (fs/path tdir (str (:ticket out) ".md"))
                                                         tmp (fs/path tdir (str "." (:ticket out) ".md." (random-uuid) ".tmp"))]
                                                     (spit (str tmp) (str (str/join "\n" (:new-ticket out)) "\n"))
                                                     (try (java.nio.file.Files/createLink target tmp) true
                                                          (catch java.nio.file.FileAlreadyExistsException _ false)
                                                          (finally (fs/delete-if-exists tmp)))))]
                                  (if-not created?
                                    {:result :conflict :reason "id_taken"}
                                    (do (when (:board out) (write-lines! bpath (:board out)))
                                        (dissoc out :board :new-ticket)))))))))))))))
   :note! (fn [ticket-id text]
            (binding [*fail-throws?* true]
              ;; A note is never held by an Obsidian Sync conflict copy: held would leave the
              ;; text only in the browser. Appending one bullet does not touch the copy.
              (if-not (fs/exists? (ticket-path ticket-id))
                {:result :rejected :reason "no_ticket"}
                (do (append-note-once! ticket-id (str/join " " (take 2 (str/split text #" "))) text)
                    {:result :applied}))))})

(defn maybe-start-home-apply!
  ([] (maybe-start-home-apply! (into {} (System/getenv))))
  ([env-map]
  (when-let [cfg (and (get env-map "CODEX_TASK_BOARD_HOME_APPLY_PORT")
                      @home-apply-loaded?
                      ((resolve 'home-apply/settings) env-map))]
    ;; A bind failure (port in use etc.) only leaves the apply port closed;
    ;; the runner's poll loop must still start.
    (try
      ((resolve 'home-apply/start!) cfg (home-apply-env (:token cfg) (str (fs/path (root) "home-apply" "ops.jsonl"))))
      (log! (str "home apply port listening on " (:port cfg)))
      (catch Throwable e
        (log! (str "home apply port not started: " (.getMessage e))))))))

;; Only dispatch when executed as a script (`bb task_board_runner.bb ...`), so that
;; tests can `load-file` this file to exercise pure functions without side effects.
(when (= *file* (System/getProperty "babashka.file"))
(case (or (first *command-line-args*) "tick")
  "tick" (let [args (vec (rest *command-line-args*))]
           (when-not (contains? #{0 2} (count args)) (usage))
           (when (= 2 (count args))
             (when-not (= "--ticket" (first args)) (usage))
             (reset! only-ticket (second args)))
           (reset! quota-reprobe-sync? true)
           (recover-locks!) (tick!) (drain-in-flight!) (sync-all!)
           ;; One-shot ticks also refresh metrics.prom (loop! does it per poll),
           ;; waiting for the SLI refresh because the process exits next.
           (maybe-write-ai-ops-metrics! true))
  ;; BOXP-306: the operator accept / rollback commands are retired. Both print
  ;; the notice and exit without touching any file (a copied command from an
  ;; old Notes line must not restore or rewrite a note by surprise).
  ("localllm-rollback" "localllm-accept")
  (do (binding [*out* *err*]
        (println (str "error: " (first *command-line-args*) " は廃止されました (BOXP-306)。localllm の変更は対象ノートへ直接反映され、専用の採用 / 取消操作はありません。"
                      "戻す場合は Obsidian の履歴機能を使ってください。ファイルは変更していません。")))
      (System/exit 2))
  ;; BOXP-306: one-off migration of notes written before the change (legacy
  ;; span markers / `localllm-unreviewed` marks removed, current text kept).
  ;; Dry-run unless `--apply`; same write lock as the localllm commits.
  "localllm-migrate-markers" (let [args (vec (rest *command-line-args*))]
                               (when-not (contains? #{[] ["--apply"]} args) (usage))
                               (if @localllm-docs-module-loaded?
                                 (let [r ((resolve 'localllm-docs/migrate-markers!) (vault)
                                          {:apply? (= ["--apply"] args)
                                           :lock-path (str (fs/path (root) "locks" "localllm-docs-write.lock"))})]
                                   (println (pr-str (dissoc r :results)))
                                   (doseq [x (:results r)] (println (pr-str x)))
                                   (when (some #(= :skipped (:status %)) (:results r)) (System/exit 3)))
                                 (fail "localllm_docs.bb could not be loaded")))
  "loop" (do (maybe-start-home-apply!) (loop!))
  "sync" (do (ensure-root!) (sync-all!))
  "prepare-shutdown" (prepare-shutdown!)
  "recover" (recover-locks!)
  "prune-workspaces" (let [args (rest *command-line-args*)]
                       (when-not (contains? #{[] ["--dry-run"]} (vec args))
                         (usage))
                       (prune-workspaces! {:dry-run? (= ["--dry-run"] (vec args))}))
  "reclaim-generated" (let [args (vec (rest *command-line-args*))]
                        (when-not (contains? #{[] ["--dry-run"]} args) (usage))
                        (reclaim-generated-outputs! {:dry-run? (= ["--dry-run"] args)}))
  "criteria-trial-report" (do (when (seq (rest *command-line-args*)) (usage)) (print-criteria-trial-report!))
  "workspace-metrics" (let [args (vec (rest *command-line-args*))
                            hours (if (empty? args) 48
                                    (when (and (= 2 (count args)) (= "--since-hours" (first args)))
                                      (try (Long/parseLong (second args)) (catch Exception _ nil))))]
                        (when-not (and hours (pos? hours)) (usage))
                        (print-workspace-metrics! hours))
  "gate-budget-status" (let [[ticket-id] (rest *command-line-args*)]
                         (when-not (and ticket-id (re-matches #"[A-Z]+-\d+" ticket-id)) (usage))
                         (let [budget (read-gate-failure-budget)
                               pr-ids (distinct (concat (gate-budget-scope-prs budget ticket-id)
                                                        (->> (vals (:failures budget))
                                                             (filter #(= ticket-id (:ticket %))) (keep :pr))))]
                           (prn {:ticket ticket-id
                                 :statuses (into [(gate-budget-status budget :ticket ticket-id)]
                                                 (map #(gate-budget-status budget :pr %) pr-ids))
                                 :failures (->> (vals (:failures budget))
                                                (filter #(= ticket-id (:ticket %)))
                                                (sort-by :recorded-at)
                                                vec)})))
  "gate-budget-exclude-pr" (let [args (vec (rest *command-line-args*))
                                 [ticket-id target] args
                                 by (arg-value args "--by")
                                 pr (when (and target (re-matches #"[^/\s]+/[^/\s#]+#\d+" target))
                                      (canonical-pr-id (str "github.com/" (str/replace target #"#" "/pull/"))))]
                             (when-not (and (= 4 (count args)) (= "--by" (nth args 2))
                                            ticket-id (re-matches #"[A-Z]+-\d+" ticket-id)
                                            pr (not (str/blank? by))) (usage))
                             (prn (gate-budget-exclude-pr! ticket-id pr by)))
  ;; BOXP-369: explicit Owner resume.  Not called by the runner itself.
  "gate-budget-grant" (let [args (vec (rest *command-line-args*))
                            target (first args)
                            amount (some-> (arg-value args "--amount") parse-long)
                            by (arg-value args "--by")
                            [scope key] (cond
                                          (and target (re-matches #"[A-Z]+-\d+" target)) [:ticket target]
                                          (and target (re-matches #"[^/\s]+/[^/\s#]+#\d+" target))
                                          [:pr (canonical-pr-id (str "github.com/" (str/replace target #"#" "/pull/")))]
                                          :else nil)]
                        (when-not (and scope key amount (pos? amount) (not (str/blank? by))) (usage))
                        (prn (gate-budget-grant! scope key amount by)))
  ;; BOXP-883: Owner entries of the Waiting lane (spec R7).
  "wait-list" (do (when (seq (rest *command-line-args*)) (usage))
                  (prn (into {} (filter (comp wait-record? val)) (with-recheck-lock read-rechecks))))
  "wait-audit" (do (when (seq (rest *command-line-args*)) (usage)) (prn (wait-audit)))
  "wait-reserve" (let [args (vec (rest *command-line-args*)) ticket (first args)
                       flags (set (take-nth 2 (rest args)))
                       opts {:until (arg-value args "--until") :for (arg-value args "--for")
                             :deadline (arg-value args "--deadline")
                             :assignee (arg-value args "--assignee") :by (arg-value args "--by")}]
                   (when-not (and (re-matches #"BOXP-\d+" (or ticket "")) (odd? (count args))
                                  (every? #{"--until" "--for" "--deadline" "--assignee" "--by"} flags)
                                  (= (count flags) (quot (count args) 2))
                                  (or (:until opts) (:for opts))
                                  (every? #(not (str/blank? %)) [(:assignee opts) (:by opts)])) (usage))
                   (try (prn (wait-reserve! ticket opts))
                        (catch clojure.lang.ExceptionInfo e
                          (if (= :wait-refused (:type (ex-data e))) (fail (.getMessage e)) (throw e)))))
  "wait-cancel" (let [args (vec (rest *command-line-args*)) ticket (first args)
                      by (arg-value args "--by") to (or (arg-value args "--to") "blocked")]
                  (when-not (and (re-matches #"BOXP-\d+" (or ticket "")) (contains? #{3 5} (count args))
                                 (every? #{"--by" "--to"} (take-nth 2 (rest args)))
                                 (not (str/blank? by)) (contains? #{"blocked" "ready"} to)) (usage))
                  (try (prn (wait-cancel! ticket by to))
                       (catch clojure.lang.ExceptionInfo e
                         (if (= :wait-refused (:type (ex-data e))) (fail (.getMessage e)) (throw e)))))
  ;; BOXP-883 S4: legacy reservations of Blocked tickets to Waiting (dry-run unless --apply).
  "waiting-migrate" (let [args (vec (rest *command-line-args*))
                          tickets (not-empty (set (keep-indexed (fn [i a] (when (= "--ticket" (get args (dec i))) a)) args)))
                          limit (some-> (arg-value args "--limit") parse-long)
                          known (fn [i a] (or (#{"--apply" "--revert"} a)
                                              (and (#{"--ticket" "--limit"} a) (< (inc i) (count args)))
                                              (#{"--ticket" "--limit"} (get args (dec i)))))]
                      (when-not (and (every? true? (map-indexed (fn [i a] (boolean (known i a))) args))
                                     (every? #(re-matches #"BOXP-\d+" %) (or tickets []))
                                     (or (nil? (arg-value args "--limit")) (and limit (pos? limit)))
                                     (not (and limit (some #{"--revert"} args)))) (usage))
                      (try (prn (waiting-migrate! {:apply? (boolean (some #{"--apply"} args)) :revert? (boolean (some #{"--revert"} args))
                                                   :tickets tickets :limit limit}))
                           (catch clojure.lang.ExceptionInfo e
                             (if (= :wait-refused (:type (ex-data e))) (fail (.getMessage e)) (throw e)))))
  "recheck-list" (do (when (seq (rest *command-line-args*)) (usage)) (prn (with-recheck-lock read-rechecks)))
  "recheck-audit" (do (when (seq (rest *command-line-args*)) (usage)) (prn (recheck-audit)))
  "recheck-reserve" (let [args (vec (rest *command-line-args*)) ticket (first args)
                            at (arg-value args "--at") assignee (arg-value args "--assignee") by (arg-value args "--by")]
                        (when-not (and (= 7 (count args)) (re-matches #"BOXP-\d+" (or ticket ""))
                                       (every? #(not (str/blank? %)) [at assignee by])
                                       (= #{"--at" "--assignee" "--by"} (set (take-nth 2 (rest args))))) (usage))
                        (prn (recheck-reserve! ticket at assignee by)))
  "recheck-cancel" (let [[ticket flag by :as args] (vec (rest *command-line-args*))]
                       (when-not (and (= 3 (count args)) (re-matches #"BOXP-\d+" (or ticket "")) (= flag "--by") (not (str/blank? by))) (usage))
                       (prn (recheck-cancel! ticket by)))
  ;; BOXP-708: Owner entry to re-observe a held route now. Skips the backoff,
  ;; the attempt budget and the reset margin; still needs a hold, a 60s gap and
  ;; no probe in flight. Never starts a run.
  "quota-reprobe" (let [[route & more] (rest *command-line-args*)]
                    (when-not (and (claude-assignee? route) (empty? more)) (usage))
                    (let [status (provider-quota-status route)
                          out (when status (quota-reprobe! route status true))]
                      (println (str "quota-reprobe route=" route
                                    " before=" (some-> status :decision name)
                                    " decision=" (some-> out :decision name)
                                    " reason=" (some-> out :reason name)
                                    (when (:result out) (str " result=" (:result out) " attempt=" (:attempts out)))
                                    (when (:after out) (str " after=" (name (:after out))))
                                    (when-not out " (quota state unreadable)")))
                      (System/exit (if (:result out) 0 1))))
  "test" (run-tests!)
  (usage)))
