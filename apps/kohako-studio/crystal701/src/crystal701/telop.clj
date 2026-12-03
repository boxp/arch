(ns crystal701.telop
  "BOXP-944: コハコの便り（近況テロップ）。仕様は vault crystal701-clock-spec §7。副作用なし。
  事実の紙・Hydrogen の出力の検査・書くかの判断（plan）・交互をするかの判断（mode）・面の時刻表・便りの面の重ね絵。"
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

;; ---------- 事実の紙（§7.2） ----------

(defn- zdt [sec] (.atZone (Instant/ofEpochSecond sec) v/zone))
(defn- wday [sec] (v/wdays (dec (.getValue (.getDayOfWeek (zdt sec))))))
(defn jst-hour [sec] (.getHour (zdt sec)))

(defn- quota-label [quota windows]
  (if (nil? quota)
    "不明"
    (let [{:keys [q remain]} (v/runner-quota quota windows)]
      (case q
        :out (if-let [r (some #(when (= :exhausted (:state %)) (:reset %)) (keep quota windows))]
               (str "枠切れ（" (wday (long r)) "曜" (jst-hour (long r)) "時ごろ回復）")
               "枠切れ")
        :near "上限間近"
        :ok (str "残りおよそ" (-> (/ remain 10.0) Math/round long (max 1) (min 10)) "割")
        "不明"))))

(defn facts
  "quota = view/parse-quota の結果か nil、board = view/parse-board の結果か nil、slot = 便りの時刻（秒）。"
  [{:keys [quota board slot]}]
  (let [rows (for [{:keys [label agents windows]} v/runners
                   :let [n (when board (reduce + 0 (map #(get board % 0) agents)))]]
               {:name label
                :work (cond (nil? n) "不明" (pos? n) (str "作業中 " n "件") :else "待機")
                :quota (quota-label quota windows)
                :n n
                :q (when quota (:q (v/runner-quota quota windows)))})]
    {:time (str (jst-hour slot) "時・" (wday slot) "曜")
     :runners (mapv #(select-keys % [:name :work :quota]) rows)
     :sig {:out (when quota (into #{} (comp (filter #(= :out (:q %))) (map :name)) rows))
           :near (when quota (into #{} (comp (filter #(= :near (:q %))) (map :name)) rows))
           :idle (when board (every? #(zero? (:n %)) rows))}}))

(defn gemini-state
  "Hydrogen の枠。:out・:near・:ok・:unknown。"
  [quota]
  (let [ws (keep (or quota {}) ["gemini_5h" "gemini_7d"])]
    (cond
      (some #(#{:exhausted} (:state %)) ws) :out
      (some #(#{:near_limit} (:state %)) ws) :near
      (some #(#{:ok} (:state %)) ws) :ok
      :else :unknown)))

(defn fact-text [f]
  (str/join "\n" (cons (str "時刻: " (:time f))
                       (for [{:keys [name work quota]} (:runners f)] (str name ": " work "、" quota)))))

(defn prompt [f]
  (str "あなたはコハコです。部屋の丸い時計の下に流す短い「コハコ通信」を書きます。\n"
       "ツールは使わず、ファイルを読んだり書いたりせず、次の「事実」だけを使って、決まった 3 行だけを出力してください。\n\n"
       "事実（Opus・Fable・Codex は作業を手伝う 3 人の名前。残り枠は利用枠の残り）:\n" (fact-text f) "\n\n"
       "出力の形（この 3 行だけ）:\n見出し: （全角14字以内、体言止め）\n1: （1文、全角30字以内）\n2: （1文、全角30字以内）\n\n"
       "決まり:\n"
       "- どの文にも主語を入れ、「それ」「また」など前の文に頼る言葉を使わない。\n"
       "- 事実に無い数字や推測を書かない。残り枠は「およそ2割」のように言い、細かい数字を作らない。「不明」のものは「確認できていません」と言い、0 と言わない。\n"
       "- 票の番号・題名・作業の中身・リポジトリ名・人名・URL を書かない。返事待ちには触れない。\n"
       "- 「◯時のコハコ通信です」の時報は書かない。絵文字・英語を使わない（名前の Opus・Fable・Codex はそのまま）。\n"
       "- 落ち着いた、やさしい口調で。\n"))

;; ---------- 出力の検査（§7.4） ----------

(defn- clean [s]
  (-> s str/trim (str/replace #"^\*\*|\*\*$" "") (str/replace #"^「(.*)」$" "$1") str/trim))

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
(def ^:private ok-char #"[々぀-ゟ゠-ヿ一-鿿A-Za-z0-9０-９。、！？「」（）ー・…〜％%: 　]")

(defn- half-digits [s]
  (apply str (map #(if (<= 0xFF10 (int %) 0xFF19) (char (- (int %) 0xFEE0)) %) s)))

(defn check
  "Hydrogen の出力 → {:ok true :head :items} か {:ok false :reason}。f は事実の紙。"
  [text f]
  (let [p (parse-output text)
        texts (when p (cons (:head p) (:lines p)))
        allowed (set (re-seq #"\d+" (fact-text f)))
        fail (fn [r] {:ok false :reason r})]
    (cond
      (nil? p) (fail :format)
      (some #(some (complement names) (re-seq #"[A-Za-z]+" %)) texts) (fail :letters)
      (some #(str/includes? % "返事待ち") texts) (fail :reply-word)
      (some #(some (complement allowed) (re-seq #"\d+" (half-digits %))) texts) (fail :numbers)
      (some #(some (fn [c] (not (re-matches ok-char (str c)))) %) texts) (fail :chars)
      (not (<= 1 (width (:head p)) 14)) (fail :head)
      :else (let [parts (map split-sentence (:lines p))]
              (cond
                (some nil? parts) (fail :too-long)
                (> (count (apply concat parts)) 4) (fail :too-many)
                :else {:ok true :head (:head p) :items (vec (apply concat parts))})))))

;; ---------- 書くかの判断（§7.3） ----------

(defn slot-of
  "便りの時刻 = いちばん近い毎時 0 分。"
  [now]
  (* 3600 (Math/round (/ now 3600.0))))

(def fresh-sec 5400)
(def keep-sec 10800)
(def pending-sec 1200)

(defn- no-facts? [sig] (every? nil? (vals sig)))

(defn plan
  "{:now :facts :gemini :current} → {:action :night|:no-facts|:gemini-guard|:unchanged|:write, :store?, :pending?, :prompt?}"
  [{:keys [now facts gemini current]}]
  (let [slot (slot-of now)
        body (dissoc facts :time)]
    (cond
      (not (<= 7 (jst-hour slot) 23)) {:action :night}
      (no-facts? (:sig facts)) {:action :no-facts :store {:status :failed :reason :no-facts :at now}}
      (#{:out :near} gemini) {:action :gemini-guard :store {:status :failed :reason :gemini-guard :at now}}
      (and (= :ok (:status current)) (= (:facts current) body) (<= (- now (:created current)) keep-sec))
      {:action :unchanged :store (assoc current :checked now)}
      :else {:action :write :pending {:slot slot :created now :facts facts} :prompt (prompt facts)})))

(defn accept
  "{:pending :text :now} → 保存する current。"
  [{:keys [pending text now]}]
  (if (or (nil? pending) (> (- now (:created pending)) pending-sec))
    {:status :failed :reason :no-pending :at now}
    (let [r (check text (:facts pending))]
      (if (:ok r)
        {:status :ok :slot (:slot pending) :created (:created pending) :at now
         :facts (dissoc (:facts pending) :time) :head (:head r) :items (:items r)}
        {:status :failed :reason (:reason r) :at now}))))

;; ---------- 交互をするか（§7.5） ----------

(defn- sig-changed? [old now]
  (some (fn [k] (let [a (get old k) b (get now k)] (and (some? a) (some? b) (not= a b)))) [:out :near :idle]))

(defn mode
  "{:current :sig（いまの変化の印）:t0} → nil（交互しない）か {:label :grey :head :items}。"
  [{:keys [current sig t0]}]
  (when (and (<= 7 (jst-hour t0) 23)
             (= :ok (:status current))
             (>= t0 (:slot current))
             (not (no-facts? sig))
             (not (sig-changed? (get-in current [:facts :sig]) sig)))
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

(defn schedule
  "流すものの面の秒数の並び → 時計区間（clock-sec 秒）の面の割り付け [{:at 秒 :dur 秒 :face :quota|:telop :idx}]。
  残り枠の面から始め、残り枠 → 文 i → 残り枠 → 文 i+1 … を繰り返す。"
  [secs clock-sec]
  (let [q (:quota-sec layout)
        faces (cycle (mapcat (fn [i s] [[:quota nil q] [:telop i s]]) (range) secs))]
    (loop [at 0 [[face idx d] & more] faces acc []]
      (if (>= at clock-sec)
        acc
        (recur (+ at d) more (conj acc {:at at :dur (min d (- clock-sec at)) :face face :idx idx}))))))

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
