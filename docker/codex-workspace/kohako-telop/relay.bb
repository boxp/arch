#!/usr/bin/env bb
;; BOXP-944: Crystal701 のコハコの便りの中継（仕様: vault crystal701-clock-spec §7.1）。
;; 判断・検査・保存は golyat-4 の crystal701（telop-plan / telop-accept / telop-fail）が行い、ここは中継だけ。
;; TD-02・CD-03（§7.7）: 書き手は家の会話の Codex Sol。紙（S・話題の行・観測の行）だけを家の BFF の
;; POST /kohako/api/v1/telop/generate に送る。token は専用コンテナ kohako-telop-relay にだけ投影された
;; audience kohako-bff-telop の SA token（値はログ・コマンド行に出さない）。agy・Hydrogen はもう呼ばない。
;; CD-01: Langfuse（読み取り専用 MCP）・Grafana（AI Ops と同じ datasource proxy）の集計値だけを telop-plan --obs に渡す（§7.2a）。
(require '[babashka.fs :as fs]
         '[babashka.http-client :as http]
         '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.edn :as edn]
         '[clojure.string :as str])

(defn env [k default] (or (not-empty (System/getenv k)) default))

(def ssh (str/split (env "KOHAKO_TELOP_SSH" "ssh -o BatchMode=yes -o ConnectTimeout=10 boxp@192.168.10.107") #"\s+"))
(def remote (env "KOHAKO_TELOP_REMOTE" "CRYSTAL701_HOME=/home/boxp/crystal701 /home/boxp/crystal701/bin/bb -cp /home/boxp/crystal701/app/src -m crystal701.main"))
(def bff-url (env "KOHAKO_TELOP_BFF_URL" "http://kohako-studio.kohako-studio.svc.cluster.local/kohako/api/v1/telop/generate"))
(def token-file (env "KOHAKO_TELOP_TOKEN_FILE" "/var/run/secrets/kohako-bff-telop/token"))
(def retry-sec (parse-long (env "KOHAKO_TELOP_RETRY_SEC" "120")))
(def max-retries 3)

(defn log [& xs] (binding [*out* *err*] (println (str (java.time.Instant/now)) (str/join " " xs))))

(defn on-golyat
  "golyat-4 で crystal701.main <args> を動かす。標準出力の最後の EDN を返す。"
  [args & [stdin]]
  (let [r @(p/process (conj ssh (str remote " " (str/join " " args)))
                      (cond-> {:out :string :err :string}
                        stdin (assoc :in stdin)))]
    (when-not (zero? (:exit r))
      (throw (ex-info (str "golyat-4 " (first args) " failed (exit " (:exit r) "): " (str/trim (:err r))) {})))
    (edn/read-string (last (str/split-lines (str/trim (:out r)))))))

;; ---------- 観測（§7.2a、CD-01）: Langfuse・Grafana の集計値だけを作って telop-plan に渡す ----------
;; 生のトレース・票番号・本文は外に出さない。読めない部分は渡さない（unknown を数にしない）。

(def langfuse-mcp (env "KOHAKO_TELOP_LANGFUSE_MCP" "http://langfuse-mcp-readonly.langfuse.svc.cluster.local:3002/mcp"))

(defn- iso [sec] (str (java.time.Instant/ofEpochSecond sec)))
(defn- epoch [s] (try (.getEpochSecond (java.time.Instant/parse (str s))) (catch Exception _ nil)))

(defn summarize-runs
  "Langfuse の根の observation の並び → {:ended-1h {...} :ended-prev-1h {...} :longest-min m}。
  task-board-run で endTime のあるものを、終わった時刻で直近 1 時間とその前の 1 時間に分けて status ごとに数える。"
  [observations now]
  (let [runs (keep (fn [o]
                     (let [end (epoch (get o "endTime")) start (epoch (get o "startTime"))]
                       (when (and (string? (get o "name")) (str/starts-with? (get o "name") "task-board-run ") end)
                         {:end end :start start
                          :status (case (get-in o ["metadata" "status"])
                                    "succeeded" :succeeded "blocked" :blocked "waiting" :waiting :other)})))
                   observations)
        zero {:succeeded 0 :blocked 0 :waiting 0 :other 0}
        tally (fn [lo hi] (reduce (fn [m r] (update m (:status r) inc)) zero (filter #(and (< lo (:end %)) (<= (:end %) hi)) runs)))
        recent (filter #(and (< (- now 3600) (:end %)) (<= (:end %) now) (:start %)) runs)]
    {:ended-1h (tally (- now 3600) now)
     :ended-prev-1h (tally (- now 7200) (- now 3600))
     :longest-min (if (seq recent) (long (quot (apply max (map #(max 0 (- (:end %) (:start %))) recent)) 60)) 0)}))

(defn- mcp-call [args]
  (let [r (http/post langfuse-mcp {:headers {"Content-Type" "application/json" "Accept" "application/json, text/event-stream"}
                                   :body (json/generate-string {:jsonrpc "2.0" :id 1 :method "tools/call"
                                                                :params {:name "listObservations" :arguments args}})
                                   :timeout 20000 :throw false})
        body (str (:body r))
        ;; 応答は JSON か SSE（data: 行）のどちらか
        payload (if (str/starts-with? (str/trim body) "{") body
                    (->> (str/split-lines body) (keep #(second (re-matches #"data:\s*(.*)" %))) last))
        d (json/parse-string (str payload))]
    (when-not (= 200 (:status r)) (throw (ex-info (str "langfuse mcp http " (:status r)) {})))
    (when (get-in d ["result" "isError"]) (throw (ex-info "langfuse mcp tool error" {})))
    (json/parse-string (get-in d ["result" "content" 0 "text"]))))

(defn langfuse-obs [now]
  (try
    (loop [page 0 cursor nil acc []]
      (let [j (mcp-call (cond-> {:limit 100 :fromStartTime (iso (- now 10800)) :toStartTime (iso (+ now 60))
                                 :isRootObservation true :fields ["name" "startTime" "endTime" "metadata"]}
                          cursor (assoc :cursor cursor)))
            data (get j "data")
            _ (when-not (sequential? data) (throw (ex-info "langfuse: no data list" {})))
            acc (into acc data)
            next-cursor (get-in j ["meta" "cursor"])]
        (if (and next-cursor (< page 2))
          (recur (inc page) next-cursor acc)
          (summarize-runs acc now))))
    (catch Exception e (log "langfuse unavailable:" (ex-message e)) nil)))

(defn reach-ratio
  "Prometheus の ai_ops:outcome_reach_ratio の応答 → {:reach-7d p :reach-28d q}（百分率・切り捨て）。無ければ nil。"
  [body]
  (let [d (json/parse-string body)
        m (when (= "success" (get d "status"))
            (into {} (keep (fn [r] (let [w (get-in r ["metric" "window"])
                                         v (some-> (get-in r ["value" 1]) parse-double)
                                         k ({"7d" :reach-7d "28d" :reach-28d} w)]
                                     (when (and k v (<= 0 v 1)) [k (long (Math/floor (* 100 v)))]))))
                  (get-in d ["data" "result"])))]
    (not-empty m)))

(defn grafana-obs []
  (let [url (System/getenv "GRAFANA_URL") uid (System/getenv "CODEX_TASK_BOARD_AI_OPS_ALERTS_DATASOURCE_UID")]
    (when (and (not-empty url) (not-empty uid) (not-empty (System/getenv "GRAFANA_SERVICE_ACCOUNT_TOKEN")))
      (try
        ;; token は curl が自分の環境変数から展開する（コマンド行にもディスクにも載せない）。
        (let [r @(p/process [(env "KOHAKO_TELOP_CURL" "curl") "--fail" "--silent" "--show-error" "--max-time" "10"
                             "--variable" "%GRAFANA_SERVICE_ACCOUNT_TOKEN"
                             "--expand-header" "Authorization: Bearer {{GRAFANA_SERVICE_ACCOUNT_TOKEN}}"
                             (str (str/replace url #"/+$" "") "/api/datasources/proxy/uid/" uid "/api/v1/query")
                             "--data-urlencode" "query=ai_ops:outcome_reach_ratio"]
                            {:out :string :err :string})]
          (if (zero? (:exit r))
            (reach-ratio (:out r))
            (do (log "grafana unavailable: curl exit" (:exit r)) nil)))
        (catch Exception e (log "grafana unavailable:" (ex-message e)) nil)))))

(defn observations [now]
  (cond-> {}
    (not= "off" (env "KOHAKO_TELOP_OBS" "on")) (as-> m (let [l (langfuse-obs now) g (grafana-obs)]
                                                       (cond-> m l (assoc :langfuse l) g (assoc :grafana g))))))

(defn- ask-bff
  "紙を 1 回送る → [:ok 文面] / [:retry 理由] / [:fail 理由]。"
  [token paper]
  (try
    (let [r (http/post bff-url {:headers {"Content-Type" "application/json" "Authorization" (str "Bearer " token)}
                                :body (json/generate-string paper) :timeout 240000 :throw false})
          body (try (json/parse-string (str (:body r))) (catch Exception _ nil))
          err (let [e (get body "error")] (if (and (string? e) (re-matches #"[a-z_]{1,40}" e)) e "failed"))]
      (cond
        (and (= 200 (:status r)) (string? (get body "text"))) [:ok (get body "text") (get body "model")]
        (= 429 (:status r)) [:retry err]
        :else [:fail err]))
    (catch Exception _ [:fail "unreachable"])))

(defn write!
  "§7.7.1: 紙を家の BFF に送り、200 の文面を accept、429 は retry-sec おきに max-retries 回まで送り直し、それ以外は fail。"
  [plan]
  (let [token (some-> (fs/file token-file) (#(when (fs/exists? %) (str/trim (slurp %)))) not-empty)
        paper {:slot (:slot plan) :topics (vec (:topics plan)) :facts (vec (or (:facts plan) []))}]
    (cond
      (not (and (integer? (:slot plan)) (seq (:topics plan)))) (on-golyat ["telop-fail" "sol-no-paper"])
      (not token) (on-golyat ["telop-fail" "sol-no-token"])
      :else
      (loop [n 0]
        (let [[k x model] (ask-bff token paper)]
          (log "sol" (name k) (if (= k :ok) (str "model=" model) x) "try" (inc n))
          (case k
            :ok (on-golyat ["telop-accept"] x)
            :retry (if (< n max-retries)
                     (do (Thread/sleep (* 1000 retry-sec)) (recur (inc n)))
                     (on-golyat ["telop-fail" (str "sol-" x)]))
            (on-golyat ["telop-fail" (str "sol-" x)])))))))

(def zone (java.time.ZoneId/of "Asia/Tokyo"))

(defn next-run
  "§7.7.1: いまより後の最初の、JST 6〜22 時の毎時 50 分（epoch 秒）。"
  [now]
  (let [t (.atZone (java.time.Instant/ofEpochSecond now) zone)]
    (->> (iterate #(.plusHours % 1) (.withSecond (.withMinute (.truncatedTo t java.time.temporal.ChronoUnit/HOURS) 50) 0))
         (filter #(and (< now (.toEpochSecond %)) (<= 6 (.getHour %) 22)))
         first
         .toEpochSecond)))

(defn tick []
  (let [obs (observations (quot (System/currentTimeMillis) 1000))
        _ (log "obs" (pr-str (keys obs)))
        plan (on-golyat ["telop-plan" "--obs" "--writer" "sol"] (pr-str obs))]
    (log "plan" (:action plan))
    (if (= :write (:action plan))
      (println (pr-str {:action :write :result (write! plan)}))
      (println (pr-str {:action (:action plan)})))))

(case (first *command-line-args*)
  "tick" (try (tick) (catch Exception e (log (ex-message e)) (System/exit 1)))
  ;; 専用コンテナ kohako-telop-relay の本体: 毎時 50 分（JST 6〜22 時）に tick。1 回の失敗で止まらない。
  "loop" (loop []
           (let [t (next-run (quot (System/currentTimeMillis) 1000))]
             (log "next" (str (java.time.Instant/ofEpochSecond t)))
             (Thread/sleep (max 0 (- (* 1000 t) (System/currentTimeMillis))))
             (try (tick) (catch Exception e (log "tick failed:" (ex-message e))))
             (recur)))
  "next" (prn (next-run (parse-long (second *command-line-args*))))
  ;; テスト用: 標準入力の JSON {"now" 秒 "observations" [...]} を集計して EDN で出す
  "summarize" (let [j (json/parse-string (slurp *in*))] (prn (summarize-runs (get j "observations") (get j "now"))))
  ;; テスト用: 標準入力の Prometheus 応答から到達率を出す
  "reach" (prn (reach-ratio (slurp *in*)))
  "obs" (prn (observations (quot (System/currentTimeMillis) 1000)))
  (do (println "usage: relay.bb tick") (System/exit 64)))
