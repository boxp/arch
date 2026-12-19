;; BOXP-1315: review loop trial (design BOXP-1305, spec Projects/review-loop-trial/spec.md).
;; From the 3rd P0/P1 codex review result on the same PR, tickets in the
;; intervention group get one extra instruction in the worker prompt. Both
;; groups get the decision point, a fixed rule prediction and identifier-free
;; features recorded. Predictions never reach a prompt, a review or a gate.
;; Disabled unless review-loop-trial.edn is valid and inside its window; any
;; failure here only loses a record and never stops the runner.

(def review-loop-trial-max-days 57)
(def review-loop-trial-stale-days 7)
(def review-loop-trial-mutex (Object.))

(defn review-loop-trial-config-path [] (fs/path (root) "review-loop-trial.edn"))
(defn review-loop-trial-log-path [] (fs/path (root) "review-loop-trial.jsonl"))

(defn- trial-instant [s]
  (try (java.time.Instant/parse (str s)) (catch Exception _ nil)))

(defn review-loop-trial-config
  "The trial settings when the trial is active now, else nil (spec §1)."
  ([] (review-loop-trial-config (java.time.Instant/now)))
  ([now]
   (try
     (let [path (review-loop-trial-config-path)]
       (when (fs/exists? path)
         (let [c (edn/read-string (slurp (str path)))
               start (trial-instant (:starts-at c))
               end (trial-instant (:ends-at c))]
           (when (and (map? c) (true? (:enabled c))
                      (string? (:trial-id c)) (not (str/blank? (:trial-id c)))
                      (string? (:salt c)) (>= (count (:salt c)) 16)
                      start end (.isBefore start end)
                      (<= (.toDays (java.time.Duration/between start end)) review-loop-trial-max-days)
                      (not (.isBefore now start)) (.isBefore now end))
             (assoc c :start start :end end)))))
     (catch Exception e
       (log! (str "review loop trial config unreadable, trial disabled: " (.getMessage e)))
       nil))))

(defn- sha256-bytes [s]
  (.digest (java.security.MessageDigest/getInstance "SHA-256") (.getBytes (str s) "UTF-8")))

(defn- sha256-hex [s]
  (apply str (map #(format "%02x" (bit-and % 0xff)) (sha256-bytes s))))

(defn review-loop-trial-group [salt ticket-id]
  (if (odd? (bit-and (first (sha256-bytes (str salt ":" ticket-id))) 0xff)) :intervention :control))

(def review-loop-trial-rule-table
  "BOXP-1299 November decision points: [passed total] by [min(k,6) min(findings,3)],
  and by min(k,6) where the pair has fewer than 5 cases. Fixed before the trial."
  {:pair {[3 1] [24 54] [3 2] [0 23] [4 1] [16 38] [4 2] [2 18]
          [5 1] [11 33] [5 2] [0 8] [6 1] [29 147] [6 2] [3 26]}
   :k {3 [24 81] 4 [18 57] 5 [11 42] 6 [32 176]}})

(defn review-loop-trial-rule-prediction [k findings]
  (when (>= k 3)
    (let [kk (min 6 k) nn (min 3 (max 1 findings))]
      (or (get-in review-loop-trial-rule-table [:pair [kk nn]])
          (get-in review-loop-trial-rule-table [:k kk])))))

(defn- read-jsonl
  "Every line parsed, or throws: a partial read must not become a wrong count."
  [path]
  (if (fs/exists? path)
    (into [] (comp (remove str/blank?) (map #(json/parse-string % true))) (str/split-lines (slurp (str path))))
    []))

(defn- read-trial-log-lenient [path]
  (if (fs/exists? path)
    (into [] (keep #(try (json/parse-string % true) (catch Exception _ nil))) (str/split-lines (slurp (str path))))
    []))

(defn- append-trial-events! [events]
  (doseq [event events]
    (spit (str (review-loop-trial-log-path)) (str (json/generate-string event) "\n") :append true)))

(defn- with-review-loop-trial-lock [f]
  (locking review-loop-trial-mutex
    (let [path (fs/path (root) "locks" "review-loop-trial.lock")]
      (fs/create-dirs (fs/parent path))
      (with-open [file (java.io.RandomAccessFile. (str path) "rw") channel (.getChannel file)]
        (let [_lock (.lock channel)] (f))))))

(defn- decision-features
  "Identifier-free inputs for later predictors (spec §3): no ticket, PR, repo,
  file name, finding text or code."
  [pr history-blocking gate-result k]
  (let [items (:blocking-items gate-result)
        files (distinct (:blocking-files gate-result))
        ;; :files keys are keywordized paths; (name :src/a.bb) would drop "src/".
        earlier-files (set (mapcat #(map (fn [f] (if (keyword? f) (subs (str f) 1) (str f))) (keys (:files %)))
                                   (filter #(not= (:run %) (:run-id gate-result)) history-blocking)))
        streaks (get (:streaks (read-same-file-review-streaks)) (:ticket-id gate-result))
        threshold (same-file-review-threshold)]
    {:k k
     :findings (or (get-in gate-result [:blocking-findings :count]) (count items))
     :p0 (count (filter #(= "P0" (:severity %)) items))
     :p1 (count (filter #(= "P1" (:severity %)) items))
     :files (count files)
     :repeat-files (count (filter earlier-files files))
     :same-file-escalation (boolean (and threshold (some #(>= (:count %) threshold) (vals (get streaks pr)))))}))

(defn record-review-loop-trial!
  "Records decision points (k >= 3) and passes of their PRs (spec §2). Call after
  record-same-file-review-streak!, whose history gives k."
  [ticket-id run-id gate-result]
  (when-let [config (review-loop-trial-config)]
    (with-review-loop-trial-lock
      (fn []
        (let [existing (read-trial-log-lenient (review-loop-trial-log-path))
              timestamp (now-str)
              base {:trial-id (:trial-id config) :ticket ticket-id :run run-id :recorded-at timestamp}
              decided-prs (set (keep #(when (= "decision" (:event %)) (:pr %)) existing))
              passed (->> (concat (:checked-pr-urls gate-result) (:merged-pr-urls gate-result))
                          (keep canonical-pr-id) distinct
                          (filter decided-prs)
                          (remove (fn [pr] (some #(and (= "pass" (:event %)) (= pr (:pr %)) (= run-id (:run %))) existing))))
              pr (canonical-pr-id (:url gate-result))
              blocking? (and pr (= :codex-review (:gate gate-result)) (= :findings (:failure-kind gate-result)))
              decision (try
                         (when (and blocking?
                                  (not (some #(and (= "decision" (:event %)) (= pr (:pr %)) (= run-id (:run %))) existing)))
                         (let [history (filter #(and (= "blocking" (:event %)) (= pr (:pr %)))
                                               (read-jsonl (fs/path (root) "same-file-review-history.jsonl")))
                               runs (distinct (map :run history))
                               k (count (distinct (conj (vec runs) run-id)))
                               prior (count (distinct (keep #(when (some-> (trial-instant (:recorded-at %)) (.isBefore (:start config))) (:run %)) history)))]
                           (when (>= k 3)
                             (let [features (decision-features pr history (assoc gate-result :run-id run-id :ticket-id ticket-id) k)]
                               (assoc base :event "decision" :pr pr :k k :prior-blocking prior :eligible (< prior 3)
                                      :group (name (review-loop-trial-group (:salt config) ticket-id))
                                      :rule-prediction (review-loop-trial-rule-prediction k (:findings features))
                                      :features features
                                      :features-sha256 (sha256-hex (json/generate-string (into (sorted-map) features))))))))
                         ;; An unreadable history gives no k: record nothing rather than a wrong one.
                         (catch Exception e
                           (log! (str "review loop trial decision not recorded: " (.getMessage e)))
                           nil))]
          (append-trial-events! (concat (map #(assoc base :event "pass" :pr %) passed) (when decision [decision]))))))))

(defn review-loop-trial-prompt
  "The intervention instruction (spec §4), or nil. Never includes predictions."
  [ticket-id]
  (try
    (when-let [config (review-loop-trial-config)]
      (when (= :intervention (review-loop-trial-group (:salt config) ticket-id))
        (let [events (filter #(and (= ticket-id (:ticket %)) (= (:trial-id config) (:trial-id %)))
                             (read-trial-log-lenient (review-loop-trial-log-path)))
              cutoff (.minus (java.time.Instant/now) (java.time.Duration/ofDays review-loop-trial-stale-days))
              open (for [[pr evs] (group-by :pr (filter #(#{"decision" "pass"} (:event %)) events))
                         :let [last-ev (last evs)]
                         :when (and pr (= "decision" (:event last-ev)) (true? (:eligible last-ev))
                                    (some-> (trial-instant (:recorded-at last-ev)) (.isAfter cutoff)))]
                     last-ev)]
          (when (seq open)
            (let [n (apply max (map :k open))]
              (with-review-loop-trial-lock
                (fn [] (append-trial-events! (for [d open] {:trial-id (:trial-id config) :event "instructed" :ticket ticket-id
                                                            :pr (:pr d) :k (:k d) :recorded-at (now-str)}))))
              (str "Review loop trial (BOXP-1315): この PR は P0/P1 の指摘が " n " 回続いています。"
                   "今回の指摘を直す前に、(1) 指摘されたファイルを最初から読み直し、(2) 今回と前回までの指摘と同じ種類の問題が、この PR の変更範囲のほかの箇所にないか洗い出し、(3) 見つけたものをまとめて直してください。"
                   "(4) 見直した範囲と見つけた件数を Notes に 1 行で残してください。"
                   "PR の目的と承認範囲は広げないでください。これは承認ではありません。"
                   " Gates, the P0/P1 policy, retry limits and budgets are unchanged.\n\n"))))))
    (catch Exception e
      (log! (str "review loop trial prompt skipped: " (.getMessage e)))
      nil)))
