#!/usr/bin/env bb
;; BOXP-1434: one unreadable ticket is skipped and reported; everything else goes on.
;; Expected values come from U1-U8 / N1-N4 of Projects/task-board-unreadable-ticket/spec.md
;; (Obsidian vault). All data is synthetic; no agent is started.
(require '[clojure.test :refer [deftest is testing run-tests]] '[clojure.string :as str] '[babashka.fs :as fs] '[clojure.edn :as edn])
(System/setProperty "babashka.file" "/tmp/load-runner.bb")
(load-file "docker/codex-workspace/task-board/task_board_runner.bb")

(def clock (atom (java.time.Instant/parse "2026-12-25T06:10:00Z")))
(def REV "my000000-0001")
(def lanes ["Backlog" "Ready" "In Progress" "Waiting" "Blocked" "Done"])
(def lane-status {"Backlog" "backlog" "Ready" "ready" "In Progress" "in-progress" "Waiting" "waiting" "Blocked" "blocked" "Done" "done"})
(def logs (atom []))
(def started (atom []))

(defn ticket-file [id] (str (ticket-path id)))
(defn write-ticket! [id status]
  (spit (ticket-file id) (str "---\nid: " id "\nstatus: " status "\nassignee: codex\nboard_rev: " REV "\n---\n\n# " id ": secret title\n\n## Notes\n\n")))
(defn write-board!
  "`cards`: {id status}."
  [cards]
  (spit (str (board-path))
        (str "# Task Board\n\n"
             (str/join "\n" (for [l lanes]
                              (str "## " l "\n\n"
                                   (str/join (for [[id s] cards :when (= s (lane-status l))]
                                               (str "- [" (if (= "done" s) "x" " ") "] [[Tickets/" id "|" id ": secret title]] #ticket status::" s
                                                    " assignee::codex rev::" REV (when (= "done" s) " done::2026-12-25") "\n")))))))))
(defn setup! [cards] (write-board! cards) (doseq [[id s] cards] (write-ticket! id s)))
(defn finish-futures! [] (doseq [f (vals @in-flight-futures)] @f))
(defn tick-once! [] (reset! started []) (tick!) (finish-futures!) (collect-completed-futures!) (set @started))
(def BROKEN {"empty" "" "no-frontmatter" "---\nid: BOXP-1\nstatus: ready\n" "empty-frontmatter" "---\n---\nbody\n"})
(defn break! [id] (spit (ticket-file id) ""))

(defmacro with-env [& body]
  `(let [dir# (fs/create-temp-dir) real-env# env]
     (doseq [d# ["vault/Tickets" "vault/Boards" "root/runs" "root/locks" "root/ai-ops"]] (fs/create-dirs (fs/path dir# d#)))
     (reset! logs []) (reset! in-flight-futures {})
     (try
       (with-redefs [root (fn [] (str (fs/path dir# "root"))) vault (fn [] (str (fs/path dir# "vault")))
                     log! (fn [m#] (swap! logs conj m#)) now (fn [] @clock)
                     env (fn [k# d#] (if (= k# "CODEX_TASK_BOARD_EVENTS_ENABLED") "false" (real-env# k# d#)))
                     disk-guard (fn [] {}) disk-guard-admit (fn [c# _#] {:start (vec c#) :relief #{} :waiting 0})
                     ;; A failure that would end the runner process fails the test instead.
                     fail (fn [m#] (throw (Error. (str "runner exit: " m#))))
                     process-card! (fn [c#] (swap! started conj (:ticket-id c#)) true)]
         ~@body)
       (finally (fs/delete-tree dir#)))))

(deftest u1-u4-only-the-unreadable-ticket-stands-still
  (doseq [[reason content] BROKEN]
    (testing reason
      (with-env
        (setup! (array-map "BOXP-1" "ready" "BOXP-2" "ready" "BOXP-3" "in-progress"))
        (spit (ticket-file "BOXP-1") content)
        (let [board (slurp (str (board-path)))]
          (is (= #{"BOXP-2" "BOXP-3"} (tick-once!)))
          (is (= content (slurp (ticket-file "BOXP-1"))))
          (is (= board (slurp (str (board-path)))))
          (is (= {"BOXP-1" reason} (:tickets @unreadable-state)))
          ;; N3: one log line while nothing changes; ID and reason only.
          (tick-once!) (tick-once!)
          (let [lines (filter #(str/includes? % "BOXP-1") @logs)]
            (is (= 1 (count lines)) (pr-str lines))
            (is (not-any? #(str/includes? % "secret") @logs)))
          ;; U7
          (write-ticket! "BOXP-1" "ready")
          (is (= #{"BOXP-1" "BOXP-2" "BOXP-3"} (tick-once!)))
          (is (= {} (:tickets @unreadable-state))))))))

(deftest u1-a-direct-read-or-write-is-refused
  (with-env
    (setup! {"BOXP-1" "ready"})
    (break! "BOXP-1")
    (doseq [f [#(ticket-frontmatter "BOXP-1") #(update-frontmatter! "BOXP-1" {:status "done"}) #(append-note! "BOXP-1" "x")
               #(read-ticket "BOXP-1")]]
      (is (= :unreadable-ticket (try (f) :written (catch Exception e (:type (ex-data e)))))))
    (is (= "" (slurp (ticket-file "BOXP-1"))))))

(deftest u1-an-io-error-is-unreadable-and-a-missing-file-is-not
  (with-env
    (setup! {"BOXP-1" "ready" "BOXP-2" "ready" "BOXP-3" "ready"})
    (.setReadable (java.io.File. (ticket-file "BOXP-1")) false false)
    (fs/delete (ticket-file "BOXP-3"))
    ;; root reads everything; the permission case then does not exist.
    (when-not (.canRead (java.io.File. (ticket-file "BOXP-1")))
      (is (= #{"BOXP-2"} (tick-once!)))
      (is (= {"BOXP-1" "read-error"} (:tickets @unreadable-state))))
    (is (nil? (ticket-problem "BOXP-3")))))

(deftest u2-a-ticket-emptied-after-the-choice-starts-no-agent
  (with-env
    (setup! {"BOXP-1" "ready"})
    (is (string? (prompt-for :implement "BOXP-1" "Ready" "/tmp" "codex" nil)))
    (break! "BOXP-1")
    (is (= :unreadable-ticket (try (prompt-for :implement "BOXP-1" "Ready" "/tmp" "codex" nil) :prompt
                                   (catch Exception e (:type (ex-data e))))))))

(deftest nothing-of-an-unreadable-ticket-is-pruned
  (with-env
    (setup! {"BOXP-1" "in-progress"})
    (let [status #(prune-ticket-status {:today-date (java.time.LocalDate/parse "2027-01-30") :retention-days 3} "BOXP-1")]
      ;; `not-done` is open to the stale prune, the reason below is not.
      (is (contains? stale-ticket-reasons (:reason (status))))
      (break! "BOXP-1")
      (is (not (:eligible? (status))))
      (is (not (contains? stale-ticket-reasons (:reason (status))))))))

(deftest u4-lock-recovery-at-startup
  (with-env
    (setup! {"BOXP-1" "in-progress" "BOXP-2" "in-progress"})
    (doseq [id ["BOXP-1" "BOXP-2"]]
      (write-edn-file! (lock-path id) {:ticket id :run-id (str "20261225T060000Z-" id) :owner-id "gone" :owner-instance-id "gone"
                                       :heartbeat-at "2026-12-25T00:00:00Z"}))
    (break! "BOXP-1")
    (recover-locks! true)
    (is (not (fs/exists? (lock-path "BOXP-1"))))
    (is (not (fs/exists? (lock-path "BOXP-2"))))
    (is (= "" (slurp (ticket-file "BOXP-1"))))
    (is (= :interrupted (:status (read-edn-file (fs/path (run-dir "BOXP-1" "20261225T060000Z-BOXP-1") "summary.edn") nil))))))

(deftest u2-a-wait-record-survives
  (with-env
    (setup! {"BOXP-1" "waiting" "BOXP-2" "ready"})
    (let [r {:id "wt-1" :ticket "BOXP-1" :lane :waiting :conditions [{:kind :time :at "2026-12-29T00:00:00Z"}] :source :agent
             :resume-assignee "codex" :board-rev REV :chain 1 :run-id nil :created-at "2026-12-25T00:00:00Z" :state :pending}]
      (write-rechecks! {"BOXP-1" r})
      (is (= #{"BOXP-2"} (tick-once!)))
      (is (= r (get (read-rechecks) "BOXP-1")))
      (break! "BOXP-1")
      (tick-once!)
      ;; also after every settle time
      (swap! clock #(.plusSeconds % 7200))
      (is (= #{"BOXP-2"} (tick-once!)))
      (is (= r (get (read-rechecks) "BOXP-1")))
      (write-ticket! "BOXP-1" "waiting")
      (is (= #{"BOXP-2"} (tick-once!)))
      (is (= r (get (read-rechecks) "BOXP-1"))))))

(deftest u2-a-blocked-recheck-survives
  (with-env
    (setup! {"BOXP-1" "blocked"})
    (let [r {:id "rc-1" :ticket "BOXP-1" :due "2020-01-01T00:00:00Z" :resume-assignee "codex" :kind :agent :chain 1 :board-rev REV :state :pending}]
      (write-rechecks! {"BOXP-1" r}) (break! "BOXP-1") (tick-once!)
      (is (= r (get (read-rechecks) "BOXP-1"))))))

(deftest u2-a-ticket-without-a-card-keeps-its-recovery-record
  (with-env
    (setup! {"BOXP-2" "ready"})
    (write-ticket! "BOXP-1" "ready")
    (tick-once!)
    (let [seen (get-in (read-card-recovery-state) [:missing "BOXP-1"])]
      (is (:baseline? seen))
      (break! "BOXP-1") (tick-once!)
      (write-ticket! "BOXP-1" "ready") (tick-once!)
      (is (= seen (get-in (read-card-recovery-state) [:missing "BOXP-1"]))))))

(deftest u5-an-unreadable-dependency-is-not-done
  (with-env (setup! {"BOXP-1" "done"}) (is (= :done (wait-dependency-state "BOXP-1")))
            (break! "BOXP-1") (is (= :waiting (wait-dependency-state "BOXP-1")))))

(deftest u8-too-many-unreadable-tickets-hold-every-start
  (with-env
    (let [ids (map #(str "BOXP-" %) (range 1 7))]
      (setup! (into {"BOXP-9" "ready"} (map #(vector % "ready")) ids))
      (doseq [id ids] (break! id))
      (is (= #{} (tick-once!)))
      (is (:hold? @unreadable-state))
      (is (str/includes? (unreadable-metrics-text) "codex_task_board_start_hold 1"))
      (write-ticket! "BOXP-1" "ready")
      (is (= #{"BOXP-1" "BOXP-9"} (tick-once!)))
      (is (not (:hold? @unreadable-state))))
    (testing "Done tickets are reported but do not count (2026-12-25: 7 Done, 3 open)"
      (let [done (map #(str "BOXP-" %) (range 11 18)) open ["BOXP-21" "BOXP-22" "BOXP-23"]]
        (setup! (merge {"BOXP-9" "ready"} (zipmap done (repeat "done")) (zipmap open (repeat "waiting"))))
        (doseq [id (concat done open)] (break! id))
        (is (= #{"BOXP-9"} (tick-once!)))
        (is (= 10 (count (:tickets @unreadable-state))))))
    (testing "no Tickets directory"
      (setup! {"BOXP-9" "ready"}) (fs/delete-tree (tickets-dir))
      (is (= #{} (tick-once!))) (is (:hold? @unreadable-state)))))

(deftest n1-metrics
  (with-env
    (setup! (into {} (map #(vector (str "BOXP-" %) "done")) (range 1 31)))
    (doseq [i (range 1 31)] (break! (str "BOXP-" i)))
    (tick-once!)
    (write-wait-metrics!)
    (let [text (slurp (str (fs/path (root) "ai-ops" "wait.prom")))]
      (is (str/includes? text "codex_task_board_tickets_unreadable 30\n"))
      (is (= 20 (count (re-seq #"(?m)^codex_task_board_ticket_unreadable\{ticket=\"BOXP-\d+\",reason=\"empty\"\} 1$" text))))
      (is (str/includes? text "codex_task_board_start_hold 0\n"))
      (is (str/includes? text "codex_task_board_wait_generated_timestamp_seconds"))
      (is (not (str/includes? text "secret"))))))

(let [{:keys [fail error]} (run-tests)] (shutdown-agents) (System/exit (if (zero? (+ fail error)) 0 1)))
