#!/usr/bin/env bb
;; BOXP-1516: Linux detects fcntl lock cycles per process, not per thread. Two runner
;; processes whose threads can all make progress may still get "Resource deadlock ..."
;; from FileChannel.lock, and the run that got it ended without counting its gate failure.
;; Spec: vault Projects/task-board-gate-budget/spec.md ("lock の待ち").
;;
;;   bb tests/codex-workspace/task-board-lock-false-deadlock-test.bb
;;
;; Process A: the heartbeat thread holds ticket guard A, the run thread waits for the budget lock.
;; Process B: holds the budget lock (reservation) and asks for ticket guard A.
(require '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.string :as str])

(def self (str (fs/canonicalize *file*)))
(def runner-file (str (fs/path (fs/parent (fs/parent (fs/parent self))) "docker" "codex-workspace" "task-board" "task_board_runner.bb")))
(def ticket "BOXP-1")
(def wait-ms 20000)

(defn wait-for [what pred]
  (let [end (+ (System/currentTimeMillis) wait-ms)]
    (loop []
      (cond (pred) true
            (> (System/currentTimeMillis) end) (throw (ex-info (str "timed out waiting for " what) {}))
            :else (do (Thread/sleep 10) (recur))))))

(defn blocked-on-lock?
  "/proc/locks lists a blocked fcntl request as `N: -> POSIX ADVISORY WRITE <pid> ...`.
  Read with cat: Babashka's slurp gets EINVAL on this file."
  [pid]
  (some #(re-find (re-pattern (str "-> POSIX\\s+ADVISORY\\s+WRITE\\s+" pid "\\s")) %)
        (str/split-lines (:out (p/sh "cat" "/proc/locks")))))

(let [[role dir] *command-line-args*
      signal (fn [n] (fs/file (fs/path dir n)))
      signalled? (fn [n] (fs/exists? (signal n)))
      signal! (fn [n v] (let [tmp (signal (str n ".tmp"))] (spit tmp (str v)) (fs/move tmp (signal n))))]
  (when role
    (System/setProperty "babashka.file" "/nonexistent/load-runner.bb")
    (load-file runner-file)
    (alter-var-root (resolve 'root) (constantly (constantly (str (fs/path dir "root"))))))
  (case role
    "a"
    (let [guard (resolve 'with-ticket-lock-guard)
          budget (resolve 'with-gate-failure-budget-lock)
          heartbeat (future (guard ticket (fn []
                                            (signal! "guard-held" "")
                                            (wait-for "B asking for the guard" #(signalled? "b-asks"))
                                            ;; Keep it long enough that B has to wait for it.
                                            (Thread/sleep 500))))
          run (future (wait-for "both first locks" #(and (signalled? "guard-held") (signalled? "budget-held")))
                      (signal! "a-pid" (.pid (java.lang.ProcessHandle/current)))
                      (budget (constantly nil)))]
      @heartbeat @run
      (println "ok"))

    "b"
    (do ((resolve 'with-gate-failure-budget-lock)
         (fn []
           (signal! "budget-held" "")
           (wait-for "A's pid" #(signalled? "a-pid"))
           (wait-for "A blocked on the budget lock" #(blocked-on-lock? (slurp (signal "a-pid"))))
           (signal! "b-asks" "")
           ((resolve 'with-ticket-lock-guard) ticket (constantly nil))))
        (println "ok"))

    ;; No role: the test itself.
    (let [tmp (str (fs/create-temp-dir {:prefix "task-board-false-deadlock-"}))
          failed (atom 0)
          check (fn [label ok? detail]
                  (println (str (if ok? "PASS: " "FAIL: ") label (when-not ok? (str " " detail))))
                  (when-not ok? (swap! failed inc)))]
      (try
        (let [start (fn [r] (p/process {:out :string :err :string} "bb" self r tmp))
              procs (mapv start ["a" "b"])
              results (mapv deref procs)]
          (doseq [[r {:keys [exit out err]}] (map vector ["A" "B"] results)]
            (check (str "process " r " gets its locks although the kernel reports a cycle")
                   (and (zero? exit) (= "ok" (str/trim out)))
                   (str "exit=" exit "\n" out err))))

        (System/setProperty "babashka.file" "/nonexistent/load-runner.bb")
        (load-file runner-file)
        (if-let [retry (resolve 'retry-false-deadlock)]
          (let [run (fn [limit-ms message fail-times]
                      (let [calls (atom 0)
                            r (try (retry limit-ms #(if (<= (swap! calls inc) fail-times)
                                                      (throw (java.io.IOException. message))
                                                      :locked))
                                   (catch java.io.IOException e (.getMessage e)))]
                        [r @calls]))
                [waited waited-calls] (run 5000 "Resource deadlock avoided" 3)
                [gave-up gave-up-calls] (run 100 "Resource deadlock would occur" Long/MAX_VALUE)
                other (run 5000 "No locks available" Long/MAX_VALUE)]
            (check "a reported deadlock is waited out" (= [:locked 4] [waited waited-calls]) [waited waited-calls])
            (check "a deadlock that lasts past the limit is still an error"
                   (and (= "Resource deadlock would occur" gave-up) (> gave-up-calls 1)) [gave-up gave-up-calls])
            (check "any other lock error is not retried" (= ["No locks available" 1] other) other))
          (check "retry-false-deadlock exists" false ""))
        (finally (fs/delete-tree tmp)))
      (System/exit (if (zero? @failed) 0 1)))))
