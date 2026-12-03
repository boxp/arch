#!/usr/bin/env bb
;; BOXP-944: Crystal701 のコハコの便りの中継（仕様: vault crystal701-clock-spec §7.1）。
;; 判断・検査・保存は golyat-4 の crystal701（telop-plan / telop-accept / telop-fail）が行い、ここは中継だけ。
;; Hydrogen は既存の定期ジョブ経路 run-codex-cron.sh <kohako-telop-write>（runner agy）で起動する。
;; このスクリプト自身は agy を呼ばない（BOXP-630 CD-03）。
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
(def runner (env "KOHAKO_TELOP_RUNNER" "/opt/codex-workspace/cron/run-codex-cron.sh"))
(def job-id (env "KOHAKO_TELOP_JOB" "kohako-telop-write"))
(def root (env "KOHAKO_TELOP_ROOT" "/home/boxp/.codex-cron/kohako-telop"))
(def runs
  "Hydrogen の出力（<runs>/<job>/<run-id>/last-message.md）を探す場所。job の :output-root（登録では ~/.codex-cron/runs）と、
  :output-root が無い時の run-codex-cron.sh の既定（vault の Infrastructure/Codex Cron/runs）。run-id は毎回新しいので最初に見つかったもの。"
  (if-let [r (not-empty (System/getenv "KOHAKO_TELOP_RUNS"))]
    [r]
    ["/home/boxp/.codex-cron/runs"
     (str (env "CODEX_TASK_BOARD_VAULT" "/home/boxp/Documents/obsidian-headless/BOXP") "/Infrastructure/Codex Cron/runs")]))
(def print-timeout (env "KOHAKO_TELOP_AGY_TIMEOUT" "4m"))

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

(defn write! []
  (let [run-id (str (.format (java.time.format.DateTimeFormatter/ofPattern "yyyyMMdd'T'HHmmss'Z'")
                             (java.time.ZonedDateTime/now java.time.ZoneOffset/UTC)))
        r @(p/process [runner job-id] {:out :string :err :string
                                       :extra-env {"CODEX_CRON_RUN_ID" run-id
                                                   "CODEX_CRON_AGY_PRINT_TIMEOUT" print-timeout}})
        msg (some #(let [f (fs/file % job-id run-id "last-message.md")] (when (fs/exists? f) f)) runs)]
    (log "hydrogen run" run-id "exit" (:exit r))
    (if (and (zero? (:exit r)) msg)
      (on-golyat ["telop-accept"] (slurp msg))
      (on-golyat ["telop-fail" (str "hydrogen-exit-" (:exit r))]))))

(defn tick []
  (fs/create-dirs (fs/file root "work"))
  (let [obs (observations (quot (System/currentTimeMillis) 1000))
        _ (log "obs" (pr-str (keys obs)))
        plan (on-golyat ["telop-plan" "--obs"] (pr-str obs))]
    (log "plan" (:action plan))
    (if (= :write (:action plan))
      (do (spit (str (fs/file root "prompt.md")) (:prompt plan))
          (let [res (write!)]
            (println (pr-str {:action :write :result res}))))
      (println (pr-str {:action (:action plan)})))))

(case (first *command-line-args*)
  "tick" (try (tick) (catch Exception e (log (ex-message e)) (System/exit 1)))
  ;; テスト用: 標準入力の JSON {"now" 秒 "observations" [...]} を集計して EDN で出す
  "summarize" (let [j (json/parse-string (slurp *in*))] (prn (summarize-runs (get j "observations") (get j "now"))))
  ;; テスト用: 標準入力の Prometheus 応答から到達率を出す
  "reach" (prn (reach-ratio (slurp *in*)))
  "obs" (prn (observations (quot (System/currentTimeMillis) 1000)))
  (do (println "usage: relay.bb tick") (System/exit 64)))
