#!/usr/bin/env bb
;; BOXP-1326: 話しかけの中継（docker/codex-workspace/kohako-talk/relay.bb）を偽の家の BFF・偽の claude で確かめる。
;; 期待値は仕様（vault Projects/kohako-home-proactive-talk/spec.md 決まり 5・6・16・17・18）から:
;; 材料を渡された時だけ 1 回呼ぶ／再試行なし／失敗は result null／中身をログに出さない／モデルは承認された Haiku だけ／道具なし。
(require '[babashka.fs :as fs] '[babashka.process :as p] '[cheshire.core :as json] '[clojure.string :as str]
         '[clojure.test :refer [deftest is run-tests]] '[org.httpkit.server :as hk])

(def script (str (fs/absolutize "docker/codex-workspace/kohako-talk/relay.bb")))
(def judge {:id "talk-2026-12-21-abc" :model "claude-haiku-5-5" :system "判定の案内" :user "本人: 喉が痛い"})
(def ok-out (json/generate-string {:is_error false :result "{\"decision\":\"skip\"}"
                                   :usage {:input_tokens 10 :cache_creation_input_tokens 20 :cache_read_input_tokens 30 :output_tokens 5}}))

(defn run [material claude-script & [extra]]
  (let [d (str (fs/create-temp-dir)) seen (atom [])
        stop (hk/run-server (fn [req]
                              (let [body (json/parse-string (slurp (:body req)) true)]
                                (swap! seen conj {:uri (:uri req) :auth (get-in req [:headers "authorization"]) :body body})
                                {:status 200 :headers {"content-type" "application/json"}
                                 :body (json/generate-string (if (str/ends-with? (:uri req) "/material") material {:outcome "skip"}))}))
                            {:port 0 :legacy-return-value? false})]
    (try
      (spit (str d "/token") "tok-123\n")
      (spit (str d "/claude") (str "#!/usr/bin/env bash\necho call >> " d "/calls\nprintf '%s\\n' \"$@\" > " d "/args\nenv > " d "/env\ncat > " d "/stdin\n" claude-script "\n"))
      (fs/set-posix-file-permissions (str d "/claude") "rwx------")
      (let [r @(p/process ["bb" script "tick"]
                          {:out :string :err :string
                           :extra-env (merge {"KOHAKO_TALK_BFF_URL" (str "http://127.0.0.1:" (hk/server-port stop) "/kohako/api/v1/talk")
                                              "KOHAKO_TALK_TOKEN_FILE" (str d "/token") "KOHAKO_TALK_CLAUDE_BIN" (str d "/claude")
                                              "ANTHROPIC_API_KEY" "sk-should-not-pass" "GRAFANA_SERVICE_ACCOUNT_TOKEN" "no"} extra)})
            file (fn [f] (when (fs/exists? (str d "/" f)) (slurp (str d "/" f))))]
        {:out (str/trim (:out r)) :log (:err r) :seen @seen :calls (count (some-> (file "calls") str/split-lines))
         :args (file "args") :env (file "env") :stdin (file "stdin")})
      (finally (hk/server-stop! stop) (fs/delete-tree d)))))

(deftest judged-once
  (let [r (run {:judge judge} (str "echo '" ok-out "'"))
        [m d] (:seen r)]
    (is (= "judged" (:out r)))
    (is (= 1 (:calls r)))
    (is (= ["/kohako/api/v1/talk/material" "/kohako/api/v1/talk/decision"] (map :uri (:seen r))))
    (is (= "Bearer tok-123" (:auth m) (:auth d)))
    (is (= {:id (:id judge) :result "{\"decision\":\"skip\"}" :usage {:input 60 :output 5}} (:body d)))
    (is (= "本人: 喉が痛い" (:stdin r)))
    (is (str/includes? (:args r) "--model\nclaude-haiku-5-5\n"))
    (is (str/includes? (:args r) "--tools\n\n"))
    (is (str/includes? (:args r) "--no-session-persistence"))
    (is (not (str/includes? (:args r) "喉")) "会話はコマンド行に出さない")
    (is (not (re-find #"sk-should-not-pass|GRAFANA" (:env r))))
    (is (not (re-find #"喉|案内|decision\"|tok-123" (:log r))) "中身・鍵をログに出さない")))

(deftest no-material-no-call
  (let [r (run {:judge nil :reason "judged"} "echo x")]
    (is (= "judged" (:out r)))
    (is (= 0 (:calls r)))
    (is (= 1 (count (:seen r))))))

(deftest failure-is-null-without-retry
  (doseq [[s extra] [["exit 1"] ["echo broken"] ["echo '{\"is_error\":true,\"result\":\"喉 limit\"}'"]
                     ["exec sleep 30" {"KOHAKO_TALK_AI_TIMEOUT_SEC" "1"}]]]
    (let [r (run {:judge judge} s extra)]
      (is (= 1 (:calls r)) s)
      (is (= {:id (:id judge) :result nil} (:body (second (:seen r)))) s)
      (is (not (str/includes? (:log r) "喉")) s))))

(deftest other-model-is-not-called
  (let [r (run {:judge (assoc judge :model "claude-opus-5-5")} "echo x")]
    (is (= 0 (:calls r)))
    (is (nil? (:result (:body (second (:seen r))))))))

(deftest unreachable
  (let [r (run {:judge judge} "echo x" {"KOHAKO_TALK_BFF_URL" "http://127.0.0.1:9/talk"})]
    (is (= "unavailable" (:out r)))
    (is (= 0 (:calls r)))))

(let [{:keys [fail error]} (run-tests)] (System/exit (if (zero? (+ fail error)) 0 1)))
