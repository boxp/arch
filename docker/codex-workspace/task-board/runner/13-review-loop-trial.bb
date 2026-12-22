;; BOXP-1315: review loop trial (design BOXP-1305, spec Projects/review-loop-trial/spec.md).
;; From the 3rd P0/P1 codex review result on the same PR, tickets in the
;; intervention group get one extra instruction in the worker prompt. Both
;; groups get the decision point, a fixed rule prediction and identifier-free
;; features recorded. Predictions never reach a prompt, a review or a gate; with
;; :clef2 {:strategy true} Clef 2 only picks which intervention text is used (§9).
;; Disabled unless review-loop-trial.edn is valid and inside its window; any
;; failure here only loses a record and never stops the runner.

(def review-loop-trial-max-days 57)
(def review-loop-trial-stale-days 7)
(def review-loop-trial-mutex (Object.))
(declare review-loop-trial-clef2! review-loop-trial-strategy-enabled? review-loop-trial-strategy-policy)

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
    (review-loop-trial-clef2!
     config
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
                               (cond-> (assoc base :event "decision" :pr pr :k k :prior-blocking prior :eligible (< prior 3)
                                      :group (name (review-loop-trial-group (:salt config) ticket-id))
                                      :rule-prediction (review-loop-trial-rule-prediction k (:findings features))
                                      :features features
                                      :features-sha256 (sha256-hex (json/generate-string (into (sorted-map) features))))
                                 (review-loop-trial-strategy-enabled? config) (assoc :policy review-loop-trial-strategy-policy))))))
                         ;; An unreadable history gives no k: record nothing rather than a wrong one.
                         (catch Exception e
                           (log! (str "review loop trial decision not recorded: " (.getMessage e)))
                           nil))]
          (append-trial-events! (concat (map #(assoc base :event "pass" :pr %) passed) (when decision [decision])))
          decision))))))

(def review-loop-trial-strategy-threshold
  "spec §9.2: fixed before use; the November k>=3 pass rate was 85/356." 0.40)
(def review-loop-trial-strategy-policy "clef2-strategy-v1")

(defn review-loop-trial-strategy-enabled? [config]
  (and (true? (get-in config [:clef2 :enabled])) (true? (get-in config [:clef2 :strategy]))))

(defn review-loop-trial-strategy
  "spec §9.2: the fix strategy from Clef 2's pass probability p (nil = no result)
  and the strategies already given at earlier decision points of the same PR."
  [p earlier]
  (cond (not (number? p)) "fallback"
        (>= p review-loop-trial-strategy-threshold) "focused"
        (some #{"broad" "rethink" "fallback"} earlier) "rethink"
        :else "broad"))

(def ^:private review-loop-trial-tail
  "PR の目的と承認範囲は広げないでください。")
(def ^:private review-loop-trial-footer
  "これは承認ではありません。 Gates, the P0/P1 policy, retry limits and budgets are unchanged.\n\n")

(defn- review-loop-trial-text [strategy n]
  (str "Review loop trial (BOXP-1315): "
       (case strategy
         "focused"
         (str "この PR は P0/P1 の指摘が " n " 回続いています。今回は指摘された箇所を中心に直してください。"
              "(1) 指摘ごとに原因を確かめて直し、(2) 必須の修正と、直した箇所に関わるテスト・既存の確認は省略せずに通し、(3) 指摘と関係のない書き換えは避けてください。"
              "(4) 直した指摘の数を Notes に 1 行で残してください。" review-loop-trial-tail)
         "rethink"
         (str "この PR は P0/P1 の指摘が " n " 回続き、関連箇所を見直したあとも指摘が残っています。"
              "直す前に、(1) 今回と前回までの指摘を並べて共通する原因を書き出し、(2) 今の実装方針のままで指摘が止まるかを考え、止まらないなら承認範囲の中で方針を変えて直してください。"
              "(3) 必須の修正と既存の確認は省略しないでください。(4) 方針を続けるか変えるかの結論と理由を Notes に 1 行で残してください。"
              review-loop-trial-tail "承認範囲の外が要るなら blocked で本人に返してください。")
         ;; broad, fallback and the pre-§9 instruction: spec §4.2
         (str "この PR は P0/P1 の指摘が " n " 回続いています。"
              "今回の指摘を直す前に、(1) 指摘されたファイルを最初から読み直し、(2) 今回と前回までの指摘と同じ種類の問題が、この PR の変更範囲のほかの箇所にないか洗い出し、(3) 見つけたものをまとめて直してください。"
              "(4) 見直した範囲と見つけた件数を Notes に 1 行で残してください。" review-loop-trial-tail))
       review-loop-trial-footer))

(defn- review-loop-trial-choose
  "spec §9.2-9.3: the strategy record for the newest open decision point. Any
  read problem falls back to the §4 instruction."
  [config events target]
  (try
    (let [same-pr #(and (= (:pr target) (:pr %)) (= (:trial-id config) (:trial-id %)))
          p (some #(when (and (same-pr %) (= "clef2" (:event %)) (= "ok" (:status %)) (= (:run target) (:run %))
                              (number? (:p %)))
                     (:p %))
                  (reverse events))
          earlier (keep #(when (and (same-pr %) (= "instructed" (:event %)) (number? (:k %)) (< (:k %) (:k target))) (:strategy %)) events)
          [passed total] (:rule-prediction target)
          rule-p (when (and (number? passed) (number? total) (pos? total)) (/ (double passed) total))
          strategy (review-loop-trial-strategy p earlier)]
      {:strategy strategy :strategy-source (if (= "fallback" strategy) "fallback" "clef2")
       :rule-strategy (review-loop-trial-strategy rule-p earlier) :policy review-loop-trial-strategy-policy})
    (catch Exception e
      (log! (str "review loop trial strategy fell back: " (.getMessage e)))
      {:strategy "fallback" :strategy-source "fallback" :policy review-loop-trial-strategy-policy})))

(defn review-loop-trial-prompt
  "The intervention instruction (spec §4, strategy by §9), or nil. Never includes
  predictions."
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
            (let [target (apply max-key :k open)
                  n (:k target)
                  choice (when (review-loop-trial-strategy-enabled? config) (review-loop-trial-choose config events target))]
              (with-review-loop-trial-lock
                (fn [] (append-trial-events! (for [d open] (merge {:trial-id (:trial-id config) :event "instructed" :ticket ticket-id
                                                                   :pr (:pr d) :k (:k d) :recorded-at (now-str)}
                                                                  ;; spec §9.3 4: other open PRs got the same instruction
                                                                  (cond (nil? choice) nil
                                                                        (= d target) choice
                                                                        :else (assoc (select-keys choice [:strategy :policy])
                                                                                     :strategy-source "other-pr")))))))
              (review-loop-trial-text (:strategy choice) n))))))
    (catch Exception e
      (log! (str "review loop trial prompt skipped: " (.getMessage e)))
      nil)))

;; ---- spec §8: Clef 2 prediction alongside the trial (CD-05) ----
;; Both groups, once per decision point, only the 7 identifier-free features.
;; The runner holds no Cloudflare key: it posts to the clef2-auth-proxy sidecar,
;; which alone holds the token and caps requests per day and body size. The
;; result stays in review-loop-trial.jsonl and never reaches a prompt or a gate.
(require '[babashka.http-client :as review-loop-trial-http])

(def review-loop-trial-clef2-daily-cap 20)
(def review-loop-trial-clef2-monthly-cap 200)
(def review-loop-trial-clef2-neurons-ceiling 8000)
(def review-loop-trial-clef2-usage-max-age-seconds 1800)
(def review-loop-trial-clef2-timeout-ms 10000)
(def review-loop-trial-clef2-feature-keys #{:k :findings :p0 :p1 :files :repeat-files :same-file-escalation})

(defn review-loop-trial-clef2-url []
  (let [u (System/getenv "CODEX_TASK_BOARD_CLEF2_URL")]
    (if (str/blank? u) "http://127.0.0.1:13010/clef-2" u)))

(defn review-loop-trial-clef2-check
  "nil when a send is allowed, else the skip reason (spec §8.1 3-4). Unknown usage
  is never read as zero."
  [usage attempts ^java.time.Instant now]
  (let [today (str (.toLocalDate (.atZone now java.time.ZoneOffset/UTC)))
        month (subs today 0 7)
        days (keep #(some-> (trial-instant (:recorded-at %)) (.atZone java.time.ZoneOffset/UTC) .toLocalDate str) attempts)
        neurons (:neurons usage)
        fetched (:fetched-at usage)]
    (cond
      (>= (count (filter #(= today %) days)) review-loop-trial-clef2-daily-cap) "daily-cap"
      (>= (count (filter #(str/starts-with? % month) days)) review-loop-trial-clef2-monthly-cap) "monthly-cap"
      (not (and (= "ok" (:status usage)) (= 1 (:success usage)) (number? neurons) (number? fetched)
                (<= (- (.getEpochSecond now) fetched) review-loop-trial-clef2-usage-max-age-seconds)))
      "usage-unknown"
      (> neurons review-loop-trial-clef2-neurons-ceiling) "daily-neurons"
      :else nil)))

(defn parse-review-loop-trial-clef2-usage
  "Today's account neurons, their fetch time and the exporter's last success from
  a Prometheus /api/v1/query body (BOXP-1312 series). Missing series stay missing."
  [body today]
  (try
    (let [data (json/parse-string body true)]
      (if-not (and (= "success" (:status data)) (sequential? (get-in data [:data :result])))
        {:status "unavailable"}
        (let [rs (get-in data [:data :result])
              value (fn [nm pred] (some #(when (and (= nm (get-in % [:metric :__name__])) (pred (:metric %)))
                                           (some-> (get-in % [:value 1]) str parse-double))
                                        rs))
              today? #(= today (:date %))
              neurons (value "cloudflare_workers_ai_neurons_utc_day" today?)
              fetched (value "cloudflare_workers_ai_neurons_fetched_timestamp_seconds" today?)
              success (value "cloudflare_workers_ai_usage_last_attempt_success" (constantly true))]
          (cond-> {:status "ok"}
            neurons (assoc :neurons neurons)
            fetched (assoc :fetched-at (long fetched))
            success (assoc :success (long success))))))
    (catch Exception _ {:status "unavailable"})))

(defn review-loop-trial-clef2-usage
  "Reads today's neurons through the existing read-only Grafana route."
  []
  (let [url (System/getenv "GRAFANA_URL")
        uid (System/getenv "CODEX_TASK_BOARD_AI_OPS_ALERTS_DATASOURCE_UID")]
    (if (or (str/blank? url) (str/blank? uid) (str/blank? (System/getenv "GRAFANA_SERVICE_ACCOUNT_TOKEN")))
      {:status "unavailable"}
      (try
        (let [query "cloudflare_workers_ai_neurons_utc_day or cloudflare_workers_ai_neurons_fetched_timestamp_seconds or cloudflare_workers_ai_usage_last_attempt_success"
              endpoint (str (str/replace url #"/+$" "") "/api/datasources/proxy/uid/" uid "/api/v1/query")
              result @(p/process ["curl" "--fail" "--silent" "--show-error" "--max-time" "5" "-G"
                                  "--variable" "%GRAFANA_SERVICE_ACCOUNT_TOKEN"
                                  "--expand-header" "Authorization: Bearer {{GRAFANA_SERVICE_ACCOUNT_TOKEN}}"
                                  "--data-urlencode" (str "query=" query) endpoint]
                                 {:out :string :err :string})]
          (if (zero? (:exit result))
            (parse-review-loop-trial-clef2-usage (:out result) (str (java.time.LocalDate/now java.time.ZoneOffset/UTC)))
            {:status "unavailable"}))
        (catch Exception _ {:status "unavailable"})))))

(defn review-loop-trial-clef2-body
  "The request sent to Clef 2: fixed text and the 7 features only (spec §8.1 5).
  Throws on any other key so an identifier can never be added by accident."
  [features]
  (when-not (= review-loop-trial-clef2-feature-keys (set (keys features)))
    (throw (ex-info "unexpected clef2 feature keys" {:keys (sort (map name (keys features)))})))
  {:model "clef-2"
   :state (str "コードレビューの往復の判断点。同じ PR に重大な指摘（P0 か P1）が付いた通算回数と、今回の指摘の内訳。\n"
               "k=通算回数, findings=今回の指摘件数, p0 と p1=重大度ごとの件数, files=指摘のあったファイル数, "
               "repeat-files=前回までにも指摘されたファイル数, same-file-escalation=同じファイルへの繰り返し指摘の注意が出ているか。\n"
               (json/generate-string (into (sorted-map) features)))
   :questions {:q {:type "noul"
                   :instructions "この指摘を直したあとの次のレビューは、重大な指摘（P0 か P1）なしで通るか。"}}})

(defn- review-loop-trial-clef2-p [body]
  (let [j (json/parse-string body true)
        j (if (and (map? j) (map? (:result j))) (:result j) j)
        a (get-in j [:answers :q])]
    (cond (number? a) a (map? a) (:noul a))))

(defn review-loop-trial-clef2!
  "Sends one decision point's features to Clef 2 when §8.1 allows it and records
  the result. Never throws, never retries."
  [config decision]
  (try
    (when (and decision (true? (get-in config [:clef2 :enabled])))
      (let [base (select-keys decision [:trial-id :ticket :pr :run :features-sha256])
            usage (review-loop-trial-clef2-usage)
            verdict (with-review-loop-trial-lock
                      (fn []
                        (let [existing (read-trial-log-lenient (review-loop-trial-log-path))
                              attempts (filter #(and (= "clef2-attempt" (:event %)) (= (:trial-id config) (:trial-id %))) existing)]
                          (cond
                            (some #(and (= (:pr decision) (:pr %)) (= (:run decision) (:run %))) attempts) :already
                            :else
                            (if-let [reason (review-loop-trial-clef2-check usage attempts (java.time.Instant/now))]
                              (do (append-trial-events! [(assoc base :event "clef2" :status "skipped" :reason reason :recorded-at (now-str))])
                                  :skipped)
                              (do (append-trial-events! [(assoc base :event "clef2-attempt" :neurons-before (:neurons usage) :recorded-at (now-str))])
                                  :send))))))]
        (when (= :send verdict)
          (let [t0 (System/nanoTime)
                res (try (review-loop-trial-http/post (review-loop-trial-clef2-url)
                                                      {:headers {"Content-Type" "application/json"}
                                                       :body (json/generate-string (review-loop-trial-clef2-body (:features decision)))
                                                       :timeout review-loop-trial-clef2-timeout-ms :throw false})
                         (catch Exception e {:status -1 :error (.getName (class e))}))
                ms (quot (- (System/nanoTime) t0) 1000000)
                p (when (= 200 (:status res)) (try (review-loop-trial-clef2-p (:body res)) (catch Exception _ nil)))]
            (with-review-loop-trial-lock
              (fn [] (append-trial-events! [(cond-> (assoc base :event "clef2" :status (if (number? p) "ok" "failed")
                                                           :http-status (:status res) :ms ms :recorded-at (now-str))
                                              (number? p) (assoc :p p))])))))))
    (catch Throwable e
      (log! (str "review loop trial clef2 skipped: " (.getMessage e)))
      nil)))
