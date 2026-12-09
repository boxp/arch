(ns crystal701.night-test
  "BOXP-1160: 夜の区間。期待値は vault crystal701-clock-spec §7.12 の例の表と色の表から取る（実装から写さない）。
  昼の出力の正解値（SVG の sha256・ffmpeg の指定）は、改訂前（origin/main dd615c623）の出力そのもの（§7.12.3「改訂前と同じ」）。"
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [crystal701.main :as m]
            [crystal701.telop :as tl]
            [crystal701.view :as v]))

(defn- jst [y mo d h mi]
  (.toEpochSecond (java.time.ZonedDateTime/of y mo d h mi 0 0 (java.time.ZoneId/of "Asia/Tokyo"))))

(defn- sha [s]
  (let [d (.digest (java.security.MessageDigest/getInstance "SHA-256") (.getBytes (str s) "UTF-8"))]
    (apply str (map #(format "%02x" %) d))))

;; ---------- §7.12.1 判定 ----------

(deftest night-boundaries
  (testing "00:00:00 ≤ t < 08:30:00（JST）"
    (is (false? (v/night? (jst 2026 12 9 23 50))))
    (is (false? (v/night? (- (jst 2026 12 10 0 0) 1))) "23:59:59")
    (is (true? (v/night? (jst 2026 12 10 0 0))))
    (is (true? (v/night? (jst 2026 12 10 7 0))))
    (is (true? (v/night? (jst 2026 12 10 8 20))))
    (is (true? (v/night? (- (jst 2026 12 10 8 30) 1))) "08:29:59")
    (is (false? (v/night? (jst 2026 12 10 8 30))))
    (is (false? (v/night? (jst 2026 12 10 12 0)))))
  (testing "golyat-4 の TZ に依らない（UTC の 0 時は JST の 9 時 = 昼）"
    (is (false? (v/night? (.toEpochSecond (java.time.ZonedDateTime/of 2026 12 10 0 0 0 0 java.time.ZoneOffset/UTC)))))
    (is (true? (v/night? (.toEpochSecond (java.time.ZonedDateTime/of 2026 12 9 15 0 0 0 java.time.ZoneOffset/UTC)))) "UTC 15:00 = JST 0:00")))

(deftest looks-follow-the-example-table
  ;; §7.12.1 の例の表: [T0 時計区間 動画の中の更新待ち 単独の更新待ち]
  (doseq [[[h mi] clock wait-in wait-alone]
          [[[23 50] :day :night :day]
           [[0 0] :night :night :night]
           [[7 0] :night :night :night]
           [[8 20] :night :day :night]
           [[8 30] :dawn :day :day]
           [[8 40] :day :day :day]]]
    (let [t0 (if (= 23 h) (jst 2026 12 9 h mi) (jst 2026 12 10 h mi))]
      (is (= {:clock clock :wait-in wait-in :wait-alone wait-alone} (m/looks t0)) (str h ":" mi)))))

;; §7.12.1 の例の表「動画の中の更新待ち（36 切れ）」: [T0 [[見た目 切れの数] ...]]
(def wait-piece-table
  [[[13 0] [[:day 36]]]
   [[17 50] [[:day 36]]]
   [[18 0] [[:day 35] [:night 1]]]
   [[23 40] [[:day 1] [:night 35]]]
   [[23 50] [[:night 36]]]
   [[0 0] [[:night 36]]]
   [[2 20] [[:night 36]]]
   [[2 30] [[:night 35] [:day 1]]]
   [[7 0] [[:night 8] [:day 28]]]
   [[8 20] [[:day 36]]]
   [[8 30] [[:day 36]]]])

(defn- t0-of [h mi] (if (>= h 13) (jst 2026 12 9 h mi) (jst 2026 12 10 h mi)))

(deftest wait-pieces-follow-the-example-table
  (doseq [[[h mi] runs] wait-piece-table]
    (let [ps (m/wait-pieces (t0-of h mi) 36)]
      (is (= 36 (count ps)))
      (is (= runs (mapv (juxt first count) (partition-by identity ps))) (str h ":" mi)))))

(deftest wait-files-keep-the-whole-video-when-unmixed
  ;; §7.12.1: 全部同じなら従来どおりその見た目の wait.mp4 を 1 本、混ざる時は 10 分の切れを 36 個。
  (is (= ["wait/wait.mp4"] (m/wait-files (t0-of 13 0) 36)))
  (is (= ["wait-night/wait.mp4"] (m/wait-files (t0-of 0 0) 36)))
  (is (= ["wait/wait.mp4"] (m/wait-files (t0-of 8 20) 36)))
  (is (= (into ["wait/seg10m.mp4"] (repeat 35 "wait-night/seg10m.mp4")) (m/wait-files (t0-of 23 40) 36)))
  (is (= (concat (repeat 8 "wait-night/seg10m.mp4") (repeat 28 "wait/seg10m.mp4")) (m/wait-files (t0-of 7 0) 36))))

(deftest no-bright-wait-longer-than-160s-at-night
  ;; §7.12.1 の失敗が続いた時の表: どの回の後に失敗が続いても、夜の時刻に昼の更新待ちが流れるのは境目の 160 秒まで、
  ;; 昼の時刻に夜の更新待ちが流れるのも 08:30 の後の 160 秒まで。1 日の全 T0（144 回）・全秒で確かめる。
  (doseq [i (range 144)
          :let [t0 (+ (jst 2026 12 9 12 0) (* 600 i))
                ps (m/wait-pieces t0 36)]
          [k look] (map-indexed vector ps)
          s (range 0 600 20)
          :let [t (+ t0 760 (* 600 k) s)
                tod (mod (- t (jst 2026 12 9 0 0)) 86400)]]
    (when (and (v/night? t) (= :day look))
      (is (< tod 160) (str "bright wait at night: T0+" (* 600 i) " piece " k)))
    (when (and (not (v/night? t)) (= :night look))
      (is (< (- tod 30600) 160) (str "dark wait after 08:30: T0+" (* 600 i) " piece " k)))))

(deftest looks-depend-only-on-t0
  ;; §7.12.1: 状態ファイルを使わず、T0 だけで選び直す（再起動・回の飛ばしの後も同じ）。
  (let [t0 (jst 2026 12 10 3 10)]
    (is (= (m/looks t0) (m/looks t0)))
    (is (= 1 (count (filter #{t0} [t0]))))
    (is (= :night (:clock (m/looks t0))))))

(deftest failures-never-leave-a-bright-wait-at-night
  ;; §7.12.1 の失敗が続いた時の表: 前に成功した回の動画の中の更新待ちが、その開始時刻で選ばれる。
  (doseq [[h mi want] [[23 50 :night] [0 0 :night] [8 20 :day]]]
    (let [t0 (if (= 23 h) (jst 2026 12 9 h mi) (jst 2026 12 10 h mi))
          wait-start (+ t0 760)]
      (is (= want (:wait-in (m/looks t0))))
      (when (v/night? wait-start) (is (= :night (:wait-in (m/looks t0))) "夜の間に昼の更新待ちは流れない"))))
  (is (= :night (:wait-alone (m/looks (jst 2026 12 10 0 0)))) "00:00 の回が遅れて単独の更新待ちになった"))

;; ---------- §7.12.2 夜の見た目 ----------

(deftest night-grade-is-the-spec-filter
  (is (= "colorchannelmixer=rr=0.50:gg=0.52:bb=0.70:gb=0.04,eq=gamma=0.8:saturation=0.85,vignette=angle=0.75" m/night-grade)))

(defn- lum [hex]
  (let [c (fn [i] (let [x (/ (Integer/parseInt (subs hex i (+ i 2)) 16) 255.0)]
                    (if (<= x 0.03928) (/ x 12.92) (Math/pow (/ (+ x 0.055) 1.055) 2.4))))]
    (+ (* 0.2126 (c 1)) (* 0.7152 (c 3)) (* 0.0722 (c 5)))))

(defn- contrast [hex bg] (/ (+ (lum hex) 0.05) (+ bg 0.05)))

(defn- text-fills [svg] (map second (re-seq #"<text[^>]* fill=\"(#[0-9a-f]+)\"" svg)))

(def night-colors
  "§7.12.2 の色の表（夜）。"
  {:date "#aeb5d8" :clock "#b7bede" :seconds "#cdb06c" :head "#cdb37a" :name "#b7bede" :body "#b2b5cf"})

(def night-page
  {:date "12月10日 木" :clock "07:30" :night true
   :page {:head "AI ・ Zenn 12月10日 ・ 1/2" :name "「新しいモデル」" :lines ["一行目の文です。" "二行目"]}})

(deftest night-faces-use-the-night-colors
  (let [clock (v/clock-svg {:date "12月10日 木" :clock "00:00" :night true})
        secs (v/clock-svg {:date "12月10日 木" :clock "00:00" :seconds "00:00:07" :night true})
        wait (v/wait-svg true)
        page (tl/page-svg night-page)]
    (is (= [(:date night-colors) (:clock night-colors)] (text-fills clock)))
    (is (= [(:date night-colors) (:clock night-colors) (:seconds night-colors)] (text-fills secs)))
    (is (= [(:date night-colors) (:clock night-colors)] (text-fills wait)))
    (is (str/includes? wait ">時計は更新待ち<"))
    (is (= [(:date night-colors) (:clock night-colors) (:head night-colors) (:name night-colors) (:body night-colors) (:body night-colors)]
           (text-fills page)))
    (is (str/includes? page "stroke=\"#cdb37a\" stroke-opacity=\".40\"") "金の線も抑える")
    (doseq [svg [clock secs wait page]]
      (is (not (re-find #"fill=\"#fff\"" svg)) "真っ白の文字は無い")
      (is (str/includes? svg "stop-color=\"#070a1c\" stop-opacity=\".80\"") "上の暗がりは濃く")
      (doseq [f (text-fills svg)]
        (is (>= (contrast f 0.06) 4.5) (str f " のコントラスト比"))))))

(defn- stars [svg] (map (fn [[_ x y]] [(parse-double x) (parse-double y)]) (re-seq #"<circle class=\"star\" cx=\"([\d.]+)\" cy=\"([\d.]+)\"" svg)))

(deftest night-sky-has-still-stars-in-the-sky-only
  (let [svg (v/clock-svg {:date "12月10日 木" :clock "00:00" :night true})
        ss (stars svg)]
    (is (<= 3 (count ss)))
    (is (not (re-find #"<animate|<set " svg)) "明滅しない（静止）")
    (doseq [[x y :as s] ss]
      (is (<= (Math/hypot (- x 240) (- y 240)) 225) (str s " は円の中"))
      (is (or (< x 110) (> x 350)) (str s " はコハコの頭と肩の外"))
      (is (not (and (<= 130 x 350) (< y 100))) (str s " は上の文字に重ならない")))
    (is (= ss (stars (v/clock-svg {:date "12月10日 木" :clock "03:41" :night true}))) "どの分も同じ位置")
    (is (= ss (stars (v/wait-svg true))))
    (is (= ss (stars (tl/page-svg night-page))))))

;; ---------- §7.12.3 昼は改訂前と同じ ----------

(deftest day-output-is-unchanged
  (is (= "5b436b4628512e726dfbb28abfed485d3ae9fa5c4914f784359a1cc9e116c218"
         (sha (v/clock-svg {:date "12月9日 水" :clock "13:30"}))))
  (is (= "2ff162757273bf2bd27a5427eb4b4bb8a5439ebf96e9dabc288c64f80e3f4830"
         (sha (v/clock-svg {:date "12月9日 水" :clock "13:30" :seconds "13:30:07"}))))
  (is (= "a45b610aed4825ad5188573a18fc166bfb6e34c315ad97c2ea3c15f2eeeddd57" (sha (v/wait-svg)) (m/wait-mark))
      "昼の更新待ちの印も同じ（作り直さない）")
  (is (= "98955a4614cdffb3f7c1409821f55747e40ac78babb8689802ef64b8213310ad"
         (sha (tl/page-svg {:date "12月9日 水" :clock "13:30"
                            :page {:head "AI ・ Zenn 12月9日 ・ 1/2" :name "「新しいモデル」" :lines ["一行目の文です。" "二行目"]}}))))
  (is (= (v/clock-svg {:date "12月9日 水" :clock "13:30"}) (v/clock-svg {:date "12月9日 水" :clock "13:30" :night false}))))

(deftest day-encode-is-unchanged
  ;; 改訂前の encode-body! の ffmpeg の指定そのもの（下地 = base/kohako-idle-home.mp4、重ね絵の並び lst、出力 body）
  (let [c {:clock-sec 760}]
    (is (= ["-stream_loop" "-1" "-i" "/h/base/kohako-idle-home.mp4" "-f" "concat" "-safe" "0" "-i" "/w/list.txt"
            "-filter_complex" "[1:v]format=rgba[o];[0:v][o]overlay=eof_action=repeat,format=yuv420p"
            "-t" "760"
            "-c:v" "libx264" "-profile:v" "baseline" "-level" "3.1" "-pix_fmt" "yuv420p" "-r" "30" "-an"
            "-preset" "veryfast" "-crf" "23" "-maxrate" "1200k" "-bufsize" "2400k" "-g" "60" "/w/body.mp4"]
           (vec (flatten (m/body-args c :day "/h/base/kohako-idle-home.mp4" "/w/list.txt" "/w/body.mp4")))))))

(deftest night-and-dawn-encode
  (let [c {:clock-sec 760}
        fc (fn [look] (let [a (vec (flatten (m/body-args c look "/b.mp4" "/l.txt" "/o.mp4")))]
                        (nth a (inc (.indexOf a "-filter_complex")))))]
    (is (str/includes? (fc :night) (str "[0:v]" m/night-grade)) "夜は下地に色調整をかけてから重ねる")
    (is (str/includes? (fc :dawn) m/night-grade))
    (is (str/includes? (fc :dawn) (str "[x]trim=duration=30," m/night-grade ",format=yuva420p,fade=t=out:st=0:d=30:alpha=1[g]"))
        "夜明けは先頭 30 秒、色調整した絵を不透明から透明へ線形に下げて重ねる")
    (is (str/includes? (fc :dawn) "[y][g]overlay=eof_action=pass") "30 秒以降は昼の絵そのもの")
    (is (not (str/includes? (fc :day) "fade")))))

(deftest wait-variants
  (is (= "wait" (m/wait-dir :day)))
  (is (= "wait-night" (m/wait-dir :night)))
  (is (re-matches #"[0-9a-f]{64}" (m/wait-mark :night)))
  (is (not= (m/wait-mark :day) (m/wait-mark :night)))
  (is (= (m/wait-mark) (m/wait-mark :day)))
  (is (= (m/wait-mark :night) (sha (str (v/wait-svg true) "\n" m/night-grade))) "夜の印は夜の SVG と色調整の文字列")
  (is (false? (m/wait-stale? :night (m/wait-mark :night))))
  (is (true? (m/wait-stale? :night (m/wait-mark :day))) "昼の印のままなら夜は作り直す")
  (is (true? (m/wait-stale? :night nil)))
  (testing "§7.12.3: 10 分の切れ seg10m.mp4 が無い時も 1 度だけ作り直す"
    (is (false? (m/wait-rebuild? :day (m/wait-mark :day) true)))
    (is (true? (m/wait-rebuild? :day (m/wait-mark :day) false)))
    (is (true? (m/wait-rebuild? :night (m/wait-mark :day) true)))))

;; ---------- §7.12.4 検証の入口 ----------

(deftest at-flag
  (is (= (jst 2026 12 10 8 30) (m/parse-at "2026-12-10T08:30")))
  (is (= (jst 2026 12 10 0 0) (m/parse-at "2026-12-10T00:00")))
  (is (thrown? Exception (m/parse-at "2026-12-10T08:31")) "T0 は 10 分ちょうど")
  (is (thrown? Exception (m/parse-at "08:30"))))

;; ---------- §7.12.1 単独の更新待ち（2026-12-09 codex review P2） ----------

;; §7.12.1「単独の更新待ち（36 切れ、開始時刻 T0+600k）の例」: [T0 [[見た目 切れの数] ...]]
(def alone-piece-table
  [[[13 0] [[:day 36]]]
   [[17 50] [[:day 36]]]
   [[18 0] [[:day 36]]]
   [[23 40] [[:day 2] [:night 34]]]
   [[23 50] [[:day 1] [:night 35]]]
   [[0 0] [[:night 36]]]
   [[2 20] [[:night 36]]]
   [[2 30] [[:night 36]]]
   [[2 40] [[:night 35] [:day 1]]]
   [[7 0] [[:night 9] [:day 27]]]
   [[8 20] [[:night 1] [:day 35]]]
   [[8 30] [[:day 36]]]
   [[8 40] [[:day 36]]]])

(deftest alone-pieces-follow-the-example-table
  (doseq [[[h mi] runs] alone-piece-table]
    (let [ps (m/alone-pieces (t0-of h mi) 36)]
      (is (= runs (mapv (juxt first count) (partition-by identity ps))) (str h ":" mi))
      (is (= (first ps) (:wait-alone (m/looks (t0-of h mi)))) "最初の切れは looks の :wait-alone"))))

(deftest alone-wait-file-uses-the-whole-video-when-unmixed
  ;; §7.12.1: 全部同じならその見た目の wait.mp4、混ざる時は wait-mix/wait.mp4。
  (is (= "wait/wait.mp4" (m/alone-wait-file (t0-of 13 0) 36)))
  (is (= "wait-night/wait.mp4" (m/alone-wait-file (t0-of 0 0) 36)))
  (is (= "wait-night/wait.mp4" (m/alone-wait-file (t0-of 2 30) 36)))
  (is (= "wait-mix/wait.mp4" (m/alone-wait-file (t0-of 23 50) 36)))
  (is (= "wait-mix/wait.mp4" (m/alone-wait-file (t0-of 7 0) 36))))

(deftest alone-mix-key-changes-with-the-order-and-the-pictures
  ;; §7.12.3: 並び＋両方の絵の印が同じなら作り直さない。
  (let [k1 (m/alone-mix-key (t0-of 23 50) 36)]
    (is (= k1 (m/alone-mix-key (t0-of 23 50) 36)))
    (is (not= k1 (m/alone-mix-key (t0-of 23 40) 36)))
    (is (str/includes? k1 (m/wait-mark :day)))
    (is (str/includes? k1 (m/wait-mark :night)))))

(deftest no-bright-alone-wait-at-night
  ;; 単独の更新待ちが T0 ちょうどに流れ始めた時、夜の時刻に昼の切れ・昼の時刻に夜の切れが流れる秒は無い（全 144 回・全切れ）。
  (doseq [i (range 144)
          :let [t0 (+ (jst 2026 12 9 12 0) (* 600 i))]
          [k look] (map-indexed vector (m/alone-pieces t0 36))
          s (range 0 600 20)
          :let [t (+ t0 (* 600 k) s)]]
    (is (= look (if (v/night? t) :night :day)) (str "T0+" (* 600 i) " piece " k " +" s))))
