#!/usr/bin/env bb
;; BOXP-923: partial reclaim trial (K1 tracked files, K2 clones). Expected
;; results come from Projects/codex-workspace-cleanup/spec (section 2).
(require '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.string :as str]
         '[clojure.edn :as edn] '[clojure.test :refer [deftest is run-tests testing]])

(def runner (str (fs/absolutize "docker/codex-workspace/task-board/task_board_runner.bb")))
(load-file runner)
(def real-git (str (fs/which "git")))

(defn sh [dir & args]
  (let [r @(p/process args {:dir (str dir) :out :string :err :string
                            :extra-env {"GIT_AUTHOR_NAME" "t" "GIT_AUTHOR_EMAIL" "t@example.com" "GIT_COMMITTER_NAME" "t" "GIT_COMMITTER_EMAIL" "t@example.com"
                                        "GIT_CONFIG_GLOBAL" "/dev/null"}})]
    (when-not (zero? (:exit r)) (throw (ex-info (str args (:err r)) r)))
    (str/trim (:out r))))

(defn hours-ago [h suffix]
  (str (.format (.withZone (java.time.format.DateTimeFormatter/ofPattern "yyyyMMdd'T'HHmmss'Z'") java.time.ZoneOffset/UTC)
                (.minusSeconds (java.time.Instant/now) (* 3600 h)))
       "-" suffix "-0000-0000-0000-000000000000"))

(def new-1 (hours-ago 1 "aaaaaaa1"))
(def new-2 (hours-ago 2 "aaaaaaa2"))
(def old (hours-ago 100 "bbbbbbbb"))

(defn script! [path body] (spit (str path) body) (fs/set-posix-file-permissions path "rwxr-xr-x"))

(defn fixture []
  (let [tmp (fs/real-path (fs/create-temp-dir))
        origin (fs/path tmp "origin.git") seed (fs/path tmp "seed") bin (fs/path tmp "bin") state (fs/path tmp "state") vault (fs/path tmp "vault")]
    (doseq [d [bin (fs/path state "locks") (fs/path vault "Tickets") (fs/path vault "Boards") (fs/path tmp "proc" "100")]] (fs/create-dirs d))
    (fs/create-sym-link (fs/path tmp "proc" "100" "cwd") "/")
    (spit (str (fs/path tmp "mountinfo")) "22 1 0:21 / / rw - ext4 /dev/root rw\n")
    (sh tmp "git" "init" "-q" "--bare" "-b" "main" (str origin))
    (sh tmp "git" "init" "-q" "-b" "main" (str seed))
    (spit (str (fs/path seed "a.txt")) "alpha\n") (spit (str (fs/path seed "b.txt")) "beta\n")
    (spit (str (fs/path seed "crlf.txt")) "x\n") (spit (str (fs/path seed ".gitattributes")) "crlf.txt text eol=crlf\n")
    (spit (str (fs/path seed ".gitignore")) "secret.env\nnode_modules/\n")
    (spit (str (fs/path seed "run.sh")) "#!/bin/sh\n") (fs/set-posix-file-permissions (fs/path seed "run.sh") "rwxr-xr-x")
    (sh seed "git" "add" ".") (sh seed "git" "commit" "-qm" "seed") (sh seed "git" "push" "-q" (str origin) "main")
    ;; Branch plain: no line-ending attributes, so a clean clone of it can be K2.
    (sh seed "git" "checkout" "-qb" "plain") (sh seed "git" "rm" "-q" "crlf.txt" ".gitattributes") (sh seed "git" "commit" "-qm" "plain")
    (sh seed "git" "push" "-q" (str origin) "plain")
    ;; GitHub: ls-remote answers from the bare repository, gh knows its commits.
    (script! (fs/path bin "git") (str "#!/bin/sh\ncase \" $* \" in *' ls-remote origin '*) echo 'ls-remote read the clone config' >&2; exit 2 ;; *' ls-remote https://github.com/boxp/example.git '*) [ \"$PWD\" = / ] || exit 3; exec " real-git " ls-remote " origin " ;; esac\nexec " real-git " \"$@\"\n"))
    (script! (fs/path bin "gh") (str "#!/bin/sh\nsha=$(printf %s \"$2\" | sed 's#.*/commits/##')\nif " real-git " --git-dir=" origin " cat-file -e \"$sha^{commit}\" 2>/dev/null; then echo \"$sha\"; else echo 'HTTP 404' >&2; exit 1; fi\n"))
    (spit (str (fs/path vault "Boards" "Task Board.md")) "## Ready\n")
    (spit (str (fs/path state "partial-reclaim-keep.txt")) "")
    {:tmp tmp :origin origin :seed seed :bin bin :state state :vault vault}))

(defn ticket! [{:keys [vault state]} id status closed]
  (spit (str (fs/path vault "Tickets" (str id ".md"))) (str "---\nid: " id "\nstatus: " status "\nclosed: " closed "\n---\n"))
  (doseq [r [new-1 new-2 old]] (fs/create-dirs (fs/path state "workspaces" id r))))

(defn clone! [{:keys [origin state]} id run rel & [branch]]
  (let [dir (fs/path state "workspaces" id run rel)]
    (fs/create-dirs (fs/parent dir))
    (sh "/" "git" "clone" "-q" "--no-hardlinks" "-b" (or branch "main") (str origin) (str dir))
    (sh dir "git" "remote" "set-url" "origin" "https://github.com/boxp/example.git")
    (doseq [hook (fs/glob (fs/path dir ".git" "hooks") "*")] (fs/delete hook))
    dir))

(defn snapshot [{:keys [state vault]}]
  (into {} (for [base [(fs/path state "workspaces") vault (fs/path state "locks")]
                 f (file-seq (fs/file base))]
             [(str f) (if (fs/regular-file? f {:nofollow-links true}) [(fs/size f) (str (fs/last-modified-time f)) (hash (slurp f))] :dir)])))

(defn trial! [{:keys [tmp bin state vault]} & [env]]
  (let [r @(p/process ["bb" runner "partial-reclaim-trial"]
                      {:out :string :err :string
                       :extra-env (merge {"PATH" (str bin ":" (System/getenv "PATH")) "CODEX_TASK_BOARD_ROOT" (str state) "CODEX_TASK_BOARD_VAULT" (str vault)
                                          "CODEX_TASK_BOARD_PRUNE_PROC_ROOT" (str (fs/path tmp "proc")) "CODEX_TASK_BOARD_PRUNE_MOUNTINFO" (str (fs/path tmp "mountinfo"))
                                          "GIT_CONFIG_GLOBAL" "/dev/null"} env)})]
    (when-not (zero? (:exit r)) (throw (ex-info (:err r) r)))
    (edn/read-string (slurp (str (last (sort-by str (fs/glob (fs/path state "metrics" "partial-reclaim") "*.edn"))))))))

(defn found [report] (into {} (map (juxt (juxt :kind :ticket :path) :files)) (:candidates report)))

(deftest settings
  (with-redefs [root (constantly (str (fs/create-temp-dir))) log! (fn [& _])]
    (is (= :off (partial-reclaim-mode)) "no file")
    (doseq [[text expected] [["{:mode :on}" :off] ["{:partial :dry-run}" :dry-run] ["{:partial :off}" :off] ["{:partial :on}" :off] ["{:partial true}" :off] ["{" :off]]]
      (spit (str (fs/path (root) "generated-reclaim.edn")) text)
      (is (= expected (partial-reclaim-mode)) text))))

(deftest records
  (let [tokens (partial-record-tokens (str "- workspaces/BOXP-7/20260101T000000Z-aaaaaaaa\n- runs/BOXP-8/20260101T000000Z-aaaaaaaa\n"
                                           "transition-id=BOXP-9/20260101T000000Z-aaaaaaaa; BOXP-10/20260102T000000Z-* and BOXP-11/20260103T000000Z"))]
    (is (= #{"BOXP-7/20260101T000000Z-aaaaaaaa" "BOXP-10/20260102T000000Z" "BOXP-11/20260103T000000Z"} tokens))
    (is (partial-kept-by-record? tokens "BOXP-7" "20260101T000000Z-aaaaaaaa-1111-2222"))
    (is (partial-kept-by-record? tokens "BOXP-10" "20260102T000000Z-ffffffff-1111"))
    (is (not (partial-kept-by-record? tokens "BOXP-7" "20260101T000000Z-aaaaaaab-1111")))
    (is (not (partial-kept-by-record? tokens "BOXP-8" "20260101T000000Z-aaaaaaaa-1111")))
    (is (not (partial-kept-by-record? tokens "BOXP-70" "20260101T000000Z-aaaaaaaa-1111")))))

(deftest schedule
  (let [at #(java.time.Instant/parse %) r (fn [status] {:status status :started-at "2026-01-01T00:00:00Z"})]
    (is (partial-reclaim-due? nil (at "2026-01-01T00:00:00Z")))
    (doseq [s [:done :budget :error]]
      (is (not (partial-reclaim-due? (r s) (at "2026-01-01T23:59:59Z"))) (str s))
      (is (partial-reclaim-due? (r s) (at "2026-01-02T00:00:00Z")) (str s)))
    (doseq [s [:running :stopped]]
      (is (not (partial-reclaim-due? (r s) (at "2026-01-01T01:59:59Z"))) (str s))
      (is (partial-reclaim-due? (r s) (at "2026-01-01T02:00:00Z")) (str s)))))

(deftest clones-and-tracked-files
  (let [f (fixture)
        clone (fn [id] (ticket! f id "ready" "") (clone! f id old "repo"))]
    (ticket! f "BOXP-1" "ready" "")
    (clone! f "BOXP-1" old "repo" "plain") (clone! f "BOXP-1" new-1 "repo")
    (spit (str (fs/path (:state f) "workspaces" "BOXP-1" old "note.md")) "unique\n")
    ;; The two classes TD-02 corrected.
    (let [co (clone "BOXP-2")] (spit (str (fs/path co "a.txt")) "only here\n") (sh co "git" "add" "a.txt") (sh co "git" "reset" "-q" "--hard"))
    (clone "BOXP-3")
    (spit (str (fs/path (:vault f) "Tickets" "BOXP-99.md")) (str "kept at workspaces/BOXP-3/" (subs old 0 25) " for now\n"))
    (clone "BOXP-4") (spit (str (fs/path (:state f) "partial-reclaim-keep.txt")) (str "BOXP-4/" old "\n"))
    ;; Other reasons a clone stays.
    (let [co (clone "BOXP-5")] (sh co "git" "tag" "-a" "-m" "mine" "local-tag"))
    (let [co (clone "BOXP-6")] (spit (str (fs/path co "secret.env")) "x\n"))
    (let [co (clone "BOXP-7")] (sh co "git" "commit" "-q" "--allow-empty" "-m" "unpushed") (sh co "git" "update-ref" "refs/remotes/origin/fake" "HEAD") (sh co "git" "reset" "-q" "--hard" "HEAD~1"))
    (let [co (clone "BOXP-8")] (fs/create-sym-link (fs/path (:state f) "workspaces" "BOXP-8" new-1 "link") (fs/path co "a.txt")))
    (let [co (clone "BOXP-9")] (fs/create-dirs (fs/path co ".git" "lfs")))
    (let [co (clone "BOXP-10")] (fs/create-link (fs/path (:state f) "workspaces" "BOXP-10" old "hard") (fs/path co "a.txt")))
    (let [co (clone "BOXP-11")]
      (sh "/" "git" "clone" "-q" "--shared" (str co) (str (fs/path (:state f) "workspaces" "BOXP-11" new-1 "borrower"))))
    ;; A clone whose configuration would run a program is never inspected.
    (let [co (clone "BOXP-16") ran (fs/path (:tmp f) "ran")]
      (script! (fs/path (:tmp f) "monitor") (str "#!/bin/sh\ntouch " ran "\n"))
      (sh co "git" "config" "core.fsmonitor" (str (fs/path (:tmp f) "monitor"))))
    ;; Gate findings on arch#16012: any other local setting, assume-unchanged edits,
    ;; local files under node_modules and modes git cannot write back.
    (let [co (clone "BOXP-17")] (sh co "git" "config" "core.sshCommand" (str (fs/path (:tmp f) "monitor"))))
    (let [co (clone "BOXP-18")] (sh co "git" "update-index" "--assume-unchanged" "a.txt") (spit (str (fs/path co "a.txt")) "edited\n"))
    (let [co (clone "BOXP-19")] (fs/create-dirs (fs/path co "node_modules")) (spit (str (fs/path co "node_modules" "local.js")) "mine\n"))
    (let [co (clone "BOXP-20")] (fs/set-posix-file-permissions (fs/path co "a.txt") "rw-------"))
    ;; Gate findings on arch#16012, round 2: byte-level proof and .git contents.
    (clone "BOXP-21") ; clean, but crlf.txt is converted on checkout: not proven byte for byte
    (let [co (clone "BOXP-22")] (spit (str (fs/path co "crlf.txt")) "x\n"))
    (let [co (clone "BOXP-23")] (spit (str (fs/path co ".gitattributes")) "") (spit (str (fs/path co "crlf.txt")) "x\n"))
    (let [plain (fn [id] (ticket! f id "ready" "") (clone! f id old "repo" "plain"))]
      (let [co (plain "BOXP-24")] (spit (str (fs/path co ".git" "info" "exclude")) "mine/\n" :append true))
      (let [co (plain "BOXP-25")] (sh co "git" "commit" "-q" "--allow-empty" "-m" "unpushed") (sh co "git" "reset" "-q" "--hard" "HEAD~1") (fs/delete (fs/path co ".git" "ORIG_HEAD")) (fs/delete-if-exists (fs/path co ".git" "COMMIT_EDITMSG")))
      (let [co (plain "BOXP-26")] (spit (str (fs/path co ".git" "COMMIT_EDITMSG")) "a draft only here\n"))
      (let [co (plain "BOXP-27")] (spit (str (fs/path co ".git" "description")) "mine\n")))
    ;; core.worktree elsewhere: git would hash that tree, not the clone's own edited file.
    (let [co (clone "BOXP-28") other (fs/path (:tmp f) "other-tree")]
      (sh "/" "git" "clone" "-q" (str (:origin f)) (str other))
      (sh co "git" "config" "core.worktree" (str other))
      (spit (str (fs/path co "a.txt")) "only in the clone\n"))
    ;; Gate findings on arch#16012, round 3: files git itself never checks, and
    ;; a local replace ref that shows git another tree than GitHub has.
    (let [co (do (ticket! f "BOXP-29" "ready" "") (clone! f "BOXP-29" old "repo" "plain"))] (spit (str (fs/path co ".git" "objects" "info" "local-only")) "mine\n"))
    (let [co (clone "BOXP-30") orig (sh co "git" "rev-parse" "HEAD")]
      (spit (str (fs/path co "a.txt")) "replaced\n") (sh co "git" "commit" "-qam" "replacement")
      (sh co "git" "replace" orig (sh co "git" "rev-parse" "HEAD")) (sh co "git" "update-ref" "refs/heads/main" orig))
    ;; Tracked files: local edit, chmod and converted line endings stay.
    (let [co (clone "BOXP-12")] (spit (str (fs/path co "b.txt")) "edited\n") (fs/set-posix-file-permissions (fs/path co "a.txt") "rwxr-xr-x"))
    ;; Done tickets: inside and past retention; a held one.
    (ticket! f "BOXP-13" "done" (str (java.time.LocalDate/now java.time.ZoneOffset/UTC))) (clone! f "BOXP-13" old "repo")
    (ticket! f "BOXP-14" "done" "2020-01-01")
    ;; FETCH_HEAD and ORIG_HEAD naming only commits GitHub has do not keep a clone.
    (let [co (clone! f "BOXP-14" old "repo" "plain")] (sh co "git" "fetch" "-q" (str (:origin f))) (sh co "git" "reset" "-q" "--hard" "HEAD"))
    (ticket! f "BOXP-15" "ready" "") (clone! f "BOXP-15" old "repo") (spit (str (fs/path (:state f) "locks" "BOXP-15.edn")) "broken")
    (let [before (snapshot f)
          report (trial! f)
          got (found report)]
      (is (= before (snapshot f)) "nothing outside the report changed")
      (is (= :done (:status report)))
      (is (zero? (:errors report)))
      (is (not (fs/exists? (fs/path (:tmp f) "ran"))) "core.fsmonitor never ran")
      (is (= #{[:k2-clone "BOXP-1" "repo"] [:k2-clone "BOXP-14" "repo"]} (set (filter #(= :k2-clone (first %)) (keys got)))))
      (testing "tracked files of clones that stay"
        ;; a.txt b.txt .gitignore .gitattributes run.sh; crlf.txt is converted.
        (doseq [[id n] {"BOXP-21" 5 "BOXP-22" 5 "BOXP-23" 4 "BOXP-2" 5 "BOXP-5" 5 "BOXP-6" 5 "BOXP-7" 5 "BOXP-8" 4 "BOXP-9" 5 "BOXP-10" 4 "BOXP-11" 5 "BOXP-12" 3 "BOXP-18" 4 "BOXP-19" 5 "BOXP-20" 4 "BOXP-30" 4}]
          (is (= n (get got [:k1-tracked id "repo"])) id)))
      (doseq [id ["BOXP-16" "BOXP-17" "BOXP-28"]]
        (is (nil? (get got [:k1-tracked id "repo"])) (str id ": unknown git settings keep every file")))
      (doseq [id ["BOXP-3" "BOXP-4" "BOXP-13" "BOXP-15"]]
        (is (not-any? #(= id (second %)) (keys got)) (str id " is kept whole")))
      (doseq [reason ["run:kept-by-record" "run:latest-run" "run:done-within-retention" "run:locked" "outside-checkout" "hardlink"
                      "git:unreachable-objects" "git:ref-not-on-github" "git:ignored-unproven" "git:symlink-dependency" "git:git-dir-unknown-entry" "git:git-config-unknown" "git:hidden-index-flags" "git:mode-not-restorable" "git:tracked-not-proven" "git:git-dir-not-template"]]
        (is (pos? (get-in report [:protected reason :files] 0)) reason))
      (testing "unreadable records keep every run"
        (fs/delete (fs/path (:state f) "partial-reclaim-keep.txt"))
        (Thread/sleep 1100)
        (is (= [] (:candidates (trial! f)))))
      (testing "a directory that vanished during the link scan is not an error, anything else is"
        (spit (str (fs/path (:state f) "partial-reclaim-keep.txt")) "")
        (Thread/sleep 1100)
        (script! (fs/path (:bin f) "find") "#!/bin/sh\n/usr/bin/find \"$@\" || exit $?\ncase \"$*\" in *alternates*) echo \"find: 'x': No such file or directory\" >&2; exit 1 ;; esac\n")
        (is (= :done (:status (trial! f)))))
      (testing "an unfinished pass says so"
        (spit (str (fs/path (:state f) "partial-reclaim-keep.txt")) "")
        (Thread/sleep 1100)
        (is (= :error (:status (do (script! (fs/path (:bin f) "find") "#!/bin/sh\nexit 1\n") (trial! f)))))))))

(deftest budget-on-the-last-run
  ;; A pass cut short on its last run is :budget, never :done.
  (let [f (fixture) run (fs/path (:state f) "workspaces" "BOXP-1" old)]
    (spit (str (fs/path (:vault f) "Tickets" "BOXP-1.md")) "---\nid: BOXP-1\nstatus: ready\nclosed: \n---\n")
    (fs/create-dirs run) (spit (str (fs/path run "x")) "x\n")
    (script! (fs/path (:bin f) "find") "#!/bin/sh\ncase \"$*\" in *-printf*) sleep 6 ;; esac\nexec /usr/bin/find \"$@\"\n")
    (let [report (trial! f {"CODEX_TASK_BOARD_PARTIAL_RECLAIM_BUDGET_SECONDS" "1"})]
      (is (= :budget (:status report)))
      (is (< (:seconds report) 4) "the scan is cut at the budget, not run to its end")
      (is (zero? (:errors report)))
      (is (zero? (:runs report))))))

(deftest budget-in-the-pre-scan
  ;; The vault scan before any run counts against the budget too: no :done after it.
  (let [f (fixture)]
    (fs/create-dirs (fs/path (:state f) "workspaces"))
    (script! (fs/path (:bin f) "grep") "#!/bin/sh\ncase \"$*\" in *-rhoE*) sleep 6 ;; esac\nexec /usr/bin/grep \"$@\"\n")
    (let [report (trial! f {"CODEX_TASK_BOARD_PARTIAL_RECLAIM_BUDGET_SECONDS" "1"})]
      (is (= :budget (:status report)))
      (is (< (:seconds report) 4) "the vault scan is cut at the budget"))))

(deftest no-command-after-the-budget
  (let [f (fixture) ran (fs/path (:tmp f) "git-ran")]
    (script! (fs/path (:bin f) "git") (str "#!/bin/sh\ntouch " ran "\n"))
    (binding [*partial-left* (constantly 0)]
      (is (not (zero? (:exit (partial-git (:tmp f) ["status"]))))))
    (is (not (fs/exists? ran)) "no git started once the pass is out of time")))

(deftest a-process-working-in-the-run-keeps-it
  (let [f (fixture)]
    (ticket! f "BOXP-1" "ready" "") (clone! f "BOXP-1" old "repo" "plain")
    (let [proc (p/process ["sleep" "60"] {:dir (str (fs/path (:state f) "workspaces" "BOXP-1" old))})]
      (try
        (let [report (trial! f)]
          (is (= [] (:candidates report)))
          (is (pos? (get-in report [:protected "run:open-file" :files] 0))))
        (finally (p/destroy-tree proc))))))

(deftest isolated-restore
  ;; The candidates are really removed here, in a scratch copy, and written
  ;; back from GitHub's content only; every byte and mode must come back.
  (let [f (fixture)]
    (ticket! f "BOXP-1" "ready" "") (ticket! f "BOXP-2" "ready" "")
    (let [k2 (clone! f "BOXP-1" old "repo" "plain") k1 (clone! f "BOXP-2" old "repo")]
      (spit (str (fs/path k1 "b.txt")) "edited\n") (spit (str (fs/path k1 "mine.txt")) "mine\n")
      (let [got (found (trial! f))
            tree (fn [dir] (into {} (for [x (file-seq (fs/file dir)) :when (and (fs/regular-file? x) (not (str/includes? (str x) "/.git/")))]
                                      [(str (fs/relativize dir x)) [(slurp x) (str (fs/get-attribute x "posix:permissions"))]])))
            k2-before (tree k2) k1-before (tree k1) head (sh k2 "git" "rev-parse" "HEAD")
            files (:files (with-redefs [github-commit-status (constantly :exists)] (partial-tracked-proof (atom {}) k1)))]
        (is (contains? got [:k2-clone "BOXP-1" "repo"]))
        (is (= (count files) (get got [:k1-tracked "BOXP-2" "repo"])))
        (is (not (contains? files "b.txt")))
        (fs/delete-tree k2)
        (sh "/" "git" "clone" "-q" "-b" "plain" (str (:origin f)) (str k2)) (sh k2 "git" "checkout" "-q" "--detach" head)
        (is (= k2-before (tree k2)))
        (doseq [x files] (fs/delete (fs/path k1 x)))
        (is (not= k1-before (tree k1)))
        (apply sh k1 "git" "checkout-index" "-f" "--" (sort files))
        (is (= k1-before (tree k1)))
        (is (= #{"M b.txt" "?? mine.txt"} (set (map str/trim (str/split-lines (sh k1 "git" "status" "--porcelain"))))))))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
