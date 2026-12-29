#!/usr/bin/env bb
;; BOXP-1326・BOXP-1474: 家のコハコが自分から話しかける試行の中継（仕様: vault Projects/kohako-home-proactive-talk/spec.md）。
;; 家の BFF に材料を取りに行き、渡された時だけ既存契約の Claude Haiku を 1 回呼び、返事をそのまま BFF へ返す。
;; いつ聞くか（通常 1 日 1 回と、控えがある日の夕方 1 回・期間・静音・停止）と、返事を採るかは全部 BFF のコードが決める。ここは判断しない。
;; 材料と AI の返事は、保存もログもしない（標準入力と HTTP の本文だけ）。失敗しても呼び直さない。
(require '[babashka.fs :as fs]
         '[babashka.http-client :as http]
         '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.string :as str])

(defn env [k default] (or (not-empty (System/getenv k)) default))

(def base-url (env "KOHAKO_TALK_BFF_URL" "http://kohako-studio.kohako-studio.svc.cluster.local/kohako/api/v1/talk"))
(def token-file (env "KOHAKO_TALK_TOKEN_FILE" "/var/run/secrets/kohako-bff-talk/token"))
(def claude-bin (env "KOHAKO_TALK_CLAUDE_BIN" "/usr/bin/claude"))
(def poll-sec (parse-long (env "KOHAKO_TALK_POLL_SEC" "600")))
(def ai-timeout-ms (* 1000 (parse-long (env "KOHAKO_TALK_AI_TIMEOUT_SEC" "120"))))
;; 承認されたモデルだけ。BFF が別のモデルを渡しても呼ばない。
(def model "claude-haiku-5-5")
;; 子に渡す環境変数はこれだけ（API 鍵・別の接続先・ほかの秘密を渡さない。課金経路へ切り替わらない）。
(def env-allow ["HOME" "PATH" "LANG" "LC_ALL" "TZ" "TMPDIR"])

(defn log [& xs] (binding [*out* *err*] (println (str (java.time.Instant/now)) (str/join " " xs))))

(defn post
  "BFF へ送る → [status body]。つながらない時は [0 nil]。"
  [path body]
  (try
    (let [token (str/trim (slurp token-file))
          r (http/post (str base-url "/" path)
                       {:headers {"Content-Type" "application/json" "Authorization" (str "Bearer " token)}
                        :body (json/generate-string body) :timeout 30000 :throw false})]
      [(:status r) (try (json/parse-string (str (:body r)) true) (catch Exception _ nil))])
    (catch Exception _ [0 nil])))

(defn claude-args [system]
  [claude-bin "--print" "--output-format" "json" "--model" model
   "--system-prompt" system "--tools" "" "--strict-mcp-config" "--disable-slash-commands"
   "--no-session-persistence" "--setting-sources" "" "--settings" "{\"disableAllHooks\":true}"])

(defn ask
  "Haiku を 1 回だけ呼ぶ → {:result 文字列か nil :usage {:input :output}}。道具・設定・hook・会話の保存なし、空の作業場所で動かす。"
  [{:keys [system user]}]
  (let [dir (str (fs/create-temp-dir {:prefix "kohako-talk-"}))]
    (try
      (let [proc (p/process (claude-args system)
                            {:in user :out :string :err :string :dir dir
                             :env (into {} (keep (fn [k] (when-let [v (System/getenv k)] [k v]))) env-allow)})
            done (deref proc ai-timeout-ms ::timeout)]
        (if (= ::timeout done)
          (do (p/destroy-tree proc) {:why "timeout"})
          (let [r (try (json/parse-string (:out done) true) (catch Exception _ nil))
                {:keys [input_tokens cache_creation_input_tokens cache_read_input_tokens output_tokens]} (:usage r)]
            (if (and (zero? (:exit done)) (false? (:is_error r)) (string? (:result r)))
              {:result (:result r)
               :usage {:input (+ (or input_tokens 0) (or cache_creation_input_tokens 0) (or cache_read_input_tokens 0))
                       :output (or output_tokens 0)}}
              {:why (str "exit=" (:exit done))}))))
      (catch Exception _ {:why "spawn"})
      (finally (fs/delete-tree dir)))))

(defn tick []
  (let [[status body] (post "material" {})
        {:keys [id system user] :as judge} (:judge body)]
    (cond
      (not= 200 status) (do (log "material" status) :unavailable)
      (nil? judge) (keyword (or (:reason body) "none"))
      :else
      (let [{:keys [result usage why]}
            (if (and (= model (:model judge)) (string? system) (string? user)) (ask judge) {:why "model"})
            [st reply] (post "decision" (cond-> {:id id :result result} usage (assoc :usage usage)))]
        (log "judged" (if result "ok" (str "failed " why)) "decision" st (or (:outcome reply) (:error reply) "-")
             "input" (or (:input usage) "-") "output" (or (:output usage) "-"))
        :judged))))

(case (first *command-line-args*)
  "tick" (do (println (name (tick))) (System/exit 0))
  ;; 専用コンテナ kohako-talk-relay の本体。理由が変わった時だけログに出す。1 回の失敗で止まらない。
  "loop" (loop [last nil]
           (let [r (try (tick) (catch Exception e (log "tick failed:" (str (class e))) :error))]
             (when (not= r last) (log "state" (name r)))
             (Thread/sleep (* 1000 poll-sec))
             (recur r)))
  (do (println "usage: relay.bb tick|loop") (System/exit 64)))
