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
(defn hours-since [iso] (when iso (/ (.getSeconds (java.time.Duration/between (java.time.Instant/parse iso) (now))) 3600.0)))

(def live-interval-hours 20)
(def ci-stale-hours 36)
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
     :gap (when-not reached?
            {:kind "ci" :key "ci:run-backlog"
             :detail (str "gh run list の " limit " 件で run " floor " まで遡れず、run "
                          (apply min ids) " より古い未読 run を読んでいない。workflow の run 一覧を確認する")})}))

;; Ingress の backend の事実は host の * と ->接続先 を含む
(def safe-fact-re #"[A-Za-z0-9._:/@+=*>\-]{1,300}")

(defn safe-fact? [x] (and (string? x) (re-matches safe-fact-re x)))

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
        base {:run-id id :run-url (:url run) :run-at (:createdAt run) :head (:headSha run)
              :conclusion (:conclusion run) :api-error nil}
        input (assoc base :input-run-id id :new? true)
        s (-> s
              (update-in [:ci :seen-run-ids] #(vec (take-last max-seen-runs (sort (distinct (conj (vec %) id))))))
              (cond-> (not simulated) (assoc-in [:ci :new-input?] true)))]
    (cond
      simulated
      (cond-> (assoc-in s [:ci :canary] (assoc base :status (:status res) :seen-at (str (now))))
        newest? (assoc-in [:ci :run-id] id))
      ok
      (cond-> (update-in s [:ci :last-success-at] max-iso (:createdAt run))
        newest? (update :ci merge input {:result res :result-run-id id :result-run-at (:createdAt run)
                                         :failure (get-in s [:ci :batch-failure])}))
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
  :new-input? は canary 以外の run を 1 つ以上読んだときだけ真になる。"
  [s]
  (try
    (let [{:keys [runs floor gap]} (unseen-runs (:ci s))
          s (update s :ci assoc :api-error nil :new-input? false :batch-failure nil)
          ;; 遡れなかった run は黙って捨てず、収集の異常として依頼へ回す。同じ tick の後の成功でも消さない。
          s (cond-> s gap (update :ci assoc :failure gap :batch-failure gap :new-input? true))]
      (-> (reduce observe-run s runs)
          (update :ci dissoc :batch-failure)
          (assoc-in [:ci :scan-floor] floor)))
    (catch Exception e
      ;; 前の tick の :new-input? を持ち越して、同じ差分を再び依頼へ回さない
      (update s :ci assoc :new-input? false :api-error (str (ex-message e) " " (:stderr (ex-data e)))))))

(defn ci-stale-failure [s]
  (let [at (or (get-in s [:ci :last-success-at]) (get s :started-at))
        h (hours-since at)]
    (when (and h (> h ci-stale-hours))
      {:kind "ci-stale" :detail (str "最後に成功した run から " (long h) " 時間") :key "ci-stale"})))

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

(defn observe-live
  "1 日 1 回だけ集める。比較に使った候補は candidate へ残し、基準は accept まで動かさない。"
  [s]
  (if (let [h (hours-since (get-in s [:live :attempted-at]))]
        (and h (< h live-interval-hours) (zero? (get-in s [:live :failures] 0))))
    s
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
(defn signals [s]
  (let [ci (get-in s [:ci :result])
        lv (get-in s [:live :result])
        ci-changed (when (= "changed" (:status ci)) ci)
        lv-changed (when (= "changed" (:status lv)) lv)
        ;; 形式検査で省いた差分は、他の差分が無くても黙って消さず、件数と artifact の確認を票へ出す
        rejected (when (and ci-changed (pos? (or (:rejected ci) 0)))
                   {:kind "ci" :key (str "ci:rejected:" (or (:rejected-key ci) "unknown"))
                    :detail (str "形式が合わず省いた差分 " (:rejected ci) " 件(workflow run の artifact で確認)")})
        failures (vec (keep identity [(get-in s [:ci :failure]) rejected (get-in s [:live :failure]) (ci-stale-failure s)]))]
    {:iac ci-changed :live lv-changed :failures failures}))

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

;; 開いている票と担当は票ごとのファイルに置く。state.edn を消しても担当は残る。
(defn open-dir [] (str (fs/path (root) "open")))
(defn open-path [id] (str (fs/path (open-dir) (str id ".edn"))))
(defn ticket-no [id] (or (some-> (re-find #"(\d+)$" (str id)) second parse-long) 0))

(defn read-open []
  (if (fs/exists? (open-dir))
    (->> (fs/glob (open-dir) "BOXP-*.edn")
         (map #(edn/read-string (slurp (str %))))
         (sort-by (comp ticket-no :ticket))
         vec)
    []))

(defn spit-atomic!
  "途中で止まっても書きかけの中身を読ませないよう、一時ファイルから置き換える。"
  [p content]
  (fs/create-dirs (fs/parent p))
  (let [tmp (str p ".tmp")]
    (spit tmp content)
    (fs/move tmp p {:replace-existing true :atomic-move true})))

(defn write-open! [{:keys [ticket] :as o}]
  (spit-atomic! (open-path ticket) (pr-str (select-keys o [:ticket :key :claims]))))

(defn drop-open! [id] (fs/delete-if-exists (open-path id)))

;; 起票の前に担当を書き、起票後に票ごとのファイルへ移す。間で止まっても、次の回は未割当を計算する前にこれを復元する。
(defn pending-path [] (str (fs/path (open-dir) "pending.edn")))

(defn fact-lines [{:keys [added removed new_categories rejected]} limit]
  (let [lines (concat (map #(str "- 追加 `" % "`") added) (map #(str "- 削除 `" % "`") removed))]
    (str/join "\n"
              (concat (when (seq new_categories)
                        [(str "- **新しい分類**: " (str/join ", " (map #(str "`" % "`") new_categories)))])
                      (when (pos? (or rejected 0))
                        [(str "- **形式が合わず省いた差分**: " rejected " 件(workflow run の artifact で確認)")])
                      (take limit lines)
                      (when (> (count lines) limit) [(str "- ほか " (- (count lines) limit) " 件(全件は open/<票>.edn の担当)")])))))

(defn signal-body [s key {:keys [iac live failures]}]
  (str/join
   "\n\n"
   (remove
    nil?
    [(str "infra-diagram-refresh-key: " key)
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

;; 集合 #{"done" nil} は nil を引くと nil を返すので、票が無い場合を明示して判定する
(defn closed-status? [st] (or (nil? st) (= "done" st)))

(defn ticket-status [id]
  (let [f (fs/path (vault) "Tickets" (str id ".md"))]
    (when (fs/exists? f)
      (some-> (re-find #"(?m)^status:\s*(\S+)" (slurp (str f))) second))))

(defn tickets-by-key [key]
  (let [dir (fs/path (vault) "Tickets")]
    (when (fs/exists? dir)
      (vec (sort-by ticket-no
                    (keep (fn [f] (when (str/includes? (slurp (str f)) (str "infra-diagram-refresh-key: " key))
                                    (second (re-find #"(BOXP-\d+)\.md$" (str f)))))
                          (fs/glob dir "BOXP-*.md")))))))

(defn accepted-ids [s] (set (map :ticket (:accepted s))))

(defn adoptable-ticket
  "同じ key の票のうち、採用してよい票。done と受入済みの票は除く (受入後に残った差分は新しい票にする)。"
  [s key]
  ;; 同じ key の票が複数あれば一番新しい票を選ぶ (古い票は受入済みで、state を失っていても戻さない)
  (last (remove #(or (= "done" (ticket-status %)) ((accepted-ids s) %)) (tickets-by-key key))))

(defn tickets-dir-present? [] (fs/exists? (fs/path (vault) "Tickets")))

(defn released?
  "票が done か、票の Markdown が消えたなら担当を手放す。vault の Tickets が見えないときは手放さない。"
  [id]
  (and (tickets-dir-present?) (closed-status? (ticket-status id))))

(defn migrate-legacy
  "BOXP-948 より前の state は処理中の票を :active に 1 枚だけ持ち、その票へ差分を集約していた。
  その票は今の差分をすべて Notes に持つので、今の差分の項目すべてを担当として票ごとのファイルへ移す。"
  [s]
  (let [{:keys [ticket key]} (:active s)]
    (when (and ticket (not (fs/exists? (open-path ticket))) (not (closed-status? (ticket-status ticket))))
      (write-open! {:ticket ticket :key key :claims (signal-items (signals s))}))
    (dissoc s :active)))

(defn require-tickets-dir!
  "vault の Tickets が見えない tick は、票の有無を判断できないので何も保存せずに失敗する。
  旧 :active を担当へ移さずに消したり、開いている票の担当を手放したり、CI run を読み済みにしたりしない。"
  []
  (when-not (tickets-dir-present?)
    (throw (ex-info (str "Tickets directory is not visible: " (fs/path (vault) "Tickets")) {}))))

(defn restore-pending!
  "前の tick が起票してから state を保存する前に止まっていたら、key で見つけた票へ担当を戻し、起票回数を戻す。
  起票回数は票が閉じていても戻す (2 枚目を閉じた後に 3 枚目を作らない)。票が無ければ起票前に止まったので何もしない。
  pending は tick が state を保存した後に消す。"
  [s]
  (if-not (fs/exists? (pending-path))
    s
    (let [{:keys [key claims filed before]} (edn/read-string (slurp (pending-path)))
          ;; 起票に失敗した pending の起票回数は戻さない。pending を書いた時点に無かった同じ key の票があれば起票済み。
          filed? (and key (seq (remove (set before) (tickets-by-key key))))
          id (and key (adoptable-ticket s key))]
      (when (and id (not (fs/exists? (open-path id))))
        (write-open! {:ticket id :key key :claims claims}))
      (cond-> s (and filed? filed) (update-in [:filed key] (fnil max 1) filed)))))

(defn awaiting-verification
  "受入後の成功した比較をまだ待っている担当。受入前の比較 (受入前に作られた CI run など) で別票にしない。"
  [s]
  (set (mapcat (fn [{:keys [claims ci-residual live-residual]}]
                 (concat (when-not ci-residual (remove live-source? claims))
                         (when-not live-residual (filter live-source? claims))))
               (:accepted s))))

(defn dispatch-signal
  "回の差分から、開いている票の担当を引いた残り (U) だけで票を 1 枚作る。古い票へ追記しない。
  止まって再開しても U と key が同じになるので、key で既存の票を見つけて二重に起票しない。"
  [s]
  (let [sig (signals s)
        opened (read-open)
        closed (filter #(released? (:ticket %)) opened)
        _ (doseq [o closed] (drop-open! (:ticket o)))
        claimed (into (awaiting-verification s) (mapcat :claims (remove (set closed) opened)))
        u (vec (remove claimed (signal-items sig)))
        key (items-key u)]
    (cond
      (empty-signal? sig)
      (assoc s :last-result "no-change")

      (empty? u)
      (assoc s :last-result "already-queued")

      :else
      (let [sub (restrict sig u)
            ;; 起票に失敗したら例外で抜け、state (起票回数と CI run の読取) を保存しない。次の tick が同じ回をやり直す。
            file! (fn [s]
                    (spit-atomic! (pending-path) (pr-str {:key key :claims u :filed (get-in s [:filed key]) :before (vec (tickets-by-key key))}))
                    ;; pending は tick が state (起票回数) を保存した後に消す
                    (let [id (create-ticket! s key sub)]
                      (write-open! {:ticket id :key key :claims u})
                      (assoc s :last-result "filed")))]
        (if-let [existing (adoptable-ticket s key)]
          (do (write-open! {:ticket existing :key key :claims u})
              (assoc s :last-result "adopted"))
          (if-let [previous (last (tickets-by-key key))]
            ;; 同じ差分の票が閉じた、または受入後も残ったのに基準が進んでいない。上限まで再起票し、そこで止めて status で知らせる。
            (if (>= (get-in s [:filed key] 1) max-tickets-per-key)
              (cond-> (assoc s :last-result "suppressed")
                (not= key (get-in s [:suppressed :key]))
                (assoc :suppressed {:key key :ticket previous :notice (create-suppressed-notice! key previous)}))
              (file! (update-in s [:filed key] (fnil inc 1))))
            (file! (update-in s [:filed key] (fnil #(max 1 %) 1)))))))))

(defn with-lock [f]
  (fs/create-dirs (root))
  (let [lock (fs/path (root) "tick.lock")]
    (when (and (fs/exists? lock)
               (> (- (System/currentTimeMillis) (.toMillis (fs/last-modified-time lock))) (* 2 3600 1000)))
      (fs/delete-if-exists lock))
    (if (try (fs/create-file lock) true (catch java.nio.file.FileAlreadyExistsException _ false))
      (try (f) (finally (fs/delete-if-exists lock)))
      (println "another tick is running"))))

(defn after? [a b] (and a b (.isAfter (java.time.Instant/parse a) (java.time.Instant/parse b))))

(defn ci-verified?
  "受入後に作られた CI run の成功した比較があるか。失敗した run は確認にならない。"
  [s {:keys [at ci-run-id]}]
  (let [ci (:ci s)]
    (boolean (and (:result ci) (:result-run-id ci) (> (:result-run-id ci) (or ci-run-id 0)) (after? (:result-run-at ci) at)))))

(defn live-verified? [s {:keys [at]}]
  (boolean (and (get-in s [:live :result]) (after? (get-in s [:live :last-success-at]) at))))

(declare residual)

(defn observe-residuals
  "受入後の成功した比較が来るたびに、票の担当のうち差分に残る項目を比較元ごとに記録する。
  別の票の accept が共有の比較結果を消しても、記録した結果は消えない。
  担当がすべて解消したと確かめた票の key は、解消を確かめた tick で 1 度だけ起票回数を 0 に戻す
  (起票上限は最後の解消から未解消のまま続いた回数で数える。解消済みの票が残っても、再発後の回数は消さない)。"
  [s]
  (let [items (set (signal-items (signals s)))
        was-resolved (set (keep #(when (:resolved %) (:ticket %)) (:accepted s)))
        s (update s :accepted
                  (fn [xs]
                    (mapv (fn [a]
                            (let [ci-claims (remove live-source? (:claims a))
                                  live-claims (filter live-source? (:claims a))
                                  a (cond-> a
                                      (and (seq ci-claims) (ci-verified? s a)) (assoc :ci-residual (vec (filter items ci-claims)))
                                      (and (seq live-claims) (live-verified? s a)) (assoc :live-residual (vec (filter items live-claims))))]
                              (cond-> a (= [] (residual s a)) (assoc :resolved true))))
                          xs)))
        resolved (keep #(when (and (:resolved %) (:key %) (not (was-resolved (:ticket %)))) (:key %)) (:accepted s))]
    (cond-> s
      (seq resolved) (update :filed #(merge % (zipmap resolved (repeat 0))))
      (some #(= (get-in s [:suppressed :key]) %) resolved) (assoc :suppressed nil))))

(defn residual
  "受入後に来た成功した比較で、受け入れた票の担当がまだ差分に残っているか。比較元のどれかがまだなら unchecked。"
  [_s {:keys [claims ci-residual live-residual]}]
  (let [ci? (some (complement live-source?) claims)
        live? (some live-source? claims)]
    (if (and (or (not ci?) ci-residual) (or (not live?) live-residual))
      (vec (concat ci-residual live-residual))
      "unchecked")))

(defn status-map [s]
  (let [opened (read-open)]
    {:last_tick_at (:last-tick-at s)
     :last_result (:last-result s)
     :open (mapv (fn [o] {:ticket (:ticket o) :claims (count (:claims o))}) opened)
     :unclaimed (count (remove (set (mapcat :claims opened)) (signal-items (signals s))))
     :accepted (mapv (fn [a] {:ticket (:ticket a) :at (:at a) :residual (residual s a)}) (:accepted s))
     :suppressed (:suppressed s)
     :last_accepted (:last-accepted s)
     :last_published (:last-published s)
     :ci (select-keys (:ci s) [:run-id :run-url :run-at :conclusion :last-success-at :api-error :failure :canary])
     :live (select-keys (:live s) [:attempted-at :last-success-at :failures :failure])}))

(defn write-status!
  "運用入口から今の状態が読めるよう、tick ごとに置き換える。"
  []
  (let [s (read-state)
        v #(or % "未記録")
        opened (read-open)
        path (str (fs/path (root) "status.md"))
        tmp (str path ".tmp")
        last-acc (last (:accepted s))]
    (spit tmp
          (str/join
           "\n"
           ["# インフラ図の定期更新の状態" ""
            "自動生成です。手で編集しません。" ""
            (str "- 最後の確認: " (v (:last-tick-at s)) "(結果: " (v (:last-result s)) ")")
            (str "- 最後に成功した CI の比較: " (v (get-in s [:ci :last-success-at])) "(run: " (v (get-in s [:ci :run-url])) ")")
            (str "- 最後に成功した live の比較: " (v (get-in s [:live :last-success-at])))
            (str "- 処理中のチケット(担当の件数): "
                 (if (seq opened) (str/join ", " (map #(str (:ticket %) "(" (count (:claims %)) ")") opened)) "なし"))
            (str "- 最後の受入: " (v (get-in s [:last-accepted :at])) " " (or (get-in s [:last-accepted :ticket]) ""))
            (str "- 受入後の残り: " (if last-acc
                                    (let [r (residual s last-acc)]
                                      (str (:ticket last-acc) " " (if (string? r) "未確認(受入後の比較待ち)" (str (count r) " 件"))))
                                    "未記録"))
            (str "- 最後の配備: " (v (get-in s [:last-published :at])) " " (or (get-in s [:last-published :ticket]) ""))
            (str "- CI の異常: " (v (get-in s [:ci :failure :detail])) (when-let [e (get-in s [:ci :api-error])] (str "(API: " e ")")))
            (str "- live の異常: " (v (get-in s [:live :failure :detail])) "(連続失敗 " (get-in s [:live :failures] 0) " 回)")
            (str "- 自動起票の停止: " (if-let [x (:suppressed s)] (str (:ticket x) " の後。通知 " (:notice x)) "なし"))
            (str "- 最後の canary: " (v (get-in s [:ci :canary :run-at])) " " (or (get-in s [:ci :canary :status]) ""))
            ""]))
    (fs/move tmp path {:replace-existing true :atomic-move true})))

(defn tick! []
  (with-lock
    (fn []
      (require-tickets-dir!)
      (let [s0 (read-state)
            s0 (cond-> s0 (nil? (:started-at s0)) (assoc :started-at (str (now))))
            ;; 旧 state の処理中票は、今回の入力を読む前の差分を担当として移す
            s0 (migrate-legacy s0)
            ;; 前の tick が起票後 state を保存する前に止まっていれば、担当と起票回数を戻す。
            ;; 戻した回数は、この tick の起票が pending を上書きする前に state へ保存し、pending を消す。
            s0 (if (fs/exists? (pending-path))
                 (let [r (restore-pending! s0)] (write-state! r) (fs/delete-if-exists (pending-path)) r)
                 s0)
            before-live (get-in s0 [:live :attempted-at])
            s1 (observe-residuals (observe-live (observe-ci s0)))
            ;; canary は状態の確認だけ。前の未解決の差分を再起票や集約へ回さない。
            fresh? (or (get-in s1 [:ci :new-input?])
                       (and (not= before-live (get-in s1 [:live :attempted-at])) (get-in s1 [:live :new?]))
                       (ci-stale-failure s1))
            s2 (if fresh?
                 (dispatch-signal s1)
                 (assoc s1 :last-result "no-new-input"))
            s3 (assoc s2 :last-tick-at (str (now)))]
        (write-state! s3)
        ;; 起票回数を state に保存してから消す
        (fs/delete-if-exists (pending-path))
        (write-status!)
        (println "tick:" (:last-result s3) (str/join "," (map :ticket (read-open))))))))

(defn candidate-path [ticket] (str (fs/path (root) (str "live-candidate-" ticket ".json"))))

(defn own-candidate
  "票の候補。旧形式の live-candidate.json は中の票が一致するときだけ使う。"
  [ticket]
  (cond
    (fs/exists? (candidate-path ticket)) (read-json (candidate-path ticket))
    (and (fs/exists? (live-candidate-path)) (= ticket (:ticket (read-json (live-candidate-path))))) (read-json (live-candidate-path))))

(defn apply-claims
  "基準に票の担当分だけを足し引きする。足すのは監査した候補にある事実、引くのは候補に無い事実だけ。"
  [base claims candidate]
  (let [cand (set candidate)
        add (keep #(when (str/starts-with? % "+") (subs % 1)) claims)
        del (keep #(when (str/starts-with? % "-") (subs % 1)) claims)]
    (vec (sort (set/difference (into (set base) (filter cand add)) (set (remove cand del)))))))

(defn find-open [ticket] (some #(when (= ticket (:ticket %)) %) (read-open)))

(defn stop-point!
  "試験で accept の途中停止を再現する。"
  [step]
  (when (= step (System/getenv "INFRA_DIAGRAM_REFRESH_TEST_STOP_AFTER"))
    (throw (ex-info (str "stopped after " step) {}))))

(defn drop-candidates! [ticket]
  ;; 旧形式の候補は、この票のもの、または開いている票のものでなければ消す (他の開いている票の候補は残す)
  (fs/delete-if-exists (candidate-path ticket))
  (when (fs/exists? (live-candidate-path))
    (let [owner (:ticket (read-json (live-candidate-path)))]
      (when (or (= owner ticket) (not (find-open owner)))
        (fs/delete-if-exists (live-candidate-path))))))

(defn accept!
  "配備を確認した agent だけが呼ぶ。票の担当分だけ live の基準を進める。IaC の基準は iac-baseline で作った PR の merge で進む。"
  [ticket]
  (with-lock
    (fn []
      (let [s (read-state)
            o (find-open ticket)
            recorded? (some #(= ticket (:ticket %)) (:accepted s))]
        ;; 受入を記録し担当を外した後に止まった再試行は、残りの片付けだけ行う
        (when (and (not o) recorded?)
          (drop-candidates! ticket)
          (write-status!)
          (println "already accepted" ticket))
        ;; System/exit だと lock を残すので例外で抜ける
        (when-not (or o recorded?)
          (throw (ex-info (str "not an open ticket: " ticket " open=" (str/join "," (map :ticket (read-open)))) {})))
        (when o
        ;; Done にした票は、次の tick が担当を外す前でも受け入れない
        (when (closed-status? (ticket-status ticket))
          (throw (ex-info (str "ticket is done or missing: " ticket) {})))
        (let [live-claims (filter live-item? (:claims o))
              cand (own-candidate ticket)]
          ;; 監査していない live の値で基準を進めない。候補は監査した snapshot から agent が作る。
          (when (and (seq live-claims) (nil? cand))
            (throw (ex-info (str "live has a diff but no candidate for " ticket ": run live-candidate with the audited snapshot") {})))
          ;; 基準より先に受入を記録する。どこで止まっても、担当ファイルが残るので再試行で残りを行える。
          ;; 結果を捨てるだけで、差分が解消したとは決めない。次の比較で担当が残れば residual に出る。
          (write-state! (-> s
                            (assoc-in [:ci :result] nil)
                            (assoc-in [:live :result] nil)
                            (assoc-in [:ci :failure] nil)
                            (assoc-in [:live :failure] nil)
                            (assoc-in [:live :failures] 0)
                            ;; 次の tick で live を比べ直す
                            (assoc-in [:live :attempted-at] nil)
                            ;; 再試行は同じ票の記録を置き換え、受入時刻を新しくする
                            (update :accepted #(vec (take-last 20 (conj (vec (remove (fn [a] (= ticket (:ticket a))) %))
                                                                        {:ticket ticket :key (:key o) :at (str (now)) :claims (:claims o)
                                                                         :ci-run-id (get-in s [:ci :input-run-id])}))))
                            (assoc :suppressed nil :last-accepted {:ticket ticket :at (str (now))})))
          (stop-point! "state")
          (when (and cand (seq live-claims))
            (let [base (if (fs/exists? (live-baseline-path)) (:facts (read-json (live-baseline-path))) [])
                  tmp (str (live-baseline-path) ".tmp")]
              (write-json! tmp {:schema 1 :ticket ticket :facts (apply-claims base live-claims (:facts cand))})
              (fs/move tmp (live-baseline-path) {:replace-existing true :atomic-move true})))
          (stop-point! "baseline")
          (drop-open! ticket)
          (stop-point! "drop-open")
          (drop-candidates! ticket))
        (write-status!)
        (println "accepted" ticket))))))

(defn claims-of [ticket]
  (or (:claims (find-open ticket))
      (:claims (last (filter #(= ticket (:ticket %)) (:accepted (read-state)))))))

(defn iac-baseline!
  "票の担当分だけを IaC の基準へ反映したファイルを作る。facts は監査した staging の collect 結果。"
  [{:keys [ticket facts baseline out]}]
  (let [claims (claims-of ticket)]
    (when-not claims (throw (ex-info (str "no claims for " ticket) {})))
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
  (let [r (rules)]
    (write-json! (candidate-path ticket)
                 {:schema 1 :ticket ticket :facts (vec (remove #(excluded? r %) (normalize-live (json/parse-string (slurp snapshot) true))))})))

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
      "tick" (tick!)
      "status" (status!)
      "accept" (try (accept! (if (= a "--ticket") b (throw (ex-info "usage: accept --ticket BOXP-N" {}))))
                   (catch clojure.lang.ExceptionInfo e (fail e)))
      "iac-baseline" (let [o (opts (rest *command-line-args*))]
                       (if (every? o [:ticket :facts :baseline :out])
                         (try (iac-baseline! o) (catch clojure.lang.ExceptionInfo e (fail e)))
                         (do (println "usage: iac-baseline --ticket BOXP-N --facts FACTS.json --baseline iac-baseline.json --out OUT.json") (System/exit 2))))
      "live-candidate" (if (and (= a "--ticket") b c)
                         (set-live-candidate! b c)
                         (do (println "usage: live-candidate --ticket BOXP-N SNAPSHOT.json") (System/exit 2)))
      "seed-live" (seed-live! a)
      "mark-published" (mark-published! a)
      (do (println "usage: refresh.bb tick|status|accept --ticket BOXP-N|iac-baseline --ticket BOXP-N --facts F --baseline B --out O|live-candidate --ticket BOXP-N SNAPSHOT.json") (System/exit 2)))))
