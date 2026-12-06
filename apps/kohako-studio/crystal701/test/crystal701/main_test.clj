(ns crystal701.main-test
  "BOXP-944 の配備で見えた事故: 並列の重ね絵の 1 枚が失敗すると、残りがまだ work/ に書いている間に
  現行の書き出しへ戻ろうとして work/ の削除が DirectoryNotEmpty で落ち、現行の動画も作れなかった
  （spec §7.7「失敗したら現行の画面」）。並列の描画は、失敗しても全部が終わってから例外を返すこと。"
  (:require [clojure.test :refer [deftest is]]
            [crystal701.main :as m]))

(deftest pmap-all-waits-for-every-task-before-throwing
  (let [started (atom 0) done (atom 0)
        ex (try (m/pmap-all (fn [i]
                              (swap! started inc)
                              (if (zero? i)
                                (throw (ex-info "boom" {}))
                                (do (Thread/sleep 200) (swap! done inc) i)))
                            (range 20))
                nil
                (catch Exception e e))]
    (is (= "boom" (ex-message ex)) "最初の失敗をそのまま返す")
    (is (pos? @done))
    (is (= (dec @started) @done) "例外を返す時には、始めた他の描画が全部終わっている")
    (Thread/sleep 300)
    (is (= (dec @started) @done) "例外の後に新しい描画を始めない")))

(deftest pmap-all-keeps-order
  (is (= [0 2 4 6] (m/pmap-all #(* 2 %) (range 4)))))

(deftest pmap-all-bounds-concurrency
  (let [now (atom 0) peak (atom 0)
        width (+ 2 (.availableProcessors (Runtime/getRuntime)))]
    (m/pmap-all (fn [_] (let [c (swap! now inc)] (swap! peak max c) (Thread/sleep 20) (swap! now dec)))
                (range (* 3 width)))
    (is (<= @peak width) "同時に動くのは CPU 数 + 2 まで（--seconds の 760 枚でも resvg を一度に起こさない）")))

(deftest read-news-takes-only-a-map
  ;; spec §7.8.1: 中継が読めない・形が違う → 候補なし
  (is (= {:news []} (m/read-news "{:news []}")))
  (is (nil? (m/read-news "")))
  (is (nil? (m/read-news "[1 2]")))
  (is (nil? (m/read-news "{:a")))
  (is (= {:a nil} (m/read-news "{:a #x 1}")) "タグ付きの値は読まない"))

(deftest plan-output-carries-the-paper
  ;; §7.8.1・7.8.4: 中継は紙（S・候補の行・最近の見出し）を家の BFF に送るので、:write の時は紙を標準出力に載せる。
  (let [p {:action :write :pending {:slot 100 :created 1 :news [{:n 1 :line "1. ギガジン・12月4日: a" :link "https://gigazine.net/a"}]
                                    :recent ["前"] :seen-before #{} :recent-before []}}]
    (is (= {:action :write :slot 100 :news ["1. ギガジン・12月4日: a"] :recent ["前"]} (m/plan-output p))))
  (is (= {:action :no-news} (m/plan-output {:action :no-news :store {:status :ok}}))))

(deftest overlays-are-one-static-face
  ;; spec §7.10.1: 時計区間は最初から最後まで同じ画面。替わるのは分の変わり目の時計だけ。面の切り替えも締切も無い。
  (let [t0 1796529600
        card (m/overlays t0 760 {:line1 "ゲーム ・ 4Gamer 12月6日" :card {:name "a" :what "b"}} false)
        clock (m/overlays t0 760 nil false)]
    (is (= 13 (count card) (count clock)))
    (is (= 760 (reduce + (map :dur card)) (reduce + (map :dur clock))))
    (is (every? #(= :card (:kind %)) card) "札は 0〜760 秒ずっと出したまま")
    (is (every? #(= :clock (:kind %)) clock) "札が無ければずっと時計だけ")
    (is (= [t0 (+ t0 60) (+ t0 120)] (map :at (take 3 card))) "分の変わり目で切る")
    (is (= #{:card} (set (map :kind (filter #(>= (- (:at %) t0) 510) card)))) "510 秒より後も札（締切は無い）"))
  (let [s (m/overlays 1796529600 760 nil true)]
    (is (= 760 (count s)) "--seconds は 1 秒ごと")
    (is (every? #(= :clock (:kind %)) s))))

(deftest wait-video-is-rebuilt-when-its-picture-changed
  ;; spec §7.10.3: 作った時の絵の印が今の絵と違う・無い時だけ作り直す。
  (is (true? (m/wait-stale? nil)) "印が無い（改訂より前に作った動画）")
  (is (true? (m/wait-stale? "0000")))
  (is (false? (m/wait-stale? (m/wait-mark))))
  (is (false? (m/wait-stale? (str (m/wait-mark) "\n"))) "末尾の改行は無視")
  (is (re-matches #"[0-9a-f]{64}" (m/wait-mark))))
