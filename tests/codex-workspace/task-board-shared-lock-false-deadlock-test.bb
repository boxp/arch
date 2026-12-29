#!/usr/bin/env bb
;; BOXP-1518: the false fcntl deadlock of BOXP-1516 at the shared locks outside runner/.
;; Spec: vault Projects/task-board-gate-budget/spec.md ("lock の待ち", the table).
;;
;;   bb tests/codex-workspace/task-board-shared-lock-false-deadlock-test.bb
;;
;; In every case process B holds lock M and is blocked on lock G, which a thread of process A
;; holds; another thread of A then asks for M. Every thread can go on, but the kernel sees
;; A -> B -> A and refuses A's request.
(require '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.string :as str])

(def self (str (fs/canonicalize *file*)))
(def module-dir (fs/path (fs/parent (fs/parent (fs/parent self))) "docker" "codex-workspace" "task-board"))
(def ticket "BOXP-1")
(def wait-ms 20000)

(defn load-runner! [dir]
  (System/setProperty "babashka.file" "/nonexistent/load-runner.bb")
  (load-file (str (fs/path module-dir "task_board_runner.bb")))
  (doseq [[sym sub] [['root "root"] ['vault "vault"]]]
    (alter-var-root (resolve sym) (constantly (constantly (str (fs/path dir sub))))))
  (doseq [module ['events-module-loaded? 'todo-module-loaded? 'subscription-module-loaded?]]
    (when-not @@(resolve module) (throw (ex-info (str module " failed") {}))))
  (alter-var-root (resolve 'task-board-events/root) (constantly (constantly (str (fs/path dir "root"))))))

(defn locks
  "Lock name -> function taking the body, through the production functions."
  [dir]
  (let [call (fn [sym & args] (fn [f] (apply (resolve sym) (concat args [f]))))
        ticket-file (fs/path dir "vault" "Tickets" (str ticket ".md"))
        board-file (fs/path dir "vault" "Boards" "Task Board.md")]
    {:guard (call 'with-ticket-lock-guard ticket)
     :events (call 'task-board-events/with-event-record-lock)
     :usage (call 'ai-subscription-usage/with-snapshot-file-lock (fs/path dir "root" "claude.json"))
     :ticket (call 'task-board-todos/with-lock ticket-file)
     :board (call 'task-board-todos/with-lock board-file)
     ;; What the helper takes: only the locks in the temp dir.
     :ticket-local (call 'task-board-todos/with-local-lock ticket-file)
     :board-local (call 'task-board-todos/with-local-lock board-file)}))

(def cases
  {"events" {:label "the event outbox lock" :g :guard :a-asks :events :m :events :b-asks :guard}
   "usage" {:label "the usage snapshot lock" :g :guard :a-asks :usage :m :usage :b-asks :guard}
   "ticket" {:label "the shared ticket lock" :g :guard :a-asks :ticket :m :ticket :b-asks :guard}
   ;; B is a helper: one thread, board then ticket. A is the runner's create! beside a ticket write.
   "board" {:label "the temp-dir board lock" :g :ticket :a-asks :board :m :board-local :b-asks :ticket-local :nested? true}})

(defn wait-for [what pred]
  (let [end (+ (System/currentTimeMillis) wait-ms)]
    (loop []
      (cond (pred) true
            (> (System/currentTimeMillis) end) (throw (ex-info (str "timed out waiting for " what) {}))
            :else (do (Thread/sleep 10) (recur))))))

(defn blocked-on-lock?
  "Read with cat: Babashka's slurp gets EINVAL on /proc/locks."
  [pid]
  (some #(re-find (re-pattern (str "-> POSIX\\s+ADVISORY\\s+WRITE\\s+" pid "\\s")) %)
        (str/split-lines (:out (p/sh "cat" "/proc/locks")))))

(defn run-role [role case-name dir]
  (load-runner! dir)
  (let [{:keys [g a-asks m b-asks nested?]} (get cases case-name)
        lock (locks dir)
        signal (fn [n] (fs/file (fs/path dir n)))
        signalled? (fn [n] (fs/exists? (signal n)))
        signal! (fn [n v] (let [tmp (signal (str n ".tmp"))] (spit tmp (str v)) (fs/move tmp (signal n))))
        ;; Keep a first lock until A has asked for M, and long enough that A has to wait.
        hold (fn [] (wait-for "A asking for M" #(signalled? "a-asks")) (Thread/sleep 500))
        ask-g (fn []
                (wait-for "both first locks" #(and (signalled? "g-held") (signalled? "m-held")))
                (signal! "b-pid" (.pid (java.lang.ProcessHandle/current)))
                ((lock b-asks) (constantly nil)))]
    (case role
      "a" (let [holder (future ((lock g) (fn [] (signal! "g-held" "") (hold))))
                asker (future (wait-for "B's pid" #(signalled? "b-pid"))
                              (wait-for "B blocked on G" #(blocked-on-lock? (slurp (signal "b-pid"))))
                              (signal! "a-asks" "")
                              ((lock a-asks) (constantly nil)))]
            @holder @asker)
      "b" (if nested?
            ((lock m) (fn [] (signal! "m-held" "") (ask-g)))
            (let [holder (future ((lock m) (fn [] (signal! "m-held" "") (hold))))
                  asker (future (ask-g))]
              @holder @asker)))
    (println "ok")))

(defn run-case [case-name]
  (let [dir (str (fs/create-temp-dir {:prefix "task-board-shared-lock-"}))
        tmp (fs/path dir "tmp")]
    (try
      (doseq [d ["root" "vault/Tickets" "vault/Boards" "tmp"]] (fs/create-dirs (fs/path dir d)))
      (->> ["a" "b"]
           (mapv #(p/process {:out :string :err :string} "bb" (str "-Djava.io.tmpdir=" tmp) self % case-name dir))
           (mapv deref)
           (mapv (fn [r {:keys [exit out err]}]
                   [(str "process " r " passes " (:label (get cases case-name)))
                    (and (zero? exit) (= "ok" (last (str/split-lines (str/trim out)))))
                    (str "exit=" exit "\n" out err)])
                 ["A" "B"]))
      (finally (fs/delete-tree dir)))))

(defn retry-checks
  "Each module has its own copy, because each is also loaded alone."
  [ns-name]
  (if-let [retry (resolve (symbol ns-name "retry-false-deadlock"))]
    (let [run (fn [limit-ms message fail-times]
                (let [calls (atom 0)
                      r (try (retry limit-ms #(if (<= (swap! calls inc) fail-times)
                                                (throw (java.io.IOException. message))
                                                :locked))
                             (catch java.io.IOException e (.getMessage e)))]
                  [r @calls]))
          waited (run 5000 "Resource deadlock avoided" 3)
          [gave-up gave-up-calls] (run 100 "Resource deadlock would occur" Long/MAX_VALUE)
          other (run 5000 "No locks available" Long/MAX_VALUE)]
      [[(str ns-name ": a reported deadlock is waited out") (= [:locked 4] waited) waited]
       [(str ns-name ": a deadlock past the limit is still an error")
        (and (= "Resource deadlock would occur" gave-up) (> gave-up-calls 1)) [gave-up gave-up-calls]]
       [(str ns-name ": any other lock error is not retried") (= ["No locks available" 1] other) other]])
    [[(str ns-name "/retry-false-deadlock exists") false ""]]))

(let [[role case-name dir] *command-line-args*]
  (if role
    (try (run-role role case-name dir)
         (System/exit 0)
         (catch Throwable e
           (println (str e)) ; a future's exception carries the IOException in its text
           (System/exit 1)))
    (let [results (mapv #(future (run-case %)) (sort (keys cases)))
          dir (str (fs/create-temp-dir {:prefix "task-board-shared-lock-"}))
          _ (try (load-runner! dir) (finally (fs/delete-tree dir)))
          checks (concat (mapcat deref results)
                         (mapcat retry-checks ["task-board-todos" "task-board-events" "ai-subscription-usage"]))]
      (doseq [[label ok? detail] checks]
        (println (str (if ok? "PASS: " "FAIL: ") label (when-not ok? (str " " detail)))))
      (System/exit (if (every? second checks) 0 1)))))
