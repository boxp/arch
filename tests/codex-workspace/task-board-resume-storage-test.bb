#!/usr/bin/env bb
;; BOXP-1387: a run that follows an interrupted one keeps the ticket's worktree
;; instead of cloning again, and regenerable intermediates live outside the PVC.
;; Expected values come from the tables of §8 in
;; Projects/codex-workspace-cleanup/spec.md (Obsidian vault), not from the
;; implementation. Git is real; all repositories are fixtures; no agent runs.
(require '[clojure.test :refer [deftest is testing run-tests]] '[clojure.string :as str] '[babashka.fs :as fs]
         '[babashka.process :as p] '[clojure.edn :as edn])
(System/setProperty "babashka.file" "/tmp/load-runner.bb")
(load-file "docker/codex-workspace/task-board/task_board_runner.bb")

(def T "BOXP-7001")
(def R1 "20260101T061930Z-r1")
(def R2 "20260101T063430Z-r2")
(def R3 "20260101T064430Z-r3")
(def started "2026-01-01T06:19:30.108Z")
(def last-heartbeat "2026-01-01T06:31:21.981Z")
(def created (atom nil))
(def logs (atom []))
(def protected (atom #{}))
(def clock (atom (java.time.Instant/parse "2026-01-01T06:34:30Z")))

(defn sh [& args]
  (let [r @(p/process (vec args) {:out :string :err :string
                                  :extra-env {"GIT_CONFIG_GLOBAL" "/dev/null" "GIT_AUTHOR_NAME" "t" "GIT_AUTHOR_EMAIL" "t@example.com"
                                              "GIT_COMMITTER_NAME" "t" "GIT_COMMITTER_EMAIL" "t@example.com"}})]
    (when-not (zero? (:exit r)) (throw (ex-info (str args " " (:err r)) {})))
    (str/trim (:out r))))

(def on-github (atom true))
(defn with-env [f]
  (let [dir (fs/real-path (fs/create-temp-dir))
        ghq (fs/path dir "ghq") state (fs/path dir "root") scratch (fs/path dir "scratch")
        source (fs/path ghq "github.com/boxp/example")]
    (reset! created nil) (reset! logs []) (reset! protected #{}) (reset! on-github true)
    (reset! clock (java.time.Instant/parse "2026-01-01T06:34:30Z"))
    (doseq [d [(fs/path state "locks") source]] (fs/create-dirs d))
    (sh "git" "init" "-q" "-b" "main" (str source))
    (spit (str (fs/path source "a.txt")) "a\n")
    (sh "git" "-C" (str source) "add" ".")
    (sh "git" "-C" (str source) "commit" "-qm" "init")
    (sh "git" "-C" (str source) "remote" "add" "origin" "https://github.com/boxp/example.git")
    (sh "git" "-C" (str source) "update-ref" "refs/remotes/origin/main" "HEAD")
    (sh "git" "-C" (str source) "symbolic-ref" "refs/remotes/origin/HEAD" "refs/remotes/origin/main")
    (let [real-created ghq-worktree-created-at]
      (try
        (with-redefs [root (fn [] (str state)) ghq-root (fn [] (str ghq)) log! (fn [& xs] (swap! logs conj (str/join " " xs)) nil)
                      ticket-repos (fn [_] ["boxp/example"])
                      ghq-worktree-created-at (fn [path] (if @created (java.time.Instant/parse @created) (real-created path)))
                      protected-workspaces (fn [id] (@protected id))
                      now (fn [] @clock)
                      workspace-carryover-mode (fn [_] :on)
                      github-commit-status (fn [& _] (if @on-github :exists :missing))
                      stale-process-hold (fn [& _] nil)
                      scratch-root (fn [] (str scratch))
                      scratch-store (fn [] {:same-store? false :free (* 600 1073741824) :total (* 1900 1073741824)})]
          (f {:dir dir :ghq ghq :state state :source source :scratch scratch
              :wt (fs/path ghq (str "github.com/boxp/example=codex-task-board-" T))}))
        (finally (sh "chmod" "-R" "u+w" (str dir)) (fs/delete-tree dir))))))

(defn prepare! [run] (binding [*ghq-worktree-route?* true] (prepare-run-workspace! T run)))
(defn write-summary! [run m]
  (fs/create-dirs (run-dir T run))
  (spit (str (fs/path (run-dir T run) "summary.edn")) (pr-str m)))
(defn interrupted [run]
  {:ticket T :run-id run :status :interrupted :reason "heartbeat timeout" :updated-at "2026-01-01T06:34:26Z"
   :previous-lock {:ticket T :run-id run :started-at started :heartbeat-at last-heartbeat}})
(defn add-worktree! [{:keys [source wt]}]
  (sh "git" "-C" (str source) "worktree" "add" "-q" "-b" (str "codex-task-board/" T) (str wt) "HEAD"))
(defn registry [{:keys [state]}]
  (let [f (fs/path state "ghq-worktrees" (str T ".edn"))] (when (fs/exists? f) (:worktrees (edn/read-string (slurp (str f)))))))
(defn first-run-interrupted!
  "R1 starts without the worktree, makes it and is interrupted before the run end registers it."
  [env]
  (prepare! R1) (add-worktree! env) (write-summary! R1 (interrupted R1)))

;; ---------------------------------------------------------------------------
;; §8.1

(deftest interrupted-run-worktree-is-continued
  (with-env
    (fn [{:keys [wt] :as env}]
      (first-run-interrupted! env)
      (spit (str (fs/path wt "wip.txt")) "wip")
      (reset! created "2026-01-01T06:22:44Z")
      (let [head (sh "git" "-C" (str wt) "rev-parse" "HEAD")
            prompt (workspace-prompt (prepare! R2))]
        (is (= [(str wt)] (map :path (registry env))))
        (is (= R1 (:registered-run (first (registry env)))))
        (is (str/includes? prompt (str "- boxp/example -> " wt " (branch codex-task-board/" T ")")))
        (is (str/includes? prompt R1) "the prompt names the interrupted run")
        (is (str/includes? prompt "index.lock"))
        (is (not (str/includes? prompt "leave it untouched")))
        (is (not (str/includes? prompt "git clone https")))
        (testing "nothing in the worktree changed"
          (is (= "wip" (slurp (str (fs/path wt "wip.txt")))))
          (is (= head (sh "git" "-C" (str wt) "rev-parse" "HEAD")))
          (is (= "?? wip.txt" (sh "git" "-C" (str wt) "status" "--porcelain")))))
      (testing "the following run simply reuses it, once in the registry"
        (reset! created nil)
        (let [prompt (workspace-prompt (prepare! R3))]
          (is (= 1 (count (registry env))))
          (is (str/includes? prompt "registered to this ticket by an earlier run")))))))

(deftest worktree-made-by-a-planned-shutdown-run-is-continued
  (with-env
    (fn [env]
      (first-run-interrupted! env)
      ;; The runner stopped the agent after the last heartbeat and recorded when.
      (write-summary! R1 (assoc (interrupted R1) :shutdown {:agent-stopped-at "2026-01-01T06:31:40Z"}))
      (reset! created "2026-01-01T06:31:30Z")
      (prepare! R2)
      (is (= 1 (count (registry env)))))))

(deftest unproven-worktree-stays-foreign
  (doseq [[label change]
          {"made after the last heartbeat" (fn [_] (reset! created "2026-01-01T06:32:00Z"))
           "made before the run started" (fn [_] (reset! created "2026-01-01T06:10:00Z"))
           "present at the start of the run" (fn [{:keys [wt]}] (spit (str (ghq-start-snapshot-path T R1)) (pr-str {:paths [(str wt)]})))
           "no start record" (fn [_] (fs/delete (ghq-start-snapshot-path T R1)))
           "unreadable start record" (fn [_] (spit (str (ghq-start-snapshot-path T R1)) "{:paths ["))
           "start record of another shape" (fn [_] (spit (str (ghq-start-snapshot-path T R1)) "{}"))
           "the run ended normally" (fn [_] (write-summary! R1 (assoc (interrupted R1) :status :recorded)))
           "the summary is another ticket's" (fn [_] (write-summary! R1 (assoc (interrupted R1) :ticket "BOXP-7002")))
           "no time the run was last alive" (fn [_] (write-summary! R1 (dissoc (interrupted R1) :previous-lock)))
           "git still holds its lock (creation cut short)" (fn [{:keys [source wt]}] (sh "git" "-C" (str source) "worktree" "lock" (str wt)))
           "the ticket is explicitly protected" (fn [_] (reset! protected #{T}))}]
    (testing label
      (with-env
        (fn [{:keys [wt] :as env}]
          (first-run-interrupted! env)
          (reset! created "2026-01-01T06:22:44Z")
          (change env)
          (let [prompt (workspace-prompt (prepare! R2))]
            (is (empty? (registry env)))
            (is (str/includes? prompt "leave it untouched"))
            (is (fs/exists? (fs/path wt "a.txt")))))))))

(deftest adoption-can-be-switched-off
  (with-env
    (fn [env]
      (first-run-interrupted! env)
      (reset! created "2026-01-01T06:22:44Z")
      (with-redefs [ghq-adopt-enabled? (fn [] false)] (prepare! R2))
      (is (empty? (registry env))))))

(deftest real-creation-time-is-inside-the-run
  ;; Without the clock seam: the file system's own creation time decides.
  (with-env
    (fn [env]
      (let [before (.minusSeconds (java.time.Instant/now) 5)]
        (first-run-interrupted! env)
        (write-summary! R1 (assoc (interrupted R1) :previous-lock {:started-at (str before) :heartbeat-at (str (.plusSeconds (java.time.Instant/now) 5))}))
        (prepare! R2)
        (is (= 1 (count (registry env))))))))

(deftest later-runs-are-named-when-adopting-an-older-worktree
  (with-env
    (fn [env]
      (first-run-interrupted! env)
      (prepare! R2)
      (write-summary! R2 {:ticket T :run-id R2 :status :recorded})
      (fs/create-dirs (fs/path (run-workspace-dir T R2) "arch"))
      (reset! created "2026-01-01T06:22:44Z")
      (let [prompt (workspace-prompt (prepare! R3))]
        (is (= 1 (count (registry env))))
        (is (str/includes? prompt "later runs"))
        (is (str/includes? prompt (str (run-workspace-dir T R2))))))))

;; ---------------------------------------------------------------------------
;; §8.2

(defn linked-command [prompt]
  (some #(when (str/includes? % "worktree add -b") (str/trim %)) (str/split-lines prompt)))

(deftest a-foreign-place-gets-a-linked-worktree-that-the-next-run-inherits
  (with-env
    (fn [{:keys [source state] :as env}]
      (first-run-interrupted! env)
      (reset! created "2026-01-01T06:10:00Z")
      (let [prompt (workspace-prompt (prepare! R2))
            place (fs/path state "workspaces" T R2 "ghq/github.com/boxp/example")
            command (linked-command prompt)]
        (is (some? command))
        ;; The offered command works as written (the fixture has no network to fetch from).
        (sh "bash" "-c" (str/replace command #"git -C '[^']+' fetch origin && " ""))
        (is (fs/regular-file? (fs/path place ".git") {:nofollow-links true}) "a linked worktree has no .git directory of its own")
        (is (= (str "codex-task-board/" T "-" R2) (sh "git" "-C" (str place) "branch" "--show-current")))
        (spit (str (fs/path place "wip.txt")) "wip")
        (spit (str (lock-path T)) (pr-str {:run-id R3 :ticket T}))
        (testing "also for a repository the ticket's repo field does not name"
          (with-redefs [ticket-repos (fn [_] [])]
            (let [w (prepare! R3)
                  moved (fs/path state "workspaces" T R3 "ghq/github.com/boxp/example")]
              (is (= [(str moved)] (keep :path (:repo-worktrees w))))
              (is (= "wip" (slurp (str (fs/path moved "wip.txt")))))
              (is (not (fs/exists? place)))
              (is (= 3 (count (re-seq #"(?m)^worktree " (sh "git" "-C" (str source) "worktree" "list" "--porcelain"))))
                  "shared checkout, foreign worktree and one run worktree"))))))))

(deftest an-own-clone-of-an-earlier-run-is-not-moved
  (with-env
    (fn [{:keys [source state]}]
      (prepare! R1)
      (let [place (fs/path state "workspaces" T R1 "ghq/github.com/boxp/example")]
        (fs/create-dirs (fs/parent place))
        (sh "git" "clone" "-q" (str source) (str place))
        (with-redefs [ticket-repos (fn [_] [])]
          (let [w (prepare! R2)]
            (is (empty? (:repo-worktrees w)))
            (is (fs/directory? (fs/path place ".git")))
            (is (str/includes? (workspace-prompt w) (str (run-workspace-dir T R1))) "but the next run is told where it is")))))))

(deftest a-linked-worktree-that-cannot-be-carried-stays-and-nothing-is-made
  (with-env
    (fn [{:keys [source state]}]
      (prepare! R1)
      (let [place (fs/path state "workspaces" T R1 "ghq/github.com/boxp/example")]
        (sh "git" "-C" (str source) "worktree" "add" "-q" "-b" "x" (str place) "HEAD")
        (spit (str (lock-path T)) (pr-str {:run-id R2 :ticket T}))
        (with-redefs [ticket-repos (fn [_] []) stale-process-hold (fn [& _] "process-active")]
          (let [w (prepare! R2)]
            (is (fs/exists? (fs/path place "a.txt")))
            (is (not (fs/exists? (fs/path state "workspaces" T R2 "ghq/github.com/boxp/example"))))
            (is (str/includes? (workspace-prompt w) "process-active"))))))))

;; ---------------------------------------------------------------------------
;; §8.3

(defn scratch-of [run] (:scratch-dir (prepare! run)))
(defn age! [hours] (swap! clock #(.plusSeconds % (* 3600 hours))))
(defn reclaim! [& [opts]] (reclaim-scratch! (merge {:stop? (constantly false) :gh-cache (atom {})} opts)))

(deftest scratch-is-offered-and-kept-for-the-tickets-next-run
  (with-env
    (fn [{:keys [scratch]}]
      (let [w (prepare! R1) dir (:scratch-dir w)]
        (is (= (str (fs/path scratch T)) dir))
        (is (str/includes? (workspace-prompt w) dir))
        (spit (str (fs/path dir "x.npy")) "data")
        (is (= dir (scratch-of R2)))
        (is (= "data" (slurp (str (fs/path dir "x.npy")))))))))

(deftest scratch-is-not-offered
  (doseq [[label redefs]
          {"on the PVC's own file system" {#'scratch-store (fn [] {:same-store? true :free (* 600 1073741824) :total (* 1900 1073741824)})}
           "below 20% + 20 GiB free" {#'scratch-store (fn [] {:same-store? false :free (* 399 1073741824) :total (* 1900 1073741824)})}
           "free space unknown" {#'scratch-store (fn [] {:same-store? false :free nil :total nil})}
           "file system unknown" {#'scratch-store (fn [] {:same-store? nil :free (* 600 1073741824) :total (* 1900 1073741824)})}
           "the measurement throws" {#'scratch-store (fn [] (throw (ex-info "x" {})))}
           "switched off" {#'scratch-enabled? (fn [] false)}}]
    (testing label
      (with-env
        (fn [{:keys [scratch]}]
          (with-redefs-fn redefs
            (fn []
              (let [w (prepare! R1)]
                (is (nil? (:scratch-dir w)))
                (is (not (str/includes? (workspace-prompt w) "CODEX_TASK_BOARD_SCRATCH_DIR")))
                (is (not (fs/exists? (fs/path scratch T))))))))))
    )
  (testing "exactly 20% + 20 GiB is enough"
    (is (true? (scratch-space-ok? {:same-store? false :free (* 400 1073741824) :total (* 1900 1073741824)}))))
  (testing "relief run and routes without the worktree skill"
    (with-env
      (fn [_]
        (is (nil? (:scratch-dir (binding [*capacity-relief-no-checkout?* true] (prepare! R1)))))
        (is (nil? (:scratch-dir (prepare-run-workspace! T R1))))))))

(deftest a-place-the-runner-did-not-make-is-neither-offered-nor-removed
  (doseq [[label make]
          {"no mark" (fn [d _] (fs/create-dirs d))
           "broken mark" (fn [d _] (fs/create-dirs d) (spit (str (fs/path d ".task-board-scratch.edn")) "{:ticket"))
           "another ticket's mark" (fn [d s] (fs/create-dirs d) (spit (str (fs/path d ".task-board-scratch.edn")) (pr-str {:ticket "BOXP-1" :root (str s) :last-used "2025-01-01T00:00:00Z"})))
           "another runner's mark" (fn [d _] (fs/create-dirs d) (spit (str (fs/path d ".task-board-scratch.edn")) (pr-str {:ticket T :root "/other" :last-used "2025-01-01T00:00:00Z"})))}]
    (testing label
      (with-env
        (fn [{:keys [scratch state]}]
          (let [d (fs/path scratch T)]
            (make d state)
            (spit (str (fs/path d "keep")) "k")
            (is (nil? (scratch-of R1)))
            (age! 100)
            (reclaim!)
            (is (= "k" (slurp (str (fs/path d "keep"))))))))))
  (testing "a symlink"
    (with-env
      (fn [{:keys [scratch dir]}]
        (let [target (fs/path dir "elsewhere")]
          (fs/create-dirs target) (fs/create-dirs scratch)
          (spit (str (fs/path target "keep")) "k")
          (fs/create-sym-link (fs/path scratch T) target)
          (is (nil? (scratch-of R1)))
          (age! 100) (reclaim!)
          (is (fs/exists? (fs/path target "keep"))))))))

(defn put! [d rel] (fs/create-dirs (fs/parent (fs/path d rel))) (spit (str (fs/path d rel)) "k"))

(deftest content-that-is-not-known-to-be-regenerable-is-kept
  (doseq [rel ["out.npy" "notes.md" "other/x.npy" "arrays/notes.md" "arrays/sub/model.pt" "frames/final.mp4"
               "venv/x/lib/a.py" "venv/pyvenv.cfg" "clones/readme.txt" "clones/plain/a.txt"]]
    (testing rel
      (with-env
        (fn [_]
          (let [d (scratch-of R1)]
            (put! d rel) (put! d "cache/ok")
            (age! 100) (reclaim!)
            (is (= "k" (slurp (str (fs/path d rel)))))
            (is (fs/exists? (fs/path d "cache/ok")) "the whole directory stays")
            (is (some #(str/includes? % "unknown-content path=") @logs)))))))
  (doseq [rel ["frames/a.png" "arrays/a.npy" "cache" "venv/x" "clones/x"]]
    (testing (str "a symlink at " rel)
      (with-env
        (fn [{:keys [dir]}]
          (let [d (scratch-of R1)]
            (fs/create-dirs (fs/parent (fs/path d rel)))
            (fs/create-sym-link (fs/path d rel) dir)
            (age! 100) (reclaim!)
            (is (fs/exists? (fs/path d rel) {:nofollow-links true}))))))))

(deftest unused-scratch-is-removed-after-six-hours
  (with-env
    (fn [{:keys [scratch dir]}]
      (let [d (scratch-of R1) outside (fs/path dir "outside")]
        (fs/create-dirs outside) (spit (str (fs/path outside "keep")) "k")
        (fs/create-dirs (fs/path d "cache/sdists-v9"))
        (spit (str (fs/path d "cache/sdists-v9/.git")) "")  ; uv's marker, not a checkout
        (put! d "arrays/a.npy") (put! d "frames/s1/0001.PNG") (put! d "venv/v/pyvenv.cfg") (put! d "venv/v/lib/x.py") (fs/create-dirs (fs/path d "empty/dir"))
        (fs/create-dirs (fs/path d "cache/ro")) (spit (str (fs/path d "cache/ro/f")) "x") (sh "chmod" "555" (str (fs/path d "cache/ro")))
        (fs/create-sym-link (fs/path d "cache/link") outside)
        (age! 5) (reclaim!)
        (is (fs/exists? (fs/path d "arrays/a.npy")) "five hours: kept")
        (age! 1) (reclaim! {:dry-run? true})
        (is (fs/exists? (fs/path d "arrays/a.npy")) "dry run: kept")
        (reclaim!)
        (is (not (fs/exists? d)))
        (is (empty? (fs/list-dir scratch)) "nothing is left behind")
        (is (= "k" (slurp (str (fs/path outside "keep")))) "a link's target is not followed")))))

(deftest scratch-in-use-or-not-regenerable-is-kept
  (doseq [[label setup]
          {"the ticket has a lock" (fn [_ _] (spit (str (lock-path T)) (pr-str {:ticket T :run-id R2})))
           "the lock cannot be read" (fn [_ _] (spit (str (lock-path T)) "{:ticket"))
           "protected ticket" (fn [_ _] (reset! protected #{T}))
           "uncommitted change in a clone" (fn [{:keys [source]} d] (sh "git" "clone" "-q" (str source) (str (fs/path d "clones/c")))
                                             (sh "git" "-C" (str (fs/path d "clones/c")) "remote" "set-url" "origin" "https://github.com/boxp/example.git")
                                             (spit (str (fs/path d "clones/c/new")) "x"))
           "commit that is not on GitHub" (fn [{:keys [source]} d] (reset! on-github false)
                                            (sh "git" "clone" "-q" (str source) (str (fs/path d "clones/c")))
                                            (sh "git" "-C" (str (fs/path d "clones/c")) "remote" "set-url" "origin" "https://github.com/boxp/example.git"))
           "ignored file nobody knows" (fn [{:keys [source]} d] (sh "git" "clone" "-q" (str source) (str (fs/path d "clones/c")))
                                        (sh "git" "-C" (str (fs/path d "clones/c")) "remote" "set-url" "origin" "https://github.com/boxp/example.git")
                                        (spit (str (fs/path d "clones/c/.git/info/exclude")) "notes.txt\n")
                                        (put! d "clones/c/notes.txt"))
           "bare repository" (fn [{:keys [source]} d] (sh "git" "clone" "-q" "--bare" (str source) (str (fs/path d "cache/b.git"))))
           "linked worktree of a shared checkout" (fn [{:keys [source]} d] (sh "git" "-C" (str source) "worktree" "add" "-q" "-b" "y" (str (fs/path d "clones/w")) "HEAD"))
           "broken .git" (fn [_ d] (fs/create-dirs (fs/path d "clones/c")) (spit (str (fs/path d "clones/c/.git")) "gitdir: /nowhere"))}]
    (testing label
      (with-env
        (fn [env]
          (let [d (scratch-of R1)]
            (put! d "cache/keep")
            (setup env d)
            (age! 100) (reclaim!)
            (is (= "k" (slurp (str (fs/path d "cache/keep"))))))))))
  (testing "a process works in it, or the scan fails"
    (doseq [hold ["process-active" "process-scan-unavailable"]]
      (with-env
        (fn [_]
          (let [d (scratch-of R1)]
            (age! 100)
            (with-redefs [stale-process-hold (fn [& _] hold)] (reclaim!))
            (is (fs/exists? d)))))))
  (testing "a clean clone whose commits are on GitHub goes"
    (with-env
      (fn [{:keys [source]}]
        (let [d (scratch-of R1)]
          (sh "git" "clone" "-q" (str source) (str (fs/path d "clones/c")))
          (sh "git" "-C" (str (fs/path d "clones/c")) "remote" "set-url" "origin" "https://github.com/boxp/example.git")
          (age! 100) (reclaim!)
          (is (not (fs/exists? d))))))))

(deftest an-open-file-counts-as-use
  ;; The real process scan: a live process whose cwd is elsewhere holds a file open.
  (let [real-hold stale-process-hold]
    (with-env
      (fn [_]
        (let [d (scratch-of R1) f (str (fs/path d "cache/open.bin"))]
          (put! d "cache/open.bin")
          (age! 100)
          (let [proc (p/process ["bash" "-c" "exec 9<\"$F\"; echo ready; exec sleep 60"] {:dir "/" :extra-env {"F" f} :out :stream})]
            (try
              (.readLine (java.io.BufferedReader. (java.io.InputStreamReader. (:out proc))))
              (with-redefs [stale-process-hold real-hold] (reclaim!))
              (is (fs/exists? f))
              (finally (p/destroy-tree proc)))))))))

(deftest a-leftover-of-an-interrupted-removal-is-finished
  (with-env
    (fn [{:keys [scratch state]}]
      (scratch-of R1)
      (let [mark (fn [d m] (put! d "cache/f") (when m (spit (str (fs/path d ".task-board-scratch.edn")) (pr-str m))))
            trash #(fs/path scratch (str ".trash-" T "-" %))
            other (fs/path scratch ".trash-other")]
        (mark (trash 1) {:ticket T :root (str state) :last-used "2025-01-01T00:00:00Z"})
        (mark (trash 2) nil)
        (mark (trash 3) {:ticket "BOXP-1" :root (str state)})
        (mark (trash 4) {:ticket T :root "/other"})
        (mark other nil)
        (reclaim!)
        (is (not (fs/exists? (trash 1))))
        (doseq [d [(trash 2) (trash 3) (trash 4) other]] (is (fs/exists? (fs/path d "cache/f")) (str d)))
        (is (fs/exists? (fs/path scratch T)))))))

(deftest the-mark-goes-last
  (with-env
    (fn [{:keys [scratch]}]
      (let [d (scratch-of R1) real fs/delete-tree]
        (put! d "cache/f") (age! 100)
        (with-redefs [fs/delete-tree (fn [p & more] (apply real p more) (throw (ex-info "interrupted" {})))] (reclaim!))
        (is (not (fs/exists? d)))
        (is (= 1 (count (fs/list-dir scratch))) "the leftover")
        (with-redefs [fs/delete-tree real] (reclaim!))
        (is (empty? (fs/list-dir scratch)) "the next pass can still prove it is ours")))))

(deftest the-run-end-refreshes-the-last-use
  (with-env
    (fn [_]
      (let [d (scratch-of R1)]
        (age! 5)
        (finish-scratch! T R1 d)
        (is (some #(str/includes? % "scratch: run-end") @logs))
        (age! 5) (reclaim!)
        (is (fs/exists? d))
        (age! 1) (reclaim!)
        (is (not (fs/exists? d)))))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (pos? (+ fail error)) 1 0)))
