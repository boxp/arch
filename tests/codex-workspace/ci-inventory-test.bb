#!/usr/bin/env bb
;; BOXP-858: the weekly inventory of slow GitHub Actions runs (ci_inventory.bb).
;; The expected results come from the rules and the examples in the vault note
;; Projects/ci-weekly-inventory/spec.md, not from the script. No network: the API
;; function is replaced, and the task-board commands are stand-ins that record their arguments.
;; Only `the-real-helper-and-runner-...` uses the real ones, on a temporary vault.
(require '[clojure.test :refer [deftest is testing run-tests]] '[clojure.string :as str]
         '[babashka.fs :as fs] '[clojure.edn :as edn] '[babashka.process :as p])

(load-file "docker/codex-workspace/ci-inventory/ci_inventory.bb")

(def tmp (str (fs/create-temp-dir {:prefix "ci-inventory-test-"})))
(def week "2026-12-14")
(def weeks-before ["2026-11-16" "2026-11-23" "2026-11-30" "2026-12-07"])
(defn at [day s] (str (.plusSeconds (java.time.Instant/parse (str day "T00:00:00Z")) (long s))))

(def ids (atom 0))
(defn run
  "A finished successful first attempt of `mins` minutes."
  [day mins & {:as more}]
  (let [id (swap! ids inc) start (* 3600 (mod id 20))]
    (merge {:id id :repo "arch" :wf ".github/workflows/slow.yml" :name "Slow" :event "push" :sha (str "s" id)
            :attempt 1 :status "completed" :concl "success"
            :created (at day start) :started (at day start) :ended (at day (+ start (* 60 mins)))}
           more)))

(defn pr-runs
  "PR runs of slow.yml; the first `blocks` of the slow ones finish `gap` minutes after a second
  workflow, in the others the second workflow is last."
  [day mins blocks gap over]
  (let [slow (set (take blocks (map first (filter #(>= (second %) 5) (map-indexed vector mins)))))]
    (mapcat (fn [i m]
              (let [r (run day m :event "pull_request")
                    r (merge r over)
                    other (if (slow i) (- m gap) (+ m 1))]
                [r (merge (run day other :event "pull_request" :sha (:sha r) :wf ".github/workflows/other.yml" :name "Other")
                          {:created (:created r) :started (:started r)
                           :ended (str (.plusSeconds (java.time.Instant/parse (:created r)) (long (* 60 other))))})]))
            (range) mins)))

(defn analyse [this before & {:keys [blocks gap over] :or {blocks 0 gap 2}}]
  (let [mk (fn [day mins b] (if b (pr-runs day mins b gap over) (map #(merge % over) (map #(run day %) mins))))
        rows (ci-inventory/analyse
              {:runs (vec (mk week this blocks)) :missing []}
              (mapv (fn [day m] {:runs (vec (when m (mk day [m m m] (when blocks 0)))) :missing []}) weeks-before before))]
    (first (filter #(= ".github/workflows/slow.yml" (:wf %)) rows))))

(defn verdict [row] [(:kind row) (:trend row) (:priority row) (boolean (:important row))])

(deftest examples-of-the-spec
  (is (= [:steady :flat :A false] (verdict (analyse [8 8 9] [8 8 8 8] :blocks 3))))
  (is (= [:steady :worse :A true] (verdict (analyse [10 10 11] [8 8 8 8] :blocks 3))))
  (is (= [:steady :worse :B false] (verdict (analyse [10 10 11] [8 8 8 8] :blocks 0))))
  (is (= [:steady :new :A true] (verdict (analyse [6 6 7] [nil nil nil nil] :blocks 3))))
  (is (= [:single :flat :B false] (verdict (analyse [2 2 2 2 30] [2 2 2 2] :blocks 1 :gap 28))))
  (is (= [:sometimes :flat :A false] (verdict (analyse [2 2 2 2 6 6 6] [2 2 2 2] :blocks 3 :gap 4))))
  (is (= [:few :unknown :B false] (verdict (analyse [30 30] [8 8 8 8] :blocks 2 :gap 20))))
  (testing "runs outside a PR have priority C and are only recorded"
    (is (= [:steady :worse :C false] (verdict (analyse [10 10 11] [8 8 8 8] :blocks nil)))))
  (testing "one earlier week is not enough to compare, and is not new either"
    (is (= [:steady :unknown :A false] (verdict (analyse [10 10 11] [nil nil nil 8] :blocks 3)))))
  (testing "improvement"
    (is (= :better (:trend (analyse [6 6 6] [8 8 8 8] :blocks 3)))))
  (testing "a blocked PR whose gap is under one minute is not A"
    (is (= :B (:priority (analyse [8 8 9] [8 8 8 8] :blocks 3 :gap 0.5))))))

(deftest ansible-and-os-images-are-a-separate-group
  (let [ansible {:wf ".github/workflows/slow.yml" :name "Plan Ansible"}
        a (analyse [14 14 14] [12 12 12 12] :blocks nil :over ansible)
        b (analyse [28 28 28] [12 12 12 12] :blocks nil :over ansible)]
    (is (:ansible a)) (is (= :flat (:trend a))) (is (not (:important a)))
    (is (= :worse (:trend b))) (is (:important b)))
  (testing "a moderate slowdown is visible but not told"
    (let [r (analyse [16 16 16] [12 12 12 12] :blocks 3 :over {:name "Plan Ansible"})]
      (is (= :worse (:trend r))) (is (not (:important r)))))
  (doseq [f ["build-orange-pi-images.yml" "write-sdcard-image.yml" "build-worker-image.yml" "upgrade-k8s.yml"]]
    (is (ci-inventory/ansible? {:wf (str ".github/workflows/" f) :name "x"}) f))
  (is (not (ci-inventory/ansible? {:wf ".github/workflows/build-codex-workspace-image.yml" :name "Build Codex Workspace Image"}))))

(deftest only-successful-first-attempts-are-measured
  (let [runs [(run week 8) (run week 8) (run week 8) (run week 60 :attempt 2) (run week 40 :concl "failure") (run week 50 :concl "cancelled")]
        r (first (ci-inventory/analyse {:runs runs :missing []} []))]
    (is (= 3 (:n r))) (is (= 480 (:median r))) (is (= 480 (:max r)))
    (is (= 1 (:reruns r))) (is (= 1 (:slow-failures r)))))

(deftest a-workflow-that-only-fails-slowly-is-listed
  (let [r (first (ci-inventory/analyse {:runs [(run week 40 :concl "failure")] :missing []} []))]
    (is (= [0 1 :few] [(:n r) (:slow-failures r) (:kind r)]))))

(deftest outliers (is (:outlier (analyse [8 8 8 8 20] [8 8 8 8] :blocks nil)))
  (is (not (:outlier (analyse [8 8 8 8 12] [8 8 8 8] :blocks nil)))))

(deftest breakdown-of-a-run
  (let [job (fn [n c s e] {:name n :concl "success" :created (at week c) :started (at week s) :completed (at week e)})
        r (run week 1 :started (at week 0) :ended (at week 400) :jobs [(job "a" 0 0 100) (job "b" 100 110 400)])
        b (ci-inventory/breakdown r)]
    (is (= {:exec 390 :queue 10 :other 0} (select-keys b [:exec :queue :other])))
    (is (= "b" (:bottleneck b))))
  (testing "a parallel longer job off the critical path is not the bottleneck"
    (let [job (fn [n c s e] {:name n :concl "success" :created (at week c) :started (at week s) :completed (at week e)})
          b (ci-inventory/breakdown (run week 1 :started (at week 0)
                                         :jobs [(job "long" 0 0 600) (job "n1" 0 0 400) (job "n2" 400 400 720) (job "comment" 720 720 740)]))]
      (is (= "n1" (:bottleneck b))))))

(deftest pr-completion-leaves-out-cancelled-and-late-runs
  (let [base (fn [m & more] (apply run week m :event "pull_request" :sha "h1" :created (at week 0) :started (at week 0) :ended (at week (* 60 m)) more))
        late (run week 5 :event "pull_request" :sha "h1" :wf ".github/workflows/late.yml" :created (at week 7200) :started (at week 7200) :ended (at week 7500))]
    (is (= [{:sec 480 :last ".github/workflows/slow.yml" :gap 300}]
           (map #(select-keys % [:sec :last :gap])
                (ci-inventory/pr-heads [(base 8) (base 3 :wf ".github/workflows/other.yml") late]))))
    (is (empty? (ci-inventory/pr-heads [(base 8) (base 3 :wf ".github/workflows/other.yml" :concl "cancelled")])))))

(defn api-run [i t] {:id i :name "W" :path ".github/workflows/w.yml" :event "push" :head_sha "x" :run_attempt 1
                     :status "completed" :conclusion "success" :created_at t :run_started_at t :updated_at t})

(deftest listing-splits-a-window-of-1000-or-more
  (let [t0 (java.time.Instant/parse "2026-12-13T15:00:00Z")
        all (mapv #(api-run % (str (.plusSeconds t0 (* 240 %)))) (range 2500)) ; one run every 4 minutes
        calls (atom 0)
        api (fn [path]
              (swap! calls inc)
              (let [[_ a b] (re-find #"created=([^.]+Z)\.\.([^&]+Z)" path)
                    page (parse-long (or (second (re-find #"[?&]page=(\d+)" path)) "1"))
                    hit (filterv #(<= 0 (compare (:created_at %) a) ) all)
                    hit (filterv #(<= (compare (:created_at %) b) 0) hit)]
                {:total_count (min 2500 (count hit))
                 :workflow_runs (vec (take 100 (drop (* 100 (dec page)) (take 1000 hit))))}))]
    (with-redefs [ci-inventory/api api]
      (let [r (ci-inventory/list-runs ["arch"] week)]
        (is (= 2500 (count (:runs r)))) (is (= 2500 (count (distinct (map :id (:runs r)))))) (is (empty? (:missing r)))))
    (testing "a failed page is reported as missing, not as zero"
      (with-redefs [ci-inventory/api (fn [p] (if (str/includes? p "&page=2") (throw (ex-info "HTTP 502" {})) (api p)))]
        (is (seq (:missing (ci-inventory/list-runs ["arch"] week))))))))

;; --- tick: the record, the retry and the notice -----------------------------------------------

(def fake-commands
  "Stands in for task-board.bb and task_board_todos.bb: records the call, and writes the ticket the
  way the real ones do (a ticket in the asked lane; a required TODO in Plan). With a file `close`
  next to it, the run of the ticket finishes just before the TODO lands; with `fail`, the add fails."
  '(let [a (vec *command-line-args*) arg (fn [f] (second (drop-while #(not= f %) a)))
         here (babashka.fs/parent *file*) vault (arg "--vault")
         ticket (fn [id] (str vault "/Tickets/" id ".md"))]
     (spit (str here "/calls.edn") (str (pr-str (cond-> a (arg "--context-file") (conj (slurp (arg "--context-file"))))) "\n") :append true)
     (case (first a)
       "create" (let [id (str "BOXP-" (inc (apply max 899 (map #(parse-long (re-find #"\d+" (babashka.fs/file-name %))) (babashka.fs/glob vault "Tickets/BOXP-*.md")))))]
                  (spit (ticket id) (str "---\nstatus: " (clojure.string/lower-case (arg "--lane")) "\nassignee: " (arg "--assignee") "\n---\n\n## Context\n\n"
                                         (slurp (arg "--context-file")) "\n\n## Plan\n\n## Notes\n"))
                  (println (str "{\"id\":\"" id "\"}")))
       "add" (let [f (ticket (second a)) text (slurp f)]
               (when (babashka.fs/exists? (str here "/fail")) (System/exit 1))
               (spit f (cond-> (clojure.string/replace text "## Plan\n" (str "## Plan\n\n- [ ] TD-01【必須】" (arg "--text") "\n"))
                         (babashka.fs/exists? (str here "/close")) (clojure.string/replace #"(?m)^status: .*$" "status: done")))))))
(defn world [name]
  (let [dir (str (fs/path tmp name)) fake (str dir "/fake.bb")]
    (fs/create-dirs (fs/path dir "vault/Tickets")) (fs/create-dirs (fs/path dir "vault/Projects"))
    (spit fake (pr-str fake-commands))
    {:dir dir :vault (str dir "/vault") :state (str dir "/state") :helper fake :todos fake}))
(defn calls [w] (let [f (str (:dir w) "/calls.edn")] (if (fs/exists? f) (mapv edn/read-string (str/split-lines (slurp f))) [])))

(defn tick! [w now by-week & {:keys [missing]}]
  (with-redefs [ci-inventory/collect-week (fn [day _] {:week day :runs (vec (get by-week day [])) :repos ["arch"]
                                                      :missing (if (= day (first (keys missing))) (get missing day) [])})]
    (binding [ci-inventory/*vault* (:vault w) ci-inventory/*state-dir* (:state w) ci-inventory/*helper* (:helper w)
              ci-inventory/*todos* (:todos w)]
      (with-out-str (ci-inventory/tick! (java.time.Instant/parse now))))))
(def monday "2026-12-21T00:25:00Z") ; 09:25 JST
(defn history [mins-now mins-before]
  (into {week (pr-runs week [mins-now mins-now mins-now] 3 2 nil)}
        (map (fn [d] [d (pr-runs d [mins-before mins-before mins-before] 3 2 nil)]) weeks-before)))

(deftest tick-reports-once-and-tells-once
  (let [w (world "once") data (history 10 8)]
    (tick! w monday data)
    (let [report (slurp (str (:vault w) "/Projects/ci-weekly-inventory/weeks/2026-12-14.md"))]
      (is (= report (slurp (str (:vault w) "/Projects/ci-weekly-inventory/latest.md"))))
      (is (str/includes? report "slow.yml")) (is (str/includes? report "https://github.com/boxp/arch/actions/runs/")))
    (is (= ["create"] (map first (calls w))))
    (is (= ["--lane" "Ready" "--assignee" "claude-opus"] (->> (first (calls w)) (drop-while #(not= "--lane" %)) (take 4))))
    (is (str/includes? (tick! w "2026-12-21T06:25:00Z" data) "already reported"))
    (is (= 1 (count (calls w))))
    (testing "next week: still worse, not told again; much worse, a TODO on the open notice"
      (let [next-week (fn [m] (assoc data "2026-12-21" (pr-runs "2026-12-21" [m m m] 3 2 nil)))
            w2 (world "again")]
        (tick! w "2026-12-28T00:25:00Z" (next-week 11)) (is (= 1 (count (calls w))))
        (tick! w2 monday data) (tick! w2 "2026-12-28T00:25:00Z" (next-week 13))
        (is (= ["create" "add"] (map first (calls w2))))))))

(deftest tick-does-not-tell-what-an-open-ticket-handles
  (let [w (world "handled") ticket (str (:vault w) "/Tickets/BOXP-10.md") data (history 10 8)]
    (spit ticket "---\nstatus: ready\n---\nci-inventory:: arch/slow.yml\n")
    (tick! w monday data) (is (empty? (calls w)))
    (is (str/includes? (slurp (str (:vault w) "/Projects/ci-weekly-inventory/latest.md")) "BOXP-10")))
  (let [w (world "handled-done")]
    (spit (str (:vault w) "/Tickets/BOXP-10.md") "---\nstatus: done\n---\nci-inventory:: arch/slow.yml\n")
    (tick! w monday (history 10 8)) (is (= 1 (count (calls w))))
    (is (str/includes? (last (first (calls w))) "BOXP-10") "the notice names the earlier ticket about the same workflow")))

;; --- where a detection goes (the table of rule 11, BOXP-1381) --------------------------------------

(defn ticket-file [w n] (str (:vault w) "/Tickets/BOXP-" n ".md"))
(defn notice! [w n status assignee line]
  (spit (ticket-file w n) (str "---\nstatus: " status "\nassignee: " assignee "\n---\n\n## Context\n\nci-inventory-notice\n\n" line "\n\n## Plan\n\n## Notes\n\n- log\n")))
(defn line-of [file day] (str "- arch/" file "（X）: 悪化、" day " の週"))
(defn went [w] (mapv (fn [c] (if (= "add" (first c)) ["add" (second c)] [(first c)])) (calls w)))
(defn without-plan [text] (str/replace text #"(?s)## Plan.*?## Notes" ""))

(deftest a-detection-goes-where-the-table-says
  (doseq [[label status assignee file day expected]
          [["finished"              "done"        "claude-opus" "other.yml" "2026-12-07" [["create"]]]
           ["running"               "in-progress" "claude-opus" "other.yml" "2026-12-07" [["add" "BOXP-50"]]]
           ["ready"                 "ready"       "codex"       "other.yml" "2026-12-07" [["add" "BOXP-50"]]]
           ["ready, nobody starts"  "ready"       "boxp"        "other.yml" "2026-12-07" [["create"]]]
           ["waiting"               "waiting"     "claude-opus" "other.yml" "2026-12-07" [["create"]]]
           ["blocked"               "blocked"     "claude-opus" "other.yml" "2026-12-07" [["create"]]]
           ["backlog"               "backlog"     "boxp"        "other.yml" "2026-12-07" [["create"]]]
           ["same, waiting"         "waiting"     "claude-opus" "slow.yml"  "2026-12-07" [["add" "BOXP-50"]]]
           ["same, blocked"         "blocked"     "boxp"        "slow.yml"  "2026-12-07" [["add" "BOXP-50"]]]
           ["same, backlog"         "backlog"     "boxp"        "slow.yml"  "2026-12-07" [["create"]]]
           ["longer name, blocked"  "blocked"     "claude-opus" "very-slow.yml" "2026-12-07" [["create"]]]
           ["same week, open"       "in-progress" "claude-opus" "slow.yml"  week         []]
           ["same week, finished"   "done"        "claude-opus" "slow.yml"  week         []]]]
    (testing label
      (let [w (world (str "to-" (str/replace label #"\W+" "-")))]
        (notice! w 50 status assignee (line-of file day))
        (let [before (slurp (ticket-file w 50))]
          (tick! w monday (history 10 8))
          (is (= expected (went w)))
          (is (= (without-plan before) (without-plan (slurp (ticket-file w 50)))) "only a TODO is added"))))))

(deftest a-notice-says-what-finishes-the-investigation
  (let [w (world "terms")]
    (tick! w monday (history 10 8))
    (let [c (first (calls w)) arg (fn [f] (second (drop-while #(not= f %) c)))]
      (doseq [word ["原因" "再現性" "影響" "対策" "優先順位" "担当" "followup-" "変更" "再実行"]] (is (str/includes? (arg "--acceptance") word) word))
      (is (str/includes? (arg "--summary") "claude-opus"))
      (is (re-find #"(?m)^- arch/slow\.yml（.*、2026-12-14 の週$" (last c)))))
  (let [w (world "todo-terms")]
    (notice! w 50 "in-progress" "claude-opus" (line-of "other.yml" "2026-12-07"))
    (tick! w monday (history 10 8))
    (let [c (first (calls w)) arg (fn [f] (second (drop-while #(not= f %) c)))]
      (is (some #{"--required"} c)) (is (= "ci-weekly-inventory" (arg "--source")))
      (is (str/starts-with? (arg "--text") "arch/slow.yml（")) (is (str/includes? (arg "--text") "2026-12-14 の週"))
      (is (not (str/includes? (arg "--text") "\n"))) (is (str/includes? (arg "--ac") "原因")))))

(deftest a-notice-finished-while-the-todo-is-added-is-not-relied-on
  (let [w (world "closing")]
    (notice! w 50 "in-progress" "claude-opus" (line-of "other.yml" "2026-12-07"))
    (spit (str (:dir w) "/close") "")
    (tick! w monday (history 10 8))
    (is (= [["add" "BOXP-50"] ["create"]] (went w))))
  (testing "cut off between the two: the open TODO on a finished notice does not count as told"
    (let [w (world "closing-cut")]
      (notice! w 50 "done" "claude-opus" (str "- [ ] TD-01【必須】" (subs (line-of "slow.yml" week) 2)))
      (tick! w monday (history 10 8))
      (is (= [["create"]] (went w))))))

(deftest a-tick-cut-off-before-its-record-does-not-tell-twice
  (testing "after the ticket was made"
    (let [w (world "cut") data (history 10 8)]
      (tick! w monday data) (fs/delete (str (:state w) "/state.edn"))
      (tick! w "2026-12-21T06:25:00Z" data)
      (is (= [["create"]] (went w)))
      (is (str/includes? (tick! w "2026-12-21T12:25:00Z" data) "already reported"))))
  (testing "a failed add keeps the week open, and the next tick adds it"
    (let [w (world "failed") data (history 10 8)]
      (notice! w 50 "in-progress" "claude-opus" (line-of "other.yml" "2026-12-07"))
      (spit (str (:dir w) "/fail") "")
      (is (thrown? Exception (tick! w monday data)))
      (is (not (fs/exists? (str (:state w) "/state.edn"))))
      (fs/delete (str (:dir w) "/fail"))
      (tick! w "2026-12-21T06:25:00Z" data)
      (is (= [["add" "BOXP-50"] ["add" "BOXP-50"]] (went w)))
      (is (= 1 (count (re-seq #"TD-01" (slurp (ticket-file w 50)))))))))

(deftest pr-runs-and-other-runs-of-one-workflow-are-told-apart
  ;; An Ansible workflow can be told for both. Cut off between the two, the other one is still told.
  (let [ansible {:name "Plan Ansible"}
        both (fn [day m] (concat (pr-runs day [m m m] 3 2 ansible) (map #(merge % ansible) (repeatedly 3 #(run day m)))))
        data (into {week (both week 28)} (map (fn [d] [d (both d 12)]) weeks-before))
        marked (str/replace (line-of "slow.yml" week) "slow.yml（" "slow.yml（PR 以外）（")
        others (fn [w] (mapv #(str/includes? (second (drop-while (complement #{"--text"}) %)) "slow.yml（PR 以外）（") (calls w)))]
    (doseq [[label line expected] [["pr-told" (line-of "slow.yml" week) [true]] ["other-told" marked [false]]
                                   ["both-told" (str (line-of "slow.yml" week) "\n" marked) []]]]
      (testing label
        (let [w (world label)]
          (notice! w 50 "in-progress" "claude-opus" line)
          (tick! w monday data)
          (is (= expected (others w))))))
    (testing "the lines this script writes itself are recognised"
      (let [w (world "both-new")]
        (tick! w monday data) (fs/delete (str (:state w) "/state.edn")) (tick! w "2026-12-21T06:25:00Z" data)
        (is (= [["create"]] (went w)))
        (is (= 2 (count (re-seq #"(?m)^- arch/slow\.yml（" (last (first (calls w)))))))))))

(deftest nothing-to-tell-makes-no-ticket
  (let [w (world "quiet")] (tick! w monday (history 8 8)) (is (empty? (calls w)))))

(deftest the-real-helper-and-runner-start-the-notice
  ;; TASK_BOARD_HELPER_UNDER_TEST: the helper to try instead of the copy in this repository.
  (let [w (assoc (world "real") :helper (or (System/getenv "TASK_BOARD_HELPER_UNDER_TEST") "docker/hermes-agent/skills/obsidian-task-board/bin/task-board.bb")
                                :todos "docker/codex-workspace/task-board/task_board_todos.bb")
        board (str (:vault w) "/Boards/Task Board.md") root (str (:dir w) "/root") data (history 10 8)
        startable (fn [] (-> (p/shell {:out :string :extra-env {"CODEX_TASK_BOARD_VAULT" (:vault w) "CODEX_TASK_BOARD_ROOT" root}}
                                      "bb" "-e" (pr-str '(do (System/setProperty "babashka.file" "/tmp/load-runner.bb")
                                                               (load-file "docker/codex-workspace/task-board/task_board_runner.bb")
                                                               (println (str "\nSTART " (pr-str (mapv (fn [c] [(:ticket-id c) (ticket-assignee (:ticket-id c)) (candidate-action c (ticket-assignee (:ticket-id c)))]) (candidate-cards))))))))
                             :out (->> (re-find #"(?m)^START (.*)$")) second edn/read-string))
        swap-files? (let [a (str (:dir w) "/a") b (str (:dir w) "/b")] (spit a "a") (spit b "b")
                      (zero? (:exit (p/shell {:continue true :out :string :err :string} "mv" "--exchange" "--no-copy" "-T" "--" a b))))]
    (doseq [d [(fs/parent board) (str root "/runs") (str root "/locks")]] (fs/create-dirs d))
    (spit board (str "---\n\nkanban-plugin: board\n\n---\n\n" (str/join "\n\n" (map #(str "## " %) ["Draft" "Backlog" "Ready" "In Progress" "Waiting" "Blocked" "Done"])) "\n"))
    (tick! w monday data)
    (is (= [["BOXP-1" "claude-opus" :implement]] (startable)) "the runner would start it")
    (tick! w "2026-12-21T06:25:00Z" data)
    (is (= 1 (count (fs/glob (:vault w) "Tickets/BOXP-*.md"))) "the same week again makes no second ticket")
    ;; The real TODO command needs coreutils 9.5 or newer, which the image has and a CI host may not.
    (if-not swap-files?
      (println "SKIP: the TODO part of the real-command test (mv --exchange is unavailable)")
      (let [text (slurp (ticket-file w 1)) before-board (slurp board)
            worse (assoc data "2026-12-21" (pr-runs "2026-12-21" [13 13 13] 3 2 nil))]
        (spit (ticket-file w 1) (str/replace text "status: ready" "status: in-progress"))
        (tick! w "2026-12-28T00:25:00Z" worse)
        (let [now-text (slurp (ticket-file w 1))]
          (is (re-find #"(?m)^- \[ \] TD-01【必須】arch/slow\.yml（.*2026-12-21 の週" now-text))
          (is (str/includes? now-text "status: in-progress")) (is (= before-board (slurp board)) "the lane is not touched"))
        (fs/delete (str (:state w) "/state.edn"))
        (tick! w "2026-12-28T06:25:00Z" worse)
        (is (= 1 (count (re-seq #"TD-\d+【" (slurp (ticket-file w 1))))) "cut off and run again: still one TODO")
        (is (= 1 (count (fs/glob (:vault w) "Tickets/BOXP-*.md"))))))))

(deftest related-tickets-name-the-same-workflow-of-the-same-repository
  (let [w (world "related") t (fn [n text] (spit (str (:vault w) "/Tickets/BOXP-" n ".md") (str "---\nstatus: done\n---\n" text "\n")))]
    (t 11 "boxp/arch の slow.yml を速くする")
    (t 12 "boxp/arch の very-slow.yml を速くする")
    (t 13 "boxp/lolice の slow.yml を速くする")
    (t 14 "boxp/arch-tools の slow.yml を速くする")
    (tick! w monday (history 10 8))
    (let [line (first (filter #(str/includes? % "arch / Slow") (str/split-lines (slurp (str (:vault w) "/Projects/ci-weekly-inventory/latest.md")))))]
      (is (str/includes? line "[[Tickets/BOXP-11]](完了)") "a working link")
      (is (not (re-find #"BOXP-1[234]" line))))))

(deftest tick-retries-an-incomplete-week-and-gives-up-after-four
  (let [w (world "missing") data (history 10 8) miss {week [{:repo "arch" :what "runs" :why "HTTP 502"}]}
        latest #(slurp (str (:vault w) "/Projects/ci-weekly-inventory/latest.md"))]
    (tick! w monday data :missing miss)
    (is (str/includes? (latest) "HTTP 502")) (is (empty? (calls w)) "an incomplete repository is not told")
    (tick! w "2026-12-21T06:25:00Z" data)
    (is (not (str/includes? (latest) "HTTP 502"))) (is (= 1 (count (calls w))))
    (let [w (world "gave-up")]
      (dotimes [_ 4] (tick! w monday data :missing miss))
      (is (str/includes? (tick! w monday data :missing miss) "already reported")))))

(deftest weeks-are-monday-to-monday-in-jst
  (is (= "2026-12-14" (ci-inventory/last-finished-week (java.time.Instant/parse "2026-12-20T15:00:00Z"))))
  (is (= "2026-12-07" (ci-inventory/last-finished-week (java.time.Instant/parse "2026-12-20T14:59:59Z"))))
  (is (= ["2026-12-13T15:00:00Z" "2026-12-20T14:59:59Z"] (map str (ci-inventory/week-window "2026-12-14")))))

(let [{:keys [fail error]} (run-tests)]
  (fs/delete-tree tmp)
  (System/exit (if (zero? (+ fail error)) 0 1)))
