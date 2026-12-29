#!/usr/bin/env bb
;; BOXP-1510: progress of a running Task Board run. Expected results come from the spec
;; (vault Projects/langfuse-observability/live-progress-spec.md), not from the exporter.
;; Fixtures are synthetic. Secret-shaped strings are built at runtime so scanners do not fire.
(require '[babashka.fs :as fs]
         '[cheshire.core :as json]
         '[clojure.string :as str]
         '[clojure.test :refer [deftest is run-tests testing]])
(load-file "docker/codex-workspace/task-board/langfuse_exporter.bb")
(alias 'lf 'langfuse-exporter)

(def ticket "BOXP-7")
(def run-id "20261201T090000Z-11111111-2222-3333-4444-555555555555")
(def t0 (.toEpochMilli (java.time.Instant/parse "2026-12-01T09:00:00Z")))
(defn at [seconds] (+ t0 (* 1000 seconds)))
(defn iso [seconds] (str (java.time.Instant/ofEpochMilli (at seconds))))
(def s-late (str "late" "Horse" "Value"))
(def s-token (str "synthetic" "LiveToken" "Value"))

(defn jsonl [lines] (apply str (map #(str (json/generate-string %) "\n") lines)))
(defn assistant [seconds id & blocks]
  {:type "assistant" :timestamp (iso seconds) :uuid (str id "-" seconds "-" (hash blocks))
   :message {:id id :model "claude-opus-5-6" :role "assistant" :content (vec blocks) :usage {:input_tokens 1 :output_tokens 2}}})
(defn text [s] {:type "text" :text s})
(defn call [id name input] {:type "tool_use" :id id :name name :input input})
(defn bash [id command] (call id "Bash" {:command command}))
(defn result [seconds id output & [error?]]
  {:type "user" :timestamp (iso seconds) :uuid (str "r-" id)
   :message {:role "user" :content [{:type "tool_result" :tool_use_id id :content output :is_error (boolean error?)}]}})

(defn run-dir [base run] (fs/path base ".codex-task-board" "runs" ticket run))
(defn project-dir [base run]
  (fs/path base ".claude" "projects"
           (str/replace (str (fs/path base ".codex-task-board" "workspaces" ticket run)) #"[^A-Za-z0-9]" "-")))
(defn write-summary! [base run m]
  (spit (str (fs/path (run-dir base run) "summary.edn"))
        (pr-str (merge {:agent "claude-opus" :action :implement :lane "In Progress" :ticket ticket :run-id run} m))))
(defn start-run! [base & [run]]
  (let [run (or run run-id)]
    (fs/create-dirs (run-dir base run))
    (fs/create-dirs (project-dir base run))
    (write-summary! base run {:status :running :updated-at (iso 0)})
    (spit (str (fs/path (run-dir base run) "prompt.md")) "please do the visible work")))
(defn append! [base file lines]
  (let [path (fs/path (project-dir base run-id) file)]
    (fs/create-dirs (fs/parent path))
    (spit (str path) (jsonl lines) :append true)))
(defn finish! [base seconds & [m]]
  (spit (str (fs/path (run-dir base run-id) "last-message.md")) "all visible work is done")
  (write-summary! base run-id (merge {:status :succeeded :result "done" :finished-at (iso seconds) :updated-at (iso seconds)} m)))

(defn test-config [base & {:as overrides}]
  (merge (lf/config {"CODEX_TASK_BOARD_ROOT" (str (fs/path base ".codex-task-board"))
                     "CLAUDE_HOME" (str (fs/path base ".claude")) "CODEX_HOME" (str (fs/path base ".codex"))
                     "LANGFUSE_PUBLIC_KEY" "fixture-ingest-public" "LANGFUSE_SECRET_KEY" "fixture-ingest-private"})
         {:batch-pause-ms 0}
         overrides))

;; The store keeps one row per (trace, span id, start time) and the newest one wins, like the
;; ReplacingMergeTree behind Langfuse 4. A changed start time therefore shows up as a second row.
(defn spans-of [payload] (mapcat #(get-in % [:scopeSpans 0 :spans]) (:resourceSpans (json/parse-string payload true))))
(defn new-service [] (atom {:up? true :rows {} :sent [] :bodies []}))
(defn accept [service]
  (fn [_ body]
    (if (:up? @service)
      (do (swap! service
                 (fn [s] (-> (reduce (fn [s span] (assoc-in s [:rows [(:traceId span) (:spanId span) (:startTimeUnixNano span)]] span)) s (spans-of body))
                             (update :sent into (spans-of body))
                             (update :bodies conj body))))
          :ok)
      :retry)))
(defn pass! [service cfg seconds & [opts]]
  (with-redefs [lf/post-batch (accept service)]
    (lf/tick cfg (merge {:live? true :now-ms (at seconds)} opts))))
(defn cutoff! [cfg] (lf/save-state cfg (assoc (lf/load-state cfg 0) :cutoff-ms 0 :interrupted-cutoff-ms 0)))

(defn attr-value [span k]
  (some (fn [a] (when (= k (:key a)) (or (get-in a [:value :stringValue]) (get-in a [:value :intValue])))) (:attributes span)))
(defn meta-of [span k] (attr-value span (str "langfuse.observation.metadata." k)))
(defn input [span] (attr-value span "langfuse.observation.input"))
(defn output [span] (attr-value span "langfuse.observation.output"))
(defn rows [service] (vals (:rows @service)))
(defn named [service name] (sort-by :startTimeUnixNano (filter #(= name (:name %)) (rows service))))
(defn root [service] (first (named service (str "task-board-run " ticket))))
(defn nanos [seconds] (str (* (at seconds) 1000000)))

(defmacro with-run [[base service cfg] & body]
  `(fs/with-temp-dir [~base {}]
     (start-run! ~base)
     (let [~service (new-service) ~cfg (test-config ~base)]
       (cutoff! ~cfg)
       ~@body)))

(deftest a-running-tool-is-visible-before-it-ends
  (with-run [base service cfg]
    (append! base "s.jsonl" [{:type "user" :timestamp (iso 1) :message {:content "visible request"}}
                             (assistant 2 "m1" (text "I will look")) (assistant 3 "m1" (bash "t1" "ls visible-dir"))])
    (pass! service cfg 20)
    (let [tool (first (named service "tool:Bash"))]
      (is (= "running" (meta-of tool "state")))
      (is (= [(nanos 3) (nanos 3)] [(:startTimeUnixNano tool) (:endTimeUnixNano tool)]) "it starts when it was called and has no end yet")
      (is (str/includes? (input tool) "ls visible-dir"))
      (is (= ticket (attr-value tool "langfuse.session.id")))
      (is (= run-id (attr-value tool "langfuse.trace.metadata.run_id")))
      (is (= "running" (attr-value (root service) "langfuse.trace.metadata.status")))
      (is (= "working" (meta-of (root service) "run_state"))))
    (append! base "s.jsonl" [(result 30 "t1" "visible listing") (assistant 31 "m2" (bash "t2" "false")) (result 33 "t2" "broken" true)])
    (pass! service cfg 45)
    (let [[done failed :as tools] (named service "tool:Bash")]
      (is (= 2 (count tools)) "the result replaced the running row")
      (is (= ["completed" "failed"] (map #(meta-of % "state") tools)))
      (is (= [(nanos 3) (nanos 30)] [(:startTimeUnixNano done) (:endTimeUnixNano done)]))
      (is (= "visible listing" (output done)))
      (is (= {:code 2} (:status failed))))))

(deftest only-changes-are-sent-again
  (with-run [base service cfg]
    (append! base "s.jsonl" [(assistant 2 "m1" (bash "t1" "ls")) (result 3 "t1" "ok") (assistant 4 "m2" (text "thinking about it"))])
    (pass! service cfg 20)
    (let [before (count (:sent @service))]
      (pass! service cfg 35)
      (is (= before (count (:sent @service))) "nothing changed")
      (append! base "s.jsonl" [(assistant 40 "m3" (bash "t2" "pwd"))])
      (pass! service cfg 50)
      (is (= #{"generation:claude-opus-5-6" "tool:Bash"} (set (map :name (drop before (:sent @service))))))
      (is (= 1 (count (filter #(= "tool:Bash" (:name %)) (drop before (:sent @service))))) "the finished tool is not sent again"))))

(deftest states-are-told-apart
  (testing "a long tool names the tool"
    (with-run [base service cfg]
      (append! base "s.jsonl" [(assistant 2 "m1" (bash "t1" "make all"))])
      (pass! service cfg 200)
      (is (= "working" (meta-of (root service) "run_state")))
      (pass! service cfg 310)
      (is (= "long_tool" (meta-of (root service) "run_state")))
      (is (str/includes? (output (root service)) "tool:Bash"))))
  (testing "silence is not called waiting"
    (with-run [base service cfg]
      (append! base "s.jsonl" [(assistant 2 "m1" (bash "t1" "ls")) (result 3 "t1" "ok")])
      (pass! service cfg 500)
      (is (= "working" (meta-of (root service) "run_state")))
      (pass! service cfg 610)
      (is (= "quiet" (meta-of (root service) "run_state")))
      (is (= (iso 3) (meta-of (root service) "last_activity_at")))
      (is (str/includes? (output (root service)) "分からない"))
      (append! base "s.jsonl" [(assistant 620 "m2" (text "back"))])
      (pass! service cfg 640)
      (is (= "working" (meta-of (root service) "run_state")))))
  (testing "a question to the Owner"
    (with-run [base service cfg]
      (append! base "s.jsonl" [(assistant 2 "m1" (call "q" "AskUserQuestion" {:questions ["A or B"]}))])
      (pass! service cfg 20)
      (is (= "owner_wait" (meta-of (root service) "run_state")))))
  (testing "how the run ended"
    (doseq [[summary expected] [[{:status :blocked :result "blocked" :wait-reason "owner-decision"} "owner_wait"]
                                [{:status :blocked :result "blocked" :wait-reason "external-hold"} "finished"]
                                [{:status :succeeded :result "done"} "finished"]]]
      (with-run [base service cfg]
        (append! base "s.jsonl" [(assistant 2 "m1" (text "bye"))])
        (finish! base 10 summary)
        (pass! service cfg 100)
        (is (= expected (meta-of (root service) "run_state")) (pr-str summary))
        (is (= "all visible work is done" (output (root service))))))))

(deftest the-root-is-refreshed-every-five-minutes
  (with-run [base service cfg]
    (append! base "s.jsonl" [(assistant 2 "m1" (text "hello"))])
    (pass! service cfg 20)
    (let [first-seen (meta-of (root service) "observed_at")]
      (pass! service cfg 200)
      (is (= first-seen (meta-of (root service) "observed_at")))
      (pass! service cfg 321)
      (is (= (iso 321) (meta-of (root service) "observed_at"))))))

(deftest repetition-is-counted-without-calling-it-stuck
  (with-run [base service cfg]
    (append! base "s.jsonl" (mapcat (fn [i] [(assistant (* 2 i) (str "m" i) (bash (str "t" i) "cat same")) (result (inc (* 2 i)) (str "t" i) "same")]) (range 1 5)))
    (append! base "s.jsonl" [(assistant 20 "m9" (bash "t9" "cat other"))])
    (pass! service cfg 40)
    (is (= ["1" "2" "3" "4" "1"] (map #(meta-of % "repeat_count") (named service "tool:Bash"))))
    (is (= "tool:Bash x4" (meta-of (root service) "repeat")))
    (is (= "working" (meta-of (root service) "run_state")))))

(deftest a-value-named-later-is-masked-in-what-was-sent
  (with-run [base service cfg]
    (append! base "s.jsonl" [(assistant 2 "m1" (text (str "the word is " s-late " here"))) (assistant 3 "m2" (bash "t1" "cat notes.txt"))])
    (pass! service cfg 20)
    (append! base "s.jsonl" [(result 25 "t1" (str "password: " s-late "\nplain\nvisible tail")) (assistant 26 "m3" (text "visible reply"))])
    (pass! service cfg 40)
    (is (not (str/includes? (pr-str (rows service)) s-late)) "the earlier observation was replaced")
    (is (str/includes? (pr-str (rows service)) "visible tail"))
    (is (str/includes? (pr-str (rows service)) "visible reply"))))

(deftest known-secrets-are-never-sent-or-stored-while-running
  (with-run [base service cfg]
    (append! base "s.jsonl" [(assistant 2 "m1" (bash "t1" (str "curl -H 'Authorization: Bearer " s-token "' https://example.test")))
                             (result 3 "t1" (str "ok\nplain line\npassword=" s-late "\nplain line two\nvisible result"))
                             (assistant 5 "m2" (text (str "it printed " s-late))) (assistant 6 "m3" (bash "t2" "cat /home/test/.env"))])
    (swap! service assoc :up? false)
    (pass! service cfg 20)
    (let [disk (apply str (map #(slurp (str %)) (filter fs/regular-file? (fs/glob (:dir cfg) "**"))))]
      (is (seq (fs/list-dir (:spool cfg))))
      (is (not-any? #(str/includes? disk %) [s-late s-token]) "spool and state"))
    (swap! service assoc :up? true)
    (append! base "s.jsonl" [(result 25 "t2" "PLAINENVBODY") (assistant 26 "m4" (text "PLAINENVBODY says so"))])
    (pass! service cfg 60)
    (pass! service cfg 75)
    (let [sent (apply str (:bodies @service))]
      (is (str/includes? sent "visible result"))
      (is (not-any? #(str/includes? sent %) [s-late s-token "PLAINENVBODY"])))))

(deftest a-child-does-not-outrun-what-its-parent-read
  (with-run [base service cfg]
    ;; The parent's line is already newer than the snapshot; the child line of the same moment must wait too.
    (append! base "s.jsonl" [(assistant 2 "m1" (call "a" "Agent" {:prompt "work"}))])
    (append! base "s/subagents/agent-a.jsonl" [(assistant 3 "c1" (text "early child")) (assistant 17 "c2" (text "late child"))])
    (pass! service cfg 20)
    (is (str/includes? (pr-str (rows service)) "early child"))
    (is (not (str/includes? (pr-str (rows service)) "late child")) "younger than five seconds")
    (append! base "s.jsonl" [(assistant 15 "m2" (bash "t1" "cat /home/test/.env")) (result 16 "t1" "x")])
    (pass! service cfg 35)
    (is (not (str/includes? (apply str (:bodies @service)) "late child")) "it started after a known source was read")))

(deftest reading-langfuse-is-not-sent-back
  (with-run [base service cfg]
    (append! base "s.jsonl" [(assistant 2 "m1" (call "t1" "mcp__langfuse__listObservations" {:traceId "visible-trace"})) (result 3 "t1" "ECHOED-TRACE-BODY")
                             (assistant 5 "m2" (bash "t2" "echo hi")) (result 6 "t2" "visible after")])
    (doseq [seconds [20 100]]
      (pass! service cfg seconds)
      (let [tool (first (named service "tool:mcp__langfuse__listObservations"))]
        (is (str/includes? (input tool) "visible-trace"))
        (is (str/starts-with? (output tool) "[omitted:"))
        (is (= "completed" (meta-of tool "state"))))
      (is (not (str/includes? (apply str (:bodies @service)) "ECHOED-TRACE-BODY")))
      (is (str/includes? (pr-str (rows service)) "visible after"))
      (finish! base 30)))
  (let [lines [{:timestamp (iso 1) :type "response_item" :payload {:type "custom_tool_call" :call_id "c" :name "exec" :input "await tools.mcp__langfuse__getObservation({})"}}
               {:timestamp (iso 2) :type "response_item" :payload {:type "custom_tool_call_output" :call_id "c" :output "ECHOED-TRACE-BODY"}}]]
    (is (not (str/includes? (pr-str (lf/codex-spans {:tid "t" :trace-attrs {}} "root" "x:" lines)) "ECHOED-TRACE-BODY")))))

(deftest a-stopped-service-does-not-pile-up-progress
  (with-run [base service cfg]
    (append! base "s.jsonl" [(assistant 2 "m1" (bash "t1" "ls"))])
    (swap! service assoc :up? false)
    (doseq [seconds [20 35 50 65]]
      (append! base "s.jsonl" [(assistant (- seconds 10) (str "x" seconds) (text "more"))])
      (is (some? (pass! service cfg seconds)) "nothing escapes"))
    (is (= 1 (count (fs/list-dir (:spool cfg)))) "one batch waits; the rest is read again later")
    (swap! service assoc :up? true)
    (pass! service cfg 600)
    (pass! service cfg 615)
    (is (= 5 (count (named service "generation:claude-opus-5-6"))))))

(deftest queued-progress-is-dropped-when-the-run-ends
  ;; Langfuse stores batches asynchronously, so an old batch sent just before the final one could win.
  (with-run [base service cfg]
    (append! base "s.jsonl" [(assistant 2 "m1" (bash "t1" "ls"))])
    (swap! service assoc :up? false)
    (pass! service cfg 20)
    (append! base "s.jsonl" [(result 25 "t1" "ok")])
    (finish! base 30)
    (swap! service assoc :up? true)
    (lf/save-state cfg (assoc (lf/load-state cfg 0) :next-attempt-ms (at 100)))
    (pass! service cfg 95)
    (pass! service cfg 110)
    (is (= ["completed"] (keep #(meta-of % "state") (:sent @service))))
    (is (empty? (fs/list-dir (:spool cfg))))))

(deftest progress-that-waited-for-the-service-is-not-sent-after-the-run-ended
  ;; The service comes back after the end: before the final export is due, or in the same pass.
  (doseq [passes [[45 95] [95]]]
    (with-run [base service cfg]
      (append! base "s.jsonl" [(assistant 2 "m1" (bash "t1" "ls"))])
      (swap! service assoc :up? false)
      (pass! service cfg 20)
      (append! base "s.jsonl" [(result 25 "t1" "ok")])
      (finish! base 30)
      (swap! service assoc :up? true)
      (lf/save-state cfg (dissoc (lf/load-state cfg 0) :next-attempt-ms))
      (doseq [seconds passes] (pass! service cfg seconds))
      (is (= ["completed"] (keep #(meta-of % "state") (:sent @service))) (pr-str passes))
      (is (= ["finished"] (keep #(meta-of % "run_state") (:sent @service))) (pr-str passes)))))

(deftest the-next-question-replaces-the-answered-one
  (with-run [base service cfg]
    (append! base "s.jsonl" [(assistant 2 "m1" (call "q1" "AskUserQuestion" {:questions ["A or B"]}))])
    (pass! service cfg 20)
    (is (str/includes? (output (root service)) (iso 2)))
    (append! base "s.jsonl" [(result 25 "q1" "A") (assistant 26 "m2" (call "q2" "AskUserQuestion" {:questions ["C or D"]}))])
    (pass! service cfg 40)
    (is (= "owner_wait" (meta-of (root service) "run_state")))
    (is (str/includes? (output (root service)) (iso 26)) "the root names the question that is open now")))

(deftest two-session-files-that-both-grow-keep-their-observations-apart
  (with-run [base service cfg]
    (append! base "s.jsonl" [(assistant 2 "m1" (text "one"))])
    (append! base "a.jsonl" [(assistant 4 "m2" (text "two"))])
    (pass! service cfg 20)
    (append! base "s.jsonl" [(assistant 22 "m3" (text "three"))])
    (pass! service cfg 40)
    (is (= #{"one" "two" "three"} (set (map output (named service "generation:claude-opus-5-6")))))
    (is (= 3 (count (named service "generation:claude-opus-5-6"))))))

(deftest a-broken-run-does-not-stop-the-others
  (with-run [base service cfg]
    (let [other (str/replace run-id "1111" "9999")]
      (start-run! base other)
      (append! base "s.jsonl" [(assistant 2 "m1" (text "good run"))])
      (let [build lf/build-run]
        (with-redefs [lf/build-run (fn [cfg t run] (if (= run other) (throw (ex-info "boom" {})) (build cfg t run)))]
          (is (some? (pass! service cfg 20)))))
      (is (str/includes? (pr-str (rows service)) "good run")))))

(deftest interrupted-runs-are-closed-but-old-ones-are-not-backfilled
  (with-run [base service cfg]
    (append! base "s.jsonl" [(assistant 2 "m1" (bash "t1" "sleep 100"))])
    (pass! service cfg 20)
    (write-summary! base run-id {:status :interrupted :updated-at (iso 30)})
    (pass! service cfg 100)
    (is (= "working" (meta-of (root service) "run_state")) "it may still get its final result")
    (pass! service cfg 640)
    (is (= "interrupted" (meta-of (root service) "run_state")))
    (is (= "no_result" (meta-of (first (named service "tool:Bash")) "state"))))
  (with-run [base service cfg]
    (write-summary! base run-id {:status :interrupted :updated-at (iso 30)})
    (lf/save-state cfg (assoc (lf/load-state cfg 0) :interrupted-cutoff-ms (at 5)))
    (pass! service cfg 5000)
    (is (empty? (rows service)))))

(deftest a-run-that-cannot-be-masked-still-closes-its-trace
  (with-run [base service cfg]
    (append! base "s.jsonl" [(assistant 2 "m1" (text "hello"))])
    (pass! service cfg 20)
    (append! base "s.jsonl" (for [i (range 300)] (assistant (+ 21 (/ i 1000)) (str "p" i) (text (str "password: " (format "hunter%04dhorse" i))))))
    (finish! base 30)
    (let [state (pass! service cfg 100)]
      (is (= :failed (:status (first (vals (:markers state))))))
      (is (= "finished" (meta-of (root service) "run_state")))
      (is (str/starts-with? (output (root service)) "[withheld:"))
      (is (not (str/includes? (pr-str (root service)) "please do the visible work"))))))

(deftest once-leaves-running-runs-alone
  (with-run [base service cfg]
    (append! base "s.jsonl" [(assistant 2 "m1" (text "hello"))])
    (pass! service cfg 20 {:live? false})
    (is (empty? (rows service)))))

(deftest incremental-reading-equals-reading-the-file
  (fs/with-temp-dir [base {}]
    (let [path (str (fs/path base "x.jsonl"))
          lines [(assistant 1 "a" (text "日本語の本文")) {:type "call-started" :x 1}
                 {:type "user" :timestamp (iso 2) :message {:content [{:type "tool_result" :tool_use_id "t" :content [{:type "text" :text "z"} {:type "image" :source {:data (apply str (repeat 9000 "A"))}}]}]}}
                 (assistant 3 "b" (bash "t" "ls"))]
          bytes (.getBytes ^String (jsonl lines) "UTF-8")
          spans (fn [ls] (doall (lf/claude-spans {:tid "t" :trace-attrs {}} "root" "x:" ls)))
          expected (do (spit path (jsonl lines)) (spans (lf/read-jsonl path)))]
      (is (= expected (spans (lf/read-session path))))
      (doseq [chunk [1 7 64 5000]]
        (binding [lf/*files* (atom {})]
          (fs/delete path)
          (doseq [part (partition-all chunk (if (= 1 chunk) (take 300 bytes) bytes))]
            (with-open [o (java.io.FileOutputStream. path true)] (.write o (byte-array part)))
            (when (< chunk 5000) (when (zero? (rand-int 20)) (lf/read-session path))))
          (when (> chunk 1) (is (= expected (spans (lf/read-session path))) (str "chunks of " chunk)))))
      (binding [lf/*files* (atom {})]
        (lf/read-session path)
        (spit path (jsonl (take 1 lines)))
        (is (= 1 (count (lf/read-session path))) "a file that got shorter is read again")))))

(deftest caches-do-not-change-the-result
  (with-run [base service cfg]
    (append! base "s.jsonl" [(assistant 2 "m1" (bash "t1" "cat notes.txt")) (result 3 "t1" (str "password: " s-late "\nplain\nvisible"))
                             (assistant 5 "m2" (text (str "it is " s-late)))])
    (let [plain (do (pass! service cfg 20) (:rows @service))
          cached (new-service)]
      (lf/delete-state! cfg)
      (cutoff! cfg)
      (binding [lf/*memo* (atom {}) lf/*files* (atom {})]
        (dotimes [_ 3] (pass! cached cfg 20))
        (is (= plain (:rows @cached)))))))

;; Every order of: more log lines, a pass, a pass that dies before it records what it queued, the
;; service stopping and coming back. Whatever happened before the end, the store must then hold
;; exactly what a single export of the finished run gives.
(def chunks
  [["s.jsonl" [(assistant 2 "m1" (text "start")) (assistant 3 "m1" (bash "t1" "ls"))]]
   ["s.jsonl" [(result 6 "t1" "listing") (assistant 7 "m2" (text (str "word " s-late))) (assistant 8 "m2" (bash "t2" "cat notes.txt"))]]
   ;; A resumed session writes another file, whose name sorts before the first one.
   ["a.jsonl" [(assistant 7 "m2" (text (str "word " s-late))) (result 11 "t2" (str "password: " s-late)) (assistant 12 "m3" (text "resumed"))]]
   ["s/subagents/agent-z.jsonl" [(assistant 9 "c1" (bash "t3" "pwd")) (result 10 "t3" "/work")]]])
(defn end-of-run! [base service cfg]
  (doseq [[file lines] (drop (:used @service 0) chunks)] (append! base file lines))
  (finish! base 60)
  (swap! service assoc :up? true)
  (pass! service cfg 90)
  (doseq [seconds [1000 1015 1030]] (pass! service cfg seconds)))
(defn sequences [n ops] (if (zero? n) [[]] (for [s (sequences (dec n) ops) o ops] (conj s o))))

(deftest every-order-ends-in-the-same-record
  (let [final (fs/with-temp-dir [base {}]
                (start-run! base)
                (let [service (new-service) cfg (test-config base)]
                  (cutoff! cfg)
                  (end-of-run! base service cfg)
                  (:rows @service)))
        depth (parse-long (or (System/getenv "LIVE_TEST_DEPTH") "5"))
        normal (fn [rows] (into {} (map (fn [[[_ id start] span]] [[id start] (dissoc span :traceId)]) rows)))
        failures (atom [])]
    (is (= 9 (count final)) "root, 4 generations (m1 m2 m3 c1), 3 tools and the child agent")
    (doseq [ops (sequences depth [:log :pass :crash :toggle])
            ;; A pass after nothing changed is covered by only-changes-are-sent-again.
            :when (not (re-find #"(:pass :pass|:toggle :toggle)" (str/join " " ops)))]
      (fs/with-temp-dir [base {}]
        (start-run! base)
        (let [service (new-service) cfg (test-config base)]
          (cutoff! cfg)
          (doseq [[i op] (map-indexed vector ops)
                  :let [seconds (* 15 (+ 2 i))]]
            (case op
              :log (when-let [[file lines] (get chunks (:used @service 0))]
                     (append! base file lines)
                     (swap! service update :used (fnil inc 0)))
              :pass (pass! service cfg seconds)
              :crash (let [before (slurp (str (:state-file cfg)))]
                       (pass! service cfg seconds)
                       (spit (str (:state-file cfg)) before))
              :toggle (swap! service update :up? not)))
          (end-of-run! base service cfg)
          (when-not (= (normal final) (normal (:rows @service))) (swap! failures conj ops)))))
    (is (empty? (take 5 @failures)) (str (count @failures) " orders differ"))))

;; BOXP-1513: the runner writes the finish time when the agent ends and runs the code reviews after that.
(def review-ids {"boxp__lolice-2" "019e0000-0000-7000-8000-00000000000a" "boxp__arch-1" "019e0000-0000-7000-8000-00000000000b"
                 "boxp__arch-1#2" "019e0000-0000-7000-8000-00000000000c"})
(defn review!
  "One finished review: its Codex session, then its line in the usage file."
  [base seconds id & [said]]
  (let [thread (review-ids id)
        day (fs/path base ".codex" "sessions" "2026" "12" "01")
        usage (fs/path (run-dir base run-id) (str "codex-review-" (first (str/split id #"#")) "-usage.jsonl"))
        line (fn [ago type payload] {:timestamp (iso (- seconds ago)) :type type :payload payload})]
    (fs/create-dirs day)
    (spit (str (fs/path day (str "rollout-" thread ".jsonl")))
          (jsonl [(line 9 "session_meta" {:base_instructions {:text "shared review instructions"}})
                  (line 8 "turn_context" {:model "gpt-6.1-terra"})
                  (line 7 "response_item" {:type "message" :role "user" :content [{:type "input_text" :text "review this"}]})
                  (line 6 "response_item" {:type "message" :role "assistant" :content [{:type "output_text" :text (or said (str "reviewed " id))}]})
                  (line 5 "event_msg" {:type "token_count" :info {:last_token_usage {:input_tokens 100 :cached_input_tokens 40 :output_tokens 30
                                                                                     :reasoning_output_tokens 10 :total_tokens 130}}})]))
    (spit (str usage) (jsonl [{:recorded_at (iso seconds) :thread_id thread}]) :append true)
    (fs/set-last-modified-time usage (java.nio.file.attribute.FileTime/fromMillis (at seconds)))))
(defn reviews [service] (named service "generation:gpt-6.1-terra"))

(deftest a-review-after-the-end-is-delivered-once
  (with-run [base service cfg]
    (append! base "s.jsonl" [(assistant 2 "m1" (text "PR is ready"))])
    (finish! base 60)
    (pass! service cfg 130)
    (is (= 1 (count (named service "generation:claude-opus-5-6"))))
    (review! base 800 "boxp__arch-1")
    (pass! service cfg 815)
    (is (empty? (reviews service)) "the runner may still be writing")
    (finish! base 850 {:status :blocked :result "blocked" :wait-reason "owner-decision"})
    (pass! service cfg 870)
    (is (empty? (reviews service)) "the summary is still settling")
    (let [state (pass! service cfg 915)
          before (count (:sent @service))]
      (is (= 1 (count (reviews service))))
      (is (= 130 (reduce + 0 (vals (json/parse-string (str (some-> (first (reviews service)) (attr-value "langfuse.observation.usage_details"))))))))
      (is (= "owner_wait" (meta-of (root service) "run_state")) "the root shows how the run ended after the review")
      (is (= "observed" (attr-value (root service) "langfuse.trace.metadata.coverage.review_gate")))
      (is (= [1 1] ((juxt :runs_exported :runs_resent) (:metrics state))))
      (doseq [seconds [930 945 5000]] (pass! service cfg seconds))
      (is (= before (count (:sent @service))) "nothing is sent again without a new review"))))

(deftest what-a-late-review-names-is-masked-in-the-earlier-observations
  (with-run [base service cfg]
    (append! base "s.jsonl" [(assistant 2 "m1" (text (str "the word is " s-late " here")))])
    (finish! base 60)
    (pass! service cfg 130)
    (review! base 200 "boxp__arch-1" (str "found password: " s-late "\nvisible finding"))
    (pass! service cfg 270)
    (is (= 1 (count (reviews service))))
    (is (not (str/includes? (pr-str (rows service)) s-late)))))

(deftest runs-sent-before-reviews-were-counted-are-not-sent-again
  (with-run [base service cfg]
    (append! base "s.jsonl" [(assistant 2 "m1" (text "old run"))])
    (finish! base 60)
    (pass! service cfg 130)
    (lf/save-state cfg (update-in (lf/load-state cfg 0) [:markers (str ticket "/" run-id)] dissoc :reviews))
    (review! base 200 "boxp__arch-1")
    (let [before (count (:sent @service))]
      (is (some? (pass! service cfg 270)) "the pass itself works")
      (is (= before (count (:sent @service)))))))

;; Every order of the reviews, a pass, a pass that dies before it records what it queued, and the service stopping,
;; after the end of a run. The store must then hold exactly what one export with all reviews gives. The second review's
;; file sorts before the first one's, and the third is appended to a file that was already read.
(deftest every-order-of-late-reviews-ends-in-the-same-record
  (let [plan [[70 "boxp__lolice-2"] [71 "boxp__arch-1"] [72 "boxp__arch-1#2"]]
        ;; Session times are fixed by the plan; only when the files appear differs.
        add! (fn [base service] (when-let [[seconds id] (get plan (:used @service 0))]
                                  (review! base seconds id)
                                  (swap! service update :used (fnil inc 0))))
        run (fn [ops]
              (with-run [base service cfg]
                (append! base "s.jsonl" [(assistant 2 "m1" (text "PR is ready"))])
                (finish! base 60)
                (doseq [[i op] (map-indexed vector ops) :let [seconds (+ 140 (* 70 i))]]
                  (case op
                    :review (add! base service)
                    :pass (pass! service cfg seconds)
                    :crash (let [before (slurp (str (:state-file cfg)))]
                             (pass! service cfg seconds)
                             (spit (str (:state-file cfg)) before))
                    :toggle (swap! service update :up? not)))
                (dotimes [_ 3] (add! base service))
                (swap! service assoc :up? true)
                (doseq [seconds [5000 5015]] (pass! service cfg seconds))
                (:rows @service)))
        final (run [])
        depth (parse-long (or (System/getenv "LATE_TEST_DEPTH") "4"))
        failures (doall (for [ops (sequences depth [:review :pass :crash :toggle])
                              :when (not (re-find #"(:pass :pass|:toggle :toggle)" (str/join " " ops)))
                              :when (not= final (run ops))]
                          ops))]
    (is (= 9 (count final)) "root, 1 generation, 3 reviews with 1 generation each and the instructions they share")
    (is (empty? (take 5 failures)) (str (count failures) " orders differ"))))

(let [{:keys [fail error]} (run-tests)]
  (when (pos? (+ fail error)) (System/exit 1)))
