(ns crystal701.view-test
  "期待値は vault の crystal701-clock-spec §3（T0 と時刻割り）・§7.10（時計とニュースの札だけ）の例の表から取る（実装から写さない）。"
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string :as str]
            [crystal701.view :as v]))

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

;; ---------- spec §7.10: Crystal701 には時計とニュースの札だけ ----------

(def gone ["Opus" "Fable" "Codex" "作業" "残" "時点" "返事待ち" "状態"])

(defn- lower-shapes
  "y が 240 より下にある <text>・<rect>・<path> の数（<defs> の中は数えない）。"
  [svg]
  (let [body (subs svg (+ (str/index-of svg "</defs>") 7))]
    (+ (count (for [[_ y] (re-seq #"<(?:text|rect)[^>]* y=\"([-\d.]+)\"" body) :when (> (parse-double y) 240)] y))
       (count (re-seq #"<path" body)))))

(deftest clock-only-face
  (let [svg (v/clock-svg {:date "12月6日 日" :clock "13:30"})]
    (is (str/includes? svg ">12月6日 日<"))
    (is (str/includes? svg ">13:30<"))
    (doseq [w gone] (is (not (str/includes? svg (str ">" w))) w))
    (is (not (re-find #"残|作業|時点|返事待ち" svg)))
    (is (zero? (lower-shapes svg)) "顔の下には文字も図形も無い")
    (is (str/ends-with? svg "</svg>")))
  (testing "--seconds は時計だけ＋秒"
    (is (str/includes? (v/clock-svg {:date "12月6日 日" :clock "13:30" :seconds "13:30:07"}) ">13:30:07<"))))

(deftest wait-face
  (let [svg (v/wait-svg)]
    (is (str/includes? svg ">時計は更新待ち<"))
    (is (str/includes? svg ">--:--<"))
    (is (not (re-find #"状態|残|作業|Opus|Fable|Codex" svg)))
    (is (zero? (lower-shapes svg)))))

(deftest card-frame-has-the-band
  (is (pos? (lower-shapes (str (v/frame {:date "12月6日 日" :clock "13:30" :band true}) "</svg>")))
      "札の面だけ、顔の下の暗がりと金の線がある"))

;; ---------- BOXP-1108: 秒数の日本語表記 duration-label ----------
;; 期待値は BOXP-1092 TD-02 仕様（提案）の例の表から取る（実装から写さない）。

(deftest duration-label-examples
  (testing "1 時間未満: 分と秒。0 の単位は書かない。全部 0 なら \"0秒\""
    (is (= "0秒" (v/duration-label 0)))
    (is (= "45秒" (v/duration-label 45)))
    (is (= "1分" (v/duration-label 60)))
    (is (= "12分30秒" (v/duration-label 750)))
    (is (= "59分59秒" (v/duration-label 3599))))
  (testing "1 時間以上: 時間と分だけ（秒は切り捨て）。分が 0 なら書かない"
    (is (= "1時間" (v/duration-label 3600)))
    (is (= "1時間5分" (v/duration-label 3900)))
    (is (= "1時間5分" (v/duration-label 3959)))
    (is (= "25時間1分" (v/duration-label 90061))))
  (testing "負の数・整数でない値は nil"
    (is (nil? (v/duration-label -1)))
    (is (nil? (v/duration-label 1.5)))
    (is (nil? (v/duration-label "60")))
    (is (nil? (v/duration-label nil)))))

;; ---------- 配置（文字の外接矩形の 4 隅が r≤165。札の面のテスト crystal701.telop-test が使う） ----------

(def safe-r 165)

(defn- inside? [[x0 y0 x1 y1]]
  (every? (fn [[x y]] (<= (Math/hypot (- x 240) (- y 240)) safe-r)) [[x0 y0] [x1 y0] [x0 y1] [x1 y1]]))
