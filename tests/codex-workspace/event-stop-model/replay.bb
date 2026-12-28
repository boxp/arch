#!/usr/bin/env bb
(require '[babashka.fs :as fs] '[clojure.string :as str])
(def here (fs/parent (fs/absolutize *file*)))
(load-file (str (fs/path here "../../../docker/codex-workspace/task-board/task_board_events.bb")))
(require '[task-board-events :as ev])
(defn submit! [kind]
  (let [run? (str/starts-with? kind "runner")
        key (last kind)
        run-id (when run? (str key))]
    (spit (ev/ticket-path "BOXP-1") (str "---\nid: BOXP-1\nrun_epoch: epoch" key "\n---\n"))
    (ev/record-event! {:event-id (str "BOXP-1-" (or run-id (random-uuid)) "-blocked")
                       :ticket-id "BOXP-1" :run-id run-id :from-status "in-progress" :to-status "blocked"
                       :source (if run? "task-board-runner" "board-diff")})))

(defn check! [expected message]
  (let [actual (count (ev/all-events))]
    (when-not (= expected actual)
      (throw (ex-info message {:expected expected :actual actual})))))

(fs/with-temp-dir [dir {:prefix "stop-replay-" :dir (or (System/getenv "TMPDIR") (System/getProperty "java.io.tmpdir"))}]
  (with-redefs [ev/root (constantly (str (fs/path dir "state")))
                ev/vault (constantly (str (fs/path dir "vault")))
                ev/log! (fn [_])]
    (fs/create-dirs (fs/parent (ev/ticket-path "BOXP-1")))
    (doseq [line (str/split-lines (slurp (str (fs/path here "cases.txt"))))
            :let [parts (str/split line #" ")]]
      (fs/delete-tree (ev/root))
      (doseq [op (butlast parts)] (submit! op))
      (check! (parse-long (last parts)) line))
    (fs/delete-tree (ev/root))
    ;; The second run starts from Blocked. Notes can change between the
    ;; runner recording it and the dispatcher observing the lane change.
    (let [board (fs/path (ev/vault) "Boards" "Task Board.md")
          lane! (fn [lane]
                  (spit (str board) (str "## " lane "\n- [[Tickets/BOXP-1363|test]]\n"))
                  (ev/detect-lane-changes!))]
      (fs/create-dirs (fs/parent board))
      (doseq [[id from at question]
              [["20261222T025907Z-ac418e2b-3455-432d-b328-1d5b12303ab1" "ready" "03:06:49" "動画の採否"]
               ["20261222T031043Z-4d89abd9-6b74-40bb-a815-8cb58e86866b" "blocked" "03:12:20" "原画再送の可否"]]]
        (with-redefs [ev/now #(java.time.Instant/parse (str "2026-12-22T" at "Z"))]
          (lane! "In Progress")
          (spit (ev/ticket-path "BOXP-1363") (str "---\nrun_epoch: re-" (random-uuid) "\n---\n" question))
          (ev/record-run-event! "BOXP-1363" id from "blocked" "blocked")
          (spit (ev/ticket-path "BOXP-1363") "\n追記" :append true)
          (lane! "Blocked")
          (ev/record-run-event! "BOXP-1363" id from "blocked" "blocked"))))
    (check! 2 "BOXP-1363 decisions")
    (fs/delete-tree (ev/root))
    (submit! "diffA")
    (let [later (.plusSeconds (ev/now) 950)]
      (with-redefs [ev/now (constantly later)] (submit! "runnerA")))
    (check! 1 "late runner after diff")
    (submit! "runnerB")
    (ev/record-run-event! "BOXP-1" "A" "ready" "blocked" "blocked")
    (check! 2 "retry of the diff-first run after the epoch changed")
    (fs/delete-tree (ev/root))
    ;; A manual move back to Blocked has no new run, so its epoch is unchanged.
    ;; Outside the window it is a new stop; the runner's late retry is not.
    (submit! "runnerA")
    (submit! "diffA")
    (check! 1 "diff of the same stop inside the window")
    (let [later (.plusSeconds (ev/now) 950)]
      (with-redefs [ev/now (constantly later)]
        (submit! "diffA")
        (check! 2 "manual return to Blocked with the old epoch after the window")
        (submit! "diffA")
        (submit! "runnerA")
        (check! 2 "repeat of the manual stop and late runner retry")))
    (fs/delete-tree (ev/root))
    (fs/create-dirs (ev/done-dir))
    (spit (str (fs/path (ev/done-dir) "BOXP-1-A-blocked.edn"))
          (pr-str {:event-id "BOXP-1-A-blocked" :ticket-id "BOXP-1" :run-id "A" :to-status "blocked"
                   :created-at (ev/now-str)}))
    (submit! "runnerA")
    (check! 1 "legacy delivered run")
    (submit! "runnerB")
    (check! 2 "new run after legacy event")
    (fs/delete-tree (ev/root))
    (doseq [run ["A" "B"]]
      (ev/record-run-event! "BOXP-1" run "in-progress" "done" "done")
      (ev/record-run-event! "BOXP-1" run "in-progress" "waiting" "waiting")
      (ev/record-fallback-waiting-event! "BOXP-1" run "in-progress"))
    (check! 2 "Done and explicit fallback Waiting keep their original windows")))
(println "event stop replay passed")
