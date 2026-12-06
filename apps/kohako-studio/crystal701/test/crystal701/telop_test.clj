(ns crystal701.telop-test
  "期待値は vault の crystal701-clock-spec §7 の例の表から取る（実装から写さない）。"
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string :as str]
            [crystal701.telop :as t]
            [crystal701.view-test :as vt])
  (:import [java.time Instant]))

(defn jst [h m & [d]]
  (.toEpochSecond (java.time.ZonedDateTime/of 2026 12 (or d 3) h m 0 0 (java.time.ZoneId/of "Asia/Tokyo"))))

;; ---------- §7.8.2 外のニュースの候補（BOXP-1023） ----------

(def now (jst 19 0 4))
(def h 3600)

(defn- art [feed link at title] {:feed feed :link link :at at :title title})

(def pico (art "gigazine" "https://gigazine.net/news/20261204-pico/" (jst 18 47 4) "小型マイコン「Pico 3」が発売"))

(deftest news-candidates
  (testing "§7.8.2 の例: 出典と日付の確認"
    (is (= ["1. ギガジン・12月4日: 小型マイコン「Pico 3」が発売"] (map :line (t/news-candidates [pico] now #{}))))
    (is (= [] (t/news-candidates [(assoc pico :link "https://evil.example/x")] now #{})) "ホストが違う")
    (is (= [] (t/news-candidates [(art "publickey" "http://www.publickey1.jp/blog/x.html" (- now h) "題")] now #{})) "https でない")
    (is (= [] (t/news-candidates [(art "itmedia" "https://www.itmedia.co.jp/news/a/" (jst 6 0 3) "古い記事")] now #{})) "37 時間前")
    (is (= 1 (count (t/news-candidates [(art "itmedia" "https://www.itmedia.co.jp/news/a/" (+ (jst 6 0 3) 3601) "36 時間以内")] now #{}))))
    (is (= [] (t/news-candidates [(art "itmedia" "https://www.itmedia.co.jp/news/a/" (jst 19 20 4) "未来の記事")] now #{})) "20 分先")
    (is (= [] (t/news-candidates [(art "unknown" "https://gigazine.net/x" (- now h) "題")] now #{})) "表に無い")
    (is (= [] (t/news-candidates [(assoc pico :at "x") (assoc pico :link 3) (assoc pico :title "  ") nil "x"] now #{})) "形が違う"))
  (testing "覚えている組・同じ題・並べ方"
    (is (= [] (t/news-candidates [pico] now #{[(:link pico) (- now h)]})))
    (is (= ["https://gigazine.net/news/b/"]
           (map :link (t/news-candidates [pico (assoc pico :link "https://gigazine.net/news/b/" :at (- now 60) :title "小型マイコン「Pico 3」 が発売")] now #{})))
        "空白を除いて同じ題は新しい方")
    (let [gi (for [i (range 10)] (art "gihyo" (str "https://gihyo.jp/article/" i) (- now (* 60 i)) (str "技術の話その" i)))
          pk (art "publickey" "https://www.publickey1.jp/blog/1.html" (- now 7200) "クラウドの話")
          cs (t/news-candidates (concat gi [pk]) now #{})]
      (is (= ["https://www.publickey1.jp/blog/1.html" "https://gihyo.jp/article/0" "https://gihyo.jp/article/1" "https://gihyo.jp/article/2"]
             (map :link (take 4 cs))) "フィードの表の順に 1 件ずつ巡る")
      (is (= [1 2 3] (map :n (take 3 cs))))
      (is (= "1. パブリッキー・12月4日: クラウドの話" (:line (first cs))))
      (is (= 11 (count cs))))
    (is (= 16 (count (t/news-candidates (for [f ["publickey" "itmedia" "gigazine" "4gamer" "gihyo"] i (range 5)]
                                          (art f (str "https://" (get-in t/feeds [f :host]) "/" i) (- now (* 60 i)) (str f "の話" i)))
                                        now #{}))))
    (is (= 100 (count (:title (first (t/news-candidates [(assoc pico :title (apply str (repeat 120 "あ")))] now #{}))))))
    (is (= "改行 の題" (:title (first (t/news-candidates [(assoc pico :title "改行\nの題")] now #{})))) "制御文字は空白"))
  (testing "72 時間より古い組は消す"
    (is (= #{["a" (- now 100)]} (t/prune-seen #{["a" (- now 100)] ["b" (- now 259201)]} now)))))

;; ---------- §7.9.2 字ぶん（BOXP-1069） ----------

(defn- zen [n] (apply str (repeat n "あ")))

(deftest card-widths
  ;; §7.9.2 の例（1/100 字ぶん）
  (is (= [78 44 100 100 100 66 32 76 63 34] (map #(t/card-width (str %)) "AIMW%ai01 ")))
  (is (= 1069 (t/card-width "「天命：ALTERATION」")))
  (is (= 1000 (t/card-width "YouTubeの収益分配")))
  (is (= 1300 (t/card-width "レイディアントシルバーガン")))
  (is (= 922 (t/card-width "AI生成曲を対象外に")))
  (is (= 1122 (t/card-width "完全AI生成曲を対象外に"))))

;; ---------- §7.9.2 返事の検査 ----------

(defn- out [& lines] (str/join "\n" lines))
(def item3 {:n 3 :feed "gigazine" :title "小型マイコン「Pico 3」が発売" :at (jst 18 47 4)})
(def tenmei {:n 3 :feed "4gamer" :at (jst 11 30 6)
             :title "剣客と道士を一瞬で入れ替えながら駆け抜ける中華サイバーパンクアクション「天命：ALTERATION」"})
(def tenmei-good ["番号: 3" "種類: ゲーム" "名前: 「天命：ALTERATION」" "出来事: 剣客と道士を一瞬で交代" "補足: 操作のリズムが気になります"])

(defn- with-line
  "tenmei-good の 1 行を差し替える（k は行頭の項目名）。"
  [k v]
  (apply out (map #(if (str/starts-with? % (str k ":")) (str k ": " v) %) tenmei-good)))

(deftest checking
  (testing "§7.9.2 の例の表"
    (is (= {:ok true :card {:kind "ゲーム" :name "「天命：ALTERATION」" :what "剣客と道士を一瞬で交代" :note "操作のリズムが気になります"}}
           (t/check (apply out tenmei-good) tenmei)))
    (is (= {:ok true :card {:kind "ゲーム" :name "「天命：ALTERATION」" :what "剣客と道士を一瞬で交代"}}
           (t/check (apply out (butlast tenmei-good)) tenmei)) "補足なしは札 3 行")
    (doseq [[k v reason] [["種類" "アクション" :kind]
                          ["名前" "剣客と道士の切り替えアクション新作" :name-long]
                          ["名前" "「天命オルタレーション」" :name-source]
                          ["名前" "二刀流の新顔" :name-source]
                          ["出来事" "剣客と道士を一瞬で入れ替えながら駆ける" :what-long]
                          ["出来事" "ALTERが登場" :letters]]]
      (is (= {:ok false :reason reason} (t/check (with-line k v) tenmei)) (str k " " v)))
    (is (:ok (t/check (with-line "名前" "中華サイバーパンクの新作") tenmei)))
    (is (= {:ok true :note-dropped :note-long :card {:kind "ゲーム" :name "「天命：ALTERATION」" :what "剣客と道士を一瞬で交代"}}
           (t/check (with-line "補足" "ご主人さまの好きな操作のリズムが気になります") tenmei)))
    (is (= {:ok true :note-dropped :letters :card {:kind "ゲーム" :name "「天命：ALTERATION」" :what "剣客と道士を一瞬で交代"}}
           (t/check (with-line "補足" "Steamで配信中です") tenmei)))
    (is (= {:ok false :reason :format}
           (t/check (out "番号: 3" "見出し: 剣客と道士の切り替え" "1: 記事は剣客と道士を瞬時に切り替えるアクションを紹介しました" "2: わたしは気になります") tenmei))
        "旧形式の返事")
    (let [yt {:n 1 :feed "itmedia" :at (jst 9 0 5) :title "YouTube、完全AI生成楽曲をサブスク収益の分配対象から除外へ"}]
      (is (= {:ok true :card {:kind "ネット" :name "YouTubeの収益分配" :what "AI生成曲を対象外に"}}
             (t/check (out "番号: 1" "種類: ネット" "名前: YouTubeの収益分配" "出来事: AI生成曲を対象外に") yt)))
      (is (= :what-long (:reason (t/check (out "番号: 1" "種類: ネット" "名前: YouTubeの収益分配" "出来事: 完全AI生成曲を対象外に") yt))))))
  (testing "種類は 8 語だけ"
    (doseq [k ["ゲーム" "AI" "開発" "セキュリティ" "ネット" "ガジェット" "科学" "その他"]]
      (is (:ok (t/check (with-line "種類" k) tenmei)) k)))
  (testing "名前は 13 字ぶんちょうどまで"
    (let [it (assoc tenmei :title (str "新作「" (zen 14) "」"))]
      (is (:ok (t/check (out "種類: ゲーム" (str "名前: " (zen 13)) "出来事: 登場") it)))
      (is (= :name-long (:reason (t/check (out "種類: ゲーム" (str "名前: " (zen 14)) "出来事: 登場") it))))
      (is (:ok (t/check (out "種類: ゲーム" (str "名前: " (zen 3)) (str "出来事: " (zen 11))) it)))
      (is (= :what-long (:reason (t/check (out "種類: ゲーム" (str "名前: " (zen 3)) (str "出来事: " (zen 12))) it))))
      (is (= {:note (zen 13)} (select-keys (:card (t/check (out "種類: ゲーム" (str "名前: " (zen 3)) "出来事: 登場" (str "補足: " (zen 13))) it)) [:note])))))
  (testing "§7.4・§7.8.3 のまま: 英字・数字・語・文字（名前と出来事）"
    (let [c (fn [nm what & [item]] (select-keys (t/check (out "種類: ガジェット" (str "名前: " nm) (str "出来事: " what)) (or item item3)) [:ok :reason]))]
      (is (= {:ok true} (c "「Pico 3」" "小型マイコンが発売")))
      (is (= {:ok true} (c "Pico 3" "12月4日に発売")) "日付の数は使える")
      (is (= {:ok false :reason :numbers} (c "Pico 5" "発売")))
      (is (= {:ok false :reason :letters} (c "Pico 3" "Raspberryの新作")))
      (is (= {:ok false :reason :letters} (c "pico 3" "発売")) "大小文字も一致")
      (is (= {:ok false :reason :letters} (c "BOXPの話" "公開" (assoc item3 :title "BOXPの話"))) "BOXP は題にあっても失敗")
      (is (= {:ok true} (c "Pico 3" "OpusとCodexが対応")))
      (is (= {:ok true} (c "Pico 3.5-mini+" "登場" (assoc item3 :title "Pico 3.5-mini+"))) ". - + は使える")
      (is (= {:ok true} (c "Re:Pico 3" "発売" (assoc item3 :title "Re:Pico 3 が発売"))) ": は使える")
      (is (= {:ok false :reason :numbers} (c "Pico 3" "３が出ました")) "全角数字")
      (is (= {:ok false :reason :quota-word} (c "Pico 3" "残り枠が少なめ")))
      (is (= {:ok false :reason :reply-word} (c "Pico 3" "返事待ちがある")))
      (is (= {:ok false :reason :chars} (c "Pico 3" "出ました＃")))
      (is (= {:ok false :reason :chars} (c "Pico/3" "発売")))
      (is (= {:ok false :reason :chars} (c "Pico 3" "新作です😀")))
      (is (= {:ok false :reason :format} (select-keys (t/check (out "種類: ガジェット" "出来事: 発売") item3) [:ok :reason])) "名前なし"))))

(deftest picking
  (is (= 3 (t/parse-pick (out "番号: 3" "見出し: x"))))
  (is (= 3 (t/parse-pick "番号：３")) "全角も読む")
  (is (= :none (t/parse-pick "番号: なし")))
  (is (nil? (t/parse-pick "見出し: x\n1: y"))))

;; ---------- §7.8.2 plan ----------

(def k-old ["https://gigazine.net/news/old/" (- now 7200)])

(deftest planning
  (let [news {:news [pico]}
        p (t/plan {:now now :news news :current {:status :ok :seen #{k-old} :recent [{:head "前の見出し" :at (- now 7200)} {:head "古い見出し" :at (- now 300000)}]}})]
    (is (= :write (:action p)))
    (is (= {:slot (jst 19 0 4) :created now
            :news [(assoc item3 :link (:link pico) :line "1. ギガジン・12月4日: 小型マイコン「Pico 3」が発売" :n 1)]
            :recent ["前の見出し"]
            :seen-before #{k-old} :recent-before [{:head "前の見出し" :at (- now 7200)}]}
           (:pending p)))
    (is (= {:slot (jst 19 0 4) :news ["1. ギガジン・12月4日: 小型マイコン「Pico 3」が発売"] :recent ["前の見出し"]} (t/paper p)))
    (is (= :night (:action (t/plan {:now (jst 23 50 4) :news news}))))
    (is (= :write (:action (t/plan {:now (jst 6 50 4) :news {:news [(assoc pico :at (jst 6 40 4))]}}))) "S 7:00 は書く")
    (testing "候補が無い → 呼ばない（Task Board に戻らない）"
      (let [cur {:status :ok :slot (jst 18 0 4) :created (jst 17 50 4) :head "h" :items ["a"] :seen #{[(:link pico) (- now 60)]}}]
        (is (= {:action :no-news :store (assoc cur :checked now)} (t/plan {:now now :news news :current cur}))))
      (is (= {:action :no-news} (t/plan {:now now :news {:news []}})))
      (is (= {:action :no-news} (t/plan {:now now :news nil})))
      (is (= {:action :no-news} (t/plan {:now now :news {:langfuse {}}})) "古い中継の観測だけ")
      (is (= {:action :no-news} (t/plan {:now now :news {:news [pico]} :current {:status :failed :seen #{[(:link pico) now]}}}))))))

;; ---------- §7.8.3・§7.9.2 accept ----------

(deftest accepting
  (let [cand (first (:news (:pending (t/plan {:now now :news {:news [pico]}}))))
        other {:n 2 :feed "itmedia" :title "別の記事" :link "https://www.itmedia.co.jp/news/b/" :at (- now 600) :line "2. …"}
        pending {:slot (jst 19 0 4) :created now :news [cand other] :recent [] :seen-before #{k-old} :recent-before [{:head "前" :at (- now 60)}]}
        good (out "番号: 1" "種類: ガジェット" "名前: 小型マイコン「Pico 3」" "出来事: 新しく発売" "補足: 電子工作に使えそうです")
        t1 (+ now 30)]
    (is (= {:status :ok :slot (jst 19 0 4) :created now :at t1
            :card {:kind "ガジェット" :name "小型マイコン「Pico 3」" :what "新しく発売" :note "電子工作に使えそうです"}
            :feed "gigazine" :item-at (jst 18 47 4)
            :seen #{k-old [(:link pico) t1]} :recent [{:head "小型マイコン「Pico 3」" :at t1} {:head "前" :at (- now 60)}]}
           (t/accept {:pending pending :text good :now t1})))
    (testing "補足が合わない → 補足だけ外して成功"
      (let [r (t/accept {:pending pending :text (str/replace good "電子工作に使えそうです" "Raspberryにも似ています") :now t1})]
        (is (= :ok (:status r)))
        (is (= {:kind "ガジェット" :name "小型マイコン「Pico 3」" :what "新しく発売"} (:card r)))
        (is (= :letters (:note-dropped r)))))
    (testing "なし → 書かない。表示はそのまま、候補を全部覚える"
      (let [cur {:status :ok :slot (jst 18 0 4) :created (jst 17 50 4) :card {:kind "開発" :name "n" :what "w"} :feed "gihyo" :item-at 1 :seen #{k-old}}]
        (is (= (assoc cur :checked t1 :seen #{k-old [(:link pico) t1] [(:link other) t1]} :recent [{:head "前" :at (- now 60)}])
               (t/accept {:pending pending :text "番号: なし" :now t1 :current cur}))))
      (is (= {:status :failed :reason :no-fit :at t1 :seen #{k-old [(:link pico) t1] [(:link other) t1]} :recent [{:head "前" :at (- now 60)}]}
             (t/accept {:pending pending :text "番号: なし" :now t1 :current nil}))))
    (is (= {:status :failed :reason :pick :at t1 :seen #{k-old} :recent [{:head "前" :at (- now 60)}]}
           (t/accept {:pending pending :text (str/replace good "番号: 1" "番号: 9") :now t1})))
    (is (= :pick (:reason (t/accept {:pending pending :text (str/replace good "番号: 1\n" "") :now t1}))))
    (is (= {:status :failed :reason :numbers :at t1 :seen #{k-old} :recent [{:head "前" :at (- now 60)}]}
           (t/accept {:pending pending :text (str/replace good "Pico 3" "Pico 5") :now t1})))
    (is (= {:status :failed :reason :format :at t1 :seen #{k-old} :recent [{:head "前" :at (- now 60)}]}
           (t/accept {:pending pending :text (out "番号: 1" "見出し: 小さな基板の新作" "1: 小型マイコンのPico 3が発売されました。") :now t1}))
        "§7.9.6: 旧い BFF の返事（見出し・1・2）は失敗")
    (is (= {:status :failed :reason :no-pending :at (+ now 1201) :seen #{k-old}}
           (t/accept {:pending pending :text good :now (+ now 1201) :current {:status :ok :seen #{k-old}}})))
    (is (= {:status :failed :reason :no-pending :at now :seen #{}}
           (t/accept {:pending nil :text good :now now})))))

;; ---------- §7.5・§7.9.3 交互をするか ----------

(def cur {:status :ok :slot (jst 13 0 6) :created (jst 12 50 6) :feed "4gamer" :item-at (jst 11 30 6)
          :card {:kind "ゲーム" :name "「天命：ALTERATION」" :what "剣客と道士を一瞬で交代" :note "操作のリズムが気になります"}})

(deftest display-mode
  (let [m #(t/mode (merge {:current cur :t0 (jst 13 0 6)} %))]
    (is (= {:line1 "ゲーム ・ 4Gamer 12月6日" :grey false :card (:card cur)} (m {})))
    (is (= {:line1 "ゲーム ・ 4Gamer 12月6日" :grey false} (select-keys (m {:t0 (jst 13 50 6)}) [:line1 :grey])) "作成から 60 分")
    (is (nil? (m {:t0 (jst 12 50 6)})))
    (is (= {:line1 "ゲーム ・ 4Gamer 12月6日" :grey true}
           (select-keys (m {:t0 (jst 14 30 6) :current (assoc cur :checked (jst 13 50 6))}) [:line1 :grey])) "100 分・確認から 40 分")
    (is (:grey (m {:t0 (jst 15 0 6) :current (assoc cur :checked (jst 13 50 6))})))
    (is (nil? (m {:t0 (jst 16 0 6) :current (assoc cur :checked (jst 15 50 6))})))
    (is (nil? (m {:t0 (jst 14 30 6)})))
    (is (some? (m {:t0 (jst 23 50 6) :current (assoc cur :slot (jst 23 0 6) :created (jst 22 50 6))})))
    (is (nil? (m {:t0 (jst 0 0 7) :current (assoc cur :slot (jst 23 0 6) :created (jst 23 50 6))})))
    (is (nil? (m {:current nil})))
    (is (nil? (m {:current {:status :failed :reason :x}})))
    (testing "出典の表示名（§7.9.3）"
      (doseq [[feed label] {"publickey" "Publickey" "itmedia" "ITmedia" "gigazine" "GIGAZINE" "4gamer" "4Gamer" "gihyo" "gihyo.jp"}]
        (is (= (str "ゲーム ・ " label " 12月6日") (:line1 (m {:current (assoc cur :feed feed)}))))))
    (testing "§7.9.6: 札の形でない current は交互しない"
      (is (nil? (m {:current {:status :ok :slot (jst 13 0 6) :created (jst 12 50 6) :head "剣客と道士の切り替え"
                              :items ["記事は剣客と道士を瞬時に切り替えるアクションを紹介しました" "出典はフォーゲーマー、12月6日の記事です。"]}})) "旧形式")
      (is (nil? (m {:current (assoc cur :feed "unknown")})))
      (is (nil? (m {:current (dissoc cur :item-at)})))
      (is (nil? (m {:current (assoc-in cur [:card :what] nil)})))
      (is (nil? (m {:current (assoc-in cur [:card :note] 3)}))))
    (testing "§7.10.2: 欠測の条件は無い（golyat-4 は計測も投影も読まない）。:blind を渡されても札は変わらない"
      (is (= (m {}) (m {:blind true}))))))

;; ---------- 配置（§7.9.3: 字幅は §7.9.2 の表、高さは基線の上 0.88 字・下 0.25 字、4 隅が r≤165） ----------

(defn- card-boxes
  "y が 240 より下の中央ぞろえの <text> の外接矩形と大きさ [[x0 y0 x1 y1] fs 文字]。"
  [svg]
  (for [[_ attrs body] (re-seq #"<text([^>]*)>(.*?)</text>" svg)
        :let [num #(some-> (re-find (re-pattern (str " " % "=\"([-\\d.]+)\"")) attrs) second parse-double)
              x (num "x") y (num "y") fs (num "font-size")
              txt (-> body (str/replace "&amp;" "&") (str/replace "&lt;" "<") (str/replace "&gt;" ">"))
              w (* fs (/ (t/card-width txt) 100.0))]
        :when (> y 240)]
    [[(- x (/ w 2)) (- y (* 0.88 fs)) (+ x (/ w 2)) (+ y (* 0.25 fs))] fs txt]))

(deftest card-face-fits
  (let [base {:date "12月31日 水" :clock "23:59" :line1 "セキュリティ ・ Publickey 12月31日"}
        w (fn [n] (apply str (repeat n "W")))]
    (doseq [[label card sizes] [["かな・名前 11" {:kind "x" :name (zen 11) :what (zen 11) :note (zen 13)} [15.0 24.0 20.0 14.0]]
                                ["かな・名前 13" {:kind "x" :name (zen 13) :what (zen 11) :note (zen 13)} [15.0 20.0 20.0 14.0]]
                                ["W・名前 11" {:kind "x" :name (w 11) :what (w 11) :note (w 13)} [15.0 24.0 20.0 14.0]]
                                ["W・名前 13" {:kind "x" :name (w 13) :what (w 11) :note (w 13)} [15.0 20.0 20.0 14.0]]
                                ["補足なし" {:kind "x" :name "「天命：ALTERATION」" :what "剣客と道士を一瞬で交代"} [15.0 24.0 20.0]]
                                ["13 字の名前" {:kind "x" :name "レイディアントシルバーガン" :what "新作の公式グッズが登場"} [15.0 20.0 20.0]]]]
      (testing label
        (let [svg (t/card-svg (assoc base :card card :grey (= label "補足なし"))) bs (card-boxes svg)]
          (is (= sizes (map second bs)))
          (is (not (re-find #"<circle cx=\"[\d.]+\" cy=\"3" svg)) "点は無い")
          (doseq [[b _ txt] bs] (is (#'vt/inside? b) (pr-str txt b))))))
    (testing "金と灰"
      (is (str/includes? (t/card-svg (assoc base :card {:name "a" :what "b"})) "fill=\"#f6d98f\">セキュリティ"))
      (is (str/includes? (t/card-svg (assoc base :grey true :card {:name "a" :what "b"})) "fill=\"#c9c2dc\">セキュリティ")))
    (testing "§7.10: 札の面に返事待ち・残り枠の文字は無く、枠は時計の面＋顔の下の帯"
      (let [svg (t/card-svg (assoc base :card {:name "a" :what "b"}))]
        (is (not (re-find #"返事待ち|残|作業|時点|Opus|Fable|Codex" svg)))
        (is (str/starts-with? svg (crystal701.view/frame (assoc base :band true))))))))
