#!/usr/bin/env bb

(ns ai-subscription-usage
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [babashka.process :as p]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(defn enum-value [x fallback]
  (if (and (string? x) (re-matches #"[a-z0-9_]{1,40}" x)) x fallback))

(defn atomic-write! [path content]
  (fs/create-dirs (fs/parent path))
  (let [tmp (fs/create-temp-file {:dir (fs/parent path) :prefix ".subscription-"})]
    (try (spit (str tmp) content)
         (fs/move tmp path {:replace-existing true :atomic-move true})
         (finally (fs/delete-if-exists tmp)))))

(declare snapshot)

(def claude-snapshot-lock (Object.))

(defn clean-claude-rate-limit-info [info]
  (let [enums [:status :rateLimitType :overageStatus :overageDisabledReason]
        clean (reduce (fn [m k] (if (some? (get info k)) (assoc m k (enum-value (get info k) "other")) m)) {} enums)
        clean (cond-> clean
                (number? (:resetsAt info)) (assoc :resetsAt (:resetsAt info))
                (boolean? (:isUsingOverage info)) (assoc :isUsingOverage (:isUsingOverage info)))
        windows (->> (:unifiedWindows info)
                     (filter (fn [[k v]] (and (re-matches #"[a-z0-9_]{1,40}" (name k)) (map? v))))
                     (sort-by (comp name key)) (take 10)
                     (map (fn [[k v]] [k (cond-> {}
                                            (and (number? (:utilization v)) (<= 0 (:utilization v) 1)) (assoc :utilization (:utilization v))
                                            (number? (:resetsAt v)) (assoc :resetsAt (:resetsAt v))
                                            (some? (:status v)) (assoc :status (enum-value (:status v) "other")))]))
                     (into {}))]
    (assoc clean :unifiedWindows windows)))

(def max-claude-windows 20)

(defn claude-account-scope
  "Opaque local boundary for the logged-in Claude account, or nil when unknown.
  Only a truncated digest stays in the 0600 snapshot; it is never exported."
  []
  (try
    (let [dir (or (System/getenv "CLAUDE_CONFIG_DIR") (System/getProperty "user.home"))
          account (some-> (slurp (str (fs/path dir ".claude.json"))) (json/parse-string true) (get-in [:oauthAccount :accountUuid]))]
      (when (and (string? account) (seq account))
        (let [digest (.digest (java.security.MessageDigest/getInstance "SHA-256") (.getBytes ^String account "UTF-8"))]
          (subs (apply str (map #(format "%02x" %) digest)) 0 16))))
    (catch Exception _ nil)))

(defn- named-limit
  "The window key an event's top-level fields talk about, or nil."
  [info]
  (let [limit (:rateLimitType info)]
    (when (and (string? limit) (not= "other" limit)) (keyword limit))))

(defn- promote-top-rejection
  "Write an event-level rejection into the window it names. The top-level fields
  are replaced by the next event, so a rejection left only there would be lost
  before its reset. It wins over a same-event window status, as a stop reason."
  [windows info]
  (let [k (named-limit info)]
    (if (and k (= "rejected" (:status info)))
      (let [reset (or (:resetsAt info) (get-in windows [k :resetsAt]))]
        (assoc windows k (cond-> (assoc (get windows k {}) :status "rejected")
                           (number? reset) (assoc :resetsAt reset))))
      windows)))

(defn- release-named-window
  "A later event saying its named limit is allowed ends that limit's recorded
  rejection, even when its window entry has no status or is absent."
  [incoming info prior]
  (let [k (named-limit info)]
    (if (and k (contains? #{"allowed" "allowed_warning"} (:status info))
             (= "rejected" (get-in prior [k :status]))
             (nil? (get-in incoming [k :status])))
      (assoc-in incoming [k :status] (:status info))
      incoming)))

(defn- keep-rejection
  "A newer observation with no status says nothing about the rejection, which
  stays until its reset. With no reset time anywhere the rejection keeps its own
  observation time, so that it can still go stale instead of being renewed forever."
  [old new]
  (let [old-reset (:resetsAt old)
        expired? (and (number? old-reset) (<= old-reset (quot (:observed_at_ms new) 1000)))]
    (if (and (= "rejected" (:status old)) (nil? (:status new)) (not expired?))
      (let [reset (or (:resetsAt new) old-reset)]
        (cond-> (assoc new :status "rejected")
          (number? reset) (assoc :resetsAt reset)
          (not (number? reset)) (assoc :observed_at_ms (:observed_at_ms old))))
      new)))

(defn- prior-windows
  "The snapshot's windows with observation times filled in. A snapshot written
  before rejections were promoted may still hold one only at its top level; it is
  moved into its window unless that window was observed strictly later."
  [data prior-ms]
  (let [info (:rate_limit_info data)
        windows (into {} (map (fn [[k v]] [(keyword (name k)) (update v :observed_at_ms #(or % prior-ms))]))
                      (:unifiedWindows info))
        k (named-limit info)]
    (if (and k prior-ms (= "rejected" (:status info))
             (not (> (get-in windows [k :observed_at_ms] 0) prior-ms)))
      (let [account (or (:account_scope data) (some :account_scope (vals windows)))]
        (update (promote-top-rejection windows info) k
                #(cond-> (assoc % :observed_at_ms prior-ms) account (assoc :account_scope account))))
      windows)))

(defn merge-claude-snapshot
  "Merge one cleaned event into the snapshot window by window. An event lists
  only some windows, so an absent window keeps its own last observation and
  identity instead of being deleted. Returns nil when the event must be ignored
  (an older event from another account)."
  [data clean observed-ms scope]
  (let [prior-ms (when data (or (:observed_at_ms data) (* 1000 (:observed_at data))))
        newer? (or (nil? prior-ms) (<= prior-ms observed-ms))
        prior (prior-windows data prior-ms)
        foreign? (fn [[_ v]] (and scope (:account_scope v) (not= scope (:account_scope v))))
        ;; A known-scope event removes every other scope, so at most one remains.
        ;; An unknown-scope event carries it forward; otherwise a later account
        ;; switch could not recognize these windows as the old account's.
        stamp (or scope (some :account_scope (vals prior)))]
    (when (or newer? (not-any? foreign? prior))
      (let [incoming (into {} (map (fn [[k v]] [(keyword (name k)) (cond-> (assoc v :observed_at_ms observed-ms)
                                                                      stamp (assoc :account_scope stamp))]))
                           (-> (:unifiedWindows clean)
                               (promote-top-rejection clean)
                               (release-named-window clean prior)))
            windows (merge-with (fn [old new] (if (<= (:observed_at_ms old) (:observed_at_ms new)) (keep-rejection old new) old))
                                (into {} (remove foreign? prior)) incoming)
            windows (into {} (take max-claude-windows (sort-by (comp - :observed_at_ms val) windows)))
            top-ms (if newer? observed-ms prior-ms)]
        ;; The top-level fields describe the newest event, so they keep that
        ;; event's account mark. It stays in the 0600 snapshot and is not exported.
        (cond-> {:observed_at (quot top-ms 1000) :observed_at_ms top-ms
                 :rate_limit_info (assoc (if newer? clean (:rate_limit_info data)) :unifiedWindows windows)}
          (if newer? stamp (:account_scope data)) (assoc :account_scope (if newer? stamp (:account_scope data))))))))

(defn retry-false-deadlock
  "Call `lock!`, again for up to `limit-ms` while it fails with a reported deadlock:
  Linux looks for fcntl lock cycles per process, so locks held by unrelated threads look
  like one (BOXP-1516, BOXP-1518; same as the runner's). Other errors are thrown at once."
  [limit-ms lock!]
  (let [deadline (+ (System/nanoTime) (* 1000000 (long limit-ms)))]
    (loop []
      (let [result (try (lock!)
                        (catch java.io.IOException e
                          (if (and (re-find #"(?i)resource deadlock" (str (.getMessage e)))
                                   (< (System/nanoTime) deadline))
                            ::reported-deadlock
                            (throw e))))]
        (if (= ::reported-deadlock result)
          (do (Thread/sleep (+ 10 (rand-int 20)))
              (recur))
          result)))))

(defn lock-channel!
  [^java.nio.channels.FileChannel channel]
  (retry-false-deadlock 60000 #(.lock channel)))

(defn with-snapshot-file-lock
  "Serialize read-merge-write across runner processes. `locking` alone covers
  only this process, and a lost update would drop a window again."
  [path thunk]
  (fs/create-dirs (fs/parent path))
  (with-open [channel (java.nio.channels.FileChannel/open
                       (fs/path (str path ".lock"))
                       (into-array java.nio.file.OpenOption [java.nio.file.StandardOpenOption/CREATE
                                                             java.nio.file.StandardOpenOption/WRITE]))]
    ;; Closing the channel releases the lock; the lock object itself must not be
    ;; closed, because babashka does not expose FileLock.close on every version.
    (lock-channel! channel)
    (thunk)))

(defn record-claude-rate-limit!
  ([root event observed-epoch-ms] (record-claude-rate-limit! root event observed-epoch-ms (claude-account-scope)))
  ([root event observed-epoch-ms scope]
   (let [clean (clean-claude-rate-limit-info (:rate_limit_info event))
         path (fs/path root "ai-ops/subscription/claude.json")]
     (locking claude-snapshot-lock
       (with-snapshot-file-lock path
         (fn []
           (let [existing (snapshot path)]
             (when-let [merged (merge-claude-snapshot (when (= "ok" (:state existing)) (:data existing)) clean observed-epoch-ms scope)]
               (atomic-write! path (json/generate-string merged))))))))))

(defn record-claude-run-rate-limit!
  "Record an event of a run whose account scope was fixed when its process
  started. The event has no account id and the process may or may not follow a
  later login, so once the login differs from the start scope the event cannot be
  attributed to either account and is dropped. Returns false when dropped."
  [root event observed-epoch-ms run-scope]
  (let [current (claude-account-scope)]
    (if (or (nil? current) (= current run-scope))
      (do (record-claude-rate-limit! root event observed-epoch-ms run-scope) true)
      false)))

(def ^:dynamic *codex-read-error* nil)

(def codex-file-cache (atom {}))
(def codex-cache-lock (Object.))

(defn read-codex-file [file mtime]
  (let [error? (atom false)
        buckets (try
                  (with-open [reader (io/reader (str file))]
                    (reduce (fn [hits line]
                              (if (str/includes? line "\"token_count\"")
                                (let [entry (try (json/parse-string line true) (catch Exception _ (reset! error? true) nil))
                                      payload (:payload entry)
                                      limits (:rate_limits payload)]
                                  (if (and (= "event_msg" (:type entry)) (= "token_count" (:type payload)) (map? limits))
                                    (let [bucket (or (:limit_id limits) "codex")
                                          millis (try (.toEpochMilli (java.time.Instant/parse (:timestamp entry))) (catch Exception _ mtime))]
                                      (if (> millis (get-in hits [bucket :millis] Long/MIN_VALUE))
                                        (assoc hits bucket {:rate_limits limits :millis millis}) hits))
                                    hits)) hits)) {} (line-seq reader)))
                  (catch Exception _ (reset! error? true) {}))]
    {:buckets buckets :error? @error?}))

(defn codex-latest-rate-limits [codex-home now-s]
  (locking codex-cache-lock
    (let [dir (fs/path codex-home "sessions")
          files (if (fs/exists? dir)
                  (->> (fs/glob dir "**/rollout-*.jsonl")
                       (filter #(>= (quot (.toMillis (fs/last-modified-time %)) 1000) (- now-s (* 8 86400))))) [])
          paths (set (map str files))
          _ (swap! codex-file-cache #(select-keys % paths))
          buckets (reduce (fn [hits file]
                            (let [path (str file)
                                  size (fs/size file)
                                  mtime (.toMillis (fs/last-modified-time file))
                                  cached (get @codex-file-cache path)
                                  entry (if (and (= size (:size cached)) (= mtime (:mtime cached))) cached
                                          (assoc (read-codex-file file mtime) :size size :mtime mtime))]
                              (swap! codex-file-cache assoc path entry)
                              (when (and (:error? entry) *codex-read-error*) (reset! *codex-read-error* true))
                              (reduce-kv (fn [acc bucket value]
                                           (if (> (:millis value) (get-in acc [bucket :millis] Long/MIN_VALUE))
                                             (assoc acc bucket value) acc)) hits (:buckets entry)))) {} files)]
      (when (seq buckets)
        {:buckets (into {} (map (fn [[k v]] [k (-> v (assoc :observed_at (quot (:millis v) 1000)) (dissoc :millis))]) buckets))
         :observed_at (quot (apply max (map :millis (vals buckets))) 1000)}))))


(defn snapshot [path]
  (if-not (fs/exists? path) {:state "no_snapshot"}
    (try (let [v (json/parse-string (slurp (str path)) true)]
           (if (and (map? v) (map? (:rate_limit_info v)) (number? (:observed_at v)))
             {:state "ok" :data v} {:state "parse_error"}))
         (catch Exception _ {:state "parse_error"}))))

;; BOXP-637: Antigravity CLI (`agy`) subscription quota.
;; The official CLI answers `agy -p /usage --output-format json` without starting
;; an agent turn or spending quota (agy changelog: read-only slash commands in
;; print mode). The runner starts that official binary directly, the same way it
;; starts `agy` for a run (BOXP-630 CD-03): it never reads the CLI's login files,
;; strips API-key/ADC/gateway variables and never enables AI credits. Only the
;; bucket id, window, remaining fraction and reset time are kept; the free-text
;; descriptions (model lists, sentences) are dropped.
;;
;; Models inside one group share that group's 5h and weekly limits, so each
;; bucket is one constraint and the models are never counted twice.

(def antigravity-stripped-env-keys
  ["GEMINI_API_KEY" "GOOGLE_API_KEY" "GOOGLE_GENAI_USE_VERTEXAI" "GOOGLE_APPLICATION_CREDENTIALS"
   "AGY_ADC_AUTH" "AGY_ACCOUNT" "AGY_LLM_GATEWAY_URL" "AGY_LLM_GATEWAY_MODELS" "AGY_BUSINESS_PAYGO_TIER"])

(def antigravity-known-limits
  "Bucket ids (normalized) the CLI reported on 2026-11-20 and their display
  names. A known bucket missing from a successful answer is exported as
  window_present 0; an unknown bucket is exported under its own id."
  {"gemini_5h" "gemini_5h"
   "gemini_weekly" "gemini_7d"
   "3p_5h" "claude_gpt_5h"
   "3p_weekly" "claude_gpt_7d"
   "gemini_argon_wtu_weekly" "argon_7d"})

(def cli-usage-states
  #{"ok" "no_snapshot" "parse_error" "not_installed" "timeout" "auth_required"
    "unsupported_auth" "unsupported_cli" "command_failed" "invalid_output"})

(def max-antigravity-buckets 20)

(defn antigravity-limit-id [id]
  (when (string? id)
    (enum-value (-> id str/lower-case (str/replace #"[^a-z0-9]+" "_") (str/replace #"^_+|_+$" "")) nil)))

(defn- iso-epoch-s [s]
  (try (when (string? s) (.getEpochSecond (java.time.Instant/parse s))) (catch Exception _ nil)))

(defn clean-antigravity-usage
  "The buckets of an `agy -p /usage --output-format json` answer, or nil when the
  answer is not a successful /usage payload. Keeps only enums, numbers and times."
  [payload]
  (let [groups (get-in payload [:command :data :groups])]
    (when (and (map? payload) (= "SUCCESS" (:status payload)) (= "usage" (get-in payload [:command :name]))
               (sequential? groups))
      (->> groups
           (filter map?)
           (mapcat (fn [g] (filter map? (:buckets g))))
           (keep (fn [b]
                   (when-let [limit (antigravity-limit-id (:id b))]
                     (let [r (:remaining_fraction b)
                           window (case (:window b) "weekly" "7d" "5h" "5h" "unknown")]
                       [limit (cond-> {:window window}
                                (and (number? r) (<= 0 r 1)) (assoc :remaining r)
                                (iso-epoch-s (:reset_time b)) (assoc :resetsAt (iso-epoch-s (:reset_time b))))]))))
           (take max-antigravity-buckets)
           (into (sorted-map))))))

(defn antigravity-snapshot-path [root] (fs/path root "ai-ops/subscription/antigravity.json"))

(defn cli-usage-snapshot
  "Snapshot written by an official-CLI usage call (antigravity.json, grok.json)."
  [path]
  (if-not (fs/exists? path) {:state "no_snapshot"}
    (try (let [v (json/parse-string (slurp (str path)) true)]
           (if (and (map? v) (contains? cli-usage-states (:last_state v)))
             {:state "ok" :data v} {:state "parse_error"}))
         (catch Exception _ {:state "parse_error"}))))

(defn antigravity-classify
  "State and buckets for one CLI call result {:exit :out} (or {:timeout true}
  / {:missing true})."
  [{:keys [exit out timeout missing]}]
  (cond missing {:state "not_installed"}
        timeout {:state "timeout"}
        :else
        (let [payload (try (json/parse-string (str out) true) (catch Exception _ nil))
              buckets (when (and (= 0 exit) (map? payload)) (clean-antigravity-usage payload))
              error (str (:error payload) " " (when-not (map? payload) out))]
          (cond (seq buckets) {:state "ok" :buckets buckets}
                (= 2 exit) {:state "unsupported_auth"}
                (re-find #"(?i)authenticat|sign.?in|log.?in|unauthori[sz]ed" error) {:state "auth_required"}
                (and (= 0 exit) (map? payload) (= "SUCCESS" (:status payload))) {:state "invalid_output"}
                (and (= 0 exit) (not (map? payload))) {:state "invalid_output"}
                :else {:state "command_failed"}))))

(defn merge-cli-usage-snapshot
  "A failed call keeps the last good buckets with their own observation time, so
  they go stale instead of disappearing; last_state tells why nothing newer came."
  [prior result attempt-s]
  (if (= "ok" (:state result))
    (cond-> {:last_attempt_at attempt-s :last_state "ok" :observed_at attempt-s :buckets (:buckets result)}
      (:plan result) (assoc :plan (:plan result)))
    (cond-> {:last_attempt_at attempt-s :last_state (:state result)}
      (number? (:observed_at prior)) (assoc :observed_at (:observed_at prior))
      (map? (:buckets prior)) (assoc :buckets (:buckets prior))
      (:plan prior) (assoc :plan (:plan prior)))))

(defn antigravity-bin [] (let [b (System/getenv "CODEX_TASK_BOARD_ANTIGRAVITY_BIN")] (if (str/blank? b) "agy" b)))

(defn call-antigravity-usage
  "Start the official CLI once for /usage. Never passes billing-switching
  variables; never enables AI credits; stdin is empty."
  [bin timeout-ms]
  (if-not (fs/which bin) {:missing true}
    (let [proc (p/process [bin "-p" "/usage" "--output-format" "json" "--settings" "{\"useG1Credits\":false}"]
                          {:in "" :out :string :err :string
                           :dir (System/getProperty "java.io.tmpdir")
                           :env (apply dissoc (into {} (System/getenv)) antigravity-stripped-env-keys)})
          done (deref proc timeout-ms ::timeout)]
      (if (= ::timeout done)
        (do (p/destroy-tree proc) {:timeout true})
        {:exit (:exit done) :out (:out done)}))))

(def antigravity-refresh-running (atom false))

(defn antigravity-interval-s []
  (or (some-> (System/getenv "CODEX_TASK_BOARD_ANTIGRAVITY_USAGE_INTERVAL_SECONDS") parse-long (max 300)) 600))

(defn claim-cli-usage-refresh!
  "Under the snapshot file lock, record an attempt time when the last one is at
  least interval-s old. Returns the prior snapshot data (or {}) when claimed, so
  several runner processes start at most one call per interval."
  [path now-s interval-s]
  (with-snapshot-file-lock path
    (fn []
      (let [existing (cli-usage-snapshot path)
            prior (if (= "ok" (:state existing)) (:data existing) {})]
        (when (or (not (number? (:last_attempt_at prior))) (>= (- now-s (:last_attempt_at prior)) interval-s)
                  (> (:last_attempt_at prior) now-s))
          (atomic-write! path (json/generate-string (assoc (merge {:last_state "no_snapshot"} prior) :last_attempt_at now-s)))
          prior)))))

(defn refresh-cli-usage!
  "One refresh when due: claim the attempt, read (a function giving {:state ..
  :buckets ..}), merge. Returns the written snapshot data, or nil when not due."
  [path now-s interval-s read]
  (when-let [prior (claim-cli-usage-refresh! path now-s interval-s)]
    (let [result (try (read) (catch Exception _ {:state "command_failed"}))]
      (with-snapshot-file-lock path
        (fn []
          (let [merged (merge-cli-usage-snapshot prior result now-s)]
            (atomic-write! path (json/generate-string merged))
            merged))))))

(defn refresh-antigravity!
  "One refresh when due. Returns the written snapshot data, or nil when not due."
  ([root] (refresh-antigravity! root (quot (System/currentTimeMillis) 1000)
                                (fn [] (call-antigravity-usage (antigravity-bin) 90000))))
  ([root now-s call]
   (refresh-cli-usage! (antigravity-snapshot-path root) now-s (antigravity-interval-s)
                       #(antigravity-classify (call)))))

(defn maybe-refresh-antigravity!
  "Called from the runner's metrics tick. Opt-in with
  CODEX_TASK_BOARD_ANTIGRAVITY_USAGE=true. sync? waits (one-shot tick); otherwise
  the CLI call runs in the background and at most one runs per process."
  [root sync?]
  (when (= "true" (System/getenv "CODEX_TASK_BOARD_ANTIGRAVITY_USAGE"))
    (if sync?
      (refresh-antigravity! root)
      (when (compare-and-set! antigravity-refresh-running false true)
        (future (try (refresh-antigravity! root)
                     (catch Exception _ nil)
                     (finally (reset! antigravity-refresh-running false))))))))

;; BOXP-1415: weekly SuperGrok allowance (spec: Projects/kohako-home/grok-subscription-usage-spec).
;; `grok usage` cannot print the plan's limit on this route, so the runner starts
;; the official CLI's agent mode and sends only `initialize` and its own billing
;; request: no session, no prompt, no generation. The login files are never read
;; and API-key variables are not passed on. The allowance is one pool shared by
;; Grok's chat, video, Build and voice; it is not a video quota.

(defn grok-snapshot-path [root] (fs/path root "ai-ops/subscription/grok.json"))
(defn grok-bin [] (let [b (System/getenv "CODEX_TASK_BOARD_GROK_BIN")] (if (str/blank? b) "/usr/bin/grok" b)))
(defn grok-home []
  (let [h (System/getenv "CODEX_TASK_BOARD_GROK_USAGE_HOME")]
    (if (str/blank? h) (str (fs/path (System/getProperty "user.home") ".grok-video")) h)))
(defn grok-interval-s []
  (or (some-> (System/getenv "CODEX_TASK_BOARD_GROK_USAGE_INTERVAL_SECONDS") parse-long (max 300)) 600))

(defn- offset-epoch-s [s]
  (try (when (string? s) (.toEpochSecond (java.time.OffsetDateTime/parse s))) (catch Exception _ nil)))

(defn clean-grok-usage
  "{:buckets {limit {...}} :plan ..} of a billing answer, or nil when it names no
  period. An odd percentage stays absent (unknown), never 0; one the CLI left out
  is marked :omitted for settle-grok-omission."
  [result]
  (let [config (:config result)
        period (when (map? config) (:currentPeriod config))
        kind (when (and (map? period) (string? (:type period)))
               (enum-value (str/lower-case (str/replace (:type period) #"^USAGE_PERIOD_TYPE_" "")) nil))]
    (when kind
      (let [used (:creditUsagePercent config)
            start (offset-epoch-s (:start period)) end (offset-epoch-s (:end period))
            plan (when (string? (:subscription_tier result))
                   (enum-value (str/lower-case (:subscription_tier result)) nil))]
        (cond-> {:buckets {kind (cond-> {:window (if (= "weekly" kind) "7d" "unknown")}
                                  (and (number? used) (>= used 0)) (assoc :used (min used 100))
                                  (not (contains? config :creditUsagePercent)) (assoc :omitted true)
                                  start (assoc :startsAt start)
                                  end (assoc :resetsAt end))}}
          plan (assoc :plan plan))))))

(defn call-grok-usage
  "Ask the official CLI once. Returns {:result ..}, {:error ..}, {:timeout true},
  {:missing true}, {:no-login true} or {} when the CLI ended without an answer.
  The CLI is ended by closing its input, so that a login renewal it is writing is
  not cut off; it is killed only when it does not leave by itself."
  [bin home timeout-ms]
  (cond
    (not (fs/which bin)) {:missing true}
    (not (fs/directory? home)) {:no-login true}
    :else
    (let [proc (p/process [bin "agent" "--no-leader" "stdio"]
                          {:dir home :err :discard
                           :env {"HOME" (str home) "GROK_HOME" (str home) "PATH" (or (System/getenv "PATH") "/usr/bin:/bin")
                                 "GROK_TELEMETRY_ENABLED" "false"}})
          in (io/writer (:in proc))
          out (io/reader (:out proc))
          ask (fn [id method params]
                (.write in (str (json/generate-string {:jsonrpc "2.0" :id id :method method :params params}) "\n"))
                (.flush in)
                (loop []
                  (when-let [line (.readLine out)]
                    (let [m (try (json/parse-string line true) (catch Exception _ nil))]
                      (if (and (map? m) (= id (:id m)) (not (:method m)))
                        (select-keys m [:result :error])
                        (recur))))))
          answer (future (try (let [init (ask 1 "initialize" {:protocolVersion 1 :clientCapabilities {}})]
                                (if (:result init) (or (ask 2 "_x.ai/billing" {}) {}) (or init {})))
                              (catch Exception _ {})))
          result (deref answer timeout-ms {:timeout true})]
      (try (.close in) (catch Exception _ nil))
      (when (= ::running (deref proc 5000 ::running)) (p/destroy-tree proc))
      result)))

(defn grok-classify [{:keys [result error timeout missing no-login]}]
  (cond missing {:state "not_installed"}
        no-login {:state "auth_required"}
        timeout {:state "timeout"}
        error {:state (cond (= -32601 (:code error)) "unsupported_cli"
                            (re-find #"(?i)authenticat|sign.?in|log.?in|unauthori[sz]ed" (str (:message error))) "auth_required"
                            :else "command_failed")}
        result (if-let [clean (clean-grok-usage result)] (assoc clean :state "ok") {:state "invalid_output"})
        :else {:state "command_failed"}))

(defn grok-video-calls
  "Finished video tool calls recorded by this login in [start-s, end-s), or nil
  when there are no session records to read. Only the event type, tool name and
  time are used. The CLI's outcome is ignored: it says error even for videos that
  were made and stored, so this is a number of calls, not of successes."
  [home start-s end-s]
  (let [sessions (fs/path home "sessions")]
    (when (and start-s end-s (fs/directory? sessions))
      (->> (fs/glob sessions "*/*/events.jsonl")
           (filter #(>= (quot (.toMillis (fs/last-modified-time %)) 1000) start-s))
           (map (fn [file]
                  (with-open [r (io/reader (str file))]
                    (count (filter (fn [line]
                                     (when (str/includes? line "\"tool_completed\"")
                                       (let [e (try (json/parse-string line true) (catch Exception _ nil))
                                             t (iso-epoch-s (:ts e))]
                                         (and (= "tool_completed" (:type e))
                                              (re-matches #"[a-z0-9_]+_to_video" (str (:tool_name e)))
                                              t (<= start-s t) (< t end-s)))))
                                   (line-seq r))))))
           (reduce + 0)))))

(defn- with-grok-video-calls [{:keys [buckets] :as usage} home]
  (let [{:keys [startsAt resetsAt]} (get buckets "weekly")
        n (try (grok-video-calls home startsAt resetsAt) (catch Exception _ nil))]
    (cond-> usage n (assoc-in [:buckets "weekly" :video_calls] n))))

(defn settle-grok-omission
  "While a week is unused the CLI leaves the percentage out, and its own /usage
  screen shows 0%. Read it as 0 only for a running week in which no use was seen:
  use does not go down within a week, so a later omission is missing data. :seen_use
  carries that across failed and omitted answers until the reset time changes."
  [{:keys [buckets] :as usage} prior now-s]
  (if-let [{:keys [used omitted startsAt resetsAt]} (get buckets "weekly")]
    (let [before (get-in prior [:buckets :weekly])
          use? #(and (number? %) (pos? %))
          seen (or (use? used)
                   (and (= resetsAt (:resetsAt before)) (or (:seen_use before) (use? (:used before)))))]
      (update-in usage [:buckets "weekly"]
                 #(cond-> (dissoc % :omitted)
                    seen (assoc :seen_use true)
                    (and omitted (not seen) startsAt resetsAt (<= startsAt now-s) (< now-s resetsAt)) (assoc :used 0))))
    usage))

(defn refresh-grok!
  ([root] (let [home (grok-home)]
            (refresh-grok! root (quot (System/currentTimeMillis) 1000)
                           #(call-grok-usage (grok-bin) home 60000) home)))
  ([root now-s call home]
   (refresh-cli-usage! (grok-snapshot-path root) now-s (grok-interval-s)
                       #(-> (grok-classify (call))
                            (settle-grok-omission (:data (cli-usage-snapshot (grok-snapshot-path root))) now-s)
                            (with-grok-video-calls home)))))

(def grok-refresh-running (atom false))

(defn maybe-refresh-grok!
  "Like maybe-refresh-antigravity!, opt-in with CODEX_TASK_BOARD_GROK_USAGE=true."
  [root sync?]
  (when (= "true" (System/getenv "CODEX_TASK_BOARD_GROK_USAGE"))
    (if sync?
      (refresh-grok! root)
      (when (compare-and-set! grok-refresh-running false true)
        (future (try (refresh-grok! root)
                     (catch Exception _ nil)
                     (finally (reset! grok-refresh-running false))))))))

(defn window-name [provider limit]
  (case provider
    "claude" (get {"five_hour" "shared_5h" "seven_day" "shared_7d"
                   "seven_day_overage_included" "fable_7d" "seven_day_opus" "opus_7d"
                   "seven_day_sonnet" "sonnet_7d"} limit limit)
    "antigravity" (get antigravity-known-limits limit limit)
    "grok" (if (= "weekly" limit) "grok_7d" (str "grok_" limit))
    limit))

(defn prom-text [root codex-home now-s]
  (let [claude (snapshot (fs/path root "ai-ops/subscription/claude.json"))
        codex (try (let [error? (atom false)
                         v (binding [*codex-read-error* error?] (codex-latest-rate-limits codex-home now-s))]
                     (if v {:state "ok" :data v} {:state (if @error? "parse_error" "no_snapshot")}))
                   (catch Exception _ {:state "parse_error"}))
        lines (atom [])
        emit (fn [metric labels value]
               (when (some? value)
                 (swap! lines conj (str metric (when (seq labels) (str "{" (str/join "," (map (fn [[k v]] (str (name k) "=\"" v "\"")) labels)) "}")) " " value))))
        bool-num (fn [x] (when (boolean? x) (if x 1 0)))
        ;; Contract: a window that was not observed emits no used_percent at all
        ;; (callers tell "unavailable" apart via source_up / window_present);
        ;; a genuine 0% reported by the official CLI output is emitted as 0.
        window! (fn [provider limit window used reset duration status observed-at]
                  (let [labels [[:provider provider] [:limit limit] [:name (window-name provider limit)] [:window window]]
                        expired (and (number? reset) (<= reset now-s))]
                    (when (number? reset) (emit "ai_subscription_window_expired" labels (if expired 1 0)))
                    (when (and (number? used) (not expired)) (emit "ai_subscription_window_used_percent" labels used))
                    (when (number? reset) (emit "ai_subscription_window_resets_at_seconds" labels reset))
                    (when (number? duration) (emit "ai_subscription_window_duration_seconds" labels duration))
                    (when (number? observed-at) (emit "ai_subscription_window_observed_timestamp_seconds" labels observed-at))
                    (when (and (some? status) (not expired)) (emit "ai_subscription_window_status" (conj labels [:status (enum-value status "other")]) 1))))]
    (doseq [[provider source] [["claude" claude] ["codex" codex]]]
      (emit "ai_subscription_source_up" [[:provider provider]] (if (= "ok" (:state source)) 1 0))
      (emit "ai_subscription_source_state" [[:provider provider] [:state (:state source)]] 1)
      (when (= "ok" (:state source)) (emit "ai_subscription_observed_timestamp_seconds" [[:provider provider]] (get-in source [:data :observed_at]))))
    (emit "ai_subscription_generated_timestamp_seconds" [] now-s)
    (when-let [info (get-in claude [:data :rate_limit_info])]
      (doseq [k [:five_hour :seven_day :seven_day_overage_included]]
        (let [limit (name k)]
          (emit "ai_subscription_window_present" [[:provider "claude"] [:limit limit] [:name (window-name "claude" limit)]]
                (if (contains? (:unifiedWindows info) k) 1 0))))
      (when (some? (:rateLimitType info))
        (emit "ai_subscription_limiting_window" [[:provider "claude"] [:limit (enum-value (:rateLimitType info) "other")]] 1))
      (doseq [[k v] (:unifiedWindows info) :when (and (map? v) (re-matches #"[a-z0-9_]{1,40}" (name k)))]
        (let [limit (name k) window (cond (= limit "five_hour") "5h" (str/starts-with? limit "seven_day") "7d" :else "unknown")
              u (:utilization v)]
          (window! "claude" limit window (when (and (number? u) (<= 0 u 1)) (* 100 u)) (:resetsAt v) ({"5h" 18000 "7d" 604800} window) (:status v)
                   (if (number? (:observed_at_ms v)) (quot (:observed_at_ms v) 1000) (get-in claude [:data :observed_at])))))
      (emit "ai_subscription_extra_usage_status" [[:provider "claude"] [:status (enum-value (:overageStatus info) "unknown")] [:reason (enum-value (:overageDisabledReason info) "none")]] 1)
      (emit "ai_subscription_extra_usage_in_use" [[:provider "claude"]] (bool-num (:isUsingOverage info))))
    (when-let [buckets (get-in codex [:data :buckets])]
      (doseq [[limit-id bucket] buckets
              slot [:primary :secondary]
              :let [v (get-in bucket [:rate_limits slot])]
              :when (map? v)]
        (let [minutes (:window_minutes v)
              limit (if (= "codex" limit-id) (name slot)
                        (enum-value (str limit-id "_" (name slot)) "other"))]
          (window! "codex" limit (cond (= 300 minutes) "5h"
                                       (= 10080 minutes) "7d"
                                       (and (integer? minutes) (pos? minutes) (< minutes 1000000000)) (str minutes "m")
                                       :else "unknown")
                   (:used_percent v) (:resets_at v) (when (and (number? minutes) (pos? minutes)) (* minutes 60)) nil (:observed_at bucket))))
      (let [limits (:rate_limits (or (get buckets "codex") (apply max-key :observed_at (vals buckets))))
            credits (:credits limits) labels [[:provider "codex"]]]

        (emit "ai_subscription_credits_available" labels (bool-num (:has_credits credits)))
        (emit "ai_subscription_credits_unlimited" labels (bool-num (:unlimited credits)))
        (emit "ai_subscription_credits_balance" labels (try (when (string? (:balance credits)) (let [n (Double/parseDouble (:balance credits))] (when (Double/isFinite n) n))) (catch Exception _ nil)))
        (emit "ai_subscription_spend_control_reached" labels (bool-num (:spend_control_reached limits)))
        (when (some? (:rate_limit_reached_type limits)) (emit "ai_subscription_limit_reached" (conj labels [:type (enum-value (:rate_limit_reached_type limits) "other")]) 1))
        (when (some? (:plan_type limits)) (emit "ai_subscription_plan_info" (conj labels [:plan (enum-value (:plan_type limits) "other")]) 1))))
    ;; BOXP-637: Antigravity. source_up is 1 only when the latest CLI call
    ;; succeeded; source_state names why not (not_installed, auth_required,
    ;; timeout, ...). The last good buckets stay with their own observation
    ;; time so they go stale rather than read as 0% or unlimited.
    (let [agy (cli-usage-snapshot (antigravity-snapshot-path root))
          data (:data agy)
          state (if (= "ok" (:state agy)) (:last_state data) (:state agy))
          labels [[:provider "antigravity"]]]
      (emit "ai_subscription_source_up" labels (if (= "ok" state) 1 0))
      (emit "ai_subscription_source_state" (conj labels [:state state]) 1)
      (when (number? (:observed_at data)) (emit "ai_subscription_observed_timestamp_seconds" labels (:observed_at data)))
      (when (number? (:last_attempt_at data)) (emit "ai_subscription_attempt_timestamp_seconds" labels (:last_attempt_at data)))
      (when-let [buckets (when (map? (:buckets data)) (:buckets data))]
        (doseq [limit (sort (distinct (concat (keys antigravity-known-limits) (map name (keys buckets)))))
                :when (enum-value limit nil)]
          (emit "ai_subscription_window_present" [[:provider "antigravity"] [:limit limit] [:name (window-name "antigravity" limit)]]
                (if (contains? buckets (keyword limit)) 1 0)))
        (doseq [[k v] buckets :let [limit (name k)] :when (and (map? v) (enum-value limit nil))]
          (let [window (get #{"5h" "7d"} (:window v) "unknown")
                r (:remaining v)
                remaining (when (and (number? r) (<= 0 r 1)) r)]
            (window! "antigravity" limit window (when remaining (* 100 (- 1 remaining)))
                     (when (number? (:resetsAt v)) (:resetsAt v)) ({"5h" 18000 "7d" 604800} window)
                     ;; The CLI reports no status; nothing left is the only case it implies.
                     (when (and remaining (zero? remaining)) "rejected")
                     (:observed_at data))))))
    ;; BOXP-1415: Grok, same contract as Antigravity.
    (let [grok (cli-usage-snapshot (grok-snapshot-path root))
          data (:data grok)
          state (if (= "ok" (:state grok)) (:last_state data) (:state grok))
          labels [[:provider "grok"]]]
      (emit "ai_subscription_source_up" labels (if (= "ok" state) 1 0))
      (emit "ai_subscription_source_state" (conj labels [:state state]) 1)
      (when (number? (:observed_at data)) (emit "ai_subscription_observed_timestamp_seconds" labels (:observed_at data)))
      (when (number? (:last_attempt_at data)) (emit "ai_subscription_attempt_timestamp_seconds" labels (:last_attempt_at data)))
      (when (:plan data) (emit "ai_subscription_plan_info" (conj labels [:plan (enum-value (:plan data) "other")]) 1))
      (when-let [buckets (when (map? (:buckets data)) (:buckets data))]
        (doseq [limit (distinct (cons "weekly" (map name (keys buckets)))) :when (enum-value limit nil)]
          (emit "ai_subscription_window_present" (conj labels [:limit limit] [:name (window-name "grok" limit)])
                (if (contains? buckets (keyword limit)) 1 0)))
        (doseq [[k v] buckets :let [limit (name k)] :when (and (map? v) (enum-value limit nil))]
          (let [window (get #{"7d"} (:window v) "unknown")
                {:keys [used startsAt resetsAt video_calls]} v]
            (window! "grok" limit window used resetsAt
                     (when (and (number? startsAt) (number? resetsAt)) (- resetsAt startsAt))
                     ;; The CLI reports no status; nothing left is the only case it implies.
                     (when (and (number? used) (>= used 100)) "rejected")
                     (:observed_at data))
            (when (and (number? video_calls) (number? resetsAt) (> resetsAt now-s))
              (emit "ai_subscription_video_calls" (conj labels [:limit limit] [:name (window-name "grok" limit)] [:window window]) video_calls))))))
    (let [metrics (distinct (map #(first (str/split % #"[ {]")) @lines))]
      (str (str/join "\n" (mapcat (fn [m] (concat [(str "# HELP " m " AI subscription " (subs m 16) ".") (str "# TYPE " m " gauge")] (filter #(str/starts-with? % (str m (if (str/includes? % "{") "{" " "))) @lines))) metrics)) "\n"))))

(defn write-metrics! [root]
  (try (atomic-write! (fs/path root "ai-ops/subscription-usage.prom")
                      (prom-text root (or (System/getenv "CODEX_HOME") (str (fs/path (System/getProperty "user.home") ".codex"))) (quot (System/currentTimeMillis) 1000)))
       true (catch Exception _ nil)))

(when (= (str (fs/canonicalize *file*)) (some-> (System/getProperty "babashka.file") fs/canonicalize str))
  (when (= "prom" (first *command-line-args*))
    (print (prom-text (second *command-line-args*) (or (System/getenv "CODEX_HOME") (str (fs/path (System/getProperty "user.home") ".codex"))) (quot (System/currentTimeMillis) 1000)))))
