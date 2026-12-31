#!/usr/bin/env bb
;; BOXP-1547: ordinary codex-workspace updates go in at a break between runs, and
;; interrupted tickets start first after a restart. Expected values come from R8-R17
;; and the example table of Projects/codex-workspace-restart/spec.md (Obsidian vault).
;; The cluster is fake; its answers are the ones Argo CD v3.6.7 really gave on kind
;; (fixtures/rollout-gate-argocd-v3.6.7.json). No agent is started.
(require '[clojure.test :refer [deftest is testing run-tests]] '[clojure.string :as str] '[clojure.edn :as edn]
         '[babashka.fs :as fs] '[babashka.process :as p] '[cheshire.core :as json])
(System/setProperty "babashka.file" "/tmp/load-runner.bb")
(load-file "docker/codex-workspace/task-board/task_board_runner.bb")

(def api (json/parse-string (slurp "tests/codex-workspace/fixtures/rollout-gate-argocd-v3.6.7.json")))
(def REV "my000000-0001")
(def t0 (java.time.Instant/parse "2026-12-31T00:00:00Z"))
(def clock (atom t0))
(def pod (atom "pod-a"))
(def started (atom []))
(def releases (atom []))
(def calls (atom []))          ; every kubectl command
(def gate (atom nil))          ; the standing gate: {:answer <key of the fixture> :uid :born :image :by}
(def answer (atom "finished")) ; what the Application says while no gate stands
(def exec-works? (atom true))
(def reads-work? (atom true))
(def saved-at-exec (atom []))

(defn at [minute] (.plusSeconds ^java.time.Instant t0 (long (* 60 minute))))
(defn state [] (when (fs/exists? (fs/path (root) "rollout-gate.edn")) (edn/read-string (slurp (str (fs/path (root) "rollout-gate.edn"))))))

(defn pods-answer []
  (if-let [{:keys [uid born image]} @gate]
    (-> (get-in api ["restart-needed" "pods"])
        (update-in ["items" 0 "metadata"] merge {"uid" uid "name" (str "gate-pod-" uid) "creationTimestamp" (str (at born))})
        (assoc-in ["items" 0 "spec" "containers" 0 "image"] image))
    {"items" []}))
(defn app-answer []
  (cond-> (get-in api [(or (:answer @gate) @answer) "app"])
    (:by @gate) (assoc-in ["status" "operationState" "operation" "initiatedBy"] (:by @gate))))
(defn fake-kubectl [args]
  (swap! calls conj args)
  (let [has? (set args)]
    (cond
      (has? "exec") (do (swap! saved-at-exec conj (state))
                        (if @exec-works? {:exit 0 :out "" :err ""} {:exit 1 :out "" :err "unable to connect"}))
      (not @reads-work?) {:exit 1 :out "" :err "connection refused"}
      (and (has? "pods") (has? "app=codex-workspace-rollout-gate") (has? "codex-workspace")) {:exit 0 :out (json/generate-string (pods-answer)) :err ""}
      (and (has? "application") (has? "codex-workspace") (has? "argocd")) {:exit 0 :out (json/generate-string (app-answer)) :err ""}
      :else (throw (ex-info "unexpected kubectl command" {:args args})))))

(defn stand! [uid born image & {:as more}] (reset! gate (merge {:answer "restart-needed" :uid uid :born born :image image} more)))
(defn sent-to-gate
  "The commands sent into the gate Pod since the last call."
  []
  (let [out (for [a @calls :when (some #{"exec"} a)] (last a))] (reset! calls []) (vec out)))
(def HOLD "/gate/hold")
(defn opened? [cmds] (and (= 1 (count cmds)) (str/includes? (first cmds) "/gate/open")))

(defn busy!
  "`n` runs go on (BOXP-90, BOXP-91, ...) until the next call."
  [n]
  (doseq [r @releases] (deliver r true))
  (reset! releases (vec (repeatedly n promise)))
  (reset! in-flight-futures (into {} (map-indexed (fn [i r] [(str "BOXP-9" i) (future @r)]) @releases))))

(defn record-run! [id run-id status]
  (fs/create-dirs (fs/path (root) "runs" id run-id))
  (spit (str (fs/path (root) "runs" id run-id "summary.edn")) (pr-str {:ticket id :run-id run-id :status status})))

(defn setup! [cards]
  (doseq [[id {:keys [last-run]}] cards]
    (when last-run (record-run! id "20261230T000000Z-x" last-run))
    (spit (str (ticket-path id)) (str "---\nid: " id "\nstatus: in-progress\nassignee: codex\nboard_rev: " REV "\n---\n\n# " id ": x\n\n## Notes\n\n")))
  (spit (str (board-path))
        (str "# Task Board\n\n## In Progress\n\n"
             (str/join (for [[id _] cards] (str "- [ ] [[Tickets/" id "|" id ": x]] #ticket status::in-progress assignee::codex rev::" REV "\n"))))))

(defn look!
  "One tick at `minute`: the tickets it started."
  [minute]
  (reset! clock (at minute)) (reset! started [])
  (tick!)
  (let [new-ones (remove (fn [[id _]] (str/starts-with? id "BOXP-9")) @in-flight-futures)]
    (doseq [[_ f] new-ones] @f)
    (swap! in-flight-futures #(apply dissoc % (map first new-ones))))
  (set @started))

(defmacro with-env [& body]
  `(let [dir# (fs/create-temp-dir) real-env# env real-command# command-result]
     (doseq [d# ["vault/Tickets" "vault/Boards" "root/runs" "root/locks" "root/ai-ops"]] (fs/create-dirs (fs/path dir# d#)))
     (doseq [a# [calls saved-at-exec started]] (reset! a# []))
     (reset! gate nil) (reset! answer "finished") (reset! exec-works? true) (reset! reads-work? true) (reset! pod "pod-a") (reset! clock t0)
     (reset! in-flight-futures {}) (reset! releases [])
     (try
       (with-redefs [root (fn [] (str (fs/path dir# "root"))) vault (fn [] (str (fs/path dir# "vault")))
                     log! (fn [_#]) now (fn [] @clock) owner-id (fn [] @pod)
                     env (fn [k# d#] (if (= k# "CODEX_TASK_BOARD_EVENTS_ENABLED") "false" (real-env# k# d#)))
                     command-result (fn ([a#] (if (= "kubectl" (first a#)) (fake-kubectl a#) (real-command# a#)))
                                      ([a# o#] (if (= "kubectl" (first a#)) (fake-kubectl a#) (real-command# a# o#))))
                     disk-guard-measure (fn [] {:free-bytes (* 30 1073741824) :free-inode-percent 50})
                     provider-quota-status (fn [_#] nil)
                     rollout-gate-live? (constantly true)
                     process-card! (fn [c#] (swap! started conj (:ticket-id c#)) true)]
         ~@body)
       (finally (doseq [r# @releases] (deliver r# true)) (reset! in-flight-futures {}) (fs/delete-tree dir#)))))

;; ---- when the gate opens (R8, R9)

(deftest nothing-runs-opens-at-once
  (with-env
    (setup! {"BOXP-1" {}})
    (stand! "g1" 0 "img:a")
    (is (= #{} (look! 0.5)) "a run started now would be cut (R14)")
    (is (opened? (sent-to-gate)))))

(deftest waits-for-the-last-run-and-does-not-stop-new-ones
  (with-env
    (setup! {"BOXP-1" {}})
    (busy! 2) (stand! "g1" 0 "img:a")
    (is (= #{"BOXP-1"} (look! 0.5)) "new runs go on while it waits (R9)")
    (is (= [HOLD] (sent-to-gate)))
    (setup! {})
    (busy! 1) (look! 40) (is (= [HOLD] (sent-to-gate)))
    (busy! 0) (look! 50) (is (opened? (sent-to-gate)) "nothing is cut")))

(deftest one-long-run-is-cut-after-an-hour
  (with-env
    (setup! {"BOXP-1" {}})
    (stand! "g1" 0 "img:a") (busy! 1)
    (is (= #{"BOXP-1"} (look! 59.9))) (is (= [HOLD] (sent-to-gate)))
    (is (= #{} (look! 60))) (is (opened? (sent-to-gate)))))

(deftest three-hours-and-four-hours
  (testing "two runs: three hours"
    (with-env
      (setup! {}) (stand! "g1" 0 "img:a") (busy! 2)
      (look! 179.9) (is (= [HOLD] (sent-to-gate)))
      (look! 180) (is (opened? (sent-to-gate)))))
  (testing "three runs or more: four hours, whatever runs"
    (with-env
      (setup! {}) (stand! "g1" 0 "img:a") (busy! 5)
      (look! 239.9) (is (= [HOLD] (sent-to-gate)))
      (look! 240) (is (opened? (sent-to-gate))))))

;; ---- a newer image while it waits (R12)

(deftest newer-image-keeps-the-clock
  (with-env
    (setup! {}) (busy! 1)
    (stand! "g1" 0 "img:a") (look! 1) (is (= [HOLD] (sent-to-gate)))
    (swap! gate assoc :answer "newer-image") (look! 50)
    (is (= ["/gate/superseded"] (sent-to-gate)))
    (reset! gate nil) (reset! answer "restart-needed") (look! 52) (is (= [] (sent-to-gate)) "fetching: nothing stands")
    (stand! "g2" 56 "img:b") (look! 57) (is (= [HOLD] (sent-to-gate)))
    (look! 60) (is (opened? (sent-to-gate)) "an hour from the first gate, not from this one")))

(deftest an-image-is-given-up-once
  (with-env
    (setup! {}) (busy! 1)
    (stand! "g1" 0 "img:a" :answer "newer-image") (look! 1) (is (= ["/gate/superseded"] (sent-to-gate)))
    (stand! "g2" 2 "img:a" :answer "newer-image") (look! 3) (is (= [HOLD] (sent-to-gate)) "the same image again: it waits")
    (stand! "g3" 4 "img:b" :answer "newer-image") (look! 5) (is (= ["/gate/superseded"] (sent-to-gate)))))

(deftest no-giving-up-after-four-hours
  (with-env
    (setup! {}) (busy! 5)
    (stand! "g1" 0 "img:a") (look! 1)
    (swap! gate assoc :answer "newer-image") (reset! calls [])
    (look! 240) (is (opened? (sent-to-gate)))))

;; ---- the newest commit keeps the Pod that runs (R12)
;; Argo CD compares with the newest commit, so it sees no difference; the waiting sync
;; still holds the older change and would replace the Pod.

(deftest a-change-that-was-taken-back-does-not-go-in
  (doseq [[case first-look] [["after it was told to wait" [HOLD]] ["before the first look" nil]]]
    (testing case
      (with-env
        (setup! {"BOXP-1" {}}) (busy! 1)
        (stand! "g1" 0 "img:a")
        (when first-look (look! 1) (is (= first-look (sent-to-gate))))
        (swap! gate assoc :answer "taken-back")
        (is (= #{"BOXP-1"} (look! 5)) "nothing goes in, so starts go on")
        (is (= ["/gate/superseded"] (sent-to-gate)))
        (look! 6) (is (= ["/gate/superseded"] (sent-to-gate)) "the same gate gets the same answer")
        (stand! "g2" 6.5 "img:a" :answer "no-restart")
        (is (= #{"BOXP-1"} (look! 7)))
        (is (opened? (sent-to-gate)) "the newest version replaces nothing")
        (reset! gate nil) (look! 8) (is (= {} (state))))))
  (testing "it does not use up the one time an image is given up for a newer one"
    (with-env
      (setup! {}) (busy! 1)
      (stand! "g1" 0 "img:a" :answer "taken-back") (look! 1) (is (= ["/gate/superseded"] (sent-to-gate)))
      (stand! "g2" 2 "img:a" :answer "newer-image") (look! 3) (is (= ["/gate/superseded"] (sent-to-gate)))))
  (testing "four hours, and an urgent request: the old change goes in and replaces the Pod"
    (doseq [[minute ask] [[240 (fn [])] [100 #(rollout-gate-request-open! "boxp" "急ぐ")]]]
      (with-env
        (setup! {"BOXP-1" {}}) (busy! 5)
        (stand! "g1" 0 "img:a") (look! 1) (is (= [HOLD] (sent-to-gate)))
        (reset! clock (at minute)) (ask)
        (swap! gate assoc :answer "taken-back")
        (is (= #{} (look! minute)) "a run started now would be cut (R14)")
        (is (opened? (sent-to-gate)))))))

;; ---- what does not wait (R10, R13)

(deftest a-change-without-a-restart-does-not-wait
  (with-env
    (setup! {"BOXP-1" {}}) (busy! 5)
    (stand! "g1" 0 "img:a" :answer "no-restart")
    (is (= #{"BOXP-1"} (look! 0.5)) "the Pod stays, so starts go on")
    (is (opened? (sent-to-gate)))))

(deftest a-sync-by-hand-does-not-wait
  (with-env
    (setup! {}) (busy! 5)
    (stand! "g1" 0 "img:a" :by {"username" "someone"})
    (look! 0.5) (is (opened? (sent-to-gate)))))

(deftest urgent-for-an-hour
  (with-env
    (setup! {}) (busy! 5)
    (rollout-gate-request-open! "boxp" "直しを急ぐ")
    (stand! "g1" 20 "img:a") (look! 20.5) (is (opened? (sent-to-gate)) "asked before the gate stood")
    (reset! pod "pod-b") (reset! gate nil) (look! 23) (is (= [] (sent-to-gate)))
    (stand! "g2" 59 "img:b") (look! 59.9) (is (opened? (sent-to-gate)) "within 60 minutes")
    (reset! pod "pod-c") (reset! gate nil) (look! 62) (is (= [] (sent-to-gate)))
    (stand! "g3" 63 "img:c") (look! 63.5) (is (= [HOLD] (sent-to-gate)) "over")))

;; ---- after opening (R14)

(deftest starts-come-back-when-the-pod-stays
  (with-env
    (setup! {"BOXP-1" {}})
    (stand! "g1" 0 "img:a") (is (= #{} (look! 0)))
    (reset! gate nil) (reset! answer "restart-needed")
    (is (= #{} (look! 1))) (is (= #{} (look! 4.9)))
    (is (= #{"BOXP-1"} (look! 5)))
    (is (= "2026-12-31T00:00:00Z" (:since (state))) "it did not go in: the clock stays")))

(deftest the-new-pod-starts-at-once-with-a-new-clock
  (with-env
    (setup! {"BOXP-1" {}})
    (stand! "g1" 0 "img:a") (look! 0)
    (reset! gate nil) (reset! pod "pod-b")
    (is (= #{"BOXP-1"} (look! 2)))
    (is (= {} (state)))
    (busy! 1) (stand! "g2" 100 "img:b") (look! 101) (sent-to-gate)
    (look! 159) (is (= [HOLD] (sent-to-gate)))
    (look! 160) (is (opened? (sent-to-gate)))))

(deftest recorded-before-it-is-opened
  (with-env
    (setup! {}) (stand! "g1" 0 "img:a") (look! 0)
    (is (= [["g1" :open "pod-a"]] (map (fn [s] ((juxt :gate :act :owner) (:sent s))) @saved-at-exec)))))

(deftest an-answer-that-did-not-arrive-is-sent-again
  (with-env
    (setup! {"BOXP-1" {}})
    (reset! exec-works? false)
    (stand! "g1" 0 "img:a") (is (= #{} (look! 0))) (is (opened? (sent-to-gate)))
    (busy! 3)
    (is (= #{} (look! 4))) (is (opened? (sent-to-gate)) "the same answer, whatever runs now")
    (is (= #{} (look! 8)) "starts are held from the last time it was sent")))

;; ---- the runner cannot tell (R11: the gate opens by itself)

(deftest an-unreadable-cluster-stops-nothing
  (with-env
    (setup! {"BOXP-1" {}})
    (stand! "g1" 0 "img:a") (reset! reads-work? false)
    (is (= #{"BOXP-1"} (look! 1))) (is (= [] (sent-to-gate))) (is (empty? (state)))))

(deftest a-state-that-cannot-be-saved
  (with-env
    (setup! {}) (stand! "g1" 0 "img:a") (busy! 1)
    (with-redefs [write-edn-atomically! (fn [& _] (throw (java.io.IOException. "No space left on device")))]
      (look! 1) (is (= [HOLD] (sent-to-gate)) "waiting needs no record")
      (busy! 0) (look! 2) (is (= [] (sent-to-gate)) "nothing is opened that was not recorded"))))

(deftest no-gate-no-work
  (with-env
    (setup! {"BOXP-1" {}})
    (is (= #{"BOXP-1"} (look! 0)))
    (is (= 1 (count @calls)) "one question per look while nothing waits")
    (is (nil? (state)))))

;; ---- the commands (contract with rollout-gate.yaml in boxp/lolice)

(deftest commands-into-the-gate
  (with-env
    (setup! {}) (busy! 1) (stand! "g1" 0 "img:a") (look! 1)
    (is (= ["kubectl" "-n" "codex-workspace" "--request-timeout=8s" "exec" "gate-pod-g1" "-c" "gate" "--" "touch" "/gate/hold"] (last @calls)))
    (busy! 0) (look! 2)
    (is (= ["kubectl" "-n" "codex-workspace" "--request-timeout=8s" "exec" "gate-pod-g1" "-c" "gate" "--" "sh" "-c" "echo break > /gate/open"] (last @calls)))))

(deftest recorded-answers-of-argo-cd
  (doseq [[name want] {"restart-needed" {:restart? true :stale? false :newer? false :manual? false}
                       "newer-image" {:restart? true :stale? true :newer? true :manual? false}
                       "after-supersede" {:restart? true :stale? false :newer? false :manual? false}
                       "no-restart" {:restart? false :stale? false :newer? false :manual? false}
                       "taken-back" {:restart? false :stale? true :newer? false :manual? false}
                       "finished" {:restart? false :stale? false :newer? false :manual? false}}]
    (testing name (is (= want (rollout-app-facts (json/parse-string (json/generate-string (get-in api [name "app"])) true))))))
  (testing "only a sure answer gives way or opens at once; an unsure one is an ordinary update"
    (let [facts-of (fn [name change] (rollout-app-facts (json/parse-string (json/generate-string (change (get-in api [name "app"]))) true)))
          facts (partial facts-of "newer-image")
          ordinary {:restart? true :stale? false :newer? false :manual? false}
          status-of (fn [app kind value] (update-in app ["status" "resources"] (partial mapv #(if (= kind (% "kind")) (assoc % "status" value) %))))]
      (is (true? (:newer? (facts identity))))
      (is (= (assoc ordinary :stale? true) (facts #(status-of % "DaemonSet" "Unknown"))))
      (doseq [name ["newer-image" "no-restart" "taken-back"]]
        (is (= ordinary (facts-of name #(update % "status" dissoc "sync"))))
        (is (= ordinary (facts-of name #(update-in % ["status" "operationState"] dissoc "syncResult")))))
      (is (= ordinary (rollout-app-facts {})))
      (is (true? (:restart? (facts #(status-of % "Deployment" "Unknown")))))))
  (testing "a gate that ended or is going away does not stand"
    (with-env
      (doseq [change [#(assoc-in % ["items" 0 "status" "phase"] "Succeeded")
                      #(assoc-in % ["items" 0 "metadata" "deletionTimestamp"] "2026-12-31T00:00:00Z")]]
        (stand! "g1" 0 "img:a")
        (with-redefs [command-result (fn [& _] {:exit 0 :err "" :out (json/generate-string (change (pods-answer)))})]
          (is (= :none (read-rollout-gate)))))))
  (testing "an answer that is no JSON"
    (with-redefs [command-result (fn [& _] {:exit 0 :err "" :out "oops"})]
      (is (= :unreadable (read-rollout-gate)))
      (is (= {:restart? true} (read-rollout-app-facts))))))

;; ---- only the production loop (R17)

(deftest only-the-production-loop-touches-the-gate
  (let [live rollout-gate-live?]
    (with-env
      (with-redefs [rollout-gate-live? live]
        (setup! {"BOXP-1" {}}) (stand! "g1" 0 "img:a")
        (is (= #{"BOXP-1"} (look! 0)) "a tick started by hand or by a test")
        (reset! loop-started-at @clock)
        (try
          (is (= #{"BOXP-1"} (look! 1)) "a loop with another root")
          (with-redefs [root (constantly default-root)]
            (is (true? (live)))
            (reset! only-ticket "BOXP-1")
            (is (false? (live))))
          (finally (reset! loop-started-at nil) (reset! only-ticket nil)))
        (is (= [] @calls))))))

;; ---- interrupted tickets first (R15)

(deftest interrupted-tickets-start-first
  (with-env
    (setup! {"BOXP-1" {} "BOXP-2" {:last-run :interrupted} "BOXP-3" {:last-run :done}})
    (reset! loop-started-at @clock)
    (try
      (is (= #{"BOXP-2"} (look! 0)))
      (is (= #{"BOXP-2"} (look! 1.9)) "it could not start: the others wait two minutes at most")
      (is (= #{"BOXP-1" "BOXP-2" "BOXP-3"} (look! 2)))
      (reset! loop-started-at @clock)
      (setup! {"BOXP-1" {} "BOXP-3" {:last-run :done}})
      (is (= #{"BOXP-1" "BOXP-3"} (look! 2)) "none was interrupted: all at once")
      (finally (reset! loop-started-at nil))))
  (testing "the others wait until a resumed one has its reservation, two minutes at most"
    ;; BOXP-95 was started by an earlier tick and is still on its way to the reservation.
    (with-env
      (setup! {"BOXP-1" {} "BOXP-95" {:last-run :interrupted}})
      (reset! loop-started-at @clock)
      (try
        (let [resumed (promise)]
          (swap! releases conj resumed)
          (swap! in-flight-futures assoc "BOXP-95" (future @resumed)))
        (is (= #{} (look! 0.6)))
        (record-run! "BOXP-95" "20261231T000040Z-y" :running)
        (is (= #{"BOXP-1"} (look! 1.1)))
        (record-run! "BOXP-95" "20261231T000040Z-y" :interrupted)
        (is (= #{} (look! 1.9)))
        (is (= #{"BOXP-1"} (look! 2)))
        (finally (reset! loop-started-at nil)))))
  (testing "a new run is on disk only after its reservation"
    (with-env
      (setup! {"BOXP-2" {:last-run :interrupted}})
      (let [at-reservation (atom nil)]
        (with-redefs [reserve-gate-budget-run! (fn [id run-id _] (reset! at-reservation [run-id (last-run-interrupted? id)]) false)]
          (process-card-inner! (first (candidate-cards))))
        (is (string? (first @at-reservation)))
        (is (true? (second @at-reservation))))))
  (testing "a tick started by hand does not wait"
    (with-env
      (setup! {"BOXP-1" {} "BOXP-2" {:last-run :interrupted}})
      (is (= #{"BOXP-1" "BOXP-2"} (look! 0))))))

;; ---- the command line and the prompt

(deftest command-line
  (let [dir (fs/create-temp-dir)
        run (fn [& args]
              (p/shell {:continue true :out :string :err :string
                        :extra-env {"CODEX_TASK_BOARD_ROOT" (str dir) "PATH" (str (fs/path dir "bin") ":" (System/getenv "PATH"))}}
                       (str/join " " (into ["bb" "docker/codex-workspace/task-board/task_board_runner.bb"] args))))]
    (try
      (fs/create-dirs (fs/path dir "bin"))
      (spit (str (fs/path dir "pods.json")) (json/generate-string (get-in api ["restart-needed" "pods"])))
      (spit (str (fs/path dir "app.json")) (json/generate-string (get-in api ["restart-needed" "app"])))
      (spit (str (fs/path dir "bin" "kubectl")) (str "#!/bin/sh\necho \"$*\" >> " dir "/calls\ncase \"$*\" in *' pods '*) cat " dir "/pods.json;; *) cat " dir "/app.json;; esac\n"))
      (fs/set-posix-file-permissions (fs/path dir "bin" "kubectl") "rwxr-xr-x")
      (let [[bad-args asked status] (pmap #(apply run %) [["rollout-gate-open" "--by" "boxp"]
                                                          ["rollout-gate-open" "--by" "boxp" "--reason" "outage"]
                                                          ["rollout-gate-status"]])]
        (is (= 2 (:exit bad-args)))
        (is (= 0 (:exit asked)))
        (let [r (edn/read-string (slurp (str (fs/path dir "rollout-gate-urgent.edn"))))]
          (is (= ["boxp" "outage"] ((juxt :by :reason) r)))
          (is (= 3600 (- (.getEpochSecond (java.time.Instant/parse (:until r))) (.getEpochSecond (java.time.Instant/parse (:at r)))))))
        (is (= 0 (:exit status)) (:err status))
        (let [s (edn/read-string (:out status))]
          (is (= "public.ecr.aws/docker/library/busybox:1.37.0" (get-in s [:gate :image])))
          (is (= ["2026-12-31T09:03:12Z" "2026-12-31T13:03:12Z"] ((juxt :since :latest) s))))
        (is (not (str/includes? (slurp (str (fs/path dir "calls"))) "exec")) "asking and looking send nothing"))
      (finally (fs/delete-tree dir)))))

(deftest the-prompt-says-how-an-update-goes-in
  (doseq [lane? [true false]]
    (with-redefs [waiting-lane-enabled? (constantly lane?)]
      (let [[line & more] (filter #(str/includes? % "codex-workspace itself") (str/split-lines (lane-contract)))]
        (is (and line (empty? more)))
        (is (str/includes? line "rollout-gate-status"))
        (is (= lane? (str/includes? line "return waiting")) "only a board with a Waiting lane can wait")))))

(let [{:keys [fail error]} (run-tests)] (shutdown-agents) (System/exit (if (zero? (+ fail error)) 0 1)))
