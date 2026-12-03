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

;; ---------- §7.2 話題の紙 ----------

(def now (jst 13 50))
(defn- iso [sec] (str (Instant/ofEpochSecond sec)))

(defn- item [id lane src at progress]
  {"id" id "lane" lane "assignee" "claude-opus" "latestNoteSource" src "latestNoteAt" (when at (iso at)) "progress" progress})

(defn- board-of [& items] {"schema" "kohako-board/v1" "generatedAt" "x" "total" (count items) "items" (vec items)})

(def ev-done (item "BOXP-1" "Done" "kohako-event" (- now 600) "[kohako-event] handled … … result=notified summary=v3本番稼働・実審査2件確認、本人対応不要"))
(def opus-progress (item "BOXP-2" "In Progress" "claude-opus" (- now 1800)
                         "段階=本人受入; 進展=便りが毎時の自動起動から701へ届き、障害も復旧した; 根拠=16:00 の result :ok; 次=…"))
(def waiting (item "BOXP-3" "Waiting" "claude-opus" (- now 3000)
                   "段階=配備; 進展=merge 後の Build 成功(run 47077303990)。boxp/lolice の https://github.com/boxp/lolice/pull/1 も確認; 根拠=…"))

(deftest topic-text-extraction
  (is (= "v3本番稼働・実審査2件確認、本人対応不要" (t/topic-text (get ev-done "progress"))))
  (is (= "便りが毎時の自動起動から701へ届き、障害も復旧した" (t/topic-text (get opus-progress "progress"))))
  (is (= "merge 後の Build 成功(run )。 の も確認" (t/topic-text (get waiting "progress"))))
  (testing "kohako-event で summary が無い・[ で始まる移行記録・短すぎる → 捨てる"
    (is (nil? (t/topic-text "[kohako-event] handled … … result=silent")))
    (is (nil? (t/topic-text "[BOXP-883 移行] 再確認予約 … を Waiting の待機記録へ移しました")))
    (is (nil? (t/topic-text "BOXP-12 #34 済")))
    (is (nil? (t/topic-text nil)))
    (is (nil? (t/topic-text "再開: PR #16048 の CI 実行中で、失敗はまだ無い")) "途中の自由なメモ"))
  (testing "消すもの"
    (is (= "を直した。 とも確認" (t/topic-text "進展=BOXP-944 を直した。#16045 a53a45ea0 とも確認")))
    (is (= "の設定を見た" (t/topic-text "進展=src/crystal701/telop.clj の設定を見た")))
    (is (= "配備した 方へ連絡" (t/topic-text "進展=配備した  me@example.com 方へ連絡")))
    (is (= "を直して確認した" (t/topic-text "進展=plan.md を直して確認した")) "ファイル名も消す")
    (is (= 80 (count (t/topic-text (apply str "進展=" (repeat 100 "あ"))))))))

(deftest topic-sheet
  (let [b (board-of ev-done opus-progress waiting
                    (item "BOXP-4" "Blocked" "claude-opus" (- now 300) "返事待ちの中身です")
                    (item "BOXP-5" "Done" "hermes-agent" (- now 300) "本人の返信の中身です")
                    (item "BOXP-6" "In Progress" "claude-opus" (- now 10800) "三時間前の進展です")
                    (item "BOXP-7" "Ready" nil (- now 300) "書き手不明の進展です")
                    (item "BOXP-8" "Ready" "codex" (- now 120) "段階=作成; 進展=次の予定の下ごしらえを済ませた; 根拠=x")
                    (item "BOXP-11" "In Progress" "claude-opus" (- now 60) "再開: CI 実行中で、失敗はまだ無い")
                    (item "BOXP-9" "In Progress" "claude-fable" (+ now 600) "未来の時刻のメモです"))
        cs (t/candidates b now)]
    (is (= ["- 次の予定（13時48分）: 次の予定の下ごしらえを済ませた"
            "- 完了（13時40分）: v3本番稼働・実審査2件確認、本人対応不要"
            "- 進行中（13時20分）: 便りが毎時の自動起動から701へ届き、障害も復旧した"
            "- 待ち（13時0分）: merge 後の Build 成功(run )。 の も確認"]
           (map :line cs))
        "Blocked・hermes-agent・書き手不明・120 分より前・5 分より先・途中のメモは渡さない。新しい順")
    (is (= [["BOXP-8" (- now 120)] ["BOXP-1" (- now 600)] ["BOXP-2" (- now 1800)] ["BOXP-3" (- now 3000)]] (map :key cs)))
    (testing "覚えている組は渡さない・5 つまで"
      (is (= ["BOXP-2" "BOXP-3"] (map (comp first :key) (t/new-topics cs #{["BOXP-8" (- now 120)] ["BOXP-1" (- now 600)]}))))
      (is (= ["BOXP-8" "BOXP-1" "BOXP-2" "BOXP-3"] (map (comp first :key) (t/new-topics cs #{["BOXP-8" (- now 999)]}))) "時刻が違えば新しい話題")
      (is (= 5 (count (t/new-topics (for [i (range 8)] {:key [(str "BOXP-" i) now] :line (str "- 完了: 話題その" i)}) #{})))))
    (testing "同じ文は 1 つ"
      (is (= 1 (count (t/candidates (board-of ev-done (assoc ev-done "id" "BOXP-10")) now)))))
    (testing "120 分より古い組は消す"
      (is (= #{["BOXP-1" (- now 600)]} (t/prune-seen #{["BOXP-1" (- now 600)] ["BOXP-2" (- now 7201)]} now))))))

;; ---------- §7.4 検査 ----------

(defn- out [& lines] (str/join "\n" lines))

(deftest checking
  (let [good (out "見出し: 時計の便りが届いた" "1: 部屋の時計に、毎時の便りがひとりで届くようになりました。"
                  "2: 止まっていた絵の更新も直ったので、コハコはほっとしています。")]
    (is (= {:ok true :head "時計の便りが届いた"
            :items ["部屋の時計に、毎時の便りがひとりで届くようになりました。" "止まっていた絵の更新も直ったので、コハコはほっとしています。"]}
           (t/check good)))
    (testing "前後の余計な文・最後の見出しを使う"
      (is (= "みんな元気です" (:head (t/check (str "書きます。\n見出し: 古い\n" "見出し: みんな元気です\n1: OpusもFableもCodexも元気です。\n以上です。")))))))
  (testing "長い文は分けて合格"
    (is (= 3 (count (:items (t/check (out "見出し: 時計の便りが届いた" "1: 部屋の時計に便りが届きました。"
                                          "2: 止まっていた絵の更新もちゃんと直ったので、コハコはこれからの便りがとても楽しみです。")))))))
  (doseq [[label o reason] [["47 字ぶん" (out "見出し: 近況" (str "1: " (zen 47))) :too-long]
                            ["英字" (out "見出し: 近況" "1: BOXP-939 が終わりました") :letters]
                            ["紙に無い数字" (out "見出し: 近況" "1: 確認が2件そろいました") :numbers]
                            ["全角数字" (out "見出し: 近況" "1: 確認が２件そろいました") :numbers]
                            ["残り枠" (out "見出し: 近況" "1: Opusの残り枠が少なめです") :quota-word]
                            ["返事待ち" (out "見出し: 近況" "1: ご主人さまの返事待ちがあります") :reply-word]
                            ["見出し 15 字" (out (str "見出し: " (zen 15)) "1: Opusは作業中です。") :head]
                            ["見出しなし" (out "1: Opusは作業中です。") :format]
                            ["文なし" (out "見出し: 近況") :format]
                            ["記号" (out "見出し: 近況" "1: 終わりました＃") :chars]
                            ["絵文字" (out "見出し: 近況" "1: Opusは作業中です😀") :chars]]]
    (testing label
      (is (= {:ok false :reason reason} (select-keys (t/check o) [:ok :reason]))))))

;; ---------- §7.3 plan ----------

(def b1 (board-of ev-done opus-progress))
(def k1 ["BOXP-1" (- now 600)])
(def k2 ["BOXP-2" (- now 1800)])

(deftest planning
  (let [base {:now now :board-raw b1 :gemini :ok}
        p (t/plan base)]
    (is (= :write (:action p)))
    (is (= {:slot (jst 14 0) :created now
            :topics ["- 完了（13時40分）: v3本番稼働・実審査2件確認、本人対応不要" "- 進行中（13時20分）: 便りが毎時の自動起動から701へ届き、障害も復旧した"]
            :facts [] :seen-before #{} :seen #{k1 k2}}
           (:pending p)))
    (is (str/includes? (:prompt p) "- 完了（13時40分）: v3本番稼働・実審査2件確認、本人対応不要"))
    (is (= :night (:action (t/plan (assoc base :now (jst 23 50))))))
    (is (= :night (:action (t/plan (assoc base :now (jst 5 50))))))
    (is (= :write (:action (t/plan (assoc base :now (jst 6 50) :board-raw (board-of (assoc ev-done "latestNoteAt" (iso (jst 6 40))))))))) "S 7:00 は書く"
    (testing "投影が取れない → current を変えない"
      (is (= {:action :no-board} (t/plan (assoc base :board-raw nil))))
      (is (= {:action :no-board} (t/plan (assoc base :board-raw {"schema" "x"})))))
    (testing "Gemini の窓 → 失敗、覚えている組は引き継ぐ"
      (is (= {:action :gemini-guard :store {:status :failed :reason :gemini-guard :at now :seen #{k1}}}
             (t/plan (assoc base :gemini :near :current {:status :ok :seen #{k1}}))))
      (is (= :gemini-guard (:action (t/plan (assoc base :gemini :out)))))
      (is (= :write (:action (t/plan (assoc base :gemini :unknown))))))
    (testing "新しい話題が無い → 呼ばない"
      (let [cur {:status :ok :slot (jst 13 0) :created (jst 12 50) :head "h" :items ["a"] :seen #{k1 k2}}
            q (t/plan (assoc base :current cur))]
        (is (= :no-news (:action q)))
        (is (= (assoc cur :checked now) (:store q)))
        (is (= {:action :no-news} (t/plan (assoc base :current {:status :failed :reason :x :at 1 :seen #{k1 k2}}))))))
    (testing "一部が新しい → 新しい分だけ書かせる。古い組は消す"
      (let [old ["BOXP-9" (- now 9000)]
            q (t/plan (assoc base :current {:status :ok :created (jst 12 50) :seen #{k1 old}}))]
        (is (= ["- 進行中（13時20分）: 便りが毎時の自動起動から701へ届き、障害も復旧した"] (:topics (:pending q))))
        (is (= #{k1} (:seen-before (:pending q))))
        (is (= #{k1 k2} (:seen (:pending q))))))))

(deftest prompt-has-only-topics
  (let [p (t/prompt ["- 完了: 便りが届いた"])]
    (is (str/includes? p "- 完了: 便りが届いた"))
    (is (not (str/includes? p "BOXP")))
    (is (not (str/includes? p "残りおよそ")))))

(deftest accepting
  (let [pending {:slot (jst 14 0) :created now :topics ["- 完了: x"] :seen-before #{k1} :seen #{k1 k2}}
        good "見出し: 時計の便りが届いた\n1: 部屋の時計に便りが届きました。"]
    (is (= {:status :ok :slot (jst 14 0) :created now :at (+ now 30) :head "時計の便りが届いた"
            :items ["部屋の時計に便りが届きました。"] :seen #{k1 k2}}
           (t/accept {:pending pending :text good :now (+ now 30)})))
    (is (= {:status :failed :reason :numbers :at (+ now 30) :seen #{k1}}
           (t/accept {:pending pending :text "見出し: 近況\n1: 確認が2件そろいました" :now (+ now 30)})))
    (is (= {:status :failed :reason :no-pending :at (+ now 1201) :seen #{k2}}
           (t/accept {:pending pending :text good :now (+ now 1201) :current {:status :ok :seen #{k2}}})))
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

;; ---------- §7.2a 観測の紙（CD-01） ----------

(def obs-full {:langfuse {:ended-1h {:succeeded 5 :blocked 2 :waiting 1 :other 0}
                          :ended-prev-1h {:succeeded 3 :blocked 0 :waiting 1 :other 0} :longest-min 44}
               :grafana {:reach-7d 99 :reach-28d 97}})

(deftest observation-lines
  (is (= ["- 観測（Langfuse・直近1時間）: 作業の回が8回終わった（その前の1時間は4回）。仕上がり5回、ご主人さまへの確認に回った2回、時間待ち1回。いちばん長い回は44分。"
          "- 観測（Grafana）: 作業が結果までたどり着いた割合は直近7日で99%、直近28日で97%。"]
         (t/obs-lines obs-full)))
  (testing "両方 0 回 → 行なし"
    (is (= [] (t/obs-lines {:langfuse {:ended-1h {:succeeded 0 :blocked 0 :waiting 0 :other 0}
                                        :ended-prev-1h {:succeeded 0 :blocked 0 :waiting 0 :other 0} :longest-min 0}}))))
  (testing "直近 0 回・その前 3 回"
    (is (= ["- 観測（Langfuse・直近1時間）: 作業の回は終わっていない（その前の1時間は3回）。"]
           (t/obs-lines {:langfuse {:ended-1h {:succeeded 0} :ended-prev-1h {:succeeded 3} :longest-min 0}}))))
  (testing "片方だけ"
    (is (= ["- 観測（Grafana）: 作業が結果までたどり着いた割合は直近7日で99%。"] (t/obs-lines {:grafana {:reach-7d 99}}))))
  (testing "外れた部分は捨てる"
    (is (= [] (t/obs-lines {:grafana {:reach-7d 140}})))
    (is (= [] (t/obs-lines {:langfuse {:ended-1h {:succeeded -1}}})))
    (is (= [] (t/obs-lines {:langfuse {:title "秘密の題名"}})))
    (is (= [] (t/obs-lines {:grafana {:reach-7d 99.5}})) "整数でない")
    (is (= ["- 観測（Grafana）: 作業が結果までたどり着いた割合は直近7日で99%、直近28日で97%。"]
           (t/obs-lines (assoc obs-full :langfuse {:ended-1h {:succeeded 3} :ended-prev-1h {:succeeded "x"}}))) "Langfuse だけ捨てる"))
  (testing "入力が無い"
    (is (= [] (t/obs-lines nil)))
    (is (= [] (t/obs-lines "x")))))

(deftest checking-with-numbers
  (let [sheet ["- 完了（13時40分）: 便りが届いた"
               "- 観測（Langfuse・直近1時間）: 作業の回が8回終わった（その前の1時間は4回）。仕上がり5回。いちばん長い回は44分。"
               "- 観測（Grafana）: 作業が結果までたどり着いた割合は直近7日で99%、直近28日で97%。"]
        allowed (t/numbers-in sheet)]
    (is (= #{"13" "40" "1" "8" "4" "5" "44" "7" "99" "28" "97"} allowed))
    (is (:ok (t/check (out "見出し: 作業が進んだ一時間" "1: この1時間で8回の作業が終わりました。") allowed)))
    (is (:ok (t/check (out "見出し: 便りの到着" "1: 割合は99%です。") allowed)))
    (is (:ok (t/check (out "見出し: 便りの到着" "1: 割合は99％です。") allowed)) "全角の％")
    (is (= :numbers (:reason (t/check (out "見出し: 近況" "1: 確認が2件そろいました") allowed))) "紙に無い数")
    (is (= :numbers (:reason (t/check (out "見出し: 近況" "1: 確認が144回です") allowed))) "数の一部だけ一致しても駄目")
    (is (= :numbers (:reason (t/check (out "見出し: 近況" "1: １時間で終わりました") allowed))) "全角数字")
    (is (= :numbers (:reason (t/check (out "見出し: 8回の作業" "1: 作業が終わりました。") #{}))) "紙が無ければ数字なし")))

(deftest planning-with-obs
  (let [p (t/plan {:now now :board-raw b1 :gemini :ok :obs obs-full})]
    (is (= :write (:action p)))
    (is (= (t/obs-lines obs-full) (:facts (:pending p))))
    (is (str/includes? (:prompt p) "作業の回が8回終わった"))
    (is (str/includes? (:prompt p) "- 完了（13時40分）")))
  (testing "観測だけでは書かない"
    (is (= :no-news (:action (t/plan {:now now :board-raw b1 :gemini :ok :obs obs-full :current {:status :ok :seen #{k1 k2}}}))))))

(deftest accepting-with-facts
  (let [pending {:slot (jst 14 0) :created now :topics ["- 完了（13時40分）: 便りが届いた"]
                 :facts (t/obs-lines obs-full) :seen-before #{k1} :seen #{k1 k2}}
        r (t/accept {:pending pending :text "見出し: 作業が進んだ一時間\n1: この1時間で8回の作業が終わりました。" :now (+ now 30)})]
    (is (= :ok (:status r)))
    (is (= {:status :failed :reason :numbers :at (+ now 30) :seen #{k1}}
           (t/accept {:pending pending :text "見出し: 近況\n1: 確認が3件そろいました" :now (+ now 30)})))))

(deftest planning-for-sol
  (testing "§7.3・§7.7.1: --writer sol では Gemini の窓を見ない（書き手は家の会話の Sol）"
    (let [base {:now now :board-raw b1 :gemini :near :writer :sol}]
      (is (= :write (:action (t/plan base))))
      (is (= :write (:action (t/plan (assoc base :gemini :out)))))
      (is (= :gemini-guard (:action (t/plan (dissoc base :writer)))) "既定は Hydrogen のまま"))))
