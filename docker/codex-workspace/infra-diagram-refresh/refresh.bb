#!/usr/bin/env bb
;; インフラ図の定期更新の受け口。agent を起動せず、差分か異常の新しい回ごとに、その回の未割当の差分だけで Task Board のチケットを 1 枚作る。
;; 公開 IaC の比較は boxp/arch の scheduled workflow、live metadata の比較はここで行う。live の値は vault の外へ出さない。
;; usage: refresh.bb tick | status | accept --ticket BOXP-N | iac-baseline --ticket BOXP-N --facts F --baseline B --out O | live-candidate --ticket BOXP-N SNAPSHOT.json | seed-live SNAPSHOT.json | mark-published BOXP-N
(require '[babashka.fs :as fs]
         '[babashka.process :refer [shell process]]
         '[cheshire.core :as json]
         '[clojure.edn :as edn]
         '[clojure.string :as str])

(def here (str (fs/parent (fs/absolutize *file*))))
(load-file (str here "/iac_facts.bb"))

(def repo "boxp/arch")
(def workflow "schedule-infra-diagram-refresh.yml")
(def artifact "infra-diagram-refresh-result")
(defn env [k d] (or (System/getenv k) d))
(defn vault [] (env "CODEX_TASK_BOARD_VAULT" "/home/boxp/Documents/obsidian-headless/BOXP"))
(defn root [] (env "INFRA_DIAGRAM_REFRESH_ROOT" (str (fs/path (vault) "Infrastructure" "Infra Diagram Refresh"))))
(defn state-path [] (str (fs/path (root) "state.edn")))
(defn live-baseline-path [] (str (fs/path (root) "live-baseline.json")))
(defn live-candidate-path [] (str (fs/path (root) "live-candidate.json")))
(defn rules [] (edn/read-string (slurp (env "INFRA_DIAGRAM_REFRESH_RULES" (str here "/rules.edn")))))
(defn helper [] (env "TASK_BOARD_HELPER" (str (fs/path (System/getProperty "user.home") ".claude/skills/obsidian-task-board/bin/task-board.bb"))))
(defn assignee [] (env "INFRA_DIAGRAM_REFRESH_ASSIGNEE" "codex"))
(defn now [] (java.time.Instant/parse (env "INFRA_DIAGRAM_REFRESH_NOW" (str (java.time.Instant/now)))))
(defn hours-since
  ([iso] (hours-since iso (now)))
  ([iso at] (when (and iso at) (/ (.getSeconds (java.time.Duration/between (java.time.Instant/parse iso) at)) 3600.0))))

;; 週 1 回 (BOXP-1106)。CI は月曜 03:17 JST の定期 run、live は定期 run を読んだ tick で集める。
;; live-fallback-hours は定期 run が来ない週の予備の間隔、ci-stale-hours は 7 日 + 36 時間。試験は日次の値で上書きする。
(defn hours-env
  "閾値の上書きは有限の正の 10 進数だけ。空、非数値、NaN、Infinity、接尾辞付き、0 以下は変数名を含むエラーで止める。"
  [k d]
  (let [v (env k d)
        x (when (re-matches #"[0-9]+(\.[0-9]+)?" v) (parse-double v))]
    (if (and x (Double/isFinite x) (pos? x))
      x
      (throw (ex-info (str k " must be a finite positive number of hours, got " (pr-str v)) {})))))
(defn live-fallback-hours [] (hours-env "INFRA_DIAGRAM_REFRESH_LIVE_FALLBACK_HOURS" "192"))
(defn ci-stale-hours [] (hours-env "INFRA_DIAGRAM_REFRESH_CI_STALE_HOURS" "204"))
;; 未完了の定期 run が一覧に見えている間、予備の live 比較を待つ上限 (BOXP-1106 TD-03)
(def live-fallback-grace-hours 24)
(def live-failures-before-report 3)
(def max-tickets-per-key 2)

(defn read-state []
  (if (fs/exists? (state-path)) (edn/read-string (slurp (state-path))) {:schema 1}))

(defn write-state!
  "途中で止まっても読みかけの state を残さないよう、別名で書いてから置き換える。"
  [s]
  (fs/create-dirs (root))
  (let [tmp (str (state-path) ".tmp")]
    (spit tmp (with-out-str (clojure.pprint/pprint s)))
    (fs/move tmp (state-path) {:replace-existing true :atomic-move true}))
  s)

(defn sh [& args]
  (let [r (apply shell {:out :string :err :string :continue true} args)]
    (when-not (zero? (:exit r))
      (throw (ex-info (str (first args) " failed") {:exit (:exit r) :stderr (:err r)})))
    (:out r)))

;; ── 差分の材料: CI の結果
(defn valid-run? [r]
  (and (= "main" (:headBranch r)) (#{"schedule" "workflow_dispatch"} (:event r)) (= "completed" (:status r))))

;; 一覧の上限 (1000) より多く持ち、一覧に出る読み済み run を集合から落とさない
(def max-seen-runs 2000)
(def run-list-first-limit 30)
(defn run-list-max-limit [] (parse-long (env "INFRA_DIAGRAM_REFRESH_RUN_LIST_MAX" "1000")))

(defn list-runs [limit]
  (json/parse-string
   (sh "gh" "run" "list" "-R" repo "--workflow" workflow "--branch" "main" "--limit" (str limit)
       "--json" "databaseId,conclusion,status,event,headBranch,createdAt,headSha,url")
   true))

(defn scan-floor
  "一覧をどこまで遡るか。未完了だった最小の run ID、無ければ前回見た最大 ID の次。
  読んだかどうかは ID の集合で判定し、floor は取得件数を決めるだけに使う。"
  [ci]
  (or (:scan-floor ci)
      (some->> (seq (:seen-run-ids ci)) (apply min))
      (some-> (:run-id ci) inc)))

(defn unseen-runs
  "まだ読んでいない完了 run を古い順に返す。読取位置は ID の大小ではなく、未完了の最小 ID (floor) と読んだ ID の集合で持つ。
  停止中に多くの run が完了しても、floor まで遡れるよう取得件数を増やして読む。上限でも届かなければ :gap で報告する。"
  [ci]
  (let [seen (set (:seen-run-ids ci))
        ;; 集合も floor も持つ前の state は、記録された最後の ID までを読んだものとみなす
        legacy (when (and (empty? seen) (nil? (:scan-floor ci))) (:run-id ci))
        floor (scan-floor ci)
        cap (run-list-max-limit)
        [runs limit] (loop [limit run-list-first-limit]
                       (let [rs (list-runs limit)
                             reached? (or (nil? floor) (< (count rs) limit)
                                          (some #(<= (:databaseId %) floor) rs))]
                         (if (or reached? (>= limit cap)) [rs limit] (recur (min cap (* 2 limit))))))
        reached? (or (nil? floor) (< (count runs) limit) (some #(<= (:databaseId %) floor) runs))
        mine (filter #(and (= "main" (:headBranch %)) (#{"schedule" "workflow_dispatch"} (:event %))) runs)
        pending (remove #(= "completed" (:status %)) mine)
        ids (map :databaseId runs)
        ;; 次に遡る位置: 未完了の run があればその最小 ID、無ければ今回見た最大 ID の次
        next-floor (cond (seq pending) (apply min (map :databaseId pending))
                         (seq ids) (inc (apply max ids))
                         :else floor)]
    {:runs (->> mine
                (filter valid-run?)
                (remove #(contains? seen (:databaseId %)))
                (filter #(or (nil? legacy) (> (:databaseId %) legacy)))
                (sort-by :databaseId))
     ;; 一覧に出ていなかった小さい ID の run が未完了で現れたら、そこまで floor を戻す
     :floor (if (or (nil? floor) (seq pending)) next-floor (max floor next-floor))
     ;; 未完了の定期 run が見えている間は、予備の live 比較を待つ (BOXP-1106)
     :scheduled-pending? (boolean (some #(= "schedule" (:event %)) pending))
     :gap (when-not reached?
            {:kind "ci" :key "ci:run-backlog"
             :detail (str "gh run list の " limit " 件で run " floor " まで遡れず、run "
                          (apply min ids) " より古い未読 run を読んでいない。workflow の run 一覧を確認する")})}))

;; Ingress の backend の事実は host の * と ->接続先 を含む
(def safe-fact-re #"[A-Za-z0-9._:/@+=*>\-]{1,300}")

;; NetworkPolicy の selector と port 一覧だけに必要な記号を許す。
(def netpol-fact-re #"lolice:netpol:[A-Za-z0-9._:/@+=*\-\[\]' ;,!()&]+")
(defn safe-fact? [x]
  (and (string? x) (<= (count x) 300)
       (or (re-matches safe-fact-re x) (re-matches netpol-fact-re x))))

(defn sanitize-ci-result
  "public repo の artifact は機械の出力でも入力として疑い、形の合う事実だけを渡す。"
  [r]
  (let [ru (rules)
        facts (fn [xs] (vec (filter #(and (safe-fact? %) (not (excluded? ru %))) xs)))]
    {:status (when (#{"no-change" "changed" "anomaly"} (:status r)) (:status r))
     :simulated (true? (:simulated r))
     ;; 自由文を票へ渡さない
     :reason (let [x (str (:reason r))] (when (re-matches #"[A-Za-z0-9 ._:,/=-]{1,200}" x) x))
     :added (facts (:added r))
     :removed (facts (:removed r))
     ;; 形が合わない差分を黙って消さず、件数を票へ出して workflow run の確認へつなげる
     :rejected (count (remove safe-fact? (concat (:added r) (:removed r))))
     ;; 省いた差分の中身は渡さず、同じ中身かどうかだけを票の担当の項目にする
     :rejected-key (let [xs (remove safe-fact? (concat (:added r) (:removed r)))]
                     (when (seq xs) (subs (sha256 (pr-str (vec (sort (map str xs))))) 0 16)))
     :new_categories (facts (:new_categories r))
     :fingerprint (when (and (string? (:fingerprint r)) (re-matches #"[0-9a-f]{64}" (:fingerprint r))) (:fingerprint r))}))

(defn download-result [run-id]
  (let [dir (str (fs/create-temp-dir))]
    (try
      (sh "gh" "run" "download" (str run-id) "-R" repo "-n" artifact "-D" dir)
      (sanitize-ci-result (json/parse-string (slurp (str (fs/path dir "result.json"))) true))
      (catch Exception _ nil)
      (finally (fs/delete-tree dir)))))

(defn max-iso [a b] (cond (nil? a) b (nil? b) a (pos? (compare a b)) a :else b))

(defn observe-run
  "1 つの run の結果を state の :ci へ反映する。:input-run-id は canary を除き最も新しく作られた run で、差分の :result はその run のもの。
  この tick で読んだ失敗は :batch-failure に残し、同じ tick の後の成功で消さない。"
  [s run]
  (let [id (:databaseId run)
        res (download-result id)
        ;; 失敗した simulate は canary ではなく失敗として扱う
        simulated (and (:simulated res) (= "success" (:conclusion run)))
        ok (and (= "success" (:conclusion run)) (#{"no-change" "changed"} (:status res)))
        ;; 後から完了した古い run の結果で、新しい run の差分を巻き戻さない
        newest? (let [cur (get-in s [:ci :input-run-id])] (or (nil? cur) (> id cur)))
        ;; 比較結果は成功した比較のうち最も新しい run のもの。新しい run が失敗して比較できなかった後に完了した古い run の
        ;; 成功は、記録中の比較より新しければ比較結果にする (解消済みの差分を古い比較のまま再起票しない)。失敗の報告は残す。
        newer-result? (let [cur (get-in s [:ci :result-run-id])] (or (nil? cur) (> id cur)))
        base {:run-id id :run-url (:url run) :run-at (:createdAt run) :head (:headSha run)
              :conclusion (:conclusion run) :api-error nil}
        input (assoc base :input-run-id id :new? true)
        s (-> s
              (update-in [:ci :seen-run-ids] #(vec (take-last max-seen-runs (sort (distinct (conj (vec %) id))))))
              (cond-> (not simulated) (assoc-in [:ci :new-input?] true))
              ;; 定期 run を読んだ tick で live も集め、同じ回にする (BOXP-1106)。canary では集めない
              (cond-> (and (not simulated) (= "schedule" (:event run))) (assoc-in [:ci :scheduled-read?] true)))]
    (cond
      simulated
      (cond-> (assoc-in s [:ci :canary] (assoc base :status (:status res) :seen-at (str (now))))
        newest? (assoc-in [:ci :run-id] id))
      ok
      (cond-> (update-in s [:ci :last-success-at] max-iso (:createdAt run))
        true (assoc-in [:ci :compared] {:result res :run-id id :run-at (:createdAt run) :newest? newer-result?})
        newer-result? (update :ci merge {:result res :result-run-id id :result-run-at (:createdAt run)})
        newest? (update :ci merge input {:failure (get-in s [:ci :batch-failure])}))
      ;; 比較できなかった run は前の差分が解消した証拠にならないので、:result は残す
      :else
      (let [failure {:kind "ci" :detail (str "run " id " conclusion=" (:conclusion run) " status=" (:status res) " " (:reason res))
                     :key (str "ci:" (:conclusion run) ":" (:status res))}]
        (cond-> (-> s
                    (assoc-in [:ci :failure] failure)
                    (assoc-in [:ci :batch-failure] failure))
          newest? (update :ci merge input))))))

(defn observe-ci
  "未読の run を古い順に一度ずつ読み、state の :ci を進める。新しい run が無ければ何も変えない。
  :new-input? は canary 以外の run を 1 つ以上読んだときだけ真になる。
  on-compared は成功した比較の run ごとに (on-compared state view newest?) で呼び、返した state で続ける。
  view はその run の比較だけを表す state (同じ tick の他の run の結果や失敗を混ぜない)。後から完了した古い run (newest? が偽) も呼ぶ。"
  [s & [on-compared]]
  (try
    (let [{:keys [runs floor gap scheduled-pending?]} (unseen-runs (:ci s))
          s (update s :ci assoc :api-error nil :new-input? false :batch-failure nil :scheduled-read? false
                    :scheduled-pending? scheduled-pending?)
          ;; 遡れなかった run は黙って捨てず、収集の異常として依頼へ回す。同じ tick の後の成功でも消さない。
          s (cond-> s gap (update :ci assoc :failure gap :batch-failure gap :new-input? true))]
      (-> (reduce (fn [s run]
                    (let [s' (observe-run (update s :ci dissoc :compared) run)
                          c (get-in s' [:ci :compared])]
                      ;; 成功した比較の run ごと。前の tick で新しい run の失敗を読んだ後に完了した古い run も、その run の比較で確かめる。
                      ;; 同じ tick で先に読んだ失敗は通知用で、この比較の残りではない。
                      (if (and on-compared c)
                        (on-compared s' (update s' :ci merge {:result (:result c) :result-run-id (:run-id c)
                                                              :result-run-at (:run-at c) :failure gap})
                                     (:newest? c))
                        s')))
                  s runs)
          (update :ci dissoc :batch-failure :compared)
          (assoc-in [:ci :scan-floor] floor)))
    (catch Exception e
      ;; 前の tick の :new-input? を持ち越して、同じ差分を再び依頼へ回さない
      (update s :ci assoc :new-input? false :scheduled-read? false :api-error (str (ex-message e) " " (:stderr (ex-data e)))))))

(defn ci-stale-failure
  "at の時点で CI の成功が途絶えているか。at が無ければ判断しない。"
  ([s] (ci-stale-failure s (now)))
  ([s at]
  (let [from (or (get-in s [:ci :last-success-at]) (get s :started-at))
        h (hours-since from at)]
    (when (and h (> h (ci-stale-hours)))
      {:kind "ci-stale" :detail (str "最後に成功した run から " (long h) " 時間") :key "ci-stale"}))))

;; ── 差分の材料: live metadata
(defn normalize-live
  "時刻、Pod の置き場、同期状態、IP、容量、一時的な up や tunnel の数は図の構造ではないので落とす。replicas は動いているかどうかだけ残す。"
  [snap]
  (let [nsn #(str (:ns %) "/" (:name %))
        p (fn [prefix xs] (map #(str "live:" prefix ":" %) xs))]
    (->> (concat
          (p "app" (map :name (:applications snap)))
          (p "appset" (:applicationsets snap))
          (p "ns" (:namespaces snap))
          (p "wl" (map (fn [w] (str (:kind w) ":" (nsn w) ":" (if (= 0 (:replicas w)) "stopped" "running"))) (:workloads snap)))
          (p "svc" (map (fn [x] (str (nsn x) ":" (:type x))) (:services snap)))
          (p "node" (map (fn [n] (str (:name n) ":" (:arch n) ":" (if (:cp n) "cp" "worker") ":" (or (:gpuWorker n) "-"))) (:nodes snap)))
          (p "pvc" (map (fn [x] (str (nsn x) ":" (:sc x))) (:pvcs snap)))
          (p "es" (map (fn [x] (str (nsn x) ":" (:store x))) (:externalsecrets snap)))
          (p "mon" (map (fn [x] (str (:kind x) ":" (nsn x))) (:monitors snap)))
          (p "rj" (map (fn [x] (str (:name x) ":" (:task x))) (:recurringjobs snap)))
          (p "bt" (map :name (:backuptargets snap)))
          (p "backup" (map :pvc (filter #(some (fn [j] (re-find #"^c-" j)) (:jobs %)) (:longhorn_volumes snap)))))
         distinct sort vec)))

(defn tmp-in-root
  "live の値を含むので vault の外へ置かない。強制終了で残っても vault の中に留まる。"
  []
  (fs/create-dirs (root))
  (str (fs/create-temp-file {:dir (root) :prefix ".tmp-"})))

(defn collect-live! [out]
  (sh (env "INFRA_DIAGRAM_REFRESH_COLLECT_LIVE" (str here "/collect-live.sh")) out))

(declare observe-live*)

(defn live-reason
  "この tick で live を集める理由。:scheduled (定期 run を読んだ) と :fallback (予備の間隔) は定期の回を始める。
  :retry (前回の失敗の再試行) と :forced (受入後の確認) は回を始めない。集めないなら nil。
  予備の間隔を過ぎても、未完了の定期 run が見えている間は grace まで待つ (その run を読んだ tick で 1 票にする)。"
  [s force?]
  (let [h (hours-since (get-in s [:live :attempted-at]))
        fb (live-fallback-hours)]
    (cond
      (get-in s [:ci :scheduled-read?]) :scheduled
      (nil? h) :fallback
      (and (>= h fb) (or (not (get-in s [:ci :scheduled-pending?])) (>= h (+ fb live-fallback-grace-hours)))) :fallback
      (pos? (get-in s [:live :failures] 0)) :retry
      force? :forced)))

(defn observe-live
  "週 1 回、定期 run を読んだ tick で集める (BOXP-1106)。定期 run が来なければ予備の間隔で集める。比較に使った候補は candidate へ残し、基準は accept まで動かさない。
  受入後の live の確認を待つ票があれば (force?)、間隔を待たずに比べる。集めた理由を [:live :tick-reason] に残す (tick が起票の可否に使い、保存前に消す)。"
  [s force?]
  (if-let [reason (live-reason (update s :live dissoc :tick-reason) force?)]
    (assoc-in (observe-live* (update s :live dissoc :tick-reason)) [:live :tick-reason] reason)
    (update s :live dissoc :tick-reason)))

(defn observe-live*
  "live を 1 回集めて基準と比べる。"
  [s]
  (do
    (let [tmp (tmp-in-root)]
      (try
        (collect-live! tmp)
        (let [r (rules)
              facts (normalize-live (json/parse-string (slurp tmp) true))
              baseline (when (fs/exists? (live-baseline-path)) (:facts (read-json (live-baseline-path))))]
          (if (nil? baseline)
            ;; 基準が無い最初の 1 回は差分と言えないので、基準を作るだけ。ただし不完全な収集を基準にしない。
            (do (when (< (count facts) (:min-live-facts r))
                  (throw (ex-info "live anomaly" {:stderr (str "facts too few: " (count facts))})))
                (write-json! (live-baseline-path) {:schema 1 :facts facts})
                (update s :live merge {:attempted-at (str (now)) :last-success-at (str (now)) :failures 0 :failure nil :new? false :result nil}))
            (let [res (compare-facts r (:min-live-facts r) facts baseline)]
              (if (= "anomaly" (:status res))
                (throw (ex-info "live anomaly" {:stderr (:reason res)}))
                (update s :live merge {:attempted-at (str (now)) :last-success-at (str (now)) :failures 0 :failure nil
                                       :new? true :result res})))))
        (catch Exception e
          (let [n (inc (get-in s [:live :failures] 0))
                ;; 収集の失敗は差分が解消した証拠にならないので :result は残す。accept は候補を求め続ける。
                ;; 1 行目だけ残す。kubectl の全文は vault の state に要らない。
                detail (first (str/split-lines (str (ex-message e) " " (:stderr (ex-data e)))))]
            (update s :live merge
                    {:attempted-at (str (now)) :failures n :new? (>= n live-failures-before-report)
                     :failure (when (>= n live-failures-before-report)
                                {:kind "live" :detail (subs detail 0 (min 200 (count detail))) :key "live"})})))
        (finally (fs/delete-if-exists tmp))))))

;; ── 依頼: 1 回 1 票 (BOXP-948、仕様は vault の Projects/infra-diagram-refresh/spec.md)
(defn signals
  "at は CI の欠測を判断する時点。既定は今。"
  ([s] (signals s (now)))
  ([s at]
  (let [ci (get-in s [:ci :result])
        lv (get-in s [:live :result])
        ci-changed (when (= "changed" (:status ci)) ci)
        lv-changed (when (= "changed" (:status lv)) lv)
        ;; 形式検査で省いた差分は、他の差分が無くても黙って消さず、件数と artifact の確認を票へ出す
        rejected (when (and ci-changed (pos? (or (:rejected ci) 0)))
                   {:kind "ci" :key (str "ci:rejected:" (or (:rejected-key ci) "unknown"))
                    :detail (str "形式が合わず省いた差分 " (:rejected ci) " 件(workflow run の artifact で確認)")})
        failures (vec (keep identity [(get-in s [:ci :failure]) rejected (get-in s [:live :failure]) (ci-stale-failure s at)]))]
    {:iac ci-changed :live lv-changed :failures failures})))

(defn empty-signal? [{:keys [iac live failures]}]
  (and (nil? iac) (nil? live) (empty? failures)))

(defn signal-items
  "差分の項目。+事実、-事実、!異常の key。票の担当はこの項目の集合で持つ。"
  [{:keys [iac live failures]}]
  (vec (sort (distinct (concat (map #(str "+" %) (concat (:added iac) (:added live)))
                               (map #(str "-" %) (concat (:removed iac) (:removed live)))
                               (map #(str "!" (:key %)) failures))))))

(defn live-item?
  "live の事実の項目。基準へ足し引きする対象。"
  [item] (str/starts-with? (subs item 1) "live:"))

(defn live-source?
  "live の比較で確かめる項目。live の事実と live 収集の異常。それ以外は CI の比較で確かめる。"
  [item] (or (live-item? item) (= item "!live")))

(defn restrict
  "差分を項目の集合 u に絞る。票の本文には、その票の担当だけを書く。"
  [sig u]
  (let [u (set u)
        part (fn [r]
               (when r
                 (let [added (filterv #(u (str "+" %)) (:added r))
                       removed (filterv #(u (str "-" %)) (:removed r))]
                   (when (or (seq added) (seq removed))
                     (assoc r :added added :removed removed
                            :new_categories (filterv (fn [c] (some #(str/starts-with? % c) added)) (:new_categories r)))))))]
    {:iac (part (:iac sig)) :live (part (:live sig)) :failures (filterv #(u (str "!" (:key %))) (:failures sig))}))

(defn items-key [items] (sha256 (pr-str (vec (sort items)))))
(defn fact-lines [{:keys [added removed new_categories rejected]} limit]
  (let [lines (concat (map #(str "- 追加 `" % "`") added) (map #(str "- 削除 `" % "`") removed))]
    (str/join "\n"
              (concat (when (seq new_categories)
                        [(str "- **新しい分類**: " (str/join ", " (map #(str "`" % "`") new_categories)))])
                      (when (pos? (or rejected 0))
                        [(str "- **形式が合わず省いた差分**: " rejected " 件(workflow run の artifact で確認)")])
                      (take limit lines)
                      (when (> (count lines) limit) [(str "- ほか " (- (count lines) limit) " 件(全件は claims/<key>.edn の担当)")])))))

(defn round-id
  "回の識別子。保存済みの state の最後の tick 時刻。tick が止まれば state を保存しないので、再試行は同じ回になり、
  保存できた次の tick からは別の回になる (停止後の再試行と次の回を区別する)。"
  [s] (or (:last-tick-at s) "initial"))

(defn signal-body [s key {:keys [iac live failures]}]
  (str/join
   "\n\n"
   (remove
    nil?
    [(str "infra-diagram-refresh-key: " key)
     (str "infra-diagram-refresh-filed-at: " (now))
     (str "infra-diagram-refresh-round: " (round-id s))
     "この票の担当は下の差分だけです。他の票が担当する差分は扱わず、基準にも入れません。"
     (when iac (str "### 公開 IaC の差分\n\n[workflow run](" (get-in s [:ci :run-url]) ")、head `" (get-in s [:ci :head]) "`\n\n" (fact-lines iac 60)))
     (when live (str "### live metadata の差分\n\n" (fact-lines live 60)))
     (when (seq failures)
       (str "### 収集の異常(前回の図を保持)\n\n"
            (str/join "\n" (map #(str "- " (:kind %) ": " (:detail %)) failures))))])))

(defn with-tmp-file
  "helper に渡す本文を置き、成否によらず消す。"
  [content f]
  (let [p (tmp-in-root)]
    (try (spit p content) (f p)
         (finally (fs/delete-if-exists p)))))

(defn create-ticket! [s key sig]
  (let [plan (str "- [ ] `/opt/codex-workspace/infra-diagram-refresh/README.md` の手順と規則を読み、下の差分の変更元を実読して意味を判断する\n"
                  "- [ ] 図へ反映する差分は staging で edn を直し、検査、実ブラウザ確認、配備、実 URL 確認まで行う\n"
                  "- [ ] 図に関係ないと判断した差分は、その理由を Notes に残して基準だけ進める\n"
                  "- [ ] IaC の担当か図の反映があれば、`refresh.bb iac-baseline --ticket` で作ったこの票の担当分だけの `iac-baseline.json` (と反映したサムネイル) を通常 PR、CI、merge で反映する。コミット対象が無ければ (live だけの担当で反映しない等) PR を作らず、その理由を Notes に残す\n"
                  "- [ ] `refresh.bb accept` で live の基準を進め、受入後の比較で `refresh.bb status` の residual が空になったことを確かめる")
        out (with-tmp-file (signal-body s key sig)
              (fn [body-file]
                (sh "bb" (helper) "create" "--vault" (vault)
                    "--title" (str "インフラ図の定期更新: " (subs (str (now)) 0 10) " の差分を監査して反映する")
                    "--lane" "Ready" "--assignee" (assignee) "--priority" "medium" "--repo" repo "--json"
                    "--summary" "定期チェックが図の入力の新しい差分または収集の異常を検出した。この回の差分だけを監査し、根拠のある更新だけを両図とサムネイルへ反映する。"
                    "--acceptance" (str "- [ ] この票の差分ごとに、図へ反映したか対象外かと、その根拠が Notes にある\n"
                                        "- [ ] 反映があれば両図とサムネイルが実 URL で新版になり、前回の図を失っていない\n"
                                        "- [ ] 基準がこの票の担当分だけ配備の確認後に進み、受入後の定期チェックで `refresh.bb status` の residual が空\n"
                                        "- [ ] ooedo 除外と公開境界(両図は一般公開済み、portfolio stage は本人限定)を維持している。portfolio 本番は deploy-portfolio.yml の配備と実 URL 照合が成功している")
                    "--context-file" body-file
                    "--plan" plan)))]
    (:id (json/parse-string out true))))

(defn create-suppressed-notice!
  "同じ差分で agent を回し続けないよう止めたことを、agent を起動しない Backlog のカードで Owner に知らせる。"
  [key existing]
  (:id (json/parse-string
        (with-tmp-file (str "infra-diagram-refresh-notice: " key "\n\n`/opt/codex-workspace/infra-diagram-refresh/README.md` の復旧手順を参照してください。")
          (fn [body-file]
            (sh "bb" (helper) "create" "--vault" (vault)
                "--title" (str "インフラ図の定期更新が同じ差分で止まっています(" existing " の後)")
                "--lane" "Backlog" "--assignee" "boxp" "--priority" "medium" "--repo" repo "--json"
                "--summary" (str "同じ差分のチケットが " max-tickets-per-key " 回閉じても基準が進まなかったので、自動起票を止めました。前回の図は配信中のままです。")
                "--context-file" body-file)))
        true)))

;; ── 票と担当 (BOXP-948)
;; 担当は票の Markdown の key から導く。state には票の写しを持たない (停滞レビュー BOXP-953)。
;; - claims/<key>.edn            key の票が担当する項目。中身は key から決まり、起票の前に書く
;; - claims/legacy-BOXP-N.edn    旧 state の :active 票の担当 (移行で 1 回だけ書く)
;; - accepted/BOXP-N.edn         受入の記録。1 回だけ書く
;; - verified/BOXP-N-{ci,live}.edn 受入後の最新の成功した比較で残っていた担当。新しい比較ごとに書き換え、前の結果は :history に残す
(defn ticket-no [id] (or (some-> (re-find #"(\d+)$" (str id)) second parse-long) 0))

(defn spit-atomic!
  "途中で止まっても書きかけの中身を読ませないよう、一時ファイルから置き換える。"
  [p content]
  (fs/create-dirs (fs/parent p))
  (let [tmp (str p ".tmp")]
    (spit tmp content)
    (fs/move tmp p {:replace-existing true :atomic-move true})))

(defn spit-once!
  "既にあれば書かない (tick と accept は lock で直列)。"
  [p content]
  (when-not (fs/exists? p) (spit-atomic! p content)))

(defn read-edn [p] (when (fs/exists? p) (edn/read-string (slurp (str p)))))

(defn claims-path [key] (str (fs/path (root) "claims" (str key ".edn"))))
(defn legacy-claims-path [id] (str (fs/path (root) "claims" (str "legacy-" id ".edn"))))
(defn accepted-dir [] (str (fs/path (root) "accepted")))
(defn accepted-path [id] (str (fs/path (accepted-dir) (str id ".edn"))))
(defn verified-path [id src] (str (fs/path (root) "verified" (str id "-" (name src) ".edn"))))

(defn accepted-record [id] (read-edn (accepted-path id)))
(defn verified [id src] (read-edn (verified-path id src)))

;; 集合 #{"done" nil} は nil を引くと nil を返すので、票が無い場合を明示して判定する
(defn closed-status? [st] (or (nil? st) (= "done" st)))

(defn tickets-dir [] (fs/path (vault) "Tickets"))

(defn require-tickets-dir!
  "vault の Tickets が見えないときは票の有無を判断できないので、何も保存せずに失敗する。
  旧 :active を消したり、担当を手放したり、CI run を読み済みにしたりしない。"
  []
  (when-not (fs/exists? (tickets-dir))
    (throw (ex-info (str "Tickets directory is not visible: " (tickets-dir)) {}))))

(defn ticket-status [id]
  (let [f (fs/path (tickets-dir) (str id ".md"))]
    (when (fs/exists? f)
      (some-> (re-find #"(?m)^status:\s*(\S+)" (slurp (str f))) second))))

(def key-re #"infra-diagram-refresh-key: ([0-9a-f]{64})")
(def filed-at-re #"infra-diagram-refresh-filed-at: (\S+)")
(def round-re #"infra-diagram-refresh-round: (\S+)")

(defn sources
  "担当を確かめる比較元。live の事実と live 収集の異常は live、それ以外は CI。"
  [claims]
  (cond-> #{}
    (some (complement live-source?) claims) (conj :ci)
    (some live-source? claims) (conj :live)))

(defn tickets
  "key か旧担当を持つ票。Markdown の消えた票も、受入の記録があれば含める。番号順。"
  []
  (let [idx (keep (fn [f]
                    (let [text (slurp (str f))
                          id (second (re-find #"(BOXP-\d+)\.md$" (str f)))
                          ks (vec (distinct (map second (re-seq key-re text))))]
                      (when (or (seq ks) (fs/exists? (legacy-claims-path id)))
                        {:id id :status (some-> (re-find #"(?m)^status:\s*(\S+)" text) second) :keys ks
                         :filed-at (second (re-find filed-at-re text))
                         :round (second (re-find round-re text))})))
                  (when (fs/exists? (tickets-dir)) (fs/glob (tickets-dir) "BOXP-*.md")))
        ids (set (map :id idx))
        gone (for [f (when (fs/exists? (accepted-dir)) (fs/glob (accepted-dir) "BOXP-*.edn"))
                   :let [a (read-edn f)]
                   :when (not (ids (:ticket a)))]
               {:id (:ticket a) :status nil :keys (:keys a)})]
    (->> (concat idx gone)
         (map (fn [t]
                (let [a (accepted-record (:id t))]
                  (assoc t
                         :accepted a
                         ;; 受入した票は、受入時の担当を持ち続ける
                         :claims (or (:claims a)
                                     (vec (distinct (concat (mapcat #(:claims (read-edn (claims-path %))) (:keys t))
                                                            (:claims (read-edn (legacy-claims-path (:id t))))))))))))
         (sort-by (comp ticket-no :id))
         vec)))

(defn awaiting
  "受入した票のうち、確認の記録がまだ無い比較元。"
  [{:keys [id accepted]}]
  (when accepted (vec (remove #(verified id %) (sources (:claims accepted))))))

(defn holds-claims?
  "done でない票、または受入後の確認がまだの票は担当を持つ。"
  [t]
  (boolean (or (not (closed-status? (:status t))) (seq (awaiting t)))))

(defn residual
  "受入後の比較で残った担当。確認の記録が揃っていなければ unchecked。受入していなければ nil。"
  [{:keys [id accepted]}]
  (when accepted
    (let [vs (map #(verified id %) (sources (:claims accepted)))]
      (if (every? some? vs) (vec (mapcat :residual vs)) "unchecked"))))

(defn resolved? [t] (= [] (residual t)))

(defn turn-holder
  "公開と基準更新の順番 (BOXP-948 CD-02、本人選択①)。担当を持つ票のうち番号が最も小さい票。
  担当を持つのは done でない票と受入後の確認待ちの票なので、先行票が done になり確認が済むまで次の票の番にならない。"
  [ts] (:id (first (filter holds-claims? ts))))

(defn migrate-legacy
  "BOXP-948 より前の state は処理中の票を :active に 1 枚だけ持ち、その票へ差分を集約していた。
  その票は今の差分をすべて Notes に持つので、今の差分の項目すべてをその票の担当にする。担当を書いてから :active を消す。"
  [s]
  (let [{:keys [ticket]} (:active s)]
    (when (and ticket (not (closed-status? (ticket-status ticket))))
      ;; 旧票が持つのは前回の tick までの差分。CI の欠測は前回の tick の時点で判断し、今初めて閾値を超えた欠測は新しい回にする。
      (spit-once! (legacy-claims-path ticket)
                  (pr-str {:ticket ticket :claims (signal-items (signals s (some-> (:last-tick-at s) java.time.Instant/parse)))})))
    (dissoc s :active :filed)))

(defn stop-point!
  "試験で途中停止を再現する。INFRA_DIAGRAM_REFRESH_TEST_STOP_AFTER の名前の書き込みの直後で止める。"
  [step]
  (when (= step (System/getenv "INFRA_DIAGRAM_REFRESH_TEST_STOP_AFTER"))
    (throw (ex-info (str "stopped after " step) {}))))

(defn after? [a b] (boolean (and a b (.isAfter (java.time.Instant/parse a) (java.time.Instant/parse b)))))
(defn not-before? [a b] (boolean (and a b (not (.isBefore (java.time.Instant/parse a) (java.time.Instant/parse b))))))

(defn mark-cleared
  "票の key ごとに、担当の項目がどれも今の差分に無ければ、その時刻を :cleared に残す。
  起票の上限はこの時刻より後に起票した票だけで数えるので、差分が消えてから再発した回は数え直しになる。"
  [s ts]
  (let [items (set (signal-items (signals s)))
        ks (set (mapcat :keys ts))]
    (assoc s :cleared
           (into {} (for [k ks
                          :let [claims (:claims (read-edn (claims-path k)))
                                prev (get-in s [:cleared k])]
                          :when (seq claims)
                          :let [at (if (not-any? items claims) (str (now)) prev)]
                          :when at]
                      [k at])))))

(defn find-notice [key]
  (some (fn [f] (when (str/includes? (slurp (str f)) (str "infra-diagram-refresh-notice: " key))
                  (second (re-find #"(BOXP-\d+)\.md$" (str f)))))
        (fs/glob (tickets-dir) "BOXP-*.md")))

(defn dispatch-signal
  "回の差分から、担当を持つ票の担当を引いた残り (U) だけで票を 1 枚作る。古い票へ追記しない。
  担当ファイルを書いてから起票するので、どこで止まっても再試行は票の key から担当を引き、二重に起票しない。
  anomalies-only? なら異常の項目だけで起票する (定期の回の外。差分は次の定期の回へ残す、BOXP-1106)。"
  [s ts & [{:keys [anomalies-only?]}]]
  (let [sig (cond-> (signals s) anomalies-only? (assoc :iac nil :live nil))
        ;; この回に起票した票の担当は、票の状態によらずこの回では割当済み (起票後に止まり、再試行の前に票が閉じても同じ回を二重に起票しない)
        claimed (set (mapcat :claims (filter #(or (holds-claims? %) (= (round-id s) (:round %))) ts)))
        u (vec (remove claimed (signal-items sig)))
        key (items-key u)]
    (cond
      (empty-signal? sig)
      (assoc s :last-result "no-change" :suppressed nil)

      (empty? u)
      (assoc s :last-result "already-queued")

      :else
      (let [same (filter #(some #{key} (:keys %)) ts)
            ;; 最後に解消した票より後の、閉じた票の数が起票の回数
            unresolved (reverse (take-while (complement resolved?) (reverse same)))
            ;; 差分が一度消えた (担当の項目がどれも差分に無い比較があった) なら、その後に起票した票だけを数える
            cleared-at (get-in s [:cleared key])
            ;; 同じ tick で解消と再発を読んで起票した票は、解消と同じ時刻なので数える
            unresolved (if cleared-at (filter #(not-before? (:filed-at %) cleared-at) unresolved) unresolved)
            closed (filter #(closed-status? (:status %)) unresolved)]
        (cond
          ;; 担当ファイルを失った開いている票: 担当を書き戻して採用する
          (some #(not (closed-status? (:status %))) same)
          (do (spit-atomic! (claims-path key) (pr-str {:key key :claims u}))
              (assoc s :last-result "adopted"))

          ;; 同じ差分の票が上限回数閉じたのに基準が進んでいない。止めて Backlog で知らせる (通知は vault で探してから作る)
          (>= (count closed) max-tickets-per-key)
          (let [previous (:id (last same))
                notice (or (find-notice key) (create-suppressed-notice! key previous))]
            (stop-point! "notice")
            (assoc s :last-result "suppressed" :suppressed {:key key :ticket previous :notice notice}))

          :else
          (do (spit-atomic! (claims-path key) (pr-str {:key key :claims u}))
              (stop-point! "claims")
              ;; 起票に失敗したら例外で抜け、state (CI run の読取) を保存しない。次の tick が同じ回をやり直す。
              (create-ticket! s key (restrict sig u))
              (stop-point! "create")
              (assoc s :last-result "filed" :suppressed nil)))))))

(defn with-lock
  "tick、accept、mark-published を直列にする。lock を取れなければ、tick は次の定期実行に任せて正常終了し、
  それ以外は例外で失敗する (受入していないのに成功を返さない)。"
  [f & [{:keys [busy-ok]}]]
  (fs/create-dirs (root))
  (let [lock (fs/path (root) "tick.lock")]
    (when (and (fs/exists? lock)
               (> (- (System/currentTimeMillis) (.toMillis (fs/last-modified-time lock))) (* 2 3600 1000)))
      (fs/delete-if-exists lock))
    (if (try (fs/create-file lock) true (catch java.nio.file.FileAlreadyExistsException _ false))
      (try (f) (finally (fs/delete-if-exists lock)))
      (if busy-ok
        (println "another tick is running")
        (throw (ex-info "another tick or accept is running; retry later" {}))))))


(defn ci-verified?
  "受入時の run より新しく、受入後に作られた CI run の成功した比較があるか。失敗した run は確認にならない。"
  [s {:keys [at ci-run-id]}]
  (let [ci (:ci s)]
    (boolean (and (:result ci) (:result-run-id ci) (> (:result-run-id ci) (or ci-run-id 0)) (after? (:result-run-at ci) at)))))

(defn live-verified? [s {:keys [at]}]
  (boolean (and (get-in s [:live :result]) (after? (get-in s [:live :last-success-at]) at))))

(defn live-due?
  "live の事実を担当して受け入れた票があり、state の live の比較がその受入より前。
  確認の記録の有無ではなく state で決める (確認を記録した tick が state を保存する前に止まっても、古い比較結果を残さない)。"
  [s ts]
  (boolean (some #(and (some live-source? (get-in % [:accepted :claims]))
                       (not (after? (get-in s [:live :attempted-at]) (get-in % [:accepted :at]))))
                 ts)))

(defn comparison-order
  "比較の新しさ。CI は run ID、live は成功した収集の時刻。"
  [s src]
  (if (= src :live) (get-in s [:live :last-success-at]) (format "%020d" (get-in s [:ci :result-run-id] 0))))

(defn record-verifications!
  "受入後の成功した比較ごとに、比較元 src について受入した担当のうち差分に残る項目を記録する。
  residual は受入後の最も新しい比較 (CI は run ID、live は収集時刻の順) の残りで、後から完了した古い run では戻さない。
  受入後に反映をやり直して比較が無差分になれば residual は空になる。前の比較の残りは :history に残す。
  記録するのは確認待ちの票と、done でない受入済みの票だけ (done の後は担当を手放すので記録を変えない)。"
  [s ts src]
  (let [items (set (signal-items (signals s)))
        order (comparison-order s src)]
    (doseq [{:keys [id accepted status] :as t} ts
            :when (and accepted (some #{src} (sources (:claims accepted))))
            :when (or (some #{src} (awaiting t)) (not (closed-status? status)))
            :when (if (= src :live) (live-verified? s accepted) (ci-verified? s accepted))
            :let [prev (verified id src)]
            :when (or (nil? prev) (pos? (compare order (str (:order prev)))))]
      (spit-atomic! (verified-path id src)
                    (pr-str {:at (str (now)) :order order
                             :history (vec (take-last 20 (cond-> (vec (:history prev)) prev (conj (select-keys prev [:at :order :residual])))))
                             :residual (vec (filter items (filter (if (= src :live) live-source? (complement live-source?))
                                                                  (:claims accepted))))})))))

(defn status-map [s]
  (let [ts (tickets)
        holding (filter holds-claims? ts)]
    {:last_tick_at (:last-tick-at s)
     :last_result (:last-result s)
     :open (mapv (fn [t] {:ticket (:id t) :claims (count (:claims t)) :accepted (some? (:accepted t))}) holding)
     :turn (turn-holder ts)
     :unclaimed (count (remove (set (mapcat :claims holding)) (signal-items (signals s))))
     :accepted (vec (keep (fn [t] (when (:accepted t) {:ticket (:id t) :at (get-in t [:accepted :at]) :residual (residual t)})) holding))
     :suppressed (:suppressed s)
     :last_published (:last-published s)
     :ci (select-keys (:ci s) [:run-id :run-url :run-at :conclusion :last-success-at :api-error :failure :canary])
     :live (select-keys (:live s) [:attempted-at :last-success-at :failures :failure])}))

(defn write-status!
  "運用入口から今の状態が読めるよう、tick ごとに置き換える。"
  []
  (let [s (read-state)
        m (status-map s)
        v #(or % "未記録")
        path (str (fs/path (root) "status.md"))
        tmp (str path ".tmp")]
    (spit tmp
          (str/join
           "\n"
           ["# インフラ図の定期更新の状態" ""
            "自動生成です。手で編集しません。" ""
            (str "- 最後の確認: " (v (:last-tick-at s)) "(結果: " (v (:last-result s)) ")")
            (str "- 最後に成功した CI の比較: " (v (get-in s [:ci :last-success-at])) "(run: " (v (get-in s [:ci :run-url])) ")")
            (str "- 最後に成功した live の比較: " (v (get-in s [:live :last-success-at])))
            (str "- 担当を持つチケット(担当の件数): "
                 (if (seq (:open m)) (str/join ", " (map #(str (:ticket %) "(" (:claims %) ")") (:open m))) "なし"))
            (str "- 公開と基準更新の順番: " (or (:turn m) "なし"))
            (str "- 未割当の項目: " (:unclaimed m) " 件")
            (str "- 受入後の残り: "
                 (if (seq (:accepted m))
                   (str/join ", " (map (fn [{:keys [ticket residual]}]
                                         (str ticket " " (if (string? residual) "未確認(受入後の比較待ち)" (str (count residual) " 件"))))
                                       (:accepted m)))
                   "なし"))
            (str "- 最後の配備: " (v (get-in s [:last-published :at])) " " (or (get-in s [:last-published :ticket]) ""))
            (str "- CI の異常: " (v (get-in s [:ci :failure :detail])) (when-let [e (get-in s [:ci :api-error])] (str "(API: " e ")")))
            (str "- live の異常: " (v (get-in s [:live :failure :detail])) "(連続失敗 " (get-in s [:live :failures] 0) " 回)")
            (str "- 自動起票の停止: " (if-let [x (:suppressed s)] (str (:ticket x) " の後。通知 " (:notice x)) "なし"))
            (str "- 最後の canary: " (v (get-in s [:ci :canary :run-at])) " " (or (get-in s [:ci :canary :status]) ""))
            ""]))
    (fs/move tmp path {:replace-existing true :atomic-move true})))

(defn tick! []
  ;; 閾値の不正値は state を変える前に止める (BOXP-1106)
  (live-fallback-hours) (ci-stale-hours)
  (with-lock
    (fn []
      (require-tickets-dir!)
      (let [s0 (read-state)
            s0 (cond-> s0 (nil? (:started-at s0)) (assoc :started-at (str (now))))
            ;; 旧 state の処理中票は、今回の入力を読む前の差分を担当にする
            s0 (migrate-legacy s0)
            ts (tickets)
            ;; 成功した CI の比較ごとに受入後の確認を記録し、最新の比較になった run ごとに差分の解消を記録する
            ;; (同じ tick で解消と再発を読んでも、解消を見落とさない。後から完了した古い run では解消にしない)
            on-ci (fn [full view newest?]
                    (record-verifications! view ts :ci)
                    (cond-> full newest? (assoc :cleared (:cleared (mark-cleared view ts)))))
            s1 (observe-live (observe-ci s0 on-ci) (live-due? s0 ts))
            _ (record-verifications! s1 ts :live)
            s1 (mark-cleared s1 ts)
            ;; 差分は定期の回 (定期 run を読んだ tick か予備の間隔の live 比較) だけで起票し、live の収集が決着する
            ;; (成功するか失敗が報告の回数に達する) まで保留する。IaC と live を 1 票にまとめるため (BOXP-1106 TD-03)。
            ;; 手動 run、受入後の強制比較、回の外の再試行は確認と解消の記録だけで、異常だけを即時に起票する。
            ;; canary は状態の確認だけ。前の未解決の差分を再起票へ回さない。
            reason (get-in s1 [:live :tick-reason])
            live-settled? (and reason (or (zero? (get-in s1 [:live :failures] 0)) (some? (get-in s1 [:live :failure]))))
            round? (or (:round-pending s1) (contains? #{:scheduled :fallback} reason))
            anomaly? (or (and (get-in s1 [:ci :new-input?]) (some? (get-in s1 [:ci :failure])))
                         (and reason (some? (get-in s1 [:live :failure])))
                         (ci-stale-failure s1))
            s1 (update s1 :live dissoc :tick-reason)
            s2 (cond
                 (and round? live-settled?) (dissoc (dispatch-signal s1 ts) :round-pending)
                 round? (assoc s1 :round-pending true :last-result "round-pending")
                 anomaly? (dispatch-signal s1 ts {:anomalies-only? true})
                 :else (assoc s1 :last-result "no-new-input"))
            s3 (assoc s2 :last-tick-at (str (now)))]
        (stop-point! "state")
        (write-state! s3)
        (write-status!)
        (println "tick:" (:last-result s3) (str/join "," (map :id (filter holds-claims? (tickets)))))))
    {:busy-ok true}))

(defn candidate-path [ticket] (str (fs/path (root) (str "live-candidate-" ticket ".json"))))

(defn own-candidate
  "票の候補。旧形式の live-candidate.json は中の票が一致するときだけ使う。"
  [ticket]
  (cond
    (fs/exists? (candidate-path ticket)) (read-json (candidate-path ticket))
    (and (fs/exists? (live-candidate-path)) (= ticket (:ticket (read-json (live-candidate-path))))) (read-json (live-candidate-path))))

(defn apply-claims
  "基準に票の担当分だけを反映する。担当の事実 (+ と - の両方) は、監査した候補にあれば基準に入れ、無ければ基準から除く。
  担当でない事実は変えない。結果は候補と担当だけで決まるので、候補を作り直して何度適用しても最後の候補の内容になる。"
  [base claims candidate]
  (let [cand (set candidate)
        facts (set (keep #(when (#{\+ \-} (first %)) (subs % 1)) claims))]
    (vec (sort (into (set/difference (set base) facts) (filter cand facts))))))

(defn drop-candidates! [ticket]
  ;; 旧形式の候補は、この票のもの、または開いている票のものでなければ消す (他の開いている票の候補は残す)
  (fs/delete-if-exists (candidate-path ticket))
  (when (fs/exists? (live-candidate-path))
    (let [owner (:ticket (read-json (live-candidate-path)))]
      (when (or (= owner ticket) (nil? owner) (closed-status? (ticket-status owner)))
        (fs/delete-if-exists (live-candidate-path))))))

(defn find-ticket [ticket] (some #(when (= ticket (:id %)) %) (tickets)))

(defn require-open-ticket!
  "担当を扱う操作 (accept、iac-baseline、live-candidate) は、done でも消えてもいない票だけが行う。
  done の票の担当は手放され、次の回の票が持ちうるので、古い票の作業でその担当を基準へ入れない。"
  [ticket]
  (require-tickets-dir!)
  (when (closed-status? (ticket-status ticket))
    (throw (ex-info (str "ticket is done or missing: " ticket " (its claims may belong to a newer ticket)") {}))))

(defn require-turn!
  "公開 (stage、deploy、promote) と基準更新 (live-candidate、iac-baseline、accept) は、順番の票だけが行う (BOXP-948 CD-02)。
  後の票は先行票が done になり受入後の確認が済むまで待つ。担当を持たない票 (定期更新以外の票) は、担当を持つ票が無いときだけ行える。
  一度に 1 票なので、別の票の公開や基準更新が途中に入らず、古い staging や古い候補で後の票の結果を上書きしない。"
  [ticket]
  (require-open-ticket! ticket)
  (let [h (turn-holder (tickets))]
    (when (and h (not= h ticket))
      (throw (ex-info (str "waiting for " h ": publishing and baseline updates are one ticket at a time; "
                           ticket " can stage, deploy, promote, live-candidate, iac-baseline and accept after " h " is done and verified")
                      {:waiting-for h})))))

(defn accept!
  "配備を確認した agent だけが呼ぶ。票の担当分だけ live の基準を進め、受入を記録する。IaC の基準は iac-baseline で作った PR の merge で進む。
  state の比較結果、異常、live の連続失敗数は変えない (受入後の比較で確かめる)。
  順番の票だけが行う (require-turn!)。その間は別の票が基準を変えないので、done になるまでは候補を作り直して何度でも受け入れ直せる
  (最初の候補が誤っていても、正しい候補で基準と受入の記録を書き直す)。受け入れ直すと前の確認の記録は無効になる。"
  [ticket]
  (with-lock
    (fn []
      ;; System/exit だと lock を残すので例外で抜ける
      (require-turn! ticket)
      (let [t (find-ticket ticket)
            claims (:claims t)
            prev (:accepted t)]
        (when (empty? claims)
          (throw (ex-info (str "no claims for " ticket ": not an infra-diagram-refresh ticket") {})))
        (let [live-claims (filter live-item? claims)
              cand (own-candidate ticket)]
          ;; 監査していない live の値で基準を進めない。候補は監査した snapshot から agent が作る。
          (when (and (seq live-claims) (nil? cand))
            (throw (ex-info (str "live has a diff but no candidate for " ticket
                                 (when prev (str " (already accepted at " (:at prev) "; to accept again, make a new candidate)"))
                                 ": run live-candidate with the audited snapshot") {})))
          ;; 確認の記録 → 基準 → 受入の記録 → 候補の順。どこで止まっても同じ accept の再実行で同じ結果になる
          ;; (基準は候補と担当だけで決まる。確認の記録は受入の記録より先に消すので、古い確認が新しい基準の確認に見えない)。
          (doseq [src [:ci :live]] (fs/delete-if-exists (verified-path ticket src)))
          (when (seq live-claims)
            (let [b (when (fs/exists? (live-baseline-path)) (read-json (live-baseline-path)))
                  tmp (str (live-baseline-path) ".tmp")]
              (write-json! tmp {:schema 1 :facts (apply-claims (or (:facts b) []) live-claims (:facts cand))})
              (fs/move tmp (live-baseline-path) {:replace-existing true :atomic-move true})))
          (stop-point! "baseline")
          (spit-atomic! (accepted-path ticket)
                        (pr-str (cond-> {:ticket ticket :keys (:keys t) :claims claims :at (str (now))
                                         :ci-run-id (get-in (read-state) [:ci :input-run-id])}
                                  prev (assoc :previous (vec (take-last 20 (conj (vec (:previous prev)) (:at prev))))))))
          (stop-point! "record")
          (drop-candidates! ticket)
          (write-status!)
          (println "accepted" ticket))))))

(defn iac-baseline!
  "票の担当分だけを IaC の基準へ反映したファイルを作る。facts は監査した staging の collect 結果。"
  [{:keys [ticket facts baseline out]}]
  (require-turn! ticket)
  (let [claims (:claims (find-ticket ticket))]
    (when (empty? claims) (throw (ex-info (str "no claims for " ticket) {})))
    (let [b (read-json baseline)
          f (read-json facts)
          r (rules)
          ;; CI の比較と同じ収集異常の検査。欠けた事実を所管の削除として基準へ書かない。
          res (compare-facts r (:min-iac-facts r) (:facts f) (:facts b))]
      (when (seq (:unparsed f))
        (throw (ex-info (str "unparsed manifests in " facts ": " (count (:unparsed f)) "; fix the collect before writing the baseline") {})))
      (when (= "anomaly" (:status res))
        (throw (ex-info (str "collect anomaly in " facts ": " (:reason res)) {})))
      (write-json! out (assoc b :facts (apply-claims (:facts b) (remove live-item? claims) (:facts f))))
      (println "wrote" out "for" ticket))))

(defn set-live-candidate!
  "図の生成に使った snapshot を、監査した票の候補にする。監査中に変わった分は次の比較で差分になる。"
  [ticket snapshot]
  (require-turn! ticket)
  (let [r (rules)
        facts (normalize-live (json/parse-string (slurp snapshot) true))
        baseline (when (fs/exists? (live-baseline-path)) (:facts (read-json (live-baseline-path))))]
    ;; 定期比較と同じ収集異常の検査。欠けた収集結果を担当の削除として基準へ入れない。
    (if baseline
      (let [res (compare-facts r (:min-live-facts r) facts baseline)]
        (when (= "anomaly" (:status res))
          (throw (ex-info (str "live collect anomaly in " snapshot ": " (:reason res) "; collect again before making the candidate") {}))))
      (when (< (count facts) (:min-live-facts r))
        (throw (ex-info (str "live facts too few in " snapshot ": " (count facts)) {}))))
    (write-json! (candidate-path ticket)
                 {:schema 1 :ticket ticket :facts (vec (remove #(excluded? r %) facts))})))

(defn status! []
  (println (json/generate-string (status-map (read-state)) {:pretty true})))

(defn seed-live!
  "図の生成に使った snapshot を最初の基準にする。実際の差分だけが次の比較に出る。"
  [snapshot]
  (let [r (rules)]
    (write-json! (live-baseline-path)
                 {:schema 1 :facts (vec (remove #(excluded? r %) (normalize-live (json/parse-string (slurp snapshot) true))))})
    (println "seeded" (live-baseline-path))))

(defn mark-published! [ticket]
  (with-lock #(write-state! (assoc (read-state) :last-published {:ticket ticket :at (str (now))}))))

(when (= *file* (System/getProperty "babashka.file"))
  (let [[cmd a b c & more] *command-line-args*
        fail (fn [e] (binding [*out* *err*] (println (ex-message e))) (System/exit 1))]
    (case cmd
      "tick" (try (tick!) (catch clojure.lang.ExceptionInfo e (fail e)))
      "status" (status!)
      "accept" (try (accept! (if (= a "--ticket") b (throw (ex-info "usage: accept --ticket BOXP-N" {}))))
                   (catch clojure.lang.ExceptionInfo e (fail e)))
      "iac-baseline" (let [o (opts (rest *command-line-args*))]
                       (if (every? o [:ticket :facts :baseline :out])
                         (try (iac-baseline! o) (catch clojure.lang.ExceptionInfo e (fail e)))
                         (do (println "usage: iac-baseline --ticket BOXP-N --facts FACTS.json --baseline iac-baseline.json --out OUT.json") (System/exit 2))))
      "live-candidate" (if (and (= a "--ticket") b c)
                         (try (set-live-candidate! b c) (catch clojure.lang.ExceptionInfo e (fail e)))
                         (do (println "usage: live-candidate --ticket BOXP-N SNAPSHOT.json") (System/exit 2)))
      "seed-live" (seed-live! a)
      "mark-published" (try (mark-published! a) (catch clojure.lang.ExceptionInfo e (fail e)))
      "require-turn" (if (and (= a "--ticket") b)
                       (try (require-turn! b) (println "turn" b) (catch clojure.lang.ExceptionInfo e (fail e)))
                       (do (println "usage: require-turn --ticket BOXP-N") (System/exit 2)))
      (do (println "usage: refresh.bb tick|status|accept --ticket BOXP-N|iac-baseline --ticket BOXP-N --facts F --baseline B --out O|live-candidate --ticket BOXP-N SNAPSHOT.json") (System/exit 2)))))
