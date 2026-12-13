(ns crystal701.telop-test
  "期待値は vault の crystal701-clock-spec §7 の例の表から取る（実装から写さない）。"
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string :as str]
            [crystal701.telop :as t]
            [crystal701.view-test :as vt])
  (:import [java.time Instant]))

(defn jst [h m & [d]]
  (.toEpochSecond (java.time.ZonedDateTime/of 2026 12 (or d 3) h m 0 0 (java.time.ZoneId/of "Asia/Tokyo"))))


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
(deftest picking
  (is (= 3 (t/parse-pick (out "番号: 3" "見出し: x"))))
  (is (= 3 (t/parse-pick "番号：３")) "全角も読む")
  (is (= :none (t/parse-pick "番号: なし")))
  (is (nil? (t/parse-pick "見出し: x\n1: y"))))


(def cur {:status :ok :slot (jst 13 0 6) :created (jst 12 50 6) :feed "4gamer" :item-at (jst 11 30 6)
          :card {:kind "ゲーム" :name "「天命：ALTERATION」" :what "剣客と道士を一瞬で交代" :note "操作のリズムが気になります"}})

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

;; ---------- §7.11.3 候補（BOXP-1082） ----------

(def now6 (jst 19 0 6))

(defn- art6 [feed link hours-ago title & [extra]]
  (merge {:feed feed :link link :at (- now6 (* hours-ago 3600)) :title title} extra))

(def quic-art (art6 "gihyo" "https://gihyo.jp/article/quic" 2 "QUICがLinuxカーネルへ、19回目のパッチで"))

(deftest candidates-1082
  (testing "§7.11.3 の例の表"
    (let [[c] (t/news-candidates [quic-art] now6 #{})]
      (is (= 6 (:score c)) "Linux・カーネル → 2×2＋新しさ 2")
      (is (= "1. 技術評論社・12月6日: QUICがLinuxカーネルへ、19回目のパッチで" (:line c)))
      (is (= "gihyo.jp" (:label c))))
    (is (= [] (t/news-candidates [(art6 "4gamer" "https://www.4gamer.net/a" 1 "新作RPGの試遊レポート" {:excerpt "Linux"})] now6 #{})) "出さない語")
    (is (= [] (t/news-candidates [(art6 "itmedia" "https://www.itmedia.co.jp/a" 1 "年末のおすすめ家電")] now6 #{})) "関心の語なし")
    (is (= [] (t/news-candidates [(art6 "itmedia" "https://www.itmedia.co.jp/a" 1 "【PR】Kubernetes入門")] now6 #{})) "【PR】")
    (is (= ["https://www.4gamer.net/0" "https://www.4gamer.net/1"]
           (map :link (t/news-candidates (for [i (range 3)] (art6 "4gamer" (str "https://www.4gamer.net/" i) (+ 1 i) (str "ファミコンの話その" i "号"))) now6 #{})))
        "4gamer は 2 本まで")
    (let [a (art6 "itmedia" "https://www.itmedia.co.jp/a" 3 "耐量子暗号の共同声明、主要クラウド各社が署名、Linuxも")
          b (art6 "gigazine" "https://gigazine.net/b" 1 "主要クラウド各社が耐量子暗号で共同声明")]
      (is (t/same-story? (:title a) (:title b)))
      (is (= ["https://www.itmedia.co.jp/a"] (map :link (t/news-candidates [a (assoc b :excerpt "Linux")] now6 #{}))) "点の高い方だけ"))
    (is (not (t/same-story? "AGF2026で新作を試す［AGF2026］" "AGF2026の会場から")) "末尾の［］を除く")
    (is (= #{"agf" "新作"} (t/story-tokens "AGF2026で新作を試す［AGF2026］"))))
  (testing "plan: 合う記事が 0 本 → :no-news（棚はそのまま）"
    (is (= {:action :no-news} (t/plan {:now now6 :news {:news [(art6 "itmedia" "https://www.itmedia.co.jp/a" 1 "年末のおすすめ家電")]}})))
    (is (= {:action :no-news} (t/plan {:now now6 :news nil})))
    (is (= :write (:action (t/plan {:now now6 :news {:news [quic-art]}}))))
    (is (= :night (:action (t/plan {:now (jst 23 50 6) :news {:news [quic-art]}})))))
  (testing "新しさは 48 時間"
    (is (= 1 (count (t/news-candidates [(art6 "gihyo" "https://gihyo.jp/a" 47 "Rustの話")] now6 #{}))))
    (is (= [] (t/news-candidates [(art6 "gihyo" "https://gihyo.jp/a" 49 "Rustの話")] now6 #{}))))
  (testing "英字の語は前後が英字でない所だけ"
    (is (= [] (t/news-candidates [(art6 "gihyo" "https://gihyo.jp/a" 1 "Trustの話")] now6 #{})))
    (is (= 1 (count (t/news-candidates [(art6 "gihyo" "https://gihyo.jp/a" 1 "rust製のツール")] now6 #{}))) "大小は区別しない"))
  (testing "§7.11.2 はてなブックマーク"
    (let [h (fn [link & [extra]] (t/news-candidates [(art6 "hatena" link 1 "Clojureで書く小さなツール" extra)] now6 #{}))]
      (is (= ["voluntas.ghost.io"] (map :label (h "https://voluntas.ghost.io/x/"))))
      (is (= ["1. voluntas.ghost.io・12月6日: Clojureで書く小さなツール"] (map :line (h "https://voluntas.ghost.io/x/"))))
      (is (= ["example.com"] (map :label (h "https://www.example.com/x"))) "先頭の www. を除く")
      (is (= [] (h "https://b.hatena.ne.jp/entry/x")))
      (is (= [] (h "http://example.com/x")) "https でない")
      (is (= [] (h "https://developers.example-corporation.co.jp/x")) "出典が 12 字ぶんを超える")
      (is (= [4 5 6] (map #(:score (first (h "https://example.com/x" {:bookmarks %}))) [10 50 200])) "ブックマーク数")))
  (testing "zenn"
    (is (= ["Zenn"] (map :label (t/news-candidates [(art6 "zenn" "https://zenn.dev/a/articles/b" 1 "Babashkaの話")] now6 #{}))))
    (is (= [] (t/news-candidates [(art6 "zenn" "https://example.com/b" 1 "Babashkaの話")] now6 #{})) "ホストが違う"))
  (testing "冒頭だけに当たる語は 1 点、語は 3 つまで、上限 12 本・1 つの情報源 4 本"
    (is (= 3 (:score (first (t/news-candidates [(art6 "gihyo" "https://gihyo.jp/a" 1 "新しいツール" {:excerpt "Rustで書かれた"})] now6 #{})))))
    (is (= 8 (:score (first (t/news-candidates [(art6 "gihyo" "https://gihyo.jp/a" 1 "RustとZigとWasmとLinux")] now6 #{})))))
    (is (= 12 (count (t/news-candidates (for [f ["publickey" "itmedia" "gigazine" "gihyo"] i (range 5)]
                                          (art6 f (str "https://" (get-in t/feeds [f :host]) "/" i) 1 (str f "のRust記事" (apply str (repeat i "号")))))
                                        now6 #{}))))
    (is (= 4 (count (t/news-candidates (for [i (range 6)] (art6 "gihyo" (str "https://gihyo.jp/" i) 1 (str "Rust記事" (apply str (repeat i "号"))))) now6 #{})))))
  (testing "棚と最近の便りと同じ話は捨てる"
    (let [cur {:shelf [{:slot (jst 18 0 6) :kind "開発" :name "n" :pages ["a。"] :feed "itmedia" :label "ITmedia" :item-at 1
                        :link "https://www.itmedia.co.jp/q" :title "QUICがLinuxカーネルへ、パッチ"}]}]
      (is (= {:action :no-news} (t/plan {:now now6 :news {:news [quic-art]} :current cur}))))))

;; ---------- §7.11.5 材料 ----------

(deftest materials
  (let [c {:n 1 :excerpt (apply str (repeat 50 "冒"))}]
    (is (= [:body (apply str (repeat 1200 "本"))] (t/material-of c (apply str (repeat 1500 "本")))))
    (is (= [:excerpt (apply str (repeat 50 "冒"))] (t/material-of c (apply str (repeat 199 "本")))) "本文が 200 字未満")
    (is (= [:excerpt (apply str (repeat 400 "冒"))] (t/material-of {:excerpt (apply str (repeat 500 "冒"))} nil)))
    (is (= [:title ""] (t/material-of {:excerpt (apply str (repeat 39 "冒"))} nil)) "冒頭も 40 字未満"))
  (let [pd {:slot 100 :news [{:n 1 :line "1. a" :excerpt ""} {:n 2 :line "2. b" :excerpt (apply str (repeat 40 "e"))}] :recent ["前"]}
        r (t/attach pd {:slot 100 :bodies [{:n 1 :text (apply str (repeat 300 "x"))}]})]
    (is (= [:body :excerpt] (map :basis (get-in r [:pending :news]))))
    (is (= {:slot 100 :news ["1. a" "2. b"] :material [(apply str (repeat 300 "x")) (apply str (repeat 40 "e"))] :recent ["前"]}
           (t/paper (:pending r))))
    (is (= {:fail :paper-slot} (t/attach pd {:slot 200 :bodies []})))
    (is (= {:fail :paper-slot} (t/attach nil {:slot 100 :bodies []})))))

;; ---------- §7.11.6 返事の検査 ----------

(def quic {:n 3 :feed "gihyo" :label "gihyo.jp" :link "https://gihyo.jp/article/quic" :at (jst 9 0 6) :basis :body
           :title "QUICがLinuxカーネルへ、19回目のパッチで"
           :material "Linux 7.5に向けて、QUICをカーネルに入れる作業が始まった。QUICはUDPの上で暗号化や再送を行い、HTTP/3の土台となる。今ある実装はユーザ空間のもので、カーネルの中から使いにくい。2年8か月かけて19回目のパッチで取り込まれた。SMBやNFSのファイル共有でもQUICを使いやすくなる。"})

(def quic-good ["番号: 3" "種類: 開発" "名前: QUICがLinuxカーネルへ"
                "1: Linux 7.5に向けて、QUICをカーネルに入れる作業が始まりました。"
                "2: QUICはUDPの上で暗号化や再送を行う、HTTP/3の土台です。"])

(deftest checking-1082
  (testing "§7.11.6 の例"
    (is (= {:ok true :entry {:kind "開発" :name "QUICがLinuxカーネルへ" :feed "gihyo" :label "gihyo.jp" :item-at (jst 9 0 6)
                             :link "https://gihyo.jp/article/quic" :title (:title quic)
                             :pages ["Linux 7.5に向けて、QUICをカーネルに入れる作業が始まりました。" "QUICはUDPの上で暗号化や再送を行う、HTTP/3の土台です。"]}}
           (t/check (apply out quic-good) quic)))
    (let [r (t/check (apply out (assoc quic-good 4 "2: QUICはRFC 9000で決まりました。")) quic)]
      (is (= 1 (count (get-in r [:entry :pages]))))
      (is (= [[2 :letters]] (:dropped r))))
    (is (= {:ok false :reason :numbers} (t/check (apply out (assoc quic-good 3 "1: Linux 9に向けて始まりました。")) quic)))
    (is (= {:ok false :reason :sentence} (t/check (apply out (assoc quic-good 3 "1: QUICが入ります")) quic)))
    (is (= 1 (count (get-in (t/check (out "番号: 3" "種類: 開発" "名前: QUICがLinuxカーネルへ" "1: QUICがLinuxカーネルに入ります。" "2: パッチは19回目です。" "3: 2年8か月かかりました。") (assoc quic :basis :title :material "")) [:entry :pages])))
        "題だけの候補は 1 文目だけ")
    (is (= 3 (count (get-in (t/check (apply out (conj quic-good "3: 今ある実装はユーザ空間のものです。" "4: 2年8か月かかりました。")) (assoc quic :basis :excerpt)) [:entry :pages])))
        "冒頭だけの候補は 3 文まで"))
  (testing "文の決まり（外れた文の 1 枚だけ外す）"
    (doseq [[s reason] [["2: QUICは「速い通信」です。" :quote]
                        ["2: QUICはUDPの上で動きます＃" :chars]
                        ["2: 記事はQUICの話です。" :opening]
                        ["2: わたしはQUICが気になります。" :opening]
                        ["2: QUICは速い。UDPの上で動く。" :sentence]
                        ["2: QUICは返事待ちのない通信です。" :reply-word]
                        ["2: 残り枠にもQUICは関係しません。" :quota-word]
                        ["2: QUICは３年かかりました。" :numbers]
                        ["2: QUICはUDPの上で暗号化や再送を行う、HTTP/3の土台で、カーネルの中から使いにくい状態でしたが、取り込まれました。" :long]]]
      (is (= [[2 reason]] (:dropped (t/check (apply out (assoc quic-good 4 s)) quic))) s))
    (is (= ["QUICは「暗号化や再送」を行います。"] (rest (get-in (t/check (apply out (assoc quic-good 4 "2: QUICは「暗号化や再送」を行います。")) quic) [:entry :pages])))
        "「」の中身が材料にある"))
  (testing "名前・種類・形（§7.9.2 のまま、名前は 13 字ぶん）"
    (is (= {:ok false :reason :kind} (t/check (apply out (assoc quic-good 1 "種類: 通信")) quic)))
    (is (= {:ok false :reason :name-source} (t/check (apply out (assoc quic-good 2 "名前: 新しい通信の仕組み")) quic)))
    (is (= {:ok false :reason :letters} (t/check (apply out (assoc quic-good 2 "名前: UDPがLinuxへ")) quic)) "名前の英字は題から")
    (is (= {:ok false :reason :format} (t/check (out "番号: 3" "種類: 開発" "名前: QUICがLinuxカーネルへ") quic)) "1 文目が無い")
    (is (= {:ok false :reason :format} (t/check (out "番号: 3" "種類: 開発" "名前: QUIC" "出来事: 入る" "補足: x") quic)) "旧形式（札）の返事")
    (let [it (assoc quic :title (str "新作「" (zen 14) "」") :material "")]
      (is (:ok (t/check (out "種類: 開発" (str "名前: " (zen 13)) "1: 出ました。") it)))
      (is (= :name-long (:reason (t/check (out "種類: 開発" (str "名前: " (zen 14)) "1: 出ました。") it))))))
  (testing "1 行目が入らなければ失敗"
    (is (= {:ok false :reason :head-long} (t/check (apply out (assoc quic-good 1 "種類: セキュリティ")) (assoc quic :label "mmmmmmmmmmmmm"))))))

(deftest accept-same-month-and-day
  (let [slot (jst 13 0 12)
        article {:n 1 :feed "gihyo" :label "gihyo.jp" :link "https://gihyo.jp/example"
                 :at (jst 9 0 12) :basis :body :title "新しい道具が公開"
                 :material "新しい道具が公開されました。"}
        pending {:slot slot :created (- slot 600) :news [article]
                 :recent [] :seen-before #{} :recent-before []}
        accept (fn [sentence]
                 (t/accept {:pending pending :now (- slot 540) :current {:shelf []}
                            :text (out "番号: 1" "種類: 開発" "名前: 新しい道具" (str "1: " sentence))}))]
    (let [result (accept "12月12日に公開されました。")]
      (is (= :ok (:status result)))
      (is (= ["12月12日に公開されました。"] (get-in result [:shelf 0 :pages]))))
    (let [result (accept "13日に公開されました。")]
      (is (= [:failed :numbers] [(:status result) (:reason result)]))
      (is (= [] (:shelf result))))))

(deftest head-lines
  (let [e {:kind "開発" :label "gihyo.jp" :item-at (jst 9 0 6)}]
    (is (= "開発 ・ gihyo.jp 12月6日 ・ 2/5" (t/head-line e 2 5)))
    (is (= "開発 ・ gihyo.jp 12月6日" (t/head-line e 1 1)) "1 枚なら何枚目を付けない")
    (is (= "セキュリティ ・ mmmmmmmmmmmm 12月6日" (t/head-line (assoc e :kind "セキュリティ" :label "mmmmmmmmmmmm") 1 2)) "入らなければ何枚目を外す")))

(deftest wrapping
  (let [caps t/body-caps]
    (doseq [s ["Linux 7.5に向けて、QUICをカーネルに入れる作業が始まりました。"
               "QUICはUDPの上で暗号化や再送を行う、HTTP/3の土台です。"
               "今ある実装はユーザ空間のもので、カーネルの中から使いにくい状態でした。"
               "2年8か月かけて、19回目のパッチで取り込まれました。"
               "SMBやNFSのファイル共有でも、QUICを使いやすくなる見込みです。"]]
      (let [ls (t/wrap s)]
        (is (some? ls) s)
        (is (= (str/replace s " " "") (str/replace (apply str ls) " " "")) "文字を落とさない")
        (doseq [[l c] (map vector ls caps)] (is (<= (t/px l 16) c) l))
        (doseq [l (rest ls)] (is (not (re-find #"^[、。・：）」ーぁぃぅぇぉっゃゅょァィゥェォッャュョ]" l)) l))
        (doseq [l (butlast ls)] (is (not (re-find #"[（「]$" l)) l))
        (doseq [[a b] (partition 2 1 ls)] (is (not (and (re-find #"[A-Za-z0-9.]$" a) (re-find #"^[A-Za-z0-9.]" b))) "英数字の途中で切らない"))))
    (is (nil? (t/wrap (zen 45))) "3 行に入らない")
    (is (= ["始まりました。"] (t/wrap "始まりました。")))))

;; ---------- §7.11.7 棚 ----------

(defn- entry [k slot & [link]]
  {:slot slot :kind "開発" :name (str "名前" k) :pages [(str "文" k "。")] :feed "gihyo" :label "gihyo.jp" :item-at (- slot 3600)
   :link (or link (str "https://gihyo.jp/" k)) :title (str "題" k)})

(defn- pend [slot] {:slot slot :created (- slot 600) :news [(assoc quic :n 1 :link "https://gihyo.jp/new")] :recent [] :seen-before #{} :recent-before []})
(def good1 (apply out (assoc quic-good 0 "番号: 1")))

(deftest shelf
  (let [a (entry "A" (jst 13 0 6)) b (entry "B" (jst 12 0 6)) c (entry "C" (jst 11 0 6))
        acc (fn [shelf slot text] (t/accept {:pending (pend slot) :text text :now (- slot 540) :current {:shelf shelf}}))]
    (is (= ["https://gihyo.jp/new" "https://gihyo.jp/A"] (map :link (:shelf (acc [a] (jst 14 0 6) good1)))) "[A] に B 合格 → [B, A]")
    (is (= ["https://gihyo.jp/new" "https://gihyo.jp/A" "https://gihyo.jp/B"] (map :link (:shelf (acc [a b c] (jst 14 0 6) good1)))) "4 本目は古い順に外す")
    (is (= [a] (:shelf (acc [a] (jst 14 0 6) "番号: なし"))) "なし → 変えない")
    (let [r (acc [a] (jst 14 0 6) (str/replace good1 "Linux 7.5" "Linux 9"))]
      (is (= [a] (:shelf r)) "失敗 → 変えない")
      (is (= [:failed :numbers] [(:status r) (:reason r)])))
    (is (= [a] (:shelf (t/fail-store {:pending (pend (jst 14 0 6)) :current {:shelf [a]} :now (jst 13 50 6) :reason :sol-busy}))))
    (is (= [] (:shelf (t/accept {:pending nil :text good1 :now (jst 13 50 6) :current {:status :ok :card {}}}))) "旧形式の current は棚が空")
    (is (= (jst 14 0 6) (:slot (first (:shelf (acc [] (jst 14 0 6) good1))))) "便りの S は pending の S"))
  (let [a (entry "A" (jst 13 0 6))
        m #(t/mode {:current {:shelf [%1]} :t0 %2})]
    (is (some? (m a (jst 18 50 6))) "S 13:00、T0 18:50 → 出す")
    (is (nil? (m a (jst 19 0 6))) "6 時間")
    (is (nil? (m (entry "A" (jst 23 0 6)) (jst 0 0 7))) "夜")
    (is (nil? (m a (jst 12 50 6))) "S より前")
    (is (nil? (t/mode {:current cur :t0 (jst 13 0 6)})) "旧形式の札は出さない")))

(deftest shelf-sequences
  ;; §7.11.11: 合格・なし・失敗・1 時間進む の並びを深さ 6 まで全部並べ、毎歩の決まりを確かめる（Lean の代わり）。
  (let [t-start (jst 9 0 6)
        step (fn [{:keys [cur t k]} ev]
               (case ev
                 :ok (let [slot (+ t 3600)
                           pd (assoc-in (pend slot) [:news 0 :link] (str "https://gihyo.jp/n" k))]
                       {:cur (t/accept {:pending pd :text good1 :now (- slot 540) :current cur}) :t t :k (inc k)})
                 :none {:cur (t/accept {:pending (pend (+ t 3600)) :text "番号: なし" :now (- (+ t 3600) 540) :current cur}) :t t :k k}
                 :fail {:cur (t/fail-store {:pending (pend (+ t 3600)) :current cur :now (- (+ t 3600) 540) :reason :x}) :t t :k k}
                 :hour {:cur cur :t (+ t 3600) :k k}))
        shown (fn [{:keys [cur t]}] (set (map :link (:items (t/mode {:current cur :t0 (+ t 3600)})))))
        seqs (reduce (fn [acc _] (for [s acc ev [:ok :none :fail :hour]] (conj s ev))) [[]] (range 6))]
    (is (= 4096 (count seqs)))
    (doseq [s seqs]
      (loop [st {:cur nil :t t-start :k 0} [ev & more] s]
        (when ev
          (let [nx (step st ev) sh (:shelf (:cur nx))]
            (is (<= (count sh) 3) (pr-str s))
            (is (= (count sh) (count (distinct (map :link sh)))) (pr-str s))
            (is (every? #(< (- (+ (:t nx) 3600) (:slot %)) (* 6 3600)) (:items (t/mode {:current (:cur nx) :t0 (+ (:t nx) 3600)}))) (pr-str s))
            (when (#{:none :fail} ev) (is (= (shown st) (shown nx)) (pr-str s)))
            (recur nx more)))))))

;; ---------- §7.11.8 めくり ----------

(deftest flipping
  (let [t0 (jst 13 0 6)
        s (t/flip-schedule t0 760 5)
        at (fn [sec] (:page (last (filter #(<= (- (:at %) t0) sec) s))))]
    (is (= 760 (reduce + (map :dur s))))
    (is (= [0 1 2 3 4 0 1 2] (map at [0 8 16 24 32 40 48 56])) "棚 [B（2 文）, A（3 文）] → B1 B2 A1 A2 A3 B1 …")
    (is (= [[56 4 2] [60 4 2]] (for [x s :let [o (- (:at x) t0)] :when (<= 56 o 60)] [o (:dur x) (:page x)])) "60 秒目は B2 の途中で時計だけ進む")
    (is (= 4 (at 759)) "最後まで（752 秒目は 94 枚目 = 5 枚の 5 枚目）")
    (is (= (map :at (crystal701.view/clock-schedule t0 760)) (map :at (t/flip-schedule t0 760 1))) "1 枚なら分の変わり目だけ"))
  (let [tel {:items [(assoc (entry "B" (jst 13 0 6)) :pages ["B1。" "B2。"]) (assoc (entry "A" (jst 12 0 6)) :pages ["A1。" "A2。" "A3。"])]}
        ps (t/pages tel)]
    (is (= [["B1。"] ["B2。"] ["A1。"] ["A2。"] ["A3。"]] (map :lines ps)))
    (is (= ["開発 ・ gihyo.jp 12月6日 ・ 1/2" "開発 ・ gihyo.jp 12月6日 ・ 2/2" "開発 ・ gihyo.jp 12月6日 ・ 1/3"] (map :head (take 3 ps))))
    (is (= ["名前B" "名前B" "名前A"] (map :name (take 3 ps))))))

(deftest page-face-fits
  (let [d {:date "12月31日 水" :clock "23:59"}
        widest-head (str "セキュリティ ・ mmmmmmmmmmmm 12月6日")]
    (doseq [[label page] [["かな" {:head (str "開発 ・ gihyo.jp 12月6日 ・ 5/5") :name (zen 13) :lines (t/wrap (zen 39))}]
                          ["英字" {:head widest-head :name (apply str (repeat 13 "W")) :lines (t/wrap "WWWWWWWWWWWWWWW WWWWWWWWWWWWW WWWWWWWWW。")}]
                          ["QUIC" {:head "開発 ・ gihyo.jp 12月6日 ・ 1/5" :name "QUICがLinuxカーネルへ" :lines (t/wrap "今ある実装はユーザ空間のもので、カーネルの中から使いにくい状態でした。")}]]]
      (testing label
        (is (seq (:lines page)))
        (let [svg (t/page-svg (assoc d :page page)) bs (card-boxes svg)]
          (is (= (concat [13.0 18.0] (repeat (count (:lines page)) 16.0)) (map second bs)))
          (doseq [[b _ txt] bs] (is (#'vt/inside? b) (pr-str txt b)))
          (is (not (re-find #"返事待ち|残|作業|時点|Opus|Fable|Codex" svg)))
          (is (str/starts-with? svg (crystal701.view/frame (assoc d :band true)))))))))
