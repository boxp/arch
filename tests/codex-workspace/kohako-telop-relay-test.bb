#!/usr/bin/env bb
;; BOXP-944: kohako-telop の中継（docker/codex-workspace/kohako-telop/relay.bb）を偽の ssh・偽の家の BFF で確かめる。
;; 期待値は vault crystal701-clock-spec §7.7.1（plan が :write の時だけ紙を家の BFF の telop/generate に送り、
;; 200 の文面を accept に、429 は 2 分おきに 3 回まで送り直し、それ以外は fail に）と §7.2a。
(require '[babashka.fs :as fs] '[babashka.process :as p] '[cheshire.core :as json] '[clojure.string :as str]
         '[clojure.test :refer [deftest is testing run-tests]] '[org.httpkit.server :as hk])

(def script (str (fs/absolutize "docker/codex-workspace/kohako-telop/relay.bb")))

(defn fake-bff
  "replies = 順に返す [status body-map]。受けた依頼を atom に記録する。"
  [replies]
  (let [seen (atom []) left (atom replies)
        stop (hk/run-server (fn [req]
                              (swap! seen conj {:uri (:uri req) :method (:request-method req)
                                                :auth (get-in req [:headers "authorization"])
                                                :type (get-in req [:headers "content-type"])
                                                :body (json/parse-string (slurp (:body req)))})
                              (let [[st b] (or (first @left) [500 {}])]
                                (swap! left rest)
                                {:status st :headers {"content-type" "application/json"} :body (json/generate-string b)}))
                            {:port 0 :legacy-return-value? false})]
    {:seen seen :stop stop :url (str "http://127.0.0.1:" (hk/server-port stop) "/kohako/api/v1/telop/generate")}))

(defn sandbox
  "plan = 偽 golyat-4 が telop-plan に返す EDN"
  [plan & [ssh-exit]]
  (let [d (str (fs/create-temp-dir))]
    (spit (str d "/ssh.sh")
          (str "#!/usr/bin/env bash\n"
               "echo \"$*\" >> " d "/ssh-calls\n"
               "if [[ \"$*\" == *telop-accept* ]]; then cat > " d "/accepted; echo '{:status :ok}'; exit 0; fi\n"
               "if [[ \"$*\" == *telop-fail* ]]; then echo '{:status :failed}'; exit 0; fi\n"
               "if [[ \"$*\" == *telop-plan* ]]; then cat > " d "/plan-stdin; fi\n"
               "echo 'noise on stdout'\n"
               "echo '" plan "'\n"
               "exit " (or ssh-exit 0) "\n"))
    (spit (str d "/curl.sh")
          (str "#!/usr/bin/env bash\n"
               "echo \"$*\" >> " d "/curl-calls\n"
               "echo '{\"status\":\"success\",\"data\":{\"result\":[{\"metric\":{\"window\":\"7d\"},\"value\":[1,\"0.995\"]},{\"metric\":{\"window\":\"28d\"},\"value\":[1,\"0.9726\"]}]}}'\n"))
    (spit (str d "/token") "tok-123\n")
    (doseq [f ["ssh.sh" "curl.sh"]] (fs/set-posix-file-permissions (str d "/" f) "rwx------"))
    {:d d :env {"KOHAKO_TELOP_SSH" (str d "/ssh.sh host") "KOHAKO_TELOP_REMOTE" "REMOTE"
                "KOHAKO_TELOP_ROOT" (str d "/root")
                "KOHAKO_TELOP_TOKEN_FILE" (str d "/token")
                "KOHAKO_TELOP_BFF_URL" "http://127.0.0.1:9/kohako/api/v1/telop/generate"
                "KOHAKO_TELOP_RETRY_SEC" "0"
                ;; Langfuse は繋がらない先（読めない部分は渡さない）、Grafana は偽の curl
                "KOHAKO_TELOP_LANGFUSE_MCP" "http://127.0.0.1:9/mcp"
                "KOHAKO_TELOP_CURL" (str d "/curl.sh") "GRAFANA_URL" "http://grafana.invalid/"
                "GRAFANA_SERVICE_ACCOUNT_TOKEN" "dummy" "CODEX_TASK_BOARD_AI_OPS_ALERTS_DATASOURCE_UID" "UID1"}}))

(defn tick [s] @(p/process ["bb" script "tick"] {:extra-env (:env s) :out :string :err :string}))
(defn lines [s f] (let [x (str (:d s) "/" f)] (if (fs/exists? x) (str/split-lines (slurp x)) [])))
(def write-plan "{:action :write :prompt \"p\" :slot 1796281200 :topics [\"- 完了（12時40分）: 便りが届いた\"] :facts [\"- 観測（Grafana）: 割合は99%。\"]}")
(def plan-call "host REMOTE telop-plan --obs --writer sol")

(defn with-bff [replies plan f & [ssh-exit]]
  (let [b (fake-bff replies) s (assoc-in (sandbox plan ssh-exit) [:env "KOHAKO_TELOP_BFF_URL"] (:url b))]
    (try (f s (tick s) @(:seen b)) (finally (hk/server-stop! (:stop b))))))

(deftest writes-only-when-planned
  (doseq [a [":no-news" ":night" ":no-board"]]
    (with-bff [[200 {:status "ok" :text "x"}]] (str "{:action " a "}")
      (fn [s r seen]
        (is (zero? (:exit r)) (:err r))
        (is (= [plan-call] (lines s "ssh-calls")) a)
        (is (empty? seen) a))))
  (testing ":write → 紙だけを token つきで家の BFF に送り、200 の文面を accept に渡す"
    (with-bff [[200 {:status "ok" :text "見出し: 近況\n1: 便りが届きました。" :model "gpt-6.2-sol"}]] write-plan
      (fn [s r seen]
        (is (zero? (:exit r)) (:err r))
        (is (= [{:uri "/kohako/api/v1/telop/generate" :method :post :auth "Bearer tok-123" :type "application/json"
                 :body {"slot" 1796281200 "topics" ["- 完了（12時40分）: 便りが届いた"] "facts" ["- 観測（Grafana）: 割合は99%。"]}}]
               seen))
        (is (= [plan-call "host REMOTE telop-accept"] (lines s "ssh-calls")))
        (is (= "見出し: 近況\n1: 便りが届きました。" (slurp (str (:d s) "/accepted"))))
        (is (not (str/includes? (str (:out r) (:err r)) "tok-123")) "token をログに出さない"))))
  (testing "429 → 送り直し、3 回目の送り直しで 200 なら accept"
    (with-bff [[429 {:error "busy"}] [429 {:error "owner_recent"}] [429 {:error "busy"}] [200 {:status "ok" :text "見出し: a\n1: b"}]] write-plan
      (fn [s _ seen]
        (is (= 4 (count seen)))
        (is (apply = (map :body seen)) "同じ S・同じ紙")
        (is (= [plan-call "host REMOTE telop-accept"] (lines s "ssh-calls"))))))
  (testing "429 が 4 回 → 送り直しは 3 回まで、fail"
    (with-bff (repeat 5 [429 {:error "busy"}]) write-plan
      (fn [s r seen]
        (is (zero? (:exit r)) (:err r))
        (is (= 4 (count seen)))
        (is (= [plan-call "host REMOTE telop-fail sol-busy"] (lines s "ssh-calls"))))))
  (testing "502 → 送り直さず fail"
    (with-bff [[502 {:error "failed"}] [200 {:status "ok" :text "x"}]] write-plan
      (fn [s _ seen]
        (is (= 1 (count seen)))
        (is (= [plan-call "host REMOTE telop-fail sol-failed"] (lines s "ssh-calls"))))))
  (testing "token が無い → 送らず fail"
    (let [b (fake-bff []) s (-> (sandbox write-plan) (assoc-in [:env "KOHAKO_TELOP_BFF_URL"] (:url b)))]
      (fs/delete (str (:d s) "/token"))
      (tick s)
      (hk/server-stop! (:stop b))
      (is (empty? @(:seen b)))
      (is (= [plan-call "host REMOTE telop-fail sol-no-token"] (lines s "ssh-calls")))))
  (testing "BFF に届かない → fail"
    (let [s (sandbox write-plan) r (tick s)]
      (is (zero? (:exit r)) (:err r))
      (is (= [plan-call "host REMOTE telop-fail sol-unreachable"] (lines s "ssh-calls")))))
  (testing "golyat-4 に届かない → 失敗で終わり、BFF に送らない"
    (with-bff [[200 {:status "ok" :text "x"}]] write-plan
      (fn [_ r seen]
        (is (= 1 (:exit r)))
        (is (empty? seen)))
      255))
  (testing "紙の無い :write → 送らず fail"
    (with-bff [[200 {:status "ok" :text "x"}]] "{:action :write :prompt \"p\"}"
      (fn [s _ seen]
        (is (empty? seen))
        (is (= [plan-call "host REMOTE telop-fail sol-no-paper"] (lines s "ssh-calls")))))))

(deftest schedule
  ;; §7.7.1: 毎日 6:50〜22:50 JST の毎時 50 分。いまより後の最初の回。
  (let [jst (fn [d h m s] (.toEpochSecond (java.time.ZonedDateTime/of 2026 12 d h m s 0 (java.time.ZoneId/of "Asia/Tokyo"))))
        nxt (fn [t] (-> @(p/process ["bb" script "next" (str t)] {:out :string}) :out str/trim parse-long))]
    (is (= (jst 3 12 50 0) (nxt (jst 3 12 49 0))))
    (is (= (jst 3 13 50 0) (nxt (jst 3 12 50 0))) "ちょうどの時刻は次の回")
    (is (= (jst 3 22 50 0) (nxt (jst 3 21 55 0))))
    (is (= (jst 4 6 50 0) (nxt (jst 3 22 50 1))) "夜は翌朝 6:50")
    (is (= (jst 4 6 50 0) (nxt (jst 4 3 0 0))))
    (is (= (jst 4 6 50 0) (nxt (jst 4 6 49 59))))))

(deftest passes-only-aggregates
  (testing "Grafana の到達率だけ渡り、読めない Langfuse は渡さない。token はコマンド行に載らない"
    (let [s (sandbox "{:action :no-news}" 0) r (tick s)]
      (is (zero? (:exit r)) (:err r))
      (is (= {:grafana {:reach-7d 99 :reach-28d 97}} (clojure.edn/read-string (slurp (str (:d s) "/plan-stdin")))))
      (is (not (str/includes? (slurp (str (:d s) "/curl-calls")) "dummy")))
      (is (str/includes? (slurp (str (:d s) "/curl-calls")) "/api/datasources/proxy/uid/UID1/api/v1/query"))))
  (testing "KOHAKO_TELOP_OBS=off → 空の観測"
    (let [s (sandbox "{:action :no-news}" 0) s (assoc-in s [:env "KOHAKO_TELOP_OBS"] "off")]
      (tick s)
      (is (= {} (clojure.edn/read-string (slurp (str (:d s) "/plan-stdin"))))))))

(defn relay-cmd [cmd in] (-> @(p/process ["bb" script cmd] {:in in :out :string :err :string}) :out clojure.edn/read-string))

(deftest summarizing-runs
  ;; 期待値は spec §7.2a（終わった時刻で直近 1 時間・その前の 1 時間に分け、status ごとに数える。最長は直近 1 時間の分の切り捨て）
  (let [now 1796280000
        iso (fn [s] (str (java.time.Instant/ofEpochSecond s)))
        run (fn [status start end] {"name" "task-board-run BOXP-1" "startTime" (iso start) "endTime" (when end (iso end)) "metadata" {"status" status}})
        obs [(run "succeeded" (- now 3000) (- now 100))
             (run "blocked" (- now 2700) (- now 60))
             (run "waiting" (- now 600) (- now 30))
             (run "interrupted" (- now 900) (- now 20))
             (run "succeeded" (- now 5000) (- now 4000))
             (run "succeeded" (- now 100) nil)
             (run "succeeded" (- now 9000) (- now 7300))
             {"name" "hermes-turn" "startTime" (iso (- now 50)) "endTime" (iso (- now 10)) "metadata" {"status" "succeeded"}}]]
    (is (= {:ended-1h {:succeeded 1 :blocked 1 :waiting 1 :other 1}
            :ended-prev-1h {:succeeded 1 :blocked 0 :waiting 0 :other 0}
            :longest-min 48}
           (relay-cmd "summarize" (cheshire.core/generate-string {:now now :observations obs}))))
    (is (= {:ended-1h {:succeeded 0 :blocked 0 :waiting 0 :other 0} :ended-prev-1h {:succeeded 0 :blocked 0 :waiting 0 :other 0} :longest-min 0}
           (relay-cmd "summarize" (cheshire.core/generate-string {:now now :observations []}))))))

(deftest reach-ratio
  (is (= {:reach-7d 99 :reach-28d 97}
         (relay-cmd "reach" "{\"status\":\"success\",\"data\":{\"result\":[{\"metric\":{\"window\":\"7d\"},\"value\":[1,\"0.995\"]},{\"metric\":{\"window\":\"28d\"},\"value\":[1,\"0.9726\"]}]}}")))
  (is (nil? (relay-cmd "reach" "{\"status\":\"error\"}")))
  (is (nil? (relay-cmd "reach" "{\"status\":\"success\",\"data\":{\"result\":[{\"metric\":{\"window\":\"1h\"},\"value\":[1,\"0.5\"]}]}}")) "知らない窓は捨てる"))

(let [{:keys [fail error]} (run-tests)] (System/exit (if (zero? (+ fail error)) 0 1)))
