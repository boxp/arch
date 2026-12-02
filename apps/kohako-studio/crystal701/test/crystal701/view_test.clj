(ns crystal701.view-test
  "期待値は vault の crystal701-clock-spec §1 の例の表から取る（実装から写さない）。"
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string :as str]
            [crystal701.view :as v]))

(def now-sec 1796132600)
(def now-ms (* 1000 now-sec))

(defn- win
  "1 つの窓の計測行。opts: :used :status :observed :reset :expired :present"
  [name provider limit {:keys [used status observed reset expired present]
                        :or {observed (- now-sec 300) reset (+ now-sec 86400) expired 0 present 1}}]
  (let [l (format "provider=\"%s\",limit=\"%s\",name=\"%s\"" provider limit name)
        lw (str l ",window=\"7d\"")]
    (str/join "\n"
              (concat [(format "ai_subscription_window_present{%s} %d" l present)]
                      (when (= present 1)
                        (concat [(format "ai_subscription_window_expired{%s} %d" lw expired)
                                 (format "ai_subscription_window_resets_at_seconds{%s} %d" lw reset)
                                 (format "ai_subscription_window_observed_timestamp_seconds{%s} %d" lw observed)]
                                (when used [(format "ai_subscription_window_used_percent{%s} %s" lw used)])
                                (when status [(format "ai_subscription_window_status{%s,status=\"%s\"} 1" lw status)])))))))

(defn- metrics [& {:keys [shared fable codex]}]
  (str/join "\n" ["# HELP x" "ai_subscription_metrics_file_present 1"
                  "ai_subscription_plan_info{provider=\"codex\",plan=\"prolite\"} 1"
                  (win "shared_5h" "claude" "five_hour" {:present 0})
                  (win "shared_7d" "claude" "seven_day" (or shared {:used 75.0 :status "allowed_warning"}))
                  (win "fable_7d" "claude" "seven_day_overage_included" (or fable {:used 78.0 :status "allowed_warning"}))
                  (win "primary" "codex" "primary" (or codex {:used 57.0 :status "allowed"}))]))

(defn- cells [quota-text board]
  (let [q (when quota-text (v/parse-quota quota-text now-ms))
        view (v/status-view q board now-sec)]
    (assoc (zipmap (map :name (:runners view)) (map v/cell-text (:runners view)))
           :view view)))

(defn- remain [c k] (get-in c [k :remain]))

(deftest quota-examples
  (let [c (cells (metrics) {})]
    (is (= "▲残 25%" (remain c "Opus")))
    (is (= "▲残 22%" (remain c "Fable")))
    (is (= "残 43%" (remain c "Codex"))))
  (testing "共有が rejected → Opus・Fable とも枠切れ"
    (let [c (cells (metrics :shared {:used 100.0 :status "rejected"}) {})]
      (is (= "枠切れ" (remain c "Opus")))
      (is (= "枠切れ" (remain c "Fable")))))
  (testing "Fable 専用だけ rejected、共有 61%"
    (let [c (cells (metrics :shared {:used 61.0 :status "allowed"} :fable {:used 100.0 :status "rejected"}) {})]
      (is (= "枠切れ" (remain c "Fable")))
      (is (= "残 39%" (remain c "Opus")))))
  (testing "観測が 25 時間前 → 古"
    (is (= "古 残 25%" (remain (cells (metrics :shared {:used 75.0 :status "allowed" :observed (- now-sec 90000)}) {}) "Opus"))))
  (testing "リセット時刻を過ぎた → 古"
    (is (= "古 残 25%" (remain (cells (metrics :shared {:used 75.0 :status "allowed" :reset (- now-sec 10)}) {}) "Opus"))))
  (testing "92% allowed → 上限間近"
    (is (= "▲残 8%" (remain (cells (metrics :shared {:used 92.0 :status "allowed"}) {}) "Opus"))))
  (testing "計測が取れない／行が無い → 残 —（0% にしない）"
    (doseq [c [(cells nil {}) ]]
      (is (= ["残 —" "残 —" "残 —"] (map #(remain c %) ["Opus" "Fable" "Codex"]))))
    (is (thrown? Exception (v/parse-quota "# nothing\nother_metric 1" now-ms)))))

(defn- board [& pairs]
  {"schema" "kohako-board/v1" "generatedAt" "2026-12-01T13:00:00Z" "total" 100 "truncated" false
   "items" (vec (for [[id a lane] pairs] {"id" id "assignee" a "lane" (or lane "In Progress")}))})

(deftest board-examples
  (let [b (v/parse-board (board ["BOXP-1" "claude-opus"] ["BOXP-2" "claude-opus"] ["BOXP-3" "claude-opus"]
                                ["BOXP-4" "claude-opus"] ["BOXP-5" "claude-opus"] ["BOXP-6" "claude-fable"]
                                ["BOXP-7" "codex" "Ready"]))
        c (cells (metrics) b)]
    (is (= ["作業 5" "作業 1" "待機"] (map #(get-in c [% :work]) ["Opus" "Fable" "Codex"]))))
  (testing "codex 1・codex-sol 2 → Codex 作業 3"
    (is (= "作業 3" (get-in (cells (metrics) (v/parse-board (board ["BOXP-1" "codex"] ["BOXP-2" "codex-sol"] ["BOXP-3" "codex-sol"]))) ["Codex" :work]))))
  (testing "3 列以外 → ほか2"
    (is (= 2 (get-in (cells (metrics) (v/parse-board (board ["BOXP-1" "antigravity"] ["BOXP-2" "claude-sonnet"]))) [:view :other]))))
  (testing "同じ票の担当が食い違う → ほか1"
    (let [c (cells (metrics) (v/parse-board (board ["BOXP-1" "claude-opus"] ["BOXP-1" "codex"])))]
      (is (= "待機" (get-in c ["Opus" :work])))
      (is (= "待機" (get-in c ["Codex" :work])))
      (is (= 1 (get-in c [:view :other])))))
  (testing "投影が取れない・schema 違い → 作業 —"
    (is (thrown? Exception (v/parse-board (assoc (board) "schema" "x"))))
    (is (= ["作業 —" "作業 —" "作業 —"] (map #(get-in (cells (metrics) nil) [% :work]) ["Opus" "Fable" "Codex"])))))

(deftest both-missing
  (let [view (:view (cells nil nil))]
    (is (= "状態 取得できません" (:asof view)))
    (is (str/includes? (v/svg (assoc view :date (v/date-label now-sec) :clock (v/hhmm now-sec))) (v/hhmm now-sec)))))

(def jst-2350 (- (.toEpochSecond (java.time.ZonedDateTime/of 2026 12 1 23 50 0 0 (java.time.ZoneId/of "Asia/Tokyo"))) 0))

(deftest clock-examples
  (testing "T0 = 23:50 → 23:50〜00:02 の 13 枚、00:00 から翌日"
    (let [s (v/clock-schedule jst-2350 760)]
      (is (= 13 (count s)))
      (is (= ["23:50" "00:02"] [(v/hhmm (:at (first s))) (v/hhmm (:at (last s)))]))
      (is (= 760 (reduce + (map :dur s))))
      (is (= 40 (:dur (last s))))
      (is (= "12月1日 火" (v/date-label (:at (nth s 9)))))
      (is (= "12月2日 水" (v/date-label (:at (nth s 10)))))))
  (testing "T0 = 22:30:00 → 59.9 秒目 22:30、60.0 秒目 22:31"
    (let [t0 (- jst-2350 4800)
          s (v/clock-schedule t0 760)
          at (fn [sec] (v/hhmm (:at (last (filter #(<= (- (:at %) t0) sec) s)))))]
      (is (= "22:30" (at 59.9)))
      (is (= "22:31" (at 60.0)))))
  (testing "T0 は 90 秒以上先の最初の 10 分ちょうど"
    (is (= (+ jst-2350 600) (v/next-t0 (+ jst-2350 510) 90)))
    (is (= (+ jst-2350 1200) (v/next-t0 (+ jst-2350 511) 90)))))

;; ---------- 配置（spec §1 配置: 下の帯は r≤165 に収める） ----------

(def safe-r 165)

(defn- char-w
  "字幅の見積もり（大きめ）: 全角・記号は 1em、ASCII は 0.62em。"
  [ch fs] (* fs (if (< (int ch) 0x2000) 0.62 1.0)))

(defn- boxes
  "y が 240 より下の <text> と <rect> の外接矩形 [x0 y0 x1 y1]。"
  [svg]
  (concat
   (for [[_ attrs body] (re-seq #"<text([^>]*)>(.*?)</text>" svg)
         :let [num #(some-> (re-find (re-pattern (str " " % "=\"([-\\d.]+)\"")) attrs) second parse-double)
               x (num "x") y (num "y") fs (num "font-size")
               txt (-> body (str/replace #"<[^>]+>" "") (str/replace "&amp;" "&") (str/replace "&lt;" "<") (str/replace "&gt;" ">"))
               w (reduce + 0 (map #(char-w % fs) txt))
               anchor (second (re-find #"text-anchor=\"(\w+)\"" attrs))
               x0 (case anchor "end" (- x w) "start" x (- x (/ w 2)))]
         :when (> y 240)]
     [x0 (- y (* 0.88 fs)) (+ x0 w) (+ y (* 0.25 fs))])
   (for [[_ attrs] (re-seq #"<rect([^>]*)/>" svg)
         :let [num #(some-> (re-find (re-pattern (str " " % "=\"([-\\d.]+)\"")) attrs) second parse-double)
               x (num "x") y (num "y") w (num "width") h (num "height")]
         :when (and y (> y 240))]
     [x y (+ x w) (+ y h)])))

(defn- inside? [[x0 y0 x1 y1]]
  (every? (fn [[x y]] (<= (Math/hypot (- x 240) (- y 240)) safe-r)) [[x0 y0] [x1 y0] [x0 y1] [x1 y1]]))

(deftest bottom-band-fits-visible-circle
  (let [long-cols [{:name "Opus" :work 12 :remain 100 :q :stale}
                   {:name "Fable" :work 12 :remain 100 :q :near}
                   {:name "Codex" :work 12 :remain 100 :q :stale}]
        cases {"長い値" {:date "12月31日 水" :clock "23:59" :asof "23:59 時点" :other 12 :runners long-cols}
               "欠測" (assoc (v/status-view nil nil 1796136000) :date "12月1日 火" :clock "23:40")
               "枠切れ・待機" {:date "12月1日 火" :clock "23:40" :asof "23:40 時点"
                              :runners (mapv #(assoc % :work 0 :q :out :remain 0) long-cols)}
               "更新待ち" (v/wait-view)}]
    (doseq [[label d] cases]
      (testing label
        (let [svg (v/svg d) bs (boxes svg)]
          (is (>= (count bs) 10) "3 行 × (名前・作業・残り・ゲージ) と時点の行がある")
          (doseq [b bs] (is (inside? b) (pr-str b))))))))
