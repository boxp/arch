(ns crystal701.telop-test
  "期待値は vault の crystal701-clock-spec §7 の例の表から取る（実装から写さない）。"
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string :as str]
            [crystal701.telop :as t]
            [crystal701.view-test :as vt])
  (:import [java.time Instant]))

(defn jst [h m & [d]]
  (.toEpochSecond (java.time.ZonedDateTime/of 2026 12 (or d 3) h m 0 0 (java.time.ZoneId/of "Asia/Tokyo"))))

;; ---------- §7.4 字ぶんと面の長さ ----------

(defn- zen [n] (apply str (repeat n "あ")))

(deftest face-seconds
  (doseq [[n sec] [[8 6] [9 8] [16 8] [17 10] [23 10] [24 12] [31 12] [32 14] [38 14] [39 16] [46 16] [47 18]]]
    (is (= sec (t/face-sec (zen n))) (str n " 字")))
  (testing "半角は 0.58 字ぶん"
    (is (< (Math/abs (- 2.9 (t/width "Fable"))) 1e-9))
    (is (= 10 (t/face-sec "Opusは3件を作業中、Codexはお休みです。")))
    (is (= 12 (t/face-sec "Fableの残り枠はおよそ2割です。今日のお願いは控えめにどうぞ。")))
    (is (= 8 (t/face-sec "ご主人さまの返事待ちは23件です。")))))

(deftest splitting
  (testing "12 秒以内はそのまま"
    (is (= ["Fableの残り枠はおよそ2割です。今日のお願いは控えめにどうぞ。"]
           (t/split-sentence "Fableの残り枠はおよそ2割です。今日のお願いは控えめにどうぞ。"))))
  (testing "読点で 2 つに分ける・字を落とさない"
    (let [s "Fableの残り枠はおよそ2割まで減りましたので、今日のFableへのお願いは控えめにどうぞ。"
          parts (t/split-sentence s)]
      (is (= ["Fableの残り枠はおよそ2割まで減りましたので、" "今日のFableへのお願いは控えめにどうぞ。"] parts))
      (is (= s (apply str parts)))
      (is (every? #(<= (t/face-sec %) 12) parts))))
  (testing "分ける場所が無い 40 字ぶんはそのまま（16 秒以内）"
    (is (= [(zen 40)] (t/split-sentence (zen 40)))))
  (testing "分ける場所が無い 47 字ぶんは失敗"
    (is (nil? (t/split-sentence (zen 47)))))
  (testing "長い方がいちばん短くなる場所で分ける"
    (is (= [(str (zen 10) "、" (zen 9) "、") (zen 20)]
           (t/split-sentence (str (zen 10) "、" (zen 9) "、" (zen 20)))))))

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

;; ---------- §7.8.3 返事の検査 ----------

(defn- out [& lines] (str/join "\n" lines))
(def item3 {:n 3 :feed "gigazine" :title "小型マイコン「Pico 3」が発売" :at (jst 18 47 4)})

(deftest checking
  (let [good (out "番号: 3" "見出し: 小さな基板の新作" "1: 小型マイコンのPico 3が発売されました。" "2: 電子工作が好きなご主人さまに届けたい話です。")]
    (is (= {:ok true :head "小さな基板の新作" :items ["小型マイコンのPico 3が発売されました。" "電子工作が好きなご主人さまに届けたい話です。"]}
           (t/check good item3)))
    (is (= :numbers (:reason (t/check (out "見出し: 新作" "1: Pico 5が発売されました。") item3))))
    (is (:ok (t/check (out "見出し: 新作" "1: 12月4日にPico 3が発売されました。") item3)) "日付の数は使える")
    (is (= :letters (:reason (t/check (out "見出し: 新作" "1: Raspberryの新作です。") item3))))
    (is (= :letters (:reason (t/check (out "見出し: 新作" "1: BOXPの話です。") (assoc item3 :title "BOXPの話")))) "BOXP は題にあっても失敗")
    (is (= :letters (:reason (t/check (out "見出し: 新作" "1: picoの新作です。") item3))) "大小文字も一致")
    (is (:ok (t/check (out "見出し: 新作" "1: OpusとPico 3の話です。") item3)))
    (is (:ok (t/check (out "見出し: 新作" "1: Pico 3.5-mini+が出ました。") (assoc item3 :title "Pico 3.5-mini+"))) ". - + は使える"))
  (testing "文は 3 つまで"
    (is (= :too-many (:reason (t/check (out "見出し: 新作"
                                            (str "1: " (zen 20) "、" (zen 20) "。")
                                            (str "2: " (zen 20) "、" (zen 20) "。")) item3)))))
  (doseq [[label o reason] [["47 字ぶん" (out "見出し: 近況" (str "1: " (zen 47))) :too-long]
                            ["全角数字" (out "見出し: 近況" "1: ３が出ました") :numbers]
                            ["残り枠" (out "見出し: 近況" "1: Opusの残り枠が少なめです") :quota-word]
                            ["返事待ち" (out "見出し: 近況" "1: ご主人さまの返事待ちがあります") :reply-word]
                            ["見出し 15 字" (out (str "見出し: " (zen 15)) "1: 新作です。") :head]
                            ["見出しなし" (out "1: 新作です。") :format]
                            ["記号" (out "見出し: 近況" "1: 出ました＃") :chars]
                            ["URL" (out "見出し: 近況" "1: Pico/3が出ました") :chars]
                            ["絵文字" (out "見出し: 近況" "1: 新作です😀") :chars]]]
    (testing label
      (is (= {:ok false :reason reason} (select-keys (t/check o item3) [:ok :reason]))))))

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

;; ---------- §7.8.3 accept ----------

(deftest accepting
  (let [cand (first (:news (:pending (t/plan {:now now :news {:news [pico]}}))))
        other {:n 2 :feed "itmedia" :title "別の記事" :link "https://www.itmedia.co.jp/news/b/" :at (- now 600) :line "2. …"}
        pending {:slot (jst 19 0 4) :created now :news [cand other] :recent [] :seen-before #{k-old} :recent-before [{:head "前" :at (- now 60)}]}
        good (out "番号: 1" "見出し: 小さな基板の新作" "1: 小型マイコンのPico 3が発売されました。" "2: 電子工作が好きなご主人さまに届けたい話です。")
        t1 (+ now 30)]
    (is (= {:status :ok :slot (jst 19 0 4) :created now :at t1 :head "小さな基板の新作"
            :items ["小型マイコンのPico 3が発売されました。" "電子工作が好きなご主人さまに届けたい話です。" "出典はギガジン、12月4日の記事です。"]
            :seen #{k-old [(:link pico) t1]} :recent [{:head "小さな基板の新作" :at t1} {:head "前" :at (- now 60)}]}
           (t/accept {:pending pending :text good :now t1})))
    (testing "なし → 書かない。表示はそのまま、候補を全部覚える"
      (let [cur {:status :ok :slot (jst 18 0 4) :created (jst 17 50 4) :head "h" :items ["a"] :seen #{k-old}}]
        (is (= (assoc cur :checked t1 :seen #{k-old [(:link pico) t1] [(:link other) t1]} :recent [{:head "前" :at (- now 60)}])
               (t/accept {:pending pending :text "番号: なし" :now t1 :current cur}))))
      (is (= {:status :failed :reason :no-fit :at t1 :seen #{k-old [(:link pico) t1] [(:link other) t1]} :recent [{:head "前" :at (- now 60)}]}
             (t/accept {:pending pending :text "番号: なし" :now t1 :current nil}))))
    (is (= {:status :failed :reason :pick :at t1 :seen #{k-old} :recent [{:head "前" :at (- now 60)}]}
           (t/accept {:pending pending :text (str/replace good "番号: 1" "番号: 9") :now t1})))
    (is (= :pick (:reason (t/accept {:pending pending :text (str/replace good "番号: 1\n" "") :now t1}))))
    (is (= {:status :failed :reason :numbers :at t1 :seen #{k-old} :recent [{:head "前" :at (- now 60)}]}
           (t/accept {:pending pending :text (str/replace good "Pico 3" "Pico 5") :now t1})))
    (is (= {:status :failed :reason :no-pending :at (+ now 1201) :seen #{k-old}}
           (t/accept {:pending pending :text good :now (+ now 1201) :current {:status :ok :seen #{k-old}}})))
    (is (= {:status :failed :reason :no-pending :at now :seen #{}}
           (t/accept {:pending nil :text good :now now})))))

;; ---------- §7.5 交互をするか ----------

(def cur {:status :ok :slot (jst 13 0) :created (jst 12 50) :head "時計の便りが届いた" :items ["部屋の時計に便りが届きました。"]})

(deftest display-mode
  (let [m #(t/mode (merge {:current cur :t0 (jst 13 0) :blind false} %))]
    (is (= {:label "♪ コハコ通信 13:00" :grey false} (select-keys (m {}) [:label :grey])))
    (is (nil? (m {:t0 (jst 12 50)})))
    (is (= {:label "♪ 13:00 の便り・変わりなし" :grey true}
           (select-keys (m {:t0 (jst 14 30) :current (assoc cur :checked (jst 13 50))}) [:label :grey])))
    (is (:grey (m {:t0 (jst 15 0) :current (assoc cur :checked (jst 13 50))})))
    (is (nil? (m {:t0 (jst 16 0) :current (assoc cur :checked (jst 15 50))})))
    (is (nil? (m {:t0 (jst 14 30)})))
    (is (= "♪ コハコ通信 23:00" (:label (m {:t0 (jst 23 50) :current (assoc cur :slot (jst 23 0) :created (jst 22 50))}))))
    (is (nil? (m {:t0 (jst 0 0 4) :current (assoc cur :slot (jst 23 0) :created (jst 23 50))})))
    (is (nil? (m {:current nil})))
    (is (nil? (m {:current {:status :failed :reason :x}})))
    (testing "いま計測も投影も取れない"
      (is (nil? (m {:blind true}))))))

(defn- board [total & rows]
  {"schema" "kohako-board/v1" "generatedAt" "x" "total" total
   "items" (vec (for [[id a lane] rows] {"id" id "assignee" a "lane" lane}))})

(deftest pending
  (is (= "ご主人さまの返事待ちは23件です。"
         (t/pending-sentence (apply board 23 (for [i (range 23)] [(str "BOXP-" i) "boxp" "Blocked"])))))
  (is (= "ご主人さまの返事待ちは1件です。"
         (t/pending-sentence (board 3 ["BOXP-1" "boxp" "Blocked"] ["BOXP-1" "boxp" "Blocked"] ["BOXP-2" "codex" "Blocked"]))))
  (is (= "ご主人さまの返事待ちは123件です。"
         (t/pending-sentence (apply board 123 (for [i (range 123)] [(str "BOXP-" i) "boxp" "Blocked"])))))
  (is (= "ご主人さまの返事待ちはありません。" (t/pending-sentence (board 1 ["BOXP-1" "codex" "In Progress"]))))
  (testing "数えられない"
    (is (nil? (t/pending-sentence nil)))
    (is (nil? (t/pending-sentence {"schema" "x"})))
    (is (nil? (t/pending-sentence (board 100 ["BOXP-1" "boxp" "Blocked"]))) "切られて Blocked の後ろが無い")
    (is (= "ご主人さまの返事待ちは1件です。"
           (t/pending-sentence (board 100 ["BOXP-1" "boxp" "Blocked"] ["BOXP-2" "x" "Ready"]))))))

(def ^:private dl
  "§7.5: 締切 = 差し替え 600 秒 − 接続中に変わり始める最大 90 秒 = 510 秒。"
  510)

(defn- sched [secs] (map (juxt :at :dur :face :idx) (t/schedule secs 760 dl)))

(defn- telop-runs
  "便りの面の連なり（間に残り枠の無いひと続き）を [始め 終わり [idx…]] で。"
  [s]
  (->> s (partition-by #(= :telop (:face %))) (filter #(= :telop (:face (first %))))
       (map (fn [r] [(:at (first r)) (+ (:at (last r)) (:dur (last r))) (mapv :idx r)]))))

(deftest news-deadline
  ;; §7.5: 締切は 600 − 90 = 510。時計区間より先にはしない
  (is (= 510 (t/news-deadline 760 600 90)))
  (is (= 25 (t/news-deadline 25 600 90)) "時計区間が短ければその長さ")
  ;; 時計区間 25 秒・締切 25: 便りは 25 秒を超えない
  (let [s (t/schedule [10 12 8] 25 (t/news-deadline 25 600 90))]
    (is (every? #(<= (+ (:at %) (:dur %)) 25) s))
    (is (every? #(= :quota (:face %)) s) "1 周 30 秒は入らない")))

(deftest schedule-example
  ;; §7.5 BOXP-1049: 文 10・12・返事待ち 8（1 周 40 秒）
  (let [s (t/schedule [10 12 8] 760 dl)]
    (is (= [[0 10 :telop 0] [10 12 :telop 1] [22 8 :telop 2] [30 10 :quota nil] [40 10 :telop 0]]
           (take 5 (sched [10 12 8]))))
    (is (= 760 (reduce + (map :dur s))))
    (is (= [480 510 [0 1 2]] (last (telop-runs s))))
    (is (= [510 :quota] ((juxt :at :face) (first (filter #(>= (:at %) 510) s)))))
    (is (every? #(= :quota (:face %)) (filter #(>= (:at %) 510) s))))
  ;; 長文: 16・16・14（1 周 56 秒）
  (let [s (t/schedule [16 16 14] 760 dl)]
    (is (= [[0 16 :telop 0] [16 16 :telop 1] [32 14 :telop 2] [46 10 :quota nil]] (take 4 (sched [16 16 14]))))
    (is (= [448 494 [0 1 2]] (last (telop-runs s))))
    (is (= 760 (reduce + (map :dur s)))))
  ;; 締切ちょうどに終わる 1 周は流す
  (is (= [480 500 [0 1]] (last (telop-runs (t/schedule [10 10] 760 dl)))))
  (is (= [480 500 [0 1]] (last (telop-runs (t/schedule [10 10] 760 500)))))
  (is (= [450 470 [0 1]] (last (telop-runs (t/schedule [10 10] 760 499)))))
  ;; 短文: 6 秒だけ（1 周 16 秒）
  (let [s (t/schedule [6] 760 dl)]
    (is (= [496 502 [0]] (last (telop-runs s))))
    (is (= 760 (reduce + (map :dur s))))))

(deftest schedule-never-cuts-news
  ;; 並べた秒数の見本（各 6〜16 秒の偶数、長さ 1〜5、40 通りずつ。全組み合わせではない）で:
  ;; 便りは 0 秒から、ひと続きは必ず文 0..n-1 の全部、締切以内、間に残り枠なし、面は切らない、760 まで埋まる
  (doseq [n (range 1 6) secs (take 40 (iterate (fn [v] (mapv #(+ 6 (mod (+ (* 7 %) 4) 11)) v)) (vec (range 6 (+ 6 n)))))
          :let [secs (mapv #(* 2 (quot % 2)) secs) s (t/schedule secs 760 dl) runs (telop-runs s)]]
    (is (= :telop (:face (first s))) (pr-str secs))
    (is (= 760 (reduce + (map :dur s))) (pr-str secs))
    (is (seq runs) (pr-str secs))
    (doseq [[a b idxs] runs]
      (is (= (vec (range n)) idxs) (pr-str secs a))
      (is (<= b dl) (pr-str secs a))
      (is (= (reduce + secs) (- b a)) (pr-str secs a)))
    (doseq [f (filter #(= :telop (:face %)) s)] (is (= (:dur f) (secs (:idx f)))))
    ;; 次の 1 周が入る余地があれば必ず流す（不要に残り枠を伸ばさない）
    (is (> (+ (second (last runs)) 10 (reduce + secs)) dl) (pr-str secs))))

;; ---------- 配置 ----------

(deftest telop-face-fits
  (doseq [d [{:date "12月31日 水" :clock "23:59" :head (zen 14) :label "♪ 23:00 の便り・変わりなし" :grey true :idx 4 :n 5}
             {:date "12月31日 水" :clock "23:59" :head "Fableの残り枠 およそ2割" :label "♪ コハコ通信 23:00" :idx 0 :n 5}]]
    (let [bs (#'vt/boxes (t/face-svg d))
          dots (for [[_ cx cy r] (re-seq #"<circle cx=\"([\d.]+)\" cy=\"([\d.]+)\" r=\"([\d.]+)\"" (t/face-svg d))
                     :let [[cx cy r] (map parse-double [cx cy r])] :when (> cy 240)]
                 [(- cx r) (- cy r) (+ cx r) (+ cy r)])]
      (is (>= (count bs) 3))
      (is (= 5 (count dots)))
      (doseq [b (concat bs dots)] (is (#'vt/inside? b) (pr-str b))))))

