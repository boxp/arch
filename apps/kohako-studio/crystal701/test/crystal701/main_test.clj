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

(deftest telop-segments-follow-the-card-cycle
  ;; spec §7.9.4: 札 20 秒 → 返事待ち 6 秒 → 残り枠 10 秒。分の変わり目でも同じ面のまま切る（時計だけ替わる）。
  (let [c {:clock-sec 760 :swap-sec 600 :lead-max 90}
        segs (m/telop-segments c [{:kind :card :sec 20} {:kind :reply :count 1 :sec 6}])
        at (fn [t] (:key (last (filter #(<= (:a %) t) segs))))]
    (is (= 760 (reduce + (map :dur segs))))
    (is (= [[0 :card] [0 :reply] [0 :quota] [0 :card] [0 :reply]] (map :key (take 5 segs))))
    (is (= [0 20 26 36 56] (map :a (take 5 segs))))
    (is (= [60 :reply] (at 60)) "56〜62 の返事待ちは 60 秒で切れて、時計の分だけ替わる")
    (is (= [420 :card] (at 468)) "最後の札は 468 秒から")
    (is (= [480 :reply] (at 493)))
    (is (every? #(= :quota (second (:key %))) (filter #(>= (:a %) 494) segs)) "494 秒より後は残り枠だけ"))
  (let [segs (m/telop-segments {:clock-sec 760 :swap-sec 600 :lead-max 90} [{:kind :card :sec 20}])]
    (is (= [[0 :card] [0 :quota] [0 :card]] (map :key (take 3 segs))))
    (is (not-any? #(= :reply (second (:key %))) segs))
    (is (every? #(= :quota (second (:key %))) (filter #(>= (:a %) 500) segs)))))
