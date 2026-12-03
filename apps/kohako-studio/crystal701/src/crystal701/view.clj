(ns crystal701.view
  "BOXP-888: 計測値・Task Board 投影 → Crystal701 の重ね絵（SVG）。副作用なし。
  状態の判定は apps/kohako-studio/bff/src/status.ts の parseQuota・parseBoard と同じ決まり。"
  (:require [clojure.string :as str])
  (:import [java.time Instant ZoneId]))

;; ---------- 計測値（Prometheus テキスト） ----------

(def ^:private labels-allowed
  {"provider" #{"claude" "codex" "antigravity"}
   "limit" #{"five_hour" "seven_day" "seven_day_overage_included" "primary" "gemini_5h" "gemini_weekly"
             "3p_5h" "3p_weekly" "gemini_argon_wtu_weekly"}
   "name" #{"shared_5h" "shared_7d" "fable_7d" "primary" "gemini_5h" "gemini_7d" "claude_gpt_5h"
            "claude_gpt_7d" "argon_7d"}
   "window" #{"5h" "7d"}
   "status" #{"allowed" "allowed_warning" "rejected"}
   "state" #{"ok" "no_snapshot" "parse_error" "not_installed" "timeout" "auth_required" "unsupported_auth"
             "command_failed" "invalid_output"}})

(defn- parse-labels [s]
  (when s
    (reduce (fn [acc part]
              (let [[_ k v] (re-matches #"\s*([a-z_]+)=\"([^\"\\]*)\"\s*" part)]
                (if (and k (contains? (labels-allowed k) v) (not (contains? acc k)))
                  (assoc acc k v)
                  (reduced nil))))
            {} (str/split s #","))))

(defn parse-metrics
  "ai_subscription_* の行だけ読む。1 行も無ければ例外（status.ts と同じ）。許されないラベルの行は捨てる。"
  [text]
  (let [lines (->> (str/split-lines (or text ""))
                   (map str/trim)
                   (filter #(str/starts-with? % "ai_subscription_")))]
    (when (empty? lines) (throw (ex-info "no subscription metrics" {})))
    (vec (for [l lines
               :let [[_ metric lbl v] (or (re-matches #"(ai_subscription_[a-zA-Z0-9_]+)(?:\{([^}]*)\})?\s+(\S+)(?:\s+\d+)?" l)
                                          (throw (ex-info "invalid metrics" {})))
                     labels (if lbl (parse-labels lbl) {})
                     value (parse-double v)]
               :when (and labels value (Double/isFinite value))]
           {:metric metric :labels labels :value value}))))

(def ^:private window-keys
  {"shared_5h" ["claude" "five_hour"]
   "shared_7d" ["claude" "seven_day"]
   "fable_7d" ["claude" "seven_day_overage_included"]
   "primary" ["codex" "primary"]
   ;; BOXP-944: 便りを書く Hydrogen の枠（Gemini 群）。列の表示には使わない
   "gemini_5h" ["antigravity" "gemini_5h"]
   "gemini_7d" ["antigravity" "gemini_weekly"]})

(defn window-state
  "1 つの窓の状態。status.ts の parseQuota と同じ順の判定。now-ms はミリ秒。"
  [samples name now-ms]
  (let [[provider limit] (window-keys name)
        match {"provider" provider "limit" limit "name" name}
        hit? (fn [s] (every? (fn [[k v]] (= v (get-in s [:labels k]))) match))
        get* (fn [m] (:value (first (filter #(and (= (:metric %) (str "ai_subscription_" m)) (hit? %)) samples))))
        present (get* "window_present")
        series (filter #(and (str/starts-with? (:metric %) "ai_subscription_window_") (hit? %)) samples)
        value (get* "window_used_percent")
        reset (get* "window_resets_at_seconds")
        observed (get* "window_observed_timestamp_seconds")
        expired (get* "window_expired")
        status (some #(when (and (= (:metric %) "ai_subscription_window_status") (== 1 (:value %)))
                        (get-in % [:labels "status"])) series)]
    {:name name
     :used value
     :reset reset
     :state (cond
              (and present (== present 0)) :not_provided
              (empty? series) :unobserved
              (or (and expired (== expired 1)) (and reset (<= (* reset 1000) now-ms))) :expired
              (= status "rejected") :exhausted
              (nil? observed) (if (or value status) :freshness_unknown :unobserved)
              (< (* observed 1000) (- now-ms 86400000)) :stale
              (or (= status "allowed_warning") (and value (>= value 90))) :near_limit
              value :ok
              :else :unobserved)}))

(defn parse-quota
  "計測テキスト → {窓名 窓}。metrics_file_present=0 は例外。"
  [text now-ms]
  (let [samples (parse-metrics text)
        fp (some #(when (= (:metric %) "ai_subscription_metrics_file_present") (:value %)) samples)]
    (when (and fp (== fp 0)) (throw (ex-info "subscription metrics file missing" {})))
    (into {} (for [n (keys window-keys)] [n (window-state samples n now-ms)]))))

;; ---------- Task Board 投影 ----------

(defn parse-board
  "kohako-board/v1 → {担当 件数}。In Progress を ID で 1 回だけ数え、担当の食い違いは \"unknown\"。"
  [data]
  (when-not (and (map? data)
                 (= "kohako-board/v1" (get data "schema"))
                 (string? (get data "generatedAt"))
                 (integer? (get data "total"))
                 (sequential? (get data "items"))
                 (every? #(and (map? %) (string? (get % "lane"))) (get data "items")))
    (throw (ex-info "invalid board" {})))
  (let [unique (reduce (fn [m item]
                         (let [id (get item "id")
                               a (get item "assignee")
                               a (if (and (string? a) (not (str/blank? a))) (str/trim a) "unknown")]
                           (if (and (= "In Progress" (get item "lane")) (string? id) (re-matches #"BOXP-\d+" id))
                             (if-let [old (m id)]
                               (assoc m id (if (= old a) old "unknown"))
                               (assoc m id a))
                             m)))
                       {} (get data "items"))]
    (frequencies (vals unique))))

;; ---------- runner の列 ----------

(def runners
  [{:label "Opus" :agents #{"claude-opus"} :windows ["shared_5h" "shared_7d"]}
   {:label "Fable" :agents #{"claude-fable" "fable"} :windows ["shared_5h" "shared_7d" "fable_7d"]}
   {:label "Codex" :agents #{"codex" "codex-sol" "codex-sol-xhigh" "codex-astra"} :windows ["primary"]}])

(defn- remain-of [used] (-> (- 100 used) Math/round long (max 0) (min 100)))

(defn runner-quota
  "列の残り。{:q :ok|:near|:out|:stale|:unknown :remain n|nil}"
  [quota windows]
  (if (nil? quota)
    {:q :unknown :remain nil}
    (let [ws (keep quota windows)
          known (filter #(and (:used %) (#{:ok :near_limit :stale :expired :freshness_unknown} (:state %))) ws)]
      (cond
        (some #(= :exhausted (:state %)) ws) {:q :out :remain 0}
        (empty? known) {:q :unknown :remain nil}
        :else (let [w (apply min-key #(remain-of (:used %)) known)]
                {:remain (remain-of (:used w))
                 :q (case (:state w) :near_limit :near :ok :ok :stale)})))))

(def zone (ZoneId/of "Asia/Tokyo"))
(def wdays ["月" "火" "水" "木" "金" "土" "日"])

(defn- zdt [epoch-sec] (.atZone (Instant/ofEpochSecond epoch-sec) zone))
(defn hhmm [epoch-sec] (let [z (zdt epoch-sec)] (format "%02d:%02d" (.getHour z) (.getMinute z))))
(defn hhmmss [epoch-sec] (let [z (zdt epoch-sec)] (format "%02d:%02d:%02d" (.getHour z) (.getMinute z) (.getSecond z))))
(defn date-label [epoch-sec]
  (let [z (zdt epoch-sec)]
    (format "%d月%d日 %s" (.getMonthValue z) (.getDayOfMonth z) (wdays (dec (.getValue (.getDayOfWeek z)))))))

(defn status-view
  "quota・board は取れない時 nil。fetched-sec は読んだ時刻（秒）。"
  [quota board fetched-sec]
  (let [cols (mapv (fn [{:keys [label agents windows]}]
                     (merge {:name label
                             :work (when board (reduce + 0 (map #(get board % 0) agents)))}
                            (runner-quota quota windows)))
                   runners)
        known (into #{} (mapcat :agents) runners)
        other (when board (reduce + 0 (keep (fn [[a n]] (when-not (known a) n)) board)))]
    {:runners cols
     :other (when (and other (pos? other)) other)
     :asof (if (and (nil? quota) (nil? board)) "状態 取得できません" (str (hhmm fetched-sec) " 時点"))
     :stale (and (nil? quota) (nil? board))}))

(defn wait-view []
  {:date "時計は更新待ち" :clock nil :asof "状態も更新待ち" :stale true
   :runners (mapv (fn [{:keys [label]}] {:name label :work nil :remain nil :q :unknown}) runners)})

(defn cell-text
  "列の 2 行目・3 行目の文字（記号つき）。"
  [{:keys [work remain q]}]
  {:work (cond (nil? work) "作業 —" (pos? work) (str "作業 " work) :else "待機")
   :remain (case q
             :out "枠切れ"
             :unknown "残 —"
             :near (str "▲残 " remain "%")
             :stale (str "古 残 " remain "%")
             (str "残 " remain "%"))})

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

(def col {:ok "#ffffff" :near "#ffd36b" :out "#ff9db5" :stale "#c9c2dc" :unknown "#c9c2dc"})

(defn esc [s] (-> (str s) (str/replace "&" "&amp;") (str/replace "<" "&lt;") (str/replace ">" "&gt;")))

(def ^:private rows
  "下の帯の配置（spec §1 配置）。701 の実効表示に収まるよう、全部を中心から r≤165 に置く。
  1 runner 1 行: 名前（左）・作業（中）・残り（右）、行の下に残りの割合の細い横ゲージ。"
  {:x0 122 :x-work 180 :x1 358 :ys [292 318 344] :fs 18 :asof-y 371})

(defn- row [r y]
  (let [{:keys [x0 x-work x1 fs]} rows
        c (col (:q r))
        {:keys [work remain]} (cell-text r)
        fill (if (or (nil? (:remain r)) (= :out (:q r))) 0 (/ (:remain r) 100.0))
        [mark body] (if-let [[_ m b] (re-matches #"([▲古]) ?(.*)" remain)] [m b] [nil remain])
        gy (+ y 5) gw (- x1 x0)]
    (str "<rect x=\"" x0 "\" y=\"" gy "\" width=\"" gw "\" height=\"3\" rx=\"1.5\" fill=\"#ffffff\" fill-opacity=\".18\""
         (when (nil? (:remain r)) " stroke=\"#c9c2dc\" stroke-opacity=\".5\" stroke-width=\".8\" stroke-dasharray=\"2 4\"") "/>"
         (when (pos? fill)
           (format "<rect x=\"%d\" y=\"%d\" width=\"%.1f\" height=\"3\" rx=\"1.5\" fill=\"%s\"/>" x0 gy (* gw fill) c))
         "<g filter=\"url(#sh)\">"
         "<text x=\"" x0 "\" y=\"" y "\" text-anchor=\"start\" font-family=\"Rajdhani\" font-weight=\"700\" font-size=\"" (+ fs 2) "\" fill=\"#f6d98f\" letter-spacing=\".5\">" (esc (:name r)) "</text>"
         "<text x=\"" x-work "\" y=\"" y "\" text-anchor=\"start\" font-family=\"BIZ UDPGothic\" font-weight=\"" (if (and (:work r) (pos? (:work r))) 700 400)
         "\" font-size=\"" fs "\" fill=\"" (if (nil? (:work r)) (col :unknown) "#fff") "\">" (esc work) "</text>"
         "<text x=\"" x1 "\" y=\"" y "\" text-anchor=\"end\" font-family=\"BIZ UDPGothic\" font-weight=\"700\" font-size=\"" fs "\" fill=\"" c "\">"
         (when mark (str "<tspan font-size=\"13\">" mark " </tspan>")) (esc body) "</text></g>")))

(defn frame
  "重ね絵の共通部分（下地の暗がり・日付・時計）。閉じタグなし。残り枠の面と便りの面（crystal701.telop）で同じもの。"
  [d]
  (str "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"480\" height=\"480\" viewBox=\"0 0 480 480\"><defs>"
       "<clipPath id=\"disc\"><circle cx=\"240\" cy=\"240\" r=\"240\"/></clipPath>"
       "<linearGradient id=\"top\" x1=\"0\" y1=\"0\" x2=\"0\" y2=\"1\"><stop offset=\"0\" stop-color=\"#150d30\" stop-opacity=\".72\"/><stop offset=\"1\" stop-color=\"#150d30\" stop-opacity=\"0\"/></linearGradient>"
       "<linearGradient id=\"bot\" x1=\"0\" y1=\"0\" x2=\"0\" y2=\"1\"><stop offset=\"0\" stop-color=\"#150d30\" stop-opacity=\"0\"/><stop offset=\".14\" stop-color=\"#150d30\" stop-opacity=\".80\"/><stop offset=\"1\" stop-color=\"#150d30\" stop-opacity=\".93\"/></linearGradient>"
       "<filter id=\"sh\" x=\"-20%\" y=\"-20%\" width=\"140%\" height=\"140%\"><feDropShadow dx=\"0\" dy=\"1\" stdDeviation=\"2.2\" flood-color=\"#0c0620\" flood-opacity=\".9\"/></filter></defs>"
       "<g clip-path=\"url(#disc)\"><rect x=\"0\" y=\"0\" width=\"480\" height=\"118\" fill=\"url(#top)\"/>"
       "<path d=\"M0 246 Q240 282 480 246 L480 480 L0 480Z\" fill=\"url(#bot)\"/>"
       "<path d=\"M92 268 Q240 282 388 268\" stroke=\"#f3d58a\" stroke-opacity=\".55\" stroke-width=\"1.2\" fill=\"none\"/></g>"
       "<g text-anchor=\"middle\" filter=\"url(#sh)\">"
       "<text x=\"240\" y=\"33\" font-family=\"BIZ UDPGothic\" font-weight=\"700\" font-size=\"17\" fill=\"#fff\" letter-spacing=\"1\">" (esc (:date d)) "</text>"
       "<text x=\"240\" y=\"90\" font-family=\"Rajdhani\" font-weight=\"600\" font-size=\"72\" fill=\"#fff\" letter-spacing=\"3\">" (esc (or (:clock d) "--:--")) "</text>"
       (when (:seconds d)
         (str "<text x=\"240\" y=\"150\" font-family=\"Rajdhani\" font-weight=\"700\" font-size=\"56\" fill=\"#ffd36b\">" (esc (:seconds d)) "</text>"))
       "</g>"))

(defn svg
  "d = {:date :clock :seconds :asof :stale :other :runners}"
  [d]
  (str (frame d)
       (apply str (map row (:runners d) (:ys rows)))
       "<g text-anchor=\"middle\" filter=\"url(#sh)\"><text x=\"240\" y=\"" (:asof-y rows) "\" font-family=\"BIZ UDPGothic\" font-weight=\"700\" font-size=\"14\" fill=\""
       (if (:stale d) (col :near) "#fff") "\">" (esc (:asof d)) (when (:other d) (str "・ほか" (:other d))) "</text></g></svg>"))
