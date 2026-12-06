#!/usr/bin/env bb
;; BOXP-944: Crystal701 のコハコの便りの中継（仕様: vault crystal701-clock-spec §7.1）。
;; 判断・検査・保存は golyat-4 の crystal701（telop-plan / telop-accept / telop-fail）が行い、ここは中継だけ。
;; TD-02・CD-03（§7.7）: 書き手は家の会話の Codex Sol。紙（S・候補の行・最近の見出し）だけを家の BFF の
;; POST /kohako/api/v1/telop/generate に送る。token は専用コンテナ kohako-telop-relay にだけ投影された
;; audience kohako-bff-telop の SA token（値はログ・コマンド行に出さない）。agy・Hydrogen はもう呼ばない。
;; BOXP-1023（§7.8）: 話題は Task Board の進展・Langfuse・Grafana から、決まった公開ニュースフィードの記事に替えた。
;; フィードは GET だけ（検索語・本人の情報・X の控えは送らない）。記事の題・URL・公開時刻だけを telop-plan --news に渡し、
;; 出典と日付の確認・既紹介の除外は golyat-4 が行う。
;; BOXP-1082（§7.11）: はてなブックマーク IT・Zenn を足し、フィードの冒頭とブックマーク数も渡す。golyat-4 が関心の語で絞った候補
;; （12 本まで）の記事のページだけを GET して本文を抜き出し、telop-paper に渡して紙（候補の行と材料）を受け取る。
;; 記事のページは https だけ、転送は同じホストの中で 3 回まで（別のホストへの転送は捨てる）。検索語は送らない。
(require '[babashka.fs :as fs]
         '[babashka.http-client :as http]
         '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.data.xml :as xml]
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

;; ---------- 外のニュース（§7.8.1） ----------

(def default-feeds
  [["publickey" "https://www.publickey1.jp/atom.xml"]
   ["itmedia" "https://rss.itmedia.co.jp/rss/2.0/news_bursts.xml"]
   ["gigazine" "https://gigazine.net/news/rss_2.0/"]
   ["4gamer" "https://www.4gamer.net/rss/index.xml"]
   ["gihyo" "https://gihyo.jp/feed/rss2"]
   ["hatena" "https://b.hatena.ne.jp/hotentry/it.rss"]
   ["zenn" "https://zenn.dev/feed"]])

(defn feed-list
  "KOHAKO_TELOP_FEEDS（id=URL をカンマ区切り、テスト用）か既定の表。"
  []
  (if-let [s (not-empty (System/getenv "KOHAKO_TELOP_FEEDS"))]
    (mapv #(vec (str/split % #"=" 2)) (str/split s #","))
    default-feeds))

(def max-bytes (* 2 1024 1024))
(def per-feed {"hatena" 30 :default 12})

(defn- local [tag] (when tag (name tag)))
(defn- text-of [node]
  (cond (string? node) node
        (map? node) (apply str (map text-of (:content node)))
        :else ""))

(def ^:private entities {"amp" "&" "lt" "<" "gt" ">" "quot" "\"" "apos" "'" "nbsp" " "})

(defn html-text
  "HTML の断片 → 文字だけ（タグを除き、文字参照を戻し、空白をまとめる）。"
  [s]
  (-> (str s)
      (str/replace #"(?is)</?(?:p|div|br|li|ul|ol|h[1-6]|tr|td|th|table|blockquote|pre|section)\b[^>]*>" " ")
      (str/replace #"(?s)<[^>]*>" "")
      (str/replace #"&(#x[0-9a-fA-F]+|#\d+|[a-zA-Z]+);"
                   (fn [[m e]]
                     (try (cond (str/starts-with? e "#x") (String. (Character/toChars (Integer/parseInt (subs e 2) 16)))
                                (str/starts-with? e "#") (String. (Character/toChars (Integer/parseInt (subs e 1))))
                                :else (get entities e m))
                          (catch Exception _ " "))))
      (str/replace #"[\s\u00a0\u3000]+" " ")
      str/trim))

(defn- parse-time [s]
  (let [s (str/trim (str s))]
    (some (fn [f] (try (.toEpochSecond (java.time.OffsetDateTime/parse s f)) (catch Exception _ nil)))
          [java.time.format.DateTimeFormatter/ISO_OFFSET_DATE_TIME java.time.format.DateTimeFormatter/RFC_1123_DATE_TIME])))

(defn- entry->article [feed e]
  (let [kids (filter map? (:content e))
        by (fn [& names] (some (fn [n] (some #(when (= n (local (:tag %))) %) kids)) names))
        link (or (some #(when (and (= "link" (local (:tag %))) (get-in % [:attrs :href])
                                   (contains? #{nil "alternate"} (get-in % [:attrs :rel])))
                          (get-in % [:attrs :href]))
                       kids)
                 (some-> (by "link") text-of str/trim not-empty))
        at (some-> (by "published" "pubDate" "date" "updated") text-of parse-time)
        title (some-> (by "title") text-of str/trim not-empty)
        excerpt (some-> (by "description" "summary" "content" "encoded") text-of html-text (#(subs % 0 (min 600 (count %)))))
        bookmarks (some-> (by "bookmarkcount") text-of str/trim parse-long)]
    (when (and link at title)
      (cond-> {:feed feed :title title :link link :at at}
        (seq excerpt) (assoc :excerpt excerpt)
        bookmarks (assoc :bookmarks bookmarks)))))

(defn parse-feed
  "フィードの XML（RSS 1.0・2.0、Atom）→ 記事 [{:feed :title :link :at :excerpt? :bookmarks?}]（新しい順に per-feed 件まで）。DTD は読まない。"
  [feed text]
  (try
    (let [root (xml/parse-str text :support-dtd false)]
      (->> (xml-seq root)
           (filter #(and (map? %) (#{"item" "entry"} (local (:tag %)))))
           (keep #(entry->article feed %))
           (sort-by :at >)
           (take (get per-feed feed (:default per-feed)))
           vec))
    (catch Exception e (log "feed unreadable:" feed (ex-message e)) [])))

(defn fetch-feed [[feed url]]
  (try
    (let [r (http/get url {:headers {"User-Agent" "kohako-telop/1.0" "Accept" "application/rss+xml, application/atom+xml, application/xml, text/xml"}
                           :timeout 10000 :throw false :as :bytes})
          body ^bytes (:body r)]
      (cond
        (not= 200 (:status r)) (do (log "feed" feed "http" (:status r)) [])
        (> (alength body) max-bytes) (do (log "feed" feed "too large") [])
        :else (parse-feed feed (String. body "UTF-8"))))
    (catch Exception e (log "feed" feed "unavailable:" (ex-message e)) [])))

(def feed-deadline-ms
  "§7.8.1: 取得全体の期限（応答本文の受信を含む）。http の :timeout は本文の受信には効かないため、ここで打ち切る。"
  (* 1000 (parse-long (env "KOHAKO_TELOP_FEED_DEADLINE_SEC" "20"))))

(defn news
  "全フィードを並行に取り、期限までに終わったものだけを使う。期限切れのフィードは飛ばす（取得は打ち切りを試みる）。"
  []
  (let [end (+ (System/currentTimeMillis) feed-deadline-ms)
        fs (mapv (fn [fd] [fd (future (fetch-feed fd))]) (feed-list))]
    {:news (vec (mapcat (fn [[[feed] f]]
                          (let [v (deref f (max 0 (- end (System/currentTimeMillis))) ::late)]
                            (if (= ::late v)
                              (do (future-cancel f) (log "feed" feed "timed out") [])
                              v)))
                        fs))}))

;; ---------- 記事の本文（§7.11.1） ----------

(def page-client (http/client {:follow-redirects :never}))

(defn- host-of [u] (try (let [x (java.net.URI. u)] (when (= "https" (.getScheme x)) (some-> (.getHost x) str/lower-case))) (catch Exception _ nil)))

(defn- charset-of [content-type ^bytes body]
  (let [head (String. body 0 (min 4096 (alength body)) "ISO-8859-1")
        cs (or (some->> content-type (re-find #"(?i)charset=\"?([A-Za-z0-9_-]+)") second)
               (some->> head (re-find #"(?i)<meta[^>]+charset=\"?'?([A-Za-z0-9_-]+)") second))
        cs (if (and cs (re-matches #"(?i)shift[_-]?jis|sjis|x-sjis" cs)) "Windows-31J" cs)]
    (try (if cs (java.nio.charset.Charset/forName cs) java.nio.charset.StandardCharsets/UTF_8)
         (catch Exception _ java.nio.charset.StandardCharsets/UTF_8))))

(defn extract-body
  "記事のページの HTML → 本文（<article>、無ければ <main>、無ければ全体の中の <p> の文を順につなぐ。4,000 字まで）。"
  [html]
  (let [h (-> (str html)
              (str/replace #"(?s)<!--.*?-->" " ")
              (str/replace #"(?is)<(script|style|noscript|header|footer|nav|aside|form|figure)\b.*?</\1\s*>" " "))
        region (or (some-> (re-find #"(?is)<article\b.*</article\s*>" h))
                   (some-> (re-find #"(?is)<main\b.*</main\s*>" h))
                   h)
        ps (->> (re-seq #"(?is)<p\b[^>]*>(.*?)</p\s*>" region)
                (map (comp html-text second))
                (filter #(>= (count %) 15))
                distinct)
        t (str/join " " ps)]
    (subs t 0 (min 4000 (count t)))))

(defn fetch-body
  "候補の記事のページ → 本文か nil。https だけ、転送は同じホストの中で 3 回まで。"
  [link]
  (let [host (host-of link)]
    (loop [u link n 0]
      (when (and host (= host (host-of u)) (<= n 3))
        (let [r (http/get u {:client page-client :headers {"User-Agent" "kohako-telop/1.0" "Accept" "text/html"}
                             :timeout 10000 :throw false :as :bytes})
              loc (get-in r [:headers "location"])]
          (cond
            (and (#{301 302 303 307 308} (:status r)) (string? loc))
            (recur (str (.resolve (java.net.URI. u) loc)) (inc n))
            (not= 200 (:status r)) (do (log "page http" (:status r)) nil)
            (not (re-find #"(?i)html" (str (get-in r [:headers "content-type"])))) nil
            (> (alength ^bytes (:body r)) max-bytes) (do (log "page too large") nil)
            :else (not-empty (extract-body (String. ^bytes (:body r) (charset-of (get-in r [:headers "content-type"]) (:body r)))))))))))

(def body-deadline-ms (* 1000 (parse-long (env "KOHAKO_TELOP_BODY_DEADLINE_SEC" "30"))))

(defn bodies
  "取りに行く URL [{:n :link}] → [{:n :text}]（期限までに取れたものだけ）。"
  [fetch]
  (let [end (+ (System/currentTimeMillis) body-deadline-ms)
        fs (mapv (fn [{:keys [n link]}] [n (future (try (fetch-body link) (catch Exception e (log "page unavailable:" (ex-message e)) nil)))]) fetch)]
    (vec (keep (fn [[n f]]
                 (let [v (deref f (max 0 (- end (System/currentTimeMillis))) ::late)]
                   (cond (= ::late v) (do (future-cancel f) nil)
                         (string? v) {:n n :text v})))
               fs))))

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
        paper {:slot (:slot plan) :news (vec (:news plan)) :material (vec (:material plan)) :recent (vec (or (:recent plan) []))}]
    (cond
      (not (and (integer? (:slot plan)) (seq (:news plan)) (= (count (:news plan)) (count (:material plan)))))
      (on-golyat ["telop-fail" "sol-no-paper"])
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
  (let [n (news)
        _ (log "news" (count (:news n)))
        plan (on-golyat ["telop-plan" "--news"] (pr-str n))]
    (log "plan" (:action plan) "candidates" (count (:fetch plan)))
    (if (= :write (:action plan))
      (let [bs (bodies (:fetch plan))
            _ (log "bodies" (count bs) "of" (count (:fetch plan)))
            paper (on-golyat ["telop-paper"] (pr-str {:slot (:slot plan) :bodies bs}))]
        (if (= :write (:action paper))
          (println (pr-str {:action :write :result (write! paper)}))
          (println (pr-str {:action (:action paper) :reason (:reason paper)}))))
      (println (pr-str {:action (:action plan)})))))

(case (first *command-line-args*)
  ;; 期限切れで残ったフィードの取得スレッドに終了を待たされないよう、明示して終わる。
  "tick" (try (tick) (System/exit 0) (catch Exception e (log (ex-message e)) (System/exit 1)))
  ;; 専用コンテナ kohako-telop-relay の本体: 毎時 50 分（JST 6〜22 時）に tick。1 回の失敗で止まらない。
  "loop" (loop []
           (let [t (next-run (quot (System/currentTimeMillis) 1000))]
             (log "next" (str (java.time.Instant/ofEpochSecond t)))
             (Thread/sleep (max 0 (- (* 1000 t) (System/currentTimeMillis))))
             (try (tick) (catch Exception e (log "tick failed:" (ex-message e))))
             (recur)))
  "next" (prn (next-run (parse-long (second *command-line-args*))))
  ;; テスト用: 標準入力のフィードの XML → 記事（relay.bb feed ID）
  "feed" (prn (parse-feed (second *command-line-args*) (slurp *in*)))
  "news" (do (prn (news)) (System/exit 0))
  ;; テスト用: 標準入力の HTML → 本文（relay.bb body）、記事の URL → 本文（relay.bb page URL）
  "body" (prn (extract-body (slurp *in*)))
  "page" (do (prn (fetch-body (second *command-line-args*))) (System/exit 0))
  (do (println "usage: relay.bb tick") (System/exit 64)))
