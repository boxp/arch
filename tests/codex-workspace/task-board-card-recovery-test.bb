#!/usr/bin/env bb
;; BOXP-1370: a ticket whose card never reached (or left) the Board is found,
;; its card restored at most once, and the start of its run followed. Expected
;; values come from the rules C1-C12 and the examples E1-E21 of
;; Projects/task-board-card-recovery/spec.md (Obsidian vault), not from the
;; implementation. All data is synthetic; no agent is started.
(require '[clojure.test :refer [deftest is testing run-tests]] '[clojure.string :as str] '[babashka.fs :as fs] '[clojure.edn :as edn])
(System/setProperty "babashka.file" "/tmp/load-runner.bb")
(load-file "docker/codex-workspace/task-board/task_board_runner.bb")

(def T0 (java.time.Instant/parse "2026-12-22T00:00:00Z"))
(def clock (atom T0))
(defn advance! [seconds] (swap! clock #(.plusSeconds % seconds)))
(defn rev-at [seconds] (str (Long/toString (.toEpochMilli (.plusSeconds T0 seconds)) 36) "-0001"))
(def R0 (rev-at -3600))
(def R1 (rev-at 60))
(def R2 (rev-at 120))
(defn run-id-at [seconds]
  (str (.format (java.time.format.DateTimeFormatter/ofPattern "yyyyMMdd'T'HHmmss'Z'")
                (java.time.ZonedDateTime/ofInstant (.plusSeconds T0 seconds) java.time.ZoneOffset/UTC)) "-x"))

(def all-lanes ["Draft" "Backlog" "Ready" "In Progress" "Waiting" "Blocked" "Done"])
(def lane-of {"backlog" "Backlog" "ready" "Ready" "in-progress" "In Progress" "waiting" "Waiting" "blocked" "Blocked" "done" "Done"})
(defn card-text [id status assignee rev]
  (str "- [ ] [[Tickets/" id "|" id ": t]] #ticket status::" status " priority::medium assignee::" assignee (when rev (str " rev::" rev))))

(def settings (atom {}))
(def events (atom []))
(def hold (atom #{}))

(defn with-env [f]
  (let [dir (fs/create-temp-dir) vault-dir (fs/path dir "vault") root-dir (fs/path dir "root")]
    (doseq [d [(fs/path vault-dir "Tickets") (fs/path vault-dir "Boards" "Task Board Archive")
               (fs/path root-dir "runs") (fs/path root-dir "locks")]] (fs/create-dirs d))
    (reset! clock T0) (reset! events []) (reset! hold #{}) (reset! settings {}) (reset! in-flight-futures {})
    (let [real-env env]
      (try
        (with-redefs [root (fn [] (str root-dir)) vault (fn [] (str vault-dir)) log! (fn [& _] nil) now (fn [] @clock)
                      env (fn [k default] (get @settings k (real-env k default)))
                      card-recovery-record-event! (fn [ticket event-id from] (swap! events conj [ticket event-id from]) true)
                      card-recovery-start-hold (fn [_ _] (first @hold))]
          (f {:vault vault-dir :root root-dir}))
        (finally (fs/delete-tree dir))))))

(defn board-file [env] (str (fs/path (:vault env) "Boards" "Task Board.md")))
(defn write-board!
  "`cards` is a seq of [id status assignee rev]. BOXP-9999 keeps the Board non-empty."
  [env cards & {:keys [without]}]
  (let [by-lane (group-by #(lane-of (second %)) (conj (vec cards) ["BOXP-9999" "done" "boxp" nil]))]
    (spit (board-file env)
          (str "# Task Board\n\n"
               (str/join "\n" (for [lane all-lanes :when (not= lane without)]
                                (str "## " lane "\n\n" (str/join "\n" (map #(apply card-text %) (get by-lane lane))) "\n")))))))
(defn ticket-file [env id] (str (fs/path (:vault env) "Tickets" (str id ".md"))))
(defn write-ticket! [env id status assignee rev & [extra]]
  (spit (ticket-file env id)
        (str "---\nid: " id "\nstatus: " status "\npriority: high\nassignee: " assignee "\nrepo: boxp/arch\nclosed:\n"
             (when rev (str "board_rev: " rev "\n")) extra "---\n\n# " id ": 題 [x]\n\n## Notes\n\n")))
(defn ticket [env id] (slurp (ticket-file env id)))
(defn cards-of [id] (filter #(= id (:ticket-id %)) (parse-board-cards (vec (read-lines (board-path))))))
(defn lanes-of [id] (mapv :lane (cards-of id)))
(defn write-run! [env id rid & [summary]]
  (let [d (fs/path (:root env) "runs" id rid)]
    (fs/create-dirs d)
    (spit (str (fs/path d "summary.edn")) (pr-str (merge {:ticket id :run-id rid :status :succeeded :finished-at "x"} summary)))))
(defn sweep! [] (sweep-card-recovery!))
(defn settle!
  "Observe, wait for the settle window in one-minute ticks, and decide."
  [] (sweep!) (dotimes [_ 10] (advance! 60) (sweep!)))
(defn notes [env id re] (count (re-seq re (ticket env id))))
(defn started-env
  "The sweep has run once on an intact Board (since = T0); the clock is at R2."
  [f] (with-env (fn [env] (write-board! env []) (sweep!) (advance! 120) (f env))))
(defn stopped? [env id]
  (and (= ["Blocked"] (lanes-of id))
       (= ["blocked" "boxp"] ((juxt :status :assignee) (ticket-frontmatter id)))
       (= (card-rev (first (cards-of id))) (:board_rev (ticket-frontmatter id)))
       (= 1 (count (filter #(= id (first %)) @events)))
       (= 1 (notes env id #"Blocked transition recorded:"))))
(defn untouched? [env id before]
  (and (empty? (cards-of id)) (= before (ticket env id)) (empty? @events)))

(deftest e1-lost-create-is-restored-once-and-its-start-confirmed
  (started-env
   (fn [env]
     (write-ticket! env "BOXP-1" "ready" "claude-opus" R1)
     (sweep!) (advance! 599) (sweep!)
     (is (= [] (lanes-of "BOXP-1")) "599 s: nothing")
     (advance! 1) (sweep!)
     (is (= ["Ready"] (lanes-of "BOXP-1")))
     (let [line (:line (first (cards-of "BOXP-1")))]
       (is (= [R1 "claude-opus" "high" "boxp/arch" "ready"] (map #(attr-value line %) ["rev" "assignee" "priority" "repo" "status"])))
       (is (str/includes? line "|BOXP-1: 題 [x\\]]]") "the title is escaped as the helper does"))
     (is (= ["BOXP-1"] (map :ticket-id (candidate-cards))) "the normal dispatch takes it")
     (is (= R1 (:board_rev (ticket-frontmatter "BOXP-1"))) "the ticket revision is unchanged")
     (is (= 0 (notes env "BOXP-1" #"run 開始確認")))
     (write-run! env "BOXP-1" (run-id-at 730))
     (advance! 60) (sweep!) (advance! 60) (sweep!)
     (is (= 1 (notes env "BOXP-1" #"run 開始確認")) "once")
     (is (= 1 (notes env "BOXP-1" #"カード復元（")) "once")
     (is (empty? @events)))))

(deftest e2-a-card-seen-and-gone-is-stopped-not-restored
  (started-env
   (fn [env]
     (write-ticket! env "BOXP-1" "ready" "claude-opus" R1)
     (write-board! env [["BOXP-1" "ready" "claude-opus" R1]]) (sweep!)
     (write-board! env []) (settle!)
     (is (stopped? env "BOXP-1"))
     (is (empty? (candidate-cards)) "no run starts")
     (settle!)
     (is (stopped? env "BOXP-1") "still one note and one event"))))

(deftest e3-a-newer-assignment-that-never-arrived-is-restored
  (started-env
   (fn [env]
     (write-ticket! env "BOXP-1" "ready" "claude-opus" R1)
     (write-board! env [["BOXP-1" "backlog" "boxp" R1]]) (sweep!)
     (write-ticket! env "BOXP-1" "ready" "claude-opus" R2)
     (write-board! env []) (settle!)
     (is (= ["Ready"] (lanes-of "BOXP-1")))
     (is (= R2 (card-rev (first (cards-of "BOXP-1"))))))))

(deftest a-rolled-back-board-does-not-forget-the-newer-card
  ;; 見た = the card was observed at that revision; a Board that goes back to an
  ;; older one does not undo it, so the loss of the card is C5, not a restore.
  (started-env
   (fn [env]
     (write-ticket! env "BOXP-1" "ready" "claude-opus" R2)
     (write-board! env [["BOXP-1" "ready" "claude-opus" R2]]) (sweep!)
     (write-board! env [["BOXP-1" "backlog" "boxp" R1]]) (sweep!)
     (write-board! env []) (settle!)
     (is (stopped? env "BOXP-1")))))

(deftest e17-a-card-rolled-back-to-an-older-revision-is-the-existing-repair
  ;; BOXP-409 on 2026-12-22: ticket ready / new rev, card Backlog / old rev.
  (started-env
   (fn [env]
     (reset! revision-mismatches {})
     (write-ticket! env "BOXP-1" "ready" "claude-opus" R2)
     (write-board! env [["BOXP-1" "backlog" "boxp" R1]])
     (let [before (slurp (board-file env))]
       (sweep!) (sync-ticket-statuses!) (advance! 299) (sweep!) (sync-ticket-statuses!)
       (is (= before (slurp (board-file env))) "in flight: neither side is written")
       (is (empty? (candidate-cards)) "and nothing starts"))
     (advance! 2) (sweep!) (sync-ticket-statuses!)
     (is (= [["Ready" R2]] (map (juxt :lane card-rev) (cards-of "BOXP-1"))))
     (is (= ["BOXP-1"] (map :ticket-id (candidate-cards))) "one start, by the normal dispatch")
     (is (empty? @events)))))

(deftest e4-e5-c6-untouched-tickets
  (doseq [[label status assignee extra] [["waiting" "waiting" "claude-opus" nil] ["done" "done" "boxp" nil]
                                         ["cancelled" "cancelled" "claude-opus" nil]
                                         ["blocked, agent" "blocked" "claude-opus" nil]
                                         ["backlog, unknown assignee" "backlog" "someone" nil]]]
    (testing label
      (started-env
       (fn [env]
         (write-ticket! env "BOXP-1" status assignee R1 extra)
         (let [before (ticket env "BOXP-1")] (settle!) (is (untouched? env "BOXP-1" before))))))
    (testing (str label ", listed by the audit unless final")
      (started-env
       (fn [env]
         (write-ticket! env "BOXP-1" status assignee R1 extra) (settle!)
         (is (= (not (#{"done" "cancelled"} status)) (contains? (set (map :ticket (:tickets (card-audit)))) "BOXP-1")))))))
  (testing "closed with a date"
    (started-env
     (fn [env]
       (write-ticket! env "BOXP-1" "ready" "claude-opus" R1)
       (spit (ticket-file env "BOXP-1") (str/replace (ticket env "BOXP-1") "closed:\n" "closed: 2026-12-20\n"))
       (let [before (ticket env "BOXP-1")] (settle!) (is (untouched? env "BOXP-1" before)))))))

(deftest c3-lanes-restored
  (doseq [[status assignee] [["backlog" "boxp"] ["backlog" "codex-astra"] ["ready" "boxp"] ["blocked" "boxp"]]]
    (testing [status assignee]
      (started-env
       (fn [env]
         (write-ticket! env "BOXP-1" status assignee R1) (settle!)
         (is (= [(lane-of status)] (lanes-of "BOXP-1")))
         (is (= assignee (attr-value (:line (first (cards-of "BOXP-1"))) "assignee"))))))))

(deftest e6-baseline-at-first-start
  (with-env
    (fn [env]
      (write-board! env []) (write-ticket! env "BOXP-1" "ready" "claude-opus" R0)
      (let [before (ticket env "BOXP-1")]
        (settle!)
        (is (untouched? env "BOXP-1" before))
        (is (= [["BOXP-1" :baseline]] (map (juxt :ticket :state) (:tickets (card-audit))))))
      (testing "a later revision is a new assignment"
        (write-ticket! env "BOXP-1" "ready" "claude-opus" R2) (settle!)
        (is (= ["Ready"] (lanes-of "BOXP-1")))))))

(deftest c7-after-a-long-gap-the-arrival-is-not-known
  (started-env
   (fn [env]
     (advance! 3601)
     (write-ticket! env "BOXP-1" "ready" "claude-opus" R2) (settle!)
     (is (stopped? env "BOXP-1")))))

(deftest e7-active-work-is-waited-for
  (doseq [[label start! stop!]
          [["lock" #(spit (str (lock-path "BOXP-1")) (pr-str {:ticket "BOXP-1" :run-id "r"})) #(fs/delete (lock-path "BOXP-1"))]
           ["in flight" #(swap! in-flight-futures assoc "BOXP-1" (promise)) #(swap! in-flight-futures dissoc "BOXP-1")]
           ["transition record" #(write-transition-record! "BOXP-1" {:run {:run-id "r"}}) #(write-transition-record! "BOXP-1" {})]
           ["wait record" #(write-rechecks! {"BOXP-1" {:id "w" :lane :waiting :state :pending}}) #(write-rechecks! {})]]]
    (testing label
      (started-env
       (fn [env]
         (write-ticket! env "BOXP-1" "ready" "claude-opus" R1)
         (let [before (ticket env "BOXP-1")]
           (start!) (settle!) (is (untouched? env "BOXP-1" before)))
         (stop!) (advance! 60) (sweep!)
         (is (= ["Ready"] (lanes-of "BOXP-1")) "decided once the work ended"))))))

(deftest e8-c3-conditions-one-by-one
  (testing "a run since the revision"
    (started-env (fn [env] (write-ticket! env "BOXP-1" "ready" "claude-opus" R1) (write-run! env "BOXP-1" (run-id-at 61)) (settle!)
                   (is (stopped? env "BOXP-1")))))
  (testing "an older, finished run does not matter"
    (started-env (fn [env] (write-ticket! env "BOXP-1" "ready" "claude-opus" R1) (write-run! env "BOXP-1" (run-id-at -500)) (settle!)
                   (is (= ["Ready"] (lanes-of "BOXP-1"))))))
  (testing "an older run that never finished"
    (started-env (fn [env] (write-ticket! env "BOXP-1" "ready" "claude-opus" R1)
                   (write-run! env "BOXP-1" (run-id-at -500) {:status :running :finished-at nil}) (settle!)
                   (is (stopped? env "BOXP-1")))))
  (testing "older than 24 h"
    (started-env (fn [env] (write-ticket! env "BOXP-1" "ready" "claude-opus" R1)
                   (dotimes [_ 30] (write-board! env [] :without "Ready") (advance! 3000) (write-board! env [["BOXP-1" "ready" "claude-opus" R0]]) (sweep!))
                   (write-board! env []) (settle!)
                   (is (stopped? env "BOXP-1")))))
  (testing "a conflict copy of the ticket"
    (started-env (fn [env] (write-ticket! env "BOXP-1" "ready" "claude-opus" R1)
                   (fs/copy (ticket-file env "BOXP-1") (fs/path (:vault env) "Tickets" "BOXP-1 (Conflicted copy).md")) (settle!)
                   (is (stopped? env "BOXP-1")))))
  (testing "BOXP-1-notes.md is not a copy"
    (started-env (fn [env] (write-ticket! env "BOXP-1" "ready" "claude-opus" R1)
                   (spit (str (fs/path (:vault env) "Tickets" "BOXP-1-notes.md")) "x") (settle!)
                   (is (= ["Ready"] (lanes-of "BOXP-1"))))))
  (testing "in-progress is never restored"
    (started-env (fn [env] (write-ticket! env "BOXP-1" "in-progress" "claude-opus" R1) (settle!)
                   (is (stopped? env "BOXP-1"))))))

(deftest e9-a-restored-card-that-vanishes-is-not-restored-again
  (started-env
   (fn [env]
     (write-ticket! env "BOXP-1" "ready" "claude-opus" R1) (settle!)
     (is (= ["Ready"] (lanes-of "BOXP-1")))
     (write-board! env []) (settle!)
     (is (stopped? env "BOXP-1")))))

(deftest e10-e11-start-follow-up
  (started-env
   (fn [env]
     (write-ticket! env "BOXP-1" "ready" "claude-opus" R1) (settle!)
     (reset! hold #{"利用枠"})
     (dotimes [_ 12] (advance! 600) (sweep!))
     (is (= ["Ready"] (lanes-of "BOXP-1")) "a hold is waited for")
     (is (empty? @events))
     (reset! hold #{})
     (advance! 60) (sweep!)
     (is (stopped? env "BOXP-1"))
     (dotimes [_ 5] (advance! 1800) (sweep!))
     (is (stopped? env "BOXP-1") "no second notification")))
  (testing "29 minutes without a start: nothing; 30 minutes: stopped"
    (started-env
     (fn [env]
       (write-ticket! env "BOXP-1" "ready" "claude-opus" R1) (settle!)
       (advance! 1740) (sweep!) (is (= ["Ready"] (lanes-of "BOXP-1")))
       (advance! 60) (sweep!) (is (stopped? env "BOXP-1")))))
  (testing "a new revision before the start ends the follow-up"
    (started-env
     (fn [env]
       (write-ticket! env "BOXP-1" "ready" "claude-opus" R1) (settle!)
       (write-ticket! env "BOXP-1" "ready" "codex-astra" R2) (write-board! env [["BOXP-1" "ready" "codex-astra" R2]])
       (dotimes [_ 5] (advance! 900) (sweep!))
       (is (= ["Ready"] (lanes-of "BOXP-1"))) (is (empty? @events)))))
  (testing "a card for boxp has no start to follow"
    (started-env
     (fn [env]
       (write-ticket! env "BOXP-1" "ready" "boxp" R1) (settle!)
       (dotimes [_ 5] (advance! 900) (sweep!))
       (is (= ["Ready"] (lanes-of "BOXP-1"))) (is (empty? @events))))))

(deftest e12-an-incomplete-board-writes-nothing-and-restarts-the-window
  (doseq [lane ["Backlog" "Ready" "In Progress" "Waiting" "Blocked" "Done"]]
    (testing lane
      (started-env
       (fn [env]
         (write-ticket! env "BOXP-1" "ready" "claude-opus" R1) (sweep!) (advance! 540) (sweep!)
         (write-board! env [] :without lane)
         (let [before (slurp (board-file env))]
           (advance! 120) (sweep!)
           (is (= before (slurp (board-file env)))))
         (write-board! env []) (sweep!) (advance! 599) (sweep!)
         (is (= [] (lanes-of "BOXP-1")))
         (advance! 1) (sweep!)
         (is (= ["Ready"] (lanes-of "BOXP-1")))))))
  (testing "a Board without any card"
    (started-env
     (fn [env]
       (write-ticket! env "BOXP-1" "ready" "claude-opus" R1)
       (spit (board-file env) (str/join "\n" (map #(str "## " % "\n") all-lanes)))
       (let [before (slurp (board-file env))] (settle!) (is (= before (slurp (board-file env)))))))))

(deftest e13-c8-many-at-once
  (testing "4 seen cards gone: one stop that names them all"
    (started-env
     (fn [env]
       (let [ids (map #(str "BOXP-" %) (range 1 5))]
         (doseq [id ids] (write-ticket! env id "ready" "claude-opus" R1))
         (write-board! env (map #(vector % "ready" "claude-opus" R1) ids)) (sweep!)
         (write-board! env []) (settle!) (settle!)
         (is (stopped? env "BOXP-1"))
         (is (= 1 (count @events)))
         (is (every? #(str/includes? (ticket env "BOXP-1") %) ids))
         (is (every? #(= [] (lanes-of %)) (rest ids)))
         (is (= #{:mass-held} (set (map :state (filter #((set (rest ids)) (:ticket %)) (:tickets (card-audit)))))))))))
  (testing "3 seen cards gone: each stopped"
    (started-env
     (fn [env]
       (let [ids (map #(str "BOXP-" %) (range 1 4))]
         (doseq [id ids] (write-ticket! env id "ready" "claude-opus" R1))
         (write-board! env (map #(vector % "ready" "claude-opus" R1) ids)) (sweep!)
         (write-board! env []) (settle!)
         (is (every? #(stopped? env %) ids))))))
  (testing "10 lost creates are restored, 11 are not"
    (doseq [n [10 11]]
      (started-env
       (fn [env]
         (let [ids (map #(str "BOXP-" %) (range 1 (inc n)))]
           (doseq [id ids] (write-ticket! env id "ready" "claude-opus" R1))
           (settle!)
           (is (= (if (= n 10) 10 0) (count (filter #(= ["Ready"] (lanes-of %)) ids))))
           (is (= (if (= n 10) 0 1) (count @events)))))))))

(deftest e14-the-late-original-card-converges
  (started-env
   (fn [env]
     (write-ticket! env "BOXP-1" "ready" "claude-opus" R1) (settle!)
     (let [line (:line (first (cards-of "BOXP-1")))]
       (spit (board-file env) (str/replace (slurp (board-file env)) line (str line "\n" line))))
     (is (= 2 (count (cards-of "BOXP-1"))))
     (sweep!) (converge-duplicate-cards!) (advance! 60) (converge-duplicate-cards!)
     (is (= ["Ready"] (lanes-of "BOXP-1"))))))

(deftest e15-interruption-resumes-with-one-card
  (testing "restore: stopped after the record, before the card"
    (started-env
     (fn [env]
       (write-ticket! env "BOXP-1" "ready" "claude-opus" R1)
       (with-redefs [card-recovery-checkpoint! (fn [p] (when (= p :restore-recorded) (throw (ex-info "halt" {}))))] (settle!))
       (is (= [] (lanes-of "BOXP-1")))
       (advance! 60) (sweep!)
       (is (= ["Ready"] (lanes-of "BOXP-1")))
       (is (= 1 (notes env "BOXP-1" #"カード復元"))))))
  (doseq [point [:stop-recorded :stop-card :stop-ticket :stop-note :stop-event]]
    (testing (str "stop: interrupted at " point)
      (started-env
       (fn [env]
         (write-ticket! env "BOXP-1" "in-progress" "claude-opus" R1)
         (with-redefs [card-recovery-checkpoint! (fn [p] (when (= p point) (throw (ex-info "halt" {}))))] (settle!))
         (reset! events (vec (distinct @events)))
         (advance! 60) (sweep!)
         (is (= ["Blocked"] (lanes-of "BOXP-1")))
         (is (= 1 (count (distinct @events))) "the event id is fixed")
         (is (= 1 (notes env "BOXP-1" #"Blocked transition recorded:")))))))
  (testing "an unwritable record: nothing is written"
    (started-env
     (fn [env]
       (write-ticket! env "BOXP-1" "ready" "claude-opus" R1)
       (let [before (ticket env "BOXP-1")]
         (with-redefs [write-card-recovery-state! (fn [_] (throw (ex-info "disk full" {})))] (settle!))
         (is (untouched? env "BOXP-1" before)))))))

(deftest e16-revless-ticket
  (started-env
   (fn [env]
     (write-ticket! env "BOXP-1" "ready" "claude-opus" nil) (settle!)
     (is (stopped? env "BOXP-1")))))

(deftest c2-changes-restart-the-window
  (started-env
   (fn [env]
     (write-ticket! env "BOXP-1" "ready" "claude-opus" R1) (sweep!) (advance! 540) (sweep!)
     (write-ticket! env "BOXP-1" "ready" "codex-astra" R2) (advance! 60) (sweep!)
     (is (= [] (lanes-of "BOXP-1")))
     (advance! 600) (sweep!)
     (is (= "codex-astra" (attr-value (:line (first (cards-of "BOXP-1"))) "assignee"))))))

(deftest a-card-that-arrives-between-the-decision-and-the-write-wins
  (started-env
   (fn [env]
     (write-ticket! env "BOXP-1" "ready" "claude-opus" R1)
     (with-redefs [card-recovery-checkpoint! (fn [p] (when (= p :decided) (write-board! env [["BOXP-1" "ready" "claude-opus" R1]])))] (settle!))
     (is (= ["Ready"] (lanes-of "BOXP-1")) "one card, not two"))))

;; The halted write is the moment after the decision (:decided) or after the
;; stop was recorded (:stop-recorded); the card of R1 comes back there.
(deftest e18-a-card-that-returns-before-the-stop-is-written-is-kept
  (doseq [point [:decided :stop-recorded]]
    (testing point
      (started-env
       (fn [env]
         (write-ticket! env "BOXP-1" "ready" "claude-opus" R1)
         (write-board! env [["BOXP-1" "ready" "claude-opus" R1]]) (sweep!)
         (write-board! env [])
         (let [before (ticket env "BOXP-1") back! #(write-board! env [["BOXP-1" "ready" "claude-opus" R1]])]
           (with-redefs [card-recovery-checkpoint! (fn [p] (when (and (= p point) (empty? (cards-of "BOXP-1"))) (back!)))] (settle!))
           (sweep!)
           (is (= [["Ready" R1]] (map (juxt :lane card-rev) (cards-of "BOXP-1"))))
           (is (= before (ticket env "BOXP-1")) "the ticket is unchanged")
           (is (empty? @events))
           (is (empty? (:following (card-audit))) "nothing is left to resume"))
         (testing "a later loss is judged again"
           (write-board! env []) (settle!)
           (is (stopped? env "BOXP-1")))))))
  (testing "a stop interrupted before its card is written"
    (started-env
     (fn [env]
       (write-ticket! env "BOXP-1" "ready" "claude-opus" R1)
       (write-board! env [["BOXP-1" "ready" "claude-opus" R1]]) (sweep!)
       (write-board! env [])
       (with-redefs [card-recovery-checkpoint! (fn [p] (when (= p :stop-recorded) (throw (ex-info "halt" {}))))] (settle!))
       (write-board! env [["BOXP-1" "ready" "claude-opus" R1]]) (advance! 60) (sweep!)
       (is (= [["Ready" R1]] (map (juxt :lane card-rev) (cards-of "BOXP-1"))))
       (is (empty? @events))))))

(deftest c4-a-cancelled-stop-keeps-what-was-restored
  ;; The restored card is lost before a sweep saw it and comes back at the stop:
  ;; its start is still followed, and R1 is never restored a second time.
  (started-env
   (fn [env]
     (write-ticket! env "BOXP-1" "ready" "claude-opus" R1) (settle!)
     (write-board! env [])
     (with-redefs [card-recovery-checkpoint! (fn [p] (when (= p :stop-recorded) (write-board! env [["BOXP-1" "ready" "claude-opus" R1]])))] (settle!))
     (is (= [["BOXP-1" :restored R1]] (map (juxt :ticket :state :rev) (:following (card-audit)))))
     (is (= ["Ready"] (lanes-of "BOXP-1")))
     (write-board! env []) (settle!)
     (is (stopped? env "BOXP-1") "lost again: stopped, not restored")
     (is (= 1 (notes env "BOXP-1" #"カード復元（")))))
  (testing "a card of an older revision also cancels the stop"
    (started-env
     (fn [env]
       (write-ticket! env "BOXP-1" "ready" "claude-opus" R2)
       (write-board! env [["BOXP-1" "ready" "claude-opus" R2]]) (sweep!)
       (write-board! env [])
       (let [before (ticket env "BOXP-1")]
         (with-redefs [card-recovery-checkpoint! (fn [p] (when (= p :stop-recorded) (write-board! env [["BOXP-1" "backlog" "boxp" R1]])))] (settle!))
         (is (= [["Backlog" R1]] (map (juxt :lane card-rev) (cards-of "BOXP-1"))) "left to the existing repair (E17)")
         (is (= before (ticket env "BOXP-1")))
         (is (empty? @events)))))))

(deftest e19-a-baseline-ends-only-with-a-new-revision
  (doseq [[status assignee] [["ready" "codex-astra"] ["in-progress" "claude-opus"]]]
    (testing [status assignee]
      (with-env
        (fn [env]
          (write-board! env []) (write-ticket! env "BOXP-1" "ready" "claude-opus" R0) (settle!)
          (write-ticket! env "BOXP-1" status assignee R0)
          (let [before (ticket env "BOXP-1")]
            (settle!)
            (is (untouched? env "BOXP-1" before))
            (is (= [["BOXP-1" :baseline status assignee]]
                   (map (juxt :ticket :state :status :assignee) (:tickets (card-audit))))))
          (write-ticket! env "BOXP-1" "ready" "claude-opus" R2) (settle!)
          (is (= ["Ready"] (lanes-of "BOXP-1")) "a new revision is a new assignment"))))))

;; A Backlog card of localllm-coder waits for its plan: the dispatch starts no run.
(deftest e20-a-card-that-starts-no-run-is-not-followed
  (started-env
   (fn [env]
     (write-ticket! env "BOXP-1" "backlog" "localllm-coder" R1) (settle!)
     (is (= ["Backlog"] (lanes-of "BOXP-1")))
     (dotimes [_ 5] (advance! 1800) (sweep!))
     (is (= [["Backlog" R1]] (map (juxt :lane card-rev) (cards-of "BOXP-1"))))
     (is (= ["backlog" "localllm-coder"] ((juxt :status :assignee) (ticket-frontmatter "BOXP-1"))))
     (is (empty? @events))
     (is (empty? (:following (card-audit))))))
  (testing "a Backlog card of an agent starts a groom run, so it is followed"
    (started-env
     (fn [env]
       (write-ticket! env "BOXP-1" "backlog" "claude-opus" R1) (settle!)
       (is (= ["BOXP-1"] (map :ticket (:following (card-audit)))))
       (advance! 1800) (sweep!)
       (is (stopped? env "BOXP-1"))))))

(deftest e21-a-conflict-copy-that-arrives-before-the-restore-stops-it
  (started-env
   (fn [env]
     (write-ticket! env "BOXP-1" "ready" "claude-opus" R1)
     (let [copy (fs/path (:vault env) "Tickets" "BOXP-1 (Conflicted copy).md")
           due? #(and (= % :decided) (= :restore (get-in (read-card-recovery-state) [:missing "BOXP-1" :decision])))]
       (with-redefs [card-recovery-checkpoint! (fn [p] (when (and (due? p) (not (fs/exists? copy))) (fs/copy (ticket-file env "BOXP-1") copy)))]
         (settle!))
       (is (fs/exists? copy))
       (is (empty? (cards-of "BOXP-1")) "not restored")
       (is (empty? @events))
       (advance! 60) (sweep!)
       (is (stopped? env "BOXP-1"))
       (is (= 0 (notes env "BOXP-1" #"カード復元（")))))))

(deftest archived-cards-are-not-missing
  (started-env
   (fn [env]
     (write-ticket! env "BOXP-1" "ready" "claude-opus" R1)
     (spit (str (fs/path (:vault env) "Boards" "Task Board Archive" "2026-12.md")) (card-text "BOXP-1" "done" "boxp" nil))
     (let [before (ticket env "BOXP-1")] (settle!) (is (untouched? env "BOXP-1" before))))))

(deftest c12-switches
  (doseq [mode ["off" "observe" "typo"]]
    (testing mode
      (with-env
        (fn [env]
          (reset! settings {"CODEX_TASK_BOARD_CARD_RECOVERY" mode})
          (write-board! env []) (sweep!) (advance! 120)
          (write-ticket! env "BOXP-1" "ready" "claude-opus" R1)
          (let [before (ticket env "BOXP-1")]
            (settle!) (is (untouched? env "BOXP-1" before)))
          (is (= (= mode "off") (not (fs/exists? (card-recovery-path))))))))))

(deftest a-decision-is-logged-once
  (with-env
    (fn [env]
      (reset! settings {"CODEX_TASK_BOARD_CARD_RECOVERY" "observe"})
      (write-board! env []) (sweep!) (advance! 120)
      (write-ticket! env "BOXP-1" "ready" "claude-opus" R1)
      (let [lines (atom [])]
        (with-redefs [log! (fn [& xs] (swap! lines conj (str/join " " xs)))] (settle!) (settle!))
        (is (= 1 (count (filter #(str/includes? % "BOXP-1 has no card") @lines))))))))

(let [{:keys [fail error]} (run-tests)] (System/exit (if (zero? (+ fail error)) 0 1)))
