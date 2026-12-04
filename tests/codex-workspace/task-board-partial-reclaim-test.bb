#!/usr/bin/env bb
;; BOXP-923: partial reclaim trial, K1 tracked files only (BOXP-954 option 2).
;; Expected results come from Projects/codex-workspace-cleanup/spec (section 2):
;; a file counts when its bytes equal the blob of path P in commit H as GitHub
;; has it, with a restorable mode and no conversion from H's .gitattributes.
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


(defn fake-gh
  "GitHub for boxp/example answered from the bare repository origin: commits,
  recursive trees and blobs, in the shape the runner's --jq asks for."
  [origin]
  (str "#!/usr/bin/env bb\n"
       "(require '[babashka.process :as p] '[clojure.string :as str])\n"
       "(def origin " (pr-str (str origin)) ")\n"
       "(defn git [& a] (let [r @(p/process (into [\"git\" \"--git-dir\" origin] a) {:out :string :err :string})] (when (zero? (:exit r)) (:out r))))\n"
       "(defn none [] (binding [*out* *err*] (println \"gh: Not Found (HTTP 404)\")) (System/exit 1))\n"
       "(let [path (second *command-line-args*)]\n"
       "  (spit (str origin \"/gh-calls\") (str path \"\\n\") :append true)\n"
       "  (cond\n"
       "    (re-matches #\"repos/boxp/example/commits/[0-9a-f]{40}\" path)\n"
       "    (let [sha (last (str/split path #\"/\"))] (if-let [t (git \"rev-parse\" \"--verify\" \"-q\" (str sha \"^{tree}\"))] (println (str sha \" \" (str/trim t))) (none)))\n"
       "    (re-matches #\"repos/boxp/example/git/trees/[0-9a-f]{40}\\?recursive=1\" path)\n"
       "    (let [tree (second (re-find #\"trees/([0-9a-f]{40})\" path))]\n"
       "      (println (if (System/getenv \"FAKE_GH_TRUNCATED\") \"true\" \"false\"))\n"
       "      (doseq [line (str/split-lines (or (git \"ls-tree\" \"-r\" \"-l\" tree) \"\"))\n"
       "              :let [[_ mode kind sha size path] (re-matches #\"(\\d+) (\\w+) ([0-9a-f]+)\\s+(\\S+)\\t(.*)\" line)]\n"
       "              :when (= kind \"blob\")]\n"
       "        (println (str mode \"\\t\" sha \"\\t\" size \"\\t\" path))))\n"
       "    (re-matches #\"repos/boxp/example/git/blobs/[0-9a-f]{40}\" path)\n"
       "    (let [r @(p/process [\"git\" \"--git-dir\" origin \"cat-file\" \"blob\" (last (str/split path #\"/\"))] {:out :bytes})]\n"
       "      (if (zero? (:exit r)) (println (.encodeToString (java.util.Base64/getMimeEncoder) (:out r))) (none)))\n"
       "    :else (none)))\n"))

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
    ;; Branch plain: no .gitattributes at all.
    (sh seed "git" "checkout" "-qb" "plain") (sh seed "git" "rm" "-q" "crlf.txt" ".gitattributes") (sh seed "git" "commit" "-qm" "plain")
    (sh seed "git" "push" "-q" (str origin) "plain")
    (script! (fs/path bin "gh") (fake-gh origin))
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

(defn trial-env [{:keys [tmp bin state vault]} & [env]]
  (merge {"PATH" (str bin ":" (System/getenv "PATH")) "CODEX_TASK_BOARD_ROOT" (str state) "CODEX_TASK_BOARD_VAULT" (str vault)
          "CODEX_TASK_BOARD_PRUNE_PROC_ROOT" (str (fs/path tmp "proc")) "CODEX_TASK_BOARD_PRUNE_MOUNTINFO" (str (fs/path tmp "mountinfo"))
          "GIT_CONFIG_GLOBAL" "/dev/null"} env))

(defn latest-report [state]
  (edn/read-string (slurp (str (last (sort-by str (fs/glob (fs/path state "metrics" "partial-reclaim") "*.edn")))))))

(defn trial! [{:keys [state] :as f} & [env]]
  (let [r @(p/process ["bb" runner "partial-reclaim-trial"] {:out :string :err :string :extra-env (trial-env f env)})]
    (when-not (zero? (:exit r)) (throw (ex-info (:err r) r)))
    (latest-report state)))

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

(deftest tracked-files-against-github
  (let [f (fixture)
        clone (fn [id & [branch]] (ticket! f id "ready" "") (clone! f id old "repo" branch))
        marker (fs/path (:tmp f) "ran")]
    (script! (fs/path (:tmp f) "prog") (str "#!/bin/sh\ntouch " marker "\ncat\n"))
    (ticket! f "BOXP-1" "ready" "")
    (clone! f "BOXP-1" old "repo") (clone! f "BOXP-1" new-1 "repo")
    (spit (str (fs/path (:state f) "workspaces" "BOXP-1" old "note.md")) "unique\n")
    (clone "BOXP-2" "plain")
    (clone "BOXP-3")
    (spit (str (fs/path (:vault f) "Tickets" "BOXP-99.md")) (str "kept at workspaces/BOXP-3/" (subs old 0 25) " for now\n"))
    (clone "BOXP-4") (spit (str (fs/path (:state f) "partial-reclaim-keep.txt")) (str "BOXP-4/" old "\n"))
    (let [co (clone "BOXP-8")] (fs/create-sym-link (fs/path (:state f) "workspaces" "BOXP-8" new-1 "link") (fs/path co "a.txt")))
    (let [co (clone "BOXP-10")] (fs/create-link (fs/path (:state f) "workspaces" "BOXP-10" old "hard") (fs/path co "a.txt")))
    ;; Local edits: content, chmod +x, 0600 with the same bytes.
    (let [co (clone "BOXP-12")] (spit (str (fs/path co "b.txt")) "edited\n") (fs/set-posix-file-permissions (fs/path co "a.txt") "rwxr-xr-x"))
    (let [co (clone "BOXP-20")] (fs/set-posix-file-permissions (fs/path co "a.txt") "rw-------"))
    ;; Local git state never takes part: settings that would run a program,
    ;; assume-unchanged, a local .gitattributes, a replace ref.
    (let [co (clone "BOXP-16")]
      (doseq [[k v] [["core.fsmonitor" (str (fs/path (:tmp f) "prog"))] ["core.sshCommand" (str (fs/path (:tmp f) "prog"))]
                     ["filter.x.clean" (str (fs/path (:tmp f) "prog"))] ["filter.x.smudge" (str (fs/path (:tmp f) "prog"))]]]
        (sh co "git" "config" k v))
      (spit (str (fs/path co ".git" "info" "attributes")) "* filter=x\n"))
    (let [co (clone "BOXP-18")] (sh co "git" "update-index" "--assume-unchanged" "a.txt") (spit (str (fs/path co "a.txt")) "edited\n"))
    (let [co (clone "BOXP-23")] (spit (str (fs/path co ".gitattributes")) "") (spit (str (fs/path co "crlf.txt")) "x\n"))
    (let [co (clone "BOXP-30") orig (sh co "git" "rev-parse" "HEAD")]
      (spit (str (fs/path co "a.txt")) "replaced\n") (sh co "git" "commit" "-qam" "replacement")
      (sh co "git" "replace" orig (sh co "git" "rev-parse" "HEAD")) (sh co "git" "update-ref" "refs/heads/main" orig))
    ;; A worktree: HEAD and origin are read through its .git file.
    (ticket! f "BOXP-31" "ready" "")
    (let [main (clone! f "BOXP-31" new-1 "repo")]
      (sh main "git" "worktree" "add" "-q" "--detach" (str (fs/path (:state f) "workspaces" "BOXP-31" old "wt")) "HEAD"))
    ;; HEAD that GitHub does not have, and a clean clone of a branch with no .gitattributes.
    (let [co (clone "BOXP-32")] (spit (str (fs/path co "new.txt")) "n\n") (sh co "git" "add" "new.txt") (sh co "git" "commit" "-qm" "local"))
    (let [co (clone "BOXP-33" "plain")] (sh co "git" "tag" "local-only") (fs/create-dirs (fs/path co "node_modules")) (spit (str (fs/path co "node_modules" "x.js")) "x\n"))
    ;; Done tickets: inside and past retention; a held one.
    (ticket! f "BOXP-13" "done" (str (java.time.LocalDate/now java.time.ZoneOffset/UTC))) (clone! f "BOXP-13" old "repo")
    (ticket! f "BOXP-14" "done" "2020-01-01") (clone! f "BOXP-14" old "repo" "plain")
    (ticket! f "BOXP-15" "ready" "") (clone! f "BOXP-15" old "repo") (spit (str (fs/path (:state f) "locks" "BOXP-15.edn")) "broken")
    (let [before (snapshot f)
          report (trial! f)
          got (found report)]
      (is (= before (snapshot f)) "nothing outside the report changed")
      (is (= :done (:status report)))
      (is (zero? (:errors report)))
      (is (not (fs/exists? marker)) "no program set in a clone ran")
      (is (= #{:k1-tracked} (set (map first (keys got)))) "only K1 is counted")
      ;; main: a.txt b.txt .gitignore .gitattributes run.sh (crlf.txt is converted by H's attributes)
      ;; plain: a.txt b.txt .gitignore run.sh
      (doseq [[id n] {"BOXP-1" 5 "BOXP-2" 4 "BOXP-8" 4 "BOXP-10" 4 "BOXP-12" 3 "BOXP-20" 4 "BOXP-16" 5 "BOXP-18" 4 "BOXP-23" 4 "BOXP-30" 4 "BOXP-14" 4 "BOXP-33" 4}]
        (is (= n (get got [:k1-tracked id "repo"])) id))
      (is (= 5 (get got [:k1-tracked "BOXP-31" "wt"])) "worktree")
      (is (nil? (get got [:k1-tracked "BOXP-32" "repo"])) "HEAD not on GitHub")
      (doseq [id ["BOXP-3" "BOXP-4" "BOXP-13" "BOXP-15"]]
        (is (not-any? #(= id (second %)) (keys got)) (str id " is kept whole")))
      (doseq [reason ["run:kept-by-record" "run:latest-run" "run:done-within-retention" "run:locked" "outside-checkout" "hardlink"
                      "symlink-target" "git-dir" "checkout:head-not-on-github" "not-proven-in-checkout"]]
        (is (pos? (get-in report [:protected reason :files] 0)) reason))
      (testing "a truncated tree from GitHub proves nothing"
        (Thread/sleep 1100)
        (let [r (trial! f {"FAKE_GH_TRUNCATED" "1"})]
          (is (= [] (:candidates r)))
          (is (pos? (get-in r [:protected "checkout:github-tree-truncated" :files] 0)))))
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
        (Thread/sleep 1100)
        (is (= :error (:status (do (script! (fs/path (:bin f) "find") "#!/bin/sh\nexit 1\n") (trial! f)))))))))

(defn group-left
  "Live processes whose command line has tag."
  [tag]
  (filter (fn [d] (try (str/includes? (slurp (str d "/cmdline")) tag) (catch Exception _ false)))
          (filter #(re-matches #"\d+" (str (fs/file-name %))) (fs/list-dir "/proc"))))

(defn stubborn-find!
  "A find that starts a grandchild, both ignoring TERM, and never ends by itself."
  [f tag]
  (script! (fs/path (:bin f) "find")
           (str "#!/bin/sh\ntrap '' TERM\nsh -c \"trap '' TERM; sleep 300; : " tag "-grandchild\" &\nsleep 300 # " tag "\n: " tag "\n")))

(deftest budget-stops-the-whole-group-from-outside
  (let [f (fixture) tag (str "partial-tag-" (random-uuid))]
    (fs/create-dirs (fs/path (:state f) "workspaces"))
    (stubborn-find! f tag)
    (let [t0 (System/nanoTime)
          report (with-redefs [root (constantly (str (:state f)))]
                   (partial-reclaim-supervise! {:budget 1 :grace 1 :extra-env (trial-env f)}))
          secs (/ (- (System/nanoTime) t0) 1e9)]
      (is (= :budget (:status report)))
      (is (< secs 10) "stopped soon after budget + grace")
      (Thread/sleep 300)
      (is (empty? (group-left tag)) "no process of the pass is left"))))

(deftest drain-stops-the-pass
  (let [f (fixture) tag (str "partial-tag-" (random-uuid)) t0 (System/currentTimeMillis)]
    (fs/create-dirs (fs/path (:state f) "workspaces"))
    (stubborn-find! f tag)
    (let [report (with-redefs [root (constantly (str (:state f)))]
                   (partial-reclaim-supervise! {:budget 3600 :grace 60 :extra-env (trial-env f)
                                                :stop? #(> (- (System/currentTimeMillis) t0) 1500)}))]
      (is (= :stopped (:status report)))
      (Thread/sleep 300)
      (is (empty? (group-left tag))))))

(deftest a-pass-left-running-by-a-runner
  ;; Its child outlives the runner process: the next start kills it only past
  ;; budget + grace, and never starts a second pass beside a live one.
  (let [f (fixture) dir (fs/path (:state f) "metrics" "partial-reclaim")
        left (fn [] (p/process ["setsid" "sh" "-c" "sleep 300" "partial-reclaim-trial"]))
        stale! (fn [proc started] (spit (str (fs/path dir "20200101T000000Z.edn")) (pr-str {:status :running :started-at started :pgid (.pid (:proc proc))})))]
    (fs/create-dirs dir) (fs/create-dirs (fs/path (:state f) "workspaces"))
    (let [proc (left)]
      (Thread/sleep 300)
      (stale! proc (str (java.time.Instant/now)))
      (is (thrown? Exception (with-redefs [root (constantly (str (:state f)))] (partial-reclaim-supervise! {:budget 3600 :grace 60 :extra-env (trial-env f)}))))
      (is (p/alive? proc) "a live pass inside its budget is left alone")
      (stale! proc "2020-01-01T00:00:00Z")
      (let [report (with-redefs [root (constantly (str (:state f)))] (partial-reclaim-supervise! {:budget 3600 :grace 60 :extra-env (trial-env f)}))]
        (is (= :done (:status report)))
        (is (not (p/alive? proc)) "the overdue pass was killed")
        (is (= :stopped (:status (edn/read-string (slurp (str (fs/path dir "20200101T000000Z.edn"))))))))
      (p/destroy-tree proc))
    (testing "leader gone, members left"
      (let [tag (str "orphan-" (random-uuid))
            proc (p/process ["setsid" "sh" "-c" (str "sh -c \"sleep 300; : " tag "\" & exit 0")])]
        @proc
        (Thread/sleep 300)
        (is (seq (group-left tag)))
        (spit (str (fs/path dir "29990101T000000Z.edn")) (pr-str {:status :running :started-at "2020-01-01T00:00:00Z" :pgid (.pid (:proc proc))}))
        (with-redefs [root (constantly (str (:state f)))] (partial-reclaim-supervise! {:budget 3600 :grace 60 :extra-env (trial-env f)}))
        (Thread/sleep 300)
        (is (empty? (group-left tag)) "orphans of a gone leader are killed")))))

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
  ;; back from GitHub's commit H only (a fresh clone with no system/global
  ;; config); every byte and mode must come back.
  (let [f (fixture)]
    (ticket! f "BOXP-1" "ready" "")
    (let [co (clone! f "BOXP-1" old "repo") head (sh co "git" "rev-parse" "HEAD")]
      (spit (str (fs/path co "b.txt")) "edited\n") (spit (str (fs/path co "mine.txt")) "mine\n")
      (spit (str (fs/path co ".gitattributes")) "") (spit (str (fs/path co "crlf.txt")) "x\n")
      (let [got (found (trial! f))
            tree (fn [dir] (into {} (for [x (file-seq (fs/file dir)) :when (and (fs/regular-file? x) (not (str/includes? (str x) "/.git/")))]
                                      [(str (fs/relativize dir x)) [(vec (fs/read-all-bytes x)) (str (fs/get-attribute x "posix:permissions"))]])))
            before (tree co)
            {:keys [files]} (with-redefs [partial-gh (fn [path jq] (command-result [(str (fs/path (:bin f) "gh")) "api" path "--jq" jq]))]
                              (partial-tracked-proof (atom {}) co))
            fresh (fs/path (:tmp f) "fresh")]
        (is (= (count files) (get got [:k1-tracked "BOXP-1" "repo"])))
        (is (= #{"a.txt" "run.sh" ".gitignore"} files))
        (doseq [x files] (fs/delete (fs/path co x)))
        (is (not= before (tree co)))
        (sh "/" "git" "clone" "-q" "--no-checkout" (str (:origin f)) (str fresh))
        (sh fresh "git" "checkout" "-q" "--detach" head)
        (doseq [x files] (fs/copy (fs/path fresh x) (fs/path co x) {:copy-attributes true}))
        (is (= before (tree co)))))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
