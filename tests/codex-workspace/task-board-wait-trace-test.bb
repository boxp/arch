#!/usr/bin/env bb
;; BOXP-883: replay the operation sequences generated from the Lean model of the Waiting
;; lane (tests/codex-workspace/wait-model/) against the runner's real functions and
;; compare, after every operation, the card's lane and assignee, the wait record's state,
;; whether the card is at the record's revision or its hand-back revision, the runs
;; started and the Owner notifications recorded.
;;
;;   bb tests/codex-workspace/task-board-wait-trace-test.bb [--traces FILE] [--runner FILE] [--max-report N] [--jobs N]
;;
;; Every file is written under a fresh temporary directory. The loaded runner does not
;; read the process environment (`env` is replaced), so a real root or vault configured
;; in the shell is never touched. Event recording is replaced by a counter.
(require '[babashka.fs :as fs] '[babashka.process] '[clojure.edn :as edn] '[clojure.string :as str])

(def args (vec *command-line-args*))
(defn arg [flag default] (or (second (drop-while #(not= flag %) args)) default))
(def here (-> *file* fs/canonicalize fs/parent))
(def traces-file (arg "--traces" (str (fs/path here "wait-model" "wait-traces.txt.gz"))))

(defn read-traces [path]
  (if (str/ends-with? (str path) ".gz")
    (with-open [in (java.util.zip.GZIPInputStream. (java.io.FileInputStream. (str path)))]
      (slurp in))
    (slurp path)))
(def runner-file (arg "--runner" (str (fs/path (fs/parent (fs/parent here)) "docker" "codex-workspace" "task-board" "task_board_runner.bb"))))
(def max-report (parse-long (arg "--max-report" "5")))

(when-let [hooks (seq (filter #(str/starts-with? % "CODEX_TASK_BOARD_TEST_") (keys (System/getenv))))]
  (binding [*out* *err*] (println "refusing to run with runner test hooks in the environment:" hooks))
  (System/exit 2))

(System/setProperty "babashka.file" "/nonexistent/load-runner.bb")
(load-file runner-file)

;; ---------------------------------------------------------------------------
;; The world: a temporary root and vault, a clock moved by the sequence (one model
;; unit = one hour), ticket T = BOXP-1 and its dependency D = BOXP-2.

;; BOXP-903: under /dev/shm when it is writable (the replay writes small files on every step).
(def tmp (str (if (and (fs/directory? "/dev/shm") (fs/writable? "/dev/shm"))
                 (fs/create-temp-dir {:dir "/dev/shm" :prefix "task-board-wait-trace-"})
                 (fs/create-temp-dir {:prefix "task-board-wait-trace-"}))))
(def base (java.time.Instant/parse "2026-01-01T00:00:00Z"))
(def clock (atom 0))
(def runs (atom 0))
(def notices (atom 0))
(def crash-at (atom nil))
;; BOXP-903: the model's `F` turns CODEX_TASK_BOARD_BLOCKED_OWNER_ONLY on for the rest of the sequence.
(def owner-only (atom false))
;; BOXP-1273: T's card line and lane while the sync has it off the board (`lo` ... `fo`).
(def lost (atom nil))
(def T "BOXP-1")
(def D "BOXP-2")
(def agent "claude-opus")

(alter-var-root #'env (constantly (fn [k default] (if (and (= k "CODEX_TASK_BOARD_BLOCKED_OWNER_ONLY") @owner-only) "on" default))))
(alter-var-root #'root (constantly (fn [] (str tmp "/root"))))
(alter-var-root #'vault (constantly (fn [] (str tmp "/vault"))))
(alter-var-root #'now (constantly (fn [] (.plusSeconds base (* 3600 @clock)))))
(alter-var-root #'log! (constantly (fn [& _] nil)))
;; Revisions are unique by a counter: the runner's time+16-bit random rev can collide
;; once in ~170k steps inside one millisecond, which would read as a false mismatch.
(def rev-counter (atom 0))
(alter-var-root #'new-rev (constantly (fn [] (str (Long/toString (swap! rev-counter inc) 36) "-0000"))))
(alter-var-root #'record-wait-event! (constantly (fn [& _] (swap! notices inc) nil)))
(alter-var-root #'wait-fire-checkpoint!
                (constantly (fn [stage] (when (= stage @crash-at) (throw (ex-info "crash" {:type ::crash}))))))

(defn ticket-text [id status assignee rev]
  (str "---\nid: " id "\nstatus: " status "\nassignee: " assignee "\nboard_rev: " rev
       "\n---\n\n# " id "\n\n## Notes\n\n"))

(defn card [id title status assignee rev]
  (str "- [ ] [[Tickets/" id "|" id ": " title "]] #ticket status::" status " assignee::" assignee " rev::" rev))

(defn reset-world! []
  (assert (str/starts-with? (str (root)) tmp))
  (fs/delete-tree (str tmp "/root"))
  (fs/delete-tree (str tmp "/vault"))
  (reset! clock 0) (reset! runs 0) (reset! notices 0) (reset! crash-at nil) (reset! owner-only false) (reset! lost nil)
  (reset! waiting-orphans {})
  (ensure-root!)
  (fs/create-dirs (str tmp "/vault/Tickets"))
  (fs/create-dirs (str tmp "/vault/Boards"))
  (spit (str (ticket-path T)) (ticket-text T "blocked" "boxp" "r0"))
  (spit (str (ticket-path D)) (ticket-text D "in-progress" "boxp" "d0"))
  (spit (str (board-path))
        (str/join "\n" ["# Task Board" "" "## Backlog" "" "## Ready" "" "## In Progress" ""
                        (card D "dep" "in-progress" "boxp" "d0") "" "## Waiting" "" "## Blocked" ""
                        (card T "target" "blocked" "boxp" "r0") "" "## Done" "" ""])))

(defn card-of [id] (first (board-cards-of id)))

(defn owner-move! [status]
  (let [c (card-of T)
        assignee (case status "ready" agent "blocked" "boxp" (attr-value (:line c) "assignee"))
        rev (new-rev)]
    (move-card! T status assignee rev)
    (update-frontmatter! T {:status status :assignee assignee :board_rev rev})))

(defn refused [f]
  (try (f) (catch clojure.lang.ExceptionInfo e
             (when-not (= :wait-refused (:type (ex-data e))) (throw e)))))

(defn crash-sweep! [stage]
  ;; One sweep of the record only, stopped at `stage` (the model's crashA / crashB).
  (reset! crash-at stage)
  (try
    (with-ticket-lock-guard T
      (fn [] (with-recheck-lock
               (fn [] (let [r (get (read-rechecks) T)]
                        (when (wait-valid? r) (sweep-wait-record! T r)))))))
    (catch clojure.lang.ExceptionInfo e
      (when-not (= ::crash (:type (ex-data e))) (throw e)))
    (finally (reset! crash-at nil))))

(defn reserve! [kind]
  (let [at (str (.plusSeconds (now) 3600)) dl (str (.plusSeconds (now) (* 3 3600)))]
    (refused #(wait-reserve! T (merge {:assignee agent :by "trace"}
                                      (case kind
                                        "t" {:until at}
                                        "d" {:for D :deadline dl}
                                        "b" {:until at :for D :deadline dl}))))))

;; BOXP-903 R6': the sync puts the card and the frontmatter back on the line they had
;; before the reservation (`rb`), and later back on the record's Waiting line (`rr`).
;; Only while the record is pending and the card is on its Waiting line (`rb`), or on the
;; line before the reservation (`rr`), as in the model; otherwise nothing changes.
(defn sync-line! [[status assignee rev] extra]
  (move-card! T status assignee rev extra)
  (update-frontmatter! T {:status status :assignee assignee :board_rev rev}))

(defn rollback! []
  (let [r (with-recheck-lock #(get (read-rechecks) T)) c (card-of T)]
    (when (and (= :pending (:state r)) (:from r) (= "waiting" (:status c)) (= (:board-rev r) (card-rev c))
               (= agent (attr-value (:line c) "assignee")))
      (sync-line! (get-in r [:from :card]) nil))))

(defn restore! []
  (let [r (with-recheck-lock #(get (read-rechecks) T)) c (card-of T)]
    (when (and (= :pending (:state r)) (:from r)
               (= (get-in r [:from :card]) [(:status c) (attr-value (:line c) "assignee") (card-rev c)]))
      (sync-line! ["waiting" (:resume-assignee r) (:board-rev r)] {"wait" (wait-summary r)}))))

;; BOXP-1273 R6'': the sync delivers a board without T's card (`lo`, only while the record
;; is valid, as in the model) and later puts the same line back under its lane (`fo`).
;; The frontmatter keeps its line.
(defn lose! []
  (when (and (nil? @lost) (wait-valid? (with-recheck-lock #(get (read-rechecks) T))))
    (let [{:keys [line lane]} (card-of T)]
      (reset! lost {:line line :lane lane})
      (spit (str (board-path)) (str/join "\n" (remove #{line} (str/split-lines (slurp (str (board-path))))))))))

(defn found! []
  (when-let [{:keys [line lane]} @lost]
    (let [heading (str "## " lane)]
      (spit (str (board-path)) (str/join "\n" (mapcat #(if (= heading %) [% "" line] [%])
                                                     (str/split-lines (slurp (str (board-path)))))))
      (reset! lost nil))))

;; Operations on a card the model blocks while the card is off the board.
(def card-evs #{"Rt" "Rd" "Rb" "or" "ob" "ow" "S" "E" "C" "rb" "rr"})

(defn apply-ev! [ev]
  (case (if (and @lost (card-evs ev)) "none" ev)
    "none" nil
    "lo" (lose!)
    "fo" (found!)
    ("Rt" "Rd" "Rb") (reserve! (subs ev 1))
    "t" (swap! clock inc)
    "D" (let [rev (new-rev)]
          (move-card! D "done" "boxp" rev)
          (update-frontmatter! D {:status "done" :board_rev rev}))
    "s" (sweep-waits!)
    "xa" (crash-sweep! :write-ahead)
    "xb" (crash-sweep! :lane)
    "or" (owner-move! "ready")
    "ob" (owner-move! "blocked")
    "ow" (owner-move! "waiting")
    ;; The start transition of process-card!: candidate check, record consumption,
    ;; then the lane (the card keeps its revision).
    "S" (let [c (card-of T) fm (ticket-frontmatter T)]
          ;; Ready and Waiting cards are offered to the start (the model starts from Ready
          ;; only); resuming an In Progress card is another path, outside the model.
          (when (and (#{"ready" "waiting"} (:status c)) (= :implement (candidate-action c (attr-value (:line c) "assignee"))))
            (consume-recheck! T (:board_rev fm) "run")
            (move-card! T "in-progress")
            (update-frontmatter! T {:status "in-progress"})
            (swap! runs inc)))
    "E" (when (= "in-progress" (:status (card-of T))) (owner-move! "blocked"))
    "C" (refused #(wait-cancel! T "trace" "blocked"))
    "F" (reset! owner-only true)
    "rb" (rollback!)
    "rr" (restore!)))

(def lane-letter {"ready" "R" "in-progress" "P" "waiting" "W" "blocked" "B"})
(def state-letter {:pending "p" :firing "f" :fired "F" :consumed "c" :expired "e" :superseded "s" :cancelled "x"})

(defn observe []
  (let [c (card-of T)
        r (with-recheck-lock #(get (read-rechecks) T))
        rev (card-rev c)]
    (if @lost
      (str "L" (if c "?" "") "-" (if r (state-letter (:state r) "?") "-") "-" @runs @notices)
    (str (get lane-letter (:status c) "?")
         (case (attr-value (:line c) "assignee") "boxp" "b" "claude-opus" "a" "?")
         (if r (state-letter (:state r) "?") "-")
         (cond (nil? r) "-" (= rev (:board-rev r)) "r" (= rev (:fired-rev r)) "f"
               (= rev (get-in r [:from :card 2])) "o" :else "-")
         @runs @notices))))

(defn replay-line [line]
  (let [[evs exp] (str/split line #"\|")
        evs (str/split evs #",") exp (str/split exp #",")]
    (assert (= (count evs) (count exp)) (str "malformed line: " line))
    (reset-world!)
    (loop [i 0]
      (when (< i (count evs))
        (let [o (try (apply-ev! (nth evs i)) (observe)
                     (catch Exception e (str "exception: " (.getMessage e))))]
          (if (= o (nth exp i))
            (recur (inc i))
            {:trace (str/join "," (take (inc i) evs)) :expected (nth exp i) :actual o}))))))

;; BOXP-903: the sequences are split into shards replayed by child processes in parallel
;; (`--jobs N`, default the number of processors up to 4), so the doubled sequence file
;; stays inside the CI step's time limit. Every child has its own temporary directory and
;; replays the lines whose index is k modulo N; the parent adds up the children's results.
;; `--jobs 1` replays in this process as before.
(def shard (when-let [s (arg "--shard" nil)] (mapv parse-long (str/split s #"/"))))
(def jobs (or (some-> (arg "--jobs" nil) parse-long)
              (min 4 (.availableProcessors (Runtime/getRuntime)))))

(defn replay-lines [lines]
  (let [bad (vec (keep replay-line lines))
        steps (reduce + (map #(inc (count (filter #{\,} (first (str/split % #"\|"))))) lines))]
    {:traces (count lines) :steps steps :bad bad}))

(defn report-and-exit [{:keys [traces steps bad]} t0]
  (fs/delete-tree tmp)
  (assert (pos? traces) "no traces")
  (doseq [b (take max-report (sort-by (comp count :trace) bad))]
    (println "MISMATCH" (pr-str b)))
  (println (pr-str {:traces traces :steps steps :mismatches (count bad)
                    :seconds (/ (- (System/currentTimeMillis) t0) 1000.0)}))
  (System/exit (if (seq bad) 1 0)))

(let [t0 (System/currentTimeMillis)
      all (remove str/blank? (str/split-lines (read-traces traces-file)))]
  (cond
    shard
    (let [[k n] shard
          mine (keep-indexed (fn [i l] (when (= k (mod i n)) l)) all)
          r (replay-lines mine)]
      (fs/delete-tree tmp)
      ;; The child prints one EDN map; at most max-report mismatches are carried back.
      (prn (update r :bad #(vec (take max-report (sort-by (comp count :trace) %)))))
      (System/exit 0))

    (<= jobs 1)
    (report-and-exit (replay-lines all) t0)

    :else
    (let [self (str (fs/canonicalize *file*))
          procs (doall
                 (for [k (range jobs)]
                   (babashka.process/process
                    ["bb" self "--traces" (str traces-file) "--runner" (str runner-file)
                     "--max-report" (str max-report) "--shard" (str k "/" jobs)]
                    {:out :string :err :inherit})))
          results (for [p procs]
                    (let [{:keys [exit out]} @p]
                      (assert (zero? exit) (str "a replay shard failed with exit " exit))
                      (edn/read-string (last (remove str/blank? (str/split-lines out))))))
          total (reduce (fn [a r] (-> a (update :traces + (:traces r)) (update :steps + (:steps r))
                                      (update :bad into (:bad r))))
                        {:traces 0 :steps 0 :bad []} results)]
      (assert (= (:traces total) (count all)) "the shards did not replay every sequence")
      (report-and-exit total t0))))
