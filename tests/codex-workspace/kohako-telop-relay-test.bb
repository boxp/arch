#!/usr/bin/env bb
;; BOXP-944: kohako-telop の中継（docker/codex-workspace/kohako-telop/relay.bb）を偽の ssh・偽の家の BFF で確かめる。
;; 期待値は vault crystal701-clock-spec §7.7.1（plan が :write の時だけ紙を家の BFF の telop/generate に送り、
;; 200 の文面を accept に、429 は 2 分おきに 3 回まで送り直し、それ以外は fail に）と §7.8.1（決まったフィードの記事だけを telop-plan --news に渡す）。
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
    (spit (str d "/token") "tok-123\n")
    (doseq [f ["ssh.sh"]] (fs/set-posix-file-permissions (str d "/" f) "rwx------"))
    {:d d :env {"KOHAKO_TELOP_SSH" (str d "/ssh.sh host") "KOHAKO_TELOP_REMOTE" "REMOTE"
                "KOHAKO_TELOP_ROOT" (str d "/root")
                "KOHAKO_TELOP_TOKEN_FILE" (str d "/token")
                "KOHAKO_TELOP_BFF_URL" "http://127.0.0.1:9/kohako/api/v1/telop/generate"
                "KOHAKO_TELOP_RETRY_SEC" "0"
                ;; フィードは繋がらない先（取れないフィードは飛ばす）
                "KOHAKO_TELOP_FEEDS" "gigazine=http://127.0.0.1:9/rss"}}))

(defn tick [s] @(p/process ["bb" script "tick"] {:extra-env (:env s) :out :string :err :string}))
(defn lines [s f] (let [x (str (:d s) "/" f)] (if (fs/exists? x) (str/split-lines (slurp x)) [])))
(def write-plan "{:action :write :slot 1796281200 :news [\"1. ギガジン・12月4日: 新しい基板\"] :recent [\"前の見出し\"]}")
(def plan-call "host REMOTE telop-plan --news")

(defn with-bff [replies plan f & [ssh-exit]]
  (let [b (fake-bff replies) s (assoc-in (sandbox plan ssh-exit) [:env "KOHAKO_TELOP_BFF_URL"] (:url b))]
    (try (f s (tick s) @(:seen b)) (finally (hk/server-stop! (:stop b))))))

(deftest writes-only-when-planned
  (doseq [a [":no-news" ":night"]]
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
                 :body {"slot" 1796281200 "news" ["1. ギガジン・12月4日: 新しい基板"] "recent" ["前の見出し"]}}]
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
    (with-bff [[200 {:status "ok" :text "x"}]] "{:action :write :slot 1796281200 :news []}"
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

(def rss2 (str "<?xml version=\"1.0\"?><rss version=\"2.0\"><channel><title>G</title>"
               "<item><title>新しい基板「Pico 3」</title><link>https://gigazine.net/news/a/</link><pubDate>Fri, 04 Dec 2026 18:47:00 +0900</pubDate></item>"
               "<item><title>日付なし</title><link>https://gigazine.net/news/b/</link></item>"
               "<item><title>二つ目</title><link>https://gigazine.net/news/c/</link><dc:date xmlns:dc=\"http://purl.org/dc/elements/1.1/\">2026-12-04T19:00:00+09:00</dc:date></item>"
               "</channel></rss>"))
(def atom-xml (str "<?xml version=\"1.0\"?><feed xmlns=\"http://www.w3.org/2005/Atom\"><title>P</title>"
               "<link rel=\"self\" href=\"https://www.publickey1.jp/atom.xml\"/>"
               "<entry><title>クラウドの話</title><link rel=\"alternate\" type=\"text/html\" href=\"https://www.publickey1.jp/blog/1.html\"/>"
               "<published>2026-12-03T15:34:06Z</published><updated>2026-12-03T15:40:18Z</updated></entry></feed>"))

(defn jst [h m] (.toEpochSecond (java.time.ZonedDateTime/of 2026 12 4 h m 0 0 (java.time.ZoneId/of "Asia/Tokyo"))))
(defn feed-of [id xml] (-> @(p/process ["bb" script "feed" id] {:in xml :out :string :err :string}) :out clojure.edn/read-string))

(deftest parsing-feeds
  ;; §7.8.1: 記事は {:feed :title :link :at}。日付の無い記事は捨てる。新しい順。
  (is (= [{:feed "gigazine" :title "二つ目" :link "https://gigazine.net/news/c/" :at (jst 19 0)}
          {:feed "gigazine" :title "新しい基板「Pico 3」" :link "https://gigazine.net/news/a/" :at (jst 18 47)}]
         (feed-of "gigazine" rss2)))
  (is (= [{:feed "publickey" :title "クラウドの話" :link "https://www.publickey1.jp/blog/1.html"
           :at (.getEpochSecond (java.time.Instant/parse "2026-12-03T15:34:06Z"))}]
         (feed-of "publickey" atom-xml)) "Atom は alternate の href と published")
  (is (= 8 (count (feed-of "gigazine" (str "<rss><channel>" (apply str (for [i (range 12)] (str "<item><title>t" i "</title><link>https://gigazine.net/" i "</link><pubDate>Fri, 04 Dec 2026 1" (mod i 10) ":00:00 +0900</pubDate></item>"))) "</channel></rss>")))) "1 フィード 8 件まで")
  (is (= [] (feed-of "gigazine" "<rss><channel")) "壊れた XML")
  (is (= [] (feed-of "gigazine" "<?xml version=\"1.0\"?><!DOCTYPE r [<!ENTITY x SYSTEM \"file:///etc/passwd\">]><rss><channel><item><title>&x;</title><link>https://gigazine.net/a</link><pubDate>Fri, 04 Dec 2026 18:47:00 +0900</pubDate></item></channel></rss>")) "DTD は読まない"))

(deftest passes-only-feed-articles
  (testing "フィードの記事だけを telop-plan --news に渡す。GET だけで、問い合わせの語を送らない"
    (let [hits (atom [])
          stop (hk/run-server (fn [req] (swap! hits conj [(:request-method req) (:uri req) (:query-string req)])
                                {:status 200 :headers {"content-type" "application/rss+xml"} :body (if (= "/atom" (:uri req)) atom-xml rss2)})
                              {:port 0 :legacy-return-value? false})
          base (str "http://127.0.0.1:" (hk/server-port stop))
          s (assoc-in (sandbox "{:action :no-news}" 0) [:env "KOHAKO_TELOP_FEEDS"] (str "gigazine=" base "/rss,publickey=" base "/atom,itmedia=http://127.0.0.1:9/x"))
          r (tick s)]
      (hk/server-stop! stop)
      (is (zero? (:exit r)) (:err r))
      (is (= #{[:get "/rss" nil] [:get "/atom" nil]} (set @hits)))
      (is (= {:news [{:feed "gigazine" :title "二つ目" :link "https://gigazine.net/news/c/" :at (jst 19 0)}
                     {:feed "gigazine" :title "新しい基板「Pico 3」" :link "https://gigazine.net/news/a/" :at (jst 18 47)}
                     {:feed "publickey" :title "クラウドの話" :link "https://www.publickey1.jp/blog/1.html"
                      :at (.getEpochSecond (java.time.Instant/parse "2026-12-03T15:34:06Z"))}]}
             (clojure.edn/read-string (slurp (str (:d s) "/plan-stdin")))) "取れないフィードは飛ばす")))
  (testing "全部取れない → 空の記事"
    (let [s (sandbox "{:action :no-news}" 0)]
      (tick s)
      (is (= {:news []} (clojure.edn/read-string (slurp (str (:d s) "/plan-stdin"))))))))

(deftest stalled-feed-does-not-stop-the-hour
  ;; §7.8.1: 取得全体の期限（応答本文の受信を含む）。200 と本文の一部を返したまま閉じないフィードは飛ばし、残りの記事で telop-plan へ進む。
  (let [ss (java.net.ServerSocket. 0)
        stalled (future (with-open [c (.accept ss)]
                          (let [o (.getOutputStream c)]
                            (.write o (.getBytes (str "HTTP/1.1 200 OK\r\nContent-Type: application/rss+xml\r\nContent-Length: 100000\r\n\r\n" (subs rss2 0 120)) "UTF-8"))
                            (.flush o)
                            (Thread/sleep 60000))))
        stop (hk/run-server (fn [_] {:status 200 :headers {"content-type" "application/atom+xml"} :body atom-xml}) {:port 0 :legacy-return-value? false})
        s (-> (sandbox "{:action :no-news}" 0)
              (assoc-in [:env "KOHAKO_TELOP_FEEDS"] (str "gigazine=http://127.0.0.1:" (.getLocalPort ss) "/rss,publickey=http://127.0.0.1:" (hk/server-port stop) "/atom"))
              (assoc-in [:env "KOHAKO_TELOP_FEED_DEADLINE_SEC"] "2"))
        t0 (System/currentTimeMillis)
        pr (p/process ["bb" script "tick"] {:extra-env (:env s) :out :string :err :string})
        r (deref pr 30000 nil)]
    (when-not r (p/destroy-tree pr))
    (hk/server-stop! stop) (.close ss) (future-cancel stalled)
    (is (some? r) "止まったフィードがあっても tick は戻る")
    (when r
      (is (zero? (:exit r)) (:err r))
      (is (< (- (System/currentTimeMillis) t0) 20000))
      (is (= {:news [{:feed "publickey" :title "クラウドの話" :link "https://www.publickey1.jp/blog/1.html"
                      :at (.getEpochSecond (java.time.Instant/parse "2026-12-03T15:34:06Z"))}]}
             (clojure.edn/read-string (slurp (str (:d s) "/plan-stdin"))))))))

(let [{:keys [fail error]} (run-tests)] (System/exit (if (zero? (+ fail error)) 0 1)))
