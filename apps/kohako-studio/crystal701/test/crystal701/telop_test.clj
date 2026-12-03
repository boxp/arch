(ns crystal701.telop-test
  "期待値は vault の crystal701-clock-spec §7 の例の表から取る（実装から写さない）。"
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string :as str]
            [crystal701.telop :as t]
            [crystal701.view-test :as vt]))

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

;; ---------- §7.2 事実の紙 ----------

(def quota-ok (delay (crystal701.view/parse-quota (#'vt/metrics) vt/now-ms)))

(deftest fact-sheet
  (let [f (t/facts {:quota @quota-ok :board {"claude-opus" 3 "claude-fable" 1} :slot (jst 13 0) :now-ms vt/now-ms})]
    (is (= "13時・木曜" (:time f)))
    (is (= [{:name "Opus" :work "作業中 3件" :quota "上限間近"}
            {:name "Fable" :work "作業中 1件" :quota "上限間近"}
            {:name "Codex" :work "待機" :quota "残りおよそ4割"}]
           (:runners f)))
    (is (= {:out #{} :near #{"Opus" "Fable"} :idle false} (:sig f))))
  (testing "投影・計測が取れない → 不明"
    (let [f (t/facts {:quota nil :board nil :slot (jst 13 0) :now-ms vt/now-ms})]
      (is (= #{"不明"} (set (mapcat (juxt :work :quota) (:runners f)))))
      (is (= {:out nil :near nil :idle nil} (:sig f)))))
  (testing "残り 95% → およそ10割、22% → およそ2割"
    (let [q (crystal701.view/parse-quota (#'vt/metrics :shared {:used 5.0 :status "allowed"} :fable {:used 78.0 :status "allowed"}
                                                     :codex {:used 78.0 :status "allowed"}) vt/now-ms)
          f (t/facts {:quota q :board {} :slot (jst 13 0) :now-ms vt/now-ms})]
      (is (= ["残りおよそ10割" "残りおよそ2割" "残りおよそ2割"] (map :quota (:runners f))))
      (is (true? (:idle (:sig f))))))
  (testing "枠切れは回復時刻つき"
    (let [reset (jst 9 0 5)
          q (crystal701.view/parse-quota (#'vt/metrics :shared {:used 100.0 :status "rejected" :reset reset}) vt/now-ms)
          f (t/facts {:quota q :board {} :slot (jst 13 0) :now-ms vt/now-ms})]
      (is (= "枠切れ（土曜9時ごろ回復）" (:quota (first (:runners f)))))
      (is (= #{"Opus" "Fable"} (:out (:sig f)))))))

;; ---------- §7.4 検査 ----------

(def sheet {:time "13時・木曜"
            :runners [{:name "Opus" :work "作業中 3件" :quota "残りおよそ6割"}
                      {:name "Fable" :work "待機" :quota "残りおよそ2割"}
                      {:name "Codex" :work "待機" :quota "不明"}]})

(defn- out [& lines] (str/join "\n" lines))

(deftest checking
  (let [good (out "見出し: Fableの残り枠 およそ2割" "1: Opusは3件を作業中、Codexはお休みです。"
                  "2: Fableの残り枠はおよそ2割です。今日のお願いは控えめにどうぞ。")]
    (is (= {:ok true :head "Fableの残り枠 およそ2割"
            :items ["Opusは3件を作業中、Codexはお休みです。" "Fableの残り枠はおよそ2割です。今日のお願いは控えめにどうぞ。"]}
           (t/check good sheet)))
    (testing "前後の余計な文・最後の見出しを使う"
      (is (= "みんな待機中です" (:head (t/check (str "書きます。\n見出し: 古い\n" "見出し: みんな待機中です\n1: OpusもFableもCodexも待機中です。\n以上です。") sheet))))))
  (testing "長い文は分けて合格"
    (is (= 3 (count (:items (t/check (out "見出し: Fableの残り枠 およそ2割" "1: Opusは3件を作業中です。"
                                          "2: Fableの残り枠はおよそ2割まで減りましたので、今日のFableへのお願いは控えめにどうぞ。")
                                     sheet))))))
  (doseq [[label o reason] [["47 字ぶん" (out "見出し: 近況" (str "1: " (zen 47))) :too-long]
                            ["英字" (out "見出し: 近況" "1: BOXP-939 がもうすぐ終わりそうです") :letters]
                            ["数字" (out "見出し: 近況" "1: 残り枠は 18.6% です") :numbers]
                            ["返事待ち" (out "見出し: 近況" "1: ご主人さまの返事待ちは3件です") :reply-word]
                            ["見出し 15 字" (out (str "見出し: " (zen 15)) "1: Opusは作業中です。") :head]
                            ["見出しなし" (out "1: Opusは作業中です。") :format]
                            ["文なし" (out "見出し: 近況") :format]
                            ["絵文字" (out "見出し: 近況" "1: Opusは作業中です😀") :chars]]]
    (testing label
      (is (= {:ok false :reason reason} (select-keys (t/check o sheet) [:ok :reason]))))))

;; ---------- §7.3 plan ----------

(def fresh-facts {:time "13時・木曜" :runners (:runners sheet) :sig {:out #{} :near #{} :idle false}})

(deftest planning
  (let [base {:now (jst 12 50) :facts fresh-facts :gemini :ok}]
    (is (= :write (:action (t/plan base))))
    (is (= (jst 13 0) (:slot (:pending (t/plan base)))))
    (is (= :night (:action (t/plan (assoc base :now (jst 23 50))))))
    (is (= :night (:action (t/plan (assoc base :now (jst 5 50))))))
    (is (= :write (:action (t/plan (assoc base :now (jst 6 50))))))
    (is (= :write (:action (t/plan (assoc base :now (jst 22 50))))))
    (testing "12:50 でも 13:05 でも S は 13:00"
      (is (= (jst 13 0) (:slot (:pending (t/plan (assoc base :now (jst 13 5))))))))
    (is (= {:action :no-facts :store {:status :failed :reason :no-facts :at (jst 12 50)}}
           (select-keys (t/plan (assoc base :facts (assoc fresh-facts :sig {:out nil :near nil :idle nil}))) [:action :store])))
    (is (= :gemini-guard (:action (t/plan (assoc base :gemini :near)))))
    (is (= :gemini-guard (:action (t/plan (assoc base :gemini :out)))))
    (is (= :write (:action (t/plan (assoc base :gemini :unknown)))))
    (testing "変わりなし"
      (let [cur {:status :ok :slot (jst 12 0) :created (jst 11 50) :facts (dissoc fresh-facts :time) :head "h" :items ["a"]}
            p (t/plan (assoc base :current cur))]
        (is (= :unchanged (:action p)))
        (is (= (assoc cur :checked (jst 12 50)) (:store p)))
        (testing "3 時間を超えたら書き直す"
          (is (= :write (:action (t/plan (assoc base :current (assoc cur :created (jst 9 49))))))))
        (testing "事実が変わったら書き直す"
          (is (= :write (:action (t/plan (assoc base :current (assoc-in cur [:facts :runners 0 :work] "作業中 2件")))))))
        (testing "前が失敗なら書く"
          (is (= :write (:action (t/plan (assoc base :current {:status :failed :reason :x :at 1}))))))))))

(deftest prompt-has-only-facts
  (let [p (t/prompt fresh-facts)]
    (is (str/includes? p "Opus: 作業中 3件、残りおよそ6割"))
    (is (str/includes? p "13時・木曜"))
    (is (not (str/includes? p "BOXP")))
    (is (not (str/includes? p "返事待ちは")))))

;; ---------- §7.5 交互をするか ----------

(def cur {:status :ok :slot (jst 13 0) :created (jst 12 50) :facts (dissoc fresh-facts :time)
          :head "みんな待機中です" :items ["Opusは作業中です。"]})
(def sig-now (:sig fresh-facts))

(deftest display-mode
  (let [m #(t/mode (merge {:current cur :sig sig-now :t0 (jst 13 0)} %))]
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
    (testing "いま何も取れない"
      (is (nil? (m {:sig {:out nil :near nil :idle nil}}))))
    (testing "変化の印が違う（取れた側だけ比べる）"
      (is (nil? (m {:sig (assoc sig-now :out #{"Fable"})})))
      (is (some? (m {:sig (assoc sig-now :out nil :near nil)})))
      (is (nil? (m {:sig (assoc sig-now :out nil :near nil :idle true)}))))))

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

(deftest schedule-example
  (let [s (t/schedule [10 12 8] 760)]
    (is (= [[0 10 :quota nil] [10 10 :telop 0] [20 10 :quota nil] [30 12 :telop 1] [42 10 :quota nil] [52 8 :telop 2]
            [60 10 :quota nil]]
           (map (juxt :at :dur :face :idx) (take 7 s))))
    (is (= 760 (reduce + (map :dur s))))
    (is (every? #(<= (:dur %) 16) (filter #(= :telop (:face %)) s)))
    (is (= [36 4] ((juxt :at :dur) (last (t/schedule [16 16 16 16 16] 40)))))
    (is (= 4 (:dur (last (t/schedule [10] 44)))))))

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
