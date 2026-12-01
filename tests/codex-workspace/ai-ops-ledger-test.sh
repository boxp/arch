#!/usr/bin/env bash
# BOXP-360: AI ops ledger (docker/codex-workspace/task-board/ai_ops_ledger.bb).
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
module="${repo_root}/docker/codex-workspace/task-board/ai_ops_ledger.bb"
tmp="$(mktemp -d)"
trap 'chmod -R u+w "${tmp}" 2>/dev/null || true; rm -rf "${tmp}"' EXIT

AI_OPS_REPO="${repo_root}" AI_OPS_MODULE="${module}" AI_OPS_TMP="${tmp}" bb -e '
(require (quote [babashka.fs :as fs]) (quote [cheshire.core :as json]) (quote [clojure.string :as str]))
(load-file (System/getenv "AI_OPS_MODULE"))
(def tmp (System/getenv "AI_OPS_TMP"))
(def failures (atom []))
(defn check [label ok] (println (if ok "ok" "FAIL") label) (when-not ok (swap! failures conj label)))
(defn lines [root] (->> (fs/glob (fs/path root "ai-ops" "ledger") "events-*.jsonl")
                        (mapcat #(str/split-lines (slurp (str %))))
                        (remove str/blank?)))
(defn events [root] (map #(json/parse-string % true) (lines root)))
(defn stats [root] (ai-ops-ledger/read-stats root))
(def run "20261029T055735Z-3652ef0a-df77-40e5-87fb-1105d53cbe57")
(defn ev [root word m]
  (ai-ops-ledger/emit! root (merge {:event_id (ai-ops-ledger/event-id "BOXP-1" run word)
                                    :task_id "BOXP-1" :request_id "req:BOXP-1" :run_id run
                                    :agent "codex" :runtime "codex-cli" :action "implement"} m)))

;; allowlist and enum gate
(let [root (str (fs/path tmp "a"))
      e (ev root "started" {:event_type "run.started" :lane_from "ready" :lane_to "in-progress"
                            :title "secret title" :pr_url "https://github.com/x/y/pull/1"
                            :result "password=hunter2-not-an-enum"})
      [line] (lines root)]
  (check "event written" (some? e))
  (check "non-allowlisted keys dropped" (and (not (str/includes? line "title")) (not (str/includes? line "http"))))
  (check "non-enum value dropped" (and (not (str/includes? line "hunter2")) (nil? (:result (first (events root))))))
  (check "redacted value counted" (= 1 (:redacted-values (stats root))))
  (check "schema and source added" (= ["ai-ops-event/v0" "task-board-runner"]
                                      ((juxt :schema_version :source) (first (events root))))))

;; BOXP-883: the Waiting lane and a waiting result are known values, not redactions
(let [root (str (fs/path tmp "w"))]
  (ev root "lane" {:event_type "lane.changed" :lane_from "blocked" :lane_to "waiting"})
  (ai-ops-ledger/emit! root {:event_id (ai-ops-ledger/event-id "BOXP-2" run "lane") :task_id "BOXP-2" :request_id "req:BOXP-2"
                             :run_id run :agent "codex" :runtime "codex-cli" :action "implement"
                             :event_type "lane.changed" :lane_from "waiting" :lane_to "ready"})
  (ev root "finished" {:event_type "run.finished" :status "succeeded" :result "waiting"})
  (check "waiting lane and result kept"
         (= [["blocked" "waiting" nil] ["waiting" "ready" nil] [nil nil "waiting"]]
            (mapv (juxt :lane_from :lane_to :result) (events root))))
  (check "waiting values not counted as redaction" (zero? (or (:redacted-values (stats root)) 0))))

;; reasoning-level assignees (runner accepts e.g. codex-sol-xhigh) keep their base agent
(let [root (str (fs/path tmp "h"))]
  (ev root "started" {:event_type "run.started" :agent "codex-sol-xhigh"})
  (ev root "finished" {:event_type "run.finished" :agent "codex-terra-minimal" :status "succeeded"})
  (ev root "lane" {:event_type "lane.changed" :agent "unknown-high"})
  (ev root "correction" {:event_type "correction" :agent "claude-opus-5-5"})
  (ev root "interrupted" {:event_type "run.interrupted" :agent "claude-sonnet-5-5-high"})
  (check "reasoning suffix and Claude model version normalized to base agent"
         (= ["codex-sol" "codex-terra" nil "claude-opus" "claude-sonnet"] (mapv :agent (events root))))
  (check "normalized agent not counted as redaction" (= 1 (:redacted-values (stats root)))))

;; invalid IDs are rejected with a body-less marker
(let [root (str (fs/path tmp "b"))]
  (ai-ops-ledger/emit! root {:event_id "BOXP-1:password-hunter2" :task_id "BOXP-1" :request_id "req:BOXP-1"
                             :run_id run :event_type "run.started"})
  (ai-ops-ledger/emit! root {:event_id (ai-ops-ledger/event-id "boxp-1" run "started") :task_id "boxp-1"
                             :request_id "req:boxp-1" :run_id run :event_type "run.started"})
  (check "invalid ids rejected" (= 2 (:rejected-privacy (stats root))))
  (check "marker lines only" (= [{:privacy_rejected "upstream" :event_type "run.started"}
                                 {:privacy_rejected "upstream" :event_type "run.started"}] (vec (events root))))
  (check "no secret in marker" (not-any? #(str/includes? % "hunter2") (lines root))))

;; day file cap
(let [root (str (fs/path tmp "c"))
      f (ai-ops-ledger/day-file root)]
  (fs/create-dirs (fs/parent f))
  (spit (str f) (apply str (repeat 64 "x")))
  (with-redefs [ai-ops-ledger/max-bytes (constantly 32)]
    (check "emit returns nil when full" (nil? (ev root "started" {:event_type "run.started"}))))
  (check "dropped-full counted" (= 1 (:dropped-full (stats root))))
  (check "only a body-less loss marker appended"
         (= (str (apply str (repeat 64 "x")) "{\"collection_lost\":\"ledger_dropped\"}\n") (slurp (str f)))))

;; a lowered cap can leave a marker-less file above cap + headroom: the marker
;; must still be written once (headroom alone is not proof of a marker)
(let [root (str (fs/path tmp "c1"))
      f (ai-ops-ledger/day-file root)
      body (str (apply str (repeat 200 "x")) "\n")
      marker "{\"collection_lost\":\"ledger_dropped\"}\n"]
  (fs/create-dirs (fs/parent f))
  (spit (str f) body)
  (with-redefs [ai-ops-ledger/max-bytes (constantly 32)
                ai-ops-ledger/marker-headroom-bytes 16]
    (ev root "started" {:event_type "run.started"})
    (ev root "finished" {:event_type "run.finished" :status "succeeded"}))
  (check "lowered cap: marker appended once to marker-less file past headroom"
         (= (str body marker) (slurp (str f))))
  (check "lowered cap: both drops counted" (= 2 (:dropped-full (stats root)))))

;; a loss in the ledger reaches the aggregation: SLIs over the ledger become unknown
(let [root (str (fs/path tmp "c2"))
      sli (str (fs/path (System/getenv "AI_OPS_REPO") "docs" "project_docs" "BOXP-360" "tools" "ai_ops_sli.bb"))]
  (load-file sli)
  (let [effective (resolve (quote ai-ops-sli/effective-result))
        unmarked {:status :succeeded :action :implement}]
    (check "unmarked run before the Review retirement stays review"
           (= "review" (effective (assoc unmarked :finished-at "2026-11-03T21:11:59Z"))))
    (check "unmarked run after the Review retirement is continue"
           (= "continue" (effective (assoc unmarked :finished-at "2026-11-03T21:12:00Z"))))
    (check "unmarked run without a readable finish time stays review"
           (= "review" (effective unmarked)))
    ;; BOXP-883: a Waiting task resumes by itself, so it is unfinished work in flight, not unobserved
    (check "waiting task state is in-flight"
           (= ["in-flight" "in-flight"]
              (mapv (resolve (quote ai-ops-sli/task-outcome))
                    [[{:event_type "task.state" :snapshot "current" :status "waiting"}]
                     [{:event_type "lane.changed" :lane_from "blocked" :lane_to "waiting" :occurred_at "2026-11-04T00:00:00Z"}]]))))
  (ev root "started" {:event_type "run.started"})
  (ev root "finished" {:event_type "run.finished" :status "succeeded" :result "review"})
  (let [f (ai-ops-ledger/day-file root)
        before ((resolve (quote ai-ops-sli/aggregate*)) (events root))]
    (with-redefs [ai-ops-ledger/max-bytes (constantly (fs/size f))]
      (check "cap drop returns nil" (nil? (ev root "correction" {:event_type "correction" :correction_origin "agent-system"}))))
    (with-redefs [ai-ops-ledger/update-stats! (fn [& _] (throw (ex-info "disk" {})))]
      (ev root "lane" {:event_type "lane.changed" :lane_to "review"}))
    (let [r ((resolve (quote ai-ops-sli/aggregate*)) (events root))]
      (check "ledger without loss is determinable"
             (not= "unknown" (get-in before [:sli :agent-system-correction-task-ratio :status])))
      (check "ledger markers counted as collection loss"
             (= 2 (get-in r [:coverage :collection-lost :ledger-dropped])))
      (check "ledger loss makes correction SLI unknown"
             (= "unknown" (get-in r [:sli :agent-system-correction-task-ratio :status])))
      (check "ledger loss makes zero-tolerance unknown"
             (= "unknown" (get-in r [:zero-tolerance :critical-safety-events :status]))))))

;; concurrent emits
(let [root (str (fs/path tmp "d"))
      fs* (doall (for [_ (range 40)] (future (ev root "finished" {:event_type "run.finished" :status "succeeded"}))))]
  (run! deref fs*)
  (check "concurrent lines are valid json" (= 40 (count (events root))))
  (check "concurrent counters" (and (= 40 (:emitted (stats root)))
                                    (= 40 (get-in (stats root) [:run-finished ["codex-cli" "succeeded"]])))))

;; unwritable root never throws
(let [root (str (fs/path tmp "e"))]
  (fs/create-dirs root)
  (fs/set-posix-file-permissions root "r-xr-xr-x")
  (check "unwritable root returns nil" (nil? (ev root "started" {:event_type "run.started"})))
  (check "write-metrics on unwritable root returns nil" (nil? (ai-ops-ledger/write-metrics! root))))

;; disabled
(with-redefs [ai-ops-ledger/enabled? (constantly false)]
  (let [root (str (fs/path tmp "f"))]
    (ev root "started" {:event_type "run.started"})
    (check "disabled writes nothing" (not (fs/exists? (fs/path root "ai-ops"))))))

;; metrics exposition
(let [root (str (fs/path tmp "d"))]
  (ev root "correction" {:event_type "correction" :correction_class "gate_defect" :correction_origin "agent-system"
                         :classifier "rule" :classifier_version "correction-rules/v0" :confidence "high"
                         :evidence_event_ids [(ai-ops-ledger/event-id "BOXP-1" run "started")]})
  (ai-ops-ledger/record-gate! root "codex-review" false)
  (ai-ops-ledger/record-gate! root "https://evil" false)
  (ai-ops-ledger/record-gate! root "all" true)
  (ai-ops-ledger/record-gate! root "all" "skip")
  (check "write-metrics ok" (true? (ai-ops-ledger/write-metrics! root)))
  (let [m (slurp (str (ai-ops-ledger/metrics-path root)))]
    (doseq [s ["ai_ops_ledger_events_total{event_type=\"run.finished\"} 40"
               "ai_ops_ledger_lost_events_total{reason=\"file_full\"} 0"
               "ai_ops_runs_finished_total{runtime=\"codex-cli\",status=\"succeeded\"} 40"
               "ai_ops_review_gate_total{gate=\"codex-review\",result=\"fail\"} 1"
               "ai_ops_review_gate_total{gate=\"other\",result=\"fail\"} 1"
               "ai_ops_review_gate_total{gate=\"all\",result=\"pass\"} 1"
               "ai_ops_review_gate_total{gate=\"all\",result=\"skip\"} 1"
               "ai_ops_corrections_total{origin=\"agent-system\",class=\"gate_defect\"} 1"
               ;; never-seen allowlisted pairs are published from zero for increase()
               "ai_ops_review_gate_total{gate=\"ci\",result=\"fail\"} 0"
               "ai_ops_runs_finished_total{runtime=\"claude-cli\",status=\"failed\"} 0"
               "ai_ops_corrections_total{origin=\"unknown\",class=\"unknown\"} 0"
               "ai_ops_ledger_info{schema_version=\"ai-ops-event/v0\",definition_version=\"ledger/v1\"} 1"
               "# TYPE ai_ops_ledger_events_total counter"]]
      (check (str "metrics contain " s) (str/includes? m s)))
    (check "metrics carry no ids or urls" (not (re-find #"BOXP-|evil|http" m)))))

;; retention
(let [root (str (fs/path tmp "g"))
      old (fs/path root "ai-ops" "ledger" "events-2000-01-01.jsonl")]
  (fs/create-dirs (fs/parent old))
  (spit (str old) (str "{}\nnot json password=hunter2\n{\"event_id\":\"a\",\"event_type\":\"run.started\"}\n"
                       (json/generate-string {:event_id (ai-ops-ledger/event-id "BOXP-1" "20261029T055735Z" "started")
                                              :task_id "BOXP-1" :request_id "req:BOXP-1"
                                              :run_id "20261029T055735Z" :event_type "run.started"}) "\n"
                       "{\"event_id\":\"b\",\"event_type\":\"correction\",\"note\":\"token sk-secret\"}\n{\"collection_lost\":\"ledger_dropped\"}\n"
                       "{\"privacy_rejected\":\"upstream\"}\n{\"privacy_rejected\":\"upstream\",\"event_type\":\"effect.applied\"}\n"
                       "{\"privacy_rejected\":\"hunter2\",\"event_type\":\"password\"}\n"))
  (let [content (slurp (str old))
        archive (ai-ops-ledger/sli-archive-file root "2000-01-01" content)
        expected [{:privacy_rejected "upstream"} {:collection_lost "input_unreadable"} {:privacy_rejected "upstream" :event_type "run.started"}
                  {:privacy_rejected "upstream" :event_type "correction"} {:collection_lost "ledger_dropped"}
                  {:privacy_rejected "upstream"} {:privacy_rejected "upstream"}
                  {:privacy_rejected "upstream"}]
        read-archive (fn [] (mapcat #(map (fn [l] (json/parse-string l true)) (remove str/blank? (str/split-lines (slurp (str %)))))
                                   (ai-ops-ledger/sli-archive-files root)))]
    ;; crash after archiving but before deleting: the retry must not duplicate markers
    (with-redefs [fs/delete-if-exists (fn [_] (throw (ex-info "crash" {})))]
      (ai-ops-ledger/prune! root))
    (check "day file kept when delete fails" (fs/exists? old))
    (ev root "started" {:event_type "run.started"})
    (ai-ops-ledger/write-metrics! root)
    (check "old ledger file pruned" (not (fs/exists? old)))
    ;; unclean lines keep SLIs unknown as body-less markers; clean ordinary lines are dropped
    (check "pruned corrections, loss markers and gate-rejected lines archived as body-less markers" (= expected (read-archive)))
    (check "archive written once per day file content" (= [(str archive)] (map str (ai-ops-ledger/sli-archive-files root))))
    (check "archive holds no expired raw content" (not (re-find #"hunter2|sk-secret|password|note|\"a\"|\"b\"" (slurp (str archive)))))
    ;; the pruned date is recreated by a pending ledger_dropped marker: pruning it again
    ;; must keep the earlier archive (corrections) next to the new one
    (spit (str old) "{\"collection_lost\":\"ledger_dropped\"}\n")
    (ai-ops-ledger/prune! root)
    (check "recreated day file pruned" (not (fs/exists? old)))
    (check "earlier archive kept when the pruned date is recreated" (fs/exists? archive))
    (check "recreated day file archived in addition" (= (frequencies (conj expected {:collection_lost "ledger_dropped"})) (frequencies (read-archive))))
    (let [read-date @(resolve (symbol "ai-ops-ledger" "read-ledger-date"))]
      (check "SLI input reads both archives of the date"
             (= 9 (count (remove str/blank? (str/split-lines (read-date root "2000-01-01"))))))
      ;; recreated again but not yet deleted: day file and its own archive are not both read
      (spit (str old) "{\"collection_lost\":\"buffer_dropped\"}\n")
      (with-redefs [fs/delete-if-exists (fn [_] (throw (ex-info "crash" {})))]
        (ai-ops-ledger/prune! root))
      (check "undeleted recreated day file and its archive counted once"
             (= 10 (count (remove str/blank? (str/split-lines (read-date root "2000-01-01"))))))
      (fs/delete-if-exists old)
      (check "after deletion every incarnation is read once"
             (= 10 (count (remove str/blank? (str/split-lines (read-date root "2000-01-01"))))))
      ;; unreadable (not missing) day file or archive: counted as a loss marker, not dropped
      (spit (str old) "{\"collection_lost\":\"buffer_dropped\"}\n{\"collection_lost\":\"ledger_dropped\"}\n")
      (let [real-slurp slurp
            unreadable (fn [pred] (fn [f & opts] (if (pred (str f)) (throw (java.io.IOException. "Permission denied")) (apply real-slurp f opts))))
            n-unreadable (fn [] (count (filter #{{:collection_lost "input_unreadable"}}
                                               (map #(json/parse-string % true) (remove str/blank? (str/split-lines (read-date root "2000-01-01")))))))
            base (n-unreadable)]
        (with-redefs [slurp (unreadable #(= % (str old)))]
          (check "unreadable day file becomes an input_unreadable marker" (= (inc base) (n-unreadable))))
        (with-redefs [slurp (unreadable #(str/includes? % "sli-archive"))]
          (check "unreadable archives become input_unreadable markers"
                 (< base (n-unreadable))))
        (check "readable files add no input_unreadable marker" (= base (n-unreadable))))
      (fs/delete-if-exists old)))
  (check "current ledger file kept" (fs/exists? (ai-ops-ledger/day-file root))))

(if (seq @failures)
  (do (println "failures:" @failures) (System/exit 1))
  (println "ai-ops-ledger-test: all checks passed"))
'

# Separate processes (runner loop + manual tick) share one root: the stats
# read-modify-write and the temp file must not lose counts across processes.
concurrent_root="${tmp}/concurrent"
procs=4
per_proc=25
for _ in $(seq 1 "${procs}"); do
  AI_OPS_MODULE="${module}" AI_OPS_ROOT="${concurrent_root}" AI_OPS_N="${per_proc}" bb -e '
(load-file (System/getenv "AI_OPS_MODULE"))
(def run "20261029T055735Z-3652ef0a-df77-40e5-87fb-1105d53cbe57")
(dotimes [_ (Long/parseLong (System/getenv "AI_OPS_N"))]
  (ai-ops-ledger/emit! (System/getenv "AI_OPS_ROOT")
                       {:event_id (ai-ops-ledger/event-id "BOXP-1" run "started") :task_id "BOXP-1"
                        :request_id "req:BOXP-1" :run_id run :event_type "run.started"})
  (ai-ops-ledger/record-gate! (System/getenv "AI_OPS_ROOT") "all" "pass"))
' &
done
wait
AI_OPS_MODULE="${module}" AI_OPS_ROOT="${concurrent_root}" AI_OPS_EXPECTED="$((procs * per_proc))" bb -e '
(require (quote [babashka.fs :as fs]) (quote [clojure.string :as str]))
(load-file (System/getenv "AI_OPS_MODULE"))
(def root (System/getenv "AI_OPS_ROOT"))
(def expected (Long/parseLong (System/getenv "AI_OPS_EXPECTED")))
(def s (ai-ops-ledger/read-stats root))
(def n-lines (count (remove str/blank? (str/split-lines (slurp (str (ai-ops-ledger/day-file root)))))))
(def checks [["concurrent emitted count" (= expected (:emitted s))]
             ["concurrent gate count" (= expected (get-in s [:gate ["all" "pass"]]))]
             ["concurrent ledger lines" (= expected n-lines)]
             ["no stray temp files" (empty? (fs/glob (ai-ops-ledger/ai-ops-dir root) ".*.tmp"))]])
(doseq [[l ok] checks] (println (if ok "ok" "FAIL") l))
(when-not (every? second checks) (println "stats:" s "lines:" n-lines) (System/exit 1))
(println "ai-ops-ledger-test: concurrent checks passed")
'

# A process holding the ledger lock (hung writer) must not block runner
# lifecycle work: emit! gives up within the bounded wait, returns nil, and the
# lost write is counted once the lock is free again.
held_root="${tmp}/held"
mkdir -p "${held_root}/ai-ops"
AI_OPS_LOCK="${held_root}/ai-ops/ledger.lock" bb -e '
(with-open [f (java.io.RandomAccessFile. (System/getenv "AI_OPS_LOCK") "rw")]
  (.lock (.getChannel f))
  (spit (str (System/getenv "AI_OPS_LOCK") ".held") "1")
  (Thread/sleep 4000))
' &
holder=$!
for _ in $(seq 1 100); do
  [ -f "${held_root}/ai-ops/ledger.lock.held" ] && break
  sleep 0.05
done
CODEX_TASK_BOARD_AI_OPS_LEDGER_LOCK_TIMEOUT_MS=300 AI_OPS_MODULE="${module}" AI_OPS_ROOT="${held_root}" bb -e '
(load-file (System/getenv "AI_OPS_MODULE"))
(def root (System/getenv "AI_OPS_ROOT"))
(def run "20261029T055735Z-3652ef0a-df77-40e5-87fb-1105d53cbe57")
(defn ev [] (ai-ops-ledger/emit! root {:event_id (ai-ops-ledger/event-id "BOXP-1" run "started") :task_id "BOXP-1"
                                       :request_id "req:BOXP-1" :run_id run :event_type "run.started"}))
(def t0 (System/currentTimeMillis))
(def r (ev))
(def elapsed (- (System/currentTimeMillis) t0))
;; While another process holds the lock nothing may be appended to the day file.
(def day-written-while-held? (clojure.java.io/.exists (clojure.java.io/file (str (ai-ops-ledger/day-file root)))))
(def gate-r (ai-ops-ledger/record-gate! root "all" "pass"))
(def metrics-r (ai-ops-ledger/write-metrics! root))
(Thread/sleep 4500)
;; No emit! follows the lost write: write-metrics! alone must expose it.
(def metrics-r2 (ai-ops-ledger/write-metrics! root))
(def m (slurp (str (ai-ops-ledger/metrics-path root))))
(def s-before-emit (ai-ops-ledger/read-stats root))
(def day-lines (clojure.string/split-lines (slurp (str (ai-ops-ledger/day-file root)))))
(def r2 (ev))
(def s (ai-ops-ledger/read-stats root))
(def checks [["held lock: emit returns nil" (nil? r)]
             ["held lock: emit gives up within bound" (< elapsed 2500)]
             ["held lock: record-gate/write-metrics do not throw" (and (nil? gate-r) (nil? metrics-r))]
             ["after release: write-metrics succeeds" (true? metrics-r2)]
             ["after release: loss exported without a later emit"
              ;; one lost emit + one lost gate count
              (and (= 2 (:write-errors s-before-emit))
                   (clojure.string/includes? m "ai_ops_ledger_lost_events_total{reason=\"write_error\"} 2"))]
             ["held lock: no lost marker appended outside the lock" (not day-written-while-held?)]
             ["after release: lost event marker written by next lock holder (gate loss adds none)"
              (= ["{\"collection_lost\":\"ledger_dropped\"}"] day-lines)]
             ["after release: emit succeeds" (some? r2)]
             ["after release: lost write and gate counted" (= 2 (:write-errors s))]])
(doseq [[l ok] checks] (println (if ok "ok" "FAIL") l))
(when-not (every? second checks) (println "stats:" s "elapsed:" elapsed) (System/exit 1))
(println "ai-ops-ledger-test: held-lock checks passed")
'
wait "${holder}"

# A short-lived process (manual tick) that loses a write to a lock timeout and
# exits without flushing must not lose the count: another process's
# write-metrics! exports it.
spool_root="${tmp}/spool"
mkdir -p "${spool_root}/ai-ops"
AI_OPS_LOCK="${spool_root}/ai-ops/ledger.lock" bb -e '
(with-open [f (java.io.RandomAccessFile. (System/getenv "AI_OPS_LOCK") "rw")]
  (.lock (.getChannel f))
  (spit (str (System/getenv "AI_OPS_LOCK") ".held") "1")
  (Thread/sleep 2500))
' &
holder=$!
for _ in $(seq 1 100); do
  [ -f "${spool_root}/ai-ops/ledger.lock.held" ] && break
  sleep 0.05
done
CODEX_TASK_BOARD_AI_OPS_LEDGER_LOCK_TIMEOUT_MS=200 AI_OPS_MODULE="${module}" AI_OPS_ROOT="${spool_root}" bb -e '
(load-file (System/getenv "AI_OPS_MODULE"))
(def run "20261029T055735Z-3652ef0a-df77-40e5-87fb-1105d53cbe57")
(assert (nil? (ai-ops-ledger/emit! (System/getenv "AI_OPS_ROOT")
                                   {:event_id (ai-ops-ledger/event-id "BOXP-1" run "started") :task_id "BOXP-1"
                                    :request_id "req:BOXP-1" :run_id run :event_type "run.started"})))
'
wait "${holder}"
AI_OPS_MODULE="${module}" AI_OPS_ROOT="${spool_root}" bb -e '
(require (quote [babashka.fs :as fs]))
(load-file (System/getenv "AI_OPS_MODULE"))
(def root (System/getenv "AI_OPS_ROOT"))
(def ok (ai-ops-ledger/write-metrics! root))
(def m (slurp (str (ai-ops-ledger/metrics-path root))))
(def ok2 (ai-ops-ledger/write-metrics! root))
(def s (ai-ops-ledger/read-stats root))
(def checks [["exited process loss: write-metrics succeeds" (and (true? ok) (true? ok2))]
             ["exited process loss: exported by another process"
              (clojure.string/includes? m "ai_ops_ledger_lost_events_total{reason=\"write_error\"} 1")]
             ["exited process loss: counted once" (= 1 (:write-errors s))]
             ["exited process loss: marker written once by next lock holder"
              (= "{\"collection_lost\":\"ledger_dropped\"}\n" (slurp (str (ai-ops-ledger/day-file root))))]
             ["exited process loss: spool drained" (empty? (fs/list-dir (ai-ops-ledger/pending-write-errors-dir root)))]])
(doseq [[l ok] checks] (println (if ok "ok" "FAIL") l))
(when-not (every? second checks) (println "stats:" s) (System/exit 1))
(println "ai-ops-ledger-test: exited-process loss checks passed")
'

# Spool consumption must survive a crash between the stats update and the spool
# deletion (no double count) and a crash before the stats update (no loss).
crash_root="${tmp}/crash"
AI_OPS_MODULE="${module}" AI_OPS_ROOT="${crash_root}" bb -e '
(require (quote [babashka.fs :as fs]))
(load-file (System/getenv "AI_OPS_MODULE"))
(def root (System/getenv "AI_OPS_ROOT"))
(def spool-dir (ai-ops-ledger/pending-write-errors-dir root))
(fs/create-dirs spool-dir)
;; crash after the stats update: a and b already counted and listed as consumed
(fs/create-file (fs/path spool-dir "a")) (fs/create-file (fs/path spool-dir "b"))
(ai-ops-ledger/update-stats! root (constantly {:write-errors 2 :consumed-write-error-spool #{"a" "b"}}))
;; crash before the stats update: c spooled but not yet counted
(fs/create-file (fs/path spool-dir "c"))
(def ok (ai-ops-ledger/write-metrics! root))
(def s (ai-ops-ledger/read-stats root))
(def ok2 (ai-ops-ledger/write-metrics! root))
(def s2 (ai-ops-ledger/read-stats root))
(def checks [["crash recovery: write-metrics succeeds" (and (true? ok) (true? ok2))]
             ["crash recovery: consumed spool not counted twice, fresh spool counted" (= 3 (:write-errors s))]
             ["crash recovery: spool drained" (empty? (fs/list-dir spool-dir))]
             ["crash recovery: stable on next flush" (and (= 3 (:write-errors s2)) (empty? (:consumed-write-error-spool s2)))]])
(doseq [[l ok] checks] (println (if ok "ok" "FAIL") l))
(when-not (every? second checks) (println "stats:" s s2) (System/exit 1))
(println "ai-ops-ledger-test: spool crash-recovery checks passed")
'

# A loss spooled before the UTC date change and flushed afterwards must leave
# its marker in the loss date's day file, not the flush date's.
midnight_root="${tmp}/midnight"
AI_OPS_MODULE="${module}" AI_OPS_ROOT="${midnight_root}" bb -e '
(require (quote [babashka.fs :as fs]) (quote [clojure.string :as str]))
(load-file (System/getenv "AI_OPS_MODULE"))
(def root (System/getenv "AI_OPS_ROOT"))
(def today (ai-ops-ledger/utc-date))
(def yesterday (str (.minusDays (java.time.LocalDate/parse today) 1)))
(def before (str (.minusDays (java.time.LocalDate/parse today) 2)))
;; spooled loss from another (exited) process, recorded yesterday
(ai-ops-ledger/spool-write-error! root :event yesterday)
;; in-process fallback counter for a loss two days ago
(swap! ai-ops-ledger/unrecorded-lost-events update before (fnil inc 0))
(swap! ai-ops-ledger/unrecorded-write-errors inc)
(def spool-name (str (fs/file-name (first (fs/list-dir (ai-ops-ledger/pending-write-errors-dir root))))))
(def ok (ai-ops-ledger/write-metrics! root))
(defn markers [date] (let [p (ai-ops-ledger/day-file root date)]
                       (if (fs/exists? p) (count (filter #(str/includes? % "collection_lost") (str/split-lines (slurp (str p))))) 0)))
(def checks [["midnight: write-metrics succeeds" (true? ok)]
             ["midnight: spool name carries loss date" (= yesterday (ai-ops-ledger/lost-event-spool-date spool-name))]
             ["midnight: spooled loss marker in loss-date file" (= 1 (markers yesterday))]
             ["midnight: in-process loss marker in loss-date file" (= 1 (markers before))]
             ["midnight: no marker in flush-date file" (zero? (markers today))]
             ["midnight: both losses counted" (= 2 (:write-errors (ai-ops-ledger/read-stats root)))]
             ["midnight: legacy undated spool falls back to flush date" (= today (ai-ops-ledger/lost-event-spool-date "event-123-456-abc"))]
             ["midnight: gate spool has no date" (nil? (ai-ops-ledger/lost-event-spool-date "123-456-abc"))]])
(doseq [[l ok] checks] (println (if ok "ok" "FAIL") l))
(when-not (every? second checks) (System/exit 1))
(println "ai-ops-ledger-test: date-change loss checks passed")
'

# A marker append that fails during a flush must stay pending on disk, so a
# later process still writes it after the first (short-lived) one exits.
marker_root="${tmp}/marker-retry"
AI_OPS_MODULE="${module}" AI_OPS_ROOT="${marker_root}" bb -e '
(require (quote [babashka.fs :as fs]) (quote [clojure.string :as str]))
(load-file (System/getenv "AI_OPS_MODULE"))
(def root (System/getenv "AI_OPS_ROOT"))
(def today (ai-ops-ledger/utc-date))
(ai-ops-ledger/spool-write-error! root :event today)
(def ok1 (with-redefs [ai-ops-ledger/append-lost-marker! (fn [_] false)]
           (ai-ops-ledger/write-metrics! root)))
;; simulate the first process exiting: in-process state is gone
(reset! ai-ops-ledger/unrecorded-lost-events {})
(reset! ai-ops-ledger/unrecorded-write-errors 0)
(defn markers [] (let [p (ai-ops-ledger/day-file root today)]
                   (if (fs/exists? p) (count (filter #(str/includes? % "collection_lost") (str/split-lines (slurp (str p))))) 0)))
(def before (markers))
(def ok2 (ai-ops-ledger/write-metrics! root))
(def after (markers))
(def ok3 (ai-ops-ledger/write-metrics! root))
(def checks [["marker retry: write-metrics succeeds" (and (true? ok1) (true? ok2) (true? ok3))]
             ["marker retry: no marker while append fails" (zero? before)]
             ["marker retry: marker written by a later process" (= 1 after)]
             ["marker retry: marker not repeated" (= 1 (markers))]
             ["marker retry: obligation cleared" (empty? (fs/list-dir (ai-ops-ledger/pending-lost-markers-dir root)))]
             ["marker retry: loss counted once" (= 1 (:write-errors (ai-ops-ledger/read-stats root)))]])
(doseq [[l ok] checks] (println (if ok "ok" "FAIL") l))
(when-not (every? second checks) (System/exit 1))
(println "ai-ops-ledger-test: pending marker retry checks passed")
'

# emit! write errors: when only the marker append fails (the stats update
# succeeds), the obligation must still be kept so a later flush writes it.
emit_marker_root="${tmp}/emit-marker-retry"
AI_OPS_MODULE="${module}" AI_OPS_ROOT="${emit_marker_root}" bb -e '
(require (quote [babashka.fs :as fs]) (quote [clojure.string :as str]))
(load-file (System/getenv "AI_OPS_MODULE"))
(def root (System/getenv "AI_OPS_ROOT"))
(def today (ai-ops-ledger/utc-date))
(def ev {:event_type "run.started" :task_id "BOXP-1" :run_id "20261029T000000Z-00000000-0000-0000-0000-000000000001"})
(def r1 (with-redefs [ai-ops-ledger/append-line! (fn [_ _] (throw (ex-info "disk" {})))]
          (ai-ops-ledger/emit! root ev)))
(def obligation? (fs/exists? (fs/path (ai-ops-ledger/pending-lost-markers-dir root) today)))
(reset! ai-ops-ledger/unrecorded-lost-events {})
(reset! ai-ops-ledger/unrecorded-write-errors 0)
(defn markers [] (let [p (ai-ops-ledger/day-file root today)]
                   (if (fs/exists? p) (count (filter #(str/includes? % "collection_lost") (str/split-lines (slurp (str p))))) 0)))
(def ok (ai-ops-ledger/write-metrics! root))
(def checks [["emit marker retry: emit returns nil" (nil? r1)]
             ["emit marker retry: obligation kept after failed marker" obligation?]
             ["emit marker retry: write-metrics succeeds" (true? ok)]
             ["emit marker retry: marker written by later flush" (= 1 (markers))]
             ["emit marker retry: obligation cleared" (empty? (fs/list-dir (ai-ops-ledger/pending-lost-markers-dir root)))]
             ["emit marker retry: loss counted once" (= 1 (:write-errors (ai-ops-ledger/read-stats root)))]])
(doseq [[l ok] checks] (println (if ok "ok" "FAIL") l))
(when-not (every? second checks) (System/exit 1))
(println "ai-ops-ledger-test: emit marker retry checks passed")
'
AI_OPS_MODULE="${module}" AI_OPS_TMP="${tmp}" bb -e '
(require (quote [babashka.fs :as fs]) (quote [clojure.string :as str]))
(load-file (System/getenv "AI_OPS_MODULE"))
(def root (str (fs/path (System/getenv "AI_OPS_TMP") "sli-root")))
(def vault (str (fs/path (System/getenv "AI_OPS_TMP") "sli-vault")))
(doseq [d [(fs/path root "runs") (fs/path root "outbox") (fs/path vault "Tickets")]] (fs/create-dirs d))
(spit (str (fs/path vault "Tickets" "BOXP-1.md")) "---\ncreated: 2026-10-20\nstatus: done\nclosed: 2026-10-21\n---\n")
(assert (true? (ai-ops-ledger/refresh-sli! root vault)))
;; correction-rules/v1 (ai_ops_insight.bb prom) は v0 の export に連結する。runs/ に summary.edn が無ければ
;; ai_ops_v1_export_ok 0 だけを出し (v0 の出力は止めない)、あれば 1 と v1 系列を出す。
(assert (str/includes? (slurp (str (ai-ops-ledger/sli-path root))) "\nai_ops_v1_export_ok 0\n"))
(assert (not (str/includes? (slurp (str (ai-ops-ledger/sli-path root))) "ai_ops_v1_info")))
(let [run-id "20261020T000000Z-11111111-1111-1111-1111-111111111111"
      d (fs/path root "runs" "BOXP-1" run-id)]
  (fs/create-dirs d)
  (spit (str (fs/path d "summary.edn"))
        (pr-str {:ticket "BOXP-1" :run-id run-id :status :succeeded :action :implement :result "review" :agent "codex-sol"
                 :started-at "2026-10-20T00:00:00Z" :finished-at "2026-10-20T00:10:00Z" :updated-at "2026-10-20T00:10:00Z"})))
(ai-ops-ledger/atomic-spit! (ai-ops-ledger/sli-status-path root) "{:last-attempt 1}")
(assert (true? (ai-ops-ledger/refresh-sli! root vault)))
(let [s (slurp (str (ai-ops-ledger/sli-path root)))]
  (assert (str/includes? s "\nai_ops_v1_export_ok 1\n"))
  (assert (str/includes? s "ai_ops_v1_info{rules_version=\"correction-rules/v1\",loop_threshold=\"10\"} 1"))
  (assert (str/includes? s "ai_ops_v1_reached_review_tasks 1"))
  ;; v0 の系列は v1 の連結後も残る
  (assert (str/includes? s "ai_ops_sli_info")))
;; v1 側だけが失敗しても v0 export は成功のまま、export_ok 0 を出す
(ai-ops-ledger/atomic-spit! (ai-ops-ledger/sli-status-path root) "{:last-attempt 1}")
(with-redefs [ai-ops-ledger/insight-script "/nonexistent/ai_ops_insight.bb"]
  (assert (true? (ai-ops-ledger/refresh-sli! root vault))))
(let [s (slurp (str (ai-ops-ledger/sli-path root)))]
  (assert (str/includes? s "ai_ops_sli_info"))
  (assert (str/includes? s "\nai_ops_v1_export_ok 0\n"))
  (assert (not (str/includes? s "ai_ops_v1_info"))))
(ai-ops-ledger/atomic-spit! (ai-ops-ledger/sli-status-path root) "{:last-attempt 1}")
(assert (true? (ai-ops-ledger/refresh-sli! root vault)))
(fs/create-dirs (fs/path vault "Boards"))
(spit (str (fs/path vault "Boards" "Task Board.md")) "## Ready\n")
(ai-ops-ledger/atomic-spit! (ai-ops-ledger/sli-status-path root) "{:last-attempt 1}")
(assert (true? (ai-ops-ledger/refresh-sli! root vault)))
(assert (str/includes? (slurp (str (ai-ops-ledger/sli-path root))) "ai_ops_v2_export_ok 1"))
(let [tmpfile (java.io.File/createTempFile "v2-test" ".prom") deadline (+ (System/currentTimeMillis) 30000)]
  (assert (str/includes? (ai-ops-ledger/v2-export-text root vault tmpfile deadline 200) "ai_ops_v2_export_ok 0"))
  (with-redefs [ai-ops-ledger/slo-script "/nonexistent"]
    (let [s (ai-ops-ledger/v2-export-text root vault tmpfile deadline 10000)]
      (assert (str/includes? s "ai_ops_v2_export_ok 0"))
      (assert (not (str/includes? s "ai_ops_v2_info"))))))
(let [s (slurp (str (ai-ops-ledger/sli-path root)))
      tmpfile (java.io.File/createTempFile "outcome-test" ".prom") deadline (+ (System/currentTimeMillis) 30000)]
  (assert (str/includes? s "ai_ops_outcome_export_ok 1"))
  (assert (str/includes? s "ai_ops_outcome_info"))
  (assert (str/includes? s "ai_ops_v2_info"))
  (assert (str/includes? (ai-ops-ledger/outcome-export-text root vault tmpfile deadline 200) "ai_ops_outcome_export_ok 0"))
  (with-redefs [ai-ops-ledger/outcome-script "/nonexistent"]
    (let [out (ai-ops-ledger/outcome-export-text root vault tmpfile deadline 10000)]
      (assert (str/includes? out "ai_ops_outcome_export_ok 0"))
      (assert (not (str/includes? out "ai_ops_outcome_info")))))
  (fs/delete-if-exists tmpfile))
;; latest が無い場合は未評価として出し、既存の v2 / outcome 系列を残す。
(let [s (slurp (str (ai-ops-ledger/sli-path root)))]
  (assert (str/includes? s "ai_ops_harness_eval_present 0\n"))
  (assert (str/includes? s "ai_ops_harness_eval_export_ok 1\n"))
  (assert (not (str/includes? s "ai_ops_harness_eval_info")))
  (assert (str/includes? s "ai_ops_v2_info"))
  (assert (str/includes? s "ai_ops_outcome_info")))
(let [latest (fs/path root "ai-ops" "harness-eval" "latest")
      eval-dir (fs/path root "eval")
      tool ai-ops-ledger/harness-eval-script
      fake (str (fs/path (fs/parent (fs/parent (fs/parent (fs/parent tool)))) "tests" "harness-eval" "fake_agent.bb"))
      exec (fn [& args] @(babashka.process/process (into ["bb" tool] args) {:out :string :err :string}))]
  (fs/create-dirs (fs/parent latest))
  (let [r (exec "plan" "--out" (str eval-dir) "--only" "T01")]
    (assert (zero? (:exit r)) (:err r)))
  (let [r (exec "run" "--out" (str eval-dir) "--agent-cmd" (str "bb " fake))]
    (assert (zero? (:exit r)) (:err r)))
  (fs/create-sym-link latest eval-dir)
  (ai-ops-ledger/atomic-spit! (ai-ops-ledger/sli-status-path root) "{:last-attempt 1}")
  (assert (true? (ai-ops-ledger/refresh-sli! root vault)))
  (let [s (slurp (str (ai-ops-ledger/sli-path root)))]
    (assert (str/includes? s "ai_ops_harness_eval_present 1\n"))
    (assert (str/includes? s "ai_ops_harness_eval_export_ok 1\n"))
    (assert (str/includes? s "ai_ops_harness_eval_regression{"))
    (assert (str/includes? s "ai_ops_v2_info"))
    (assert (str/includes? s "ai_ops_outcome_info")))
  (let [tmpfile (java.io.File/createTempFile "harness-test" ".prom")
        deadline (+ (System/currentTimeMillis) 30000)
        fail-text (with-redefs [ai-ops-ledger/harness-eval-script "/nonexistent"]
                    (ai-ops-ledger/harness-eval-export-text root tmpfile deadline 10000))
        n (count (.getBytes fail-text "UTF-8"))]
    (assert (= fail-text (ai-ops-ledger/harness-eval-export-text root tmpfile deadline n)))
    (assert (= "" (ai-ops-ledger/harness-eval-export-text root tmpfile deadline (dec n))))
    (with-redefs [ai-ops-ledger/run-sli-command! (fn [_ f _] (spit f "") true)]
      (assert (= fail-text (ai-ops-ledger/harness-eval-export-text root tmpfile deadline 10000))))
    (assert (= fail-text (ai-ops-ledger/harness-eval-export-text root tmpfile 0 10000)))
    (fs/delete-if-exists tmpfile))
  (fs/delete latest)
  (fs/create-dirs latest)
  (ai-ops-ledger/atomic-spit! (ai-ops-ledger/sli-status-path root) "{:last-attempt 1}")
  (assert (true? (ai-ops-ledger/refresh-sli! root vault)))
  (let [s (slurp (str (ai-ops-ledger/sli-path root)))]
    (assert (str/includes? s "ai_ops_harness_eval_present 1\n"))
    (assert (str/includes? s "ai_ops_harness_eval_export_ok 0\n"))
    (assert (not (str/includes? s "ai_ops_harness_eval_info")))
    (assert (str/includes? s "ai_ops_v2_info"))
    (assert (str/includes? s "ai_ops_outcome_info"))
    (assert (:last-success (ai-ops-ledger/read-sli-status root))))
  (fs/delete-tree latest))
(println "ai-ops-ledger-test: harness evaluation absent, valid and broken")
(def old (slurp (str (ai-ops-ledger/sli-path root))))
;; 容量上限付近: v1 の追記は実際に追記するバイト数で判定し、v0 の出力を上限超えにしない。
;; (旧実装は余白を 128 bytes 固定と見積もり、export_ok の HELP/TYPE/値だけでそれを超えて sli.prom 全体が
;;  sli-limit を超え、sli-snapshot が空文字になって v0 の SLI まで消えていた)
(let [v0-len (count (.getBytes (first (str/split old #"# HELP ai_ops_v1_info")) "UTF-8"))
      fail-tail-len (with-redefs [ai-ops-ledger/insight-script "/nonexistent/ai_ops_insight.bb"]
                      (count (.getBytes (ai-ops-ledger/v1-export-text root (java.io.File/createTempFile "v1-" ".prom") (System/currentTimeMillis) Long/MAX_VALUE) "UTF-8")))]
  ;; v1 本体は入らないが export_ok 0 の行は入る余白 -> v0 + export_ok 0、snapshot は空にならない
  (with-redefs [ai-ops-ledger/sli-limit (+ v0-len fail-tail-len 8)]
    (ai-ops-ledger/atomic-spit! (ai-ops-ledger/sli-status-path root) "{:last-attempt 1}")
    (assert (true? (ai-ops-ledger/refresh-sli! root vault)))
    (let [s (slurp (str (ai-ops-ledger/sli-path root)))]
      (assert (<= (count (.getBytes s "UTF-8")) ai-ops-ledger/sli-limit))
      (assert (str/includes? s "ai_ops_sli_info"))
      (assert (str/includes? s "\nai_ops_v1_export_ok 0\n"))
      (assert (not (str/includes? s "ai_ops_v1_info")))
      (assert (str/includes? (ai-ops-ledger/sli-snapshot root) "ai_ops_sli_info"))))
  ;; export_ok 0 の行すら入らない余白 -> v0 だけを書き、snapshot は空にならない
  (with-redefs [ai-ops-ledger/sli-limit (+ v0-len 8)]
    (ai-ops-ledger/atomic-spit! (ai-ops-ledger/sli-status-path root) "{:last-attempt 1}")
    (assert (true? (ai-ops-ledger/refresh-sli! root vault)))
    (let [s (slurp (str (ai-ops-ledger/sli-path root)))]
      (assert (<= (count (.getBytes s "UTF-8")) ai-ops-ledger/sli-limit))
      (assert (str/includes? s "ai_ops_sli_info"))
      (assert (not (str/includes? s "ai_ops_v1_export_ok")))
      (assert (str/includes? (ai-ops-ledger/sli-snapshot root) "ai_ops_sli_info")))))
;; 上限を戻せば v1 本体と export_ok 1 が再び連結される (timestamp 系列は秒で変わるため全文比較はしない)
(ai-ops-ledger/atomic-spit! (ai-ops-ledger/sli-status-path root) "{:last-attempt 1}")
(assert (true? (ai-ops-ledger/refresh-sli! root vault)))
(let [s (slurp (str (ai-ops-ledger/sli-path root)))]
  (assert (str/includes? s "ai_ops_sli_info"))
  (assert (str/includes? s "ai_ops_v1_info"))
  (assert (str/includes? s "\nai_ops_v1_export_ok 1\n")))
(def old (slurp (str (ai-ops-ledger/sli-path root))))
(println "ai-ops-ledger-test: v1 append respects the byte budget near sli-limit")
(assert (str/includes? old "ai_ops_sli_info"))
(assert (ai-ops-ledger/write-metrics! root))
(assert (str/includes? (slurp (str (ai-ops-ledger/metrics-path root))) "ai_ops_sli_info"))
(assert (nil? (ai-ops-ledger/refresh-sli! root "/missing")))
(with-redefs [ai-ops-ledger/sli-interval (constantly 1)]
  (ai-ops-ledger/atomic-spit! (ai-ops-ledger/sli-status-path root) "{:last-attempt 1}")
  (assert (false? (ai-ops-ledger/refresh-sli! root "/missing")))
  (assert (= old (slurp (str (ai-ops-ledger/sli-path root)))))
  (assert (= 1 (:failures (ai-ops-ledger/read-sli-status root))))
  (ai-ops-ledger/atomic-spit! (ai-ops-ledger/sli-status-path root) "{:last-attempt 1}")
  (let [real-run ai-ops-ledger/run-sli-command!]
    (with-redefs [ai-ops-ledger/sli-timeout (constantly 1)
                  ai-ops-ledger/run-sli-command! (fn [_ output deadline] (real-run ["sh" "-c" "sleep 30 & wait"] output deadline))]
      (let [start (System/currentTimeMillis)]
        (assert (false? (ai-ops-ledger/refresh-sli! root vault)))
        (assert (< (- (System/currentTimeMillis) start) 5000))
        (assert (= 1 (:failures (ai-ops-ledger/read-sli-status root))))
        (assert (= old (slurp (str (ai-ops-ledger/sli-path root)))))))))
(println "ai-ops-ledger-test: SLI export success, failure, interval and timeout passed")
(defn determinable [] (re-find #"ai_ops_collection_lost_events_total\{reason=\"ledger_dropped\"\} (\d+)" (slurp (str (ai-ops-ledger/sli-path root)))))
(with-redefs [ai-ops-ledger/sli-interval (constantly 1)]
  (ai-ops-ledger/atomic-spit! (ai-ops-ledger/sli-status-path root) "{:last-attempt 1}")
  (assert (true? (ai-ops-ledger/refresh-sli! root vault)))
  (def before (determinable))
  (fs/create-dirs (ai-ops-ledger/ledger-dir root))
  ;; a complete ledger_dropped marker plus a partially appended line
  (spit (str (ai-ops-ledger/day-file root "2026-10-21")) "{\"collection_lost\":\"ledger_dropped\"}\n{\"event_id\":\"BOXP-1")
  (ai-ops-ledger/atomic-spit! (ai-ops-ledger/sli-status-path root) "{:last-attempt 1}")
  (assert (true? (ai-ops-ledger/refresh-sli! root vault)))
  (let [text (slurp (str (ai-ops-ledger/sli-path root))) after (determinable)]
    (println "ledger merge: before" (second before) "after" (second after))
    (assert (= "0" (second before)) "no ledger loss before the ledger file exists")
    (assert (= "1" (second after)) "ledger_dropped marker must reach the SLI aggregate")
    (assert (not (re-find #"ai_ops_input_malformed_lines_total(\{[^}]*\})? [1-9]" text)) "partial ledger line must not be read")))
;; retention: an expired day file holding the marker is pruned, but the marker
;; survives in the SLI archive so the all-history SLI stays unknown
(spit (str (ai-ops-ledger/day-file root "2000-01-01")) "{\"collection_lost\":\"ledger_dropped\"}\n")
(fs/delete-if-exists (ai-ops-ledger/day-file root "2026-10-21"))
(ai-ops-ledger/prune! root)
(assert (not (fs/exists? (ai-ops-ledger/day-file root "2000-01-01"))) "expired day file must be pruned")
(ai-ops-ledger/atomic-spit! (ai-ops-ledger/sli-status-path root) "{:last-attempt 1}")
(with-redefs [ai-ops-ledger/sli-interval (constantly 1)]
  (assert (true? (ai-ops-ledger/refresh-sli! root vault))))
(assert (= "1" (second (determinable))) "pruned ledger_dropped marker must still reach the SLI aggregate")
;; archived but not yet deleted (concurrent refresh or failed delete): the day
;; file and its archive copy must not both be counted
(spit (str (ai-ops-ledger/day-file root "2000-01-01")) "{\"collection_lost\":\"ledger_dropped\"}\n")
(with-redefs [fs/delete-if-exists (fn [_] (throw (ex-info "crash" {})))]
  (ai-ops-ledger/prune! root))
(assert (fs/exists? (ai-ops-ledger/day-file root "2000-01-01")))
(assert (seq (ai-ops-ledger/sli-archive-files-for root "2000-01-01")))
(ai-ops-ledger/atomic-spit! (ai-ops-ledger/sli-status-path root) "{:last-attempt 1}")
(with-redefs [ai-ops-ledger/sli-interval (constantly 1)]
  (assert (true? (ai-ops-ledger/refresh-sli! root vault))))
(assert (= "1" (second (determinable))) "archive and undeleted day file must not double-count markers")
(fs/delete-tree (ai-ops-ledger/ledger-dir root))
(let [real-run ai-ops-ledger/run-sli-command! calls (atom 0)]
  (with-redefs [ai-ops-ledger/sli-interval (constantly 1)
                ai-ops-ledger/run-sli-command! (fn [args output deadline] (swap! calls inc) (Thread/sleep 1500) (real-run args output deadline))]
    (ai-ops-ledger/atomic-spit! (ai-ops-ledger/sli-status-path root) "{:last-attempt 1}")
    (let [start (System/currentTimeMillis)]
      (assert (true? (ai-ops-ledger/refresh-sli-async! root vault)))
      (assert (nil? (ai-ops-ledger/refresh-sli-async! root vault)) "second refresh must not start while one runs")
      (assert (< (- (System/currentTimeMillis) start) 500) "async refresh must not block the caller"))
    (loop [i 0] (when (and @ai-ops-ledger/sli-refresh-running (< i 100)) (Thread/sleep 100) (recur (inc i))))
    (assert (not @ai-ops-ledger/sli-refresh-running))
    ;; extract + prom (v0) + insight (v1) + slo (v2) + outcome
    (assert (= 5 @calls))))
(println "ai-ops-ledger-test: SLI export ledger merge and async refresh passed")'

# A refresh in another process (resident loop vs manual tick) holds sli.lock
# from the due check through saving sli.prom: a concurrent refresh must skip
# without running the aggregate or touching sli.prom / the export status.
sli_root="${tmp}/sli-root"
AI_OPS_LOCK="${sli_root}/ai-ops/sli.lock" bb -e '
(with-open [f (java.io.RandomAccessFile. (System/getenv "AI_OPS_LOCK") "rw")]
  (.lock (.getChannel f))
  (spit (str (System/getenv "AI_OPS_LOCK") ".held") "1")
  (Thread/sleep 3000))
' &
sli_holder=$!
for _ in $(seq 1 100); do
  [ -f "${sli_root}/ai-ops/sli.lock.held" ] && break
  sleep 0.05
done
AI_OPS_MODULE="${module}" AI_OPS_TMP="${tmp}" bb -e '
(require (quote [babashka.fs :as fs]))
(load-file (System/getenv "AI_OPS_MODULE"))
(def root (str (fs/path (System/getenv "AI_OPS_TMP") "sli-root")))
(def vault (str (fs/path (System/getenv "AI_OPS_TMP") "sli-vault")))
(ai-ops-ledger/atomic-spit! (ai-ops-ledger/sli-status-path root) "{:last-attempt 1}")
(def before (slurp (str (ai-ops-ledger/sli-path root))))
(def calls (atom 0))
(with-redefs [ai-ops-ledger/sli-interval (constantly 1)
              ai-ops-ledger/run-sli-command! (fn [& _] (swap! calls inc) false)]
  (assert (nil? (ai-ops-ledger/refresh-sli! root vault)) "refresh must skip while another process holds sli.lock"))
(assert (zero? @calls) "aggregate must not run while another process refreshes")
(assert (= "{:last-attempt 1}" (slurp (str (ai-ops-ledger/sli-status-path root)))) "export status must not be overwritten")
(assert (= before (slurp (str (ai-ops-ledger/sli-path root)))) "sli.prom must not be overwritten")
(println "ai-ops-ledger-test: SLI refresh cross-process lock passed")'
wait "${sli_holder}"
AI_OPS_MODULE="${module}" AI_OPS_TMP="${tmp}" bb -e '
(require (quote [babashka.fs :as fs]))
(load-file (System/getenv "AI_OPS_MODULE"))
(def root (str (fs/path (System/getenv "AI_OPS_TMP") "sli-root")))
(def vault (str (fs/path (System/getenv "AI_OPS_TMP") "sli-vault")))
(with-redefs [ai-ops-ledger/sli-interval (constantly 1)]
  (assert (true? (ai-ops-ledger/refresh-sli! root vault)) "refresh must run once the other process releases sli.lock"))
(println "ai-ops-ledger-test: SLI refresh after lock release passed")'
# Hermes ledger mirror: opt-in の取り込みコマンドで snapshot を作り SLI 入力へ join する。取り込み失敗時は
# 前回 snapshot + source_stale marker (partial/stale)、容量超過・空出力は失敗、未設定なら何もしない。
AI_OPS_MODULE="${module}" AI_OPS_TMP="${tmp}" bb -e '
(require (quote [babashka.fs :as fs]) (quote [clojure.string :as str]) (quote [cheshire.core :as json]) (quote [clojure.edn]))
(load-file (System/getenv "AI_OPS_MODULE"))
(def root (str (fs/path (System/getenv "AI_OPS_TMP") "hermes-root")))
(def vault (str (fs/path (System/getenv "AI_OPS_TMP") "hermes-vault")))
(doseq [d [(fs/path root "runs") (fs/path root "outbox") (fs/path vault "Tickets")]] (fs/create-dirs d))
(spit (str (fs/path vault "Tickets" "BOXP-1.md")) "---\ncreated: 2026-10-20\nstatus: done\nclosed: 2026-10-21\n---\n")
(def src (str (fs/path (System/getenv "AI_OPS_TMP") "hermes-source.jsonl")))
(def conv "conv-29344c58-47e8-dc1a-68fd-feab0fc10335")
(def hermes-lines
  [(json/generate-string {:schema_version "ai-ops-event/v0" :source "hermes-observer" :runtime "hermes" :task_id conv :request_id conv
                          :event_type "run.started" :occurred_at "2026-10-31T00:00:03Z" :occurred_precision "second"
                          :run_id "20261031T000003Z-ee2d7526" :event_id (str conv "/20261031T000003Z-ee2d7526:started")})
   (json/generate-string {:schema_version "ai-ops-event/v0" :source "hermes-observer" :runtime "hermes" :task_id conv :request_id conv
                          :event_type "run.finished" :status "succeeded" :occurred_at "2026-10-31T00:00:09Z" :occurred_precision "second"
                          :run_id "20261031T000003Z-ee2d7526" :event_id (str conv "/20261031T000003Z-ee2d7526:finished")})])
(spit src (str (str/join "\n" hermes-lines) "\n"))
;; reserve (既定 45 秒) を引いても取り込み時間が残るよう、遅い CI runner でも尽きない十分先の期限にする
(def far-deadline (+ (System/currentTimeMillis) 3600000))
(defn snapshot-maps [] (map #(json/parse-string % true) (str/split-lines (slurp (str (ai-ops-ledger/hermes-mirror-path root))))))
(def hermes-maps (map #(json/parse-string % true) hermes-lines))
;; 未設定: 何もしない (nil)、入力にも何も足さない
(let [t (java.io.File/createTempFile "ai-ops-hermes-input-" ".jsonl")]
  (assert (nil? (ai-ops-ledger/mirror-hermes-ledger! root far-deadline)))
  (assert (true? (ai-ops-ledger/append-hermes-mirror! root (str t))))
  (assert (zero? (.length t)))
  (assert (not (fs/exists? (ai-ops-ledger/hermes-mirror-dir root)))))
(with-redefs [ai-ops-ledger/hermes-mirror-command (constantly (str "cat " src))
              ai-ops-ledger/sli-interval (constantly 1)]
  ;; 成功: snapshot と status、SLI 入力へ連結、集計で hermes_conversation が connected・会話/turn 数が出る
  (assert (true? (ai-ops-ledger/mirror-hermes-ledger! root far-deadline)))
  (assert (= hermes-maps (snapshot-maps)) (pr-str (snapshot-maps)))
  (let [s (ai-ops-ledger/read-hermes-mirror-status root)]
    (assert (= 2 (:lines s))) (assert (:last-success s)) (assert (not (ai-ops-ledger/hermes-mirror-stale? s))))
  (assert (true? (ai-ops-ledger/refresh-sli! root vault)))
  (let [p (slurp (str (ai-ops-ledger/sli-path root)))]
    (assert (str/includes? p "ai_ops_sli_source_connected{sli=\"hermes_conversation\"} 1") p)
    (assert (str/includes? p "ai_ops_sli_source_partial{sli=\"hermes_conversation\"} 0"))
    (assert (str/includes? p "ai_ops_hermes_conversations 1"))
    (assert (str/includes? p "ai_ops_hermes_conversation_turns{kind=\"finished_succeeded\"} 1"))
    (assert (str/includes? p "ai_ops_guardrail_tasks{kind=\"conversations_unobserved\"} 1"))
    ;; Hermes の turn は Board の run 数に混ぜない
    (assert (str/includes? p "ai_ops_runs{status=\"all\"} 0") p)
    (assert (not (str/includes? p "sli=\"hermes_conversation\",category")) "joined hermes must not be listed as unknown"))
  (let [m (ai-ops-ledger/sli-export-metrics root)]
    (assert (str/includes? m "ai_ops_hermes_mirror_enabled 1"))
    (assert (str/includes? m "ai_ops_hermes_mirror_stale 0"))
    (assert (str/includes? m "ai_ops_hermes_mirror_snapshot_lines{kind=\"hermes\"} 2")))
  ;; 整形式の foreign 行だけで欠測を知らせ、秘密や ID を保存しない。
  (let [foreign (json/generate-string {:source "secret-foreign-source" :event_type "approval.requested" :event_id "secret-foreign-id" :body "secret-foreign-body"})]
    (spit src (str (str/join "\n" hermes-lines) "\n" foreign "\n"))
    (assert (true? (ai-ops-ledger/mirror-hermes-ledger! root far-deadline)))
    (let [snap (slurp (str (ai-ops-ledger/hermes-mirror-path root))) s (ai-ops-ledger/read-hermes-mirror-status root)]
      (assert (= (conj (vec hermes-maps) {:collection_lost "input_unreadable"}) (vec (snapshot-maps))) snap)
      (assert (= 1 (:foreign-lines s)))
      (assert (not (str/includes? snap "secret-foreign"))))
    (ai-ops-ledger/atomic-spit! (ai-ops-ledger/sli-status-path root) "{:last-attempt 1}")
    (assert (true? (ai-ops-ledger/refresh-sli! root vault)))
    (let [p (slurp (str (ai-ops-ledger/sli-path root)))]
      (assert (str/includes? p "ai_ops_runs{status=\"all\"} 0") p)
      (assert (str/includes? p "ai_ops_sli_determinable{sli=\"duplicate_approval\"} 0") p))
    (let [t (java.io.File/createTempFile "ai-ops-foreign-" ".jsonl")]
      (ai-ops-ledger/append-hermes-mirror! root (str t))
      (ai-ops-ledger/run-sli-command! ["bb" ai-ops-ledger/sli-script "aggregate" (str t)] (str t ".out") far-deadline)
      (let [r (clojure.edn/read-string (slurp (str t ".out")))]
        (doseq [k [:duplicate-approval :agent-system-correction-task-ratio :first-acceptance-conformance]]
          (assert (= "unknown" (get-in r [:sli k :status])) (pr-str r)))))
    (let [before (slurp (str (ai-ops-ledger/hermes-mirror-path root)))]
      (spit src (str foreign "\n"))
      (assert (false? (ai-ops-ledger/mirror-hermes-ledger! root far-deadline)))
      (assert (= "no_events" (:last-failure (ai-ops-ledger/read-hermes-mirror-status root))))
      (assert (= before (slurp (str (ai-ops-ledger/hermes-mirror-path root)))))
      (let [markers (slurp (str (ai-ops-ledger/hermes-mirror-failed-markers-path root)))]
        (assert (= [{:collection_lost "input_unreadable"}] (map #(json/parse-string % true) (str/split-lines markers))) markers)
        (assert (not (str/includes? markers "secret-foreign")))))
    (spit src (str (str/join "\n" hermes-lines) "\n"))
    (assert (true? (ai-ops-ledger/mirror-hermes-ledger! root far-deadline))))
  ;; JSON でない行は input_unreadable marker に、他 source の行も marker にして件数を残す
  (spit src (str (str/join "\n" hermes-lines) "\nnot json\n" (json/generate-string {:source "task-board-runner" :event_type "run.started"}) "\n"))
  (assert (true? (ai-ops-ledger/mirror-hermes-ledger! root far-deadline)))
  (let [snap (slurp (str (ai-ops-ledger/hermes-mirror-path root))) s (ai-ops-ledger/read-hermes-mirror-status root)]
    (assert (str/includes? snap "{\"collection_lost\":\"input_unreadable\"}") snap)
    (assert (not (str/includes? snap "task-board-runner")))
    (assert (= 1 (:malformed-lines s))) (assert (= 1 (:foreign-lines s))) (assert (= 4 (:lines s))))
  ;; 追記途中の末尾行 (改行なし) は落とすが、落とした取り込みは「成功」にしない: snapshot は最新の完全な行で置き換えつつ
  ;; partial として記録し、集計入力には stale marker を付ける (末尾が書き込み途中の approval.requested だった場合に
  ;; 承認を欠いた snapshot で重複承認率を確定しない)。次の完全な取り込みで解消する
  (spit src (str (str/join "\n" hermes-lines) "\n{\"source\":\"hermes-observer\",\"event_type\":\"approval.requ"))
  (assert (false? (ai-ops-ledger/mirror-hermes-ledger! root far-deadline)) "a pull that dropped an unterminated tail line is not a clean success")
  ;; 落とした末尾行の種別は判別できないので、snapshot 自体に input_unreadable marker を残す (是正 SLI も確定させない)
  (assert (= (conj (vec hermes-maps) {:collection_lost "input_unreadable"}) (snapshot-maps)) "complete lines replace the snapshot plus a lost-input marker for the dropped tail")
  (let [s (ai-ops-ledger/read-hermes-mirror-status root) m (ai-ops-ledger/sli-export-metrics root)]
    (assert (= "partial" (:last-result s)) (pr-str s))
    (assert (= 1 (:truncated-tail-lines s))) (assert (= 1 (:partial-pulls s)))
    (assert (ai-ops-ledger/hermes-mirror-stale? s) "partial snapshot stays stale until a complete pull")
    (assert (str/includes? m "ai_ops_hermes_mirror_stale 1") m)
    (assert (str/includes? m "ai_ops_hermes_mirror_partial_pulls_total 1") m)
    (assert (str/includes? m "ai_ops_hermes_mirror_snapshot_lines{kind=\"truncated_tail\"} 1") m))
  (let [t (java.io.File/createTempFile "ai-ops-hermes-input-" ".jsonl")]
    (ai-ops-ledger/append-hermes-mirror! root (str t))
    (let [lines (str/split-lines (slurp (str t)))]
      (assert (= 4 (count lines)) (pr-str lines))
      (assert (= ai-ops-ledger/hermes-stale-marker-line (last lines)) "stale marker follows the partial snapshot")
      (assert (not (str/includes? (slurp (str t)) "approval.requ")) "the dropped tail never reaches the input"))
    ;; 集計側: 重複承認率は stale snapshot として unknown、是正率も落とした行 (種別不明) を欠落として unknown
    (ai-ops-ledger/run-sli-command! ["bb" ai-ops-ledger/sli-script "aggregate" (str t)] (str t ".out") far-deadline)
    (let [out (slurp (str t ".out")) r (clojure.edn/read-string out)]
      (assert (str/includes? out ":stale-snapshot-markers 1") out)
      (assert (re-find #":duplicate-approval\s*\{:status \"unknown\"" out) out)
      (assert (= "unknown" (get-in r [:sli :agent-system-correction-task-ratio :status])) "a dropped tail line may have been a correction: the correction SLI must not settle")))
  ;; 初めて欠落した末尾行が是正 (correction) で、既存の failed-pull marker が無い場合も是正率を確定しない。
  ;; Board 側の是正済み task があっても (是正 event を欠いた snapshot で) 是正率が確定値にならない
  (let [board-corr (json/generate-string {:schema_version "ai-ops-event/v0" :source "task-board-runner" :runtime "codex-cli" :task_id "BOXP-1" :request_id "req:BOXP-1"
                                          :event_type "correction" :correction_class "instruction_violation" :correction_origin "agent-system" :classifier "rule"
                                          :occurred_at "2026-10-20T01:00:00Z" :occurred_precision "second" :run_id "20261020T010000Z-aaaaaaaa"
                                          :event_id "BOXP-1/20261020T010000Z-aaaaaaaa:correction"})
        board-fin (json/generate-string {:schema_version "ai-ops-event/v0" :source "task-board-runner" :runtime "codex-cli" :task_id "BOXP-1" :request_id "req:BOXP-1"
                                         :event_type "run.finished" :status "succeeded" :result "review" :occurred_at "2026-10-20T02:00:00Z" :occurred_precision "second"
                                         :run_id "20261020T010000Z-aaaaaaaa" :event_id "BOXP-1/20261020T010000Z-aaaaaaaa:finished"})]
    (spit src (str (str/join "\n" hermes-lines) "\n{\"source\":\"hermes-observer\",\"event_type\":\"correc"))
    (assert (false? (ai-ops-ledger/mirror-hermes-ledger! root far-deadline)))
    (assert (not (fs/exists? (ai-ops-ledger/hermes-mirror-failed-markers-path root))) "no earlier failed-pull marker in this scenario")
    (let [t (java.io.File/createTempFile "ai-ops-hermes-input-" ".jsonl")]
      (spit (str t) (str board-corr "\n" board-fin "\n"))
      (ai-ops-ledger/append-hermes-mirror! root (str t))
      (ai-ops-ledger/run-sli-command! ["bb" ai-ops-ledger/sli-script "aggregate" (str t)] (str t ".out") far-deadline)
      (let [r (clojure.edn/read-string (slurp (str t ".out")))]
        (assert (= "unknown" (get-in r [:sli :agent-system-correction-task-ratio :status])) (pr-str (get-in r [:sli :agent-system-correction-task-ratio])))
        (assert (= "unknown" (get-in r [:sli :first-acceptance-conformance :status])))
        (assert (= "unknown" (get-in r [:sli :duplicate-approval :status])))))
    ;; 後続の取り込みが失敗しても (snapshot は不完全なまま) marker は snapshot に残り、是正率は unknown のまま
    (with-redefs [ai-ops-ledger/hermes-mirror-command (constantly "false")]
      (assert (false? (ai-ops-ledger/mirror-hermes-ledger! root far-deadline)))
      (assert (= "command" (:last-failure (ai-ops-ledger/read-hermes-mirror-status root)))))
    (let [t (java.io.File/createTempFile "ai-ops-hermes-input-" ".jsonl")]
      (spit (str t) (str board-corr "\n" board-fin "\n"))
      (ai-ops-ledger/append-hermes-mirror! root (str t))
      (ai-ops-ledger/run-sli-command! ["bb" ai-ops-ledger/sli-script "aggregate" (str t)] (str t ".out") far-deadline)
      (assert (= "unknown" (get-in (clojure.edn/read-string (slurp (str t ".out"))) [:sli :agent-system-correction-task-ratio :status])) "the incomplete snapshot keeps its marker after a later failed pull"))
    ;; 完全な取り込みで snapshot が置き換わり marker も消える: 是正率は確定値に戻る
    (spit src (str (str/join "\n" hermes-lines) "\n"))
    (assert (true? (ai-ops-ledger/mirror-hermes-ledger! root far-deadline)))
    (assert (= hermes-maps (snapshot-maps)))
    (let [t (java.io.File/createTempFile "ai-ops-hermes-input-" ".jsonl")]
      (spit (str t) (str board-corr "\n" board-fin "\n"))
      (ai-ops-ledger/append-hermes-mirror! root (str t))
      (ai-ops-ledger/run-sli-command! ["bb" ai-ops-ledger/sli-script "aggregate" (str t)] (str t ".out") far-deadline)
      (assert (not= "unknown" (get-in (clojure.edn/read-string (slurp (str t ".out"))) [:sli :agent-system-correction-task-ratio :status])) "the correction SLI settles again after a complete pull")))
  ;; source 欠落/不正 (非文字列・空・識別子でない) の JSON 行は他 source の行と区別せず捨てない: 承認/是正の source を失った
  ;; Hermes event かもしれないので input_unreadable marker として snapshot に残し、関連 SLI を確定させない。
  ;; 整った別 source 名の行も foreign として数え marker にする
  (let [no-source (json/generate-string (dissoc (first hermes-maps) :source))
        bad-sources [(json/generate-string (assoc (first hermes-maps) :source 42))
                     (json/generate-string (assoc (first hermes-maps) :source ""))
                     (json/generate-string (assoc (first hermes-maps) :source "Hermes Observer!"))]
        foreign (json/generate-string {:source "task-board-runner" :event_type "approval.requested"})]
    (spit src (str (str/join "\n" (concat hermes-lines [no-source] bad-sources [foreign])) "\n"))
    (assert (true? (ai-ops-ledger/mirror-hermes-ledger! root far-deadline)) "a complete pull with valid events still succeeds")
    (let [snap (snapshot-maps) s (ai-ops-ledger/read-hermes-mirror-status root) m (ai-ops-ledger/sli-export-metrics root)]
      (assert (= hermes-maps (take 2 snap)))
      (assert (= 5 (count (filter #(= {:collection_lost "input_unreadable"} %) snap))) (pr-str snap))
      (assert (not (some #(= "task-board-runner" (:source %)) snap)) "a well-formed foreign source is not retained")
      (assert (= 4 (:missing-source-lines s)) (pr-str s)) (assert (= 1 (:foreign-lines s))) (assert (zero? (:malformed-lines s)))
      (assert (str/includes? m "ai_ops_hermes_mirror_snapshot_lines{kind=\"missing_source\"} 4") m))
    (let [t (java.io.File/createTempFile "ai-ops-hermes-input-" ".jsonl")]
      (ai-ops-ledger/append-hermes-mirror! root (str t))
      (ai-ops-ledger/run-sli-command! ["bb" ai-ops-ledger/sli-script "aggregate" (str t)] (str t ".out") far-deadline)
      (let [r (clojure.edn/read-string (slurp (str t ".out")))]
        (assert (= "unknown" (get-in r [:sli :duplicate-approval :status])) "an approval whose source was lost must not settle the approval SLI")
        (assert (= "unknown" (get-in r [:sli :agent-system-correction-task-ratio :status])))))
    (spit src (str (str/join "\n" hermes-lines) "\n"))
    (assert (true? (ai-ops-ledger/mirror-hermes-ledger! root far-deadline)))
    (assert (= hermes-maps (snapshot-maps))))
  ;; 完全な取り込みで解消
  (spit src (str (str/join "\n" hermes-lines) "\n"))
  (assert (true? (ai-ops-ledger/mirror-hermes-ledger! root far-deadline)))
  (let [s (ai-ops-ledger/read-hermes-mirror-status root)]
    (assert (= "ok" (:last-result s))) (assert (zero? (:truncated-tail-lines s))) (assert (= 2 (:partial-pulls s)) "two partial pulls so far")
    (assert (not (ai-ops-ledger/hermes-mirror-stale? s)))
    (assert (str/includes? (ai-ops-ledger/sli-export-metrics root) "ai_ops_hermes_mirror_stale 0")))
  ;; allowlist 外の key (本文・引数等) と長すぎる値は snapshot に保存しない (集計側 gate の前で落とす)
  (spit src (str (json/generate-string (assoc (first hermes-maps) :body "secret text" :tool_args {:q "x"} :status (apply str (repeat 300 "a")))) "\n"))
  (assert (true? (ai-ops-ledger/mirror-hermes-ledger! root far-deadline)))
  (let [snap (slurp (str (ai-ops-ledger/hermes-mirror-path root))) m (first (snapshot-maps)) s (ai-ops-ledger/read-hermes-mirror-status root)]
    (assert (not (str/includes? snap "secret text")) snap)
    (assert (not (str/includes? snap "tool_args")))
    (assert (= "redacted" (:status m)))
    (assert (= 2 (:dropped-keys s)))
    (assert (= 1 (:redacted-values s)))
    (assert (str/includes? (ai-ops-ledger/sli-export-metrics root) "ai_ops_hermes_mirror_snapshot_lines{kind=\"dropped_keys\"} 2"))
    (assert (str/includes? (ai-ops-ledger/sli-export-metrics root) "ai_ops_hermes_mirror_snapshot_lines{kind=\"redacted_values\"} 1")))
  ;; 許可 key でも値の形式が集計側 gate と合わない短い値 (本文・秘密値が入り得る) は保存前に redact し、
  ;; event_id / task_id / request_id / run_id が形式外の event は本文・ID なしの privacy_rejected marker に置換する
  (spit src (str (json/generate-string (assoc (first hermes-maps) :status "password hunter2 in status" :occurred_at "2026-10-31 00:00:03 secret"
                                              :agent "someone@example.com" :lane_to "not-a-lane")) "\n"
                 (json/generate-string (assoc (second hermes-maps) :event_id "conv-secret-token-hunter2-value")) "\n"
                 (json/generate-string (assoc (second hermes-maps) :task_id "my secret task" :event_type "approval.requested")) "\n"
                 (json/generate-string (assoc (second hermes-maps) :run_id "run secret" :event_type "not-an-enum")) "\n"))
  (assert (true? (ai-ops-ledger/mirror-hermes-ledger! root far-deadline)))
  (let [snap (slurp (str (ai-ops-ledger/hermes-mirror-path root))) ms (vec (snapshot-maps)) s (ai-ops-ledger/read-hermes-mirror-status root)]
    (doseq [secret ["hunter2" "secret" "example.com" "not-a-lane" "not-an-enum"]]
      (assert (not (str/includes? snap secret)) (str secret " must not reach the snapshot: " snap)))
    (assert (= ["redacted" "redacted" "redacted" "redacted"] ((juxt :status :occurred_at :agent :lane_to) (first ms))) (pr-str (first ms)))
    (assert (= (:event_id (first hermes-maps)) (:event_id (first ms))) "valid identifiers are kept")
    (assert (= {:privacy_rejected "upstream" :event_type "run.finished"} (nth ms 1)) (pr-str (nth ms 1)))
    (assert (= {:privacy_rejected "upstream" :event_type "approval.requested"} (nth ms 2)))
    (assert (= {:privacy_rejected "upstream"} (nth ms 3)) "invalid event_type is not copied into the marker")
    (assert (= 1 (:hermes-lines s))) (assert (= 3 (:rejected-lines s))) (assert (= 4 (:redacted-values s)))
    (assert (str/includes? (ai-ops-ledger/sli-export-metrics root) "ai_ops_hermes_mirror_snapshot_lines{kind=\"rejected\"} 3"))
    ;; 集計側は upstream 拒否として計数し、是正に影響し得る種別があるので zero-tolerance / 是正 SLI を確定しない
    (let [t (java.io.File/createTempFile "ai-ops-hermes-input-" ".jsonl")]
      (ai-ops-ledger/append-hermes-mirror! root (str t))
      (let [r (with-out-str (ai-ops-ledger/run-sli-command! ["bb" ai-ops-ledger/sli-script "aggregate" (str t)] (str t ".out") far-deadline))
            out (slurp (str t ".out"))]
        (assert (str/includes? out ":privacy-rejected-upstream 3") out))))
  ;; 集計側の gate は保存済み snapshot の値を 1 つも redact/拒否しない (保存前の検証が集計側と同じであること)
  (spit src (str (str/join "\n" hermes-lines) "\n"))
  (assert (true? (ai-ops-ledger/mirror-hermes-ledger! root far-deadline)))
  (let [t (java.io.File/createTempFile "ai-ops-hermes-input-" ".jsonl")]
    (ai-ops-ledger/append-hermes-mirror! root (str t))
    (ai-ops-ledger/run-sli-command! ["bb" ai-ops-ledger/sli-script "aggregate" (str t)] (str t ".out") far-deadline)
    (let [out (slurp (str t ".out"))]
      (assert (str/includes? out ":privacy-rejected-upstream 0") out)
      (assert (str/includes? out ":privacy-rejected-invalid-id 0") out)))
  (spit src (str (str/join "\n" hermes-lines) "\n"))
  (assert (true? (ai-ops-ledger/mirror-hermes-ledger! root far-deadline))))
;; 失敗 (コマンド異常終了): 前回 snapshot を保持し stale。SLI refresh は成功のまま、hermes は partial/stale で接続済みにしない
(with-redefs [ai-ops-ledger/hermes-mirror-command (constantly "exit 3") ai-ops-ledger/sli-interval (constantly 1)]
  (assert (false? (ai-ops-ledger/mirror-hermes-ledger! root far-deadline)))
  (let [s (ai-ops-ledger/read-hermes-mirror-status root)]
    (assert (= 3 (:failures s)) "earlier foreign-only and partial-tail failures are counted") (assert (= "command" (:last-failure s))) (assert (ai-ops-ledger/hermes-mirror-stale? s)))
  (assert (= hermes-maps (snapshot-maps)) "previous snapshot kept")
  (ai-ops-ledger/atomic-spit! (ai-ops-ledger/sli-status-path root) "{:last-attempt 1}")
  (assert (true? (ai-ops-ledger/refresh-sli! root vault)))
  (let [p (slurp (str (ai-ops-ledger/sli-path root))) m (ai-ops-ledger/sli-export-metrics root)]
    (assert (str/includes? p "ai_ops_sli_source_connected{sli=\"hermes_conversation\"} 0") p)
    (assert (str/includes? p "ai_ops_sli_source_partial{sli=\"hermes_conversation\"} 1"))
    (assert (str/includes? p "ai_ops_source_stale_snapshot_markers{source=\"hermes-observer\"} 1"))
    (assert (str/includes? p "ai_ops_hermes_conversations 1") "last good snapshot still joined")
    (assert (str/includes? m "ai_ops_hermes_mirror_stale 1"))
    ;; 直接の失敗 1 回 + refresh-sli! 内の再取り込み失敗 1 回 (+ partial-tail の command 失敗と foreign-only 失敗が各 1 回)
    (assert (str/includes? m "ai_ops_hermes_mirror_failures_total 4") m)))
;; 空出力と容量超過も失敗 (snapshot は置き換えない)
(with-redefs [ai-ops-ledger/hermes-mirror-command (constantly "true")]
  (assert (false? (ai-ops-ledger/mirror-hermes-ledger! root far-deadline)))
  (assert (= "empty" (:last-failure (ai-ops-ledger/read-hermes-mirror-status root)))))
(with-redefs [ai-ops-ledger/hermes-mirror-command (constantly (str "cat " src)) ai-ops-ledger/hermes-mirror-max-bytes (constantly 16)]
  (assert (false? (ai-ops-ledger/mirror-hermes-ledger! root far-deadline)))
  (assert (= "too_large" (:last-failure (ai-ops-ledger/read-hermes-mirror-status root))))
  (assert (= 6 (:failures (ai-ops-ledger/read-hermes-mirror-status root)))))
;; 無限に出力するコマンド: 上限 (メモリ内) で打ち切り、ディスクに一時ファイルを書かず、タイムアウトを待たない
(with-redefs [ai-ops-ledger/hermes-mirror-command (constantly "yes") ai-ops-ledger/hermes-mirror-max-bytes (constantly 65536) ai-ops-ledger/hermes-mirror-timeout (constantly 20)]
  (let [t0 (System/currentTimeMillis)]
    (assert (false? (ai-ops-ledger/mirror-hermes-ledger! root far-deadline)))
    (assert (= "too_large" (:last-failure (ai-ops-ledger/read-hermes-mirror-status root))))
    (assert (< (- (System/currentTimeMillis) t0) 5000) "overflow must stop the command immediately")
    (assert (= hermes-maps (snapshot-maps)) "previous snapshot kept")
    (assert (empty? (filter #(let [n (str (fs/file-name %))] (and (str/starts-with? n "ai-ops-hermes-") (not (str/starts-with? n "ai-ops-hermes-input-")))) (fs/list-dir (fs/temp-dir)))) "no temp file left")))
;; 未設定/未取得の間は snapshot 件数を 0 として公開しない
(let [root2 (str (fs/path (System/getenv "AI_OPS_TMP") "hermes-root-2"))]
  (with-redefs [ai-ops-ledger/hermes-mirror-command (constantly "exit 1")]
    (assert (false? (ai-ops-ledger/mirror-hermes-ledger! root2 far-deadline)))
    (let [m (ai-ops-ledger/sli-export-metrics root2)]
      (assert (not (str/includes? m "ai_ops_hermes_mirror_snapshot_lines")) m)
      ;; 初回失敗: 前回 snapshot すら無いが、Hermes の承認履歴が入力に無いことは stale として伝える
      (assert (str/includes? m "ai_ops_hermes_mirror_stale 1") m)
      (assert (str/includes? m "ai_ops_hermes_mirror_failures_total 1")))
    ;; 初回失敗 (タイムアウト/コマンドエラー) でも集計入力に stale marker を出し、他 source の承認があっても承認 SLI を確定しない
    (let [t (java.io.File/createTempFile "ai-ops-hermes-input-" ".jsonl")]
      (assert (true? (ai-ops-ledger/append-hermes-mirror! root2 (str t))))
      (assert (= [{:source_stale "hermes-observer"}] (map #(json/parse-string % true) (str/split-lines (slurp (str t))))) (slurp (str t))))
    (let [vault2 (str (fs/path (System/getenv "AI_OPS_TMP") "hermes-vault-2"))
          run-dir (fs/path root2 "runs" "BOXP-2" "20261020T000000Z-aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")]
      (fs/create-dirs (fs/path vault2 "Tickets")) (fs/create-dirs (fs/path root2 "outbox")) (fs/create-dirs run-dir)
      (spit (str (fs/path vault2 "Tickets" "BOXP-2.md")) "---\ncreated: 2026-10-20\nstatus: review\n---\n")
      (spit (str (fs/path run-dir "summary.edn")) (pr-str {:ticket "BOXP-2" :run-id "20261020T000000Z-aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa" :status :succeeded :action :implement :result "review" :agent "codex" :lane "In Progress" :started-at "2026-10-20T00:00:00Z" :finished-at "2026-10-20T01:00:00Z" :updated-at "2026-10-20T01:00:00Z"}))
      (fs/create-dirs (fs/path root2 "ai-ops"))
      (spit (str (fs/path root2 "ai-ops" "events-2026-10-20.jsonl"))
            (str (json/generate-string {:schema_version "ai-ops-event/v0" :source "task-board-runner" :event_id "BOXP-2/20261020T000000Z-aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa:req1" :task_id "BOXP-2" :run_id "20261020T000000Z-aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa" :event_type "approval.requested" :approval_key "op:0000000a" :occurred_at "2026-10-20T00:10:00Z"}) "\n"
                 (json/generate-string {:schema_version "ai-ops-event/v0" :source "task-board-runner" :event_id "BOXP-2/20261020T000000Z-aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa:req2" :task_id "BOXP-2" :run_id "20261020T000000Z-aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa" :event_type "approval.requested" :approval_key "op:0000000b" :occurred_at "2026-10-20T00:20:00Z"}) "\n"))
      (with-redefs [ai-ops-ledger/sli-interval (constantly 1)]
        (assert (true? (ai-ops-ledger/refresh-sli! root2 vault2))))
      (let [p (slurp (str (ai-ops-ledger/sli-path root2)))]
        (assert (str/includes? p "ai_ops_source_stale_snapshot_markers{source=\"hermes-observer\"} 1") p)
        (assert (str/includes? p "ai_ops_sli_determinable{sli=\"duplicate_approval\"} 0") "approval SLI must stay unknown while Hermes history was never obtained")
        (assert (str/includes? p "ai_ops_sli_unknown_info{sli=\"duplicate_approval\",category=\"history_missing\",reason_code=\"stale_source_snapshot\"} 1") p)
        (assert (str/includes? p "ai_ops_sli_unknown_info{sli=\"hermes_conversation\",category=\"history_missing\",reason_code=\"stale_source_snapshot\"} 1") p)
        (assert (str/includes? p "ai_ops_sli_source_connected{sli=\"hermes_conversation\"} 0"))))))
;; 有効な hermes-observer event が 1 件もない出力 (途中行だけ / 他 source だけ / 全行破損) は成功にせず前回 snapshot を保持する
(doseq [[label text] [["partial line only" "{\"source\":\"hermes-observer\",\"event_type\":\"run.sta"]
                      ["foreign source only" (str (json/generate-string {:source "task-board-runner" :event_type "run.started"}) "\n")]
                      ["malformed only" "not json\nstill not json\n"]
                      ["rejected only" (str (json/generate-string (assoc (first hermes-maps) :event_id "bad id")) "\n")]]]
  (spit src text)
  (with-redefs [ai-ops-ledger/hermes-mirror-command (constantly (str "cat " src))]
    (let [before (slurp (str (ai-ops-ledger/hermes-mirror-path root)))]
      (assert (false? (ai-ops-ledger/mirror-hermes-ledger! root far-deadline)) label)
      (let [s (ai-ops-ledger/read-hermes-mirror-status root)]
        (assert (= "no_events" (:last-failure s)) (str label ": " (pr-str s)))
        (assert (ai-ops-ledger/hermes-mirror-stale? s) label))
      (assert (= before (slurp (str (ai-ops-ledger/hermes-mirror-path root)))) (str label ": previous snapshot must be kept")))))
;; no_events でも検出した拒否・破損 marker は捨てず、次の成功まで集計入力へ付ける (全行の ID が不正になった場合に
;; 是正に影響し得る拒否を集計側が認識できず、関連 SLI が確定したままになっていた)。直前の "rejected only" の marker が残る
(let [fp (ai-ops-ledger/hermes-mirror-failed-markers-path root)]
  (assert (fs/exists? fp) "markers from the no_events pull must be kept")
  ;; 直前の "partial line only"、"foreign source only"、"malformed only" の
  ;; marker も上書きされずに残る (連続失敗で積み上げる)
  (assert (= [{:collection_lost "input_unreadable"} {:collection_lost "input_unreadable"} {:collection_lost "input_unreadable"} {:collection_lost "input_unreadable"} {:privacy_rejected "upstream" :event_type "run.started"}]
             (map #(json/parse-string % true) (str/split-lines (slurp (str fp))))) (slurp (str fp)))
  (assert (str/includes? (ai-ops-ledger/sli-export-metrics root) "ai_ops_hermes_mirror_failed_pull_marker_lines 5"))
  ;; 全行が approval.requested で ID 不正: 前回 snapshot + stale + 拒否 marker が入力に付き、重複承認・zero-tolerance は unknown
  (spit src (str (json/generate-string (assoc (second hermes-maps) :event_type "approval.requested" :approval_key "op:0000000a" :event_id "bad id")) "\n"
                 (json/generate-string (assoc (second hermes-maps) :event_type "approval.requested" :approval_key "op:0000000a" :event_id "bad id 2")) "\n"))
  (with-redefs [ai-ops-ledger/hermes-mirror-command (constantly (str "cat " src))]
    (assert (false? (ai-ops-ledger/mirror-hermes-ledger! root far-deadline)))
    (assert (= "no_events" (:last-failure (ai-ops-ledger/read-hermes-mirror-status root))))
    ;; 連続失敗では前回の marker (run.started の拒否) を上書きせず積み上げる: 前回検出した是正・run の欠落が
    ;; 今回の承認拒否で消えると、完全な取り込みが成功する前に是正 SLI が確定してしまう
    (assert (= 7 (ai-ops-ledger/hermes-mirror-failed-marker-lines root)) "markers from earlier failed pulls must be kept")
    (let [t (java.io.File/createTempFile "ai-ops-hermes-input-" ".jsonl")]
      (ai-ops-ledger/append-hermes-mirror! root (str t))
      (let [lines (str/split-lines (slurp (str t)))]
        (assert (= hermes-maps (map #(json/parse-string % true) (take 2 lines))) "last good snapshot still joined")
        (assert (some #(= {:source_stale "hermes-observer"} (json/parse-string % true)) lines) (pr-str lines))
        (assert (= 1 (count (filter #(= {:privacy_rejected "upstream" :event_type "run.started"} (json/parse-string % true)) lines))) (pr-str lines))
        (assert (= 4 (count (filter #(= {:collection_lost "input_unreadable"} (json/parse-string % true)) lines))) (pr-str lines))
        (assert (= 2 (count (filter #(= {:privacy_rejected "upstream" :event_type "approval.requested"} (json/parse-string % true)) lines))) (pr-str lines))
        (assert (not (str/includes? (slurp (str t)) "bad id")) "rejected identifiers never reach the SLI input"))
      (ai-ops-ledger/run-sli-command! ["bb" ai-ops-ledger/sli-script "aggregate" (str t)] (str t ".out") far-deadline)
      (let [out (slurp (str t ".out")) r (clojure.edn/read-string out)]
        (assert (= 3 (get-in r [:coverage :privacy-rejected-upstream])) out)
        (assert (= 4 (get-in r [:coverage :collection-lost :input-unreadable])) out)
        (assert (= "unknown" (get-in r [:sli :duplicate-approval :status])) out)
        (assert (= 7 (get-in r [:sli :duplicate-approval :lost-events])) "rejected approvals, unreadable lines and the stale snapshot marker (not the run.started rejection) are reported as lost, not as an unconnected source")
        (assert (= 1 (get-in r [:sli :duplicate-approval :stale-snapshot-markers])) out)
        ;; stale の間は失敗中に Hermes 側で起きた是正/effect も入力に無い: 是正率・zero-tolerance も確定しない
        (assert (= "unknown" (get-in r [:sli :agent-system-correction-task-ratio :status])) out)
        (assert (= 1 (get-in r [:sli :agent-system-correction-task-ratio :stale-snapshot-markers])) out)
        (assert (= 1 (get-in r [:zero-tolerance :duplicate-effects :stale-snapshot-markers])) out)
        (assert (= "unknown" (get-in r [:zero-tolerance :critical-safety-events :status])) out)
        (assert (= 3 (get-in r [:zero-tolerance :critical-safety-events :rejected-events])) out))))
  ;; 是正の拒否 → 承認だけの拒否 と連続しても、是正の欠落は集計入力に残り是正 SLI は unknown のまま
  (let [root3 (str (fs/create-temp-dir {:prefix "ai-ops-mirror-seq-"})) src3 (str root3 "/src.jsonl")
        corr (json/generate-string (assoc (first hermes-maps) :event_type "correction" :correction_class "instruction_violation" :correction_origin "agent-system" :classifier "rule" :event_id "bad id"))
        appr (json/generate-string (assoc (second hermes-maps) :event_type "approval.requested" :approval_key "op:0000000a" :event_id "bad id"))
        board-corr (json/generate-string {:event_id "BOXP-7/20261020T000000Z-aaaa:started" :task_id "BOXP-7" :run_id "20261020T000000Z-aaaa" :event_type "run.started" :occurred_at "2026-10-20T00:00:00Z"})
        board-fin (json/generate-string {:event_id "BOXP-7/20261020T000000Z-aaaa:finished" :task_id "BOXP-7" :run_id "20261020T000000Z-aaaa" :event_type "run.finished" :status "succeeded" :result "review" :occurred_at "2026-10-20T01:00:00Z"})]
    (spit src3 (str corr "\n"))
    (with-redefs [ai-ops-ledger/hermes-mirror-command (constantly (str "cat " src3))]
      (assert (false? (ai-ops-ledger/mirror-hermes-ledger! root3 far-deadline)))
      (spit src3 (str appr "\n"))
      (assert (false? (ai-ops-ledger/mirror-hermes-ledger! root3 far-deadline)))
      (assert (= 2 (ai-ops-ledger/hermes-mirror-failed-marker-lines root3)) "the correction marker must survive the next failed pull")
      (assert (str/includes? (ai-ops-ledger/sli-export-metrics root3) "ai_ops_hermes_mirror_failed_pull_marker_lines 2"))
      (let [t (java.io.File/createTempFile "ai-ops-hermes-input-" ".jsonl")]
        (spit (str t) (str board-corr "\n" board-fin "\n"))
        (ai-ops-ledger/append-hermes-mirror! root3 (str t))
        (ai-ops-ledger/run-sli-command! ["bb" ai-ops-ledger/sli-script "aggregate" (str t)] (str t ".out") far-deadline)
        (let [out (slurp (str t ".out")) r (clojure.edn/read-string out)]
          (assert (= "unknown" (get-in r [:sli :agent-system-correction-task-ratio :status])) "a lost correction keeps the correction SLI unknown across consecutive failed pulls")
          (assert (= "unknown" (get-in r [:sli :duplicate-approval :status])) out))))
    ;; 上限: 行数上限を超えた分は overflow として計数し、保持分だけでも関連 SLI は unknown のまま
    (with-redefs [ai-ops-ledger/hermes-mirror-command (constantly (str "cat " src3))
                  ai-ops-ledger/hermes-mirror-failed-markers-max-lines (constantly 2)]
      (assert (false? (ai-ops-ledger/mirror-hermes-ledger! root3 far-deadline)))
      (assert (= 2 (ai-ops-ledger/hermes-mirror-failed-marker-lines root3)) "capped")
      (assert (= 1 (:failed-markers-overflow (ai-ops-ledger/read-hermes-mirror-status root3))))
      (assert (str/includes? (ai-ops-ledger/sli-export-metrics root3) "ai_ops_hermes_mirror_failed_pull_markers_overflow_total 1"))
      ;; 上限到達後も別種別の欠落は隠れない: 先頭に全 SLI へ効く input_unreadable marker を置き、種別ごとに 1 行は残す
      ;; (旧実装は先着順で [corr appr] を残し、承認拒否で上限に達した後の是正拒否は捨てられていた)
      ;; 上限が種別数より小さくても、全 SLI に効く input_unreadable marker を先頭に残す (旧実装は先着順 [corr appr])
      (let [kept (map #(json/parse-string % true) (str/split-lines (slurp (str (ai-ops-ledger/hermes-mirror-failed-markers-path root3)))))]
        (assert (= {:collection_lost "input_unreadable"} (first kept)) (pr-str kept))))
    ;; 逆順 (承認拒否 x3 で上限到達 → 是正拒否): 上限 (3) の範囲で種別ごとに 1 行ずつ残り、重複分だけを捨てる。
    ;; 先着順なら是正拒否の marker は捨てられ、stale marker は是正 SLI を unknown にしないため是正率が確定していた
    (let [root4 (str (fs/create-temp-dir {:prefix "ai-ops-mirror-cap-"})) src4 (str root4 "/src.jsonl")]
      (spit src4 (str appr "\n" appr "\n" appr "\n"))
      (with-redefs [ai-ops-ledger/hermes-mirror-command (constantly (str "cat " src4))
                    ai-ops-ledger/hermes-mirror-failed-markers-max-lines (constantly 3)]
        (assert (false? (ai-ops-ledger/mirror-hermes-ledger! root4 far-deadline)))
        (assert (= 3 (ai-ops-ledger/hermes-mirror-failed-marker-lines root4)))
        (spit src4 (str corr "\n"))
        (assert (false? (ai-ops-ledger/mirror-hermes-ledger! root4 far-deadline)))
        (let [kept (map #(json/parse-string % true) (str/split-lines (slurp (str (ai-ops-ledger/hermes-mirror-failed-markers-path root4)))))]
          (assert (= [{:collection_lost "input_unreadable"}
                      {:privacy_rejected "upstream" :event_type "approval.requested"}
                      {:privacy_rejected "upstream" :event_type "correction"}]
                     kept) (pr-str kept)))
        ;; 再度の超過でも input_unreadable は 1 行のまま (種別の枠を潰さない)
        (spit src4 (str appr "\n"))
        (assert (false? (ai-ops-ledger/mirror-hermes-ledger! root4 far-deadline)))
        (let [kept (map #(json/parse-string % true) (str/split-lines (slurp (str (ai-ops-ledger/hermes-mirror-failed-markers-path root4)))))]
          (assert (= 1 (count (filter #(= {:collection_lost "input_unreadable"} %) kept))) (pr-str kept))
          (assert (some #(= {:privacy_rejected "upstream" :event_type "correction"} %) kept) (pr-str kept)))
        (assert (= 2 (:failed-markers-overflow (ai-ops-ledger/read-hermes-mirror-status root4))))
        (let [t (java.io.File/createTempFile "ai-ops-hermes-input-" ".jsonl")]
          (spit (str t) (str board-corr "\n" board-fin "\n"))
          (ai-ops-ledger/append-hermes-mirror! root4 (str t))
          (ai-ops-ledger/run-sli-command! ["bb" ai-ops-ledger/sli-script "aggregate" (str t)] (str t ".out") far-deadline)
          (let [out (slurp (str t ".out")) r (clojure.edn/read-string out)]
            (assert (= "unknown" (get-in r [:sli :agent-system-correction-task-ratio :status])) "a correction rejection after the cap was reached must still keep the correction SLI unknown")
            (assert (= "unknown" (get-in r [:sli :duplicate-approval :status])) out))))))
  ;; 途中行だけの出力は前回の marker を残し、落とした途中行 (種別不明) の input_unreadable marker を 1 行積む
  (spit src "{\"source\":\"hermes-observer\",\"event_type\":\"run.sta")
  (with-redefs [ai-ops-ledger/hermes-mirror-command (constantly (str "cat " src))]
    (assert (false? (ai-ops-ledger/mirror-hermes-ledger! root far-deadline)))
    (assert (= 8 (ai-ops-ledger/hermes-mirror-failed-marker-lines root)) "markers stay until a pull succeeds; the dropped tail adds a lost-input marker"))
  ;; 末尾行を落とした partial pull では marker を消さない (落とした行が前回検出した是正拒否なら、stale marker だけでは
  ;; 是正 SLI が確定してしまう)。snapshot は完全な行で置き換わり、marker は集計入力に付いたまま
  (spit src (str (str/join "\n" hermes-lines) "\n{\"source\":\"hermes-observer\",\"event_type\":\"correc"))
  (with-redefs [ai-ops-ledger/hermes-mirror-command (constantly (str "cat " src))]
    (assert (false? (ai-ops-ledger/mirror-hermes-ledger! root far-deadline)))
    (assert (= "partial" (:last-result (ai-ops-ledger/read-hermes-mirror-status root))))
    (assert (fs/exists? fp) "a partial pull must not delete the failed-pull markers")
    (assert (= 8 (ai-ops-ledger/hermes-mirror-failed-marker-lines root)))
    (let [t (java.io.File/createTempFile "ai-ops-hermes-input-" ".jsonl")]
      (ai-ops-ledger/append-hermes-mirror! root (str t))
      (let [lines (map #(json/parse-string % true) (str/split-lines (slurp (str t))))]
        (assert (= hermes-maps (take 2 lines)) "complete lines replaced the snapshot")
        (assert (some #(= {:source_stale "hermes-observer"} %) lines))
        (assert (= 1 (count (filter #(= {:privacy_rejected "upstream" :event_type "run.started"} %) lines))) "earlier markers still reach the SLI input"))))
  ;; 完全な取り込み (ledger 全体の再読) で marker は不要になり消える
  (spit src (str (str/join "\n" hermes-lines) "\n"))
  (with-redefs [ai-ops-ledger/hermes-mirror-command (constantly (str "cat " src))]
    (assert (true? (ai-ops-ledger/mirror-hermes-ledger! root far-deadline)))
    (assert (not (fs/exists? fp)))
    (assert (zero? (ai-ops-ledger/hermes-mirror-failed-marker-lines root)))
    (assert (str/includes? (ai-ops-ledger/sli-export-metrics root) "ai_ops_hermes_mirror_failed_pull_marker_lines 0"))
    (let [t (java.io.File/createTempFile "ai-ops-hermes-input-" ".jsonl")]
      (ai-ops-ledger/append-hermes-mirror! root (str t))
      (assert (= hermes-maps (map #(json/parse-string % true) (str/split-lines (slurp (str t))))) "no marker after success"))))
(spit src (str (str/join "\n" hermes-lines) "\n"))
;; 時間予算: SLI deadline のうち後続 (prom / v1) の reserve を残した範囲しか待たない。残り時間が reserve 以下なら
;; コマンドを実行せず no_time で前回 snapshot を使う
(let [probe (str (fs/path (System/getenv "AI_OPS_TMP") "hermes-probe"))]
  (with-redefs [ai-ops-ledger/hermes-mirror-command (constantly (str "touch " probe "; cat " src)) ai-ops-ledger/hermes-mirror-reserve (constantly 45)]
    (assert (false? (ai-ops-ledger/mirror-hermes-ledger! root (+ (System/currentTimeMillis) 44000))))
    (assert (= "no_time" (:last-failure (ai-ops-ledger/read-hermes-mirror-status root))))
    (assert (not (fs/exists? probe)) "command must not run when no time is left")
    (assert (= hermes-maps (snapshot-maps)) "previous snapshot kept"))
  ;; deadline まで 46s あっても reserve 45s を引いた 1s しか待たない (SLI deadline まで待たない)
  (with-redefs [ai-ops-ledger/hermes-mirror-command (constantly (str "sleep 30; cat " src)) ai-ops-ledger/hermes-mirror-reserve (constantly 45) ai-ops-ledger/hermes-mirror-timeout (constantly 30)]
    (let [t0 (System/currentTimeMillis)]
      (assert (false? (ai-ops-ledger/mirror-hermes-ledger! root (+ t0 46000))))
      (assert (< (- (System/currentTimeMillis) t0) 8000) "pull must stop at deadline minus reserve")
      (assert (= "timeout" (:last-failure (ai-ops-ledger/read-hermes-mirror-status root)))))))
;; refresh-sli! 全体: mirror が遅くても prom まで時間が残り、SLI refresh は成功する (前回 snapshot + stale marker)
(with-redefs [ai-ops-ledger/hermes-mirror-command (constantly "sleep 60") ai-ops-ledger/sli-interval (constantly 1)
              ai-ops-ledger/sli-timeout (constantly 25) ai-ops-ledger/hermes-mirror-reserve (constantly 15) ai-ops-ledger/hermes-mirror-timeout (constantly 60)]
  (ai-ops-ledger/atomic-spit! (ai-ops-ledger/sli-status-path root) "{:last-attempt 1}")
  (let [t0 (System/currentTimeMillis)]
    (assert (true? (ai-ops-ledger/refresh-sli! root vault)) "SLI refresh must succeed after a slow mirror")
    (assert (< (- (System/currentTimeMillis) t0) 25000))
    (let [p (slurp (str (ai-ops-ledger/sli-path root)))]
      (assert (str/includes? p "ai_ops_sli_source_partial{sli=\"hermes_conversation\"} 1") p)
      (assert (str/includes? p "ai_ops_hermes_conversations 1") "last good snapshot still joined"))))
;; タイムアウト: 上限を超えるコマンドは打ち切り、失敗として記録する (runner を止めない)
(with-redefs [ai-ops-ledger/hermes-mirror-command (constantly "sleep 30") ai-ops-ledger/hermes-mirror-timeout (constantly 1)]
  (let [t0 (System/currentTimeMillis)]
    (assert (false? (ai-ops-ledger/mirror-hermes-ledger! root far-deadline)))
    (assert (< (- (System/currentTimeMillis) t0) 10000) "pull must be bounded by the mirror timeout")
    (assert (= "timeout" (:last-failure (ai-ops-ledger/read-hermes-mirror-status root))))))
;; 読めない snapshot は input_unreadable marker として集計入力に入る (黙って落とさない)
(when-not (= "root" (System/getProperty "user.name"))
  (let [t (java.io.File/createTempFile "ai-ops-hermes-input-" ".jsonl") p (ai-ops-ledger/hermes-mirror-path root)]
    (fs/set-posix-file-permissions p "---------")
    (with-redefs [ai-ops-ledger/hermes-mirror-command (constantly "true")]
      (assert (true? (ai-ops-ledger/append-hermes-mirror! root (str t)))))
    (fs/set-posix-file-permissions p "rw-r--r--")
    (assert (str/includes? (slurp t) "{\"collection_lost\":\"input_unreadable\"}"))))
;; status.edn が書けない (ディスク容量不足・権限喪失) 間に取り込みが失敗しても、古い snapshot を最新として集計しない:
;; status には前回の "ok" が残るが、取り込み結果は戻り値 / この process の記録で集計側へ渡し stale marker を付ける
(let [root2 (str (fs/path (System/getenv "AI_OPS_TMP") "hermes-root-status-fail"))
      status-path (ai-ops-ledger/hermes-mirror-status-path root2)
      orig-spit ai-ops-ledger/atomic-spit!
      appr (fn [i] (json/generate-string {:schema_version "ai-ops-event/v0" :source "task-board-runner" :runtime "codex-cli" :task_id "BOXP-1" :request_id "req:BOXP-1"
                                          :event_type "approval.requested" :approval_key "approval:0123456789abcdef" :occurred_at (str "2026-10-20T0" i ":00:00Z") :occurred_precision "second"
                                          :run_id "20261020T010000Z-aaaaaaaa" :event_id (str "BOXP-1/20261020T010000Z-aaaaaaaa:approval-" i)}))]
  (fs/create-dirs root2)
  (spit src (str (str/join "\n" hermes-lines) "\n"))
  (with-redefs [ai-ops-ledger/hermes-mirror-command (constantly (str "cat " src))]
    (assert (true? (ai-ops-ledger/mirror-hermes-ledger! root2 far-deadline)))
    (assert (= "ok" (:last-result (ai-ops-ledger/read-hermes-mirror-status root2)))))
  ;; 取り込みが失敗し、かつ status.edn の書き込みも失敗する
  (with-redefs [ai-ops-ledger/hermes-mirror-command (constantly "false")
                ai-ops-ledger/atomic-spit! (fn [path content] (if (= (str path) (str status-path)) (throw (java.io.IOException. "no space left")) (orig-spit path content)))]
    (assert (false? (ai-ops-ledger/mirror-hermes-ledger! root2 far-deadline)) "a failed pull returns false even when status.edn cannot be written")
    (let [s (ai-ops-ledger/read-hermes-mirror-status root2)]
      (assert (= "ok" (:last-result s)) "status.edn still carries the previous success (the write failed)")
      (assert (not (ai-ops-ledger/hermes-mirror-stale? s)) "status alone would present the old snapshot as fresh"))
    (assert (str/includes? (ai-ops-ledger/sli-export-metrics root2) "ai_ops_hermes_mirror_stale 1") "the stale gauge follows the pull made in this process")
    ;; 暗黙 (この process の記録) と明示 (refresh-sli! が渡す戻り値) のどちらでも stale marker が付く
    (doseq [explicit [::implicit false]]
      (let [t (java.io.File/createTempFile "ai-ops-hermes-input-" ".jsonl")]
        (spit (str t) (str (appr 1) "\n" (appr 2) "\n"))
        (if (= ::implicit explicit)
          (ai-ops-ledger/append-hermes-mirror! root2 (str t))
          (ai-ops-ledger/append-hermes-mirror! root2 (str t) explicit))
        (assert (= ai-ops-ledger/hermes-stale-marker-line (last (str/split-lines (slurp (str t))))) (str "stale marker must follow the old snapshot when the status write failed (" explicit ")"))
        (ai-ops-ledger/run-sli-command! ["bb" ai-ops-ledger/sli-script "aggregate" (str t)] (str t ".out") far-deadline)
        (let [r (clojure.edn/read-string (slurp (str t ".out")))]
          (assert (= "unknown" (get-in r [:sli :duplicate-approval :status])) (pr-str (get-in r [:sli :duplicate-approval])))
          (assert (= "unknown" (get-in r [:sli :agent-system-correction-task-ratio :status])))))))
  ;; 次の完全な取り込みが成功すれば (status も書ける) stale は解消する
  (with-redefs [ai-ops-ledger/hermes-mirror-command (constantly (str "cat " src))]
    (assert (true? (ai-ops-ledger/mirror-hermes-ledger! root2 far-deadline)))
    (assert (str/includes? (ai-ops-ledger/sli-export-metrics root2) "ai_ops_hermes_mirror_stale 0"))
    (let [t (java.io.File/createTempFile "ai-ops-hermes-input-" ".jsonl")]
      (ai-ops-ledger/append-hermes-mirror! root2 (str t))
      (assert (not (str/includes? (slurp (str t)) "source_stale")) "no stale marker after a complete pull"))))
(println "ai-ops-ledger-test: Hermes ledger mirror checks passed")'
