(ns crystal701.telop
  "BOXP-944: コハコの便り。仕様は vault crystal701-clock-spec §7（BOXP-1082 §7.11 で、本文の要約をめくる表示・棚・関心の語で絞る候補にした）。副作用なし。
  候補（§7.11.3）・材料（§7.11.5）・Sol の返事の検査（§7.11.6）・棚（§7.11.7）・めくりの面と時刻表（§7.11.8）。"
  (:require [clojure.set :as set]
            [clojure.string :as str]
            [crystal701.interest :as interest]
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
  "字ぶん（1/100 字ぶんの整数）。ASCII は adv（表に無い字は 100）、「」：・（）は 50、ほかは 100。"
  [s]
  (reduce + 0 (map #(cond (< (int %) 128) (get adv % 100) (half %) 50 :else 100) (str s))))

;; ---------- 面の配置（§7.11.8） ----------

(def safe-r 165)

(def layout
  "めくりの面の配置（spec §7.11.8）。"
  {:head-y 291 :head-fs 13 :name-y 314 :name-fs 18 :body-fs 16 :body-ys [338 359 380] :name-max 1300})

(defn cap-px
  "基線 y・字の大きさ fs の行に入る幅（px）。外接矩形の下の隅が r ≤ 165。"
  [y fs]
  (let [dy (- (+ y (* 0.25 fs)) 240)] (* 2 (Math/sqrt (max 0 (- (* safe-r safe-r) (* dy dy)))))))

(defn px [s fs] (* fs (/ (card-width s) 100.0)))

(def body-caps (mapv #(cap-px % (:body-fs layout)) (:body-ys layout)))

(def ^:private no-head (set "、。，．・：；？！）」』】ーゝゞ々ぁぃぅぇぉっゃゅょゎァィゥェォッャュョヮヵヶ"))
(def ^:private no-tail (set "（「『【"))
(defn- ascii? [c] (and (< (int c) 128) (not= c \space)))
(defn- kind-of [c]
  (let [i (int c)]
    (cond (<= 0x3040 i 0x309f) :hira (<= 0x30a0 i 0x30ff) :kata (< i 128) :ascii (#{\、 \。} c) :punct :else :kanji)))
(defn- boundary?
  "文節の切れ目らしい所: 読点の後ろ、または ひらがな の後ろに 漢字・カタカナ・英数字 が来る所。"
  [a b] (or (= a \、) (and (= :hira (kind-of a)) (#{:kanji :kata :ascii} (kind-of b)))))

(defn- wrap0
  "s を行ごとの幅 caps（px）に詰める。[行 優先でない切れ目の数]、入らなければ nil。"
  [s fs caps]
  (loop [cs (seq s) lines [] cur "" caps caps bad 0]
    (cond
      (empty? cs) (when (seq caps) [(conj lines cur) bad])
      (empty? caps) nil
      :else
      (let [c (first cs) nxt (str cur c)]
        (if (<= (px nxt fs) (first caps))
          (recur (rest cs) lines nxt caps bad)
          (let [ok? (fn [i] (let [a (nth nxt (dec i)) b (nth nxt i)]
                              (not (or (no-head b) (no-tail a) (and (ascii? a) (ascii? b))))))
                i0 (first (filter ok? (range (count cur) 0 -1)))
                i1 (first (filter #(and (ok? %) (boundary? (nth nxt (dec %)) (nth nxt %)))
                                  (range (count cur) (max 0 (- (count cur) 7)) -1)))
                i (or i1 i0)]
            (when i
              (recur (concat (drop i nxt) (rest cs)) (conj lines (str/trim (subs nxt 0 i))) "" (rest caps) (if i1 bad (inc bad))))))))))

(defn wrap
  "§7.11.8 の行の切り方。行の数が最少 → 優先でない切れ目が最少 → いちばん短い行がいちばん長い、の順で選ぶ。入らなければ nil。"
  ([s] (wrap s (:body-fs layout) body-caps))
  ([s fs caps]
   (let [cands (keep (fn [f] (wrap0 s fs (map #(* f %) caps))) [1.0 0.95 0.9 0.85 0.8 0.75 0.7])]
     (when (seq cands)
       (let [n (apply min (map (comp count first) cands))
             c (filter #(= n (count (first %))) cands)
             b (apply min (map second c))]
         (first (apply max-key (fn [[ls _]] (apply min (map #(px % fs) ls))) (reverse (filter #(= b (second %)) c)))))))))

(def head-max
  "1 行目に入る幅（1/100 字ぶん）。"
  (long (/ (* 100 (cap-px (:head-y layout) (:head-fs layout))) (:head-fs layout))))

;; ---------- 外のニュースの候補（§7.8.2・§7.11.2・§7.11.3） ----------

(defn- zdt [sec] (.atZone (Instant/ofEpochSecond sec) v/zone))
(defn jst-hour [sec] (.getHour (zdt sec)))

(def feeds
  "中継が取るフィード（§7.8.1・§7.11.2 の表）。:host が :any の id は、記事 URL のホストを出典にする。
  :name は Sol に渡す紙の表示名、:label は札の 1 行目の表示名。"
  {"publickey" {:name "パブリッキー" :label "Publickey" :host "www.publickey1.jp"}
   "itmedia" {:name "アイティメディア" :label "ITmedia" :host "www.itmedia.co.jp"}
   "gigazine" {:name "ギガジン" :label "GIGAZINE" :host "gigazine.net"}
   "4gamer" {:name "フォーゲーマー" :label "4Gamer" :host "www.4gamer.net"}
   "gihyo" {:name "技術評論社" :label "gihyo.jp" :host "gihyo.jp"}
   "zenn" {:name "Zenn" :label "Zenn" :host "zenn.dev"}
   "hatena" {:host :any}})

(def news-window "記事の新しさ（秒、§7.11.3）" (* 48 3600))
(def seen-window "覚えている組・最近の便りを保つ長さ（秒）" (* 72 3600))
(def ^:private max-news 12)
(def ^:private max-recent 8)
(def ^:private per-source {:default 4 "4gamer" 2})
(def ^:private label-max 1200)

(defn host-of [link]
  (try (let [u (java.net.URI. link)] (when (= "https" (.getScheme u)) (some-> (.getHost u) str/lower-case))) (catch Exception _ nil)))

(defn- clean-text [s n]
  (let [t (-> (str s)
              (str/replace #"[\u0000-\u001f\u007f-\u009f    ]" " ")
              (str/replace #"\s+" " ")
              str/trim)]
    (when (seq t) (subs t 0 (min n (count t))))))

(defn- clean-title [s] (clean-text s 100))

(defn date-label [sec] (let [z (zdt sec)] (str (.getMonthValue z) "月" (.getDayOfMonth z) "日")))

(defn source-label
  "出典の表示名（§7.11.2）。決まらない・長すぎるなら nil（その記事は捨てる）。"
  [feed link]
  (let [f (get feeds feed) h (host-of link)]
    (cond
      (or (nil? f) (nil? h)) nil
      (string? (:host f)) (when (= (:host f) h) (:label f))
      :else (let [l (str/replace h #"^www\." "")]
              (when (and (not (re-find #"(^|\.)hatena\.ne\.jp$" h))
                         (re-matches #"[a-z0-9.-]+" l)
                         (<= (card-width l) label-max))
                l)))))

(defn- word-hit? [text w]
  (if (re-find #"[A-Za-z]" w)
    (boolean (re-find (re-pattern (str "(?i)" (when (re-find #"^[A-Za-z]" w) "(?<![A-Za-z])") (java.util.regex.Pattern/quote w) (when (re-find #"[A-Za-z]$" w) "(?![A-Za-z])"))) text))
    (str/includes? text w)))

(defn hits [text words] (into #{} (filter #(word-hit? (str text) %)) words))

(defn blocked? [title excerpt] (boolean (seq (hits (str title " " excerpt) interest/blocked))))

(defn score
  "§7.11.3 の点数。関心の語が 1 つも無ければ nil（候補にしない）。"
  [{:keys [title excerpt at bookmarks]} now]
  (let [th (hits title interest/wanted)
        eh (remove th (hits excerpt interest/wanted))
        tc (min 3 (count th))
        ec (min (- 3 tc) (count eh))
        age (- now at)]
    (when (pos? (+ tc ec))
      (+ (* 2 tc) ec
         (cond (<= age (* 12 3600)) 2 (<= age (* 24 3600)) 1 :else 0)
         (let [b (if (integer? bookmarks) bookmarks 0)] (cond (>= b 200) 2 (>= b 50) 1 :else 0))))))

(defn story-tokens
  "§7.11.3 の同じ話の判定に使う並び: 末尾の［…］を除き、英字 3 字以上・カタカナ 3 字以上・漢字 2 字以上。"
  [title]
  (let [t (str/replace (str title) #"(?:\s*[［\[][^］\]]*[］\]])+\s*$" "")]
    (into #{} (concat (map str/lower-case (re-seq #"[A-Za-z]{3,}" t))
                      (re-seq #"[ァ-ヺー]{3,}" t)
                      (re-seq #"[一-鿿々]{2,}" t)))))

(defn same-story? [a b]
  (>= (count (set/intersection (story-tokens a) (story-tokens b))) 3))

(defn news-candidates
  "中継の記事の並び → 候補 [{:n :feed :title :link :at :excerpt :label :score :line}]（§7.11.3）。
  avoid は同じ話を避ける題（棚と最近の便り）。"
  [news now seen & [avoid]]
  (let [seen-links (into #{} (map first) seen)
        ok (keep (fn [a]
                   (when (map? a)
                     (let [{:keys [feed link at]} a
                           title (clean-title (:title a))
                           excerpt (or (clean-text (:excerpt a) 600) "")
                           label (when (string? link) (source-label feed link))]
                       (when (and label (integer? at) (< (- now news-window) at) (<= at (+ now 600))
                                  title (not (contains? seen-links link))
                                  (not (blocked? title excerpt))
                                  (not-any? #(same-story? title %) avoid))
                         (when-let [s (score (assoc a :title title :excerpt excerpt) now)]
                           {:feed feed :title title :link link :at at :excerpt excerpt :label label :score s})))))
                 (when (sequential? news) news))
        ranked (sort-by (juxt (comp - :score) (comp - :at)) ok)
        picked (reduce (fn [acc c]
                         (let [k (str/replace (:title c) #"\s" "")
                               cap (get per-source (:feed c) (:default per-source))]
                           (if (or (some #(or (= (:link %) (:link c)) (= k (str/replace (:title %) #"\s" ""))
                                              (same-story? (:title %) (:title c)))
                                         acc)
                                   (>= (count (filter #(= (:feed c) (:feed %)) acc)) cap))
                             acc
                             (conj acc c))))
                       [] ranked)]
    (vec (map-indexed (fn [i c]
                        (let [n (inc i)]
                          (assoc c :n n :line (str n ". " (or (get-in feeds [(:feed c) :name]) (:label c)) "・" (date-label (:at c)) ": " (:title c)))))
                      (take max-news picked)))))

(defn prune-seen [seen now]
  (into #{} (filter (fn [[_ at]] (and (integer? at) (< (- now seen-window) at)))) seen))

(defn prune-recent [recent now]
  (vec (take max-recent (sort-by :at > (filter #(and (map? %) (string? (:head %)) (integer? (:at %)) (< (- now seen-window) (:at %))) recent)))))

;; ---------- 棚（§7.11.7） ----------

(def shelf-sec "便りを出す長さ（S から）" (* 6 3600))
(def ^:private shelf-max 3)

(defn entry?
  "棚の便りの形。"
  [{:keys [slot kind name pages feed label item-at]}]
  (and (integer? slot) (string? kind) (string? name) (string? label) (integer? item-at) (contains? feeds feed)
       (vector? pages) (<= 1 (count pages) 5) (every? string? pages)))

(defn live-shelf
  "t に出せる便り（S ≤ t < S + 6 時間、形の合うもの）を、棚の順（新しい順）で。"
  [shelf t]
  (vec (filter #(and (entry? %) (<= (:slot %) t) (< t (+ (:slot %) shelf-sec))) (when (sequential? shelf) shelf))))

(defn- kept-shelf
  "記録に残す棚（6 時間を過ぎたもの・形の合わないものを除く。S が先のものは残す）。"
  [shelf now]
  (vec (filter #(and (entry? %) (< now (+ (:slot %) shelf-sec))) (when (sequential? shelf) shelf))))

;; ---------- 書くかの判断（§7.11.3） ----------

(defn slot-of
  "便りの時刻 = いちばん近い毎時 0 分。"
  [now]
  (* 3600 (Math/round (/ now 3600.0))))

(def pending-sec 1200)

(defn plan
  "{:now :news（中継の {:news [...]}）:current} → {:action :night|:no-news|:write, :pending?}"
  [{:keys [now news current]}]
  (let [slot (slot-of now)
        seen (prune-seen (or (:seen current) #{}) now)
        recent (prune-recent (:recent current) now)
        avoid (concat (keep :title (kept-shelf (:shelf current) now)) (keep :title recent))]
    (if-not (<= 7 (jst-hour slot) 23)
      {:action :night}
      (let [cs (news-candidates (when (map? news) (:news news)) now seen avoid)]
        (if (empty? cs)
          {:action :no-news}
          {:action :write
           :pending {:slot slot :created now :news cs :recent (mapv :head recent)
                     :seen-before seen :recent-before recent}})))))

(defn fetch-list
  "中継が本文を取りに行く URL（§7.11.1）。"
  [p]
  (mapv #(select-keys % [:n :link]) (get-in p [:pending :news])))

;; ---------- 材料（§7.11.5） ----------

(defn material-of
  "{:excerpt} と本文 → [:body|:excerpt|:title 材料の文字列]。"
  [c body]
  (let [b (clean-text body 1200) e (clean-text (:excerpt c) 400)]
    (cond (and b (>= (count (clean-text body 100000)) 200)) [:body b]
          (and e (>= (count (clean-text (:excerpt c) 100000)) 40)) [:excerpt e]
          :else [:title ""])))

(def max-pages {:body 5 :excerpt 3 :title 1})

(defn attach
  "pending と中継の {:slot :bodies [{:n :text}]} → {:pending 材料つき} か {:fail 理由}。"
  [pending in]
  (cond
    (or (nil? pending) (not (map? in)) (not= (:slot pending) (:slot in))) {:fail :paper-slot}
    :else
    (let [bodies (into {} (keep (fn [b] (when (and (map? b) (integer? (:n b)) (string? (:text b))) [(:n b) (:text b)])))
                       (when (sequential? (:bodies in)) (:bodies in)))]
      {:pending (update pending :news (fn [cs] (mapv (fn [c] (let [[basis m] (material-of c (bodies (:n c)))]
                                                               (assoc c :basis basis :material m)))
                                                     cs)))})))

(defn paper
  "BFF に送る紙（§7.11.5・§7.11.9）。"
  [pending]
  (when pending
    {:slot (:slot pending) :news (mapv :line (:news pending)) :material (mapv #(or (:material %) "") (:news pending))
     :recent (:recent pending)}))

;; ---------- 返事の検査（§7.11.6） ----------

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
  "項目の中身。前後の空白と ** を除き、続く空白を 1 つにする。"
  [s]
  (-> s str/trim (str/replace #"^\*\*|\*\*$" "") (str/replace #"[\s　]+" " ") str/trim))

(defn parse-output
  "{:kind :name :sentences [[番号 文] ...]} か nil（§7.11.6）。同じ項目は最後のもの。"
  [text]
  (let [kv (reduce (fn [m line]
                     (if-let [[_ k body] (re-matches #"\s*(?:[-*]\s*)?(?:\*\*)?(種類|名前|[1-5１-５])(?:\*\*)?\s*[:：.．]\s*(.*)" line)]
                       (assoc m (str/replace k #"[１-５]" #(str (- (int (first %)) (int \０)))) (field body))
                       m))
                   {} (str/split-lines (or text "")))
        sentences (vec (keep (fn [k] (when (seq (kv k)) [(parse-long k) (kv k)])) ["1" "2" "3" "4" "5"]))]
    (when (and (seq (kv "種類")) (seq (kv "名前")) (seq (kv "1")))
      {:kind (kv "種類") :name (kv "名前") :sentences sentences})))

(def ^:private names #{"Opus" "Fable" "Codex"})
(def ^:private ok-char #"[々぀-ゟ゠-ヿ一-鿿A-Za-z0-9。、！？「」（）ー・…〜%％ 　.+\-：:/]")

(defn- squeeze [s] (str/replace (str s) #"[\s　]" ""))

(defn- from-title?
  "名前の出どころ（§7.9.2）: 「」の中身は題にそのまま出てきて、かつ「」と空白を除いた名前が題と 2 文字以上続けて同じ並びを持つ。"
  [name title]
  (let [t (squeeze title)
        bare (str/replace (squeeze name) #"[「」]" "")]
    (and (every? #(str/includes? t (squeeze (second %))) (re-seq #"「([^」]*)」" name))
         (boolean (some #(str/includes? t (subs bare % (+ % 2))) (range (dec (count bare))))))))

(defn- word-check
  "英字・数字・語・文字の決まり。source は英字と数字を許す元の文。外れたら理由。"
  [s source z]
  (let [letters (disj (into names (re-seq #"[A-Za-z]+" source)) "BOXP")
        nums (into (hash-set (str (.getMonthValue z)) (str (.getDayOfMonth z))) (re-seq #"\d+" source))]
    (cond
      (some (complement letters) (re-seq #"[A-Za-z]+" s)) :letters
      (or (re-find #"[０-９]" s) (some (complement nums) (re-seq #"\d+" s))) :numbers
      (str/includes? s "返事待ち") :reply-word
      (str/includes? s "残り枠") :quota-word
      (some (fn [c] (not (re-matches ok-char (str c)))) s) :chars)))

(defn sentence-check
  "1 つの文の検査（§7.11.6 の表）。外れたら理由、合えば nil。"
  [s item]
  (let [source (str (:title item) " " (:material item))
        z (zdt (:at item))]
    (or (word-check s source z)
        (when (some #(not (str/includes? (squeeze source) (squeeze (second %)))) (re-seq #"「([^」]*)」" s)) :quote)
        (when (re-find #"^(記事は|わたしは|私は)" s) :opening)
        (when-not (and (re-find #"[。！？]$" s) (not (str/includes? (subs s 0 (dec (count s))) "。"))) :sentence)
        (when-not (wrap s) :long))))

(defn head-line
  "1 行目（§7.11.8）。k/n は 2 枚以上の時だけ。入らなければ何枚目を外す。それでも入らなければ nil。"
  [{:keys [kind label item-at]} k n]
  (let [base (str kind " ・ " label " " (date-label item-at))
        full (if (> n 1) (str base " ・ " k "/" n) base)]
    (cond (<= (card-width full) head-max) full
          (<= (card-width base) head-max) base)))

(defn check
  "Sol の返事と選んだ候補 → {:ok true :entry {...} :dropped [[番号 理由]...]} か {:ok false :reason}（§7.11.6）。"
  [text item]
  (let [p (parse-output text)
        z (zdt (:at item))
        fail (fn [r] {:ok false :reason r})]
    (cond
      (nil? p) (fail :format)
      (not (kinds (:kind p))) (fail :kind)
      (word-check (:name p) (str (:title item)) z) (fail (word-check (:name p) (str (:title item)) z))
      (> (card-width (:name p)) (:name-max layout)) (fail :name-long)
      (not (from-title? (:name p) (:title item))) (fail :name-source)
      :else
      (let [limit (get max-pages (:basis item) 1)
            judged (map (fn [[k s]] [k s (if (> k limit) :over (sentence-check s item))]) (:sentences p))
            first-bad (some (fn [[k _ r]] (when (and (= 1 k) r) r)) judged)
            pages (vec (keep (fn [[_ s r]] (when-not r s)) judged))
            entry {:kind (:kind p) :name (:name p) :pages pages :feed (:feed item) :label (:label item)
                   :item-at (:at item) :link (:link item) :title (:title item)}]
        (cond
          first-bad (fail first-bad)
          (nil? (head-line entry 1 1)) (fail :head-long)
          :else (cond-> {:ok true :entry entry}
                  (some #(nth % 2) judged) (assoc :dropped (vec (keep (fn [[k _ r]] (when r [k r])) judged)))))))))

;; ---------- 受け取り（§7.11.6・§7.11.7） ----------

(defn accept
  "{:pending :text :now :current} → 保存する current。棚は合格の時だけ変わる（なし・失敗では変えない）。"
  [{:keys [pending text now current]}]
  (let [shelf (kept-shelf (:shelf current) now)]
    (if (or (nil? pending) (> (- now (:created pending)) pending-sec))
      {:status :failed :reason :no-pending :at now :shelf shelf :seen (or (:seen current) #{}) :recent (or (:recent current) [])}
      (let [pick (parse-pick text)
            before {:shelf shelf :seen (:seen-before pending) :recent (:recent-before pending)}
            item (when (integer? pick) (some #(when (= pick (:n %)) %) (:news pending)))]
        (cond
          (= :none pick)
          (assoc before :status :no-fit :at now
                 :seen (into (:seen-before pending) (map (fn [c] [(:link c) now])) (:news pending)))

          (nil? item) (merge before {:status :failed :reason :pick :at now})

          :else
          (let [r (check text item)]
            (if (:ok r)
              (let [e (assoc (:entry r) :slot (:slot pending))]
                (cond-> {:status :ok :at now :slot (:slot pending)
                         :shelf (vec (take shelf-max (cons e (remove #(= (:link %) (:link e)) shelf))))
                         :seen (conj (:seen-before pending) [(:link item) now])
                         :recent (vec (take max-recent (cons {:head (:name e) :title (:title e) :at now} (:recent-before pending))))}
                  (:dropped r) (assoc :dropped (:dropped r))))
              (merge before {:status :failed :reason (:reason r) :at now}))))))))

(defn fail-store
  "telop-fail・telop-paper の失敗 → 保存する current（棚は変えない。書かせられなかった候補は覚えない）。"
  [{:keys [pending current now reason]}]
  {:status :failed :reason reason :at now
   :shelf (kept-shelf (:shelf current) now)
   :seen (or (:seen-before pending) (:seen current) #{})
   :recent (or (:recent-before pending) (:recent current) [])})

;; ---------- 出すか（§7.11.7）とめくり（§7.11.8） ----------

(defn mode
  "{:current :t0} → nil（時計だけ）か {:items [便り ...]}（新しい順）。夜は時計だけ。"
  [{:keys [current t0]}]
  (when (<= 7 (jst-hour t0) 23)
    (let [items (live-shelf (when (map? current) (:shelf current)) t0)]
      (when (seq items) {:items items}))))

(defn pages
  "出す便り → めくる面の並び [{:head :name :lines}]（新しい便りから、文の順に）。行に収まらない文・1 行目が入らない便りは飛ばす。"
  [tel]
  (vec (mapcat (fn [e]
                 (let [n (count (:pages e))]
                   (keep-indexed (fn [i s]
                                   (let [h (head-line e (inc i) n) ls (wrap s)]
                                     (when (and h ls) {:head h :name (:name e) :lines ls})))
                                 (:pages e))))
               (:items tel))))

(def flip-sec 8)

(defn flip-schedule
  "§7.11.8 の時刻表: T0 から clock-sec 秒、n 枚を 8 秒ずつめくる。替わるのは 8 秒ごとと分の変わり目だけ。
  [{:at 秒（時刻）:dur 秒 :page 何枚目（0 から）}]。"
  [t0 clock-sec n]
  (let [cuts (sort (distinct (concat (range 0 clock-sec flip-sec) (range 0 clock-sec 60))))
        segs (map (fn [a b] {:s a :dur (- b a) :page (mod (quot a flip-sec) n) :minute (quot a 60)})
                  cuts (concat (rest cuts) [clock-sec]))
        merged (reduce (fn [acc s]
                         (let [l (peek acc)]
                           (if (and l (= (:page l) (:page s)) (= (:minute l) (:minute s)))
                             (conj (pop acc) (update l :dur + (:dur s)))
                             (conj acc s))))
                       [] segs)]
    (mapv (fn [{:keys [s dur page]}] {:at (+ t0 s) :dur dur :page page}) merged)))

;; ---------- 面の重ね絵（§7.11.8） ----------

(defn- line [y fs fill s]
  (str "<text x=\"240\" y=\"" y "\" font-family=\"BIZ UDPGothic\" font-weight=\"700\" font-size=\"" fs "\" fill=\"" fill "\">" (v/esc s) "</text>"))

(defn page-svg
  "d = {:date :clock :page {:head :name :lines} :night}。上 2 行は便りのあいだ固定、下 3 行に 1 つの文。
  :night が真なら夜の色（spec §7.12.3。出す条件は変えない）。"
  [d]
  (let [{:keys [head-y head-fs name-y name-fs body-fs body-ys]} layout
        {:keys [head name lines]} (:page d)
        pal (v/palette d)]
    (str (v/frame (assoc d :band true))
         "<g text-anchor=\"middle\" filter=\"url(#sh)\">"
         (line head-y head-fs (:head pal) head)
         (line name-y name-fs (:name pal) name)
         (apply str (map (fn [y s] (line y body-fs (:body pal) s)) body-ys lines))
         "</g></svg>")))
