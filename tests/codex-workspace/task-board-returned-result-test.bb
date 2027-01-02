#!/usr/bin/env bb
;; BOXP-1553: a run that returned its result and was cut before the Board took it
;; is finished by the next runner without an agent. Expected values come from R1-R5
;; and the examples of Projects/task-board-assignment-integrity/spec.md (Obsidian
;; vault), not from the implementation. Every tick is a process of its own, as after
;; a Pod replacement; the sweep kills it before each durable write. All data is
;; synthetic and no agent is started: a start is only written to `starts`.
(require '[babashka.fs :as fs] '[babashka.process :as p] '[cheshire.core :as json] '[clojure.edn :as edn]
         '[clojure.string :as str] '[clojure.test :refer [deftest is testing run-tests]])

(def this-file (str (fs/canonicalize *file*)))
(def id "BOXP-1")
(def run "20270101T000000Z-aaaa")
(def R1 (str (Long/toString 1700000000000 36) "-0001"))

;; ---- child: N ticks of the real runner over the directories in the environment
(when (= "--ticks" (first *command-line-args*))
  (let [n (parse-long (second *command-line-args*))]
    (System/setProperty "babashka.file" "/tmp/load-runner.bb")
    (load-file "docker/codex-workspace/task-board/task_board_runner.bb")
    (doseq [[s f] {'run-agent! (fn [ticket-id & _]
                                 (spit (str (fs/path ((resolve 'root)) "starts")) (str ticket-id "\n") :append true)
                                 (throw (ex-info "the test starts no agent" {})))
                   'provider-quota-status (fn [_] (when (System/getenv "TEST_QUOTA_HOLD") {:decision :hold}))
                   'disk-guard (fn [] {:low? (boolean (System/getenv "TEST_DISK_LOW")) :soft? false})
                   'observe-rollout-gate! (fn [_] false)
                   'quota-reprobe! (fn [& _] nil)}]
      (intern 'user s f))
    (dotimes [_ n] ((resolve 'tick!)) ((resolve 'drain-in-flight!))))
  (System/exit 0))

;; ---- fixtures
(defn card-line [status assignee rev]
  (str "- [" (if (= "done" status) "x" " ") "] [[Tickets/" id "|" id ": t]] #ticket status::" status
       " priority::medium assignee::" assignee " rev::" rev))
(defn board [lane line]
  (str "# Task Board\n\n" (str/join "\n" (for [l ["Backlog" "Ready" "In Progress" "Waiting" "Blocked" "Done"]]
                                           (str "## " l "\n\n" (when (= l lane) (str line "\n")))))))
(defn result-event [text] (json/generate-string {:type "result" :subtype "success" :is_error false :result text}))
(def answer {"waiting" (str "作業した。\nTASK_BOARD_PROGRESS: 区分=進展; 段階=検証; 進展=a; 根拠=b; 次=c\nTASK_BOARD_WAIT_UNTIL: 2099-01-01T00:00:00Z\nTASK_BOARD_RESULT: waiting")
             "blocked" "TASK_BOARD_WAIT_REASON: owner-decision\nTASK_BOARD_RESULT: blocked"
             "done" "作業した。\nTASK_BOARD_PROGRESS: 区分=進展; 段階=配備; 進展=a; 根拠=b; 次=c\nTASK_BOARD_RESULT: done"})
(def reserved "TASK_BOARD_WAIT_REASON: external-hold\nTASK_BOARD_RESULT: blocked")
(def no-waiting-lane {"CODEX_TASK_BOARD_WAITING_LANE" "off" "CODEX_TASK_BOARD_BLOCKED_OWNER_ONLY" "off"})
(defn soon [seconds] (str (.truncatedTo (.plusSeconds (java.time.Instant/now) seconds) java.time.temporal.ChronoUnit/SECONDS)))
(defn waiting-until [at] (str "TASK_BOARD_WAIT_UNTIL: " at "\nTASK_BOARD_RESULT: waiting"))

(defn file [env & xs] (str (apply fs/path (:dir env) xs)))
(defn run-file [env name] (file env "root" "runs" id run name))
(defn ticket-file [env] (file env "vault" "Tickets" (str id ".md")))
(defn board-file [env] (file env "vault" "Boards" "Task Board.md"))

(defn setup!
  "The state a Pod leaves when it goes after the run returned `message` and before
  any write to the Board: lock, start record, final output. No summary of the end."
  [message & [{:keys [agent events summary record todo]}]]
  (let [env {:dir (str (fs/create-temp-dir {:prefix "returned-result-"}))} agent (or agent "claude-opus")]
    (doseq [d [["vault" "Tickets"] ["vault" "Boards"] ["root" "runs" id run] ["root" "locks"] ["root" "transitions"] ["home"]]]
      (fs/create-dirs (apply file env d)))
    (spit (ticket-file env) (str "---\nid: " id "\nstatus: in-progress\nassignee: " agent "\nboard_rev: " R1 "\n---\n\n# " id ": t\n\n## Notes\n"))
    (spit (board-file env) (board "In Progress" (card-line "in-progress" agent R1)))
    (spit (run-file env "last-message.md") message)
    (spit (run-file env "events.jsonl") (str (str/join "\n" (or events [(json/generate-string {:type "assistant"}) (result-event message)])) "\n"))
    (spit (run-file env "summary.edn")
          (pr-str (merge {:ticket id :run-id run :status :interrupted :agent agent
                          :shutdown {:agent-exit-code 143} :reason "planned workspace shutdown"} summary)))
    (when todo (spit (run-file env "todo-start.edn") (pr-str todo)))
    (spit (file env "root" "locks" (str id ".edn"))
          (pr-str {:ticket id :run-id run :action :implement :lane "In Progress" :owner-id "old-pod" :owner-instance-id "old"
                   :pid 2 :host "old" :started-at "2027-01-01T00:00:00Z" :heartbeat-at "2027-01-01T00:01:00Z"}))
    (when-not (= :none record)
      (spit (file env "root" "transitions" (str id ".edn"))
            (pr-str (or record {:run {:run-id run :agent agent :start-rev R1 :helper-guarded? true}}))))
    env))

(defn ticks! [env n & [extra]]
  (let [r @(p/process ["bb" this-file "--ticks" (str n)]
                      {:out :string :err :string
                       :env (merge (select-keys (into {} (System/getenv)) ["PATH" "TMPDIR" "LANG"])
                                   {"HOME" (file env "home") "CODEX_TASK_BOARD_ROOT" (file env "root")
                                    "CODEX_TASK_BOARD_VAULT" (file env "vault") "TASK_BOARD_VAULT_WRITER_LOCK_DIR" (file env "lock")
                                    "TASK_BOARD_LOCK_DIR" (file env "lock")
                                    "CODEX_TASK_BOARD_WAITING_LANE" "on" "CODEX_TASK_BOARD_BLOCKED_OWNER_ONLY" "on"
                                    "CODEX_TASK_BOARD_CONTINUATION_POLICY" "progress" "CODEX_TASK_BOARD_CARD_RECOVERY" "off"}
                                   extra)})]
    (when-not (contains? #{0 137} (:exit r)) (throw (ex-info (str "tick failed: " (:err r)) {:exit (:exit r)})))
    (assoc r :killed? (= 137 (:exit r)))))

(defn look [env]
  (let [text (slurp (ticket-file env)) b (slurp (board-file env))
        line (first (filter #(str/includes? % (str "Tickets/" id "|")) (str/split-lines b)))
        fm #(second (re-find (re-pattern (str "(?m)^" % ": *(.*)$")) text))
        attr #(second (re-find (re-pattern (str % "::(\\S+)")) line))
        rec (file env "root" "transitions" (str id ".edn"))]
    {:lane (last (map second (re-seq #"(?m)^## (.*)$" (subs b 0 (str/index-of b line)))))
     :ticket [(fm "status") (fm "assignee")] :card [(attr "status") (attr "assignee")]
     :same-rev? (= (fm "board_rev") (attr "rev")) :rev (fm "board_rev") :notes text
     :record? (fs/exists? rec) :locked? (fs/exists? (file env "root" "locks" (str id ".edn")))
     :run (:status (edn/read-string (slurp (run-file env "summary.edn"))))
     :starts (if (fs/exists? (file env "root" "starts")) (count (str/split-lines (slurp (file env "root" "starts")))) 0)
     :events (sort (for [f (fs/glob (file env "root" "outbox") "**/*.edn") :let [e (edn/read-string (slurp (str f)))] :when (:event-id e)]
                     (:event-id e)))}))
(defn times [text re] (count (re-seq re text)))
(defn with-state [f & args] (let [env (apply setup! args)] (try (f env) (finally (fs/delete-tree (:dir env))))))

(def told {"waiting" [] "blocked" [(str id "-" run "-blocked")] "done" [(str id "-" run "-done")]})
(def place {"waiting" ["Waiting" ["waiting" "claude-opus"]] "blocked" ["Blocked" ["blocked" "boxp"]] "done" ["Done" ["done" "boxp"]]})

(defn check-applied [env result label]
  (let [s (look env) [lane state] (place result)]
    (is (= [lane state state true] ((juxt :lane :ticket :card :same-rev?) s)) (str label ": the result is on the Board"))
    (is (zero? (:starts s)) (str label ": no agent"))
    (is (= (told result) (:events s)) (str label ": the Owner is told once"))
    (is (not (str/includes? (:notes s) "結果返却済みの保留")) (str label ": no hold"))
    (is (= 1 (times (:notes s) (if (= "blocked" result) #"(?m)^- [^:]+: Blocked transition recorded:" #"(?m)^- [^:]+: Codex task-board run \S+ finished with result")))
        (str label ": one record of the end"))
    (when-not (= "blocked" result) (is (= 1 (times (:notes s) #"進展記録: ")) (str label ": the progress is recorded")))
    (is (= [false false] [(:record? s) (:locked? s)]) (str label ": nothing is left open"))
    s))

;; ---- R1, R2: the whole end is still to do (BOXP-923, BOXP-1449)
(deftest a-returned-result-is-applied-without-an-agent
  (doseq [result ["waiting" "blocked" "done"]]
    (with-state (fn [env]
                  (ticks! env 2)
                  (let [s (check-applied env result result)]
                    (is (= ({"waiting" :waiting "blocked" :blocked "done" :succeeded} result) (:run s)))
                    (is (= 1 (times (:notes s) #"結果の反映の続き: run ")))))
      (answer result))))

(deftest no-wait-for-what-only-an-agent-needs
  (with-state (fn [env] (ticks! env 2 {"TEST_QUOTA_HOLD" "1" "TEST_DISK_LOW" "1"}) (check-applied env "done" "quota and disk"))
    (answer "done")))

(deftest a-codex-run-is-applied
  (with-state (fn [env] (ticks! env 2) (is (= ["Done" ["done" "boxp"] 0] ((juxt :lane :ticket :starts) (look env)))))
    (answer "done") {:agent "codex" :events [(json/generate-string {:type "turn.completed"})]}))

(deftest a-wait-is-judged-at-the-time-of-the-result
  (testing "example 1: its time passed while the runner was down: back to Ready, not an hour later"
    (let [message (waiting-until (soon -600))]
      (with-state (fn [env]
                    (fs/set-last-modified-time (run-file env "last-message.md") (.toEpochMilli (.plusSeconds (java.time.Instant/now) -7200)))
                    (ticks! env 1)
                    (is (= "Waiting" (:lane (look env))))
                    (ticks! env 1 {"TEST_QUOTA_HOLD" "1"})
                    (is (= ["Ready" ["ready" "claude-opus"] 0] ((juxt :lane :ticket :starts) (look env)))))
        message))))

(deftest the-todo-gate-is-the-usual-one
  (testing "example 3: a required TODO that came in while the runner was down"
    (with-state (fn [env]
                  (let [r @(p/process ["bb" "docker/codex-workspace/task-board/task_board_todos.bb" "add" id "--vault" (file env "vault")
                                       "--required" "--text" "追加の作業" "--source" "hermes-agent" "--reply-id" "r1"]
                                      {:out :string :err :string :extra-env {"HOME" (file env "home") "CODEX_TASK_BOARD_RUN_ID" ""}})]
                    (is (zero? (:exit r)) (:err r)))
                  (ticks! env 1 {"TEST_QUOTA_HOLD" "1"})
                  (let [s (look env)]
                    (is (= ["Ready" ["ready" "claude-opus"] 0 []] ((juxt :lane :ticket :starts :events) s)))
                    (is (str/includes? (:notes s) "runの結果を保留"))))
      (answer "done") {:todo {:rev "000000000000" :mode :legacy}})))

;; ---- R4, R5: held as before, the Owner told once, whatever the number of ticks
(defn held [label env & [{:keys [ticks] :or {ticks 2}}]]
  (ticks! env ticks)
  (ticks! env 1)
  (let [s (look env)]
    (is (= ["In Progress" ["in-progress" (second (:ticket s))] 0] ((juxt :lane :ticket :starts) s)) (str label ": held, no agent"))
    (is (= 1 (times (:notes s) #"結果返却済みの保留: run ")) (str label ": one note"))
    (is (= [(str id "-" run "-result-held-blocked")] (:events s)) (str label ": told once"))))

(deftest what-cannot-be-decided-is-held-and-told-once
  (let [done (answer "done")]
    (doseq [[label message opts]
            [["example 7: no successful end of the output" done {:events [(json/generate-string {:type "assistant"})]}]
             ["the output went on after the result" done {:events [(result-event done) (json/generate-string {:type "assistant"})]}]
             ["the end was an error" done {:events [(json/generate-string {:type "result" :subtype "error_during_execution" :is_error true :result done})]}]
             ["another text than the message" done {:events [(result-event "x\nTASK_BOARD_RESULT: done")]}]
             ["a Codex turn that failed" done {:agent "codex" :events [(json/generate-string {:type "turn.failed"})]}]
             ["the agent had failed by itself" done {:summary {:shutdown {:agent-exit-code 1}}}]
             ["the requested effort did not run" done {:summary {:claude-effort {:verdict "mismatch"}}}]
             ["example 6 and earlier versions: no start record" done {:record :none}]
             ["D2: the Board refused the move" done {:summary {:status :transition-pending :result "done"}}]
             ["three attempts were made" done {:summary {:returned-result {:attempts 3}}}]]]
      ;; a transition-pending run has no lock left: its summary must not be rewritten
      (with-state (fn [env]
                    (when (= :transition-pending (get-in opts [:summary :status])) (fs/delete (file env "root" "locks" (str id ".edn"))))
                    (held label env))
        message opts))))

(deftest the-update-of-the-owner-wins
  (testing "example 4: a new revision came in while the runner was down"
    (with-state (fn [env]
                  (let [r2 (str (Long/toString 1700000100000 36) "-0002")]
                    (doseq [f [(ticket-file env) (board-file env)]] (spit f (str/replace (slurp f) R1 r2)))
                    (held "new revision" env)
                    (is (= r2 (:rev (look env))))))
      (answer "done"))))

(deftest a-run-that-did-not-finish-is-resumed-as-before
  (with-state (fn [env] (ticks! env 1) (is (= 1 (:starts (look env)))))
    "TASK_BOARD_REVIEW_PR: none\nTASK_BOARD_RESULT: continue"))

;; ---- R3: killed right before the N-th durable write, once or again in the next Pod
(defn kill-at! [env n & [env-vars]]
  (let [{:keys [killed?]} (ticks! env 1 (merge env-vars {"CODEX_TASK_BOARD_TEST_HALT_AT_WRITE" (str n)}))
        lock (file env "root" "locks" (str id ".edn"))]
    ;; The killed Pod is gone: its lock is old by the time the next one looks.
    (when (fs/exists? lock)
      (spit lock (pr-str (assoc (edn/read-string (slurp lock)) :heartbeat-at "2027-01-01T00:01:00Z"))))
    killed?))

(defn sweep [result & [{:keys [message env-vars check] :or {message (answer result) check (fn [_ _])}}]]
  (let [writes (with-state (fn [env]
                             (ticks! env 1 (merge env-vars {"CODEX_TASK_BOARD_TEST_HALT_TRACE" (file env "trace")}))
                             (str/split-lines (slurp (file env "trace"))))
                 message)
        stops (for [n (range 1 (inc (count writes))) again [nil (inc (mod n 6))]] [n again])]
    (println (str "sweep " result ": " (str/join ", " writes)))
    (doseq [part (partition-all 2 stops)]
      (run! deref
            (mapv (fn [[n again]]
                    (future
                      (with-state (fn [env]
                                    (is (kill-at! env n env-vars) (str result " " n ": killed"))
                                    (when again (kill-at! env again env-vars))
                                    (ticks! env 3 env-vars)
                                    (let [label (str result ", killed before " (nth writes (dec n)) (when again (str " and again before write " again)))]
                                      (check env label)
                                      (check-applied env result label)))
                        message)))
                  part)))))

(deftest sweep-waiting (sweep "waiting"))
(deftest sweep-blocked
  (sweep "blocked" {:check (fn [env label] (is (= 1 (times (:notes (look env)) #"再確認予約なし")) (str label ": the reservation is decided once")))}))
(deftest sweep-blocked-with-a-recheck
  (sweep "blocked" {:message reserved :env-vars no-waiting-lane
                    :check (fn [env label]
                             (let [s (look env) r (get (edn/read-string (slurp (file env "root" "recheck-reservations.edn"))) id)]
                               (is (= [run :pending "claude-opus" (:rev s)] ((juxt :run-id :state :resume-assignee :board-rev) r)) (str label ": reserved"))
                               (is (str/includes? (:notes s) (str "recheck_id: " (:id r))) (str label ": on the ticket"))
                               (is (= 1 (times (:notes s) #"再確認予約: id=")) (str label ": noted once"))))}))
(deftest sweep-done (sweep "done"))

(let [only (set (map symbol *command-line-args*))
      {:keys [fail error]} (if (seq only)
                             (do (doseq [[s v] (ns-interns *ns*) :when (and (:test (meta v)) (not (only s)))] (ns-unmap *ns* s)) (run-tests))
                             (run-tests))]
  (System/exit (if (zero? (+ fail error)) 0 1)))
