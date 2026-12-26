#!/usr/bin/env bb
;; BOXP-1439: starts held back by the disk guard are recorded, prune is expedited a
;; finite number of times, and the response ticket of the incident counts as relief.
;; Expected values come from 13.1 and 13.3 of Projects/lolice-incident-recovery/spec.md
;; (Obsidian vault). All data is synthetic; no agent is started, no real disk is filled.
(require '[clojure.test :refer [deftest is testing run-tests]] '[clojure.string :as str] '[babashka.fs :as fs] '[cheshire.core :as json])
(System/setProperty "babashka.file" "/tmp/load-runner.bb")
(load-file "docker/codex-workspace/task-board/task_board_runner.bb")

(def gib 1073741824)
(def KEY "codex-task-board-runner/new-work-blocked")
(def REV "my000000-0001")
(def t0 (java.time.Instant/parse "2026-12-27T00:00:00Z"))
(def clock (atom t0))
(def free (atom {:free-bytes (* 30 gib) :free-inode-percent 50}))
(def started (atom []))
(def prunes (atom []))
(def prune-starts? (atom true))
(def held (atom #{}))
(def reviewed (atom #{}))
(def broken-vault? (atom false))

(defn at! [minutes] (reset! clock (.plusSeconds t0 (* 60 minutes))))
(defn free! [g & [inode]] (reset! free {:free-bytes (long (* g gib)) :free-inode-percent (or inode 50)}))
(def lane-of {"ready" "Ready" "in-progress" "In Progress" "backlog" "Backlog" "done" "Done"})
(defn setup!
  "`cards`: {id {:status :body :fm :workspace?}}."
  [cards]
  (doseq [[id {:keys [status body fm workspace?] :or {status "ready"}}] cards]
    (when workspace? (fs/create-dirs (fs/path (root) "workspaces" id "20261226T000000Z-x")))
    (spit (str (ticket-path id)) (str "---\nid: " id "\nstatus: " status "\nassignee: codex\nboard_rev: " REV "\n" fm "---\n\n# " id ": x\n\n## Summary\n\n" body "\n\n## Notes\n\n")))
  (spit (str (board-path))
        (str "# Task Board\n\n"
             (str/join "\n" (for [[status lane] lane-of]
                              (str "## " lane "\n\n"
                                   (str/join (for [[id c] cards :when (= status (:status c "ready"))]
                                               (str "- [ ] [[Tickets/" id "|" id ": x]] #ticket status::" status " assignee::codex rev::" REV "\n")))))))))
(defn incident! [id fields]
  (fs/create-dirs (fs/path (vault) "Incidents" "Tickets"))
  (spit (str (fs/path (vault) "Incidents" "Tickets" (str id ".md")))
        (str "---\nid: " id "\n" (str/join (for [[k v] fields] (str k ": " v "\n"))) "---\n\n# " id "\n")))
(def open-inc {"schema" "incident/v1" "dedupe_key" KEY "duplicate_of" "" "closed" ""})
(defn state [] (json/parse-string (slurp (str (fs/path (root) "start-guard.json"))) true))
(defn waiting [] (:waiting (state)))
(defn run-of!
  "The run directory a started ticket leaves."
  [id]
  (let [run (str (.format (java.time.format.DateTimeFormatter/ofPattern "yyyyMMdd'T'HHmmss'Z'") (.atZone @clock java.time.ZoneOffset/UTC)) "-r")]
    (fs/create-dirs (fs/path (root) "runs" id run)) run))
(defn tick-at! [minute & [g inode]]
  (at! minute) (when g (free! g inode))
  (reset! started [])
  (tick!)
  (doseq [f (vals @in-flight-futures)] @f)
  (collect-completed-futures!)
  (set @started))

(defmacro with-env [& body]
  `(let [dir# (fs/create-temp-dir) real-env# env]
     (doseq [d# ["vault/Tickets" "vault/Boards" "root/runs" "root/locks" "root/ai-ops"]] (fs/create-dirs (fs/path dir# d#)))
     (doseq [a# [started prunes]] (reset! a# []))
     (doseq [a# [held reviewed]] (reset! a# #{}))
     (reset! prune-starts? true) (reset! broken-vault? false) (reset! in-flight-futures {}) (at! 0) (free! 30)
     (try
       (with-redefs [root (fn [] (str (fs/path dir# "root"))) vault (fn [] (str (fs/path dir# "vault")))
                     log! (fn [_#]) now (fn [] @clock)
                     env (fn [k# d#] (if (= k# "CODEX_TASK_BOARD_EVENTS_ENABLED") "false" (real-env# k# d#)))
                     disk-guard-measure (fn [] @free)
                     provider-quota-status (fn [_#] nil)
                     provider-quota-held? (fn [id# _# _#] (contains? @held id#))
                     stagnation-review-held? (fn [id# _#] (contains? @reviewed id#))
                     observe-unreadable-tickets! (fn [] {:hold? @broken-vault?})
                     maybe-start-workspace-prune! (fn [& _#] (when @prune-starts? (swap! prunes conj (str @clock)) true))
                     process-card! (fn [c#] (swap! started conj (:ticket-id c#)) true)]
         ~@body)
       (finally (fs/delete-tree dir#)))))

;; ---- 13.1 the state

(deftest soft-stage-new-ticket-waits
  (with-env
    (setup! {"BOXP-1" {}})
    (is (= #{} (tick-at! 0 15)))
    (let [{:keys [stage decided episode heartbeat free_bytes free_inode_percent]} (state)]
      (is (= ["soft" true ["BOXP-1"]] [stage decided (waiting)]))
      (is (= "2026-12-27T00:00:00Z" heartbeat (:started_at episode)))
      (is (= [(* 15 gib) 50] [free_bytes free_inode_percent] [(:start_free_bytes episode) (:start_free_inode_percent episode)]))
      (is (= 1 (:prunes episode)))
      (is (= 1 (count @prunes))))))

(deftest not-a-stop
  (testing "only a ticket with a workspace: it starts"
    (with-env
      (setup! {"BOXP-2" {:workspace? true}})
      (is (= #{"BOXP-2"} (tick-at! 0 15)))
      (is (= [[] nil 0] [(waiting) (:episode (state)) (count @prunes)]))))
  (testing "no candidate: a warning only"
    (with-env
      (setup! {"BOXP-1" {:status "done"}})
      (tick-at! 0 15)
      (is (= ["none" [] nil 0] [(:stage (state)) (waiting) (:episode (state)) (count @prunes)]))))
  (testing "enough space"
    (with-env
      (setup! {"BOXP-1" {}})
      (is (= #{"BOXP-1"} (tick-at! 0 20)))
      (is (= ["ok" []] [(:stage (state)) (waiting)]))))
  (testing "held by the usage limit or a stagnation review: another cause"
    (with-env
      (setup! {"BOXP-1" {} "BOXP-2" {}})
      (reset! held #{"BOXP-1"}) (reset! reviewed #{"BOXP-2"})
      (is (= #{} (tick-at! 0 15)))
      (is (= [[] nil 0] [(waiting) (:episode (state)) (count @prunes)]))
      (reset! held #{})
      (tick-at! 1)
      (is (= ["BOXP-1"] (waiting))))))

(deftest hard-stage-by-bytes-and-inodes
  (doseq [[g inode] [[7 50] [30 2]]]
    (with-env
      (setup! {"BOXP-1" {} "BOXP-2" {:workspace? true}})
      (is (= #{} (tick-at! 0 g inode)))
      (is (= ["hard" ["BOXP-1" "BOXP-2"]] [(:stage (state)) (sort (waiting))])))))

(deftest expedited-prunes-are-finite
  (with-env
    (setup! {"BOXP-1" {}})
    (doseq [m (range 0 121)] (tick-at! m (if (< m 60) 15 7)))
    (is (= ["2026-12-27T00:00:00Z" "2026-12-27T00:10:00Z" "2026-12-27T00:20:00Z"] @prunes))
    (is (= 3 (get-in (state) [:episode :prunes])))
    (is (= "2026-12-27T00:00:00Z" (get-in (state) [:episode :started_at])) "soft to hard is one stop"))
  (testing "a prune that did not start (one is running) is not counted"
    (with-env
      (setup! {"BOXP-1" {}})
      (reset! prune-starts? false)
      (tick-at! 0 15)
      (is (= 0 (get-in (state) [:episode :prunes])))
      (reset! prune-starts? true)
      (tick-at! 1)
      (is (= 1 (get-in (state) [:episode :prunes])))))
  (testing "ten minutes apart across stops too"
    (with-env
      (setup! {"BOXP-1" {}})
      (tick-at! 0 15) (tick-at! 1 20) (tick-at! 2 15)
      (is (= 1 (count @prunes)))
      (is (= 0 (get-in (state) [:episode :prunes])))
      (tick-at! 10)
      (is (= 2 (count @prunes))))))

(deftest the-end-and-the-real-start
  (with-env
    (setup! {"BOXP-1" {} "BOXP-3" {}})
    (tick-at! 0 15 40)
    (is (= #{"BOXP-1" "BOXP-3"} (tick-at! 5 20 60)))
    (let [{:keys [episode last_episode]} (state)]
      (is (nil? episode))
      (is (= ["2026-12-27T00:00:00Z" "2026-12-27T00:05:00Z" (* 15 gib) (* 20 gib) 40 60]
             ((juxt :started_at :ended_at :start_free_bytes :end_free_bytes :start_free_inode_percent :end_free_inode_percent) last_episode)))
      (is (= ["BOXP-1" "BOXP-3"] (sort (map :ticket (:waited last_episode)))))
      (is (= [] (:started last_episode))))
    (let [run (run-of! "BOXP-1")]
      (tick-at! 6)
      (is (= [{:ticket "BOXP-1" :run run}] (map #(select-keys % [:ticket :run]) (get-in (state) [:last_episode :started]))))
      (tick-at! 7)
      (is (= 1 (count (get-in (state) [:last_episode :started]))) "recorded once"))))

(deftest a-run-before-the-wait-is-not-a-start
  (with-env
    (setup! {"BOXP-1" {}})
    (at! -30) (run-of! "BOXP-1")
    (tick-at! 0 7) (tick-at! 1 20) (tick-at! 2)
    (is (= [] (get-in (state) [:last_episode :started])))))

(deftest undecided-keeps-the-rest
  (with-env
    (setup! {"BOXP-1" {}})
    (tick-at! 0 15)
    (reset! broken-vault? true)
    (tick-at! 1)
    (let [s (state)]
      (is (= [false "2026-12-27T00:01:00Z" ["BOXP-1"]] [(:decided s) (:heartbeat s) (:waiting s)]))
      (is (= "2026-12-27T00:00:00Z" (get-in s [:episode :started_at]))))
    (reset! broken-vault? false)
    (tick-at! 2)
    (is (= [true "2026-12-27T00:00:00Z"] [(:decided (state)) (get-in (state) [:episode :started_at])]))))

(deftest a-broken-state-file-does-not-stop-the-tick
  (with-env
    (setup! {"BOXP-1" {} "BOXP-2" {:workspace? true}})
    (doseq [content ["" "{" "[]" "{\"episode\":3,\"last_episode\":\"x\"}"]]
      (spit (str (fs/path (root) "start-guard.json")) content)
      (is (= #{"BOXP-2"} (tick-at! 0 15)) content)
      (is (= ["BOXP-1"] (waiting)) content)))
  (testing "the state cannot be written: starts go on"
    (with-env
      (setup! {"BOXP-2" {:workspace? true}})
      (fs/create-dirs (fs/path (root) "start-guard.json" "in-the-way"))
      (is (= #{"BOXP-2"} (tick-at! 0 15))))))

(deftest a-single-ticket-tick-writes-nothing
  (with-env
    (setup! {"BOXP-1" {} "BOXP-3" {}})
    (reset! only-ticket "BOXP-1")
    (try (tick-at! 0 15) (finally (reset! only-ticket nil)))
    (is (not (fs/exists? (fs/path (root) "start-guard.json"))))))

;; ---- 13.3 the response ticket

(deftest response-ticket-is-relief
  (with-env
    (setup! {"BOXP-9" {:body "incident-response-of:: INC-22"} "BOXP-1" {}})
    (incident! "INC-22" open-inc)
    (is (= #{"BOXP-9"} (tick-at! 0 15)))
    (is (= #{"BOXP-9"} (tick-at! 1 6)))
    (is (= ["BOXP-1"] (waiting)))
    (is (= #{} (tick-at! 2 3)) "below 4 GiB nothing starts")
    (is (= #{} (tick-at! 3 30 2)) "below 3% free inodes nothing starts")
    (is (= ["BOXP-1" "BOXP-9"] (sort (waiting))))))

(deftest response-ticket-quoted-and-indented
  (with-env
    (setup! {"BOXP-9" {:body "text\n  incident-response-of:: INC-22  "}})
    (incident! "INC-22" (assoc open-inc "dedupe_key" (str "\"" KEY "\"") "closed" "\"\"" "duplicate_of" "\"\""))
    (is (true? (capacity-relief-ticket? "BOXP-9")))))

(deftest not-relief
  (doseq [[label body fields]
          [["closed" "incident-response-of:: INC-22" (assoc open-inc "closed" "2026-12-27T00:00:00Z")]
           ["another key" "incident-response-of:: INC-22" (assoc open-inc "dedupe_key" "codex-task-board-runner/down")]
           ["duplicate" "incident-response-of:: INC-22" (assoc open-inc "duplicate_of" "INC-20")]
           ["legacy" "incident-response-of:: INC-22" (dissoc open-inc "schema")]
           ["in a sentence" "see incident-response-of:: INC-22 please" open-inc]
           ["drill record" "incident-response-of:: SYN-22" open-inc]
           ["no record" "incident-response-of:: INC-23" open-inc]
           ["path" "incident-response-of:: ../INC-22" open-inc]]]
    (with-env
      (setup! {"BOXP-9" {:body body}})
      (incident! "INC-22" fields)
      (is (not (capacity-relief-ticket? "BOXP-9")) label)
      (is (= #{} (tick-at! 0 15)) label)))
  (with-env
    (setup! {"BOXP-9" {:body "incident-response-of:: INC-22"}})
    (fs/create-dirs (fs/path (vault) "Incidents" "Tickets" "INC-22.md"))
    (is (not (capacity-relief-ticket? "BOXP-9")) "a record that cannot be read")))

(let [{:keys [fail error]} (run-tests)] (System/exit (if (zero? (+ fail error)) 0 1)))
