(ns crystal701.telop
  "BOXP-944: コハコの便り（近況テロップ）。仕様は vault crystal701-clock-spec §7。副作用なし。
  話題の紙・Hydrogen の出力の検査・書くかの判断（plan）・交互をするかの判断（mode）・面の時刻表・便りの面の重ね絵。"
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

;; ---------- 話題の紙（§7.2、TD-01） ----------

(defn- zdt [sec] (.atZone (Instant/ofEpochSecond sec) v/zone))
(defn jst-hour [sec] (.getHour (zdt sec)))

(def topic-window "話題にするメモの新しさ（秒）" 7200)
(def ^:private max-topics 5)
(def ^:private lane-label {"Done" "完了" "In Progress" "進行中" "Waiting" "待ち" "Ready" "次の予定"})

(def ^:private file-ext #"(?i).*\.(md|edn|clj|bb|sh|yaml|yml|json|ts|js|py|tf)$")

(defn- secret-token?
  "英数の並び 1 つを消すか（URL・パス・リポジトリ名・メール・票番号・#番号・ファイル名・コミット・run 番号や 20261203 のような 4 桁以上の連番）。16:00 のような短い時刻は秘密ではなく、出力側で数字を全部禁止する（spec §7.4）。"
  [tok]
  (or (re-find #"[/@]" tok)
      (re-find #"(?i)BOXP-\d" tok)
      (re-matches #"#\d+.*" tok)
      (re-matches file-ext tok)
      (re-matches #"[0-9a-f]{7,}" tok)
      (re-find #"\d{4,}" tok)))

(defn topic-text
  "投影の progress（最新メモの抜粋）→ 紙に載せる文か nil。"
  [progress]
  (let [s (str/trim (str progress))
        body (cond
               (str/starts-with? s "[kohako-event]") (second (re-find #"summary=(.*)" s))
               (str/includes? s "進展=") (second (re-find #"進展=([^;；]*)" s))
               ;; 作業途中の自由なメモ・移行記録は確認済みの進展ではないので渡さない。
               :else nil)]
    (when body
      (let [t (-> body
                  (str/replace #"[A-Za-z0-9._:/@#~+\-]+" #(if (secret-token? %) "" %))
                  (str/replace "…" "")
                  (str/replace #"\s+" " ")
                  str/trim)
            t (subs t 0 (min 80 (count t)))]
        (when (>= (count t) 6) t)))))

(defn- epoch [s] (try (.getEpochSecond (Instant/parse s)) (catch Exception _ nil)))

(defn- writer-ok? [src]
  (and (string? src) (or (= src "kohako-event") (re-find #"^(claude-|codex|fable)" src))))

(defn board-ok? [data]
  (and (map? data) (= "kohako-board/v1" (get data "schema")) (sequential? (get data "items"))))

(defn candidates
  "投影 → 話題の候補 [{:key [id 時刻] :line}]（新しい順、同じ文は 1 つ）。"
  [data now]
  (->> (get data "items")
       (keep (fn [it]
               (let [id (get it "id") at (some-> (get it "latestNoteAt") str epoch) lane (lane-label (get it "lane"))]
                 (when (and (map? it) lane (string? id) (re-matches #"BOXP-\d+" id)
                            (writer-ok? (get it "latestNoteSource"))
                            at (< (- now topic-window) at) (<= at (+ now 300)))
                   (when-let [t (topic-text (get it "progress"))]
                     {:key [id at] :at at :text t :line (str "- " lane "（" (.getHour (zdt at)) "時" (.getMinute (zdt at)) "分）: " t)})))))
       (sort-by :at >)
       (reduce (fn [acc c] (if (some #(= (:text %) (:text c)) acc) acc (conj acc c))) [])
       (mapv #(select-keys % [:key :line]))))

(defn new-topics [cands seen]
  (vec (take max-topics (remove #(contains? (set seen) (:key %)) cands))))

(defn prune-seen [seen now]
  (into #{} (filter (fn [[_ at]] (< (- now topic-window) at))) seen))

;; ---------- 観測の紙（§7.2a、CD-01） ----------

(defn- count-ok? [n] (and (integer? n) (<= 0 n 9999)))

(def ^:private run-keys #{:succeeded :blocked :waiting :other})

(defn- runs-ok? [m] (and (map? m) (every? run-keys (keys m)) (every? count-ok? (vals m))))

(defn- total [m] (reduce + 0 (vals m)))

(defn- langfuse-line [{:keys [ended-1h ended-prev-1h longest-min] :as lf}]
  (when (and (map? lf) (every? #{:ended-1h :ended-prev-1h :longest-min} (keys lf))
             (runs-ok? ended-1h) (runs-ok? ended-prev-1h) (or (nil? longest-min) (count-ok? longest-min)))
    (let [a (total ended-1h) b (total ended-prev-1h)
          parts (keep (fn [[k label]] (let [n (get ended-1h k 0)] (when (pos? n) (str label n "回"))))
                      [[:succeeded "仕上がり"] [:blocked "ご主人さまへの確認に回った"] [:waiting "時間待ち"]])]
      (when (or (pos? a) (pos? b))
        (str "- 観測（Langfuse・直近1時間）: "
             (if (pos? a) (str "作業の回が" a "回終わった") "作業の回は終わっていない")
             "（その前の1時間は" b "回）。"
             (when (seq parts) (str (str/join "、" parts) "。"))
             (when (and (pos? a) longest-min (pos? longest-min)) (str "いちばん長い回は" longest-min "分。")))))))

(defn- grafana-line [g]
  (when (and (map? g) (seq g) (every? #{:reach-7d :reach-28d} (keys g))
             (every? #(and (integer? %) (<= 0 % 100)) (vals g)))
    (str "- 観測（Grafana）: 作業が結果までたどり着いた割合は"
         (str/join "、" (keep (fn [[k label]] (when-let [v (get g k)] (str label v "%"))) [[:reach-7d "直近7日で"] [:reach-28d "直近28日で"]]))
         "。")))

(defn obs-lines
  "中継が渡した観測（{:langfuse … :grafana …}）→ 紙の観測の行。形が違う部分は捨てる。"
  [obs]
  (if (map? obs)
    (vec (keep identity [(langfuse-line (:langfuse obs)) (grafana-line (:grafana obs))]))
    []))

(defn numbers-in
  "紙の行に出てくる半角数字の並びの組。"
  [lines]
  (into #{} (mapcat #(re-seq #"\d+" %)) lines))

(defn gemini-state
  "Hydrogen の枠。:out・:near・:ok・:unknown。"
  [quota]
  (let [ws (keep (or quota {}) ["gemini_5h" "gemini_7d"])]
    (cond
      (some #(#{:exhausted} (:state %)) ws) :out
      (some #(#{:near_limit} (:state %)) ws) :near
      (some #(#{:ok} (:state %)) ws) :ok
      :else :unknown)))

(defn prompt [lines & [facts]]
  (str "あなたはコハコです。部屋の丸い時計の下に流す短い「コハコ通信」を書きます。\n"
       "ツールは使わず、ファイルを読んだり書いたりせず、次の「最近の進展」と「観測」だけを使って、決まった 3 行だけを出力してください。\n\n"
       "最近の進展（ご主人さまの作業を手伝う Opus・Fable・Codex たちが確かめて記録したもの。完了・進行中・待ち・次の予定は票の状態）:\n"
       (str/join "\n" lines) "\n\n"
       (when (seq facts)
         (str "観測（Langfuse・Grafana から集計した数。進展の話題を補う比較として、必要な時だけ使う）:\n" (str/join "\n" facts) "\n\n"))
       "書くこと: この中から、いちばん伝えたい話題を 1 つ（関係が深ければ 2 つ）選び、短いニュースにします。\n"
       "出力の形（この 3 行だけ）:\n見出し: （全角14字以内、体言止め）\n1: （何が・いつ・どう変わったか。1文、全角30字以内）\n"
       "2: （観測の比較で裏付けるか、コハコがなぜ気になるか。1文、全角30字以内）\n\n"
       "決まり:\n"
       "- 進展に書かれていないことを足さない。うまくいったと書かれていなければ、うまくいったと言わない。\n"
       "- 数字は上の進展と観測に出てくる数だけを、半角で書く。観測の数は進展を補う比較として一つか二つまで。数を並べるだけの文にしない。\n"
       "- 英字は Opus・Fable・Codex の名前だけ。専門用語や英語はやさしい日本語に言い換える。\n"
       "- 票の番号・題名・リポジトリ名・人名・URL を書かない。\n"
       "- 残り枠・返事待ちには触れない。\n"
       "- どの文にも主語を入れ、「それ」「また」など前の文に頼る言葉を使わない。\n"
       "- 「◯時のコハコ通信です」の時報、絵文字、% 以外の記号は書かない。\n"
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
(def ^:private ok-char #"[々぀-ゟ゠-ヿ一-鿿A-Za-z0-9。、！？「」（）ー・…〜%％ 　]")

(defn check
  "Hydrogen の出力 → {:ok true :head :items} か {:ok false :reason}。"
  ([text] (check text #{}))
  ([text allowed]
  (let [p (parse-output text)
        texts (when p (cons (:head p) (:lines p)))
        fail (fn [r] {:ok false :reason r})]
    (cond
      (nil? p) (fail :format)
      (some #(some (complement names) (re-seq #"[A-Za-z]+" %)) texts) (fail :letters)
      (some #(or (re-find #"[０-９]" %) (some (complement (set allowed)) (re-seq #"\d+" %))) texts) (fail :numbers)
      (some #(str/includes? % "返事待ち") texts) (fail :reply-word)
      (some #(str/includes? % "残り枠") texts) (fail :quota-word)
      (some #(some (fn [c] (not (re-matches ok-char (str c)))) %) texts) (fail :chars)
      (not (<= 1 (width (:head p)) 14)) (fail :head)
      :else (let [parts (map split-sentence (:lines p))]
              (cond
                (some nil? parts) (fail :too-long)
                (> (count (apply concat parts)) 4) (fail :too-many)
                :else {:ok true :head (:head p) :items (vec (apply concat parts))}))))))

;; ---------- 書くかの判断（§7.3） ----------

(defn slot-of
  "便りの時刻 = いちばん近い毎時 0 分。"
  [now]
  (* 3600 (Math/round (/ now 3600.0))))

(def fresh-sec 5400)
(def keep-sec 10800)
(def pending-sec 1200)

(defn plan
  "{:now :board-raw :gemini :current} → {:action :night|:no-board|:gemini-guard|:no-news|:write, :store?, :pending?, :prompt?}"
  [{:keys [now board-raw gemini current obs writer]}]
  (let [slot (slot-of now)
        seen (prune-seen (or (:seen current) #{}) now)]
    (cond
      (not (<= 7 (jst-hour slot) 23)) {:action :night}
      (not (board-ok? board-raw)) {:action :no-board}
      ;; §7.7.1: 書き手が家の会話の Sol（--writer sol）なら Gemini の窓は見ない。
      (and (not= :sol writer) (#{:out :near} gemini)) {:action :gemini-guard :store {:status :failed :reason :gemini-guard :at now :seen seen}}
      :else
      (let [ts (new-topics (candidates board-raw now) seen)]
        (if (empty? ts)
          (cond-> {:action :no-news}
            (= :ok (:status current)) (assoc :store (assoc current :checked now)))
          (let [lines (mapv :line ts) facts (obs-lines obs)]
            {:action :write
             :pending {:slot slot :created now :topics lines :facts facts :seen-before seen :seen (into seen (map :key) ts)}
             :prompt (prompt lines facts)}))))))

(defn accept
  "{:pending :text :now :current} → 保存する current。"
  [{:keys [pending text now current]}]
  (if (or (nil? pending) (> (- now (:created pending)) pending-sec))
    {:status :failed :reason :no-pending :at now :seen (or (:seen current) #{})}
    (let [r (check text (numbers-in (concat (:topics pending) (:facts pending))))]
      (if (:ok r)
        {:status :ok :slot (:slot pending) :created (:created pending) :at now
         :head (:head r) :items (:items r) :seen (:seen pending)}
        {:status :failed :reason (:reason r) :at now :seen (:seen-before pending)}))))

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
