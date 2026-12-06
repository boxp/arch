(ns crystal701.telop
  "BOXP-944: コハコの便り。仕様は vault crystal701-clock-spec §7（BOXP-1069 §7.9 で流れる文から静止の札に替えた）。副作用なし。
  外のニュースの候補（§7.8）・Sol の返事の検査（§7.9.2）・書くかの判断（plan）・交互をするかの判断（mode）・面の時刻表・札の面の重ね絵。"
  (:require [clojure.string :as str]
            [crystal701.view :as v])
  (:import [java.time Instant]))

;; ---------- 字ぶん（§7.9.2、BOXP-1069） ----------

(def adv
  "端末のフォント（BIZ UDPGothic Bold）の ASCII の送り幅（1/100 字ぶん。golyat-4 と同じ resvg・フォントで測った値）。"
  (merge
   (zipmap "ABCDEFGHIJKLMNOPQRSTUVWXYZ"
           [78 77 81 85 70 67 86 84 44 56 76 61 100 84 88 76 90 76 73 70 86 76 100 82 74 75])
   (zipmap "abcdefghijklmnopqrstuvwxyz"
           [66 73 64 73 69 51 67 72 32 40 66 36 96 72 70 73 73 49 59 49 72 60 90 62 64 58])
   (zipmap "0123456789" [76 63 76 76 76 76 76 76 76 76])
   {\. 33 \- 48 \+ 84 \% 100 \: 34 \space 34}))

(def ^:private half #{\「 \」 \： \・ \（ \）})

(defn card-width
  "札の字ぶん（1/100 字ぶんの整数）。ASCII は adv（表に無い字は 100）、「」：・（）は 50、ほかは 100。"
  [s]
  (reduce + 0 (map #(cond (< (int %) 128) (get adv % 100) (half %) 50 :else 100) (str s))))

(def layout
  "札の面・返事待ちの面の配置と秒数（spec §7.9.3・§7.9.4、全部 r≤165）。幅の上限は 1/100 字ぶん。"
  {:line1-y 296 :line1-fs 15 :name-y 325 :name-fs 24 :name-fs-small 20 :what-y 351 :what-fs 20 :note-y 373 :note-fs 14
   :reply-y 322 :reply-fs 20 :count-y 362 :count-fs 34 :none-fs 24
   :name-wide 1100 :name-max 1300 :what-max 1100 :note-max 1300
   :card-sec 20 :reply-sec 6 :quota-sec 10})

;; ---------- 外のニュースの候補（§7.8.2、BOXP-1023） ----------

(defn- zdt [sec] (.atZone (Instant/ofEpochSecond sec) v/zone))
(defn jst-hour [sec] (.getHour (zdt sec)))

(def feeds
  "中継が取るフィード（§7.8.1 の表）。記事 URL のホストが一致したものだけを出典として認める。
  :name は Sol に渡す紙の表示名、:label は札の 1 行目の表示名（§7.9.3）。"
  {"publickey" {:name "パブリッキー" :label "Publickey" :host "www.publickey1.jp"}
   "itmedia" {:name "アイティメディア" :label "ITmedia" :host "www.itmedia.co.jp"}
   "gigazine" {:name "ギガジン" :label "GIGAZINE" :host "gigazine.net"}
   "4gamer" {:name "フォーゲーマー" :label "4Gamer" :host "www.4gamer.net"}
   "gihyo" {:name "技術評論社" :label "gihyo.jp" :host "gihyo.jp"}})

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

;; ---------- 返事の検査（§7.9.2。英字・数字・語・文字は §7.4・§7.8.3 のまま） ----------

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

(def kinds "種類に書いてよい語（§7.9.1）。" #{"ゲーム" "AI" "開発" "セキュリティ" "ネット" "ガジェット" "科学" "その他"})

(defn- field
  "項目の中身。前後の空白と ** を除き、続く空白を 1 つにする（名前の「」は外さない）。"
  [s]
  (-> s str/trim (str/replace #"^\*\*|\*\*$" "") (str/replace #"[\s　]+" " ") str/trim))

(defn parse-output
  "{:kind :name :what :note?} か nil（§7.9.1）。同じ項目は最後のもの。補足は無くてよい。"
  [text]
  (let [kv (reduce (fn [m line]
                     (if-let [[_ k body] (re-matches #"\s*(?:[-*]\s*)?(?:\*\*)?(種類|名前|出来事|補足)(?:\*\*)?\s*[:：]\s*(.*)" line)]
                       (assoc m k (field body))
                       m))
                   {} (str/split-lines (or text "")))
        [kind name what note] (map kv ["種類" "名前" "出来事" "補足"])]
    (when (and (seq kind) (seq name) (seq what))
      (cond-> {:kind kind :name name :what what} (seq note) (assoc :note note)))))

(def ^:private names #{"Opus" "Fable" "Codex"})
(def ^:private ok-char #"[々぀-ゟ゠-ヿ一-鿿A-Za-z0-9。、！？「」（）ー・…〜%％ 　.+\-：:]")

(defn- squeeze [s] (str/replace (str s) #"[\s　]" ""))

(defn- from-title?
  "名前の出どころ（§7.9.2）: 「」の中身は題にそのまま出てきて、かつ「」と空白を除いた名前が題と 2 文字以上続けて同じ並びを持つ。"
  [name title]
  (let [t (squeeze title)
        bare (str/replace (squeeze name) #"[「」]" "")]
    (and (every? #(str/includes? t (squeeze (second %))) (re-seq #"「([^」]*)」" name))
         (boolean (some #(str/includes? t (subs bare % (+ % 2))) (range (dec (count bare))))))))

(defn check
  "Sol の返事と選んだ記事 → {:ok true :card {:kind :name :what :note?} :note-dropped?} か {:ok false :reason}（§7.9.2）。
  英字は Opus・Fable・Codex と題にある並びだけ、数字は題と日付の月・日にある数だけ。補足は合わなければ補足だけ外す。"
  [text item]
  (let [p (parse-output text)
        letters (disj (into names (re-seq #"[A-Za-z]+" (str (:title item)))) "BOXP")
        z (zdt (:at item))
        nums (into #{(str (.getMonthValue z)) (str (.getDayOfMonth z))} (re-seq #"\d+" (str (:title item))))
        words (fn [s]
                (cond
                  (some (complement letters) (re-seq #"[A-Za-z]+" s)) :letters
                  (or (re-find #"[０-９]" s) (some (complement nums) (re-seq #"\d+" s))) :numbers
                  (str/includes? s "返事待ち") :reply-word
                  (str/includes? s "残り枠") :quota-word
                  (some (fn [c] (not (re-matches ok-char (str c)))) s) :chars))
        {:keys [name-max what-max note-max]} layout
        fail (fn [r] {:ok false :reason r})]
    (cond
      (nil? p) (fail :format)
      (not (kinds (:kind p))) (fail :kind)
      (some words [(:name p) (:what p)]) (fail (some words [(:name p) (:what p)]))
      (> (card-width (:name p)) name-max) (fail :name-long)
      (not (from-title? (:name p) (:title item))) (fail :name-source)
      (> (card-width (:what p)) what-max) (fail :what-long)
      :else (let [note (:note p)
                  bad (when note (or (words note) (when (> (card-width note) note-max) :note-long)))]
              (cond-> {:ok true :card (dissoc p :note)}
                (and note (not bad)) (assoc-in [:card :note] note)
                bad (assoc :note-dropped bad))))))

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
  "{:pending :text :now :current} → 保存する current（§7.8.3・§7.9.2）。"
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
            (cond-> {:status :ok :slot (:slot pending) :created (:created pending) :at now
                     :card (:card r) :feed (:feed item) :item-at (:at item)
                     :seen (conj (:seen-before pending) [(:link item) now])
                     :recent (vec (take max-recent (cons {:head (get-in r [:card :name]) :at now} (:recent-before pending))))}
              (:note-dropped r) (assoc :note-dropped (:note-dropped r)))
            (merge {:status :failed :reason (:reason r) :at now} before)))))))

;; ---------- 交互をするか（§7.5・§7.9.3） ----------

(defn- card? [{:keys [card feed item-at]}]
  (and (map? card) (every? #(string? (% card)) [:kind :name :what])
       (or (nil? (:note card)) (string? (:note card)))
       (contains? feeds feed) (integer? item-at)))

(defn mode
  "{:current :t0 :blind（いま計測も投影も取れない）} → nil（交互しない）か {:line1 :grey :card}。
  札の形でない current（旧形式＝見出しと文だけ、を含む）は交互しない（§7.9.6）。"
  [{:keys [current t0 blind]}]
  (when (and (<= 7 (jst-hour t0) 23)
             (= :ok (:status current))
             (integer? (:slot current)) (integer? (:created current))
             (>= t0 (:slot current))
             (card? current)
             (not blind))
    (let [age (- t0 (:created current))
          base {:card (:card current)
                :line1 (str (get-in current [:card :kind]) " ・ " (get-in feeds [(:feed current) :label]) " " (date-label (:item-at current)))}]
      (cond
        (<= age fresh-sec) (assoc base :grey false)
        (and (integer? (:checked current)) (<= (- t0 (:checked current)) fresh-sec) (<= age keep-sec)) (assoc base :grey true)
        :else nil))))

(defn pending-count
  "投影（kohako-board/v1 の生データ）の Blocked・担当 boxp の票数。数えられなければ nil。"
  [data]
  (when (and (map? data) (= "kohako-board/v1" (get data "schema"))
             (integer? (get data "total")) (sequential? (get data "items"))
             (every? map? (get data "items")))
    (let [items (get data "items")
          truncated? (< (count items) (get data "total"))
          after-blocked? (some #(#{"Ready" "Waiting" "Done"} (get % "lane")) items)]
      (when (or (not truncated?) after-blocked?)
        (count (into #{} (comp (filter #(and (= "Blocked" (get % "lane")) (= "boxp" (get % "assignee"))))
                               (map #(get % "id")))
                     items))))))

(defn faces
  "1 周の便りの面（§7.9.4）: 札 20 秒、返事待ちを数えられた時は続けて返事待ちの面 6 秒。"
  [reply-count]
  (cond-> [{:kind :card :sec (:card-sec layout)}]
    reply-count (conj {:kind :reply :count reply-count :sec (:reply-sec layout)})))

;; ---------- 面の時刻表 ----------

(defn news-deadline
  "§7.5: 便りの 1 周が終わっていなければならない時刻（秒）= 差し替え swap-sec − 端末が「接続中」に変わり始める最大 lead-max 秒前。clock-sec は超えない。"
  [clock-sec swap-sec lead-max]
  (min clock-sec (- swap-sec lead-max)))

(defn schedule
  "便りの面の秒数の並び → 時計区間（clock-sec 秒）の面の割り付け [{:at 秒 :dur 秒 :face :quota|:telop :idx}]。
  §7.5・§7.9.4: 0 秒から便りの 1 周（面 0..n-1 を間を空けずに続けて）→ 残り枠 10 秒 を繰り返す。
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

;; ---------- 札の面・返事待ちの面の重ね絵（§7.9.3） ----------

(defn- line [y fs fill s]
  (str "<text x=\"240\" y=\"" y "\" font-family=\"BIZ UDPGothic\" font-weight=\"700\" font-size=\"" fs "\" fill=\"" fill "\">" (v/esc s) "</text>"))

(defn name-fs
  "名前の大きさ: 11 字ぶん以内は 24px、超えれば 20px。"
  [name]
  (if (<= (card-width name) (:name-wide layout)) (:name-fs layout) (:name-fs-small layout)))

(defn card-svg
  "d = {:date :clock :line1 :grey :card {:kind :name :what :note?}}。静止の札（流れる文字は無い）。"
  [d]
  (let [{:keys [line1-y line1-fs name-y what-y what-fs note-y note-fs]} layout
        {:keys [name what note]} (:card d)]
    (str (v/frame d)
         "<g text-anchor=\"middle\" filter=\"url(#sh)\">"
         (line line1-y line1-fs (if (:grey d) "#c9c2dc" "#f6d98f") (:line1 d))
         (line name-y (name-fs name) "#fff" name)
         (line what-y what-fs "#fff" what)
         (when note (line note-y note-fs "#c9c2dc" note))
         "</g></svg>")))

(defn reply-svg
  "d = {:date :clock :count}。返事待ちは件数だけの別の面。"
  [d]
  (let [{:keys [reply-y reply-fs count-y count-fs none-fs]} layout
        n (:count d)]
    (str (v/frame d)
         "<g text-anchor=\"middle\" filter=\"url(#sh)\">"
         (line reply-y reply-fs "#fff" "ご主人さまの返事待ち")
         (if (pos? n) (line count-y count-fs "#f6d98f" (str n "件")) (line count-y none-fs "#fff" "ありません"))
         "</g></svg>")))
