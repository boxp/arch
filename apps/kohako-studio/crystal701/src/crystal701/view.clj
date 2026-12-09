(ns crystal701.view
  "BOXP-888: Crystal701 の重ね絵（SVG）の共通部分: 日付・時計・時刻割り。副作用なし。
  BOXP-1069 TD-01（spec §7.10）: 残り枠・作業件数・時点の帯は Crystal701 に出さない（家の画面で見る）。
  ここに残るのは時計だけの面と更新待ちの面、札の面（crystal701.telop）が使う枠。"
  (:require [clojure.string :as str])
  (:import [java.time Instant ZoneId]))

(def zone (ZoneId/of "Asia/Tokyo"))
(def wdays ["月" "火" "水" "木" "金" "土" "日"])

(defn- zdt [epoch-sec] (.atZone (Instant/ofEpochSecond epoch-sec) zone))
(defn hhmm [epoch-sec] (let [z (zdt epoch-sec)] (format "%02d:%02d" (.getHour z) (.getMinute z))))
(defn hhmmss [epoch-sec] (let [z (zdt epoch-sec)] (format "%02d:%02d:%02d" (.getHour z) (.getMinute z) (.getSecond z))))
(defn night?
  "BOXP-1160（spec §7.12.1）: JST で 00:00:00 ≤ t < 08:30:00 なら真。golyat-4 の TZ に依らない。"
  [epoch-sec]
  (let [z (zdt epoch-sec)] (< (+ (* 60 (.getHour z)) (.getMinute z)) 510)))
(defn date-label [epoch-sec]
  (let [z (zdt epoch-sec)]
    (format "%d月%d日 %s" (.getMonthValue z) (.getDayOfMonth z) (wdays (dec (.getValue (.getDayOfWeek z)))))))

;; ---------- 重ね絵の時刻割り ----------

(defn clock-schedule
  "T0（秒、分ちょうど）から clock-sec 秒ぶんの重ね絵の割り付け。[{:at 秒 :dur 秒}]。"
  [t0 clock-sec]
  (vec (for [k (range) :let [s (* 60 k)] :while (< s clock-sec)]
         {:at (+ t0 s) :dur (min 60 (- clock-sec s))})))

(defn next-t0
  "now から lead-sec 以上先の最初の 10 分ちょうど（秒）。"
  [now-sec lead-sec]
  (let [x (+ now-sec lead-sec)] (* 600 (long (Math/ceil (/ x 600.0))))))

;; ---------- SVG ----------

(defn esc [s] (-> (str s) (str/replace "&" "&amp;") (str/replace "<" "&lt;") (str/replace ">" "&gt;")))

(def palettes
  "文字と暗がりの色（spec §7.12.2 の色の表）。:day は改訂前の色そのもの。"
  {:day {:top "#150d30" :top-op ".72" :date "#fff" :clock "#fff" :seconds "#ffd36b"
         :head "#f6d98f" :name "#fff" :body "#e9e4f5" :line "#f3d58a" :line-op ".55"}
   :night {:top "#070a1c" :top-op ".80" :date "#aeb5d8" :clock "#b7bede" :seconds "#cdb06c"
           :head "#cdb37a" :name "#b7bede" :body "#b2b5cf" :line "#cdb37a" :line-op ".40"}})

(defn palette [d] (palettes (if (:night d) :night :day)))

(def stars
  "夜の空の星 [x y r 不透明度]（spec §7.12.2）。空だけの所（コハコの頭と肩の外、上の文字の外）に静止で置く。"
  [[58 128 1.4 ".70"] [92 176 1.0 ".55"] [40 212 1.2 ".60"] [84 92 1.1 ".55"]
   [418 222 1.1 ".55"] [446 186 1.3 ".65"] [356 56 1.0 ".50"]])

(defn- stars-svg []
  (apply str (for [[x y r op] stars]
               (str "<circle class=\"star\" cx=\"" x "\" cy=\"" y "\" r=\"" r "\" fill=\"#d6dbf0\" fill-opacity=\"" op "\"/>"))))

(defn frame
  "重ね絵の共通部分（上の暗がり・日付・時計）。閉じタグなし。d = {:date :clock :seconds :band :night}。
  :band が真の時だけ、顔の下の暗がりと金の線を足す（札の面。時計だけの面には下に何も描かない、spec §7.10.1）。
  :night が真の時は夜の色と星（spec §7.12.2）。偽なら改訂前と同じ文字列。"
  [d]
  (let [p (palette d)]
    (str "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"480\" height=\"480\" viewBox=\"0 0 480 480\"><defs>"
         "<clipPath id=\"disc\"><circle cx=\"240\" cy=\"240\" r=\"240\"/></clipPath>"
         "<linearGradient id=\"top\" x1=\"0\" y1=\"0\" x2=\"0\" y2=\"1\"><stop offset=\"0\" stop-color=\"" (:top p) "\" stop-opacity=\"" (:top-op p) "\"/><stop offset=\"1\" stop-color=\"" (:top p) "\" stop-opacity=\"0\"/></linearGradient>"
         "<linearGradient id=\"bot\" x1=\"0\" y1=\"0\" x2=\"0\" y2=\"1\"><stop offset=\"0\" stop-color=\"#150d30\" stop-opacity=\"0\"/><stop offset=\".14\" stop-color=\"#150d30\" stop-opacity=\".80\"/><stop offset=\"1\" stop-color=\"#150d30\" stop-opacity=\".93\"/></linearGradient>"
         "<filter id=\"sh\" x=\"-20%\" y=\"-20%\" width=\"140%\" height=\"140%\"><feDropShadow dx=\"0\" dy=\"1\" stdDeviation=\"2.2\" flood-color=\"#0c0620\" flood-opacity=\".9\"/></filter></defs>"
         "<g clip-path=\"url(#disc)\"><rect x=\"0\" y=\"0\" width=\"480\" height=\"118\" fill=\"url(#top)\"/>"
         (when (:night d) (stars-svg))
         (when (:band d)
           (str "<path d=\"M0 246 Q240 282 480 246 L480 480 L0 480Z\" fill=\"url(#bot)\"/>"
                "<path d=\"M92 268 Q240 282 388 268\" stroke=\"" (:line p) "\" stroke-opacity=\"" (:line-op p) "\" stroke-width=\"1.2\" fill=\"none\"/>"))
         "</g>"
         "<g text-anchor=\"middle\" filter=\"url(#sh)\">"
         "<text x=\"240\" y=\"33\" font-family=\"BIZ UDPGothic\" font-weight=\"700\" font-size=\"17\" fill=\"" (:date p) "\" letter-spacing=\"1\">" (esc (:date d)) "</text>"
         "<text x=\"240\" y=\"90\" font-family=\"Rajdhani\" font-weight=\"600\" font-size=\"72\" fill=\"" (:clock p) "\" letter-spacing=\"3\">" (esc (or (:clock d) "--:--")) "</text>"
         (when (:seconds d)
           (str "<text x=\"240\" y=\"150\" font-family=\"Rajdhani\" font-weight=\"700\" font-size=\"56\" fill=\"" (:seconds p) "\">" (esc (:seconds d)) "</text>"))
         "</g>")))


(defn clock-svg
  "時計だけの面（spec §7.10.1）。d = {:date :clock :seconds}。y 240 より下には何も描かない。"
  [d]
  (str (frame (dissoc d :band)) "</svg>"))

(defn wait-svg
  "更新待ち区間の面（spec §7.10.3）: 日付の位置に「時計は更新待ち」、時計は --:--。night? が真なら夜の色（§7.12.3）。"
  ([] (wait-svg false))
  ([night?] (clock-svg (cond-> {:date "時計は更新待ち" :clock nil} night? (assoc :night true)))))
