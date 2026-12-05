(ns crystal701.telop
  "BOXP-944: コハコの便り（近況テロップ）。仕様は vault crystal701-clock-spec §7。副作用なし。
  外のニュースの候補（§7.8）・Sol の返事の検査・書くかの判断（plan）・交互をするかの判断（mode）・面の時刻表・便りの面の重ね絵。"
  (:require [clojure.string :as str]
            [crystal701.view :as v])
  (:import [java.time Instant]))

;; ---------- 字ぶん・面の長さ・分け方（§7.4） ----------

(defn width
  "字ぶん。半角（ASCII）は 0.58、それ以外は 1。"
  [s]
  (reduce + 0.0 (map #(if (< (int %) 128) 0.58 1.0) (str s))))

(def layout
  "便りの面の配置（spec §7.5、全部 r≤165）。"
  {:win-x 95 :win-y 282 :win-w 290 :win-h 30 :fs 24 :px-per-sec 90 :px-per-frame 3 :lead 0.4
   :head-y 338 :head-fs 17 :dot-y 354 :dot-r 3 :dot-gap 12 :label-y 374 :label-fs 12 :quota-sec 10})

(defn face-sec
  "その文の面の秒数 = max(6, 0.4 + (290 + 24×字ぶん)/90 を 2 秒きざみに切り上げ)。"
  [s]
  (let [{:keys [win-w fs px-per-sec lead]} layout
        raw (+ lead (/ (+ win-w (* fs (width s))) (double px-per-sec)))]
    (max 6 (* 2 (long (Math/ceil (/ raw 2.0)))))))

(def ^:private split-max 12)
(def ^:private whole-max 16)

(defn split-sentence
  "12 秒以内はそのまま。超えれば「。」「、」の後ろで 2 つに分ける（両方 12 秒以内、長い方が最短の場所）。
  分けられなければ 16 秒以内ならそのまま、超えれば nil。"
  [s]
  (if (<= (face-sec s) split-max)
    [s]
    (let [cands (for [i (range (dec (count s)))
                      :when (#{\。 \、} (nth s i))
                      :let [a (subs s 0 (inc i)) b (subs s (inc i))]
                      :when (and (not (str/blank? b)) (<= (face-sec a) split-max) (<= (face-sec b) split-max))]
                  [a b])]
      (cond
        (seq cands) (vec (apply min-key (fn [[a b]] (max (width a) (width b))) (reverse cands)))
        (<= (face-sec s) whole-max) [s]
        :else nil))))

;; ---------- 外のニュースの候補（§7.8.2、BOXP-1023） ----------

(defn- zdt [sec] (.atZone (Instant/ofEpochSecond sec) v/zone))
(defn jst-hour [sec] (.getHour (zdt sec)))

(def feeds
  "中継が取るフィード（§7.8.1 の表）。記事 URL のホストが一致したものだけを出典として認める。"
  {"publickey" {:name "パブリッキー" :host "www.publickey1.jp"}
   "itmedia" {:name "アイティメディア" :host "www.itmedia.co.jp"}
   "gigazine" {:name "ギガジン" :host "gigazine.net"}
   "4gamer" {:name "フォーゲーマー" :host "www.4gamer.net"}
   "gihyo" {:name "技術評論社" :host "gihyo.jp"}})

(def feed-order ["publickey" "itmedia" "gigazine" "4gamer" "gihyo"])

(def news-window "記事の新しさ（秒）" (* 36 3600))
(def seen-window "覚えている組・最近の見出しを保つ長さ（秒）" (* 72 3600))
(def ^:private max-news 16)
(def ^:private max-recent 8)

(defn- host-of [link]
  (try (let [u (java.net.URI. link)] (when (= "https" (.getScheme u)) (.getHost u))) (catch Exception _ nil)))

(defn- clean-title [s]
  (let [t (-> (str s)
              (str/replace #"[\u0000-\u001f\u007f-\u009f  ]" " ")
              (str/replace #"\s+" " ")
              str/trim)]
    (when (seq t) (subs t 0 (min 100 (count t))))))

(defn date-label [sec] (let [z (zdt sec)] (str (.getMonthValue z) "月" (.getDayOfMonth z) "日")))

(defn news-candidates
  "中継の記事の並び → 候補 [{:n :feed :title :link :at :line}]（§7.8.2）。"
  [news now seen]
  (let [seen-links (into #{} (map first) seen)
        ok (keep (fn [a]
                   (when (map? a)
                     (let [{:keys [feed link at]} a
                           title (clean-title (:title a))
                           f (get feeds feed)]
                       (when (and f (string? link) (= (:host f) (host-of link))
                                  (integer? at) (< (- now news-window) at) (<= at (+ now 600))
                                  title (not (contains? seen-links link)))
                         {:feed feed :title title :link link :at at}))))
                 (when (sequential? news) news))
        ;; 同じ題（空白を除いて一致）・同じ URL は新しい方 1 つ
        uniq (->> (sort-by :at > ok)
                  (reduce (fn [[acc ks] c]
                            (let [k (str/replace (:title c) #"\s" "")]
                              (if (or (ks k) (ks (:link c))) [acc ks] [(conj acc c) (conj ks k (:link c))])))
                          [[] #{}])
                  first)
        by-feed (group-by :feed uniq)
        lanes (map #(get by-feed % []) feed-order)
        rr (apply concat (for [i (range (apply max 0 (map count lanes)))] (keep #(get (vec %) i) lanes)))]
    (vec (map-indexed (fn [i c]
                        (let [n (inc i)]
                          (assoc c :n n :line (str n ". " (get-in feeds [(:feed c) :name]) "・" (date-label (:at c)) ": " (:title c)))))
                      (take max-news rr)))))

(defn prune-seen [seen now]
  (into #{} (filter (fn [[_ at]] (and (integer? at) (< (- now seen-window) at)))) seen))

(defn prune-recent [recent now]
  (vec (take max-recent (sort-by :at > (filter #(and (map? %) (string? (:head %)) (integer? (:at %)) (< (- now seen-window) (:at %))) recent)))))

(defn source-sentence [item]
  (str "出典は" (get-in feeds [(:feed item) :name]) "、" (date-label (:at item)) "の記事です。"))

;; ---------- 返事の検査（§7.4、§7.8.3 で改訂） ----------

(defn- clean [s]
  (-> s str/trim (str/replace #"^\*\*|\*\*$" "") (str/replace #"^「(.*)」$" "$1") str/trim))

(defn parse-pick
  "番号の行 → 番号（整数）か :none か nil。"
  [text]
  (some (fn [line]
          (when-let [[_ x] (re-matches #"\s*(?:[-*]\s*)?(?:\*\*)?番号(?:\*\*)?\s*[:：]\s*(.*?)\s*" line)]
            (let [x (str/replace (clean x) #"[０-９]" #(str (- (int (first %)) (int \０))))]
              (cond (re-matches #"なし|無し" x) :none
                    (re-matches #"\d{1,2}" x) (parse-long x)))))
        (reverse (str/split-lines (or text "")))))

(defn parse-output
  "{:head :lines} か nil。見出し・1・2 の行の最後のものを使う。"
  [text]
  (let [kv (reduce (fn [m line]
                     (if-let [[_ k body] (re-matches #"\s*(?:[-*]\s*)?(?:\*\*)?(見出し|1|2)(?:\*\*)?\s*[:：]\s*(.*)" line)]
                       (assoc m k (clean body))
                       m))
                   {} (str/split-lines (or text "")))
        head (kv "見出し") l1 (kv "1") l2 (kv "2")]
    (when (and (seq head) (seq l1))
      {:head head :lines (vec (remove str/blank? [l1 l2]))})))

(def ^:private names #{"Opus" "Fable" "Codex"})
(def ^:private ok-char #"[々぀-ゟ゠-ヿ一-鿿A-Za-z0-9。、！？「」（）ー・…〜%％ 　.+\-]")

(defn check
  "Sol の返事と選んだ記事 → {:ok true :head :items} か {:ok false :reason}。
  英字は Opus・Fable・Codex と題にある並びだけ、数字は題と日付の月・日にある数だけ。"
  [text item]
  (let [p (parse-output text)
        texts (when p (cons (:head p) (:lines p)))
        letters (disj (into names (re-seq #"[A-Za-z]+" (str (:title item)))) "BOXP")
        z (zdt (:at item))
        nums (into #{(str (.getMonthValue z)) (str (.getDayOfMonth z))} (re-seq #"\d+" (str (:title item))))
        fail (fn [r] {:ok false :reason r})]
    (cond
      (nil? p) (fail :format)
      (some #(some (complement letters) (re-seq #"[A-Za-z]+" %)) texts) (fail :letters)
      (some #(or (re-find #"[０-９]" %) (some (complement nums) (re-seq #"\d+" %))) texts) (fail :numbers)
      (some #(str/includes? % "返事待ち") texts) (fail :reply-word)
      (some #(str/includes? % "残り枠") texts) (fail :quota-word)
      (some #(some (fn [c] (not (re-matches ok-char (str c)))) %) texts) (fail :chars)
      (not (<= 1 (width (:head p)) 14)) (fail :head)
      :else (let [parts (map split-sentence (:lines p))]
              (cond
                (some nil? parts) (fail :too-long)
                (> (count (apply concat parts)) 3) (fail :too-many)
                :else {:ok true :head (:head p) :items (vec (apply concat parts))})))))

;; ---------- 書くかの判断（§7.8.2） ----------

(defn slot-of
  "便りの時刻 = いちばん近い毎時 0 分。"
  [now]
  (* 3600 (Math/round (/ now 3600.0))))

(def fresh-sec 5400)
(def keep-sec 10800)
(def pending-sec 1200)

(defn plan
  "{:now :news（中継の {:news [...]}）:current} → {:action :night|:no-news|:write, :store?, :pending?}"
  [{:keys [now news current]}]
  (let [slot (slot-of now)
        seen (prune-seen (or (:seen current) #{}) now)
        recent (prune-recent (:recent current) now)]
    (cond
      (not (<= 7 (jst-hour slot) 23)) {:action :night}
      :else
      (let [cs (news-candidates (when (map? news) (:news news)) now seen)]
        (if (empty? cs)
          (cond-> {:action :no-news}
            (= :ok (:status current)) (assoc :store (assoc current :checked now)))
          {:action :write
           :pending {:slot slot :created now :news cs :recent (mapv :head recent)
                     :seen-before seen :recent-before recent}})))))

(defn paper
  "BFF に送る紙（§7.8.4）。"
  [p]
  (when-let [pd (:pending p)]
    {:slot (:slot pd) :news (mapv :line (:news pd)) :recent (:recent pd)}))

(defn accept
  "{:pending :text :now :current} → 保存する current（§7.8.3）。"
  [{:keys [pending text now current]}]
  (if (or (nil? pending) (> (- now (:created pending)) pending-sec))
    (cond-> {:status :failed :reason :no-pending :at now :seen (or (:seen current) #{})}
      (:recent current) (assoc :recent (:recent current)))
    (let [pick (parse-pick text)
          before {:seen (:seen-before pending) :recent (:recent-before pending)}
          item (when (integer? pick) (some #(when (= pick (:n %)) %) (:news pending)))]
      (cond
        (= :none pick)
        (let [seen (into (:seen-before pending) (map (fn [c] [(:link c) now])) (:news pending))]
          (if current
            (cond-> (assoc current :seen seen :recent (:recent-before pending))
              (= :ok (:status current)) (assoc :checked now))
            {:status :failed :reason :no-fit :at now :seen seen :recent (:recent-before pending)}))

        (nil? item) (merge {:status :failed :reason :pick :at now} before)

        :else
        (let [r (check text item)]
          (if (:ok r)
            {:status :ok :slot (:slot pending) :created (:created pending) :at now
             :head (:head r) :items (conj (:items r) (source-sentence item))
             :seen (conj (:seen-before pending) [(:link item) now])
             :recent (vec (take max-recent (cons {:head (:head r) :at now} (:recent-before pending))))}
            (merge {:status :failed :reason (:reason r) :at now} before)))))))

;; ---------- 交互をするか（§7.5） ----------

(defn mode
  "{:current :t0 :blind（いま計測も投影も取れない）} → nil（交互しない）か {:label :grey :head :items}。"
  [{:keys [current t0 blind]}]
  (when (and (<= 7 (jst-hour t0) 23)
             (= :ok (:status current))
             (>= t0 (:slot current))
             (not blind))
    (let [age (- t0 (:created current))
          hh (v/hhmm (:slot current))
          base {:head (:head current) :items (:items current)}]
      (cond
        (<= age fresh-sec) (assoc base :label (str "♪ コハコ通信 " hh) :grey false)
        (and (:checked current) (<= (- t0 (:checked current)) fresh-sec) (<= age keep-sec))
        (assoc base :label (str "♪ " hh " の便り・変わりなし") :grey true)
        :else nil))))

(defn pending-sentence
  "投影（kohako-board/v1 の生データ）の Blocked・担当 boxp の票数 → 決まった文。数えられなければ nil。"
  [data]
  (when (and (map? data) (= "kohako-board/v1" (get data "schema"))
             (integer? (get data "total")) (sequential? (get data "items"))
             (every? map? (get data "items")))
    (let [items (get data "items")
          truncated? (< (count items) (get data "total"))
          after-blocked? (some #(#{"Ready" "Waiting" "Done"} (get % "lane")) items)]
      (when (or (not truncated?) after-blocked?)
        (let [n (count (into #{} (comp (filter #(and (= "Blocked" (get % "lane")) (= "boxp" (get % "assignee"))))
                                       (map #(get % "id")))
                             items))]
          (if (pos? n) (str "ご主人さまの返事待ちは" n "件です。") "ご主人さまの返事待ちはありません。"))))))

;; ---------- 面の時刻表 ----------

(defn news-deadline
  "§7.5: 便りの 1 周が終わっていなければならない時刻（秒）= 差し替え swap-sec − 端末が「接続中」に変わり始める最大 lead-max 秒前。clock-sec は超えない。"
  [clock-sec swap-sec lead-max]
  (min clock-sec (- swap-sec lead-max)))

(defn schedule
  "流すものの面の秒数の並び → 時計区間（clock-sec 秒）の面の割り付け [{:at 秒 :dur 秒 :face :quota|:telop :idx}]。
  BOXP-1049 §7.5: 0 秒から便りの 1 周（文 0..n-1 を間を空けずに続けて）→ 残り枠 10 秒 を繰り返す。
  1 周は終わりが deadline（news-deadline）以前に収まる時だけ始め、それ以降は clock-sec まで残り枠。便りの面は切らない。"
  [secs clock-sec deadline]
  (let [q (:quota-sec layout)
        run (reduce + secs)
        quota (fn [at] {:at at :dur (min q (- clock-sec at)) :face :quota :idx nil})]
    (loop [at 0 acc []]
      (cond
        (>= at clock-sec) acc
        (<= (+ at run) (min clock-sec deadline))
        (recur (+ at run q)
               (-> acc
                   (into (map (fn [i a d] {:at a :dur d :face :telop :idx i}) (range) (reductions + at secs) secs))
                   (cond-> (< (+ at run) clock-sec) (conj (quota (+ at run))))))
        :else (recur (+ at q) (conj acc (quota at)))))))

;; ---------- 便りの面の重ね絵 ----------

(def pill "#140c2e")

(defn face-svg
  "d = {:date :clock :head :label :grey :idx :n}。流れる文字は書き出しの時に窓へ重ねる。"
  [d]
  (let [{:keys [win-x win-y win-w win-h head-y head-fs dot-y dot-r dot-gap label-y label-fs]} layout
        n (:n d)
        x0 (- 240 (* dot-gap (/ (dec n) 2.0)))]
    (str (v/frame d)
         "<rect x=\"" win-x "\" y=\"" win-y "\" width=\"" win-w "\" height=\"" win-h "\" rx=\"15\" fill=\"" pill "\" stroke=\"#f3d58a\" stroke-opacity=\".45\" stroke-width=\"1\"/>"
         "<g text-anchor=\"middle\" filter=\"url(#sh)\">"
         "<text x=\"240\" y=\"" head-y "\" font-family=\"BIZ UDPGothic\" font-weight=\"700\" font-size=\"" head-fs "\" fill=\"#fff\">" (v/esc (:head d)) "</text>"
         "<text x=\"240\" y=\"" label-y "\" font-family=\"BIZ UDPGothic\" font-weight=\"700\" font-size=\"" label-fs "\" fill=\"" (if (:grey d) "#c9c2dc" "#f6d98f") "\">" (v/esc (:label d)) "</text></g>"
         (apply str (for [i (range n)]
                      (format "<circle cx=\"%.1f\" cy=\"%d\" r=\"%d\" fill=\"%s\" fill-opacity=\"%s\"/>"
                              (+ x0 (* dot-gap i)) dot-y dot-r (if (:grey d) "#c9c2dc" "#f6d98f") (if (= i (:idx d)) "1" ".3"))))
         "</svg>")))

(defn strip-svg
  "流す文を 1 行ずつ並べた帯。各行は [窓ぶんの空白][文][窓ぶんの空白]。{:svg :w :h}"
  [items]
  (let [{:keys [win-w win-h fs]} layout
        tw (fn [s] (long (Math/ceil (* fs (width s)))))
        w (+ win-w (apply max (map tw items)) win-w)
        h (* win-h (count items))]
    {:w w :h h
     :svg (str "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"" w "\" height=\"" h "\">"
               (apply str (map-indexed (fn [i s] (str "<text x=\"" win-w "\" y=\"" (+ (* i win-h) 23) "\" font-family=\"BIZ UDPGothic\" font-weight=\"700\" font-size=\"" fs "\" fill=\"#fff\">" (v/esc s) "</text>")) items))
               "</svg>")}))

(defn edge-svg
  "窓の左右の端で文字を溶かす覆いと窓の縁。"
  []
  (let [{:keys [win-w win-h]} layout]
    (str "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"" win-w "\" height=\"" win-h "\"><defs>"
         "<clipPath id=\"c\"><rect x=\".5\" y=\".5\" width=\"" (- win-w 1) "\" height=\"" (- win-h 1) "\" rx=\"14.5\"/></clipPath>"
         "<linearGradient id=\"l\"><stop offset=\"0\" stop-color=\"" pill "\" stop-opacity=\"1\"/><stop offset=\".5\" stop-color=\"" pill "\" stop-opacity=\"1\"/><stop offset=\"1\" stop-color=\"" pill "\" stop-opacity=\"0\"/></linearGradient>"
         "<linearGradient id=\"r\"><stop offset=\"0\" stop-color=\"" pill "\" stop-opacity=\"0\"/><stop offset=\".5\" stop-color=\"" pill "\" stop-opacity=\"1\"/><stop offset=\"1\" stop-color=\"" pill "\" stop-opacity=\"1\"/></linearGradient></defs>"
         "<g clip-path=\"url(#c)\"><rect x=\"0\" y=\"0\" width=\"30\" height=\"" win-h "\" fill=\"url(#l)\"/>"
         "<rect x=\"" (- win-w 30) "\" y=\"0\" width=\"30\" height=\"" win-h "\" fill=\"url(#r)\"/></g>"
         "<rect x=\".5\" y=\".5\" width=\"" (- win-w 1) "\" height=\"" (- win-h 1) "\" rx=\"14.5\" fill=\"none\" stroke=\"#f3d58a\" stroke-opacity=\".45\" stroke-width=\"1\"/></svg>")))
