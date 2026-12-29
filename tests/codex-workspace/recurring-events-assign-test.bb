#!/usr/bin/env bb
;; BOXP-1181: コハコによる担当の割り振り。期待値は vault の Projects/recurring-events/spec.md 決まり 7〜12・14 と例の表から取る。
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.edn :as edn]
         '[clojure.string :as str])

(def root (str (fs/parent (fs/parent (fs/parent (fs/absolutize *file*))))))
(def script (str (fs/path root "docker/codex-workspace/recurring-events/recurring_events.bb")))
(def failures (atom 0))
(defn check [ok msg & [detail]]
  (if ok (println "PASS" msg) (do (swap! failures inc) (println "FAIL" msg (pr-str detail)))))

(def today "2030-01-07")
(def tmp (str (fs/create-temp-dir {:prefix "recurring-assign"})))

(defn event! [v id extra]
  (spit (str (fs/path v "Infrastructure/Recurring Events/Events" (str id ".md")))
        (str "---\nid: " id "\ntitle: " id "\ndescription: d\nenabled: true\nschedule:\n  type: cron\n  value: \"0 9 * * 1\"\n"
             "time-zone: Asia/Tokyo\nlead-days: 0\npriority: medium\nproject: BOXP\nassignee: boxp\ninitial-lane: Backlog\n"
             extra "ticket-template:\n  title: \"" id " {{scheduled-date}}\"\n---\n\n## Ticket Template\n\n### Summary\n\nbody\n\n## Notes\n")))

(defn root-path [v & xs] (str (apply fs/path v "Infrastructure/Recurring Events" xs)))
(def one-old {:version 1 :created-occurrences
              {"old:2029-12-31" {:event-id "old" :scheduled-date "2029-12-31" :created-ticket "BOXP-1" :created-at "2029-12-31T00:00:00Z"}}})
(defn run [v & args]
  (apply p/sh {:continue true} "bb" script "--vault" v "--today" today args))
(defn vault! [& {:keys [migrated] :or {migrated true}}]
  (let [v (str (fs/create-temp-dir {:dir tmp}))]
    (doseq [d ["Infrastructure/Recurring Events/Events" "Tickets" "Boards"]] (fs/create-dirs (fs/path v d)))
    (spit (str (fs/path v "Boards/Task Board.md")) "# Task Board\n\n## Backlog\n\n## Ready\n\n## Done\n")
    (spit (str (fs/path v "Tickets/BOXP-1.md")) "---\nid: BOXP-1\nstatus: done\n---\n")
    (spit (root-path v "state.edn") (pr-str one-old))
    (event! v "own" "delegation: owner\n")
    (event! v "prep" "delegation: prepare\n")
    (event! v "agt" "delegation: agent\n")
    (event! v "none" "")
    (when migrated (run v "migrate-state"))
    v))
(defn key-of [id] (str id ":" today))
(defn assign [v id who] (run v "assign" "--key" (key-of id) "--assignee" who "--reason" "調査が中心のため"))
(defn board [v] (slurp (str (fs/path v "Boards/Task Board.md"))))
(defn tickets [v] (set (map fs/file-name (fs/list-dir (fs/path v "Tickets") "BOXP-*.md"))))
(defn ticket [v n] (let [f (fs/path v "Tickets" (str "BOXP-" n ".md"))] (if (fs/exists? f) (slurp (str f)) "")))
(defn lane-of [v n]
  (second (reduce (fn [[lane hit] l]
                    (cond (str/starts-with? l "## ") [(subs l 3) hit]
                          (str/includes? l (str "[[Tickets/BOXP-" n "|")) [lane (conj hit lane)]
                          :else [lane hit]))
                  [nil []] (str/split-lines (board v)))))
(defn plan [v] (let [r (run v "plan")] (assoc r :json (try (json/parse-string (:out r) true) (catch Exception _ nil)))))

;; 決まり 9・11: 起票される組
(doseq [[id who lane scope?] [["prep" "claude-opus" "Ready" true] ["agt" "claude-fable" "Ready" false]
                              ["own" "boxp" "Backlog" false] ["none" "boxp" "Backlog" false]]]
  (let [v (vault!) r (assign v id who) t (ticket v 2)]
    (check (and (zero? (:exit r)) (str/includes? (:out r) "created\tBOXP-2")) (str id "/" who " created") r)
    (check (= [lane] (lane-of v 2)) (str id "/" who " one card in " lane) (board v))
    (check (and (str/includes? t (str "\nassignee: " who "\n")) (str/includes? t (str "\nstatus: " (str/lower-case lane) "\n"))
                (str/includes? t "調査が中心のため"))
           (str id "/" who " ticket has assignee, status and reason") t)
    (check (str/includes? (board v) (str "assignee::" who)) (str id "/" who " card has assignee") (board v))
    (check (= scope? (str/includes? t "## 委任の範囲")) (str id "/" who " scope section " scope?) t)
    ;; 再実行しても 2 件目を作らない
    (let [again (assign v id who)]
      (check (and (str/includes? (:out again) "already-created") (= #{"BOXP-1.md" "BOXP-2.md"} (tickets v)) (= 1 (count (lane-of v 2))))
             (str id "/" who " second assign makes nothing") again))))

;; 決まり 9・11: 拒否される組は何も作らない
(let [v (vault!) before (board v) state (when (fs/exists? (root-path v "state.md")) (slurp (root-path v "state.md")))]
  (doseq [[id who] [["own" "claude-opus"] ["prep" "boxp"] ["prep" "someone"] ["agt" "someone"] ["agt" "boxp"] ["none" "claude-opus"]]]
    (let [r (assign v id who)]
      (check (and (not (zero? (:exit r))) (= #{"BOXP-1.md"} (tickets v)) (= before (board v)))
             (str id "/" who " refused, nothing written") r)))
  (let [r (run v "assign" "--key" "prep:2030-01-14" "--assignee" "claude-opus" "--reason" "x")]
    (check (and (not (zero? (:exit r))) (= #{"BOXP-1.md"} (tickets v))) "key that is not a candidate refused" r))
  (check (and state (= state (slurp (root-path v "state.md")))) "refusals leave state.md unchanged"))

;; 決まり 7・8: 履歴の移行と和集合
(let [v (vault! :migrated false)]
  (let [r (run v "assign" "--key" (key-of "prep") "--assignee" "claude-opus" "--reason" "x")]
    (check (and (not (zero? (:exit r))) (= #{"BOXP-1.md"} (tickets v))) "assign without state.md refused" r))
  (check (not (zero? (:exit (run v "plan")))) "plan without state.md refused")
  (let [r (run v "migrate-state") md (root-path v "state.md")
        body (when (fs/exists? md) (second (re-find #"(?s)```edn\n(.*?)\n```" (slurp md))))]
    (check (zero? (:exit r)) "migrate-state succeeds" r)
    (check (= one-old (some-> body edn/read-string)) "migrate-state copies every record" body)
    (check (= one-old (edn/read-string (slurp (root-path v "state.edn")))) "state.edn kept")
    (check (not (zero? (:exit (run v "migrate-state")))) "second migrate-state refused")))
(let [v (vault!)]
  ;; 旧経路だけが知っている key も起票済み扱い
  (spit (root-path v "state.edn") (pr-str (assoc-in one-old [:created-occurrences (key-of "prep")] {:event-id "prep" :scheduled-date today :created-ticket "BOXP-1"})))
  (let [r (assign v "prep" "claude-opus")]
    (check (and (str/includes? (:out r) "already-created") (= #{"BOXP-1.md"} (tickets v))) "key only in state.edn is already-created" r))
  ;; 旧 apply (戻したとき) も state.md を見て、state.md にだけ書く
  (assign v "agt" "claude-fable")
  (let [edn-before (slurp (root-path v "state.edn")) r (run v "apply")]
    (check (str/includes? (:out r) (str "already-created\tagt\t" (key-of "agt"))) "old apply sees state.md" r)
    (check (= edn-before (slurp (root-path v "state.edn"))) "old apply writes only state.md after migration")))
(doseq [[label text] [["broken edn" "# x\n\n```edn\n{:version 1\n```\n"] ["no block" "# x\n"]
                      ["two blocks" "```edn\n{:version 1 :created-occurrences {}}\n```\n```edn\n{:version 1 :created-occurrences {}}\n```\n"]
                      ["wrong shape" "```edn\n[]\n```\n"]]]
  (let [v (vault!)]
    (spit (root-path v "state.md") text)
    (doseq [r [(assign v "prep" "claude-opus") (run v "plan") (run v "apply")]]
      (check (and (not (zero? (:exit r))) (= #{"BOXP-1.md"} (tickets v))) (str "state.md " label ": fails, nothing created") r))))

;; 決まり 9・10: invalid と plan の中身
(let [v (vault!)]
  (event! v "bad" "delegation: anyone\n")
  (let [b (board v) {:keys [json exit]} (plan v)]
    (check (= #{["own" "owner"] ["prep" "prepare"] ["agt" "agent"] ["none" nil]}
              (set (map (juxt :event-id :delegation) (:candidates json)))) "plan lists candidates with delegation" json)
    (check (and (= 0 exit) (= [["invalid" "bad"]] (map (juxt :type :event-id) (:anomalies json)))) "unknown delegation is invalid" json)
    (check (and (= b (board v)) (= #{"BOXP-1.md"} (tickets v))) "plan writes nothing"))
  ;; created-missing
  (assign v "prep" "claude-opus")
  (check (not-any? #(= "created-missing" (:type %)) (:anomalies (:json (plan v)))) "fresh ticket with card is fine")
  (spit (str (fs/path v "Boards/Task Board.md")) "# Task Board\n\n## Backlog\n\n## Ready\n\n## Done\n")
  (check (some #(and (= "created-missing" (:type %)) (= "BOXP-2" (:ticket %))) (:anomalies (:json (plan v)))) "lost card is reported" (:json (plan v)))
  (spit (str (fs/path v "Tickets/BOXP-2.md")) (str/replace (ticket v 2) "status: ready" "status: done"))
  (check (not-any? #(= "created-missing" (:type %)) (:anomalies (:json (plan v)))) "done ticket without card is fine")
  (fs/delete (fs/path v "Tickets/BOXP-2.md"))
  (check (some #(= "created-missing" (:type %)) (:anomalies (:json (plan v)))) "lost ticket file is reported"))

;; 決まり 12: gate
(defn gate [v at] (let [r (run v "gate" "--cache" (str v "/cache") "--now" at "--cron-jobs" (str v "/jobs.json")) ls (str/split-lines (str/trim (:out r)))]
                    {:exit (:exit r) :wake (:wakeAgent (try (json/parse-string (last ls) true) (catch Exception _ nil)))
                     :json (try (json/parse-string (first ls) true) (catch Exception _ nil)) :err (:err r)}))
(def am8 "2030-01-06T23:00:00Z")
(def am10 "2030-01-07T01:00:00Z")
(def next8 "2030-01-07T23:00:00Z")
(def next10 "2030-01-08T01:00:00Z")
(def delivered {:script "recurring_events_gate.sh" :deliver "boxp_notify:cron" :last_run_at "2030-01-07T10:01:00+09:00"
                :last_status "ok" :last_run_silent false :last_delivery_error nil :last_delivery_unverified nil})
(defn record! [v & jobs] (spit (str v "/jobs.json") (json/generate-string {:jobs jobs})))
(let [v (vault!)]
  (let [g (gate v am8)] (check (and (true? (:wake g)) (false? (get-in g [:json :notify]))) "08:00 candidates wake, no notice" g))
  (check (true? (:wake (gate v am10))) "10:00 retries remaining candidates")
  (doseq [[id who] [["own" "boxp"] ["prep" "claude-opus"] ["agt" "claude-fable"] ["none" "boxp"]]] (assign v id who))
  (check (= [false false] (mapv #(:wake (gate v %)) [am8 am10])) "nothing left: LLM stays asleep")
  (event! v "bad" "delegation: anyone\n")
  (check (false? (:wake (gate v am8))) "08:00 anomaly alone stays asleep")
  (let [g (gate v am10) fp (get-in g [:json :fingerprint])]
    (check (and (true? (:wake g)) (true? (get-in g [:json :notify])) fp) "10:00 anomaly wakes" g)
    (check (true? (:wake (gate v am10))) "unacknowledged anomaly is reported again")
    (record! v delivered)
    (check (false? (:wake (gate v am10))) "delivered anomaly is not reported again")
    ;; なくなった異常が同じ内容で再発したら、また報告する
    (let [f (first (fs/glob v "**/bad.md")) text (slurp (str f))]
      (fs/delete f)
      (check (= [false nil] ((juxt :wake (comp :fingerprint :json)) (gate v am8))) "anomaly resolved: asleep")
      (spit (str f) text)
      (let [g (gate v am10)] (check (= [true fp] ((juxt :wake (comp :fingerprint :json)) g)) "same anomaly after recovery is reported again" g)))
    (event! v "bad2" "delegation: anyone\n")
    (check (true? (:wake (gate v am10))) "changed anomaly is reported"))
  (fs/delete-if-exists (root-path v "state.md"))
  (check (= [false true] (mapv #(:wake (gate v %)) [am8 am10])) "failed plan is an anomaly, not silence"))

;; 決まり 14: 配送を確かめた報告だけを報告済みにする (例の表の行)
(doseq [[label jobs again?]
        [["delivered" [delivered] false]
         ["delivered, next to the 08:00 job" [(assoc delivered :deliver "local" :last_run_at "2030-01-07T08:01:00+09:00") delivered] false]
         ["delivery failed" [(assoc delivered :last_status "delivery_failed" :last_delivery_error "x")] true]
         ["response failed" [(assoc delivered :last_status "error")] true]
         ["silent response" [(assoc delivered :last_run_silent true)] true]
         ["still queued" [(assoc delivered :last_status "delivery_queued")] true]
         ["unverified" [(assoc delivered :last_delivery_unverified ["boxp_notify:cron"])] true]
         ["run never recorded" [(assoc delivered :last_run_at "2030-01-06T10:01:00+09:00")] true]
         ["never ran" [(assoc delivered :last_run_at nil)] true]
         ["other script" [(assoc delivered :script "other.sh")] true]
         ["local job only" [(assoc delivered :deliver "local")] true]
         ["no jobs file" nil true]
         ["broken jobs file" :broken true]]
        via8? [false true]]
  (let [v (vault!)]
    (doseq [f (fs/glob v "**/Events/*.md")] (fs/delete f))
    (event! v "bad" "delegation: anyone\n")
    (let [first-run (gate v am10)
          ;; 旧指示文が配送前に呼ぶ gate-ack は成功するが、報告済みにしない
          ack (run v "gate-ack" "--cache" (str v "/cache") "--fingerprint" (str (get-in first-run [:json :fingerprint])))]
      (cond (= :broken jobs) (spit (str v "/jobs.json") "{") jobs (apply record! v jobs))
      (when via8? (check (false? (:wake (gate v next8))) (str label ": 08:00 stays asleep")))
      (let [g (gate v next10)]
        (check (and (true? (:wake first-run)) (zero? (:exit ack)) (= 0 (:exit g)) (= [again? again?] [(:wake g) (get-in g [:json :notify])]))
               (str label (when via8? " (settled at 08:00)") ": reported again " again?) g)))
    (when-not again?
      (check (false? (:wake (gate v "2030-01-09T01:00:00Z"))) (str label ": stays reported"))
      (event! v "bad2" "delegation: anyone\n")
      (check (true? (:wake (gate v "2030-01-09T01:00:00Z"))) (str label ": changed anomaly is reported")))))

(doseq [text ["{" "[]" (pr-str {:fingerprint "x" :at "not a time"})]]
  (let [v (vault!)]
    (event! v "bad" "delegation: anyone\n")
    (gate v am10)
    (record! v delivered)
    (spit (str v "/cache/pending-anomaly.edn") text)
    (let [g (gate v next10)]
      (check (and (= 0 (:exit g)) (true? (get-in g [:json :notify]))) (str "broken pending " text ": reported again") g))))

;; image に入る写しは正本と同じ
(let [copy (fs/path root "docker/hermes-agent/recurring-events/recurring_events.bb")]
  (check (and (fs/exists? copy) (= (slurp script) (slurp (str copy)))) "Hermes image copy is identical"))

(fs/delete-tree tmp)
(println (if (zero? @failures) "ALL PASS" (str @failures " FAILED")))
(System/exit (if (zero? @failures) 0 1))
