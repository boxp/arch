#!/usr/bin/env bb
;; BOXP-858: the weekly, read-only inventory of GitHub Actions workflows that take 5 minutes or more.
;; The rules are in the vault note Projects/ci-weekly-inventory/spec.md (the numbers below, R1..R13,
;; are the numbers of that note). GitHub is only read (GET); nothing is re-run or changed there.
;;
;;   bb ci_inventory.bb tick              (Codex cron job `ci-weekly-inventory`, :runner "command")
;;   bb ci_inventory.bb report [MONDAY]   (print a report from the saved data; writes nothing)
;;
;; Environment: CODEX_TASK_BOARD_VAULT, CI_INVENTORY_STATE_DIR, TASK_BOARD_HELPER, TASK_BOARD_TODOS.
(ns ci-inventory
  (:require [babashka.fs :as fs] [babashka.http-client :as http] [babashka.process :as p]
            [cheshire.core :as json] [clojure.edn :as edn] [clojure.string :as str])
  (:import [java.time Instant LocalDate ZoneId DayOfWeek Duration]
           [java.time.temporal TemporalAdjusters]
           [java.util.concurrent Executors Callable]))

(def owner "boxp")
(def zone (ZoneId/of "Asia/Tokyo"))
(def slow 300)
(def baseline-weeks 4)
(def keep-weeks 12)
(def max-attempts 4)
(def min-remaining 1000)
(def threads 8)

(defn env [k d] (let [v (System/getenv k)] (if (str/blank? v) d v)))
(def home (System/getProperty "user.home"))
(def ^:dynamic *vault* (env "CODEX_TASK_BOARD_VAULT" "/home/boxp/Documents/obsidian-headless/BOXP"))
(def ^:dynamic *state-dir* (env "CI_INVENTORY_STATE_DIR" (str home "/.codex-task-board/ci-inventory")))
(def ^:dynamic *helper* (env "TASK_BOARD_HELPER" (str home "/.claude/skills/obsidian-task-board/bin/task-board.bb")))
(def ^:dynamic *todos* (env "TASK_BOARD_TODOS" "/opt/codex-workspace/task-board/task_board_todos.bb"))

;; --- time -----------------------------------------------------------------------------------------

(defn week-start ^Instant [day] (.toInstant (.atStartOfDay (LocalDate/parse day) zone)))
(defn plus-days [day n] (str (.plusDays (LocalDate/parse day) n)))
(defn week-window [day] [(week-start day) (.minusSeconds (week-start (plus-days day 7)) 1)])
(defn last-finished-week [^Instant now]
  (-> (.toLocalDate (.atZone now zone))
      (.with (TemporalAdjusters/previousOrSame DayOfWeek/MONDAY)) (.minusDays 7) str))
(defn secs [a b] (.getSeconds (Duration/between (Instant/parse a) (Instant/parse b))))

;; --- GitHub (GET only) ---------------------------------------------------------------------------

(def token (delay (let [r @(p/process ["gh" "auth" "token"] {:out :string :err :string})]
                    (when-not (zero? (:exit r)) (throw (ex-info "gh auth token failed" {})))
                    (str/trim (:out r)))))
(def remaining (atom nil))

(defn api
  "GET one page. Tries three times; stops early when the shared rate limit runs low (R13)."
  [path]
  (when (some-> @remaining (< min-remaining))
    (throw (ex-info (str "GitHub の残り枠が " min-remaining " 未満") {})))
  (loop [n 1]
    (let [r (try (http/get (str "https://api.github.com/" path)
                           {:headers {"Authorization" (str "Bearer " @token) "Accept" "application/vnd.github+json"
                                      "User-Agent" "ci-inventory"}
                            :timeout 30000 :throw false})
                 (catch Exception e {:status 0 :error (.getSimpleName (class e))}))]
      (some->> (get-in r [:headers "x-ratelimit-remaining"]) parse-long (reset! remaining))
      (cond (= 200 (:status r)) (json/parse-string (:body r) true)
            (< n 3) (do (Thread/sleep (* n 2000)) (recur (inc n)))
            :else (throw (ex-info (str "HTTP " (:status r) (some->> (:error r) (str " "))) {}))))))

(defn in-parallel
  "f over xs on a few threads, in order."
  [f xs]
  (let [pool (Executors/newFixedThreadPool threads)]
    (try (mapv deref (mapv (fn [x] (.submit pool ^Callable (fn [] (f x)))) xs))
         (finally (.shutdown pool)))))

(defn list-repos []
  (loop [page 1 acc []]
    (let [xs (api (str "user/repos?affiliation=owner&per_page=100&page=" page))
          acc (into acc xs)]
      (if (= 100 (count xs))
        (recur (inc page) acc)
        (->> acc (remove :archived) (remove :fork) (filter #(= owner (get-in % [:owner :login]))) (map :name) sort vec)))))

(defn slim-run [repo r]
  {:id (:id r) :repo repo :wf (:path r) :name (:name r) :event (:event r) :sha (:head_sha r)
   :attempt (:run_attempt r) :status (:status r) :concl (:conclusion r)
   :created (:created_at r) :started (or (:run_started_at r) (:created_at r)) :ended (:updated_at r)})

(defn list-runs
  "All runs of the week in the repositories. The API returns at most 1000 runs for one search, so a
  window with 1000 or more is split in two (R3). The first pages of all windows are read together,
  then all other pages, because one busy repository alone needs more than 50 pages. Each page is cut
  down to the needed fields at once: the full pages of a week do not fit in memory comfortably."
  [repos day]
  (let [url (fn [{:keys [repo a b]} page] (str "repos/" owner "/" repo "/actions/runs?per_page=100&created=" a ".." b "&page=" page))
        miss (fn [{:keys [repo a b]} why] {:repo repo :what (str "実行一覧 " a " から " b) :why why})
        read-page (fn [[w page]] (try (let [data (api (url w page))]
                                        {:w w :page page :total (:total_count data)
                                         :runs (mapv #(slim-run (:repo w) %) (:workflow_runs data))})
                                      (catch Exception e {:w w :page page :error (ex-message e)})))
        length (fn [{:keys [a b]}] (.getSeconds (Duration/between a b)))
        split (fn [{:keys [a b] :as w}]
                (let [mid (.plusSeconds ^Instant a (quot (length w) 2))]
                  [(assoc w :b mid) (assoc w :a (.plusSeconds mid 1))]))
        [a b] (week-window day)
        firsts (loop [todo (mapv (fn [r] {:repo r :a a :b b}) repos) acc []]
                 (if (empty? todo) acc
                     (let [got (in-parallel read-page (map #(vector % 1) todo))
                           big? (fn [g] (and (not (:error g)) (>= (:total g) 1000) (>= (length (:w g)) 60)))]
                       (recur (vec (mapcat (comp split :w) (filter big? got))) (into acc (remove big? got))))))
        rest-pages (in-parallel read-page
                                (for [g firsts :when (not (:error g))
                                      page (range 2 (inc (min 10 (quot (+ (:total g) 99) 100))))] [(:w g) page]))
        pages (group-by :w (concat firsts rest-pages))
        missing (for [[w gs] pages
                      :let [errors (filter :error gs)
                            total (some #(when (= 1 (:page %)) (:total %)) gs)
                            short (when total (- total (count (distinct (map :id (mapcat :runs gs))))))]
                      m (cond (seq errors) (map #(miss w (str (:page %) " ページ目: " (:error %))) errors)
                              (pos? short) [(miss w (str short " 件足りない"))])] m)]
    {:missing (vec missing)
     :runs (->> pages vals (mapcat identity) (mapcat :runs)
                (reduce (fn [m x] (assoc m (:id x) x)) {}) vals (sort-by :id) vec)}))

(defn wall [r] (secs (:started r) (:ended r)))
(defn measured? [r] (and (= "completed" (:status r)) (= "success" (:concl r)) (= 1 (:attempt r))))

(defn add-jobs [r]
  (try
    (let [jobs (loop [page 1 acc []]
                 (let [xs (:jobs (api (str "repos/" owner "/" (:repo r) "/actions/runs/" (:id r) "/jobs?per_page=100&page=" page)))
                       acc (into acc xs)]
                   (if (= 100 (count xs)) (recur (inc page) acc) acc)))
          jobs (->> jobs (filter #(and (:started_at %) (:completed_at %) (not= "skipped" (:conclusion %))))
                    (mapv (fn [j] {:name (:name j) :concl (:conclusion j) :created (or (:created_at j) (:started_at j))
                                   :started (:started_at j) :completed (:completed_at j)})))]
      (cond-> (assoc r :jobs jobs) (seq jobs) (assoc :ended (last (sort (map :completed jobs))))))
    (catch Exception e (assoc r :jobs-missing (ex-message e)))))

(defn collect-week
  "The runs of one week. With :repos only those repositories are read; :jobs reads the jobs of slow runs."
  [day {:keys [repos jobs]}]
  (try
    (let [repos (or repos (list-repos))
          listed (list-runs repos day)
          runs (:runs listed)
          runs (if jobs (in-parallel #(if (and (measured? %) (>= (wall %) slow)) (add-jobs %) %) runs) runs)
          bad (filter :jobs-missing runs)]
      {:week day :repos (vec repos) :runs runs
       :missing (into (:missing listed)
                      (map (fn [r] {:repo (:repo r) :what (str "job の時刻 run " (:id r)) :why (:jobs-missing r)}) bad))})
    (catch Exception e {:week day :repos [] :runs [] :missing [{:repo "*" :what "リポジトリ一覧" :why (ex-message e)}]})))

;; --- measures ------------------------------------------------------------------------------------

(defn median [xs]
  (when (seq xs)
    (let [v (vec (sort xs)) n (count v)]
      (if (odd? n) (v (quot n 2)) (Math/round (/ (+ (v (quot n 2)) (v (dec (quot n 2)))) 2.0))))))
(defn p90 [xs] (when (seq xs) (let [v (vec (sort xs))] (v (dec (int (Math/ceil (* 0.9 (count v)))))))))

(defn covered
  "Seconds covered by the union of [from to] intervals."
  [ivs]
  (loop [[[a b] & more] (sort (filter (fn [[a b]] (< a b)) ivs)) end nil total 0]
    (cond (nil? a) total
          (or (nil? end) (> a end)) (recur more b (+ total (- b a)))
          :else (recur more (max end b) (+ total (max 0 (- b end)))))))

(defn breakdown
  "R4: split the run into time in which some job runs, time in which jobs only wait for a runner, and
  the rest; and the longest job on the dependency path that ends with the last job."
  [r]
  (let [t #(max 0 (secs (:started r) %))
        jobs (map (fn [j] {:name (:name j) :c (t (:created j)) :s (t (:started j)) :e (t (:completed j))}) (:jobs r))]
    (when (seq jobs)
      (let [exec (covered (map (juxt :s :e) jobs))
            busy (covered (concat (map (juxt :s :e) jobs) (map (juxt :c :s) jobs)))
            path (loop [j (apply max-key :e jobs) acc []]
                   (let [before (filter #(and (<= (:e %) (+ 5 (:c j))) (< (:s %) (:s j))) jobs)
                         acc (conj acc j)]
                     (if (seq before) (recur (apply max-key :e before) acc) acc)))]
        {:exec exec :queue (- busy exec) :other (- (max busy (wall r)) busy)
         :bottleneck (:name (apply max-key #(- (:e %) (:s %)) path))}))))

(defn pr? [r] (contains? #{"pull_request" "pull_request_target"} (:event r)))

(defn pr-heads
  "R5: one entry per commit whose first wave of PR runs all finished at the first attempt."
  [runs]
  (for [[[repo sha] rs] (group-by (juxt :repo :sha) (filter pr? runs))
        :let [t0 (first (sort (map :created rs)))
              wave (remove #(= "skipped" (:concl %)) (filter #(<= (secs t0 (:created %)) 600) rs))]
        :when (and (seq wave)
                   (every? #(and (= "completed" (:status %)) (= 1 (:attempt %))
                                 (not (contains? #{"cancelled" "action_required" "stale"} (:concl %)))) wave))
        :let [ends (->> wave (group-by :wf) (map (fn [[wf xs]] [(secs t0 (last (sort (map :ended xs)))) wf])) (sort-by first >))
              [[sec last-wf] [second-sec]] ends]]
    {:repo repo :sha sha :sec sec :last last-wf :gap (- sec (or second-sec 0))}))

(def ansible-pattern #"(?i)ansible|orange-pi|sdcard|build-worker-image|upgrade-k8s|worker-hwe-kernel|planned-reboot")
(defn ansible? [r] (boolean (re-find ansible-pattern (str (:wf r) " " (:name r)))))
(defn row-key [r] [(:repo r) (:wf r) (if (pr? r) :pr :other)])

(defn trend [n now weekly seen? ansible]
  (let [weekly (keep (fn [xs] (when (>= (count xs) 3) (median xs))) weekly)
        base (when (>= (count weekly) 2) (median weekly))
        grown? (fn [ratio plus] (and (>= now (* ratio base)) (>= now (+ base plus))))]
    (merge {:base base}
           (cond (not seen?) {:trend :new}
                 (or (< n 3) (nil? base)) {:trend :unknown}
                 (grown? 1.25 60) {:trend :worse :big (and ansible (grown? 1.5 300))}
                 (and (<= now (* 0.8 base)) (<= now (- base 60))) {:trend :better}
                 :else {:trend :flat}))))

(defn job-rows [slow-runs]
  (->> (for [r slow-runs j (:jobs r)] {:job (:name j) :sec (secs (:started j) (:completed j)) :run (:id r)
                                       :queue (max 0 (secs (:created j) (:started j))) :wait (max 0 (secs (:started r) (:created j)))})
       (group-by :job)
       (keep (fn [[job xs]]
               (let [long (filter #(>= (:sec %) slow) xs)]
                 (when (seq long)
                   {:job job :slow (count long) :n (count xs) :median (median (map :sec xs)) :max (apply max (map :sec xs))
                    :max-run (:run (apply max-key :sec xs)) :queue (median (map :queue xs)) :wait (median (map :wait xs))}))))
       (sort-by (comp - :median)) vec))

(defn analyse
  "Rows of the report from this week's data and the weeks before it (R4..R10)."
  [this before]
  (let [heads (group-by (juxt :repo :last) (filter #(>= (:sec %) slow) (pr-heads (:runs this))))
        old (mapv #(group-by row-key (:runs %)) before)]
    (for [[k runs] (group-by row-key (:runs this))
          :let [[repo wf class] k
                ok (filter measured? runs)
                times (map wall ok)
                slow-ok (filter #(>= (wall %) slow) ok)
                slow-failures (count (filter #(and (contains? #{"failure" "timed_out"} (:concl %)) (>= (wall %) slow)) runs))]
          :when (or (seq slow-ok) (pos? slow-failures))
          :let [n (count ok) mid (median times) top (when (seq ok) (apply max-key wall ok))
                name (:name (last runs)) ansible (ansible? {:wf wf :name name})
                blocked (when (= :pr class) (get heads [repo wf]))
                gap (median (map :gap blocked))
                kind (cond (< n 3) :few (>= mid slow) :steady (>= (count slow-ok) 3) :sometimes :else :single)
                priority (cond (= :other class) :C (and (>= (count blocked) 3) (>= gap 60)) :A :else :B)
                t (trend n mid (map #(map wall (filter measured? (get % k))) old) (some #(contains? % k) old) ansible)
                parts (keep breakdown slow-ok)]]
      (merge t {:key k :repo repo :wf wf :class class :name name :ansible ansible :n n :median mid :p90 (p90 times)
                :max (some-> top wall) :max-run (:id top) :slow (count slow-ok) :slow-failures slow-failures
                :fail-run (:id (last (filter #(and (contains? #{"failure" "timed_out"} (:concl %)) (>= (wall %) slow)) runs)))
                :typical-run (:id (when (seq slow-ok) (nth (sort-by wall slow-ok) (quot (count slow-ok) 2))))
                :reruns (count (filter #(> (:attempt %) 1) runs)) :kind kind :priority priority
                :outlier (boolean (and (#{:steady :sometimes} kind) (>= (wall top) (* 2 mid)) (>= (wall top) (+ mid 300))))
                :blocks (count blocked) :gap gap
                :exec (median (map :exec parts)) :queue (median (map :queue parts)) :other (median (map :other parts))
                :bottleneck (some->> (seq (map :bottleneck parts)) frequencies (apply max-key val) key)
                :jobs (job-rows slow-ok)
                :important (boolean (if ansible (:big t)
                                        (and (= :A priority) (#{:steady :sometimes} kind) (#{:new :worse} (:trend t)))))}))))

;; --- tickets -------------------------------------------------------------------------------------

(def notice-mark "ci-inventory-notice")
(defn short-key [row] (str (:repo row) "/" (last (str/split (:wf row) #"/"))))

(defn read-tickets []
  (for [f (fs/glob (fs/path *vault* "Tickets") "BOXP-*.md")
        :let [text (slurp (str f)) id (second (re-find #"(BOXP-\d+)\.md$" (str f)))]
        :when (and id (not (str/includes? text notice-mark)))]
    {:id id :open (not= "done" (second (re-find #"(?m)^status:\s*(\S+)" text)))
     :marks (set (map second (re-seq #"(?m)^\s*(?:-\s+)?ci-inventory::\s*(\S+)" text)))
     :head (first (str/split text #"(?m)^## Notes"))}))

(defn with-tickets [rows tickets]
  (let [number #(parse-long (subs (:id %) 5))]
    (map (fn [row]
           (let [word #(re-pattern (str "(?<![\\w.-])" (java.util.regex.Pattern/quote %) "(?![\\w-])"))
                 file (word (last (str/split (:wf row) #"/")))
                 repo (word (str owner "/" (:repo row)))
                 marked (filter #(contains? (:marks %) (short-key row)) tickets)
                 handled (filter :open marked)
                 named (concat marked (filter #(and (re-find file (:head %)) (re-find repo (:head %))) tickets))]
             (assoc row :handled (mapv :id handled)
                    :related (->> (concat handled (sort-by (juxt (comp not :open) (comp - number)) named)) distinct (take 3)
                                  (mapv #(select-keys % [:id :open]))))))
         rows)))

(defn sh! [& args]
  (let [r @(p/process (vec args) {:out :string :err :string})]
    (when-not (zero? (:exit r)) (throw (ex-info (str "task-board helper failed: " (str/trim (:err r))) {})))
    (:out r)))

(defn read-notices
  "The tickets this script made (the mark is a line of its own), newest first."
  []
  (->> (for [f (fs/glob (fs/path *vault* "Tickets") "BOXP-*.md")
             :let [text (slurp (str f)) id (second (re-find #"(BOXP-\d+)\.md$" (str f)))
                   head (first (str/split text #"(?m)^## Notes"))
                   field #(second (re-find (re-pattern (str "(?m)^" % ":[ \\t]*(\\S+)")) head))]
             :when (and id (re-find (re-pattern (str "(?m)^" notice-mark "\\s*$")) head))]
         {:id id :status (field "status") :assignee (field "assignee") :lines (str/split-lines head)})
       (sort-by #(- (parse-long (subs (:id %) 5))))))

(def other-mark "Marks a line about the runs that are not PR runs." "（PR 以外）")
(defn destination
  "R11: :skip, the id of the notice that gets a TODO, or :new."
  [notices week row]
  (let [named (re-pattern (str "(?<![\\w./-])" (java.util.regex.Pattern/quote (short-key row)) "（"))
        lines (fn [n] (filter #(re-find named %) (:lines n)))
        same-class? #(= (= :other (:class row)) (str/includes? % (str (short-key row) other-mark)))
        first-id (fn [pred] (:id (first (filter pred notices))))]
    (cond
      ;; An unfinished TODO on a finished notice is one that landed too late: nobody will do it.
      (some (fn [n] (some #(and (str/includes? % (str week " の週")) (same-class? %)
                                (not (and (= "done" (:status n)) (str/starts-with? % "- [ ] TD-")))) (lines n))) notices) :skip
      :else (or (first-id #(and (#{"ready" "in-progress" "waiting" "blocked"} (:status %)) (seq (lines %))))
                (first-id #(and (#{"ready" "in-progress"} (:status %)) (not (#{nil "boxp"} (:assignee %)))))
                :new))))

;; --- report --------------------------------------------------------------------------------------

(defn mins [s] (if s (format "%.1f" (/ s 60.0)) "—"))
(defn cell [s] (-> (str s) (str/replace #"[\r\n|]" " ") (str/replace "[[" "[ [")))
(defn run-link [repo id label] (if id (str "[" label "](https://github.com/" owner "/" repo "/actions/runs/" id ")") label))
(def kind-ja {:steady "常時" :sometimes "時々" :single "単発" :few "標本不足"})
(def trend-ja {:worse "悪化" :better "改善" :flat "横ばい" :new "新規" :unknown "比較不可"})
(defn trend-cell [r]
  (str (when (:important r) "**") (trend-ja (:trend r)) (when (:big r) "（大）") (when (:important r) "**")
       (when (:base r) (str "（基準 " (mins (:base r)) "）"))))
(defn related-cell [r] (if (seq (:related r)) (str/join " " (map #(str "[[Tickets/" (:id %) "]]" (if (:open %) "(未完)" "(完了)")) (:related r))) "—"))
(defn table [head rows] (str "| " (str/join " | " head) " |\n|" (str/join "|" (repeat (count head) "---")) "|\n"
                             (str/join "\n" (map #(str "| " (str/join " | " (map (fn [c] (if (map? c) (:raw c) (cell c))) %)) " |") rows)) "\n"))
(defn workflow-table [rows]
  (if (empty? rows) "該当なし。\n"
      (table ["workflow" "区分" "傾向" "成功 n（5分以上）" "中央値" "90%点" "最大" "実行/キュー/その他" "律速 job" "PR を待たせた件数（余分に待った中央値）" "失敗5分以上・再実行" "関連票"]
             (for [r rows]
               [(str (:repo r) " / " (:name r) (when-not (= :pr (:class r)) "（PR 以外）")) (str (kind-ja (:kind r)) (when (:outlier r) "・外れ値あり")) (trend-cell r)
                (str (:n r) "（" (:slow r) "）") (run-link (:repo r) (:typical-run r) (mins (:median r))) (mins (:p90 r))
                (run-link (:repo r) (:max-run r) (mins (:max r))) (str (mins (:exec r)) "/" (mins (:queue r)) "/" (mins (:other r)))
                (or (:bottleneck r) "—") (if (= :pr (:class r)) (str (:blocks r) "（" (mins (:gap r)) "）") "—")
                (str (run-link (:repo r) (:fail-run r) (str (:slow-failures r))) "・" (:reruns r)) {:raw (related-cell r)}]))))

(defn report [week this before rows told]
  (let [normal (remove :ansible rows) usual? (comp #{:steady :sometimes} :kind)
        by-wait (fn [xs] (sort-by #(- (* (:blocks %) (or (:gap %) 0))) xs))
        by-time (fn [xs] (sort-by #(- (or (:median %) 0)) xs))
        pick (fn [prio] (filter #(and (= prio (:priority %)) (usual? %)) normal))
        heads (group-by :repo (pr-heads (:runs this)))
        jobs (->> (for [r rows j (:jobs r)] (assoc j :row r)) (sort-by #(- (* (:slow %) (:median %)))))
        missing (concat (:missing this) (mapcat :missing before))
        unfinished (count (remove #(= "completed" (:status %)) (:runs this)))]
    (str "# 5分以上かかる CI の週次棚卸し: " week " の週\n\n"
         "自動生成（`ci_inventory.bb`、読み取りだけ）。手で直しても次の生成で消えます。決まりは [[Projects/ci-weekly-inventory/spec]]。\n\n"
         "- 期間: " week " 00:00 から " (plus-days week 7) " 00:00 JST の直前まで\n"
         "- 実行 " (count (:runs this)) " 件、実行のあったリポジトリ " (count (distinct (map :repo (:runs this)))) " / 見たリポジトリ " (count (:repos this)) "\n"
         "- 5分以上: " (count rows) " 行（PR を待たせる A " (count (pick :A)) "、PR だが A でない B " (count (pick :B)) "、PR 以外 C " (count (pick :C))
         "、単発・標本不足 " (count (remove usual? normal)) "、Ansible・OS イメージ " (count (filter :ansible rows)) "）\n"
         "- 今回知らせたもの: " (if (seq told) (str/join "、" (map #(str (short-key %) " " (trend-ja (:trend %))) told)) "なし") "\n"
         "- 取得漏れ: " (if (seq missing) (str (count missing) " 件（末尾）") "なし") "、週の終わりから取得までに終わっていない実行 " unfinished " 件\n\n"
         "時間の単位は分。中央値のリンクは代表の実行、最大のリンクはその実行。「余分に待った」は 2 番目に遅い workflow との差。\n\n"
         "## A: PR の完了を待たせている（優先）\n\n" (workflow-table (by-wait (pick :A)))
         "\n## B: PR で動くが、待たせた件数が少ないか並列で隠れている（観測）\n\n" (workflow-table (by-time (pick :B)))
         "\n## C: PR 以外（main への push・定期・手動）\n\n" (workflow-table (by-time (pick :C)))
         "\n## 別枠: Ansible 系・OS イメージ\n\n時間がかかること自体は問題にせず、基準の 1.5 倍かつ +5 分以上の悪化だけを知らせます。\n\n" (workflow-table (by-time (filter :ansible rows)))
         "\n## 単発・標本不足（傾向とみなさない）\n\n" (workflow-table (by-time (remove usual? normal)))
         "\n## 5分以上の job（回数 × 中央値の順、上位 40）\n\n"
         (if (empty? jobs) "該当なし。\n"
             (table ["workflow" "job" "5分以上 / 読んだ実行" "中央値" "最大" "依存待ち" "キュー"]
                    (for [j (take 40 jobs) :let [r (:row j)]]
                      [(str (:repo r) " / " (:name r) (when-not (= :pr (:class r)) "（PR 以外）")) (:job j) (str (:slow j) " / " (:n j)) (mins (:median j))
                       (run-link (:repo r) (:max-run j) (mins (:max j))) (mins (:wait j)) (mins (:queue j))])))
         (when (> (count jobs) 40) (str "\nほか " (- (count jobs) 40) " 件は元データにあります。\n"))
         "\n## PR 1 commit の全 check 完了\n\n"
         (table ["リポジトリ" "commit 数" "中央値" "90%点" "5分以上"]
                (for [[repo hs] (sort-by (comp - count val) heads) :let [xs (map :sec hs)]]
                  [repo (count hs) (mins (median xs)) (mins (p90 xs)) (count (filter #(>= % slow) xs))]))
         "\n## 取得の範囲と漏れ\n\n"
         "- 比較に使った週（実行件数）: " (str/join "、" (map #(str (:week %) "（" (count (:runs %)) "）") before)) "\n"
         "- 実行のあったリポジトリ（件数）: " (str/join "、" (map (fn [[k v]] (str k " " v)) (sort-by (comp - val) (frequencies (map :repo (:runs this)))))) "\n"
         (if (seq missing) (str/join "" (map #(str "- 漏れ: " (:repo %) " — " (:what %) " — " (cell (:why %)) "\n") missing)) "- 漏れなし\n")
         "- 測っていないもの: GitHub の外の待ち（codex review など）、5分未満の実行の job\n")))

;; --- tick ----------------------------------------------------------------------------------------

(defn write-atomic! [path text]
  (let [tmp (str path ".tmp")]
    (fs/create-dirs (fs/parent path)) (spit tmp text)
    (fs/move tmp path {:replace-existing true :atomic-move true})))
(defn state-file [] (str (fs/path *state-dir* "state.edn")))
(defn week-file [day] (str (fs/path *state-dir* "weeks" (str day ".json"))))
(defn note-file [n] (str (fs/path *vault* "Projects/ci-weekly-inventory" n)))
(defn read-state [] (if (fs/exists? (state-file)) (edn/read-string (slurp (state-file))) {}))
(defn read-week [day] (when (fs/exists? (week-file day)) (json/parse-string (slurp (week-file day)) true)))
(defn save-week! [data] (write-atomic! (week-file (:week data)) (json/generate-string data)))

(defn earlier-week!
  "A saved complete week, otherwise it is read again for the repositories of this week."
  [day repos]
  (let [saved (read-week day)]
    (if (and saved (empty? (:missing saved)) (every? (set (:repos saved)) repos)) saved
        (doto (collect-week day {:repos repos}) save-week!))))

(defn told-before? [told row]
  (when-let [m (get told (pr-str (:key row)))] (not (and (>= (:median row) (* 1.25 m)) (>= (:median row) (+ m 60))))))

(defn notice-line
  "One line: the workflow, the class and the week in it are what `destination` looks for."
  [week r]
  (-> (str (short-key r) (when (= :other (:class r)) other-mark) "（" (:name r) "）: " (trend-ja (:trend r)) "、中央値 " (mins (:median r)) " 分"
           (when (:base r) (str "（前 4 週の基準 " (mins (:base r)) " 分）")) "、律速 job " (or (:bottleneck r) "不明")
           (when (= :pr (:class r)) (str "、PR を待たせた commit " (:blocks r) " 件・余分に待った中央値 " (mins (:gap r)) " 分"))
           "、実行 https://github.com/" owner "/" (:repo r) "/actions/runs/" (:typical-run r)
           (when (seq (:related r)) (str "、関連票 " (related-cell r))) "、" week " の週")
      (str/replace #"\s+" " ")))

(def todo-done-when "原因・直近の再現性・PR 待ちへの影響・対策案・優先順位・担当と次の手順を、この票の報告に足す。CI・runner・本番設定の変更と再実行はしない")
(def acceptance
  (str "- [ ] Context の検出すべてについて、原因・直近の再現性・PR 待ちへの影響を、実行記録とログの読み取りで調べ、根拠つきで書く。\n"
       "- [ ] それぞれに対策案・優先順位・担当と次の手順（または変更しない理由）を書く。既存の票が扱っているものはその票に任せ、重ねて起票しない。\n"
       "- [ ] 報告を `Projects/ci-weekly-inventory/followup-<この票の番号>.md` に置く。作業中に足された必須 TODO も同じ条件で調べる。\n"
       "- [ ] この票では CI・必須チェック・runner・本番設定の変更も CI の再実行もしない。対策の実施は、本人が選んだ後に別の票で行う。"))

(defn add-todo!
  "True when the notice still was open after the TODO landed. The lane and the assignee stay as they are."
  [id week row]
  (sh! "bb" *todos* "add" id "--vault" *vault* "--source" "ci-weekly-inventory" "--required"
       "--text" (notice-line week row) "--ac" todo-done-when)
  (boolean (some #(and (= id (:id %)) (not= "done" (:status %))) (read-notices))))

(defn create-notice! [week rows]
  (let [body (fs/create-temp-file {:prefix "ci-inventory-" :suffix ".md"})]
    (try
      (spit (str body) (str notice-mark "\n\n" (str/join "\n" (map #(str "- " (notice-line week %)) rows))
                            "\n\n全体: [[Projects/ci-weekly-inventory/weeks/" week "]]\n\n"
                            "改善票を作るときは、その票に `ci-inventory:: <repo>/<workflow ファイル名>` の行を入れると、開いている間は重ねて知らせません。決まり: [[Projects/ci-weekly-inventory/spec]]\n"))
      (sh! "bb" *helper* "create" "--vault" *vault* "--title" (str "CI の週次棚卸し: 新規・悪化 " (count rows) " 件の調査（" week " の週）")
           "--lane" "Ready" "--assignee" "claude-opus" "--priority" "medium" "--repo" (str owner "/" (:repo (first rows))) "--json"
           "--summary" (str "5分以上かかる CI の週次棚卸しで、PR の完了を待たせる新規・悪化、または Ansible 系の大きな悪化が見つかりました。"
                            "担当 claude-opus が、原因調査・影響評価・対策の提案と報告まで行います。CI は変更していません。")
           "--acceptance" acceptance "--context-file" (str body))
      (finally (fs/delete-if-exists body)))))

(defn notify! [week rows]
  (let [notices (read-notices)
        left (filterv (fn [row]
                        (let [to (destination notices week row)]
                          (case to :skip false :new true (not (add-todo! to week row)))))
                      rows)]
    (when (seq left) (create-notice! week left))))

(defn tick! [now]
  (when-not (fs/directory? *vault*) (throw (ex-info (str "vault not found: " *vault*) {})))
  (let [week (last-finished-week now) state (read-state)]
    (if (= week (:reported state))
      (println (str "ci-inventory: " week " is already reported"))
      (let [this (doto (collect-week week {:jobs true}) save-week!)
            repos (vec (sort (distinct (map :repo (:runs this)))))
            before (mapv #(earlier-week! (plus-days week (* -7 %)) repos) (range baseline-weeks 0 -1))
            missing (concat (:missing this) (mapcat :missing before))
            incomplete (set (map :repo missing))
            rows (vec (with-tickets (analyse this before) (read-tickets)))
            told (into {} (remove (fn [[k _]] (some #(and (= k (pr-str (:key %))) (>= (:n %) 3) (not (#{:worse :new} (:trend %)))) rows)) (:told state)))
            tell (if (incomplete "*") []
                     (filterv #(and (:important %) (empty? (:handled %)) (not (incomplete (:repo %))) (not (told-before? told %))) rows))
            text (report week this before rows tell)
            _ (doseq [n [(str "weeks/" week ".md") "latest.md"]] (write-atomic! (note-file n) text))
            _ (notify! week tell)
            attempts (inc (get-in state [:attempts week] 0))
            done (or (empty? missing) (>= attempts max-attempts))]
        (write-atomic! (state-file)
                       (pr-str {:told (into told (map (fn [r] [(pr-str (:key r)) (:median r)]) tell)) :attempts {week attempts}
                                        :reported (if done week (:reported state)) :ticked-at (str now)}))
        (doseq [f (fs/glob (fs/path *state-dir* "weeks") "*.json")
                :when (neg? (compare (fs/file-name f) (plus-days week (* -7 keep-weeks))))] (fs/delete f))
        (println (str "ci-inventory: " week " " (count (:runs this)) " runs, " (count rows) " rows, " (count tell) " told"
                      (when (seq missing) (str ", " (count missing) " missing" (when-not done " (will retry)")))))))))

(defn print-report! [week]
  (let [week (or week (last-finished-week (Instant/now))) this (read-week week)]
    (when-not this (throw (ex-info (str "no saved data for " week) {})))
    (let [before (vec (keep #(read-week (plus-days week (* -7 %))) (range baseline-weeks 0 -1)))]
      (println (report week this before (vec (with-tickets (analyse this before) (read-tickets))) [])))))

(when (= *file* (System/getProperty "babashka.file"))
  (try (case (first *command-line-args*)
         "tick" (tick! (Instant/now))
         "report" (print-report! (second *command-line-args*))
         (throw (ex-info "usage: ci_inventory.bb tick | report [MONDAY]" {})))
       (catch Exception e (binding [*out* *err*] (println "ci-inventory:" (ex-message e))) (System/exit 1))))
