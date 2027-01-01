
(defn run-tests*! []
  (let [failures (atom [])]
    (doseq [[verdict shutdown? idle? expected]
            [["unverified" false false "agent-reported-blocked"]
             ["denied" false false "agent-reported-blocked"]
             ["match" false false "agent-process-error"]
             [nil false false "agent-process-error"]
             ["unverified" true false "agent-process-error"]
             ["unverified" false true "agent-process-error"]]]
      (let [stop (astra-stop-result verdict shutdown? idle?)
            message (:message stop)
            label (str "Astra CLI exit 2 " [verdict shutdown? idle?])]
        (if (and (= expected (blocker-category (result-marker message) (:exit stop 2) nil nil))
                 (or (nil? stop) (and (= "blocked" (result-marker message))
                                      (= "owner-decision" (wait-reason-marker message)))))
          (println "PASS:" label)
          (do (println "FAIL:" label) (swap! failures conj label)))))
    (let [dir (fs/create-temp-dir)
          transcript (str (fs/path dir "session.jsonl"))
          hook (str (fs/path (fs/parent todo-module-path) "astra_effort.bb"))
          line #(str (json/generate-string %) "\n")
          context {:turn_id "t" :model "gpt-6.3-astra" :effort "persistent"}
          event {:session_id "s" :turn_id "t" :transcript_path transcript}]
      (try
        (spit (str (fs/path dir "events.jsonl")) (line {:type "thread.started" :thread_id "s"}))
        (doseq [[label payload allow?] [["confirmed" context true]
                                        ["different session" context false]
                                        ["old turn" (assoc context :turn_id "previous") false]
                                        ["wrong model" (assoc context :model "other") false]
                                        ["missing" {} false]
                                        ["medium" (assoc context :effort "medium") false]]]
          (fs/delete-if-exists (fs/path dir "astra-denied"))
          (fs/delete-if-exists (fs/path dir "astra-confirmed"))
          (spit transcript (str (line {:type "session_meta" :payload {:id "s"}})
                                (line {:type "turn_context" :payload payload})))
          (let [input (if (= label "different session") (assoc event :session_id "child") event)
                r @(p/process ["bb" hook (str dir)] {:in (line input) :out :string :err :string})]
            (if (and (zero? (:exit r))
                     (= allow? (fs/exists? (fs/path dir "astra-confirmed")))
                     (= (not allow?) (fs/exists? (fs/path dir "astra-denied")))
                     (if allow? (str/blank? (:out r))
                         (= "deny" (get-in (json/parse-string (:out r) true) [:hookSpecificOutput :permissionDecision]))))
              (println "PASS: Astra hook" label)
              (do (println "FAIL: Astra hook" label (:err r)) (swap! failures conj label)))))
        (finally (fs/delete-tree dir))))
    ;; BOXP-1561: exercise actual Conditions parsing and approval seals.
    (let [plan (resolve 'astra-effort-plan)
          args (resolve 'worker-model-profile-args)
          fixture (fn [body kind source sealed?]
                    (let [base (str "---\nconditions_seal: -\n---\n## Conditions\n- CD-01【" kind "】" body "\n  - 由来: " source " reply_id=123\n")
                          item (first ((resolve 'task-board-todos/parse-conditions) base))
                          hash (subs ((resolve 'task-board-todos/condition-hash) item) 0 12)]
                      (if sealed? (str/replace base "conditions_seal: -" (str "conditions_seal: CD-01:" hash)) base)))
          _ @todo-module-loaded?
          valid (fixture "codex-astra effort=persistent" "承認" "owner" true)
          cases [["no request" "codex-astra" "## Summary\ncodex-astra effort=persistent\n## Conditions\n" {}]
                 ["valid" "codex-astra" valid {:requested "persistent"}]
                 ["cancelled" "codex-astra" (fixture "codex-astra effort=persistent" "取消" "owner" true) {}]
                 ["unsealed" "codex-astra" (fixture "codex-astra effort=persistent" "承認" "owner" false) :refused]
                 ["wrong source" "codex-astra" (fixture "codex-astra effort=persistent" "承認" "agent" true) :refused]
                 ["unsupported" "codex-astra" (fixture "codex-astra effort=high" "承認" "owner" true) :refused]
                 ["malformed" "codex-astra" (fixture "codex-astra effort persistent" "承認" "owner" true) :refused]
                 ["extra text" "codex-astra" (fixture "codex-astra effort=persistent extra" "承認" "owner" true) :refused]
                 ["wrong agent" "codex-astra-high" valid :refused]]]
      (doseq [[label agent ticket expected] cases]
        (let [actual (when plan (plan agent ticket))
              ok (if (= expected :refused) (string? (:refused actual)) (= expected actual))]
          (if ok (println (str "PASS: astra plan " label))
              (do (println (str "FAIL: astra plan " label " " actual)) (swap! failures conj (str "astra plan " label))))))
      (when args
        (with-redefs [env (fn [key default] (if (= key "CODEX_TASK_BOARD_MODEL") "other-model" default))]
          (let [actual (args "codex-astra" {:requested "persistent"})]
            (if (= "gpt-6.3-astra" (arg-value actual "--model"))
              (println "PASS: astra model overrides environment")
              (do (println (str "FAIL: astra model override " actual)) (swap! failures conj "astra model override"))))))
      (let [normal (codex-model-profile-args "codex-astra-high")
            unchanged (when args (args "codex-astra-high" {}))
            persistent (when args (args "codex-astra" {:requested "persistent"}))]
        (if (and (= normal unchanged) (= "gpt-6.3-astra" (arg-value persistent "--model"))
                 (= "persistent" (arg-value persistent "--effort")))
          (println "PASS: astra worker args")
          (do (println (str "FAIL: astra worker args " unchanged " " persistent)) (swap! failures conj "astra worker args")))))
    (let [now (java.time.Instant/parse "2026-11-13T00:00:00Z")
          check (fn [label ok] (if ok (println (str "PASS: " label)) (do (println (str "FAIL: " label)) (swap! failures conj label))))
          plan #(recheck-plan %1 %2 %3 %4 now)]
      (check "recheck marker offset" (= "2026-11-13T01:00:00Z" (recheck-at-marker "task_board_recheck_at: 2026-11-13T10:00:00+09:00")))
      (check "recheck marker duplicate" (nil? (recheck-at-marker "TASK_BOARD_RECHECK_AT: 2026-11-13T01:00:00Z\nTASK_BOARD_RECHECK_AT: invalid")))
      (check "recheck marker invalid" (nil? (recheck-at-marker "TASK_BOARD_RECHECK_AT: bad")))
      (check "recheck agent" (= :agent (:kind (plan nil "run" "agent-recoverable" "2026-11-13T01:00:00Z"))))
      (check "recheck fallback" (= :fallback (:kind (plan nil "run" "external-hold" nil))))
      (check "recheck owner" (some? (:note (plan nil "run" "owner-decision" "2026-11-13T01:00:00Z"))))
      (check "recheck chain" (= 2 (:chain (plan {:state :consumed :chain 1 :consumed-run-id "run"} "run" "external-hold" nil))))
      (check "recheck limit" (some? (:note (plan {:state :consumed :chain (recheck-max-chain) :consumed-run-id "run"} "run" "external-hold" nil)))))
    (let [db (atom {}) fm (atom {:status "blocked" :assignee "boxp" :board_rev "r1"})
          card (atom {:ticket-id "BOXP-1" :status "blocked" :line "assignee::boxp rev::r1"})
          locked (atom false) notes (atom [])
          check (fn [label ok] (if ok (println (str "PASS: " label)) (do (println (str "FAIL: " label)) (swap! failures conj label))))
          reset-reservation #(reset! db {"BOXP-1" {:id "rc-test" :ticket "BOXP-1" :state :pending :due % :board-rev "r1" :resume-assignee "codex"}})]
      (with-redefs [with-ticket-lock-guard (fn [_ f] (f)) with-recheck-lock (fn [f] (f)) read-rechecks (fn [] @db) write-rechecks! #(reset! db %)
                    ticket-path (constantly "ticket") lock-path (constantly "lock") board-path (constantly "board")
                    fs/exists? (fn [p] (if (= "lock" (str p)) @locked true))
                    ticket-frontmatter (fn [_] @fm) ticket-problem (constantly nil) read-lines (constantly []) parse-board-cards (fn [_] [@card])
                    move-card! (fn [& _] nil) update-frontmatter! (fn [_ values] (swap! fm merge values))
                    append-note! (fn [_ note] (swap! notes conj note)) new-rev (constantly "r2")
                    in-flight-futures (atom {})]
        (reset-reservation "2999-01-01T00:00:00Z") (sweep-rechecks!)
        (check "recheck future untouched" (= :pending (get-in @db ["BOXP-1" :state])))
        (reset-reservation "2020-01-01T00:00:00Z") (reset! locked true) (sweep-rechecks!)
        (check "recheck lock waits" (= :pending (get-in @db ["BOXP-1" :state])))
        (reset! locked false) (sweep-rechecks!)
        (check "recheck fires" (= :fired (get-in @db ["BOXP-1" :state])))
        (check "recheck consumed matching revision" (consume-recheck! "BOXP-1" "r2" "run-2"))
        (check "recheck mismatch does not consume" (not (consume-recheck! "BOXP-1" "r1" "run-3")))
        (doseq [[label new-fm new-card] [["revision" {:board_rev "changed"} {}]
                                          ["assignee" {:assignee "other"} {}]
                                          ["lane" {:status "ready"} {}]]]
          (reset! fm (merge {:status "blocked" :assignee "boxp" :board_rev "r1"} new-fm))
          (reset! card (merge {:ticket-id "BOXP-1" :status "blocked" :line "assignee::boxp rev::r1"} new-card))
          (reset-reservation "2020-01-01T00:00:00Z") (sweep-rechecks!)
          (check (str "recheck superseded " label) (= :superseded (get-in @db ["BOXP-1" :state]))))))
    (let [clears (atom 0) fired (atom true)]
      (with-redefs [consume-recheck! (fn [& _] @fired) clear-continuation-budget! (fn [_] (swap! clears inc))]
        (prepare-blocked-retry! "BOXP-1" "rev" "run")
        (when-not (zero? @clears) (swap! failures conj "reserved retry clears budget"))
        (reset! fired false)
        (prepare-blocked-retry! "BOXP-1" "rev" "run")
        (if (= 1 @clears) (println "PASS: blocked retry budget behavior") (swap! failures conj "manual retry does not clear budget"))))
    ;; BOXP-883: Waiting lane, cases from the spec (vault Projects/task-board-waiting-lane/spec.md 4).
    ;; The orders of the state machine are replayed from the Lean model
    ;; (tests/codex-workspace/task-board-wait-trace-test.bb); these are the cases outside it.
    (let [check (fn [label ok] (if ok (println (str "PASS: " label)) (do (println (str "FAIL: " label)) (swap! failures conj label))))
          t0 (java.time.Instant/parse "2026-12-01T00:00:00Z")
          clk (atom t0) events (atom [])
          hrs #(str (.plusSeconds @clk (* 3600 %)))
          fm-text (fn [id status assignee rev] (str "---\nid: " id "\nstatus: " status "\nassignee: " assignee "\nboard_rev: " rev "\n---\n\n# " id "\n\n## Notes\n\n"))
          card-line (fn [id status assignee rev] (str "- [ ] [[Tickets/" id "|" id ": t]] #ticket status::" status " assignee::" assignee " rev::" rev))
          setup! (fn [waiting-heading? cards]
                   (fs/delete-tree (str (fs/path (vault) "Tickets"))) (fs/create-dirs (fs/path (vault) "Tickets")) (fs/create-dirs (fs/path (vault) "Boards"))
                   (with-recheck-lock #(write-rechecks! {}))
                   (fs/delete-if-exists (run-epoch-path))
                   (reset! clk t0) (reset! events []) (reset! waiting-orphans {})
                   (doseq [[id status assignee rev] cards] (spit (str (ticket-path id)) (fm-text id status assignee rev)))
                   (spit (str (board-path))
                         (str/join "\n" (concat ["# Task Board" ""]
                                                (mapcat (fn [[lane status]]
                                                          (when (or waiting-heading? (not= "Waiting" lane))
                                                            (concat [(str "## " lane) ""]
                                                                    (for [[id s a r] cards :when (= s status)] (card-line id s a r)) [""])))
                                                        [["Ready" "ready"] ["In Progress" "in-progress"] ["Waiting" "waiting"] ["Blocked" "blocked"] ["Done" "done"]])))))
          card-of #(first (board-cards-of %))
          rec-of #(get (with-recheck-lock read-rechecks) %)
          refusal (fn [f] (try (f) nil (catch clojure.lang.ExceptionInfo e (when (= :wait-refused (:type (ex-data e))) (.getMessage e)))))
          notes-of #(slurp (str (ticket-path %)))
          ;; The real record-wait-event! over an outbox that fails `fail` times first.
          real-record-wait-event! record-wait-event!
          with-event-record! (fn [fail thunk]
                               (when-not @events-module-loaded? (throw (ex-info "events module not loaded" {})))
                               (with-redefs-fn {#'record-wait-event! real-record-wait-event!
                                                (resolve 'task-board-events/record-event!)
                                                (fn [{:keys [ticket-id event-id]}]
                                                  (if (pos? @fail)
                                                    (do (swap! fail dec) (throw (ex-info "outbox down" {})))
                                                    (swap! events conj [ticket-id event-id])))}
                                 thunk))]
      (with-redefs [now (fn [] @clk)
                    record-wait-event! (fn [ticket id] (swap! events conj [ticket id]))]
        (check "waiting: candidate-action never starts a Waiting card"
               (every? nil? (map #(candidate-action {:lane "Waiting" :status "waiting"} %)
                                 (concat (keys assignee->model) claude-roles ["localllm" "boxp"]))))
        (check "waiting: leaving Waiting drops the wait summary"
               (let [l (normalize-card-line "- [ ] x status::waiting wait::BOXP-2 rev::a" "ready")]
                 (and (not (str/includes? l "wait::")) (str/includes? l "status::ready"))))
        (check "waiting: the summary stays in Waiting"
               (str/includes? (normalize-card-line "- [ ] x status::waiting wait::BOXP-2" "waiting") "wait::BOXP-2"))
        ;; E9 / E10 / spec 3: conditions the runner cannot accept are refused (Blocked side).
        (setup! true [["BOXP-1" "blocked" "boxp" "r0"] ["BOXP-2" "in-progress" "boxp" "d0"] ["BOXP-3" "blocked" "boxp" "c0"]])
        (let [plan #(wait-plan (with-recheck-lock read-rechecks) "BOXP-1" % @clk)]
          (check "E9 too soon" (:error (plan {:until (str (.plusSeconds @clk 180))})))
          (check "E9 too late" (:error (plan {:until (hrs (* 24 30))})))
          (check "E9 unreadable" (:error (plan {:until "tomorrow"})))
          (check "E9 offset accepted" (= [{:kind :time :at "2026-12-01T03:00:00Z"}] (:conditions (plan {:until "2026-12-01T12:00:00+09:00"}))))
          (check "spec 3: no condition" (:error (plan {})))
          (check "spec 3: deadline without a dependency" (:error (plan {:until (hrs 1) :deadline (hrs 3)})))
          (check "spec 3: self dependency" (:error (plan {:for "BOXP-1"})))
          (check "spec 3: missing dependency" (:error (plan {:for "BOXP-99"})))
          (check "spec 3: more than 5 dependencies" (:error (plan {:for "BOXP-2,BOXP-3,BOXP-4,BOXP-5,BOXP-6,BOXP-7"})))
          (check "spec 3: default deadline is 14 days" (= (hrs (* 24 14)) (:deadline (plan {:for "BOXP-2"}))))
          (check "spec 3: deadline at least 1 hour" (:error (plan {:for "BOXP-2" :deadline (str (.plusSeconds @clk 1800))})))
          (check "spec 3: deadline after the time condition" (:error (plan {:for "BOXP-2" :until (hrs 5) :deadline (hrs 4)}))))
        (check "R7: refused without a board Waiting heading"
               (do (setup! false [["BOXP-1" "blocked" "boxp" "r0"]])
                   (some? (refusal #(wait-reserve! "BOXP-1" {:until (hrs 1) :assignee "claude-opus" :by "t"})))))
        (check "R7: refused for an In Progress ticket"
               (do (setup! true [["BOXP-1" "in-progress" "claude-opus" "r0"]])
                   (some? (refusal #(wait-reserve! "BOXP-1" {:until (hrs 1) :assignee "claude-opus" :by "t"})))))
        ;; E10: the later of two tickets waiting for each other is refused.
        (setup! true [["BOXP-1" "blocked" "boxp" "r0"] ["BOXP-2" "blocked" "boxp" "d0"]])
        (wait-reserve! "BOXP-2" {:for "BOXP-1" :assignee "claude-opus" :by "t"})
        (check "E10 cycle refused" (some? (refusal #(wait-reserve! "BOXP-1" {:for "BOXP-2" :assignee "claude-opus" :by "t"}))))
;; BOXP-996 (spec 15): a wait request a Hermes conversation wrote into the
        ;; frontmatter is applied once by the runner's own wait-reserve.
        (let [request! (fn [id kvs] (update-frontmatter! id {:wait_request (str/join ";" (for [[k v] kvs] (str k "=" v)))}))
              result-of #(task-board-kv (:wait_request_result (ticket-frontmatter %)))
              at (str @clk)]
          (setup! true [["BOXP-1" "blocked" "boxp" "r0"] ["BOXP-2" "ready" "claude-opus" "s0"] ["BOXP-3" "in-progress" "boxp" "c0"]])
          (request! "BOXP-1" [["id" "wr-1"] ["until" (hrs 2)] ["assignee" "claude-opus"] ["by" "hermes-agent"] ["reply" "x1"] ["rev" "r0"] ["at" at]])
          (request! "BOXP-2" [["id" "wr-2"] ["for" "BOXP-3"] ["assignee" "claude-sonnet"] ["by" "hermes-agent"] ["rev" "s0"] ["at" at]])
          (check "BOXP-996: a pending request on a Ready card holds it from the run candidates"
                 (wait-request-holds? (ticket-frontmatter "BOXP-2") @clk))
          (apply-wait-requests!)
          (check "BOXP-996: a Blocked (boxp) request enters Waiting with the resume assignee"
                 (let [c (card-of "BOXP-1") r (rec-of "BOXP-1")]
                   (and (= "waiting" (:status c)) (= "claude-opus" (attr-value (:line c) "assignee"))
                        (= "wr-1" (:request r)) (= [{:kind :time :at (hrs 2)}] (:conditions r)) (= :pending (:state r)))))
          (check "BOXP-996: the result names the wait record"
                 (let [res (result-of "BOXP-1")] (and (= "wr-1" (get res "id")) (= "applied" (get res "state")) (= (:id (rec-of "BOXP-1")) (get res "wait")))))
          (check "BOXP-996: a Ready dependency request enters Waiting"
                 (and (= "waiting" (:status (card-of "BOXP-2"))) (= [{:kind :ticket :id "BOXP-3"}] (:conditions (rec-of "BOXP-2")))
                      (= "applied" (get (result-of "BOXP-2") "state"))))
          (check "BOXP-996: a resolved request no longer holds the card" (not (wait-request-holds? (ticket-frontmatter "BOXP-2") @clk)))
          (check "BOXP-996: the Notes line is written once and a second tick changes nothing"
                 (let [before [(notes-of "BOXP-1") (rec-of "BOXP-1") (slurp (str (board-path)))]]
                   (apply-wait-requests!)
                   (and (= before [(notes-of "BOXP-1") (rec-of "BOXP-1") (slurp (str (board-path)))])
                        (= 1 (count (re-seq #"待機登録依頼 wr-1 を適用" (notes-of "BOXP-1")))))))
          ;; refusals: the card stays, the result says why
          (setup! true [["BOXP-1" "blocked" "boxp" "r0"] ["BOXP-2" "ready" "claude-opus" "s0"] ["BOXP-4" "blocked" "boxp" "d0"]
                        ["BOXP-5" "blocked" "claude-opus" "e0"] ["BOXP-6" "blocked" "boxp" "f0"]])
          (request! "BOXP-1" [["id" "wr-3"] ["until" (hrs 2)] ["assignee" "claude-opus"] ["by" "h"] ["rev" "old"] ["at" at]])
          (request! "BOXP-2" [["id" "wr-4"] ["until" (str (.plusSeconds @clk 180))] ["assignee" "claude-opus"] ["by" "h"] ["rev" "s0"] ["at" at]])
          (request! "BOXP-4" [["id" "wr-5"] ["until" (hrs 5)] ["assignee" "claude-opus"] ["by" "h"] ["rev" "d0"] ["at" (str (.minusSeconds @clk 7200))]])
          (request! "BOXP-5" [["id" "wr-6"] ["until" (hrs 5)] ["assignee" "claude-opus"] ["by" "h"] ["rev" "e0"] ["at" at]])
          (request! "BOXP-6" [["id" "wr-7"] ["until" (hrs 5)] ["assignee" "boxp"] ["by" "h"] ["rev" "f0"] ["at" at]])
          (let [before (slurp (str (board-path)))]
            (apply-wait-requests!)
            (check "BOXP-996: refused requests leave the board as it was" (= before (slurp (str (board-path))))))
          (check "BOXP-996: a request older than the card's revision is refused as stale" (= ["refused" "stale"] (map (result-of "BOXP-1") ["state" "reason"])))
          (check "BOXP-996: a condition wait-plan refuses is refused" (= "refused" (get (result-of "BOXP-2") "state")))
          (check "BOXP-996: a request past its TTL is refused as expired" (= ["refused" "expired"] (map (result-of "BOXP-4") ["state" "reason"])))
          (check "BOXP-996: a Blocked card of an agent is refused (R7)" (= "refused" (get (result-of "BOXP-5") "state")))
          (check "BOXP-996: an unsupported resume assignee is refused" (= "refused" (get (result-of "BOXP-6") "state")))
          (check "BOXP-996: no wait record is made for a refused request" (every? #(nil? (rec-of %)) ["BOXP-1" "BOXP-2" "BOXP-4" "BOXP-5" "BOXP-6"]))
          (check "BOXP-996: a refusal is written to Notes once"
                 (do (apply-wait-requests!) (= 1 (count (re-seq #"待機登録依頼 wr-3 を拒否" (notes-of "BOXP-1"))))))
          ;; interrupted after wait-reserve and before the result: the next tick only records it
          (setup! true [["BOXP-1" "blocked" "boxp" "r0"]])
          (request! "BOXP-1" [["id" "wr-8"] ["until" (hrs 2)] ["assignee" "claude-opus"] ["by" "h"] ["rev" "r0"] ["at" at]])
          (wait-reserve! "BOXP-1" {:until (hrs 2) :assignee "claude-opus" :by "h" :request "wr-8"})
          (let [r (rec-of "BOXP-1")]
            (apply-wait-requests!)
            (check "BOXP-996: an applied request interrupted before its result is recorded as applied, not twice"
                   (and (= r (rec-of "BOXP-1")) (= ["applied" (:id r)] (map (result-of "BOXP-1") ["state" "wait"]))
                        (= 1 (count (re-seq #"待機記録: id=" (notes-of "BOXP-1")))))))
          ;; codex review of arch#16091: a request written after the candidates were
          ;; read (before the run lock) wins over the start; the start claim and the
          ;; helper's request exclude each other under the shared ticket lock.
          (setup! true [["BOXP-2" "ready" "claude-opus" "s0"] ["BOXP-7" "ready" "claude-opus" "g0"]])
          (let [stale-card (card-of "BOXP-2")
                calls (atom [])]
            (request! "BOXP-2" [["id" "wr-10"] ["until" (hrs 2)] ["assignee" "claude-opus"] ["by" "h"] ["rev" "s0"] ["at" at]])
            (check "BOXP-996: the start claim refuses a ticket with a pending request and writes nothing"
                   (let [before (slurp (str (ticket-path "BOXP-2")))]
                     (and (= :wait-request-pending (try (claim-run-start! "BOXP-2") nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))
                          (= before (slurp (str (ticket-path "BOXP-2")))))))
            (check "BOXP-996: the start claim of a ticket without a request marks it in-progress"
                   (and (do (claim-run-start! "BOXP-7") true) (= "in-progress" (:status (ticket-frontmatter "BOXP-7")))))
            (with-redefs [resume-assignment-gate! (fn [& _] false)
                          provider-quota-hold! (fn [& _] false)
                          stagnation-review-hold! (fn [& _] false)
                          acquire-lock! (fn [& _] {:run-id "run-x"})
                          resume-assignment-check! (fn [& _] false)
                          write-assignment-run! (fn [& _] true)
                          reserve-gate-budget-run! (fn [& _] true)
                          clear-assignment-run! (fn [& _] (swap! calls conj :clear))
                          release-lock! (fn [& _] (swap! calls conj :release))
                          heartbeat! (fn [& _] (future nil))
                          lifecycle-commit-owner? (fn [& _] true)
                          run-agent! (fn [& _] (swap! calls conj :started) (throw (ex-info "started" {})))
                          log! (fn [& _] nil)]
              (try (process-card-inner! stale-card) (catch Exception e (swap! calls conj [:thrown (.getMessage e)]))))
            (check "BOXP-996: a run whose card was read before the request does not start"
                   (and (= [:clear :release] @calls) (= "ready" (:status (card-of "BOXP-2")))
                        (= "ready" (:status (ticket-frontmatter "BOXP-2")))))
            (apply-wait-requests!)
            (check "BOXP-996: the next tick applies that request"
                   (and (= "waiting" (:status (card-of "BOXP-2"))) (= "applied" (get (result-of "BOXP-2") "state")))))
          (setup! true [["BOXP-2" "ready" "claude-opus" "s0"]])
          (request! "BOXP-2" [["id" "wr-11"] ["until" (hrs 2)] ["assignee" "claude-opus"] ["by" "h"] ["rev" "s0"] ["at" (str (.minusSeconds @clk 7200))]])
          (check "BOXP-996: an expired request does not hold the start"
                 (do (claim-run-start! "BOXP-2") (= "in-progress" (:status (ticket-frontmatter "BOXP-2")))))
          ;; codex review of arch#16091 head 211e18c (spec 15「P0/P1 への対応」).
          ;; P0: an `at` that cannot be read, overflows with the TTL or lies in the
          ;; future neither throws nor holds the card, and is refused as invalid-at.
          (setup! true [["BOXP-2" "ready" "claude-opus" "s0"] ["BOXP-4" "ready" "claude-opus" "d0"]
                        ["BOXP-5" "ready" "claude-opus" "e0"] ["BOXP-6" "ready" "claude-opus" "f0"]])
          (request! "BOXP-2" [["id" "wr-12"] ["until" (hrs 2)] ["assignee" "claude-opus"] ["by" "h"] ["rev" "s0"] ["at" "+1000000000-12-31T23:59:59Z"]])
          (request! "BOXP-4" [["id" "wr-13"] ["until" (hrs 2)] ["assignee" "claude-opus"] ["by" "h"] ["rev" "d0"] ["at" (str (.plusSeconds @clk 3600))]])
          (request! "BOXP-5" [["id" "wr-14"] ["until" (hrs 2)] ["assignee" "claude-opus"] ["by" "h"] ["rev" "e0"] ["at" "yesterday"]])
          (request! "BOXP-6" [["id" "wr-15"] ["until" (hrs 2)] ["assignee" "claude-opus"] ["by" "h"] ["rev" "f0"] ["at" (str (.plusSeconds @clk 60))]])
          (check "BOXP-996: an at past the Instant range neither throws nor holds the card"
                 (false? (try (wait-request-holds? (ticket-frontmatter "BOXP-2") @clk) (catch Exception _ :thrown))))
          (check "BOXP-996: an at an hour ahead does not hold the card" (false? (wait-request-holds? (ticket-frontmatter "BOXP-4") @clk)))
          (check "BOXP-996: an unreadable at does not hold the card" (false? (wait-request-holds? (ticket-frontmatter "BOXP-5") @clk)))
          (check "BOXP-996: an at within the clock skew still holds the card" (wait-request-holds? (ticket-frontmatter "BOXP-6") @clk))
          (check "BOXP-996: the start claim does not throw for an at past the Instant range"
                 (= "in-progress" (try (claim-run-start! "BOXP-2") (:status (ticket-frontmatter "BOXP-2")) (catch Exception _ :thrown))))
          (end-run-start! "BOXP-2")
          (update-frontmatter! "BOXP-2" {:status "ready"})
          (apply-wait-requests!)
          (check "BOXP-996: requests with a bad at are refused as invalid-at"
                 (every? #(= ["refused" "invalid-at"] (map (result-of %) ["state" "reason"])) ["BOXP-2" "BOXP-4" "BOXP-5"]))
          (check "BOXP-996: a request with a bad at leaves the card in Ready"
                 (every? #(and (= "ready" (:status (card-of %))) (nil? (rec-of %))) ["BOXP-2" "BOXP-4" "BOXP-5"]))
          ;; P1 (replicas): a request made before the run started (an older run
          ;; epoch, e.g. on another replica) is refused as run-started once, and is
          ;; not applied after the run.
          (setup! true [["BOXP-3" "ready" "claude-opus" "c0"]])
          (claim-run-start! "BOXP-3") (move-card! "BOXP-3" "in-progress") (end-run-start! "BOXP-3")
          (check "BOXP-996: the start claim gives the ticket a new run epoch"
                 (let [e (:run_epoch (ticket-frontmatter "BOXP-3"))]
                   (and (str/starts-with? (str e) "re-") (= e (get (read-run-epochs) "BOXP-3")))))
          (request! "BOXP-3" [["id" "wr-16"] ["until" (hrs 2)] ["assignee" "claude-opus"] ["by" "h"] ["rev" "c0"] ["at" at]])
          (let [before (slurp (str (board-path)))]
            (apply-wait-requests!)
            (apply-wait-requests!)
            (check "BOXP-996: a request of an older run epoch is refused as run-started"
                   (and (= ["refused" "run-started"] (map (result-of "BOXP-3") ["state" "reason"]))
                        (= before (slurp (str (board-path)))) (nil? (rec-of "BOXP-3"))
                        (= 1 (count (re-seq #"待機登録依頼 wr-16 を拒否" (notes-of "BOXP-3")))))))
          ;; codex review of arch#16091 head ea0887e: the lane of a board snapshot
          ;; read before the run returned the card to Ready (same revision) never
          ;; closes a request made after that run; it carries the current epoch.
          (let [epoch (:run_epoch (ticket-frontmatter "BOXP-3"))]
            (move-card! "BOXP-3" "ready") (update-frontmatter! "BOXP-3" {:status "ready"})
            (request! "BOXP-3" [["id" "wr-17"] ["for" "BOXP-9"] ["assignee" "claude-opus"] ["by" "h"] ["rev" "c0"] ["epoch" epoch] ["at" at]])
            (spit (str (ticket-path "BOXP-9")) (fm-text "BOXP-9" "ready" "claude-opus" "z0"))
            (check "BOXP-996: a current-epoch request read with a stale In Progress lane stays pending"
                   (and (nil? (apply-wait-request! "BOXP-3" "in-progress"))
                        (= "wr-16" (get (result-of "BOXP-3") "id")) (wait-request-holds? (ticket-frontmatter "BOXP-3") @clk)))
            (apply-wait-requests!)
            (check "BOXP-996: the next tick applies the request made after the run"
                   (and (= ["wr-17" "applied"] (map (result-of "BOXP-3") ["id" "state"]))
                        (= "waiting" (:status (card-of "BOXP-3"))) (= [{:kind :ticket :id "BOXP-9"}] (:conditions (rec-of "BOXP-3"))))))
          ;; a sync that rolls the ticket back (no run_epoch) cannot revive an old
          ;; request: the runner-local epoch is compared and written back.
          (setup! true [["BOXP-3" "ready" "claude-opus" "c0"]])
          (claim-run-start! "BOXP-3") (end-run-start! "BOXP-3")
          (spit (str (ticket-path "BOXP-3")) (fm-text "BOXP-3" "ready" "claude-opus" "c0"))
          (request! "BOXP-3" [["id" "wr-18"] ["until" (hrs 2)] ["assignee" "claude-opus"] ["by" "h"] ["rev" "c0"] ["at" at]])
          (apply-wait-requests!)
          (check "BOXP-996: a ticket rolled back by a sync still refuses a request of the old epoch"
                 (and (= ["refused" "run-started"] (map (result-of "BOXP-3") ["state" "reason"])) (nil? (rec-of "BOXP-3"))
                      (= (get (read-run-epochs) "BOXP-3") (:run_epoch (ticket-frontmatter "BOXP-3")))))
          (setup! true [["BOXP-7" "ready" "claude-opus" "g0"]])
          (request! "BOXP-7" [["id" "wr-19"] ["until" (hrs 2)] ["assignee" "claude-opus"] ["by" "h"] ["rev" "g0"] ["at" at]])
          (check "BOXP-996: a refused start claim makes no run epoch"
                 (and (= :wait-request-pending (try (claim-run-start! "BOXP-7") nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))
                      (nil? (get (read-run-epochs) "BOXP-7")) (nil? (:run_epoch (ticket-frontmatter "BOXP-7")))))
          (end-run-start! "BOXP-7")
          ;; P1 (sync during the start): between the start claim and the card move the
          ;; status sync does not project the Ready card back onto the ticket.
          (setup! true [["BOXP-7" "ready" "claude-opus" "g0"]])
          (claim-run-start! "BOXP-7")
          (sync-ticket-statuses!)
          (check "BOXP-996: the status sync keeps a ticket the start has claimed in-progress"
                 (= "in-progress" (:status (ticket-frontmatter "BOXP-7"))))
          (end-run-start! "BOXP-7")
          (sync-ticket-statuses!)
          (check "BOXP-996: after the start window the sync projects the card again"
                 (= "ready" (:status (ticket-frontmatter "BOXP-7"))))
          ;; the flag off leaves requests unread
          (setup! true [["BOXP-1" "blocked" "boxp" "r0"]])
          (request! "BOXP-1" [["id" "wr-9"] ["until" (hrs 2)] ["assignee" "claude-opus"] ["by" "h"] ["rev" "r0"] ["at" at]])
          (with-redefs [wait-requests-enabled? (constantly false)]
            (apply-wait-requests!)
            (check "BOXP-996: with the flag off the request is not read"
                   (and (nil? (rec-of "BOXP-1")) (nil? (:wait_request_result (ticket-frontmatter "BOXP-1")))
                        (not (wait-request-holds? (ticket-frontmatter "BOXP-1") @clk)))))
          ;; codex review of arch#16091 head d169164 (P1): a refusal that may be a
          ;; passing observation (a finished run whose future is not yet reaped, a
          ;; sync between card and ticket) keeps the request pending; only the TTL
          ;; closes it (fail-closed default for the whole class).
          (setup! true [["BOXP-1" "ready" "claude-opus" "r0"] ["BOXP-2" "ready" "claude-opus" "s0"] ["BOXP-3" "in-progress" "boxp" "c0"]])
          (request! "BOXP-1" [["id" "wr-20"] ["for" "BOXP-3"] ["assignee" "claude-opus"] ["by" "h"] ["rev" "r0"] ["at" at]])
          (swap! in-flight-futures assoc "BOXP-1" (future :done))
          (apply-wait-requests!)
          (check "BOXP-996: a request read while a finished run is not yet reaped stays pending"
                 (and (nil? (:wait_request_result (ticket-frontmatter "BOXP-1"))) (nil? (rec-of "BOXP-1"))
                      (wait-request-holds? (ticket-frontmatter "BOXP-1") @clk)))
          (swap! in-flight-futures dissoc "BOXP-1")
          (apply-wait-requests!)
          (check "BOXP-996: the next tick after the reap applies it"
                 (and (= ["wr-20" "applied"] (map (result-of "BOXP-1") ["id" "state"])) (= "waiting" (:status (card-of "BOXP-1")))))
          (request! "BOXP-2" [["id" "wr-21"] ["until" (hrs 2)] ["assignee" "claude-opus"] ["by" "h"] ["rev" "s0"] ["at" at]])
          (update-frontmatter! "BOXP-2" {:status "blocked"})
          (apply-wait-requests!)
          (check "BOXP-996: a request read while card and ticket disagree (a sync) stays pending"
                 (and (nil? (:wait_request_result (ticket-frontmatter "BOXP-2"))) (nil? (rec-of "BOXP-2"))))
          (reset! clk (.plusSeconds @clk 7200))
          (apply-wait-requests!)
          (check "BOXP-996: a request kept pending is closed by its TTL"
                 (and (= ["refused" "expired"] (map (result-of "BOXP-2") ["state" "reason"])) (nil? (rec-of "BOXP-2"))))
          (reset! clk (.minusSeconds @clk 7200))
          ;; codex review of arch#16091 head d169164 (P0): an unreadable run-epochs
          ;; file never exits the runner; the epoch is not guessed.
          (setup! true [["BOXP-3" "ready" "claude-opus" "c0"] ["BOXP-4" "ready" "claude-opus" "d0"]])
          (claim-run-start! "BOXP-3") (end-run-start! "BOXP-3")
          (spit (str (run-epoch-path)) "{\"BOXP-3\" ")
          (let [epoch (:run_epoch (ticket-frontmatter "BOXP-3"))]
            (request! "BOXP-3" [["id" "wr-22"] ["until" (hrs 2)] ["assignee" "claude-opus"] ["by" "h"] ["rev" "c0"] ["epoch" epoch] ["at" at]])
            (check "BOXP-996: an unreadable run-epochs file reads as :unreadable" (= :unreadable (read-run-epochs)))
            (apply-wait-requests!)
            (check "BOXP-996: with an unreadable run-epochs file a request stays pending"
                   (and (nil? (:wait_request_result (ticket-frontmatter "BOXP-3"))) (nil? (rec-of "BOXP-3"))))
            (check "BOXP-996: a start claim with an unreadable run-epochs file succeeds and starts the file anew"
                   (and (nil? (try (claim-run-start! "BOXP-4") nil (catch Throwable e e)))
                        (map? (read-run-epochs)) (:reset-at (read-run-epochs))
                        (= (get (read-run-epochs) "BOXP-4") (:run_epoch (ticket-frontmatter "BOXP-4")))
                        (seq (filter #(str/includes? (str (fs/file-name %)) "run-epochs.unreadable-") (fs/list-dir (fs/parent (run-epoch-path)))))))
            (end-run-start! "BOXP-4")
            (apply-wait-requests!)
            (check "BOXP-996: a ticket that ran before the file was started anew keeps its request pending"
                   (and (nil? (current-run-epoch "BOXP-3" (ticket-frontmatter "BOXP-3")))
                        (nil? (:wait_request_result (ticket-frontmatter "BOXP-3"))) (nil? (rec-of "BOXP-3")))))
          (check "BOXP-996: a ticket never started keeps the empty epoch after the file was started anew"
                 (= "" (current-run-epoch "BOXP-9" {})))
          (fs/delete-if-exists (run-epoch-path)))
        ;; BOXP-883 S3: classification of a run's own result (spec 2 C2-C7, R10).
        (setup! true [["BOXP-1" "in-progress" "claude-opus" "r0"] ["BOXP-2" "in-progress" "boxp" "d0"]])
        (let [plan (fn [db result msg] (wait-result-plan db "BOXP-1" "run-2" result msg @clk))
              msg (fn [& ls] (str/join "\n" ls))]
          (check "S3 C3: waiting + until" (= [{:kind :time :at (hrs 1)}] (get-in (plan {} "waiting" (str "TASK_BOARD_WAIT_UNTIL: " (hrs 1))) [:wait :conditions])))
          (check "S3 C3: waiting + for gets the 14 day deadline"
                 (let [w (:wait (plan {} "waiting" "TASK_BOARD_WAIT_FOR: BOXP-2"))]
                   (and (= [{:kind :ticket :id "BOXP-2"}] (:conditions w)) (= (hrs (* 24 14)) (:deadline w)) (= :agent (:source w)))))
          (check "S3 C6: waiting without a condition" (= "wait-condition-invalid" (get-in (plan {} "waiting" "") [:block :category])))
          (check "S3 C6: a duplicated line is not guessed"
                 (= "wait-condition-invalid" (get-in (plan {} "waiting" (msg (str "TASK_BOARD_WAIT_UNTIL: " (hrs 1)) (str "TASK_BOARD_WAIT_UNTIL: " (hrs 2)))) [:block :category])))
          (check "S3 C6/E10: a cycle"
                 (= "wait-condition-invalid" (get-in (plan {"BOXP-2" {:lane :waiting :state :pending :conditions [{:kind :ticket :id "BOXP-1"}]}}
                                                           "waiting" "TASK_BOARD_WAIT_FOR: BOXP-2") [:block :category])))
          (check "S3 C4/E12: blocked + external-hold + recheck time"
                 (= :agent (get-in (plan {} "blocked" (msg "TASK_BOARD_WAIT_REASON: external-hold" (str "TASK_BOARD_RECHECK_AT: " (hrs 2)))) [:wait :source])))
          (check "S3 C4: blocked + agent-recoverable + recheck time"
                 (some? (:wait (plan {} "blocked" (msg "TASK_BOARD_WAIT_REASON: agent-recoverable" (str "TASK_BOARD_RECHECK_AT: " (hrs 2)))))))
          (check "S3 C2/E13: owner-decision wins" (nil? (plan {} "blocked" (msg "TASK_BOARD_WAIT_REASON: owner-decision" (str "TASK_BOARD_RECHECK_AT: " (hrs 2))))))
          (check "S3 C5 (review P1): external-hold without a time stays legacy Blocked"
                 (nil? (plan {} "blocked" "TASK_BOARD_WAIT_REASON: external-hold")))
          (check "S3 C7: other blocked stays legacy" (nil? (plan {} "blocked" "TASK_BOARD_WAIT_REASON: agent-recoverable")))
          (let [consumed {"BOXP-1" {:lane :waiting :state :consumed :consumed-run-id "run-2" :chain (recheck-max-chain)}}]
            (check "S3 R10: chain grows only from the run that consumed the record"
                   (and (= 2 (get-in (plan {"BOXP-1" {:state :consumed :consumed-run-id "run-2" :chain 1}} "waiting" (str "TASK_BOARD_WAIT_UNTIL: " (hrs 1))) [:wait :chain]))
                        (= 1 (get-in (plan {"BOXP-1" {:state :consumed :consumed-run-id "other" :chain 1}} "waiting" (str "TASK_BOARD_WAIT_UNTIL: " (hrs 1))) [:wait :chain]))))
            (check "S3 R10/E11: over the limit"
                   (and (= "wait-chain-limit" (get-in (plan consumed "waiting" (str "TASK_BOARD_WAIT_UNTIL: " (hrs 1))) [:block :category]))
                        (nil? (plan consumed "blocked" "TASK_BOARD_WAIT_REASON: external-hold")))))
          ;; BOXP-903 (spec 14, flag CODEX_TASK_BOARD_BLOCKED_OWNER_ONLY): expected
          ;; values come from the spec 14 table, not from the implementation.
          (check "BOXP-903: flag is off by default" (not (blocked-owner-only?)))
          ;; BOXP-903 第6段 (spec 14): the agent contract follows the flag. Expected
          ;; phrases come from the spec example, not from the implementation.
          (let [off-s3 (with-redefs [waiting-lane-enabled? (constantly true)] (str (result-marker-contract) (lane-contract)))
                on-s3 (with-redefs [waiting-lane-enabled? (constantly true) blocked-owner-only? (constantly true)]
                        (str (result-marker-contract) (lane-contract)))
                legacy (with-redefs [waiting-lane-enabled? (constantly false) blocked-owner-only? (constantly true)]
                         (result-marker-contract))]
            (check "BOXP-903 第6段: flag on says an overdue dependency returns to the agent as Ready"
                   (and (str/includes? on-s3 "hands the card back to you as Ready")
                        (not (str/includes? on-s3 "goes to the Owner instead"))))
            (check "BOXP-903 第6段: flag on reserves blocked for what only the Owner can clear"
                   (and (str/includes? on-s3 "only the Owner can act")
                        (not (str/includes? on-s3 "an external dependency,"))
                        (str/includes? on-s3 "TASK_BOARD_RESULT: waiting")
                        (str/includes? on-s3 "TASK_BOARD_WAIT_REASON: owner-decision")))
            (check "BOXP-903 第6段: flag on sends a timeless external wait to blocked external-hold (C5 24h), never a conditionless waiting"
                   (and (str/includes? on-s3 "TASK_BOARD_WAIT_REASON: external-hold and no time")
                        (str/includes? on-s3 "24-hour recheck")
                        (str/includes? on-s3 "Never return waiting without a time or ticket condition")
                        (not (str/includes? on-s3 "is waiting, not blocked: give a time if you know one"))))
            (check "BOXP-903 第6段: flag off keeps the S3 wording"
                   (and (str/includes? off-s3 "goes to the Owner instead")
                        (str/includes? off-s3 "an external dependency,")
                        (str/includes? off-s3 "the Owner or an outside person must act")
                        (not (str/includes? off-s3 "hands the card back to you as Ready"))))
            (check "BOXP-903 第6段: Waiting off keeps the legacy wording" (= legacy-result-marker-contract legacy)))
          (with-redefs [blocked-owner-only? (constantly true)]
            (let [consumed {"BOXP-1" {:lane :waiting :state :consumed :consumed-run-id "run-2" :chain (recheck-max-chain)}}]
              (check "BOXP-903 C5'/例(a): external-hold without a time waits 24h as fallback"
                     (= {:wait {:conditions [{:kind :time :at (hrs 24)}] :deadline nil :source :fallback :chain 1}}
                        (plan {} "blocked" "TASK_BOARD_WAIT_REASON: external-hold")))
              (check "BOXP-903 C5': external-hold with an out-of-range time also waits 24h"
                     (= [:fallback [{:kind :time :at (hrs 24)}]]
                        ((juxt :source :conditions) (:wait (plan {} "blocked" (msg "TASK_BOARD_WAIT_REASON: external-hold" (str "TASK_BOARD_RECHECK_AT: " (hrs (* 24 30)))))))))
              (check "BOXP-903 C5': external-hold with a valid time keeps the agent's time"
                     (= [:agent [{:kind :time :at (hrs 2)}]]
                        ((juxt :source :conditions) (:wait (plan {} "blocked" (msg "TASK_BOARD_WAIT_REASON: external-hold" (str "TASK_BOARD_RECHECK_AT: " (hrs 2))))))))
              (check "BOXP-903 C5'/例(a): the 6th consecutive fallback is wait-chain-limit"
                     (= "wait-chain-limit" (get-in (plan consumed "blocked" "TASK_BOARD_WAIT_REASON: external-hold") [:block :category])))
              (check "BOXP-903 T2: an unreadable waiting condition retries in 1h"
                     (= {:wait {:conditions [{:kind :time :at (hrs 1)}] :deadline nil :source :retry :chain 1}}
                        (plan {} "waiting" "")))
              (check "BOXP-903 T2: duplicated lines and a cycle also retry in 1h"
                     (= [:retry :retry]
                        [(get-in (plan {} "waiting" (msg (str "TASK_BOARD_WAIT_UNTIL: " (hrs 1)) (str "TASK_BOARD_WAIT_UNTIL: " (hrs 2)))) [:wait :source])
                         (get-in (plan {"BOXP-2" {:lane :waiting :state :pending :conditions [{:kind :ticket :id "BOXP-1"}]}}
                                       "waiting" "TASK_BOARD_WAIT_FOR: BOXP-2") [:wait :source])]))
              (check "BOXP-903 T2: over the limit stays wait-chain-limit"
                     (= "wait-chain-limit" (get-in (plan consumed "waiting" "") [:block :category])))
              (check "BOXP-903 据置/例(d): owner-decision and new-scope stay Blocked"
                     (every? nil? [(plan {} "blocked" "TASK_BOARD_WAIT_REASON: owner-decision")
                                   (plan {} "blocked" "TASK_BOARD_WAIT_REASON: new-scope")]))
              (check "BOXP-903 据置: agent-recoverable or no reason without a time stays Blocked"
                     (every? nil? [(plan {} "blocked" "TASK_BOARD_WAIT_REASON: agent-recoverable")
                                   (plan {} "blocked" "")]))
              (check "BOXP-903: a valid waiting result is unchanged"
                     (= :agent (get-in (plan {} "waiting" (str "TASK_BOARD_WAIT_UNTIL: " (hrs 1))) [:wait :source])))
              ;; T1/例(b): exit≠0 retries with the same assignee; a provider limit
              ;; that stopped it is never retried before its reset.
              (let [t1 (fn [db limit] (process-error-wait-plan db "BOXP-1" "run-2" limit @clk))
                    epoch (fn [h] (+ (.getEpochSecond @clk) (* 3600 h)))]
                (check "BOXP-903 T1/例(b): exit≠0 waits 1h as :retry"
                       (= {:wait {:conditions [{:kind :time :at (hrs 1)}] :deadline nil :source :retry :chain 1}}
                          (t1 {} nil)))
                (check "BOXP-903 T1: a rejected limit waits until its reset"
                       (= [{:kind :time :at (hrs 5)}] (get-in (t1 {} {:limit "five_hour" :scope :shared :resets-at (epoch 5)}) [:wait :conditions])))
                (check "BOXP-903 T1: a reset sooner than 1h (or unknown) still waits 1h"
                       (= [[{:kind :time :at (hrs 1)}] [{:kind :time :at (hrs 1)}]]
                          [(get-in (t1 {} {:limit "five_hour" :scope :shared :resets-at (epoch 0)}) [:wait :conditions])
                           (get-in (t1 {} {:limit "unknown" :scope :unknown}) [:wait :conditions])]))
                (check "BOXP-903 T1: a reset beyond 14 days stays legacy Blocked"
                       (nil? (t1 {} {:limit "seven_day" :scope :shared :resets-at (epoch (* 24 15))})))
                (check "BOXP-903 T1: the 6th consecutive failure is wait-chain-limit"
                       (= "wait-chain-limit" (get-in (t1 consumed nil) [:block :category])))
                (check "BOXP-903 T1: the chain grows only from the run that consumed the record"
                       (= [2 1] [(get-in (t1 {"BOXP-1" {:state :consumed :consumed-run-id "run-2" :chain 1}} nil) [:wait :chain])
                                 (get-in (t1 {"BOXP-1" {:state :consumed :consumed-run-id "other" :chain 1}} nil) [:wait :chain])])))))
          (check "BOXP-903 T1: flag off keeps exit≠0 on the legacy Blocked path"
                 (nil? (process-error-wait-plan {} "BOXP-1" "run-2" nil @clk))))
        ;; S3 R1: an entry interrupted after the write-ahead is finished by the
        ;; sweep only once the run's lock is gone, and never starts a run meanwhile.
        (setup! true [["BOXP-1" "in-progress" "claude-opus" "r0"]])
        (let [lock (lock-path "BOXP-1")]
          (fs/create-dirs (fs/parent lock)) (spit (str lock) "{}")
          (try (with-redefs [wait-fire-checkpoint! (fn [k] (when (= k :run-entry-write-ahead) (throw (ex-info "crash" {}))))]
                 (enter-wait-from-run! "BOXP-1" "run-1" "claude-opus" {:conditions [{:kind :time :at (hrs 1)}] :source :agent :chain 1}))
               (catch Exception _ nil))
          (check "S3 R1 interrupted: card left In Progress, record written ahead"
                 (and (= "in-progress" (:status (card-of "BOXP-1"))) (:reserve (rec-of "BOXP-1"))))
          (check "S3 R1 interrupted: not a run candidate" (not-any? #(= "BOXP-1" (:ticket-id %)) (candidate-cards)))
          (sweep-waits!)
          (check "S3 R1 interrupted: the sweep waits for the run's lock" (= "in-progress" (:status (card-of "BOXP-1"))))
          (fs/delete-if-exists lock)
          (sweep-waits!)
          (check "S3 R1 interrupted: finished to Waiting after the lock is gone"
                 (and (= "waiting" (:status (card-of "BOXP-1")) (:status (ticket-frontmatter "BOXP-1")))
                      (= "claude-opus" (attr-value (:line (card-of "BOXP-1")) "assignee"))
                      (= :pending (:state (rec-of "BOXP-1"))) (nil? (:reserve (rec-of "BOXP-1")))))
          (check "S3 R1: no notification" (empty? @events)))
        ;; S3: a failed entry leaves no valid record behind.
        (setup! true [["BOXP-1" "in-progress" "claude-opus" "r0"]])
        (try (with-redefs [wait-fire-checkpoint! (fn [k] (when (= k :reserve-card) (throw (ex-info "crash" {}))))]
               (enter-wait-from-run! "BOXP-1" "run-1" "claude-opus" {:conditions [{:kind :time :at (hrs 1)}] :source :agent :chain 1}))
             (catch Exception _ (abandon-wait-entry! "BOXP-1" "run-1")))
        (check "S3: abandoned entry is superseded" (= :superseded (:state (rec-of "BOXP-1"))))
        ;; BOXP-883 S4 (spec 12): waiting-migrate / --revert, examples (a)-(g).
        (let [legacy (fn [id kind due rev] {:id (str "rc-" id) :ticket id :kind kind :due due :chain 2
                                            :resume-assignee "claude-opus" :board-rev rev :run-id "run-1"
                                            :created-at "2026-11-30T00:00:00Z" :state :pending})
              seed! (fn [recs] (with-recheck-lock #(write-rechecks! (into {} (map (juxt :ticket identity)) recs))))
              snapshot (fn [] [(slurp (str (board-path))) (with-recheck-lock read-rechecks) (mapv #(when (fs/exists? (ticket-path %)) (slurp (str (ticket-path %)))) ["BOXP-1" "BOXP-2" "BOXP-3" "BOXP-4"])])]
          (setup! true [["BOXP-1" "blocked" "boxp" "r0"] ["BOXP-2" "blocked" "boxp" "r2"] ["BOXP-3" "blocked" "boxp" "other"] ["BOXP-4" "blocked" "boxp" "r4"]])
          (seed! [(legacy "BOXP-1" :agent (hrs 2) "r0") (legacy "BOXP-2" :fallback (hrs 20) "r2")
                  (legacy "BOXP-3" :agent (hrs 2) "r3") (legacy "BOXP-4" :agent (hrs 2) "r4")])
          (let [lock (lock-path "BOXP-4")] (fs/create-dirs (fs/parent lock)) (spit (str lock) "{}"))
          (let [before (snapshot) dry (waiting-migrate! {})]
            (check "S4 (a) dry-run lists the target and writes nothing"
                   (and (= ["BOXP-1"] (:migrate dry)) (not (:apply? dry)) (= before (snapshot))))
            (check "S4 (b)(c)(d) skipped with reasons"
                   (= {"BOXP-2" "fallback" "BOXP-3" "revision" "BOXP-4" "running"}
                      (into {} (map (juxt :ticket :reason)) (:skip dry))))
            (let [applied (waiting-migrate! {:apply? true}) r (rec-of "BOXP-1") c (card-of "BOXP-1") fm (ticket-frontmatter "BOXP-1")]
              (check "S4 A8 apply moves the same set as the dry-run" (= (:migrate dry) (:migrate applied)))
              (check "S4 (a) Waiting with the resume assignee, same id, time condition = old due"
                     (and (= "waiting" (:status c) (:status fm)) (= "claude-opus" (attr-value (:line c) "assignee") (:assignee fm))
                          (= "rc-BOXP-1" (:id r) (:wait_id fm)) (= :pending (:state r)) (wait-record? r) (= :migrated (:source r))
                          (= [{:kind :time :at (hrs 2)}] (:conditions r)) (nil? (:reserve r)) (= 2 (:chain r))
                          (= (:board-rev r) (card-rev c) (:board_rev fm)) (not= "r0" (:board-rev r))
                          (= "migrated" (:recheck_state fm))
                          (str/includes? (notes-of "BOXP-1") "[BOXP-883 移行]")))
              (check "S4 (a) untouched tickets stay as they were"
                     (and (= :pending (:state (rec-of "BOXP-2"))) (nil? (:lane (rec-of "BOXP-2"))) (= "blocked" (:status (card-of "BOXP-2")))
                          (= "blocked" (:status (card-of "BOXP-3"))) (= "blocked" (:status (card-of "BOXP-4")))))
              (check "S4 (a) no event, wait-audit clean" (and (empty? @events) (empty? (wait-audit))))
              (check "S4 (a) the log keeps before and after"
                     (str/includes? (slurp (str (fs/path (root) "metrics" "waiting-migrate.log"))) "rc-BOXP-1")))
            (check "S4 (e) a second apply changes nothing" (let [s (snapshot)] (and (empty? (:migrate (waiting-migrate! {:apply? true}))) (= s (snapshot)))))
            (reset! clk (.plusSeconds t0 (* 3 3600)))
            (sweep-waits!)
            (check "S4 (a) the old due resumes it once" (and (= :fired (:state (rec-of "BOXP-1"))) (= "ready" (:status (card-of "BOXP-1"))) (empty? @events))))
          (fs/delete-if-exists (lock-path "BOXP-4"))
          ;; --ticket / --limit: small batches.
          (setup! true [["BOXP-1" "blocked" "boxp" "r0"] ["BOXP-2" "blocked" "boxp" "r2"]])
          (seed! [(legacy "BOXP-1" :agent (hrs 2) "r0") (legacy "BOXP-2" :agent (hrs 2) "r2")])
          (check "S4 --ticket narrows" (= ["BOXP-2"] (:migrate (waiting-migrate! {:tickets #{"BOXP-2"}}))))
          (check "S4 --limit narrows" (= 1 (count (:migrate (waiting-migrate! {:limit 1})))))
          ;; An apply interrupted after the write-ahead is finished by the sweep.
          (try (with-redefs [wait-fire-checkpoint! (fn [k] (when (= k :migrate-write-ahead) (throw (ex-info "crash" {}))))]
                 (waiting-migrate! {:apply? true :tickets #{"BOXP-1"}}))
               (catch Exception _ nil))
          (check "S4 interrupted: not a run candidate" (not-any? #(= "BOXP-1" (:ticket-id %)) (candidate-cards)))
          (sweep-waits!)
          (check "S4 interrupted: the sweep finishes the move to Waiting"
                 (and (= "waiting" (:status (card-of "BOXP-1")) (:status (ticket-frontmatter "BOXP-1")))
                      (= :pending (:state (rec-of "BOXP-1"))) (nil? (:reserve (rec-of "BOXP-1")))))
          ;; (f) revert of a migrated record; (g) a ticket condition goes to the Owner.
          (setup! true [["BOXP-1" "blocked" "boxp" "r0"] ["BOXP-2" "blocked" "boxp" "r2"] ["BOXP-3" "in-progress" "codex" "c0"]])
          (seed! [(legacy "BOXP-1" :agent (hrs 2) "r0")])
          (waiting-migrate! {:apply? true})
          (wait-reserve! "BOXP-2" {:for "BOXP-3" :assignee "claude-opus" :by "t"})
          (let [before (snapshot) dry (waiting-migrate! {:revert? true})]
            (check "S4 revert dry-run writes nothing" (and (= ["BOXP-1"] (:revert dry)) (= ["BOXP-2"] (:owner dry)) (= before (snapshot))))
            (let [out (waiting-migrate! {:revert? true :apply? true}) r1 (rec-of "BOXP-1") c1 (card-of "BOXP-1") fm1 (ticket-frontmatter "BOXP-1")]
              (check "S4 (f) back to Blocked boxp and a legacy pending record, same id and due"
                     (and (= ["BOXP-1"] (:revert out)) (= "blocked" (:status c1) (:status fm1)) (= "boxp" (attr-value (:line c1) "assignee") (:assignee fm1))
                          (= "rc-BOXP-1" (:id r1)) (not (wait-record? r1)) (= :pending (:state r1)) (= :agent (:kind r1)) (= (hrs 2) (:due r1))
                          (= (:board-rev r1) (card-rev c1) (:board_rev fm1)) (= "pending" (:recheck_state fm1))))
              (check "S4 (g) a ticket condition goes to the Owner"
                     (and (= ["BOXP-2"] (:owner out)) (= "blocked" (:status (card-of "BOXP-2")) (:status (ticket-frontmatter "BOXP-2")))
                          (= :superseded (:state (rec-of "BOXP-2"))) (str/includes? (notes-of "BOXP-2") "[BOXP-883 切戻し]")))
              (check "S4 (j) only the Owner-bound revert notifies, once; nothing left in Waiting"
                     (and (= 1 (count @events)) (= "BOXP-2" (ffirst @events)) (empty? (wait-audit))
                          (str/includes? (notes-of "BOXP-2") "category=wait-reverted")))
              (waiting-migrate! {:revert? true :apply? true})
              (check "S4 (j) a second revert does not notify again" (= 1 (count @events)))
              (reset! clk (.plusSeconds t0 (* 3 3600)))
              (sweep-rechecks!)
              (check "S4 (f) the legacy rule resumes it" (and (= :fired (:state (rec-of "BOXP-1"))) (= "claude-opus" (:assignee (ticket-frontmatter "BOXP-1")))))))
          ;; An interrupted revert is finished by running it again.
          (setup! true [["BOXP-1" "blocked" "boxp" "r0"]])
          (seed! [(legacy "BOXP-1" :agent (hrs 2) "r0")])
          (waiting-migrate! {:apply? true})
          (try (with-redefs [wait-fire-checkpoint! (fn [k] (when (= k :revert-card) (throw (ex-info "crash" {}))))]
                 (waiting-migrate! {:revert? true :apply? true}))
               (catch Exception _ nil))
          (sweep-waits!)
          (waiting-migrate! {:revert? true :apply? true})
          (let [r (rec-of "BOXP-1") c (card-of "BOXP-1") fm (ticket-frontmatter "BOXP-1")]
            (check "S4 interrupted revert: a second run finishes it"
                   (and (= "blocked" (:status c) (:status fm)) (= "boxp" (:assignee fm)) (not (wait-record? r)) (= :pending (:state r))
                        (nil? (:revert r)) (= (:board-rev r) (card-rev c) (:board_rev fm)))))
          ;; (h) interrupted right after the write-ahead, old due passed: the sweep
          ;; neither fires nor starts a run; it finishes the revert (review P1).
          (let [crash-after-revert-write (fn [real] (fn [db] (real db) (when (get-in db ["BOXP-1" :revert]) (throw (ex-info "crash" {})))))]
            (setup! true [["BOXP-1" "blocked" "boxp" "r0"]])
            (seed! [(legacy "BOXP-1" :agent (hrs 2) "r0")])
            (waiting-migrate! {:apply? true})
            (try (with-redefs [write-rechecks! (crash-after-revert-write write-rechecks!)]
                   (waiting-migrate! {:revert? true :apply? true}))
                 (catch Exception _ nil))
            (reset! clk (.plusSeconds t0 (* 3 3600)))
            (check "S4 (h) a half-reverted ticket is not a run candidate" (not-any? #(= "BOXP-1" (:ticket-id %)) (candidate-cards)))
            (sweep-waits!)
            (let [r (rec-of "BOXP-1") c (card-of "BOXP-1") fm (ticket-frontmatter "BOXP-1")]
              (check "S4 (h) the sweep finishes the revert instead of firing"
                     (and (= "blocked" (:status c) (:status fm)) (= "boxp" (attr-value (:line c) "assignee") (:assignee fm))
                          (not (wait-record? r)) (= :pending (:state r)) (= (str (.plusSeconds t0 7200)) (:due r)) (nil? (:revert r))
                          (= (:board-rev r) (card-rev c) (:board_rev fm)) (empty? @events))))
            ;; (i) the Owner moved the card after the write-ahead: no legacy record over it.
            (setup! true [["BOXP-1" "blocked" "boxp" "r0"]])
            (seed! [(legacy "BOXP-1" :agent (hrs 2) "r0")])
            (waiting-migrate! {:apply? true})
            (try (with-redefs [write-rechecks! (crash-after-revert-write write-rechecks!)]
                   (waiting-migrate! {:revert? true :apply? true}))
                 (catch Exception _ nil))
            (move-card! "BOXP-1" "in-progress" "claude-opus" "owner-rev")
            (waiting-migrate! {:revert? true :apply? true})
            (let [r (rec-of "BOXP-1")]
              (check "S4 (i) no legacy record over a card the Owner moved"
                     (and (wait-record? r) (= :superseded (:state r)) (nil? (:revert r))
                          (= "in-progress" (:status (card-of "BOXP-1"))))))))
        ;; E14 + R1 shape: a dependency already Done fires on the next sweep; card, frontmatter and Notes.
        (setup! true [["BOXP-1" "blocked" "boxp" "r0"] ["BOXP-2" "done" "boxp" "d0"]])
        (let [r (wait-reserve! "BOXP-1" {:for "BOXP-2" :assignee "claude-opus" :by "t"})
              c (card-of "BOXP-1") fm (ticket-frontmatter "BOXP-1")]
          (check "R1: Waiting card with assignee, rev and summary"
                 (and (= "waiting" (:status c)) (= "claude-opus" (attr-value (:line c) "assignee"))
                      (= (:board-rev r) (card-rev c)) (= "BOXP-2" (attr-value (:line c) "wait"))))
          (check "R1: frontmatter" (and (= "waiting" (:status fm)) (= (:id r) (:wait_id fm)) (= "pending" (:wait_state fm))))
          (check "R1: no notification on entering Waiting" (empty? @events))
          (sweep-waits!)
          (check "E14 fires on the next sweep" (and (= "ready" (:status (card-of "BOXP-1"))) (= :fired (:state (rec-of "BOXP-1")))
                                                    (not (str/includes? (:line (card-of "BOXP-1")) "wait::"))))
          (check "R3: no notification on resuming" (empty? @events))
          (sweep-waits!)
          (check "R3: a fired record does not move the card again" (= "ready" (:status (card-of "BOXP-1")))))
        ;; E6: interrupted between the card and the frontmatter; the next sweep finishes, once.
        (setup! true [["BOXP-1" "blocked" "boxp" "r0"]])
        (wait-reserve! "BOXP-1" {:until (hrs 1) :assignee "claude-opus" :by "t"})
        (reset! clk (.plusSeconds t0 (* 3 3600)))
        (with-redefs [update-frontmatter! (fn [& _] (throw (ex-info "crash" {})))]
          (sweep-waits!))
        (check "E6 interrupted: card moved, record firing" (and (= "ready" (:status (card-of "BOXP-1"))) (= :firing (:state (rec-of "BOXP-1")))
                                                                (= "waiting" (:status (ticket-frontmatter "BOXP-1")))))
        (sweep-waits!)
        (let [r (rec-of "BOXP-1") fm (ticket-frontmatter "BOXP-1")]
          (check "E6 resumed: both sides at the fired revision" (and (= :fired (:state r)) (= "ready" (:status fm))
                                                                    (= (:fired-rev r) (:board_rev fm) (card-rev (card-of "BOXP-1")))))
          (check "E15: lateness recorded" (str/includes? (notes-of "BOXP-1") "超過=120分"))
          (check "R3.4: start consumes once" (and (consume-recheck! "BOXP-1" (:fired-rev r) "run-1")
                                                  (not (consume-recheck! "BOXP-1" (:fired-rev r) "run-2"))))
          (check "R3.4: consumed records the run" (= "run-1" (:consumed-run-id (rec-of "BOXP-1")))))
        ;; R9: the dependency's ticket file disappears -> Blocked at once, notified once.
        (setup! true [["BOXP-1" "blocked" "boxp" "r0"] ["BOXP-2" "in-progress" "boxp" "d0"]])
        (let [r (wait-reserve! "BOXP-1" {:for "BOXP-2" :assignee "claude-opus" :by "t"})]
          (fs/delete (ticket-path "BOXP-2"))
          (sweep-waits!) (sweep-waits!)
          (check "R9: missing dependency goes to Blocked/boxp" (and (= "blocked" (:status (card-of "BOXP-1"))) (= "boxp" (attr-value (:line (card-of "BOXP-1")) "assignee"))
                                                                   (= :expired (:state (rec-of "BOXP-1")))))
          (check "R9: one notification with the record id" (= [["BOXP-1" (str "BOXP-1-wait-" (:id r) "-blocked")]] @events))
          (check "N2: Notes carry the category for Kohako" (str/includes? (notes-of "BOXP-1") "category=wait-dependency-missing"))
          (check "N3: the event id fits the notify plugin pattern" (re-matches #".*-(review|blocked|done)" (second (first @events)))))
        ;; E3/R4 in the files: overdue dependency, no run, Notes once.
        (setup! true [["BOXP-1" "blocked" "boxp" "r0"] ["BOXP-2" "in-progress" "boxp" "d0"]])
        (wait-reserve! "BOXP-1" {:for "BOXP-2" :deadline (hrs 2) :assignee "claude-opus" :by "t"})
        (reset! clk (.plusSeconds t0 (* 3 3600)))
        (sweep-waits!) (sweep-waits!)
        (check "E3: deadline -> Blocked, one note, one event, no run dir"
               (and (= "blocked" (:status (card-of "BOXP-1"))) (= 1 (count @events))
                    (= 1 (count (re-seq #"category=wait-deadline-exceeded" (notes-of "BOXP-1"))))
                    (not (fs/exists? (fs/path (root) "runs" "BOXP-1")))))
        ;; BOXP-903 R4'/R9' (spec 14, flag on): expected values from the spec table and
        ;; example (c): Ready with the resume assignee, no event, Notes once with the category.
        (with-redefs [blocked-owner-only? (constantly true)]
          (doseq [[label prep! category] [["R4' deadline" #(reset! clk (.plusSeconds t0 (* 3 3600))) "wait-deadline-exceeded"]
                                          ["R9' missing dependency" #(fs/delete (ticket-path "BOXP-2")) "wait-dependency-missing"]]]
            (setup! true [["BOXP-1" "blocked" "boxp" "r0"] ["BOXP-2" "in-progress" "boxp" "d0"]])
            (reset! events []) (reset! clk t0)
            (wait-reserve! "BOXP-1" {:for "BOXP-2" :deadline (hrs 2) :assignee "claude-opus" :by "t"})
            (prep!)
            (sweep-waits!) (sweep-waits!)
            (let [r (rec-of "BOXP-1") c (card-of "BOXP-1") fm (ticket-frontmatter "BOXP-1")]
              (check (str "BOXP-903 " label ": Ready with the resume assignee at the fired revision")
                     (and (= "ready" (:status c) (:status fm)) (= "claude-opus" (attr-value (:line c) "assignee") (:assignee fm))
                          (= :fired (:state r)) (= (:fired-rev r) (card-rev c) (:board_rev fm)) (= category (get-in r [:late :category]))))
              (check (str "BOXP-903 " label ": no Owner event, one note with the category")
                     (and (empty? @events)
                          (= 1 (count (re-seq (re-pattern (str "category=" category)) (notes-of "BOXP-1"))))))
              (check (str "BOXP-903 " label ": the resumed run consumes it once")
                     (and (consume-recheck! "BOXP-1" (:fired-rev r) "run-1") (not (consume-recheck! "BOXP-1" (:fired-rev r) "run-2"))))))
          ;; Interrupted after the write-ahead: the next sweep finishes the same hand-back
          ;; (still :late, never handed to the Owner), even if the dependency finished meanwhile.
          (setup! true [["BOXP-1" "blocked" "boxp" "r0"] ["BOXP-2" "in-progress" "boxp" "d0"]])
          (reset! events []) (reset! clk t0)
          (wait-reserve! "BOXP-1" {:for "BOXP-2" :deadline (hrs 2) :assignee "claude-opus" :by "t"})
          (reset! clk (.plusSeconds t0 (* 3 3600)))
          (with-redefs [wait-fire-checkpoint! #(when (= :write-ahead %) (throw (ex-info "crash" {})))] (sweep-waits!))
          (check "BOXP-903 R4' interrupted: the record is firing with :late"
                 (and (= :firing (:state (rec-of "BOXP-1"))) (some? (:late (rec-of "BOXP-1")))))
          (move-card! "BOXP-2" "done" "boxp" "d1")
          (update-frontmatter! "BOXP-2" {:status "done" :board_rev "d1"})
          (sweep-waits!) (sweep-waits!)
          (let [r (rec-of "BOXP-1") c (card-of "BOXP-1")]
            (check "BOXP-903 R4' resumed: Ready/claude-opus once, note says 期限超過, no event"
                   (and (= :fired (:state r)) (= "ready" (:status c)) (= (:fired-rev r) (card-rev c))
                        (= 1 (count (re-seq #"期限超過:" (notes-of "BOXP-1")))) (empty? @events)))))
        ;; BOXP-903 R8' (spec 14 表「R8 記録なし Waiting」, flag on): expected values from the
        ;; spec: an agent-assigned Waiting card without a record goes to Ready with that
        ;; assignee after the settle time (no Owner event, one note); a boxp card stays R8.
        (with-redefs [blocked-owner-only? (constantly true)]
          (doseq [[label assignee crash] [["agent" "claude-opus" nil] ["agent interrupted at the card" "codex" :card]
                                          ["agent interrupted at the note" "claude-fable" :note]]]
            (setup! true [["BOXP-3" "waiting" assignee "c0"]])
            (let [fail (atom 1) orig-move move-card! orig-note append-note-once!
                  once (fn [kind f] (fn [& a] (if (and (= crash kind) (pos? @fail)) (do (swap! fail dec) (throw (ex-info "crash" {}))) (apply f a))))]
              (sweep-waits!)
              (check (str "BOXP-903 R8' " label ": still Waiting within the settle time")
                     (= "waiting" (:status (card-of "BOXP-3"))))
              (reset! clk (.plusSeconds t0 (inc (wait-orphan-settle-seconds))))
              (with-redefs [move-card! (once :card orig-move) append-note-once! (once :note orig-note)]
                (try (sweep-waits!) (catch Exception _ nil)))
              (sweep-waits!) (sweep-waits!)
              (let [c (card-of "BOXP-3") fm (ticket-frontmatter "BOXP-3")]
                (check (str "BOXP-903 R8' " label ": Ready with the same assignee at one revision")
                       (and (= "ready" (:status c) (:status fm)) (= assignee (attr-value (:line c) "assignee") (:assignee fm))
                            (= (card-rev c) (:board_rev fm)) (not= "c0" (card-rev c))))
                (check (str "BOXP-903 R8' " label ": no Owner event, one note with the category")
                       (and (empty? @events)
                            (= 1 (count (re-seq #"category=waiting-without-record" (notes-of "BOXP-3")))))))))
          (setup! true [["BOXP-3" "waiting" "boxp" "c0"]])
          (sweep-waits!) (reset! clk (.plusSeconds t0 (inc (wait-orphan-settle-seconds)))) (sweep-waits!)
          (check "BOXP-903 R8' boxp card: Blocked/boxp with one event as before"
                 (and (= "blocked" (:status (card-of "BOXP-3"))) (= 1 (count @events)))))
        (setup! true [["BOXP-3" "waiting" "claude-opus" "c0"]])
        (sweep-waits!) (reset! clk (.plusSeconds t0 (inc (wait-orphan-settle-seconds)))) (sweep-waits!)
        (check "BOXP-903 R8' flag off: an agent card still goes to Blocked/boxp"
               (and (= "blocked" (:status (card-of "BOXP-3"))) (= "boxp" (attr-value (:line (card-of "BOXP-3")) "assignee"))))
        ;; BOXP-903 R6' (spec 14 改訂案 R6' examples, settle = R8's 10 minutes): the sync
        ;; puts only the board line back on its line from before the reservation (the
        ;; 2026-12-02 01:17 case: frontmatter still Waiting). Expected values from the spec.
        (let [rollback! (fn [] (move-card! "BOXP-1" "blocked" "boxp" "r0"))
              restore! (fn [r] (move-card! "BOXP-1" "waiting" "claude-opus" (:board-rev r) {"wait" (wait-summary r)}))
              mins #(reset! clk (.plusSeconds t0 (* 60 %)))]
          (with-redefs [blocked-owner-only? (constantly true)]
            (setup! true [["BOXP-1" "blocked" "boxp" "r0"]])
            (let [r (wait-reserve! "BOXP-1" {:until (hrs 1) :assignee "claude-opus" :by "t"})]
              (check "BOXP-903 R6': the record keeps the lines before the reservation"
                     (and (= ["blocked" "boxp" "r0"] (get-in (rec-of "BOXP-1") [:from :card]) (get-in (rec-of "BOXP-1") [:from :fm]))
                          (nil? (:reserve (rec-of "BOXP-1")))))
              (rollback!) (mins 2) (sweep-waits!) (mins 7) (sweep-waits!)
              (check "BOXP-903 R6' 例: board back on the old line within the settle time keeps the record pending, no event"
                     (and (= :pending (:state (rec-of "BOXP-1"))) (some? (:rollback-seen-at (rec-of "BOXP-1")))
                          (= "blocked" (:status (card-of "BOXP-1"))) (= "waiting" (:status (ticket-frontmatter "BOXP-1")))
                          (empty? @events) (not (str/includes? (notes-of "BOXP-1") "により取消")) (not (str/includes? (notes-of "BOXP-1") "settle を超えた"))))
              (restore! r) (mins 9) (sweep-waits!)
              (check "BOXP-903 R6' 例: back on the Waiting line, the watch is dropped and the record still points at the card"
                     (and (= :pending (:state (rec-of "BOXP-1"))) (nil? (:rollback-seen-at (rec-of "BOXP-1")))
                          (wait-armed? (rec-of "BOXP-1") (card-of "BOXP-1") (ticket-frontmatter "BOXP-1"))))
              (mins 61) (sweep-waits!)
              (check "BOXP-903 R6' 例: the time condition still resumes it once, no event"
                     (and (= :fired (:state (rec-of "BOXP-1"))) (= "ready" (:status (card-of "BOXP-1")))
                          (= "claude-opus" (:assignee (ticket-frontmatter "BOXP-1"))) (empty? @events))))
            ;; Stays on the old line past the settle time: superseded as before, the card is left as it is.
            (setup! true [["BOXP-1" "blocked" "boxp" "r0"]])
            (wait-reserve! "BOXP-1" {:until (hrs 1) :assignee "claude-opus" :by "t"})
            (rollback!) (mins 1) (sweep-waits!) (mins 6) (sweep-waits!)
            (check "BOXP-903 R6': 6 minutes on the old line is still inside the settle time"
                   (= :pending (:state (rec-of "BOXP-1"))))
            (mins 12) (sweep-waits!)
            (check "BOXP-903 R6' 例: 11 minutes on the old line supersedes the record, card untouched, no event"
                   (and (= :superseded (:state (rec-of "BOXP-1"))) (= "blocked" (:status (card-of "BOXP-1")))
                        (= "r0" (card-rev (card-of "BOXP-1"))) (empty? @events)
                        (str/includes? (notes-of "BOXP-1") "登録前の行へ戻ったまま settle を超えた")))
            ;; An Owner/helper move (a new revision) is not a rollback: superseded at once.
            (setup! true [["BOXP-1" "blocked" "boxp" "r0"]])
            (wait-reserve! "BOXP-1" {:until (hrs 1) :assignee "claude-opus" :by "t"})
            (move-card! "BOXP-1" "ready" "claude-opus" "owner-rev")
            (update-frontmatter! "BOXP-1" {:status "ready" :board_rev "owner-rev"})
            (mins 1) (sweep-waits!)
            (check "BOXP-903 R6' 例: a move to a new revision supersedes at once"
                   (= :superseded (:state (rec-of "BOXP-1"))))
            ;; Review P1: a record made before `:from` was kept (BOXP-883/745/628/888,
            ;; re-made 2026-12-02 02:35) is protected too. A side back on a line whose
            ;; revision was made before the record's own counts as back.
            (let [legacy! (fn [] (write-rechecks! (update (read-rechecks) "BOXP-1" dissoc :from)))
                  older (fn [r] (str (Long/toString (- (.toEpochMilli (rev-instant (:board-rev r))) 3600000) 36) "-ab12"))]
              (setup! true [["BOXP-1" "blocked" "boxp" "r0"]])
              (let [r (wait-reserve! "BOXP-1" {:until (hrs 1) :assignee "claude-opus" :by "t"})]
                (legacy!)
                (move-card! "BOXP-1" "blocked" "boxp" (older r))
                (mins 1) (sweep-waits!) (mins 7) (sweep-waits!)
                (check "BOXP-903 R6' legacy 例: no :from, board back on an older revision stays pending within the settle time"
                       (and (nil? (:from (rec-of "BOXP-1"))) (= :pending (:state (rec-of "BOXP-1")))
                            (some? (:rollback-seen-at (rec-of "BOXP-1"))) (empty? @events)))
                (restore! r) (mins 9) (sweep-waits!)
                (check "BOXP-903 R6' legacy 例: back on the Waiting line drops the watch, still armed"
                       (and (= :pending (:state (rec-of "BOXP-1"))) (nil? (:rollback-seen-at (rec-of "BOXP-1")))
                            (wait-armed? (rec-of "BOXP-1") (card-of "BOXP-1") (ticket-frontmatter "BOXP-1"))))
                (move-card! "BOXP-1" "blocked" "boxp" (older r))
                (mins 10) (sweep-waits!) (mins 21) (sweep-waits!)
                (check "BOXP-903 R6' legacy 例: 11 minutes on the older revision supersedes the record"
                       (= :superseded (:state (rec-of "BOXP-1"))))))
            (setup! true [["BOXP-1" "blocked" "boxp" "r0"]])
            (wait-reserve! "BOXP-1" {:until (hrs 1) :assignee "claude-opus" :by "t"})
            (write-rechecks! (update (read-rechecks) "BOXP-1" dissoc :from))
            (move-card! "BOXP-1" "ready" "claude-opus" (str (Long/toString (+ (System/currentTimeMillis) 1000) 36) "-cd34"))
            (mins 1) (sweep-waits!)
            (check "BOXP-903 R6' legacy 例: no :from, a move to a newer revision supersedes at once"
                   (= :superseded (:state (rec-of "BOXP-1"))))
            (setup! true [["BOXP-1" "blocked" "boxp" "r0"]])
            (wait-reserve! "BOXP-1" {:until (hrs 1) :assignee "claude-opus" :by "t"})
            (write-rechecks! (update (read-rechecks) "BOXP-1" dissoc :from))
            (move-card! "BOXP-1" "ready" "claude-opus" "owner-rev")
            (mins 1) (sweep-waits!)
            (check "BOXP-903 R6' legacy 例: no :from, a revision that is not a board revision is not a rollback"
                   (= :superseded (:state (rec-of "BOXP-1"))))
            ;; Review P1 (2nd): a card reserved from Ready with an agent assignee that the
            ;; sync puts back on that Ready line (card and frontmatter) is not a run
            ;; candidate during the settle time: the wait condition has not held yet.
            (setup! true [["BOXP-1" "ready" "claude-opus" "r0"]])
            (let [r (wait-reserve! "BOXP-1" {:until (hrs 1) :assignee "claude-opus" :by "t"})
                  ready-back! (fn [] (move-card! "BOXP-1" "ready" "claude-opus" "r0")
                                (update-frontmatter! "BOXP-1" {:status "ready" :assignee "claude-opus" :board_rev "r0"}))
                  candidate? #(boolean (some (fn [c] (= "BOXP-1" (:ticket-id c))) (candidate-cards)))]
              (ready-back!) (mins 1)
              (check "BOXP-903 R6' Ready 例: rolled back to the Ready line, not a candidate before any sweep"
                     (not (candidate?)))
              (sweep-waits!) (mins 7) (sweep-waits!)
              (check "BOXP-903 R6' Ready 例: still not a candidate inside the settle time, record pending"
                     (and (not (candidate?)) (= :pending (:state (rec-of "BOXP-1"))) (empty? @events)))
              (restore! r) (update-frontmatter! "BOXP-1" {:status "waiting" :assignee "claude-opus" :board_rev (:board-rev r)})
              (mins 8) (sweep-waits!)
              (check "BOXP-903 R6' Ready 例: back on the Waiting line, still armed and not a candidate"
                     (and (not (candidate?)) (nil? (:rollback-seen-at (rec-of "BOXP-1")))
                          (wait-armed? (rec-of "BOXP-1") (card-of "BOXP-1") (ticket-frontmatter "BOXP-1"))))
              (ready-back!) (mins 9) (sweep-waits!) (mins 20) (sweep-waits!)
              (check "BOXP-903 R6' Ready 例: past the settle time the record is superseded and the Ready card is a candidate as before"
                     (and (= :superseded (:state (rec-of "BOXP-1"))) (candidate?))))
            (check "BOXP-903 R6' rev-instant reads new-rev and rejects others"
                   (and (= (java.time.Instant/parse "2026-12-02T02:35:33.066Z") (rev-instant "mx5ik6ru-bd0d"))
                        (nil? (rev-instant "r0")) (nil? (rev-instant "owner-rev")) (nil? (rev-instant nil)))))
          ;; Flag off: unchanged, the first sweep supersedes a rollback.
          (setup! true [["BOXP-1" "blocked" "boxp" "r0"]])
          (wait-reserve! "BOXP-1" {:until (hrs 1) :assignee "claude-opus" :by "t"})
          (rollback!) (mins 1) (sweep-waits!)
          (check "BOXP-903 R6' flag off: the first sweep supersedes as before"
                 (and (= :superseded (:state (rec-of "BOXP-1"))) (nil? (:rollback-seen-at (rec-of "BOXP-1"))))))
        (reset! clk t0)
        ;; BOXP-1273 R6'' (spec 16, examples 1-7): a board that does not show the card is
        ;; not an Owner move. Expected values from the spec; settle = R8's 10 minutes.
        (doseq [flag [true false]]
          (let [label (str "BOXP-1273 R6'' " (if flag "flag on" "flag off") " 例")
                mins #(reset! clk (.plusSeconds t0 (* 60 %)))
                board #(slurp (str (board-path)))
                board! #(spit (str (board-path)) %)
                drop-card! (fn [id] (board! (str/join "\n" (remove #(str/includes? % (str "[[Tickets/" id "|")) (str/split-lines (board))))))
                state #(:state (rec-of %))
                lane #(:status (card-of %))
                reserve! #(wait-reserve! % {:until (hrs 1) :assignee "claude-opus" :by "t"})
                one! (fn [] (setup! true [["BOXP-1" "blocked" "boxp" "r0"]]) (reserve! "BOXP-1"))]
            (with-redefs [blocked-owner-only? (constantly flag)]
              ;; 1: the 2026-12-15 case, a board with `## Ready` only.
              (setup! true [["BOXP-1" "blocked" "boxp" "r0"] ["BOXP-2" "blocked" "boxp" "s0"]])
              (reserve! "BOXP-1") (reserve! "BOXP-2")
              (let [full (board)]
                (board! "# Task Board\n\n## Ready\n") (mins 1) (sweep-waits!)
                (check (str label "1: a board without the lane headings leaves every record as it was")
                       (and (= [:pending :pending] (map state ["BOXP-1" "BOXP-2"]))
                            (every? #(nil? (some (rec-of %) [:card-lost-at :rollback-seen-at])) ["BOXP-1" "BOXP-2"])))
                (board! full) (mins 2) (sweep-waits!) (mins 17) (sweep-waits!)
                (check (str label "1: 15 minutes after the board is back both still wait")
                       (and (= [:pending :pending] (map state ["BOXP-1" "BOXP-2"])) (= ["waiting" "waiting"] (map lane ["BOXP-1" "BOXP-2"]))
                            (empty? @events)))
                (mins 61) (sweep-waits!)
                (check (str label "1: both resume once at their time")
                       (and (= [:fired :fired] (map state ["BOXP-1" "BOXP-2"])) (= ["ready" "ready"] (map lane ["BOXP-1" "BOXP-2"])) (empty? @events))))
              ;; 1, one heading only: the Waiting cards are read under the lane above it.
              (one!)
              (let [full (board)]
                (board! (str/replace full "## Waiting\n" "")) (mins 1) (sweep-waits!) (mins 15) (sweep-waits!)
                (check (str label "1: only the Waiting heading missing, the record is not superseded") (= :pending (state "BOXP-1")))
                (board! full) (sweep-waits!)
                (check (str label "1: and still points at its card") (wait-armed? (rec-of "BOXP-1") (card-of "BOXP-1") (ticket-frontmatter "BOXP-1"))))
              ;; A Waiting card without a record is not looked at on such a board either (R8).
              (setup! true [["BOXP-3" "waiting" "claude-opus" "c0"]])
              (sweep-waits!) (mins 11)
              (let [full (board)]
                (board! (str/replace full "## Done" "")) (sweep-waits!)
                (check (str label "1: no orphan is moved on a board without a heading") (= "waiting" (lane "BOXP-3")))
                (board! full) (sweep-waits!)
                (check (str label "1: the orphan leaves Waiting once the headings are back") (= (if flag "ready" "blocked") (lane "BOXP-3"))))
              ;; 2: every heading, no card, the ticket still Waiting.
              (one!)
              (let [full (board)]
                (drop-card! "BOXP-1") (mins 1) (sweep-waits!) (mins 6) (sweep-waits!)
                (check (str label "2: no Notes line within the settle time") (not (str/includes? (notes-of "BOXP-1") "を保持:")))
                (mins 16) (sweep-waits!) (mins 61) (sweep-waits!) (mins 70) (sweep-waits!)
                (check (str label "2: no card, ticket Waiting: kept past the settle time and its time condition, not fired")
                       (and (= :pending (state "BOXP-1")) (= "waiting" (:status (ticket-frontmatter "BOXP-1"))) (empty? @events)))
                (check (str label "2: one Notes line") (= 1 (count (re-seq #"を保持:" (notes-of "BOXP-1")))))
                (board! full) (mins 71) (sweep-waits!) (sweep-waits!)
                (check (str label "2: the card is back: resumed once")
                       (and (= :fired (state "BOXP-1")) (= "ready" (lane "BOXP-1")) (nil? (:card-lost-at (rec-of "BOXP-1")))
                            (= 1 (count (re-seq #"条件成立:" (notes-of "BOXP-1")))) (empty? @events))))
              ;; 3: the same card twice.
              (one!)
              (let [full (board) line (:line (card-of "BOXP-1"))]
                (board! (str/replace full line (str line "\n" line))) (mins 1) (sweep-waits!) (mins 62) (sweep-waits!)
                (check (str label "3: a duplicated card keeps the record and does not fire")
                       (and (= :pending (state "BOXP-1")) (= 2 (count (board-cards-of "BOXP-1")))))
                (board! full) (mins 63) (sweep-waits!)
                (check (str label "3: one card again: resumed") (and (= :fired (state "BOXP-1")) (= "ready" (lane "BOXP-1")))))
              ;; 4: neither the card nor the ticket points at the record.
              (one!)
              (drop-card! "BOXP-1") (update-frontmatter! "BOXP-1" {:status "blocked" :assignee "boxp" :board_rev "other"})
              (mins 1) (sweep-waits!) (mins 6) (sweep-waits!)
              (check (str label "4: no card and another ticket line: pending after 5 minutes") (= :pending (state "BOXP-1")))
              (mins 12) (sweep-waits!)
              (check (str label "4: superseded after 11 minutes, no event") (and (= :superseded (state "BOXP-1")) (empty? @events)))
              ;; 5: the ticket file only.
              (one!)
              (let [text (notes-of "BOXP-1")]
                (fs/delete (ticket-path "BOXP-1")) (mins 1) (sweep-waits!) (mins 6) (sweep-waits!)
                (spit (str (ticket-path "BOXP-1")) text) (sweep-waits!)
                (check (str label "5: the ticket file back after 5 minutes: pending, watch dropped")
                       (and (= :pending (state "BOXP-1")) (nil? (:rollback-seen-at (rec-of "BOXP-1")))))
                (fs/delete (ticket-path "BOXP-1")) (mins 7) (sweep-waits!) (mins 18) (sweep-waits!)
                (check (str label "5: no ticket file for 11 minutes: superseded") (= :superseded (state "BOXP-1"))))
              ;; 7: an Owner/helper move is still superseded at once, also when the ticket file is gone.
              (one!)
              (let [newer (str (Long/toString (+ (System/currentTimeMillis) 60000) 36) "-cd34")]
                (move-card! "BOXP-1" "ready" "claude-opus" newer) (update-frontmatter! "BOXP-1" {:status "ready" :board_rev newer})
                (mins 1) (sweep-waits!)
                (check (str label "7: a new revision supersedes at once") (= :superseded (state "BOXP-1")))
                (one!) (move-card! "BOXP-1" "ready" "claude-opus" newer) (fs/delete (ticket-path "BOXP-1"))
                (mins 1) (sweep-waits!)
                (check (str label "7: a new revision without the ticket file supersedes at once") (= :superseded (state "BOXP-1")))))))
        ;; 6 (R6' extended, flag on): the board line back on a line older than the one before the reservation.
        (with-redefs [blocked-owner-only? (constantly true)]
          (setup! true [["BOXP-1" "blocked" "boxp" "r0"]])
          (let [r (wait-reserve! "BOXP-1" {:until (hrs 1) :assignee "claude-opus" :by "t"})
                older (str (Long/toString (- (.toEpochMilli (rev-instant (:board-rev r))) 3600000) 36) "-353e")
                full (slurp (str (board-path)))]
            (move-card! "BOXP-1" "ready" "claude-opus" older)
            (reset! clk (.plusSeconds t0 60)) (sweep-waits!) (reset! clk (.plusSeconds t0 360)) (sweep-waits!)
            (check "BOXP-1273 R6'' 例6: a line older than the one before the reservation is a rollback, not a candidate"
                   (and (:from (rec-of "BOXP-1")) (= :pending (:state (rec-of "BOXP-1"))) (not-any? #(= "BOXP-1" (:ticket-id %)) (candidate-cards))))
            (spit (str (board-path)) full) (reset! clk (.plusSeconds t0 420)) (sweep-waits!)
            (check "BOXP-1273 R6'' 例6: back within the settle time, still armed"
                   (wait-armed? (rec-of "BOXP-1") (card-of "BOXP-1") (ticket-frontmatter "BOXP-1")))
            (move-card! "BOXP-1" "ready" "claude-opus" older)
            (reset! clk (.plusSeconds t0 480)) (sweep-waits!) (reset! clk (.plusSeconds t0 1140)) (sweep-waits!)
            (check "BOXP-1273 R6'' 例6: 11 minutes on the older line supersedes" (= :superseded (:state (rec-of "BOXP-1")))))
          (setup! true [["BOXP-1" "blocked" "boxp" "r0"]])
          (let [r (wait-reserve! "BOXP-1" {:until (hrs 1) :assignee "claude-opus" :by "t"})
                older (str (Long/toString (- (.toEpochMilli (rev-instant (:board-rev r))) 3600000) 36) "-353e")]
            (move-card! "BOXP-1" "in-progress" "claude-opus" older)
            (reset! clk (.plusSeconds t0 60)) (sweep-waits!)
            (check "BOXP-1273 R6'' 例8: a run started from the older line is not a rollback: superseded at once"
                   (= :superseded (:state (rec-of "BOXP-1"))))))
        (reset! clk t0)
        ;; R4/R9 interrupted (review P1): the hand-over to the Owner is resumed by the
        ;; next sweep wherever it stopped; one Blocked move, one note, one event.
        (doseq [[label crash] [["after the write-ahead" #(when (= :blocked-write-ahead %) (throw (ex-info "crash" {})))]
                               ["after both lanes, before Notes/event" #(when (= :blocked-lane %) (throw (ex-info "crash" {})))]
                               ["between the card and the frontmatter" :fm]]]
          (setup! true [["BOXP-1" "blocked" "boxp" "r0"] ["BOXP-2" "in-progress" "boxp" "d0"]])
          (reset! events [])
          (reset! clk t0)
          (wait-reserve! "BOXP-1" {:for "BOXP-2" :deadline (hrs 2) :assignee "claude-opus" :by "t"})
          (reset! clk (.plusSeconds t0 (* 3 3600)))
          (if (= :fm crash)
            (let [orig update-frontmatter!]
              (with-redefs [update-frontmatter! (fn [t u] (if (= "blocked" (:status u)) (throw (ex-info "crash" {})) (orig t u)))]
                (sweep-waits!)))
            (with-redefs [wait-fire-checkpoint! crash] (sweep-waits!)))
          (check (str "R4 interrupted " label ": the record stays valid with the hand-over")
                 (and (= :pending (:state (rec-of "BOXP-1"))) (some? (:blocking (rec-of "BOXP-1")))))
          ;; The dependency finishing meanwhile does not turn the decided hand-over into a run.
          (move-card! "BOXP-2" "done" "boxp" "d1")
          (update-frontmatter! "BOXP-2" {:status "done" :board_rev "d1"})
          (sweep-waits!) (sweep-waits!)
          (let [r (rec-of "BOXP-1") c (card-of "BOXP-1") fm (ticket-frontmatter "BOXP-1")]
            (check (str "R4 resumed " label ": Blocked/boxp at the write-ahead revision, record expired")
                   (and (= :expired (:state r)) (= "blocked" (:status c) (:status fm))
                        (= "boxp" (attr-value (:line c) "assignee") (:assignee fm))
                        (= (get-in r [:blocking :rev]) (card-rev c) (:board_rev fm))))
            (check (str "R4 resumed " label ": one note with the category and one event")
                   (and (= 1 (count (re-seq #"category=wait-deadline-exceeded" (notes-of "BOXP-1"))))
                        (= [["BOXP-1" (str "BOXP-1-wait-" (:id r) "-blocked")]] @events)))))
        ;; Review P1 (2nd): a failed event record is not swallowed; the hand-over stays
        ;; valid and the next sweep records the event, once.
        (setup! true [["BOXP-1" "blocked" "boxp" "r0"] ["BOXP-2" "in-progress" "boxp" "d0"]])
        (wait-reserve! "BOXP-1" {:for "BOXP-2" :deadline (hrs 2) :assignee "claude-opus" :by "t"})
        (reset! clk (.plusSeconds t0 (* 3 3600)))
        (let [fail (atom 1)]
          (with-event-record! fail #(sweep-waits!))
          (check "P1 event failure: the record keeps the hand-over (not expired)"
                 (and (= :pending (:state (rec-of "BOXP-1"))) (some? (:blocking (rec-of "BOXP-1"))) (empty? @events)))
          (with-event-record! fail #(do (sweep-waits!) (sweep-waits!)))
          (check "P1 event failure: the next sweep records one event and expires the record"
                 (and (= :expired (:state (rec-of "BOXP-1"))) (= 1 (count (distinct @events))))))
        ;; Review P1 (2nd): a Waiting card without a record, interrupted anywhere in its
        ;; move to Blocked, is found again (the card is written last) and finished once.
        (doseq [[label crash] [["at the frontmatter" :fm] ["at the event" :event] ["at the card" :card]]]
          (setup! true [["BOXP-3" "waiting" "claude-opus" "c0"]])
          (let [fail (atom 1)
                orig-fm update-frontmatter! orig-move move-card!
                once (fn [kind f] (fn [& a] (if (and (= crash kind) (pos? @fail)) (do (swap! fail dec) (throw (ex-info "crash" {}))) (apply f a))))]
            (sweep-waits!)
            (reset! clk (.plusSeconds t0 (inc (wait-orphan-settle-seconds))))
            (with-redefs [update-frontmatter! (once :fm orig-fm) move-card! (once :card orig-move)]
              (with-event-record! (if (= :event crash) fail (atom 0)) #(sweep-waits!)))
            (with-event-record! (atom 0) #(do (sweep-waits!) (sweep-waits!)))
            (let [c (card-of "BOXP-3") fm (ticket-frontmatter "BOXP-3")]
              (check (str "P1 orphan interrupted " label ": card and ticket Blocked/boxp at one revision")
                     (and (= "blocked" (:status c) (:status fm)) (= "boxp" (attr-value (:line c) "assignee") (:assignee fm))
                          (= (card-rev c) (:board_rev fm))))
              (check (str "P1 orphan interrupted " label ": one note and one event id")
                     (and (= 1 (count (re-seq #"category=waiting-without-record" (notes-of "BOXP-3"))))
                          (= 1 (count (distinct @events))))))))
        ;; Review P1 (2nd): wait-reserve interrupted after saving the record is finished by
        ;; the sweep (not superseded) and the reserved conditions still resume the card.
        (doseq [[label crash] [["at the card" :card] ["at the frontmatter" :fm]]]
          (setup! true [["BOXP-1" "blocked" "boxp" "r0"]])
          (let [orig-fm update-frontmatter! orig-move move-card!]
            (try (with-redefs [update-frontmatter! (fn [t u] (if (and (= :fm crash) (= "waiting" (:status u))) (throw (ex-info "crash" {})) (orig-fm t u)))
                               move-card! (fn [t st & a] (if (and (= :card crash) (= "waiting" st)) (throw (ex-info "crash" {})) (apply orig-move t st a)))]
                   (wait-reserve! "BOXP-1" {:until (hrs 1) :assignee "claude-opus" :by "t"}))
                 (catch Exception _ nil)))
          (sweep-waits!)
          (let [r (rec-of "BOXP-1") c (card-of "BOXP-1") fm (ticket-frontmatter "BOXP-1")]
            (check (str "P1 reserve interrupted " label ": the sweep finishes the move to Waiting")
                   (and (= :pending (:state r)) (= "waiting" (:status c) (:status fm))
                        (= "claude-opus" (attr-value (:line c) "assignee") (:assignee fm))
                        (= (:board-rev r) (card-rev c) (:board_rev fm)) (= (:id r) (:wait_id fm))
                        (= 1 (count (re-seq (re-pattern (str "待機記録: id=" (:id r))) (notes-of "BOXP-1")))))))
          (reset! clk (.plusSeconds t0 (* 2 3600)))
          (sweep-waits!)
          (check (str "P1 reserve interrupted " label ": the reserved time condition still resumes the card")
                 (and (= :fired (:state (rec-of "BOXP-1"))) (= "ready" (:status (card-of "BOXP-1"))) (empty? @events))))
        ;; review P1 (7th): a Ready card whose wait-reserve was interrupted after the
        ;; record was saved (and whose sweep fails to move it too) is not a run candidate
        ;; until the move to Waiting is finished; the reserved conditions still decide.
        (doseq [[label crash] [["at the card" :card] ["at the frontmatter" :fm]]]
          (setup! true [["BOXP-1" "ready" "claude-opus" "r0"]])
          (check (str "P1 reserve from Ready interrupted " label ": a candidate before the reserve")
                 (some #(= "BOXP-1" (:ticket-id %)) (candidate-cards)))
          (let [orig-fm update-frontmatter! orig-move move-card!
                fail! (fn [] (with-redefs [update-frontmatter! (fn [t u] (if (and (= :fm crash) (= "waiting" (:status u))) (throw (ex-info "crash" {})) (orig-fm t u)))
                                           move-card! (fn [t st & a] (if (and (= :card crash) (= "waiting" st)) (throw (ex-info "crash" {})) (apply orig-move t st a)))]
                               (try (wait-reserve! "BOXP-1" {:until (hrs 1) :assignee "claude-opus" :by "t"}) (catch Exception _ nil))
                               (try (sweep-waits!) (catch Exception _ nil))))]
            (fail!))
          (check (str "P1 reserve from Ready interrupted " label ": the record keeps the write-ahead")
                 (and (= :pending (:state (rec-of "BOXP-1"))) (some? (:reserve (rec-of "BOXP-1")))))
          (check (str "P1 reserve from Ready interrupted " label ": not a run candidate while the reserve is unfinished")
                 (not-any? #(= "BOXP-1" (:ticket-id %)) (candidate-cards)))
          (sweep-waits!)
          (check (str "P1 reserve from Ready interrupted " label ": the sweep finishes it to Waiting, still not a candidate")
                 (and (= "waiting" (:status (card-of "BOXP-1")) (:status (ticket-frontmatter "BOXP-1")))
                      (nil? (:reserve (rec-of "BOXP-1")))
                      (not-any? #(= "BOXP-1" (:ticket-id %)) (candidate-cards))))
          (reset! clk (.plusSeconds t0 (* 2 3600)))
          (sweep-waits!)
          (check (str "P1 reserve from Ready interrupted " label ": the reserved time condition resumes it once")
                 (and (= :fired (:state (rec-of "BOXP-1"))) (= "ready" (:status (card-of "BOXP-1")))
                      (some #(= "BOXP-1" (:ticket-id %)) (candidate-cards)) (empty? @events))))
        ;; R6 inside one sweep: a helper move (which does not take the ticket guard)
        ;; landing between the write-ahead and the card write is not overwritten.
        (setup! true [["BOXP-1" "blocked" "boxp" "r0"]])
        (wait-reserve! "BOXP-1" {:until (hrs 1) :assignee "claude-opus" :by "t"})
        (reset! clk (.plusSeconds t0 (* 2 3600)))
        (with-redefs [wait-fire-checkpoint! (fn [stage] (when (= :write-ahead stage)
                                                          (move-card! "BOXP-1" "blocked" "boxp" "owner-rev")
                                                          (update-frontmatter! "BOXP-1" {:status "blocked" :assignee "boxp" :board_rev "owner-rev"})))]
          (sweep-waits!))
        (check "R6: a helper move during the sweep is kept" (and (= "blocked" (:status (card-of "BOXP-1"))) (= "owner-rev" (card-rev (card-of "BOXP-1")))
                                                                (= "owner-rev" (:board_rev (ticket-frontmatter "BOXP-1")))))
        (sweep-waits!)
        (check "R6: the record is then superseded, no event" (and (= :superseded (:state (rec-of "BOXP-1"))) (= "blocked" (:status (card-of "BOXP-1"))) (empty? @events)))
        ;; wait-cancel and wait-audit.
        (setup! true [["BOXP-1" "blocked" "boxp" "r0"] ["BOXP-3" "waiting" "boxp" "c0"]])
        (wait-reserve! "BOXP-1" {:until (hrs 2) :assignee "claude-opus" :by "t"})
        (check "W0 audit: a Waiting card without a record is listed, a reserved one is not"
               (= [{:ticket "BOXP-3" :problem :waiting-without-record}] (wait-audit)))
        (wait-cancel! "BOXP-1" "t" "blocked")
        (check "wait-cancel: Blocked/boxp, record cancelled, no event"
               (and (= "blocked" (:status (card-of "BOXP-1"))) (= :cancelled (:state (rec-of "BOXP-1"))) (empty? @events)))
        (check "wait-cancel refuses without a valid record" (some? (refusal #(wait-cancel! "BOXP-1" "t" "blocked"))))
        ;; wait-cancel interrupted (review P1): the destination is written ahead on the
        ;; still-valid record, so the next sweep finishes the cancel with --to ready even
        ;; after the time condition and the orphan settle time have passed.
        (doseq [[label crash] [["after the write-ahead" #(when (= :cancel-write-ahead %) (throw (ex-info "crash" {})))]
                               ["after the card" #(when (= :cancel-card %) (throw (ex-info "crash" {})))]
                               ["between the card and the frontmatter" :fm]]]
          (setup! true [["BOXP-1" "blocked" "boxp" "r0"]])
          (wait-reserve! "BOXP-1" {:until (hrs 1) :assignee "claude-opus" :by "t"})
          (if (= :fm crash)
            (let [orig update-frontmatter!]
              (with-redefs [update-frontmatter! (fn [t u] (if (= "ready" (:status u)) (throw (ex-info "crash" {})) (orig t u)))]
                (refusal #(try (wait-cancel! "BOXP-1" "t" "ready") (catch clojure.lang.ExceptionInfo e (if (= "crash" (.getMessage e)) nil (throw e)))))))
            (with-redefs [wait-fire-checkpoint! crash]
              (try (wait-cancel! "BOXP-1" "t" "ready") (catch clojure.lang.ExceptionInfo _ nil))))
          (check (str "wait-cancel interrupted " label ": the record stays valid with the cancel")
                 (and (= :pending (:state (rec-of "BOXP-1"))) (= "ready" (get-in (rec-of "BOXP-1") [:cancel :status]))))
          (check (str "wait-cancel interrupted " label ": a second cancel is refused")
                 (some? (refusal #(wait-cancel! "BOXP-1" "t" "blocked"))))
          (reset! clk (.plusSeconds t0 (* 3 3600)))
          (sweep-waits!) (reset! clk (.plusSeconds t0 (* 4 3600))) (sweep-waits!) (sweep-waits!)
          (let [r (rec-of "BOXP-1") c (card-of "BOXP-1") fm (ticket-frontmatter "BOXP-1")]
            (check (str "wait-cancel resumed " label ": Ready/claude-opus at the write-ahead revision, record cancelled")
                   (and (= :cancelled (:state r)) (= "ready" (:status c) (:status fm))
                        (= "claude-opus" (attr-value (:line c) "assignee") (:assignee fm))
                        (= (get-in r [:cancel :rev]) (card-rev c) (:board_rev fm))
                        (= "cancelled" (:wait_state fm))))
            (check (str "wait-cancel resumed " label ": one note, no event, not fired")
                   (and (= 1 (count (re-seq #"を t が取消" (notes-of "BOXP-1"))))
                        (not (str/includes? (notes-of "BOXP-1") "条件成立"))
                        (not (str/includes? (notes-of "BOXP-1") "waiting-without-record"))
                        (empty? @events)))))
        ;; review P1 (5th): a cancel of a record whose hand-back was interrupted (:firing)
        ;; and that is itself interrupted is finished as a cancel by the next sweep, never
        ;; as the hand-back (the record is not :pending there).
        (doseq [[label fire-stop cancel-stop expect-lane]
                [["firing before the card, after the cancel write-ahead" :write-ahead :cancel-write-ahead "blocked"]
                 ["firing before the card, after the cancel card" :write-ahead :cancel-card "blocked"]
                 ["firing after the card, after the cancel write-ahead" :lane :cancel-write-ahead "blocked"]
                 ["firing after the card, after the cancel card" :lane :cancel-card "blocked"]
                 ["firing after the card, cancel not interrupted" :lane nil "blocked"]]]
          (setup! true [["BOXP-1" "blocked" "boxp" "r0"]])
          (wait-reserve! "BOXP-1" {:until (hrs 1) :assignee "claude-opus" :by "t"})
          (reset! clk (.plusSeconds t0 (* 2 3600)))
          (with-redefs [wait-fire-checkpoint! #(when (= fire-stop %) (throw (ex-info "crash" {})))]
            (sweep-waits!))
          (let [fired-rev (:fired-rev (rec-of "BOXP-1"))]
            (with-redefs [wait-fire-checkpoint! #(when (= cancel-stop %) (throw (ex-info "crash" {})))]
              (try (wait-cancel! "BOXP-1" "t" "blocked") (catch clojure.lang.ExceptionInfo _ nil)))
            ;; review P1 (6th): until the sweep finishes the cancel, the card the
            ;; hand-back put in Ready is not a candidate (no run starts on it).
            (when (= [:lane :cancel-write-ahead] [fire-stop cancel-stop])
              (check "wait-cancel written ahead over a fired Ready card: not a run candidate before the sweep"
                     (and (= "ready" (:status (card-of "BOXP-1")))
                          (not-any? #(= "BOXP-1" (:ticket-id %)) (candidate-cards)))))
            (sweep-waits!) (sweep-waits!)
            (let [r (rec-of "BOXP-1") c (card-of "BOXP-1") fm (ticket-frontmatter "BOXP-1")]
              (check (str "wait-cancel of a firing record resumed (" label "): record cancelled, not fired")
                     (and (= :cancelled (:state r)) (= "cancelled" (:wait_state fm))
                          (not (str/includes? (notes-of "BOXP-1") "条件成立"))
                          (= 1 (count (re-seq #"を t が取消" (notes-of "BOXP-1"))))
                          (empty? @events)))
              (check (str "wait-cancel of a firing record resumed (" label "): card and ticket " expect-lane)
                     (and (= expect-lane (:status c) (:status fm)) (= (card-rev c) (:board_rev fm))
                          (if (= "blocked" expect-lane)
                            (and (= "boxp" (attr-value (:line c) "assignee") (:assignee fm))
                                 (= (get-in r [:cancel :rev]) (card-rev c)))
                            (= fired-rev (card-rev c))))))))
        (setup! true [["BOXP-1" "blocked" "boxp" "r0"]])
        (wait-reserve! "BOXP-1" {:until (hrs 2) :assignee "claude-opus" :by "t"})
        (wait-cancel! "BOXP-1" "t" "ready")
        (check "wait-cancel --to ready: Ready/claude-opus, record cancelled, no event"
               (and (= "ready" (:status (card-of "BOXP-1")) (:status (ticket-frontmatter "BOXP-1")))
                    (= "claude-opus" (attr-value (:line (card-of "BOXP-1")) "assignee"))
                    (= :cancelled (:state (rec-of "BOXP-1"))) (empty? @events)))
        ;; review P1: a card the Owner put in Waiting at another revision (before the
        ;; cancel, or between its write-ahead and the card write) is the Owner's change
        ;; and is not moved by wait-cancel; only the record is cancelled.
        (doseq [[label before? hook] [["before the cancel" true nil]
                                      ["after the write-ahead" false :cancel-write-ahead]]]
          (setup! true [["BOXP-1" "blocked" "boxp" "r0"]])
          (wait-reserve! "BOXP-1" {:until (hrs 2) :assignee "claude-opus" :by "t"})
          (let [owner! (fn [] (move-card! "BOXP-1" "waiting" "claude-opus" "owner-rev")
                         (update-frontmatter! "BOXP-1" {:status "waiting" :assignee "claude-opus" :board_rev "owner-rev"}))]
            (when before? (owner!))
            (with-redefs [wait-fire-checkpoint! (fn [stage] (when (= hook stage) (owner!)))]
              (wait-cancel! "BOXP-1" "t" "ready")))
          (let [c (card-of "BOXP-1") fm (ticket-frontmatter "BOXP-1")]
            (check (str "wait-cancel keeps an Owner move to Waiting at another revision (" label ")")
                   (and (= "waiting" (:status c) (:status fm)) (= "owner-rev" (card-rev c) (:board_rev fm))
                        (= :cancelled (:state (rec-of "BOXP-1"))) (empty? @events)))))
        (check "flag: creating Waiting from run results is off by default" (not (waiting-lane-enabled?)))
        ;; spec 7 "Waiting の観測": the example from the spec, expected values from the spec.
        (setup! true [["BOXP-2" "done" "boxp" "d0"] ["BOXP-3" "in-progress" "boxp" "d1"]])
        (let [at #(str (.plusSeconds t0 (* 3600 %)))
              db {"BOXP-10" {:lane :waiting :state :pending :created-at (at 9) :conditions [{:kind :time :at (at 13)}]}
                  "BOXP-11" {:lane :waiting :state :pending :created-at (at 11) :conditions [{:kind :ticket :id "BOXP-2"}]}
                  "BOXP-12" {:lane :waiting :state :firing :created-at (at 10) :conditions [{:kind :time :at (at 11)}]}
                  "BOXP-13" {:lane :waiting :state :expired :created-at (at 1) :blocking {:category "wait-deadline-exceeded"}
                             :conditions [{:kind :ticket :id "BOXP-3"}]}
                  "BOXP-14" {:lane :waiting :state :fired :created-at (at 2) :conditions [{:kind :time :at (at 3)}]}
                  "BOXP-15" {:state :pending :due (at 1)}
                  "BOXP-16" {:lane :waiting :state :pending :created-at (at 11) :deadline (at 11)
                             :conditions [{:kind :ticket :id "BOXP-3"}]}}
              text (wait-metrics-text db (.plusSeconds t0 (* 3600 12)))
              has? #(str/includes? text (str % "\n"))]
          (check "wait metrics: records by state" (and (has? "codex_task_board_wait_records{state=\"pending\"} 3")
                                                       (has? "codex_task_board_wait_records{state=\"firing\"} 1")))
          (check "wait metrics: oldest valid record age" (has? "codex_task_board_wait_oldest_age_seconds 10800"))
          (check "wait metrics: met or past-deadline records the sweep has not handled" (has? "codex_task_board_wait_due_unprocessed 3"))
          (check "wait metrics: expired by category" (has? "codex_task_board_wait_expired{category=\"wait-deadline-exceeded\"} 1"))
          (check "wait metrics: generated timestamp" (has? (str "codex_task_board_wait_generated_timestamp_seconds " (.getEpochSecond (.plusSeconds t0 (* 3600 12))))))
          (check "wait metrics: no ticket ids in the exposition" (not (str/includes? text "BOXP-")))
          (with-recheck-lock #(write-rechecks! db))
          (write-wait-metrics!)
          (check "wait metrics: written to ai-ops/wait.prom"
                 (let [p (fs/path (root) "ai-ops" "wait.prom")]
                   (and (fs/exists? p) (str/includes? (slurp (str p)) "codex_task_board_wait_records{state=\"pending\"} 3\n"))))
          (let [empty-text (wait-metrics-text {} (.plusSeconds t0 60))]
            (check "wait metrics: zeros without records" (and (str/includes? empty-text "codex_task_board_wait_records{state=\"pending\"} 0\n")
                                                              (str/includes? empty-text "codex_task_board_wait_records{state=\"firing\"} 0\n")
                                                              (str/includes? empty-text "codex_task_board_wait_oldest_age_seconds 0\n")
                                                              (str/includes? empty-text "codex_task_board_wait_due_unprocessed 0\n")))))))
    ;; BOXP-933: the ticket pool is unit 20 per PR (max(1, N)); expected values
    ;; come from the examples in the vault spec Projects/task-board-gate-budget/spec.md.
    ;; The PR's historical (audit-only) limit stays min(10, unit) + PR grants.
    (let [check (fn [label ok] (if ok (println (str "PASS: " label))
                                   (do (println (str "FAIL: " label)) (swap! failures conj label))))
          with-env (fn [value f] (let [orig env]
                                   (with-redefs [env (fn [k default]
                                                       (if (= k "CODEX_TASK_BOARD_GATE_FAILURE_BUDGET")
                                                         (or value default)
                                                         (orig k default)))]
                                     (f))))
          regs (fn [ticket n] (into {} (for [i (range n)] [(str ticket i) {:ticket ticket :pr (str "o/r#" i) :registered-at "1"}])))
          fails (fn [ticket pr n] (into {} (for [i (range n)] [(str ticket pr i) {:ticket ticket :pr pr :run-id (str i)}])))
          lim (fn [b] (:limit (gate-budget-status b :ticket "BOXP-1")))]
      (with-env nil
        (fn []
          (check "933 default unit is 20" (= 20 (gate-failure-budget-limit)))
          (check "933 no PR yet keeps max(1, N): 20" (= 20 (lim {})))
          (check "933 one PR: 20" (= 20 (lim {:pr-registrations (regs "BOXP-1" 1)})))
          (check "933 two PRs: 40" (= 40 (lim {:pr-registrations (regs "BOXP-1" 2)})))
          (check "933 other ticket's PR is not counted"
                 (= 20 (lim {:pr-registrations (assoc (regs "BOXP-1" 1)
                                                      "x" {:ticket "BOXP-2" :pr "o/r#9" :registered-at "0"}
                                                      "y" {:ticket "BOXP-1" :pr "o/r#9" :registered-at "1"})})))
          (check "933 legacy grant 5 with one PR: max(20, 25)"
                 (= 25 (lim {:pr-registrations (regs "BOXP-1" 1) :grants [{:scope :ticket :key "BOXP-1" :amount 5}]})))
          (check "933 legacy grant 5 with two PRs: max(40, 25)"
                 (= 40 (lim {:pr-registrations (regs "BOXP-1" 2) :grants [{:scope :ticket :key "BOXP-1" :amount 5}]})))
          (check "933 additive grant 3 on top: 43"
                 (= 43 (lim {:pr-registrations (regs "BOXP-1" 2)
                             :grants [{:scope :ticket :key "BOXP-1" :amount 5}
                                      {:scope :ticket :key "BOXP-1" :amount 3 :kind :additive}]})))
          (let [stopped {:pr-registrations (regs "BOXP-1" 1) :failures (fails "BOXP-1" "o/r#0" 10)}
                st (gate-budget-status stopped :ticket "BOXP-1")
                pr (gate-budget-status stopped :pr "o/r#0")]
            (check "933 a ticket stopped at 10/10 before is 10/20 without a new grant"
                   (and (= 10 (:used st)) (= 20 (:limit st)) (not (:exhausted? st))
                        (= stopped {:pr-registrations (regs "BOXP-1" 1) :failures (fails "BOXP-1" "o/r#0" 10)})))
            (check "933 PR historical limit stays 10 and is audit-only"
                   (and (= 10 (:limit pr)) (:legacy-limit-reached? pr) (not (:exhausted? pr)))))
          (let [b {:pr-registrations (regs "BOXP-1" 1) :failures (fails "BOXP-1" "o/r#0" 10)
                   :grants [{:scope :ticket :key "BOXP-1" :amount 10 :kind :additive}]}]
            (check "933 BOXP-918 shape: existing additive 10 gives 30, not re-granted" (= 30 (lim b))))
          (check "933 20 failures on one PR exhausts the ticket"
                 (:exhausted? (gate-budget-status {:pr-registrations (regs "BOXP-1" 1) :failures (fails "BOXP-1" "o/r#0" 20)}
                                                  :ticket "BOXP-1")))
          (check "933 stop report shows N x 20"
                 (with-redefs [read-gate-failure-budget (constantly {})]
                   (str/includes? (gate-budget-report "BOXP-1" nil
                                                      [(gate-budget-status {:pr-registrations (regs "BOXP-1" 2)} :ticket "BOXP-1")])
                                  "ticket BOXP-1 0/40 (PR数N=2×20)")))))
      (with-env "50" (fn [] (check "933 env cannot loosen above 20" (= 20 (gate-failure-budget-limit)))))
      (with-env "3" (fn [] (check "933 env can tighten; PR audit follows" (and (= 3 (gate-failure-budget-limit))
                                                                                  (= 6 (lim {:pr-registrations (regs "BOXP-1" 2)}))
                                                                                  (= 3 (:limit (gate-budget-status {} :pr "o/r#0"))))))))
    ;; BOXP-448: isolated in-memory persistence, including duplicate and merged registrations.
    (let [db (atom {:failures {} :grants [] :pr-registrations {} :pr-exclusions []})
          check (fn [label ok] (if ok (println (str "PASS: " label))
                                   (do (println (str "FAIL: " label)) (swap! failures conj label))))
          status #(gate-budget-status @db :ticket "BOXP-1")
          url #(str "https://github.com/Owner/Repo/pull/" %)]
      (with-redefs [with-gate-failure-budget-lock (fn [f] (f))
                    read-gate-failure-budget (fn [] @db)
                    write-gate-failure-budget! (fn [b] (reset! db b))
                    gate-failure-budget-limit (constantly 10)]
        (check "budget N=0" (= 10 (:limit (status))))
        (record-gate-pr-registrations! "BOXP-1" "first" {:ok? true :checked-pr-urls [(url 1)]})
        (record-gate-pr-registrations! "BOXP-1" "second" {:ok? true :merged-pr-urls [(str (url 1) "/files")] :pr-urls [(url 99)]})
        (check "budget N=1 duplicate and notes ignored" (and (= 1 (:n (status))) (= 10 (:limit (status)))
                                                               (= "first" (get-in @db [:pr-registrations "BOXP-1|owner/repo#1" :run-id]))))
        (record-gate-pr-registrations! "BOXP-2" "other" {:ok? true :checked-pr-urls [(url 4)]})
        (swap! db assoc-in [:pr-registrations "BOXP-2|owner/repo#4" :registered-at] "0000")
        (record-gate-pr-registrations! "BOXP-1" "third" {:ok? false :url (url 3) :merged-pr-urls [(url 2) (url 4)]})
        (check "budget N=3 and earlier owner" (and (= 3 (:n (status))) (= 30 (:limit (status)))))
        (check "PR legacy limit retained" (= 10 (:limit (gate-budget-status @db :pr "owner/repo#1"))))
        ;; A pre-448 ledger with 17 PR failures and a legacy PR grant is read
        ;; unchanged; its threshold cannot exhaust a ticket with a 20 pool.
        (let [legacy {:failures (into {} (for [i (range 17)] [(str i) {:ticket "BOXP-1" :pr "owner/repo#1" :run-id (str i)}]))
                      :grants [{:scope :pr :key "owner/repo#1" :amount 7}]
                      :pr-registrations {"one" {:ticket "BOXP-1" :pr "owner/repo#1" :registered-at "1"}
                                         "two" {:ticket "BOXP-1" :pr "owner/repo#2" :registered-at "1"}}}
              pr (gate-budget-status legacy :pr "owner/repo#1")]
          (check "legacy PR 17/17 remains audit-only" (and (= 17 (:used pr) (:limit pr)) (:legacy-limit-reached? pr)
                                                            (not (:exhausted? pr))
                                                            (= 20 (:limit (gate-budget-status legacy :ticket "BOXP-1")))
                                                            (not (gate-budget-exhausted-in? legacy "BOXP-1")))))
        (let [before (count (:failures @db))
              gate {:url (url 1) :gate :ci}]
          (record-gate-failure-budget! "BOXP-1" "repeat" "agent" gate)
          (let [recorded (:failures @db)]
            (record-gate-failure-budget! "BOXP-1" "repeat" "agent" gate)
            (check "same run is idempotent and preserves event" (and (= (inc before) (count (:failures @db)))
                                                                       (= recorded (:failures @db))))))
        (with-redefs [gate-failure-budget-limit (constantly 2)]
          (check "tightened unit" (= 6 (:limit (status)))))
        (let [history (:failures @db)]
          (gate-budget-exclude-pr! "BOXP-1" "owner/repo#3" "owner")
          (gate-budget-exclude-pr! "BOXP-1" "owner/repo#3" "owner")
          (check "exclusion idempotent preserves history" (and (= history (:failures @db)) (= 1 (count (:pr-exclusions @db))) (= 2 (:n (status))))))
        (swap! db assoc :grants [{:scope :ticket :key "BOXP-1" :amount 5}])
        (check "legacy floor below base" (= 20 (:limit (status))))
        (swap! db assoc :grants [{:scope :ticket :key "BOXP-1" :amount 50} {:scope :ticket :key "BOXP-1" :amount 3 :kind :additive}])
        (check "legacy floor and additive" (= 63 (:limit (status))))
        (let [rng (java.util.Random. 448)]
          (check "seeded legacy floor and monotonicity"
                 (every? true? (for [_ (range 200)
                                     :let [legacy (.nextInt rng 100) additive (.nextInt rng 10)
                                           grants [{:scope :ticket :key "BOXP-1" :amount legacy}
                                                   {:scope :ticket :key "BOXP-1" :amount additive :kind :additive}]
                                           limits (for [n (range 7)]
                                                    (:limit (gate-budget-status
                                                             {:grants grants :pr-registrations
                                                              (into {} (for [i (range n)] [i {:ticket "BOXP-1" :pr (str "o/r#" i) :registered-at "1"}]))}
                                                             :ticket "BOXP-1")))]]
                                 (and (every? #(>= % (+ 10 legacy additive)) limits)
                                      (apply <= limits))))))))
    ;; BOXP-753: refresh after a received stagnation review.  Expected values come
    ;; from the examples of rule 11 in the vault spec Projects/task-board-gate-budget/spec.md.
    (let [tmp-vault (str (fs/create-temp-dir {:prefix "boxp-753-vault-"}))
          db (atom nil)
          check (fn [label ok] (if ok (println (str "PASS: " label))
                                   (do (println (str "FAIL: " label)) (swap! failures conj label))))
          url "https://github.com/o/r/pull/1"
          tdir (str tmp-vault "/Tickets")
          write-ticket! (fn [id body] (spit (str tdir "/" id ".md") body))
          original! (fn [id] (write-ticket! id (str "---\nid: " id "\nstatus: in-progress\n---\n\n# " id "\n\n## Notes\n")))
          review! (fn [id original status]
                    (write-ticket! id (str "---\nid: " id "\nstatus: " status "\n---\n\n# " id "\n\n## Summary\n\nstagnation-review-of:: " original "\n")))
          receive! (fn [id review] (spit (str tdir "/" id ".md") (str "- 2026-11-28 06:28:00 UTC [claude-opus]: 停滞レビュー受領: " review " — 反映: 案A\n") :append true))
          runs (atom 0)
          fail! (fn [id] (:exhausted? (record-gate-failure-budget! id (str "run-" (swap! runs inc)) "agent" {:url url :gate :codex-review})))
          fails! (fn [id n] (dotimes [_ n] (fail! id)))
          status (fn [id] (gate-budget-status @db :ticket id))
          lim (fn [id] (:limit (status id)))]
      (fs/create-dirs tdir)
      (try
        (with-redefs [vault (constantly tmp-vault)
                      with-gate-failure-budget-lock (fn [f] (f))
                      read-gate-failure-budget (fn [] (merge {:failures {} :grants [] :reservations {} :pr-registrations {} :pr-exclusions []} @db))
                      write-gate-failure-budget! (fn [b] (reset! db b))
                      gate-budget-reservation-live? (constantly false)
                      gate-failure-budget-limit (constantly 10)]
          ;; BOXP-749 shape: 9/10, the review is received inside the run, the run fails.
          (reset! db {})
          (original! "BOXP-701")
          (fails! "BOXP-701" 9)
          (review! "BOXP-702" "BOXP-701" "done")
          (receive! "BOXP-701" "BOXP-702")
          (check "753 receipt mid-run refreshes before counting" (and (not (fail! "BOXP-701")) (= 10 (:used (status "BOXP-701"))) (= 19 (lim "BOXP-701"))))
          (check "753 next run starts after refresh" (reserve-gate-budget-run! "BOXP-701" "run-next"))
          (receive! "BOXP-701" "BOXP-702")
          (fail! "BOXP-701")
          (check "753 redelivered receipt does not refresh again" (and (= 19 (lim "BOXP-701")) (= 1 (:review-refreshes (status "BOXP-701")))))
          (fail! "BOXP-701")
          (review! "BOXP-703" "BOXP-701" "done")
          (receive! "BOXP-701" "BOXP-703")
          (reserve-gate-budget-run! "BOXP-701" "run-r2")
          (check "753 second review after new failures refreshes to used + base" (and (= 12 (:used (status "BOXP-701"))) (= 22 (lim "BOXP-701"))))
          (fail! "BOXP-701")
          (review! "BOXP-704" "BOXP-701" "done")
          (receive! "BOXP-701" "BOXP-704")
          (reserve-gate-budget-run! "BOXP-701" "run-r3")
          (check "753 third review is past the cap" (and (= 22 (lim "BOXP-701")) (= 2 (:review-refreshes (status "BOXP-701")))))
          (check "753 failure history is kept" (= 13 (count (filter #(= "BOXP-701" (:ticket %)) (vals (:failures @db))))))
          ;; No failure since the previous refresh: the same policy again.
          (reset! db {})
          (original! "BOXP-711")
          (fails! "BOXP-711" 3)
          (review! "BOXP-712" "BOXP-711" "done")
          (receive! "BOXP-711" "BOXP-712")
          (reserve-gate-budget-run! "BOXP-711" "run-a")
          (check "753 refresh at run start" (= 13 (lim "BOXP-711")))
          (review! "BOXP-713" "BOXP-711" "done")
          (receive! "BOXP-711" "BOXP-713")
          (reserve-gate-budget-run! "BOXP-711" "run-b")
          (check "753 no refresh without a failure since the last refresh" (and (= 13 (lim "BOXP-711")) (= 1 (:review-refreshes (status "BOXP-711")))))
          ;; The receipt string outside Notes, or quoted mid-sentence in Notes, is not a receipt.
          (reset! db {})
          (write-ticket! "BOXP-761" (str "---\nid: BOXP-761\nstatus: in-progress\n---\n\n# BOXP-761\n\n## Summary\n\n"
                                         "例: 停滞レビュー受領: BOXP-762\n\n## Plan\n\n- [ ] 停滞レビュー受領: BOXP-762 を書く\n\n## Notes\n\n"
                                         "- 2026-11-28 06:00:00 UTC [claude-opus]: 調査: Notes の『停滞レビュー受領: BOXP-762』で判定する\n"))
          (fails! "BOXP-761" 5)
          (review! "BOXP-762" "BOXP-761" "done")
          (reserve-gate-budget-run! "BOXP-761" "run-q")
          (check "753 receipt text outside a Notes receipt line does not refresh"
                 (and (= 10 (lim "BOXP-761")) (empty? (:stagnation-refreshes @db))))
          (receive! "BOXP-761" "BOXP-762")
          (reserve-gate-budget-run! "BOXP-761" "run-q2")
          (check "753 receipt line in Notes still refreshes" (= 15 (lim "BOXP-761")))
          ;; Only requested, or finished without a receipt.
          (reset! db {})
          (original! "BOXP-721")
          (fails! "BOXP-721" 5)
          (review! "BOXP-722" "BOXP-721" "ready")
          (receive! "BOXP-721" "BOXP-722")
          (review! "BOXP-723" "BOXP-721" "done")
          (reserve-gate-budget-run! "BOXP-721" "run-c")
          (check "753 open review or missing receipt does not refresh" (and (= 10 (lim "BOXP-721")) (empty? (:stagnation-refreshes @db))))
          ;; Exhausted before the receipt: only the Owner grant counts, and the review stays decided.
          (reset! db {})
          (original! "BOXP-731")
          (fails! "BOXP-731" 10)
          (review! "BOXP-732" "BOXP-731" "done")
          (receive! "BOXP-731" "BOXP-732")
          (check "753 exhausted ticket does not start" (not (reserve-gate-budget-run! "BOXP-731" "run-d")))
          (gate-budget-grant! :ticket "BOXP-731" 1 "owner")
          (check "753 grant after exhaustion adds only the grant" (= 11 (lim "BOXP-731")))
          (check "753 decided-while-exhausted review never refreshes later" (and (fail! "BOXP-731") (= 11 (lim "BOXP-731"))))
          ;; Remaining already at least the base: not refreshed, cap not used.
          (reset! db {})
          (original! "BOXP-741")
          (fails! "BOXP-741" 1)
          (gate-budget-grant! :ticket "BOXP-741" 5 "owner")
          (review! "BOXP-742" "BOXP-741" "done")
          (receive! "BOXP-741" "BOXP-742")
          (reserve-gate-budget-run! "BOXP-741" "run-e")
          (check "753 remaining not below base is not refreshed" (and (= 15 (lim "BOXP-741")) (nil? (:review-refreshes (status "BOXP-741")))
                                                                         (= 1 (count (:grants @db)))))
          ;; Unreadable original: nothing is decided.
          (reset! db {})
          (review! "BOXP-752" "BOXP-751" "done")
          (dotimes [i 3] (record-gate-failure-budget! "BOXP-751" (str "x" i) "agent" {:url url :gate :ci}))
          (check "753 missing original ticket decides nothing" (and (= 10 (lim "BOXP-751")) (empty? (:stagnation-refreshes @db)))))
        (finally (fs/delete-tree tmp-vault))))
    ;; BOXP-1544: which PRs a start reserves and how a refused start is noted.  Expected
    ;; values come from rules 10 and 12 of the vault spec Projects/task-board-gate-budget/spec.md.
    (let [tmp-vault (str (fs/create-temp-dir {:prefix "boxp-1544-vault-"}))
          db (atom nil)
          live (atom #{})
          check (fn [label ok] (if ok (println (str "PASS: " label))
                                   (do (println (str "FAIL: " label)) (swap! failures conj label))))
          path (fn [id] (str tmp-vault "/Tickets/" id ".md"))
          ticket! (fn [id & notes] (spit (path id) (str "---\nid: " id "\nstatus: ready\n---\n\n# " id "\n\n## Notes\n\n" (str/join "\n" notes) "\n")))
          url (fn [n] (str "https://github.com/o/r/pull/" n))
          pass! (fn [id n] (record-gate-pr-registrations! id "seed" {:ok? true :checked-pr-urls [(url n)]}))
          start! (fn [id run] (let [ok? (reserve-gate-budget-run! id run)] (when ok? (swap! live conj run)) ok?))
          waits (fn [id] (filterv #(str/includes? % "開始待ち（") (str/split-lines (slurp (path id)))))]
      (fs/create-dirs (str tmp-vault "/Tickets"))
      (try
        (with-redefs [vault (constantly tmp-vault)
                      with-gate-failure-budget-lock (fn [f] (f))
                      read-gate-failure-budget (fn [] (merge {:failures {} :grants [] :reservations {} :pr-registrations {} :pr-exclusions []} @db))
                      write-gate-failure-budget! (fn [b] (reset! db b))
                      gate-budget-reservation-live? (fn [r] (contains? @live (:run-id r)))
                      gate-failure-budget-limit (constantly 10)]
          (ticket! "BOXP-801" (str "- handover: " (url 2)))
          (ticket! "BOXP-802" (str "- handover: " (url 1)))
          (ticket! "BOXP-803" (str "- see " (url 1)))
          (pass! "BOXP-801" 1)
          (pass! "BOXP-802" 2)
          (check "1544 a PR URL in Notes neither reserves nor holds a start"
                 (and (start! "BOXP-802" "b1") (start! "BOXP-803" "c1") (start! "BOXP-801" "a1")
                      (= [["o/r#1"] ["o/r#2"] []] (mapv #(get-in @db [:reservations % :prs]) ["BOXP-801" "BOXP-802" "BOXP-803"]))
                      (empty? (mapcat waits ["BOXP-801" "BOXP-802" "BOXP-803"]))))
          ;; 804 took PR 1 through the gate after 801, without a failure.
          (ticket! "BOXP-804")
          (pass! "BOXP-804" 1)
          (check "1544 a PR passed by both tickets is exclusive, and the wait is noted"
                 (and (not (start! "BOXP-804" "d1")) (= 1 (count (waits "BOXP-804")))
                      (str/includes? (first (waits "BOXP-804")) "PR=o/r#1; 使用中=BOXP-801")
                      (not (str/includes? (slurp (path "BOXP-804")) "github.com"))))
          (reset! live #{})
          (check "1544 the same wait is noted once, also across the holder's runs"
                 (and (start! "BOXP-801" "a2") (not (start! "BOXP-804" "d2")) (not (start! "BOXP-804" "d3"))
                      (= 1 (count (waits "BOXP-804")))))
          (gate-budget-exclude-pr! "BOXP-804" "o/r#1" "owner")
          (check "1544 an exclusion does not lift the exclusivity" (not (start! "BOXP-804" "d4")))
          (reset! live #{})
          (pass! "BOXP-804" 2)
          (check "1544 another PR or holder is noted within the same wait"
                 (and (start! "BOXP-802" "b2") (not (start! "BOXP-804" "d5")) (= 2 (count (waits "BOXP-804")))
                      (str/includes? (second (waits "BOXP-804")) "PR=o/r#2; 使用中=BOXP-802")))
          (reset! live #{})
          (check "1544 a start ends the wait, and a later wait is noted again"
                 (and (start! "BOXP-804" "d6") (nil? (get-in @db [:start-waits "BOXP-804"]))
                      (do (reset! live #{}) (start! "BOXP-802" "b3"))
                      (not (start! "BOXP-804" "d7")) (= 3 (count (waits "BOXP-804")))))
          ;; A ledger from before BOXP-448 has the failure without a registration.
          (ticket! "BOXP-805")
          (reset! live #{})
          (start! "BOXP-801" "a3")
          (swap! db assoc-in [:failures "BOXP-805/x"] {:ticket "BOXP-805" :pr "o/r#1" :run-id "x" :recorded-at "1"})
          (check "1544 a failure without a registration still counts as touched" (not (start! "BOXP-805" "e1")))
          (fs/delete (path "BOXP-805"))
          (check "1544 a wait that cannot be noted still does not start" (not (start! "BOXP-805" "e2"))))
        (finally (fs/delete-tree tmp-vault))))
    (doseq [[input verdict reason blocking low]
            [["CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P2 | x | a\n- real P1 defect in prose" :invalid :unstructured-findings 0 1]
             ["CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P1 | x | a\n- extra prose" :invalid :unstructured-findings 1 0]
             ["CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P0 | x | a\n- extra prose" :invalid :unstructured-findings 1 0]
             ["CODEX_REVIEW_RESULT: clean\nNo issues found." :invalid :unstructured-findings 0 0]
             ["CODEX_REVIEW_RESULT: clean" :clean nil 0 0]
             ["CODEX_REVIEW_RESULT: clean\n\n" :clean nil 0 0]
             ["CODEX_REVIEW_RESULT: clean\n- real defect in prose" :invalid :unstructured-findings 0 0]
             ["CODEX_REVIEW_RESULT: clean\nCODEX_REVIEW_FINDING: P2 | x | a\n- real defect in prose" :invalid :unstructured-findings 0 1]
             ["CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P2 | x | a\nCODEX_REVIEW_FINDING: | x | b" :invalid :missing-severity 0 1]
             ["CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING:" :invalid :missing-severity 0 0]
             ["CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P2" :invalid :malformed-finding 0 1]
             ["CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P2 | x" :invalid :malformed-finding 0 1]
             ["CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P2 | | a" :invalid :malformed-finding 0 1]
             ["CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P1" :invalid :malformed-finding 1 0]
             ["CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P1 | x | a | b" :blocking nil 1 0]
             ["CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P2 | x | a\nCODEX_REVIEW_FINDING: P9 | x | b" :invalid :unknown-severity 0 1]
             ["CODEX_REVIEW_RESULT: issues\n\nCODEX_REVIEW_FINDING: P2 | x | a\n" :pass-low nil 0 1]
             ["CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P1 | x | defect" :blocking nil 1 0]
             ["CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P2 | x | a\nCODEX_REVIEW_FINDING: P3 | x | b\nCODEX_REVIEW_FINDING: NIT | x | c" :pass-low nil 0 3]
             ["CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P1 | x | a\nCODEX_REVIEW_FINDING: P2 | x | b" :blocking nil 1 1]
             ["CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P0 | x | a" :blocking nil 1 0]
             ["CODEX_REVIEW_RESULT: issues\n- missing regression test" :invalid :missing-severity 0 0]
             ["CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P9 | x | y" :invalid :unknown-severity 0 0]
             ["CODEX_REVIEW_RESULT: clean\nCODEX_REVIEW_RESULT: issues" :invalid :conflicting-result-marker 0 0]
             ["CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P2 | x | a" :invalid :conflicting-result-marker 0 1]
             ["CODEX_REVIEW_RESULT: clean\nCODEX_REVIEW_RESULT: clean" :invalid :conflicting-result-marker 0 0]
             ["CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_RESULT: clean\nCODEX_REVIEW_FINDING: P1 | x | a" :invalid :conflicting-result-marker 1 0]
             ["no marker" :invalid :missing-result-marker 0 0]
             ["" :invalid :empty-output 0 0]
             ["CODEX_REVIEW_RESULT: clean\nCODEX_REVIEW_FINDING: P1 | x | a" :blocking nil 1 0]
             ["CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: nit | x | a\nCODEX_REVIEW_FINDING: NIT | x | b" :pass-low nil 0 2]]]
      (let [result (classify-codex-review input)]
        (when-not (= [verdict reason blocking low] [(:verdict result) (:reason result) (count (:blocking result)) (count (:low result))])
          (swap! failures conj (str "codex review classification: " input)))))
    (doseq [[url expected] [["https://github.com/boxp/example/pull/123" "codex-review-boxp__example-123"]
                            ["https://github.com/a-b/c/pull/123" "codex-review-a-b__c-123"]
                            ["https://github.com/a/b-c/pull/123" "codex-review-a__b-c-123"]
                            ["https://example.test/pr/123" "codex-review-123"]]]
      (when-not (= expected (codex-review-artifact-base url))
        (swap! failures conj (str "codex review artifact base: " url))))
    (let [gate {:url "https://example.test/pr/1" :gate :codex-review :fingerprint-key "P1 finding" :message "first"}
          fingerprint (retry-fingerprint gate)]
      (when-not (and (= fingerprint (retry-fingerprint (assoc gate :message "second")))
                     (not= fingerprint (retry-fingerprint (assoc gate :fingerprint-key "another P1 finding"))))
        (swap! failures conj "codex review retry fingerprint")))
    ;; Route additions or model changes require an explicit delegation-policy review.
    (when-not (= assignee->model {"codex" "gpt-6.1-terra" "codex-terra" "gpt-6.1-terra"
                                  "codex-sol" "gpt-6.2-sol" "codex-full" "gpt-6.2-sol"
                                  "codex-mini" "gpt-5.6-luna" "codex-astra" "gpt-6.3-astra"})
      (swap! failures conj "review delegation policy for changed Codex routes"))
    ;; BOXP-881: the delegation helper accepts the same Sol model as codex-sol.
    (when-not (str/includes? (slurp delegation-helper) (str "SOL_MODEL = '" (get assignee->model "codex-sol") "'"))
      (swap! failures conj "delegate.py SOL_MODEL differs from codex-sol route"))
    ;; BOXP-1221: only a coding delegation on the Sol route runs on gpt-6.3-astra.
    (when-not (str/includes? (slurp delegation-helper) "CODING_SOL_MODEL = 'gpt-6.3-astra'")
      (swap! failures conj "delegate.py CODING_SOL_MODEL must be gpt-6.3-astra (BOXP-1221)"))
    (when-not (and (= claude-roles #{"claude-fable" "claude-opus" "claude-sonnet"})
                   (= claude-roles (set (keys claude-builtin-models)))
                   (every? (fn [[role model]] (re-matches (re-pattern (str "^" role "-[0-9]+-[0-9]+$")) model)) claude-builtin-models)
                   (every? (fn [role] (re-matches (re-pattern (str "^" role "-[0-9]+-[0-9]+$")) (:model (resolve-claude-model role)))) claude-roles))
      (swap! failures conj "review delegation policy for changed Claude routes"))
    ;; BOXP-360: draft / conflict are output defects; a missing or unknown
    ;; mergeStateStatus could not be evaluated and is classified unknown.
    (doseq [[pr expected] [[{:isDraft true :mergeStateStatus "CLEAN"} "agent-system"]
                           [{:mergeStateStatus "DIRTY"} "agent-system"]
                           [{} "unknown"]
                           [{:mergeStateStatus "SOMETHING_NEW"} "unknown"]]]
      (let [merge (merge-state pr)]
        (when-not (and (= :failed (:state merge))
                       (= expected (:correction_origin
                                    (gate-correction (select-keys merge [:gate :failure-kind])))))
          (swap! failures conj (str "merge-state classification for " pr)))))
    ;; BOXP-360: only gate failures that show an output defect are agent-system
    ;; corrections; a gate that could not evaluate stays unknown.
    (doseq [[gate-result expected] [[{:gate :ci :failure-kind :check-failure} "agent-system"]
                                    [{:gate :codex-review :failure-kind :findings} "agent-system"]
                                    [{:gate :conflict :failure-kind :merge-state} "agent-system"]
                                    [{:gate :pr-url} "agent-system"]
                                    [{:gate :mergeability :failure-kind :merge-state-unknown} "unknown"]
                                    [{:gate :ci :failure-kind :timeout} "unknown"]
                                    [{:gate :mergeability :failure-kind :timeout} "unknown"]
                                    [{:gate :codex-review :failure-kind :command-error} "unknown"]
                                    [{:gate :codex-review :failure-kind :invalid-output} "unknown"]
                                    [{:gate :pr-gate} "unknown"]
                                    [{:gate :ci} "unknown"]]]
      (when-not (= expected (:correction_origin (gate-correction gate-result)))
        (swap! failures conj (str "gate-correction origin for " gate-result))))
    ;; BOXP-360: each individual gate is counted pass / fail / skip, so the
    ;; per-gate failure rate has its successes in the denominator.
    (doseq [[gate-result expected] [[{:ok? true :gate-results [["pr-url" "pass"] ["ci" "pass"] ["codex-review" "pass"]]}
                                     [["pr-url" "pass"] ["ci" "pass"] ["codex-review" "pass"]]]
                                    [{:ok? false :gate :codex-review :gate-results [["ci" "pass"] ["codex-review" "fail"]]}
                                     [["ci" "pass"] ["codex-review" "fail"]]]
                                    [{:ok? false :gate :pr-url} [["pr-url" "fail"]]]
                                    [{:ok? true :skipped? true} nil]]]
      (when-not (= expected (gate-results gate-result))
        (swap! failures conj (str "gate-results for " gate-result))))
    ;; BOXP-360: the conflict gate counts a pass when no conflict is found,
    ;; so its failure rate is not 100% after a single conflict.
    (doseq [[pr expected] [[{:mergeStateStatus "CLEAN" :statusCheckRollup [{:name "t" :status "COMPLETED" :conclusion "SUCCESS"}]}
                            [["mergeability" "pass"] ["conflict" "pass"] ["ci" "pass"]]]
                           [{:mergeStateStatus "CLEAN" :statusCheckRollup [{:name "t" :status "COMPLETED" :conclusion "FAILURE"}]}
                            [["mergeability" "pass"] ["conflict" "pass"] ["ci" "fail"]]]
                           [{:mergeStateStatus "DIRTY" :statusCheckRollup []}
                            [["mergeability" "pass"] ["conflict" "fail"]]]
                           [{:isDraft true :mergeStateStatus "DIRTY" :statusCheckRollup []}
                            [["mergeability" "fail"]]]]]
      (with-redefs [pr-view (fn [_] pr)
                    no-ci-repo? (constantly false)]
        (when-not (= expected (gate-results (wait-for-pr-state! "https://github.com/boxp/test/pull/1")))
          (swap! failures conj (str "conflict gate-results for " pr)))))
    (when (autonomy-v2-enabled?)
      (swap! failures conj "I1 autonomy v2 must remain disabled"))
    ;; Versioned projections cannot affect legacy candidate selection while off.
    ;; Include every existing route and lane, plus unsupported/new v2 routes.
    (doseq [[lane status] lane->status
            assignee (concat (keys assignee->model) claude-roles
                             ["fable" "codex-sol-high" "claude-fable" "unknown"])
            intent ["run" "pause" "cancel" "wait-human"]]
      (let [expected (when (supported-assignee? assignee)
                       (get {"backlog" :groom "ready" :implement
                             "in-progress" :implement "review" :review-fix
                             "blocked" :blocked-retry} status))
            action (candidate-action {:lane lane :status status
                                      :autonomy_version 2 :execution_intent intent
                                      :control_revision "malformed"}
                                     assignee)]
        (when (not= expected action)
          (swap! failures conj "feature-off candidate compatibility"))))
    (println "PASS: autonomy v2 remains off; legacy lane/route/intent matrix is unchanged")
    ;; The shared vault writer lock is opt-in; unset, it must be a pass-through.
    (when (and (nil? (vault-writer-lock-dir))
               (not= :value (with-vault-writer-lock (fn [] (if *vault-writer-lock-held* :locked :value)))))
      (swap! failures conj "vault writer lock must be a pass-through when not opted in"))
    (let [calls (atom [])]
      (try
        (with-redefs [install-shutdown-hook! #(swap! calls conj :install-shutdown-hook)
                      recover-locks! (fn [& _] (swap! calls conj :recover-locks))
                      activate-owner! #(do
                                         (swap! calls conj :activate-owner)
                                         (throw (ex-info "stop loop startup test" {})))]
          (loop!))
        (catch Exception _))
      (if (= [:install-shutdown-hook :recover-locks :activate-owner] @calls)
        (println "PASS: loop installs shutdown hook before recovery and owner activation")
        (do
          (println (str "FAIL: loop startup order expected hook/recover/activate got=" @calls))
          (swap! failures conj "loop startup shutdown hook order"))))

    (let [timestamp "20260710T000000Z"
          first-id (unique-run-id timestamp)
          second-id (unique-run-id timestamp)
          expected-pattern #"^20260710T000000Z-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$"]
      (if (and (not= first-id second-id)
               (re-matches expected-pattern first-id)
               (re-matches expected-pattern second-id))
        (println "PASS: run IDs remain unique within the same second")
        (do
          (println (str "FAIL: same-second run IDs must be unique: " first-id " / " second-id))
          (swap! failures conj "same-second run ID uniqueness"))))

    (doseq [[assignee expected-model] claude-builtin-models]
      (let [args (claude-model-args assignee)
            actual-model (arg-value args "--model")]
        (if (and (= (:model (resolve-claude-model assignee)) actual-model)
                 (supported-assignee? assignee)
                 (not-any? #{"--agent"} args))
          (println (str "PASS: " assignee " -> " actual-model " without legacy fable agent"))
          (do
            (println (str "FAIL: " assignee " expected=" expected-model " args=" args))
            (swap! failures conj assignee)))))
    (if (and (claude-assignee? "fable")
             (not (contains? claude-roles "fable")))
      (println "PASS: legacy fable remains a separate Claude route")
      (do
        (println "FAIL: legacy fable must remain separate from explicit Claude model mappings")
        (swap! failures conj "legacy fable route")))

    (doseq [[assignee expected-model] [["codex-astra" "gpt-6.3-astra"]
                                       ["codex"       "gpt-6.1-terra"]
                                       ["codex-sol"   "gpt-6.2-sol"]
                                       ["codex-full"  "gpt-6.2-sol"]
                                       ["codex-terra" "gpt-6.1-terra"]
                                       ["codex-mini"  "gpt-5.6-luna"]]]
      (let [actual-model (get-codex-model assignee nil)]
        (if (= actual-model expected-model)
          (println (str "PASS: " assignee " -> " actual-model))
          (do
            (println (str "FAIL: " assignee " expected=" expected-model " actual=" actual-model))
            (swap! failures conj assignee)))))
    ;; Only iterate levels allowed per assignee (e.g. no minimal for sol/astra); rejected suffixes are checked below.
    (doseq [[base-assignee expected-model] assignee->model
            reasoning-effort (get assignee->reasoning-levels base-assignee reasoning-levels)]
      (let [assignee (str base-assignee "-" reasoning-effort)
            args (codex-model-profile-args assignee nil nil)
            actual-model (arg-value args "--model")
            actual-reasoning (arg-value args "-c")]
        (if (and (= actual-model expected-model)
                 (= actual-reasoning (str "model_reasoning_effort=" reasoning-effort))
                 (supported-assignee? assignee))
          (println (str "PASS: " assignee " -> " actual-model ", " actual-reasoning))
          (do
            (println (str "FAIL: " assignee " expected model=" expected-model " reasoning level=" reasoning-effort " args=" args))
            (swap! failures conj assignee)))))
    (doseq [assignee (keys assignee->model)]
      (let [args (codex-model-profile-args assignee nil nil)]
        (if (nil? (arg-value args "-c"))
          (println (str "PASS: " assignee " keeps Codex reasoning default"))
          (do
            (println (str "FAIL: " assignee " unexpectedly overrides reasoning: " args))
            (swap! failures conj assignee)))))
    (doseq [[lane status expected-action] [["Backlog" "backlog" :groom]
                                           ["Ready" "ready" :implement]
                                           ["In Progress" "in-progress" :implement]
                                           ["Review" "review" :review-fix]
                                           ["Blocked" "blocked" :blocked-retry]]]
      (let [action (candidate-action {:lane lane :status status} "codex-sol-high")]
        (if (= action expected-action)
          (println (str "PASS: " lane " recognizes codex-sol-high"))
          (do
            (println (str "FAIL: " lane " expected action=" expected-action " actual=" action))
            (swap! failures conj lane)))))
    (doseq [assignee ["codex-invalid" "codex-terra-ultra" "unknown-high" "fable-high"
                      "claude-opus-high" "claude-sonnet-5-5" "claude-unknown"
                      "codex-astra-minimal" "codex-astra-xhigh"
                      "codex-sol-minimal" "codex-full-minimal"]]
      (if (not (supported-assignee? assignee))
        (println (str "PASS: unsupported assignee ignored: " assignee))
        (do
          (println (str "FAIL: invalid assignee was supported: " assignee))
          (swap! failures conj assignee))))
    ;; Test: codex-astra suffix assignees (valid levels only) resolve to codex-astra base for policy injection
    (doseq [assignee ["codex-astra" "codex-astra-low" "codex-astra-medium" "codex-astra-high"]]
      (let [base (:base-assignee (parse-codex-assignee assignee))]
        (if (= "codex-astra" base)
          (println (str "PASS: " assignee " -> base-assignee=" base " (astra policy applies)"))
          (do
            (println (str "FAIL: " assignee " expected base-assignee=codex-astra actual=" base))
            (swap! failures conj (str "astra-base:" assignee))))))
    (let [args (codex-model-profile-args "codex-full" "gpt-test-override" nil)
          actual-model (arg-value args "--model")]
      (if (= actual-model "gpt-test-override")
        (println (str "PASS: CODEX_TASK_BOARD_MODEL overrides assignee model -> " actual-model))
        (do
          (println (str "FAIL: CODEX_TASK_BOARD_MODEL override expected=gpt-test-override actual=" actual-model))
          (swap! failures conj "CODEX_TASK_BOARD_MODEL override"))))
    ;; BOXP-1153: the PR review gate is back on gpt-6.1-terra by default (BOXP-919 had used
    ;; gpt-6.2-sol); the direct/delegation default route (codex) is gpt-6.1-terra too;
    ;; CODEX_TASK_BOARD_MODEL/PROFILE still override.
    (doseq [[label env-model env-profile expected]
            [["default" nil nil ["--model" "gpt-6.1-terra"]]
             ["empty env model" "" nil ["--model" "gpt-6.1-terra"]]
             ["env override" "gpt-test" "review-profile" ["--model" "gpt-test" "--profile" "review-profile"]]]]
      (let [args (codex-review-model-profile-args env-model env-profile)]
        (if (= args expected)
          (println (str "PASS: codex-review gate model (" label ") -> " args))
          (do
            (println (str "FAIL: codex-review gate model (" label ") expected=" expected " actual=" args))
            (swap! failures conj (str "codex-review model " label))))))
    (let [actual-model (arg-value (codex-model-profile-args "codex" nil nil) "--model")]
      (if (= actual-model "gpt-6.1-terra")
        (println (str "PASS: default codex route unchanged by review gate model -> " actual-model))
        (do
          (println (str "FAIL: default codex route expected=gpt-6.1-terra actual=" actual-model))
          (swap! failures conj "default codex route"))))

    ;; Test: collect-completed-futures! collects done futures and leaves pending ones
    (reset! in-flight-futures {})
    (let [p (promise)
          f-pending (future @p)
          f-done (future 42)]
      (Thread/sleep 50)
      (swap! in-flight-futures assoc "TEST-DONE" f-done "TEST-PENDING" f-pending)
      (let [done (collect-completed-futures!)]
        (cond
          (not= ["TEST-DONE"] done)
          (do (println (str "FAIL: collect-completed-futures! done expected=[TEST-DONE] got=" done))
              (swap! failures conj "collect-completed-futures! done list"))

          (not (contains? @in-flight-futures "TEST-PENDING"))
          (do (println "FAIL: collect-completed-futures! removed pending future")
              (swap! failures conj "collect-completed-futures! pending kept"))

          (contains? @in-flight-futures "TEST-DONE")
          (do (println "FAIL: collect-completed-futures! kept done future")
              (swap! failures conj "collect-completed-futures! done removed"))

          :else
          (println "PASS: collect-completed-futures! collects done and keeps pending")))
      (deliver p :done)
      @f-pending)
    (reset! in-flight-futures {})

    ;; Test: tick! starts new candidates alongside already in-flight tickets
    ;; and does NOT restart in-flight tickets
    (reset! in-flight-futures {})
    (let [p-a (promise)
          f-a (future @p-a)
          started-ids (atom [])
          test-candidates [{:ticket-id "TEST-A" :lane "In Progress" :status "in-progress"}
                           {:ticket-id "TEST-B" :lane "In Progress" :status "in-progress"}]]
      (swap! in-flight-futures assoc "TEST-A" f-a)
      (with-redefs [candidate-cards (fn [] test-candidates)
                    recover-locks! (fn [] nil)
                    draining? (fn [] false)
                    sync-all! (fn [] nil)
                    process-card! (fn [{:keys [ticket-id]}]
                                    (swap! started-ids conj ticket-id)
                                    true)]
        (tick!)
        ;; Wait for started futures to complete within the with-redefs scope
        ;; so process-card! is still redefined when futures execute
        (Thread/sleep 200))
      (doseq [[_ f] @in-flight-futures]
        (when (future-done? f) (try @f (catch Exception _))))
      (cond
        (not (contains? (set @started-ids) "TEST-B"))
        (do (println "FAIL: tick! did not start new candidate TEST-B while TEST-A was in flight")
            (swap! failures conj "tick! starts new candidate alongside in-flight"))

        (contains? (set @started-ids) "TEST-A")
        (do (println "FAIL: tick! restarted in-flight ticket TEST-A")
            (swap! failures conj "tick! skips in-flight ticket"))

        :else
        (println "PASS: tick! starts new candidates without restarting in-flight tickets"))
      (deliver p-a :done)
      @f-a)
    (reset! in-flight-futures {})

    ;; Test: concurrent update-frontmatter! and append-note! on the same ticket do not lose writes.
    ;; Uses a CountDownLatch hook inside write-lines! to force update-frontmatter! to pause
    ;; AFTER its read and BEFORE its write, while append-note! runs concurrently.
    ;; A separate releaser thread delivers write-proceed after a short delay so there is no
    ;; deadlock even when append-note! blocks on the mutex.  Without the mutex this test would
    ;; deterministically lose the appended note; with the mutex both writes are preserved.
    (let [tmp-dir (fs/create-temp-dir)
          ticket-id "TEST-RACE"
          ticket-file (fs/path tmp-dir (str ticket-id ".md"))
          initial-content "---\nstatus: init\nassignee: codex\n---\n\n## Notes\n"]
      (spit (str ticket-file) initial-content)
      (with-redefs [tickets-dir (fn [] tmp-dir)]
        (let [first-write-latch (java.util.concurrent.CountDownLatch. 1)
              write-proceed (promise)
              first-write? (atom true)
              orig-write write-lines!]
          (with-redefs [write-lines! (fn [path lines]
                                       ;; On the first write call (from update-frontmatter!),
                                       ;; signal that the read is done and pause before writing.
                                       ;; This creates a deterministic race window.
                                       (when (compare-and-set! first-write? true false)
                                         (.countDown first-write-latch)
                                         @write-proceed)
                                       (orig-write path lines))]
            ;; f1: update-frontmatter! -- will pause inside write-lines! hook
            (let [f1 (future (update-frontmatter! ticket-id {:status "updated"}))
                  ;; Releaser thread: delivers write-proceed after a delay so f1 can finish
                  ;; regardless of whether the main thread is blocked on the mutex.
                  f-release (future
                              (.await first-write-latch)
                              (Thread/sleep 50)
                              (deliver write-proceed :go))]
              ;; Wait for f1 to have completed its read (inside its lock window)
              (.await first-write-latch)
              ;; Call append-note! now: with mutex it blocks until f1 finishes;
              ;; without mutex it reads the stale file and its write gets overwritten by f1.
              (append-note! ticket-id "important-note")
              @f-release
              @f1)))
        (let [content (slurp (str ticket-file))
              has-update (str/includes? content "status: updated")
              has-note   (str/includes? content "important-note")]
          (cond
            (not has-update)
            (do (println "FAIL: concurrent write lost frontmatter update")
                (swap! failures conj "ticket-file-race: frontmatter update preserved"))
            (not has-note)
            (do (println "FAIL: concurrent write lost appended note")
                (swap! failures conj "ticket-file-race: appended note preserved"))
            :else
            (println "PASS: mutex prevented concurrent write race; both frontmatter and note preserved")))))

    ;; Test: workspace prune eligibility, settings and scheduling (pure functions)
    (let [today-date (java.time.LocalDate/parse "2026-10-01")
          now-instant (java.time.Instant/parse "2026-10-01T12:00:00Z")
          cases [["prune: missing ticket is not eligible"
                  (prune-ticket-decision nil today-date 3)
                  {:eligible? false :reason "ticket-missing"}]
                 ["prune: done ticket closed exactly retention days ago is eligible"
                  (prune-ticket-decision {:status "done" :closed "2026-09-28"} today-date 3)
                  {:eligible? true}]
                 ["prune: done ticket inside retention is not eligible"
                  (prune-ticket-decision {:status "done" :closed "2026-09-29"} today-date 3)
                  {:eligible? false :reason "within-retention"}]
                 ["prune: stale closed on a non-done ticket is not eligible"
                  (prune-ticket-decision {:status "blocked" :closed "2026-07-15"} today-date 3)
                  {:eligible? false :reason "not-done"}]
                 ["prune: done ticket without closed is not eligible"
                  (prune-ticket-decision {:status "done" :closed ""} today-date 3)
                  {:eligible? false :reason "closed-missing"}]
                 ["prune: old run is eligible"
                  (prune-run-decision "20260928T120000Z-a8f301d6-92b8-4218-b605-b9680d35ff4a" now-instant 3)
                  {:eligible? true}]
                 ["prune: run inside retention is not eligible"
                  (prune-run-decision "20260928T120001Z-a8f301d6-92b8-4218-b605-b9680d35ff4a" now-instant 3)
                  {:eligible? false :reason "within-retention"}]
                 ["prune: legacy run id without UUID suffix is eligible"
                  (prune-run-decision "20260709T124714Z" now-instant 3)
                  {:eligible? true}]
                 ["prune: run without timestamp is not eligible"
                  (prune-run-decision "manual-run" now-instant 3)
                  {:eligible? false :reason "run-id-timestamp-unparseable"}]
                 ["prune: ssh origin maps to owner/repo"
                  (github-repo-from-remote-url "git@github.com:boxp/arch.git\n")
                  "boxp/arch"]
                 ["prune: https origin maps to owner/repo"
                  (github-repo-from-remote-url "https://github.com/boxp/is01-linux")
                  "boxp/is01-linux"]
                 ["prune: non-GitHub origin is rejected"
                  (github-repo-from-remote-url "https://notgithub.com/boxp/arch.git")
                  nil]
                 ["prune: local path origin is rejected"
                  (github-repo-from-remote-url "/tmp/github.com/boxp/arch")
                  nil]
                 ["prune: enabled by default" (parse-prune-enabled nil) {:value true}]
                 ["prune: 0 disables" (parse-prune-enabled "0") {:value false}]
                 ["prune: invalid enabled flag falls back to default"
                  (parse-prune-enabled "maybe") {:value true :invalid? true}]
                 ["prune: retention days parsed" (parse-bounded-long "7" 3 0) {:value 7}]
                 ["prune: negative retention falls back to default"
                  (parse-bounded-long "-1" 3 0) {:value 3 :invalid? true}]
                 ["prune: non-numeric interval falls back to default"
                  (parse-bounded-long "6h" 21600 1) {:value 21600 :invalid? true}]
                 ["prune: first pass is due"
                  (workspace-prune-due? {:future nil :last-started-nanos nil} 0 21600) true]
                 ["prune: not due before the interval"
                  (workspace-prune-due? {:future (doto (promise) (deliver :done)) :last-started-nanos 0}
                                        (* 21599 1000000000) 21600)
                  false]
                 ["prune: due after the interval"
                  (workspace-prune-due? {:future (doto (promise) (deliver :done)) :last-started-nanos 0}
                                        (* 21600 1000000000) 21600)
                  true]
                 ["prune: not due while the previous pass is running"
                  (workspace-prune-due? {:future (promise) :last-started-nanos 0}
                                        (* 99999 1000000000) 21600)
                  false]]]
      (doseq [[label actual expected] cases]
        (if (= expected actual)
          (println (str "PASS: " label))
          (do
            (println (str "FAIL: " label " expected=" (pr-str expected) " actual=" (pr-str actual)))
            (swap! failures conj label)))))

    (let [tmp (fs/create-temp-dir {:prefix "stale-proc-hold"})
          run-real (fs/real-path (fs/create-dirs (fs/path tmp "run")))
          outside (fs/create-dirs (fs/path tmp "elsewhere"))
          mi (fs/path tmp "mountinfo")
          mi-inside (fs/path tmp "mountinfo-inside")
          proc-ok (fs/create-dirs (fs/path tmp "proc-ok"))
          proc-in (fs/create-dirs (fs/path tmp "proc-in"))
          proc-empty (fs/create-dirs (fs/path tmp "proc-empty"))
          proc-bad (fs/create-dirs (fs/path tmp "proc-bad"))]
      (try
        (spit (str mi) "22 1 0:1 / / rw - overlay overlay rw\n")
        (spit (str mi-inside) (str "22 1 0:1 / / rw - overlay overlay rw\n"
                                   "23 22 0:2 / " (str run-real) "/m rw - tmpfs tmpfs rw\n"))
        (fs/create-dirs (fs/path proc-ok "1"))
        (fs/create-sym-link (fs/path proc-ok "1" "cwd") outside)
        (fs/create-dirs (fs/path proc-in "1"))
        (fs/create-sym-link (fs/path proc-in "1" "cwd") run-real)
        (fs/create-dirs (fs/path proc-bad "1"))
        (fs/create-sym-link (fs/path proc-bad "1" "cwd") (fs/path proc-bad "1" "cwd"))
        (doseq [[label actual expected]
                [["proc hold clean" (stale-process-hold run-real (str mi) (str proc-ok)) nil]
                 ["proc hold mountinfo missing" (stale-process-hold run-real (str (fs/path tmp "nope")) (str proc-ok)) "mount-info-unavailable"]
                 ["proc hold mountinfo empty" (stale-process-hold run-real (str proc-empty) (str proc-ok)) "mount-info-unavailable"]
                 ["proc hold mount inside" (stale-process-hold run-real (str mi-inside) (str proc-ok)) "mount-present"]
                 ["proc hold proc missing" (stale-process-hold run-real (str mi) (str (fs/path tmp "noproc"))) "process-scan-unavailable"]
                 ["proc hold proc empty" (stale-process-hold run-real (str mi) (str proc-empty)) "process-scan-unavailable"]
                 ["proc hold cwd inside" (stale-process-hold run-real (str mi) (str proc-in)) "process-active"]
                 ["proc hold cwd unreadable" (stale-process-hold run-real (str mi) (str proc-bad)) "process-cwd-unreadable"]
                 ;; Real procfs mountinfo must be readable (bb slurp fails on it).
                 ["proc hold real procfs mountinfo"
                  (when (fs/exists? "/proc/self/mountinfo")
                    (stale-process-hold run-real "/proc/self/mountinfo" (str proc-ok)))
                  nil]]]
          (if (= actual expected) (println (str "PASS: " label))
              (do (println (str "FAIL: " label " actual=" (pr-str actual))) (swap! failures conj label))))
        (finally (fs/delete-tree tmp))))

    (let [ids ["20260928T000000Z" "20260929T000000Z" "20260930T000000Z" "bad"]
          instant (java.time.Instant/parse "2026-10-01T12:00:00Z")
          cases [["valid lock" (lock-prune-info {:ticket "BOXP-1" :run-id "run"} "BOXP-1") {:reason "locked-active" :active-run-id "run"}]
                 ["lock without ticket" (lock-prune-info {:run-id "run"} "BOXP-1") {:reason "locked-active" :active-run-id "run"}]
                 ["nil lock" (lock-prune-info nil "BOXP-1") {:reason "locked"}]
                 ["blank lock run" (lock-prune-info {:run-id " "} "BOXP-1") {:reason "locked"}]
                 ["missing lock run" (lock-prune-info {} "BOXP-1") {:reason "locked"}]
                 ["non-string lock run" (lock-prune-info {:run-id 1} "BOXP-1") {:reason "locked"}]
                 ["mismatched lock ticket" (lock-prune-info {:ticket "BOXP-2" :run-id "run"} "BOXP-1") {:reason "locked"}]
                 ["stale old" (:eligible? (stale-run-decision (first ids) ids instant 12 2)) true]
                 ["stale latest" (:reason (stale-run-decision (nth ids 2) ids instant 12 2)) "latest-run"]
                 ["stale unknown" (:reason (stale-run-decision "bad" ids instant 12 2)) "run-id-timestamp-unparseable"]
                 ["unknown does not consume slot" (:reason (stale-run-decision (nth ids 1) ids instant 12 2)) "latest-run"]
                 ["latest survives unknowns" (:reason (stale-run-decision (nth ids 2) (concat ids ["bad2"]) instant 12 2)) "latest-run"]
                 ["second latest survives unknowns" (:reason (stale-run-decision (nth ids 1) (concat ids ["bad2"]) instant 12 2)) "latest-run"]
                 ["stale hours" (:reason (stale-run-decision (first ids) ids instant 100 1)) "within-stale-retention"]
                 ["ignored cache" (boolean (ignored-allowed? "x/.clj-kondo/.cache/a")) true]
                 ["ignored node" (boolean (ignored-allowed? "x/node_modules/a")) true]
                 ["disk low bytes" (boolean (disk-low? 9 50 10 3)) true]
                 ["disk low inodes" (boolean (disk-low? 10 2 10 3)) true]
                 ["disk equal" (boolean (disk-low? 10 3 10 3)) false]
                 ["stale default hours" (parse-bounded-long nil 12 1) {:value 12}]
                 ["stale invalid keep" (parse-bounded-long "0" 2 1) {:value 2 :invalid? true}]]]
      (doseq [[label actual expected] (concat cases (map #(vector (str "ignored " %) (boolean (ignored-allowed? %)) false)
                                                          ["dist/" "out.csv" ".env" "results/" ".lsp/other"]))]
        (if (= actual expected) (println (str "PASS: " label))
            (do (println (str "FAIL: " label)) (swap! failures conj label)))))
    (let [started (atom []) pruned (atom false)]
      (with-redefs [candidate-cards (fn [] [{:ticket-id "TEST-DISK" :lane "Ready"}])
                    recover-locks! (fn [] nil) draining? (fn [] false) sync-all! (fn [] nil)
                    disk-guard (fn [] {:low? true :free-bytes 1 :free-inode-percent 1})
                    maybe-start-workspace-prune! (fn [& _] (reset! pruned true))
                    process-card! (fn [card] (swap! started conj card))]
        (tick!))
      (if (and (empty? @started) @pruned) (println "PASS: disk guard blocks tick")
          (swap! failures conj "disk guard blocks tick")))

    ;; BOXP-638 S3a: two-stage guard and capacity-relief starts.
    (let [gib 1073741824
          check (fn [label actual expected]
                  (if (= actual expected) (println (str "PASS: " label))
                      (do (println (str "FAIL: " label " actual=" (pr-str actual))) (swap! failures conj label))))
          stage (fn [free inode] (with-redefs [disk-guard-measure (fn [] {:free-bytes free :free-inode-percent inode})]
                                   (select-keys (disk-guard) [:low? :soft? :relief-ok?])))]
      (check "headroom normal" (capacity-headroom 25 8 16 4) {:level :normal :reserve 16 :remaining 9})
      (check "headroom inclusive" (capacity-headroom 24 8 16 4) {:level :warning :reserve 16 :remaining 8})
      (check "headroom negative" (capacity-headroom 15 8 16 4) {:level :warning :reserve 16 :remaining -1})
      (check "headroom soft disabled" (capacity-headroom 17 8 0 4) {:level :normal :reserve 8 :remaining 9})
      (check "headroom unknown" (:level (capacity-headroom nil 8 16 4)) :unknown)
      (with-redefs [storage-headroom (constantly {:level :warning :reserve 16 :remaining 1})]
        (let [prompt (workspace-prompt {})]
          (check "run pressure advice" (str/includes? prompt "remaining-bytes=1") true)
          (check "bundle check option" (str/includes? prompt "studio-bundle-check.mjs") true)
          (check "pinned dependency" (str/includes? prompt "--depth=1 --no-tags --revision=") true)
          (check "no clone during relief" (str/includes? (workspace-prompt {:capacity-relief true}) "--revision=") false)
          (check "relief takes priority" (str/includes? (workspace-prompt {:capacity-relief true}) "studio-bundle-check") false)))
      (check "guard ok above soft" (stage (* 20 gib) 50) {:low? false :soft? false :relief-ok? false})
      (check "guard soft between" (stage (* 12 gib) 50) {:low? false :soft? true :relief-ok? false})
      (check "guard hard relief ok" (stage (* 6 gib) 50) {:low? true :soft? false :relief-ok? true})
      (check "guard hard below relief" (stage (* 3 gib) 50) {:low? true :soft? false :relief-ok? false})
      (check "guard hard inode no relief" (stage (* 20 gib) 1) {:low? true :soft? false :relief-ok? false})
      (check "guard unmeasured allows" (stage nil nil) {:low? false :soft? false :relief-ok? false})
      (with-redefs [ticket-frontmatter-or-nil (fn [id] (case id "R" {:capacity_relief " True "} "N" {:capacity_relief "false"}
                                                          "L" {:capacity_relief "true" :assignee "localllm-coder"} nil))
                    ticket-has-run-workspace? (fn [id] (= id "C"))]
        (let [cards [{:ticket-id "R"} {:ticket-id "N"} {:ticket-id "C"} {:ticket-id "X"}]
              ids (fn [r] (update r :start #(mapv :ticket-id %)))]
          (check "admit ok" (ids (disk-guard-admit cards {})) {:start ["R" "N" "C" "X"] :relief #{} :waiting 0})
          (check "admit soft continuing+relief" (ids (disk-guard-admit cards {:soft? true})) {:start ["R" "C"] :relief #{} :waiting 2})
          (check "admit hard relief only" (ids (disk-guard-admit cards {:low? true :relief-ok? true})) {:start ["R"] :relief #{"R"} :waiting 3})
          (check "admit hard below relief" (ids (disk-guard-admit cards {:low? true :relief-ok? false})) {:start [] :relief #{} :waiting 4})
          (check "admit hard coder relief waits" (ids (disk-guard-admit [{:ticket-id "L"} {:ticket-id "R"}] {:low? true :relief-ok? true}))
                 {:start ["R"] :relief #{"R"} :waiting 1})
          (check "admit soft coder relief starts with checkout" (ids (disk-guard-admit [{:ticket-id "L"}] {:soft? true}))
                 {:start ["L"] :relief #{} :waiting 0})))
      ;; BOXP-1439: early prunes are 10 minutes apart; forget the one of the case above.
      (fs/delete-if-exists (fs/path (root) "start-guard.json"))
      (let [seen (atom []) pruned (atom false)]
        (with-redefs [candidate-cards (fn [] [{:ticket-id "TEST-RELIEF" :lane "Ready"} {:ticket-id "TEST-NORMAL" :lane "Ready"}])
                      recover-locks! (fn [] nil) draining? (fn [] false) sync-all! (fn [] nil)
                      disk-guard (fn [] {:low? true :relief-ok? true :free-bytes (* 6 gib) :free-inode-percent 50})
                      capacity-relief-startable-without-checkout? (fn [id] (= id "TEST-RELIEF"))
                      maybe-start-workspace-prune! (fn [& _] (reset! pruned true))
                      process-card! (fn [card] (swap! seen conj [(:ticket-id card) *capacity-relief-no-checkout?*]) true)]
          (tick!)
          (doseq [[_ f] @in-flight-futures] (deref f 5000 nil))
          (reset! in-flight-futures {}))
        (check "hard stage starts relief only without checkout" [@seen @pruned] [[["TEST-RELIEF" true]] true]))
      (let [tmp (fs/create-temp-dir {:prefix "s3a-relief"})
            called (atom 0)]
        (with-redefs [run-workspace-dir (fn [_ _] (fs/path tmp "ws"))
                      run-dir (fn [_ _] (fs/path tmp "run"))
                      ticket-repos (fn [_] ["boxp/arch"])
                      prepare-repo-worktree! (fn [& _] (swap! called inc) {:repo "boxp/arch" :path "/x"})
                      record-workspace-prepare! (fn [& _] {})]
          (let [w (binding [*capacity-relief-no-checkout?* true] (prepare-run-workspace! "T" "r"))]
            (check "relief workspace has no checkout" [@called (:repo-worktrees w) (:capacity-relief w)] [0 [] true])
            (check "relief prompt explains" (str/includes? (workspace-prompt w) "capacity-relief run") true))
          (let [w (prepare-run-workspace! "T" "r2")]
            (check "normal workspace checks out" [@called (boolean (:capacity-relief w))] [1 false])))
        (fs/delete-tree tmp)))

    ;; Shutdown race: an agent registered while `stop-in-flight-agents!` is
    ;; waiting, and one registered after it finished, must both be killed.
    (let [wait-for-file! (fn [path]
                           (let [deadline (+ (System/currentTimeMillis) 5000)]
                             (while (and (not (fs/exists? path)) (< (System/currentTimeMillis) deadline))
                               (Thread/sleep 20))))
          start-resistant! (fn []
                             ;; Only return once the trap is installed, otherwise a
                             ;; TERM sent right after start would still kill it.
                             (let [ready (str (fs/create-temp-file {:prefix "shutdown-ready"}))]
                               (fs/delete ready)
                               (let [proc (:proc (p/process ["setsid" "sh" "-c"
                                                             (str "trap '' TERM; : > " ready "; exec sleep 60")]
                                                            {:out :string :err :string}))]
                                 (wait-for-file! ready)
                                 (fs/delete-if-exists ready)
                                 proc)))
          early (start-resistant!)
          late (atom nil)
          after (atom nil)
          orphaning (atom nil)
          ;; Created by the child itself; `wait-for-file!` must not see an empty file.
          orphan-pid-file (let [path (str (fs/create-temp-file {:prefix "shutdown-orphan" :suffix ".pid"}))]
                            (fs/delete path)
                            path)
          orphan-pid (fn [] (when (fs/exists? orphan-pid-file)
                              (some-> (slurp orphan-pid-file) str/trim not-empty)))
          ;; A killed orphan may linger as a zombie until init reaps it, so
          ;; treat zombies as stopped and allow a short settle time.
          orphan-alive? (fn []
                          (when-let [pid (orphan-pid)]
                            (let [deadline (+ (System/currentTimeMillis) 3000)]
                              (loop []
                                (let [stat (str/trim (:out @(p/process ["ps" "-o" "stat=" "-p" pid] {:out :string :err :string})))
                                      alive (and (seq stat) (not (str/starts-with? stat "Z")))]
                                  (if (and alive (< (System/currentTimeMillis) deadline))
                                    (do (Thread/sleep 50) (recur))
                                    alive))))))]
      (try
        (reset! shutdown-requested? true)
        (register-agent-process! "shutdown-race-early" early)
        (let [stopper (future (with-redefs [shutdown-agent-grace-seconds (constantly 2)]
                                (stop-in-flight-agents!)))]
          (Thread/sleep 500)
          (reset! late (start-resistant!))
          (register-agent-process! "shutdown-race-late" @late)
          ;; Agent that exits on TERM but leaves a TERM-ignoring child behind,
          ;; and is unregistered (as `run-agent!` does) before the final KILL.
          (reset! orphaning (:proc (p/process ["setsid" "sh" "-c"
                                               (str "sh -c 'trap \"\" TERM; echo $$ > " orphan-pid-file "; exec sleep 60' & wait")]
                                              {:out :string :err :string})))
          ;; Wait for the child's trap before the registration TERMs the group.
          (wait-for-file! orphan-pid-file)
          (register-agent-process! "shutdown-race-orphaning" @orphaning)
          (.waitFor ^java.lang.Process @orphaning 3 java.util.concurrent.TimeUnit/SECONDS)
          (unregister-agent-process! "shutdown-race-orphaning")
          @stopper)
        (reset! after (start-resistant!))
        (register-agent-process! "shutdown-race-after" @after)
        (doseq [p [early @late @after]]
          (try (.waitFor ^java.lang.Process p 3 java.util.concurrent.TimeUnit/SECONDS)
               (catch Exception _ nil)))
        (if (and @in-flight-agents-stopped?
                 (not (.isAlive ^java.lang.Process early))
                 (not (.isAlive ^java.lang.Process @late))
                 (not (.isAlive ^java.lang.Process @after))
                 (some? (orphan-pid))
                 (not (orphan-alive?)))
          (println "PASS: agents registered during or after shutdown are killed")
          (do
            (println (str "FAIL: shutdown race: early-alive=" (.isAlive ^java.lang.Process early)
                          " late-alive=" (some-> @late (.isAlive))
                          " after-alive=" (some-> @after (.isAlive))
                          " orphan-pid=" (orphan-pid) " orphan-alive=" (orphan-alive?)))
            (swap! failures conj "agents registered during shutdown are killed")))
        (finally
          (when-let [pid (orphan-pid)]
            @(p/process ["/bin/kill" "-KILL" pid] {:out :string :err :string}))
          (fs/delete-if-exists orphan-pid-file)
          (doseq [p (remove nil? [early @late @after @orphaning])]
            (kill-process-group! p "KILL"))
          (reset! in-flight-agent-processes {})
          (reset! in-flight-agents-stopped? false)
          (reset! shutdown-requested? false))))

    ;; Shutdown after the lock was taken or after the agent exited normally:
    ;; `run-agent!` reports the stale `shutdown?` it observed at exit, so
    ;; `process-card!` must consult the live flag before the start transition,
    ;; before the review gate and before committing lane / frontmatter / lock
    ;; changes. Each window must record the run as interrupted and keep the
    ;; lock for the next owner; a transition already begun runs to completion.
    (doseq [[label raise-at] [["shutdown raised before the start transition" :before-start]
                              ["shutdown raised during the start transition" :during-start]
                              ["shutdown raised after agent exit" :after-agent]
                              ["shutdown raised during the review gate" :during-gate]
                              ;; Once the commit section was entered the flag no
                              ;; longer interrupts it: the lane / frontmatter /
                              ;; Notes / lock transition runs to completion
                              ;; (the hook waits for it instead), so the card is
                              ;; never left half moved.
                              ["shutdown raised during the lifecycle commit" :during-commit]]]
      (let [calls (atom [])
            record! (fn [k & args] (swap! calls conj (into [k] args)) nil)
            lock {:run-id (str "shutdown-commit-" (name raise-at)) :owner-id "test-owner"}
            ;; The start cases drive a Ready card so the start transition itself
            ;; moves the lane; the others start from In Progress.
            start-case? (#{:before-start :during-start} raise-at)
            card (if start-case?
                   {:ticket-id "TEST-SHUTDOWN" :lane "Ready" :status "ready"}
                   {:ticket-id "TEST-SHUTDOWN" :lane "In Progress" :status "in-progress"})]
        (try
          (with-redefs [ticket-frontmatter (fn [_] {:assignee "claude-fable"})
                        candidate-action (fn [& _] :implement)
                        acquire-lock! (fn [& _]
                                        (when (= :before-start raise-at)
                                          (request-shutdown!))
                                        lock)
                        heartbeat! (fn [& _] (future nil))
                        ;; The fake lock has no file; ownership is not what
                        ;; this case is about (BOXP-737 has its own cases).
                        lifecycle-commit-owner? (fn [& _] true)
                        move-card! (fn [& args]
                                     (apply record! :move-card! args)
                                     (when (#{:during-start :during-commit} raise-at)
                                       (request-shutdown!)))
                        update-frontmatter! (partial record! :update-frontmatter!)
                        append-note! (partial record! :append-note!)
                        mark-run! (fn [_ _ status _] (record! :mark-run! status))
                        release-lock! (partial record! :release-lock!)
                        block-ticket! (fn [& _] (record! :block-ticket!) true)
                        restore-card-state! (partial record! :restore-card-state!)
                        persist-pr-gate-diagnostic! (fn [& _] (record! :persist-pr-gate-diagnostic!) nil)
                        record-gate-pr-registrations! (fn [& _] nil)
                        record-pr-gate-failure! (fn [& _] (record! :record-pr-gate-failure!) nil)
                        clear-pr-gate-retries! (partial record! :clear-pr-gate-retries!)
                        reserve-gate-budget-run! (fn [& _] true)
                        ;; BOXP-826: these harnesses test the lifecycle order, not the assignment check.
                        end-assignment-transition (fn [_ _ revision _] (if revision {:kind :superseded :revision revision} {:kind :normal}))
                        pending-assignment-check? (fn [_] false)
                        start-state-current? (fn [& _] true)
                        log! (fn [& _] nil)
                        run-agent! (fn [& _]
                                     (record! :run-agent!)
                                     (when (= :after-agent raise-at)
                                       (reset! shutdown-requested? true))
                                     {:exit 0 :result "review" :run-id (:run-id lock)
                                      :dir "/nonexistent" :last-message "https://github.com/boxp/arch/pull/1"
                                      :idle-timeout? false :shutdown? false})
                        review-gate! (fn [& _]
                                       (record! :review-gate!)
                                       (when (= :during-gate raise-at)
                                         (reset! shutdown-requested? true))
                                       {:ok? true :pr-urls ["https://github.com/boxp/arch/pull/1"]})
                        ;; The real one writes under the deployed state root.
                        consume-continuation! (fn [_ _ gate] gate)
                        clear-continuation-budget! (fn [_] nil)]
            (process-card! card))
          (finally
            (reset! shutdown-requested? false)))
        (let [kinds (set (map first @calls))
              count-of (fn [k] (count (filter #(= k (first %)) @calls)))
              agent-ran? (contains? kinds :run-agent!)
              gate-ran? (contains? kinds :review-gate!)
              expected-agent? (not start-case?)
              expected-gate? (#{:during-gate :during-commit} raise-at)
              interrupted? (some #{[:mark-run! :interrupted]} @calls)
              committed? (and (some #{[:mark-run! :succeeded]} @calls)
                              (every? kinds [:move-card! :update-frontmatter! :release-lock!
                                             :persist-pr-gate-diagnostic! :clear-pr-gate-retries!])
                              (= 2 (count-of :append-note!)))
              ;; Nothing after the start transition was written.
              untouched? (and (not-any? #{[:mark-run! :succeeded] [:mark-run! :retrying]} @calls)
                              (not-any? kinds [:release-lock! :block-ticket! :restore-card-state!
                                               :persist-pr-gate-diagnostic! :record-pr-gate-failure!
                                               :clear-pr-gate-retries!])
                              (case raise-at
                                ;; Lock taken, flag already up: no lane / frontmatter / Note at all.
                                :before-start (and (zero? (count-of :move-card!))
                                                   (zero? (count-of :update-frontmatter!))
                                                   (zero? (count-of :append-note!)))
                                ;; Start transition completes; nothing else.
                                :during-start (and (= [[:move-card! "TEST-SHUTDOWN" "in-progress"]] (filter #(= :move-card! (first %)) @calls))
                                                   (= 1 (count-of :update-frontmatter!))
                                                   (= 1 (count-of :append-note!)))
                                (and (zero? (count-of :move-card!))
                                     (zero? (count-of :update-frontmatter!))
                                     (= 1 (count-of :append-note!)))))
              ok? (and (= (boolean expected-agent?) agent-ran?)
                       (= (boolean expected-gate?) gate-ran?)
                       (zero? @committing-cards)
                       (if (= :during-commit raise-at)
                         (and committed? (not interrupted?))
                         (and interrupted? untouched?)))]
          (if ok?
            (println (str "PASS: " label
                          (case raise-at
                            :during-commit " completes the commit and releases the lock"
                            :during-start " completes the start transition, skips the agent and keeps the lock"
                            " keeps the lock and records an interrupted run")))
            (do
              (println (str "FAIL: " label " committing=" @committing-cards " calls=" (pr-str @calls)))
              (swap! failures conj label))))))

    ;; BOXP-737 (spec R1-R5): a run that lost its lock while the review gate ran
    ;; writes only its own summary, also when the gate failed (no gate counters
    ;; or correction event) and when a shutdown was requested meanwhile (no
    ;; run.interrupted event). It neither moves the card nor touches the lock.
    (doseq [[label shutdown? gate-ok?]
            [["lock lost during a failed review gate records nothing but the summary" false false]
             ["lock lost and shutdown requested during the review gate records nothing but the summary" true true]]]
      (let [calls (atom [])
            record! (fn [k & args] (swap! calls conj (into [k] args)) nil)
            lock {:run-id "lock-lost-run" :owner-id "test-owner"}]
        (try
          (with-redefs [ticket-frontmatter (fn [_] {:assignee "claude-fable"})
                        candidate-action (fn [& _] :implement)
                        acquire-lock! (fn [& _] lock)
                        heartbeat! (fn [& _] (future nil))
                        lifecycle-commit-owner? (fn [& _] false)
                        move-card! (partial record! :move-card!)
                        update-frontmatter! (partial record! :update-frontmatter!)
                        append-note! (partial record! :append-note!)
                        mark-run! (fn [_ _ status m] (record! :mark-run! status (:reason m)))
                        release-lock! (partial record! :release-lock!)
                        block-ticket! (fn [& _] (record! :block-ticket!) true)
                        restore-card-state! (partial record! :restore-card-state!)
                        record-ai-ops-gate! (partial record! :record-ai-ops-gate!)
                        record-ai-ops-event! (fn [_ _ _ _ word _]
                                               (when-not (= "started" word)
                                                 (record! :record-ai-ops-event! word)))
                        record-ai-ops-finish! (partial record! :record-ai-ops-finish!)
                        record-task-board-event! (partial record! :record-task-board-event!)
                        persist-pr-gate-diagnostic! (fn [& _] (record! :persist-pr-gate-diagnostic!) nil)
                        record-gate-pr-registrations! (fn [& _] (record! :record-gate-pr-registrations!))
                        record-pr-gate-failure! (fn [& _] (record! :record-pr-gate-failure!) nil)
                        clear-pr-gate-retries! (partial record! :clear-pr-gate-retries!)
                        reserve-gate-budget-run! (fn [& _] true)
                        ;; BOXP-826: these harnesses test the lifecycle order, not the assignment check.
                        end-assignment-transition (fn [_ _ revision _] (if revision {:kind :superseded :revision revision} {:kind :normal}))
                        pending-assignment-check? (fn [_] false)
                        start-state-current? (fn [& _] true)
                        log! (fn [& _] nil)
                        run-agent! (fn [& _]
                                     {:exit 0 :result "continue" :run-id (:run-id lock)
                                      :dir "/nonexistent" :last-message "https://github.com/boxp/arch/pull/1"
                                      :idle-timeout? false :shutdown? false})
                        review-gate! (fn [& _]
                                       (record! :review-gate!)
                                       (when shutdown? (reset! shutdown-requested? true))
                                       {:ok? gate-ok? :gate (when-not gate-ok? :ci) :failure-kind (when-not gate-ok? :check-failure)
                                        :pr-urls ["https://github.com/boxp/arch/pull/1"]})
                        consume-continuation! (fn [_ _ gate] gate)
                        clear-continuation-budget! (fn [_] nil)]
            (process-card! {:ticket-id "TEST-LOCK-LOST" :lane "In Progress" :status "in-progress"}))
          (finally
            (reset! shutdown-requested? false)))
        (let [expected [[:append-note! "TEST-LOCK-LOST"
                         "Codex task-board run lock-lost-run started from In Progress with action implement using claude-fable."]
                        [:review-gate!]
                        [:mark-run! :interrupted "lock ownership lost before lifecycle commit"]]]
          (if (and (= expected @calls) (zero? @committing-cards))
            (println (str "PASS: " label))
            (do
              (println (str "FAIL: " label " committing=" @committing-cards " calls=" (pr-str @calls)))
              (swap! failures conj label))))))

    ;; BOXP-737 (spec R12): a takeover may land before any ownership check of
    ;; the run end. Whatever the point, a run that ends lock-lost has written
    ;; nothing after the agent except its summary (no gate counters, correction
    ;; event, diagnostic, lane or Notes), and a run that passed a check commits.
    (doseq [takeover-at (range 0 4)]
      (let [label (str "takeover before ownership check #" (inc takeover-at)
                       " leaves either a full commit or only the summary")
            calls (atom [])
            checks (atom 0)
            record! (fn [k & args] (swap! calls conj (into [k] args)) nil)
            lock {:run-id "takeover-point-run" :owner-id "test-owner"}]
        (with-redefs [ticket-frontmatter (fn [_] {:assignee "claude-fable"})
                      candidate-action (fn [& _] :implement)
                      acquire-lock! (fn [& _] lock)
                      heartbeat! (fn [& _] (future nil))
                      lifecycle-commit-owner? (fn [& _] (< (dec (swap! checks inc)) takeover-at))
                      move-card! (partial record! :move-card!)
                      update-frontmatter! (partial record! :update-frontmatter!)
                      append-note! (fn [_ note] (when-not (str/starts-with? note "Codex task-board run takeover-point-run started")
                                                  (record! :append-note!)))
                      mark-run! (fn [_ _ status m] (record! :mark-run! status (:reason m)))
                      release-lock! (partial record! :release-lock!)
                      block-ticket! (fn [& _] (record! :block-ticket!) true)
                      restore-card-state! (partial record! :restore-card-state!)
                      record-ai-ops-gate! (partial record! :record-ai-ops-gate!)
                      record-ai-ops-event! (fn [_ _ _ _ word _]
                                             (when-not (= "started" word)
                                               (record! :record-ai-ops-event! word)))
                      record-ai-ops-finish! (partial record! :record-ai-ops-finish!)
                      record-task-board-event! (partial record! :record-task-board-event!)
                      persist-pr-gate-diagnostic! (fn [& _] (record! :persist-pr-gate-diagnostic!) nil)
                      record-gate-pr-registrations! (fn [& _] (record! :record-gate-pr-registrations!))
                      record-same-file-review-streak! (fn [& _] nil)
                      record-pr-gate-failure! (fn [_ _ _ gate] (record! :record-pr-gate-failure!) gate)
                      clear-pr-gate-retries! (partial record! :clear-pr-gate-retries!)
                      reserve-gate-budget-run! (fn [& _] true)
                      ;; BOXP-826: these harnesses test the lifecycle order, not the assignment check.
                      end-assignment-transition (fn [_ _ revision _] (if revision {:kind :superseded :revision revision} {:kind :normal}))
                      pending-assignment-check? (fn [_] false)
                      start-state-current? (fn [& _] true)
                      log! (fn [& _] nil)
                      run-agent! (fn [& _]
                                   {:exit 0 :result "continue" :run-id (:run-id lock)
                                    :dir "/nonexistent" :last-message "https://github.com/boxp/arch/pull/1"
                                    :idle-timeout? false :shutdown? false})
                      review-gate! (fn [& _]
                                     {:ok? false :gate :ci :failure-kind :check-failure :retryable? true
                                      :pr-urls ["https://github.com/boxp/arch/pull/1"]})
                      consume-continuation! (fn [_ _ gate] gate)
                      clear-continuation-budget! (fn [_] nil)]
          (process-card! {:ticket-id "TEST-TAKEOVER-POINT" :lane "In Progress" :status "in-progress"}))
        (let [c @calls
              lost? (some #{[:mark-run! :interrupted "lock ownership lost before lifecycle commit"]} c)
              ok? (if lost?
                    (= [[:mark-run! :interrupted "lock ownership lost before lifecycle commit"]] c)
                    (and (some #(= :record-ai-ops-gate! (first %)) c)
                         (some #(= :release-lock! (first %)) c)))]
          (if (and ok? (zero? @committing-cards) (= (boolean lost?) (zero? takeover-at)))
            (println (str "PASS: " label))
            (do
              (println (str "FAIL: " label " committing=" @committing-cards " calls=" (pr-str c)))
              (swap! failures conj label))))))

    ;; BOXP-737 (spec R9): `call-as-lock-owner!` runs its write only while the
    ;; lock file still is this run's lock (checked under the ticket guard).
    (let [dir (str (fs/create-temp-dir {:prefix "boxp737-owner-write"}))
          mine {:ticket "TEST-OWNER-WRITE" :run-id "old-run" :owner-id "o1" :owner-instance-id "i1"}
          theirs (assoc mine :run-id "new-run" :owner-instance-id "i2")
          writes (atom [])]
      (with-redefs [root (constantly dir)]
        (fs/create-dirs (fs/parent (lock-path "TEST-OWNER-WRITE")))
        (write-edn-file! (lock-path "TEST-OWNER-WRITE") mine)
        (let [owned (call-as-lock-owner! "TEST-OWNER-WRITE" mine #(swap! writes conj :owned))
              _ (write-edn-file! (lock-path "TEST-OWNER-WRITE") theirs)
              taken (call-as-lock-owner! "TEST-OWNER-WRITE" mine #(swap! writes conj :taken))
              _ (fs/delete-if-exists (lock-path "TEST-OWNER-WRITE"))
              released (call-as-lock-owner! "TEST-OWNER-WRITE" mine #(swap! writes conj :released))
              label "owner-guarded write runs only while the lock is this run's lock"]
          (if (and (= [true false false] [owned taken released]) (= [:owned] @writes)
                   (not (fs/exists? (lock-path "TEST-OWNER-WRITE"))))
            (println (str "PASS: " label))
            (do (println (str "FAIL: " label " results=" (pr-str [owned taken released]) " writes=" (pr-str @writes)))
                (swap! failures conj label)))))
      (fs/delete-tree dir))

    ;; BOXP-1093: the runner publishes (push / PR) only while this run owns the
    ;; ticket lock, inside the ticket guard; a run that lost its lock publishes nothing,
    ;; and a takeover attempted during the publish waits until it ends.
    (let [dir (str (fs/create-temp-dir {:prefix "boxp1093-publish-owner"}))
          t "TEST-PUBLISH-OWNER"
          mine {:ticket t :run-id "old-run" :owner-id "o1" :owner-instance-id "i1" :heartbeat-at "2000-01-01T00:00:00Z"}
          theirs (assoc mine :run-id "new-run" :owner-instance-id "i2")
          pushes (atom [])
          label "coder publish runs only as the lock owner, fenced against takeover"]
      (with-redefs [root (constantly dir)]
        (fs/create-dirs (fs/parent (lock-path t)))
        (write-edn-file! (lock-path t) mine)
        (let [takeover-ran (promise)
              owned (localllm-coder-publish-as-owner!
                     t mine
                     (fn []
                       ;; another runner tries to take the lock over while we publish
                       (let [f (future (with-ticket-lock-guard t #(do (write-edn-file! (lock-path t) theirs)
                                                                       (deliver takeover-ran (count @pushes)))))]
                         (Thread/sleep 200)
                         (swap! pushes conj :owned)
                         [{:repo "o/r" :ok? true}])))
              takeover-after (deref takeover-ran 5000 :timeout)
              refreshed? (not= "2000-01-01T00:00:00Z" (:heartbeat-at (read-edn-file (lock-path t) nil)))
              lost (localllm-coder-publish-as-owner! t mine (fn [] (swap! pushes conj :lost) [{:repo "o/r" :ok? true}]))]
          (if (and (= [{:repo "o/r" :ok? true}] owned)
                   (= 1 takeover-after)
                   (= [:owned] @pushes)
                   (= ["publish-lock-lost"] (mapv :category lost))
                   (not-any? :ok? lost))
            (println (str "PASS: " label))
            (do (println (str "FAIL: " label " owned=" (pr-str owned) " takeover-after=" (pr-str takeover-after)
                              " pushes=" (pr-str @pushes) " lost=" (pr-str lost) " refreshed=" refreshed?))
                (swap! failures conj label)))))
      (fs/delete-tree dir))

    ;; BOXP-1110: the review PR record is written once per run, only while this
    ;; run owns the ticket lock (spec 確認用PRの記録 3, 4).
    (let [dir (str (fs/create-temp-dir {:prefix "boxp1110-review-pr"}))
          tv (str (fs/path dir "vault"))
          t "TEST-REVIEW-PR"
          mine {:ticket t :run-id "R1" :owner-id "o1" :owner-instance-id "i1" :heartbeat-at (now-str)}
          theirs (assoc mine :run-id "R2" :owner-instance-id "i2")
          note "確認用PR記録 run=R1: 作成 https://github.com/o/r/pull/9 (o/r)"
          label "coder review PR record is written once per run and only by the lock owner"]
      (fs/create-dirs (fs/path tv "Tickets"))
      (spit (str (fs/path tv "Tickets" (str t ".md"))) (str "---\nid: " t "\nstatus: in-progress\n---\n\n# " t "\n\n## Notes\n\n"))
      (with-redefs [root (constantly dir) vault (constantly tv)]
        (fs/create-dirs (fs/parent (lock-path t)))
        (write-edn-file! (lock-path t) mine)
        (let [first-write (record-localllm-coder-review-pr! t mine "R1" note)
              again (record-localllm-coder-review-pr! t mine "R1" note)
              _ (write-edn-file! (lock-path t) theirs)
              lost (record-localllm-coder-review-pr! t mine "R1" (str/replace note "R1" "R1x"))
              text (slurp (str (ticket-path t)))
              lines (filter #(str/includes? % "確認用PR記録 run=R1") (str/split-lines text))]
          (if (and (= :recorded first-write) (= :duplicate again) (= :lock-lost lost)
                   (= 1 (count lines)) (str/includes? (first lines) "https://github.com/o/r/pull/9")
                   (not (str/includes? text "R1x")))
            (println (str "PASS: " label))
            (do (println (str "FAIL: " label " results=" (pr-str [first-write again lost]) " lines=" (pr-str lines)))
                (swap! failures conj label)))))
      (fs/delete-tree dir))

    ;; BOXP-737 (spec R10): the ownership check and the writes of the lifecycle
    ;; commit form one ticket-guard critical section. A takeover attempted after
    ;; the check (here: while the card moves) waits until every commit write of
    ;; the old owner is done, on the normal path and on the exception path.
    (doseq [[label fail-move?]
            [["takeover during the lifecycle commit waits until the owner's writes are done" false]
             ["takeover during the exception path waits until the owner's writes are done" true]]]
      (let [dir (str (fs/create-temp-dir {:prefix "boxp737-commit-guard"}))
            ticket "TEST-COMMIT-GUARD"
            mine {:ticket ticket :run-id "old-run" :owner-id "o1" :owner-instance-id "i1"
                  :heartbeat-at (now-str)}
            theirs (assoc mine :run-id "new-run" :owner-instance-id "i2")
            takeover (atom nil)
            seen (atom [])
            write! (fn [k & _]
                     (when-let [t @takeover] (swap! seen conj [k (realized? t)]))
                     nil)]
        (with-redefs [root (constantly dir)
                      ticket-frontmatter (fn [_] {:assignee "claude-fable"})
                      candidate-action (fn [& _] :implement)
                      acquire-lock! (fn [& _]
                                      (fs/create-dirs (fs/parent (lock-path ticket)))
                                      (write-edn-file! (lock-path ticket) mine)
                                      mine)
                      heartbeat! (fn [& _] (future nil))
                      move-card! (fn [_ next-status & _]
                                   (when (not= "in-progress" next-status)
                                     (reset! takeover (future
                                                        (with-ticket-lock-guard
                                                         ticket
                                                         #(do (write-edn-file! (lock-path ticket) theirs) :taken))))
                                     (Thread/sleep 300)
                                     (write! :move-card!)
                                     (when fail-move? (throw (ex-info "forced move failure" {})))))
                      update-frontmatter! (partial write! :update-frontmatter!)
                      append-note! (partial write! :append-note!)
                      mark-run! (partial write! :mark-run!)
                      block-ticket! (fn [& _] (write! :block-ticket!) true)
                      restore-card-state! (partial write! :restore-card-state!)
                      record-ai-ops-gate! (fn [& _] nil)
                      record-ai-ops-event! (fn [& _] nil)
                      record-ai-ops-finish! (partial write! :record-ai-ops-finish!)
                      record-task-board-event! (partial write! :record-task-board-event!)
                      persist-pr-gate-diagnostic! (fn [& _] nil)
                      record-gate-pr-registrations! (fn [& _] nil)
                      record-same-file-review-streak! (fn [& _] nil)
                      record-pr-gate-failure! (fn [_ _ _ gate] gate)
                      clear-pr-gate-retries! (fn [& _] nil)
                      reserve-gate-budget-run! (fn [& _] true)
                      ;; BOXP-826: these harnesses test the lifecycle order, not the assignment check.
                      end-assignment-transition (fn [_ _ revision _] (if revision {:kind :superseded :revision revision} {:kind :normal}))
                      pending-assignment-check? (fn [_] false)
                      start-state-current? (fn [& _] true)
                      superseded-revision (fn [& _] nil)
                      final-status (fn [& _] "ready")
                      log! (fn [& _] nil)
                      conflict-observe! (fn [& _] nil)
                      run-agent! (fn [& _]
                                   {:exit 0 :result "continue" :run-id (:run-id mine)
                                    :dir "/nonexistent" :last-message "https://github.com/boxp/arch/pull/1"
                                    :idle-timeout? false :shutdown? false})
                      review-gate! (fn [& _] {:ok? true :pr-urls []})
                      consume-continuation! (fn [_ _ gate] gate)
                      clear-continuation-budget! (fn [_] nil)]
          (process-card! {:ticket-id ticket :lane "In Progress" :status "in-progress"})
          (let [taken (some-> @takeover (deref 5000 ::timeout))
                final-lock (read-edn-file (lock-path ticket) nil)
                ok? (and (= :taken taken)
                         (seq @seen)
                         (every? (comp false? second) @seen)
                         (if fail-move?
                           (some #{[:block-ticket! false]} @seen)
                           (some #{[:append-note! false]} @seen))
                         (same-ticket-lock? theirs final-lock)
                         (zero? @committing-cards))]
            (if ok?
              (println (str "PASS: " label))
              (do (println (str "FAIL: " label " taken=" (pr-str taken) " seen=" (pr-str @seen)
                                " committing=" @committing-cards))
                  (swap! failures conj label)))))
        (fs/delete-tree dir)))

    ;; BOXP-737 (spec R11): lock order is budget lock -> ticket guard. A run that
    ;; holds the budget lock and waits for the ticket guard (budget reservation,
    ;; gate budget stop) must not deadlock with a lifecycle commit that writes the
    ;; gate / continuation budgets.
    (let [dir (str (fs/create-temp-dir {:prefix "boxp737-lock-order"}))
          ticket "TEST-LOCK-ORDER"
          mine {:ticket ticket :run-id "old-run" :owner-id "o1" :owner-instance-id "i1"
                :heartbeat-at (now-str)}
          other (atom nil)
          label "lifecycle commit and a budget-then-guard run do not deadlock"]
      (with-redefs [root (constantly dir)
                    ticket-frontmatter (fn [_] {:assignee "claude-fable"})
                    candidate-action (fn [& _] :implement)
                    acquire-lock! (fn [& _]
                                    (fs/create-dirs (fs/parent (lock-path ticket)))
                                    (write-edn-file! (lock-path ticket) mine)
                                    mine)
                    heartbeat! (fn [& _] (future nil))
                    move-card! (fn [& _] nil)
                    update-frontmatter! (fn [& _] nil)
                    append-note! (fn [& _] nil)
                    mark-run! (fn [& _] nil)
                    block-ticket! (fn [& _] true)
                    restore-card-state! (fn [& _] nil)
                    record-ai-ops-gate! (fn [& _] nil)
                    record-ai-ops-event! (fn [& _] nil)
                    record-ai-ops-finish! (fn [& _] nil)
                    record-task-board-event! (fn [& _] nil)
                    persist-pr-gate-diagnostic! (fn [& _] nil)
                    ;; The commit's budget write: another run first takes the
                    ;; budget lock and then wants this ticket's guard.
                    record-gate-pr-registrations! (fn [& _]
                                                    (reset! other (future
                                                                    (with-gate-failure-budget-lock
                                                                     (fn []
                                                                       (Thread/sleep 200)
                                                                       (with-ticket-lock-guard ticket (constantly :reserved))))))
                                                    (Thread/sleep 100)
                                                    (with-gate-failure-budget-lock (constantly nil)))
                    record-same-file-review-streak! (fn [& _] nil)
                    record-pr-gate-failure! (fn [_ _ _ gate] gate)
                    clear-pr-gate-retries! (fn [& _] nil)
                    reserve-gate-budget-run! (fn [& _] true)
                    ;; BOXP-826: these harnesses test the lifecycle order, not the assignment check.
                    end-assignment-transition (fn [_ _ revision _] (if revision {:kind :superseded :revision revision} {:kind :normal}))
                    pending-assignment-check? (fn [_] false)
                    start-state-current? (fn [& _] true)
                    superseded-revision (fn [& _] nil)
                    final-status (fn [& _] "ready")
                    log! (fn [& _] nil)
                    conflict-observe! (fn [& _] nil)
                    run-agent! (fn [& _]
                                 {:exit 0 :result "continue" :run-id (:run-id mine)
                                  :dir "/nonexistent" :last-message "https://github.com/boxp/arch/pull/1"
                                  :idle-timeout? false :shutdown? false})
                    review-gate! (fn [& _] {:ok? true :pr-urls []})
                    consume-continuation! (fn [_ _ gate] gate)
                    clear-continuation-budget! (fn [_] nil)]
        (let [run (future (process-card! {:ticket-id ticket :lane "In Progress" :status "in-progress"}) :done)
              finished (deref run 10000 ::deadlock)
              reserved (some-> @other (deref 5000 ::deadlock))]
          (if (and (= :done finished) (= :reserved reserved))
            (println (str "PASS: " label))
            (do (println (str "FAIL: " label " commit=" (pr-str finished) " other=" (pr-str reserved)))
                (swap! failures conj label)))))
      (fs/delete-tree dir))

    ;; BOXP-737 (spec R11): the inverse order is refused instead of waiting; the
    ;; budget lock re-enters on the same thread.
    (let [dir (str (fs/create-temp-dir {:prefix "boxp737-lock-order-check"}))
          label "budget lock under a ticket guard is refused; budget then guard and re-entry work"]
      (with-redefs [root (constantly dir)]
        (let [inverse (try (with-ticket-lock-guard "TEST-ORDER"
                             #(with-gate-failure-budget-lock (constantly :entered)))
                           (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))
              forward (with-lifecycle-commit-locks "TEST-ORDER"
                        #(with-gate-failure-budget-lock (constantly :entered)))
              after (with-gate-failure-budget-lock (constantly :free))]
          (if (and (= ::lock-order-violation inverse) (= :entered forward) (= :free after)
                   (not (current-thread-holds-ticket-guard?)))
            (println (str "PASS: " label))
            (do (println (str "FAIL: " label " " (pr-str [inverse forward after])))
                (swap! failures conj label)))))
      (fs/delete-tree dir))

    ;; BOXP-737 (spec R13): the lifecycle commit holds the ticket guard and then
    ;; creates a recheck reservation (guard -> recheck lock) while the recheck
    ;; sweep handles a due reservation of the same ticket. Neither may wait for
    ;; the other forever.
    (let [dir (str (fs/create-temp-dir {:prefix "boxp737-recheck-order"}))
          ticket "TEST-RECHECK-ORDER"
          label "lifecycle commit creating a recheck and the recheck sweep of the same ticket do not deadlock"
          db (atom {ticket {:id "rc-1" :ticket ticket :state :pending :due "2020-01-01T00:00:00Z"}})]
      (with-redefs [root (constantly dir)
                    read-rechecks (fn [] @db)
                    write-rechecks! (fn [v] (reset! db v))
                    ticket-path (fn [_] (fs/path dir "no-such-ticket.md"))
                    read-lines (fn [_] [])
                    log! (fn [& _] nil)]
        (let [commit (future (with-lifecycle-commit-locks ticket
                               (fn []
                                 (Thread/sleep 300)
                                 (with-recheck-lock (constantly :created)))))
              _ (Thread/sleep 100)
              sweep (future (sweep-rechecks!) :swept)
              c (deref commit 5000 ::deadlock)
              s (deref sweep 5000 ::deadlock)]
          (if (and (= :created c) (= :swept s) (= :superseded (get-in @db [ticket :state])))
            (println (str "PASS: " label))
            (do (println (str "FAIL: " label " commit=" (pr-str c) " sweep=" (pr-str s)))
                (swap! failures conj label)))))
      (fs/delete-tree dir))

    ;; BOXP-737 (spec R13): outer locks -> ticket guard -> inner locks. Every
    ;; inverse acquisition is refused instead of waiting; forward order and
    ;; same-thread re-entry work.
    (let [dir (str (fs/create-temp-dir {:prefix "boxp737-lock-layers"}))
          label "lock layers: inverse acquisitions are refused, forward order and re-entry work"
          refused (fn [f] (try (f) :entered
                               (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))]
      (with-redefs [root (constantly dir)]
        (let [results
              {:guard-under-recheck (refused #(with-recheck-lock
                                                (fn [] (with-ticket-lock-guard "TEST-LAYER" (constantly nil)))))
               :guard-under-same-file (refused #(with-same-file-review-lock
                                                  (fn [] (with-ticket-lock-guard "TEST-LAYER" (constantly nil)))))
               :owner-under-guard (refused #(with-ticket-lock-guard "TEST-LAYER"
                                              (fn [] (with-owner-lock-guard "test-owner" (constantly nil)))))
               :budget-under-recheck (refused #(with-recheck-lock
                                                 (fn [] (with-gate-failure-budget-lock (constantly nil)))))
               :owner-then-guard (refused #(with-owner-lock-guard "test-owner"
                                             (fn [] (with-ticket-lock-guard "TEST-LAYER" (constantly nil)))))
               :guard-then-inner (refused #(with-ticket-lock-guard "TEST-LAYER"
                                             (fn [] (with-recheck-lock
                                                      (fn [] (with-same-file-review-lock (constantly nil)))))))
               :guard-reentry-under-inner (refused #(with-ticket-lock-guard "TEST-LAYER"
                                                      (fn [] (with-recheck-lock
                                                               (fn [] (with-ticket-lock-guard "TEST-LAYER" (constantly nil)))))))
               :free-after (refused #(with-recheck-lock
                                       (fn [] nil)))}
              expected {:guard-under-recheck ::lock-order-violation
                        :guard-under-same-file ::lock-order-violation
                        :owner-under-guard ::lock-order-violation
                        :budget-under-recheck ::lock-order-violation
                        :owner-then-guard :entered
                        :guard-then-inner :entered
                        :guard-reentry-under-inner :entered
                        :free-after :entered}]
          (if (and (= expected results) (not (current-thread-holds-ticket-guard?)))
            (println (str "PASS: " label))
            (do (println (str "FAIL: " label " " (pr-str results)))
                (swap! failures conj label)))))
      (fs/delete-tree dir))

    ;; BOXP-737 (spec R8): the PR conflict observation runs in a future after
    ;; the review gate. It may write its record only once this run passed the
    ;; ownership check of its lifecycle commit; a run whose lock was taken over
    ;; before the commit check records nothing. R9: also a
    ;; run that committed as owner but lost the lock while the PR fetch ran
    ;; records nothing, because the write itself is guarded by ownership.
    (doseq [[label owner-answers owner-at-write? expect-record?]
            [["PR conflict observation is not recorded after the lock was lost before the commit" [false] true false]
             ["PR conflict observation is not recorded when the lock was lost during the PR fetch" [true] false false]
             ["PR conflict observation is recorded when the run committed as lock owner" [true] true true]]]
      (let [calls (atom [])
            answers (atom owner-answers)
            settled (promise)
            lock {:run-id "pr-observe-run" :owner-id "test-owner"}]
        (with-redefs [ticket-frontmatter (fn [_] {:assignee "claude-fable"})
                      candidate-action (fn [& _] :implement)
                      acquire-lock! (fn [& _] lock)
                      heartbeat! (fn [& _] (future nil))
                      lifecycle-commit-owner? (fn [& _] (let [[a & more] @answers]
                                                          (reset! answers (vec more))
                                                          (boolean a)))
                      call-as-lock-owner! (fn [_ _ f] (if owner-at-write? (do (f) true) false))
                      move-card! (fn [& _] nil)
                      update-frontmatter! (fn [& _] nil)
                      append-note! (fn [& _] nil)
                      mark-run! (fn [& _] nil)
                      release-lock! (fn [& _] nil)
                      block-ticket! (fn [& _] true)
                      restore-card-state! (fn [& _] nil)
                      record-ai-ops-gate! (fn [& _] nil)
                      record-ai-ops-event! (fn [& _] nil)
                      record-ai-ops-finish! (fn [& _] nil)
                      record-task-board-event! (fn [& _] nil)
                      persist-pr-gate-diagnostic! (fn [& _] nil)
                      record-gate-pr-registrations! (fn [& _] nil)
                      record-same-file-review-streak! (fn [& _] nil)
                      record-pr-gate-failure! (fn [_ _ _ gate] gate)
                      clear-pr-gate-retries! (fn [& _] nil)
                      reserve-gate-budget-run! (fn [& _] true)
                      ;; BOXP-826: these harnesses test the lifecycle order, not the assignment check.
                      end-assignment-transition (fn [_ _ revision _] (if revision {:kind :superseded :revision revision} {:kind :normal}))
                      pending-assignment-check? (fn [_] false)
                      start-state-current? (fn [& _] true)
                      final-status (fn [& _] "ready")
                      log! (fn [msg]
                             (when (str/includes? (str msg) "conflict observation PR record skipped")
                               (swap! calls conj :skipped)
                               (deliver settled true)))
                      conflict-observe! (fn [f & _]
                                          (case f
                                            task-board-conflict/enabled? true
                                            task-board-conflict/fetch-pr {:head "abc"}
                                            task-board-conflict/record-pr! (do (swap! calls conj :record-pr!)
                                                                               (deliver settled true))
                                            nil))
                      run-agent! (fn [& _]
                                   {:exit 0 :result "continue" :run-id (:run-id lock)
                                    :dir "/nonexistent" :last-message "https://github.com/boxp/arch/pull/1"
                                    :idle-timeout? false :shutdown? false})
                      review-gate! (fn [& _] {:ok? true :pr-urls ["https://github.com/boxp/arch/pull/1"]})
                      consume-continuation! (fn [_ _ gate] gate)
                      clear-continuation-budget! (fn [_] nil)]
          (try (process-card! {:ticket-id "TEST-PR-OBSERVE" :lane "In Progress" :status "in-progress"})
               (catch Throwable _ nil))
          (deref settled 5000 nil))
        (if (= (if expect-record? [:record-pr!] [:skipped]) @calls)
          (println (str "PASS: " label))
          (do
            (println (str "FAIL: " label " calls=" (pr-str @calls)))
            (swap! failures conj label)))))

    ;; The hook's finalize wait must cover a lifecycle commit that began before
    ;; the flag was raised, not only `in-flight-futures`. A commit is waited for
    ;; up to the shutdown commit budget (measured from the hook start), not only
    ;; the short finalize window, and is given up at the budget so the Pod
    ;; still exits inside terminationGracePeriodSeconds.
    (doseq [{:keys [label finalize budget hold-ms probe-ms expect-early? expect-log]}
            [{:label "shutdown finalize wait covers an in-progress lifecycle commit"
              :finalize 3 :budget 10 :hold-ms 500 :probe-ms 500
              :expect-early? false
              :expect-log "shutdown: in-flight card processing finalized"}
             {:label "shutdown finalize wait covers a lifecycle commit longer than the finalize window"
              :finalize 1 :budget 10 :hold-ms 2500 :probe-ms 2000
              :expect-early? false
              :expect-log "shutdown: in-flight card processing finalized"}
             {:label "shutdown finalize wait gives up a lifecycle commit at the shutdown commit budget"
              :finalize 1 :budget 2 :hold-ms 5000 :probe-ms 3500
              :expect-early? true
              :expect-log "shutdown: 1 lifecycle commit(s) still in progress 2s after the shutdown started; exiting to stay inside terminationGracePeriodSeconds, the next owner recovers the card through the planned-shutdown marker"}]]
      (let [logs (atom [])]
        (try
          (reset! shutdown-started-at-ms nil)
          (swap! committing-cards inc)
          (let [waiter (future (with-redefs [shutdown-finalize-seconds (constantly finalize)
                                             shutdown-commit-budget-seconds (constantly budget)
                                             log! (fn [m] (swap! logs conj m))]
                                 (await-in-flight-finalization!)))
                releaser (future (Thread/sleep hold-ms) (swap! committing-cards dec))]
            (Thread/sleep probe-ms)
            (let [returned-early? (future-done? waiter)]
              @releaser
              (deref waiter 5000 :timeout)
              (if (and (= (boolean expect-early?) returned-early?)
                       (future-done? waiter)
                       (some #(= expect-log %) @logs))
                (println (str "PASS: " label))
                (do
                  (println (str "FAIL: " label " early=" returned-early? " logs=" (pr-str @logs)))
                  (swap! failures conj label)))))
          (finally
            (reset! committing-cards 0)
            (reset! shutdown-started-at-ms nil)))))

    (doseq [[label actual expected]
            (concat
             (for [[status expected] {"backlog" nil "ready" :implement "in-progress" :implement
                                      "review" :review-fix "blocked" :blocked-retry "done" nil}]
               [(str "coder route " status) (candidate-action {:status status} "localllm-coder") expected])
             ;; BOXP-630: Antigravity CLI worker.
             (for [[status expected] {"backlog" :groom "ready" :implement "in-progress" :implement
                                      "review" :review-fix "blocked" :blocked-retry "done" nil}]
               [(str "antigravity route " status) (candidate-action {:status status} "antigravity") expected])
             (let [ws {:workspace-dir "/ws/repo" :repos []}
                   args (with-redefs [vault (constantly "/vault") workspace-add-dirs (constantly ["/ws"])]
                          (antigravity-args "/runs/r/prompt.md" "/runs/r" ws nil))
                   pinned (with-redefs [vault (constantly "/vault") workspace-add-dirs (constantly [])]
                            (antigravity-args "/runs/r/prompt.md" "/runs/r" ws "gemini-4-argon"))
                   choice (fn [fm env-model] (with-redefs [antigravity-model (constantly env-model)] (antigravity-model-choice fm)))
                   list-dir (fs/create-temp-dir)
                   fake-agy (fs/path list-dir "agy")
                   _ (spit (str fake-agy) (str "#!/bin/sh\n"
                                               "[ \"$1\" = models ] || exit 9\n"
                                               "printf 'gemini-4-neon-xhigh            Gemini 4 Neon (XHigh)\\n'\n"
                                               "printf 'gemini-4-neon-high             Gemini 4 Neon (High)\\n...\\n'\n"))
                   _ (fs/set-posix-file-permissions fake-agy "rwx------")
                   listing (fn [model bin] (with-redefs [env (fn [k d] (if (= k "CODEX_TASK_BOARD_ANTIGRAVITY_BIN") bin d))]
                                             (dissoc (antigravity-model-listing! model list-dir {"PATH" (System/getenv "PATH")}) :model-list)))
                   init-tmp (fs/create-temp-file)
                   _ (spit (str init-tmp) (str "{\"event\":\"init\",\"conversation_id\":\"c\",\"init\":{\"cwd\":\"/ws\",\"model\":\"gemini-4-neon-high\"}}\n"
                                               "{\"event\":\"result\",\"result\":{\"status\":\"SUCCESS\"}}\n"))
                   init (antigravity-stream-init init-tmp)
                   neon {:model "gemini-4-neon-high" :model-source :ticket}
                   after (fn [xs flag] (second (drop-while #(not= flag %) xs)))
                   tmp (fs/create-temp-file)
                   _ (spit (str tmp) (str "{\"event\":\"init\",\"cwd\":\"/ws\"}\n"
                                          "not json\n"
                                          "{\"event\":\"result\",\"result\":{\"status\":\"SUCCESS\",\"response\":\"done\\nTASK_BOARD_RESULT: done\",\"usage\":{\"total_tokens\":3}}}\n"))
                   parsed (antigravity-stream-result tmp)]
               [["antigravity supported" (supported-assignee? "antigravity") true]
                ["antigravity not claude" (claude-assignee? "antigravity") false]
                ["antigravity runtime" (assignee-runtime "antigravity") "antigravity-cli"]
                ["antigravity no delegation" ((juxt delegation-required? delegation-optional-for?) "antigravity") [false false]]
                ["antigravity todo contract" (todo-contract-agent? "antigravity") true]
                ["antigravity binary" (first args) "agy"]
                ["antigravity headless prompt points at file" (boolean (str/includes? (after args "--print") "/runs/r/prompt.md")) true]
                ["antigravity stream output" (after args "--output-format") "stream-json"]
                ["antigravity never uses AI credits" (json/parse-string (after args "--settings")) {"useG1Credits" false}]
                ["antigravity add dirs" (->> args (partition 2 1) (filter #(= "--add-dir" (first %))) (mapv second)) ["/vault" "/runs/r" "/ws"]]
                ["antigravity default model" (some #{"--model"} args) nil]
                ["antigravity pinned model" (after pinned "--model") "gemini-4-argon"]
                ;; BOXP-640: ticket slug, then the env var, then the CLI default.
                ["antigravity model from ticket" (choice {:antigravity-model "gemini-4-neon-high"} "gemini-4-argon") neon]
                ["antigravity quoted ticket model" (:model (choice {:antigravity-model "\"gemini-4-neon-high\""} nil)) "gemini-4-neon-high"]
                ["antigravity model from env" (choice {} "gemini-4-argon") {:model "gemini-4-argon" :model-source :env}]
                ["antigravity cli default" (choice {:antigravity-model ""} nil) {:model "agy-default" :model-source :cli-default}]
                ["antigravity flag-like ticket model refused" (choice {:antigravity-model "--agent x"} nil)
                 {:model "agy-default" :model-source :cli-default :model-request-invalid true}]
                ["antigravity default is not pinned" (antigravity-pinned-model {:model "agy-default" :model-source :cli-default}) nil]
                ["antigravity listed slugs" (antigravity-listed-models "gemini-4-neon-high             Gemini 4 Neon (High)\n...\n\ngemini-pro-orchestrator  Orchestrator (Carbon)")
                 #{"gemini-4-neon-high" "gemini-pro-orchestrator"}]
                ["antigravity models listing has neon" (listing "gemini-4-neon-high" (str fake-agy)) {:model-listed true}]
                ["antigravity models listing lacks slug" (listing "gemini-4-neon-max" (str fake-agy)) {:model-listed false}]
                ["antigravity models listing kept" (str/includes? (slurp (str (fs/path list-dir "agy-models.txt"))) "gemini-4-neon-high") true]
                ["antigravity models listing failure" (listing "gemini-4-neon-high" "/bin/false") {:model-list-exit 1}]
                ["antigravity init event" init {:cwd "/ws" :model "gemini-4-neon-high"}]
                ["antigravity init without model" (antigravity-stream-init tmp) {:cwd "/ws"}]
                ["antigravity pinned model confirmed" (antigravity-model-evidence neon init {:status "SUCCESS"})
                 {:init-model "gemini-4-neon-high" :model-confirmed true}]
                ["antigravity failed run not confirmed" (:model-confirmed (antigravity-model-evidence neon init {:status "ERROR"})) false]
                ["antigravity other init model not confirmed" (:model-confirmed (antigravity-model-evidence {:model "gemini-4-neon-xhigh" :model-source :env} init {:status "SUCCESS"})) false]
                ["antigravity cli default never confirmed" (antigravity-model-evidence {:model "agy-default" :model-source :cli-default} {:cwd "/ws"} {:status "SUCCESS"})
                 {:model-confirmed false}]
                ["antigravity bypass" (some #{"--dangerously-skip-permissions"} args) "--dangerously-skip-permissions"]
                ["antigravity env drops api billing"
                 (antigravity-env {"PATH" "/bin" "GEMINI_API_KEY" "k" "GOOGLE_API_KEY" "k" "AGY_ADC_AUTH" "true" "GOOGLE_APPLICATION_CREDENTIALS" "/c"} {"CODEX_TASK_BOARD_RUN_ID" "r"})
                 {"PATH" "/bin" "CODEX_TASK_BOARD_RUN_ID" "r"}]
                ["antigravity result event" (select-keys parsed [:status :response]) {:status "SUCCESS" :response "done\nTASK_BOARD_RESULT: done"}]
                ["antigravity success message" (antigravity-last-message parsed) "done\nTASK_BOARD_RESULT: done"]
                ["antigravity missing result" (antigravity-stream-result (str tmp ".missing")) nil]
                ["antigravity failure kinds" (mapv antigravity-failure-kind [{:status "SUCCESS"} {:status "ERROR" :error "RESOURCE_EXHAUSTED: quota"} {:status "ERROR" :error "authentication failed or timed out"} {:status "ERROR" :error "boom"}])
                 [nil :quota :auth :error]]
                ["antigravity auth outcomes" (mapv antigravity-auth-outcome [{:status "SUCCESS"} {:status "ERROR" :error "RESOURCE_EXHAUSTED: quota"} {:status "ERROR" :error "authentication failed or timed out"} {:status "ERROR" :error "boom"}])
                 [:success nil :auth nil]]
                ["antigravity quota message has no marker" (let [m (antigravity-last-message {:status "ERROR" :error "429 quota" :response ""})]
                                                             [(result-marker m) (boolean (str/includes? m "does not fall back"))]) [nil true]]
                ["antigravity no result message" (boolean (str/includes? (antigravity-last-message nil) "no result event")) true]])
             [["coder supported" (supported-assignee? "localllm-coder") true]
              ["coder runtime" (assignee-runtime "localllm-coder") "localllm-coder"]
              ["coder delegation" (delegation-required? "localllm-coder") false]
              ;; BOXP-1121 (spec Projects/localllm-coder-pr-route/spec.md 「終わらない run の停止」):
              ;; expected values come from the spec's table and examples.
              ["coder limits: defaults, 0 disables, invalid or negative falls back"
               [(localllm-coder-limits {})
                (localllm-coder-limits {"CODEX_TASK_BOARD_LOCALLLM_CODER_MAX_SECONDS" "0"
                                        "CODEX_TASK_BOARD_LOCALLLM_CODER_MAX_TOOL_CALLS" "-3"
                                        "CODEX_TASK_BOARD_LOCALLLM_CODER_REPEAT_WINDOW" "x"
                                        "CODEX_TASK_BOARD_LOCALLLM_CODER_REPEAT_MAX_DISTINCT" "5"})]
               [{:max-seconds 7200 :max-tool-calls 250 :repeat-window 20 :repeat-max-distinct 8}
                {:max-seconds 0 :max-tool-calls 250 :repeat-window 20 :repeat-max-distinct 5}]]
              ["coder tool scan: counts tool starts only, ignores toolCallId, survives chunk splits"
               (let [ev (fn [id tool args] (str (json/generate-string {"type" "tool_execution_start" "toolCallId" id "toolName" tool "args" args}) "\n"))
                     text (str (ev "a1" "write" {"path" "/h/pr.md" "content" "題\n本文"})
                               (json/generate-string {"type" "message_update" "text" "\"type\":\"tool_execution_start\""}) "\n"
                               (ev "b2" "bash" {"command" "git status"})
                               (ev "c3" "write" {"path" "/h/pr.md" "content" "題\n本文"})
                               (str/trim-newline (ev "d4" "bash" {"command" "cat /h/pr.md"})))
                     bs (.getBytes text "UTF-8")
                     feed (fn [st chunk] (localllm-coder-tool-scan st chunk (alength ^bytes chunk) 20))
                     st (reduce feed (localllm-coder-tool-scan-init)
                                (map #(java.util.Arrays/copyOfRange bs (int %) (int (min (alength bs) (+ % 7)))) (range 0 (alength bs) 7)))
                     st2 (feed st (.getBytes "\n" "UTF-8"))
                     r (:recent st2)]
                 [(:calls st) (:calls st2) (count (distinct r)) (= (nth r 0) (nth r 2))])
               [3 4 3 true]]
              ["coder tool scan: a tool line over 64 KiB is counted but never equal to another"
               (let [line (str (json/generate-string {"type" "tool_execution_start" "toolCallId" "x" "toolName" "write"
                                                      "args" {"path" "/w/f" "content" (apply str (repeat 70000 "a"))}}) "\n")
                     bs (.getBytes (str line line) "UTF-8")
                     st (localllm-coder-tool-scan (localllm-coder-tool-scan-init) bs (alength bs) 20)]
                 [(:calls st) (count (distinct (:recent st)))])
               [2 2]]
              ["coder tool scan keeps only the last W operations"
               (let [ev (fn [i cmd] (str (json/generate-string {"type" "tool_execution_start" "toolCallId" (str i) "toolName" "bash" "args" {"command" cmd}}) "\n"))
                     bs (.getBytes (str (apply str (map #(ev % (str "ls " %)) (range 25))) (apply str (map #(ev (+ 100 %) "git status") (range 20)))) "UTF-8")
                     st (localllm-coder-tool-scan (localllm-coder-tool-scan-init) bs (alength bs) 20)]
                 [(:calls st) (count (:recent st)) (count (distinct (:recent st)))])
               [45 20 1]]
              ["coder limit check follows the spec table"
               (let [L {:max-seconds 7200 :max-tool-calls 250 :repeat-window 20 :repeat-max-distinct 8}
                     cyc (vec (take 20 (cycle ["w" "s" "c"])))
                     k (fn [lim ms scan] (:kind (localllm-coder-limit-check lim ms scan)))]
                 [(k L 7199999 {:calls 0 :recent []})
                  (k L 7200000 {:calls 0 :recent []})
                  (k L 0 {:calls 250 :recent []})
                  (k L 0 {:calls 251 :recent []})
                  (k L 0 {:calls 20 :recent cyc})
                  (:detail (localllm-coder-limit-check L 0 {:calls 20 :recent cyc}))
                  (k L 0 {:calls 19 :recent (vec (repeat 19 "w"))})
                  (k L 0 {:calls 20 :recent (vec (take 20 (cycle (range 9))))})
                  (k L 0 {:calls 20 :recent (vec (take 20 (cycle (range 8))))})
                  (k {:max-seconds 0 :max-tool-calls 0 :repeat-window 0 :repeat-max-distinct 8} 999999999 {:calls 9999 :recent (vec (repeat 20 "w"))})
                  (:detail (localllm-coder-limit-check L 7200000 {:calls 0 :recent []}))])
               [nil "wall-clock" nil "tool-calls" "tool-repeat" "直近20回で3種類" nil nil "tool-repeat" nil "7200秒"]]
              ["coder limit fn reads events.jsonl increments"
               (let [d (str (fs/create-temp-dir)) f (str d "/events.jsonl")
                     ev (fn [i cmd] (str (json/generate-string {"type" "tool_execution_start" "toolCallId" (str i) "toolName" "bash" "args" {"command" cmd}}) "\n"))]
                 (try (spit f (apply str (map #(ev % (str "echo " %)) (range 10))))
                      (let [check (localllm-coder-limit-fn {:max-seconds 7200 :max-tool-calls 250 :repeat-window 20 :repeat-max-distinct 8} f 0)
                            first-kind (:kind (check 0))
                            _ (spit f (apply str (map #(ev (+ 50 %) (["git status" "cat pr.md"] (mod % 2))) (range 20))) :append true)]
                        [first-kind (:kind (check 1000)) (:kind (check 7200000))])
                      (finally (fs/delete-tree d))))
               [nil "tool-repeat" "wall-clock"]]
              ["coder limit outcome: publish only with diff and pr.md, else the missing parts"
               (let [o (fn [m] ((juxt :result :missing) (localllm-coder-limit-outcome (merge {:stop-category nil :fallback? false :diff-stat "1 file" :pr-md "題\n本文"} m))))]
                 [(o {}) (o {:pr-md nil}) (o {:pr-md "  \n"}) (o {:diff-stat nil}) (o {:diff-stat nil :pr-md nil})
                  (o {:fallback? true}) (o {:stop-category "patch-too-large"})])
               [["owner-acceptance" []] ["blocked" ["pr.md なし"]] ["blocked" ["pr.md なし"]] ["blocked" ["差分なし"]]
                ["blocked" ["差分なし" "pr.md なし"]] ["blocked" ["既定モデル以外の応答"]] ["blocked" ["patch-too-large"]]]]
              ["coder limit blocked message: Owner decision, no automatic retry"
               (let [m (localllm-coder-limit-message {:kind "wall-clock" :detail "7200秒"} {:result "blocked" :missing ["pr.md なし"]} ["/w/arch"] "/r/p.patch")]
                 [(boolean (re-find #"localllm-coder-limit-wall-clock" m)) (boolean (str/includes? m "pr.md なし"))
                  (result-marker m) (wait-reason-marker m)
                  (intended-outcome :implement "blocked" 0) (blocker-category "blocked" 0 {:ok? true} nil)
                  (recheck-plan nil "R" (wait-reason-marker m) (recheck-at-marker m) (java.time.Instant/now))])
               [true true "blocked" "owner-decision" "blocked" "agent-reported-blocked" {:note "再確認予約なし: 本人判断/範囲外待ち"}]]
              ["coder limit notes line"
               [(localllm-coder-limit-note "R" {:kind "tool-repeat" :detail "直近20回で3種類"} {:result "owner-acceptance" :missing []})
                (localllm-coder-limit-note "R" {:kind "wall-clock" :detail "7200秒"} {:result "blocked" :missing ["pr.md なし"]})]
               ["上限停止 run=R: tool-repeat (直近20回で3種類) → 公開経路へ"
                "上限停止 run=R: wall-clock (7200秒) → Blocked（本人判断待ち、自動再試行なし）: pr.md なし"]]
              ["coder limit stops the process group; a natural exit is not a limit stop"
               (let [proc (p/process ["setsid" "sleep" "60"])
                     t0 (System/currentTimeMillis)
                     r (await-agent! proc [] 0 nil {:limit-fn (fn [ms] (when (>= ms 1500) {:kind "wall-clock" :detail "x"}))})
                     took (- (System/currentTimeMillis) t0)
                     natural (await-agent! (p/process ["true"]) [] 0 nil {:limit-fn (constantly nil)})]
                 [(:limit-stop r) (:idle-timeout? r) (<= 1500 took 15000) (.isAlive ^Process (:proc proc)) (:limit-stop natural)])
               [{:kind "wall-clock" :detail "x"} false true false nil]]
              ;; BOXP-1121 review: a limit stop publishes only after the helper
              ;; itself reported "ok" (a missing status file is unknown, not ok),
              ;; and a TERM that reached nothing is not the runner's stop.
              ["coder limit stop category: capacity unknown or signal failure blocks"
               (let [base {:sandbox-empty {:ok? true} :fs-stop nil :status-ok? true :post-stop nil :tampered [] :patch {:ok? true}}
                     c (fn [m] (localllm-coder-limit-stop-category (merge base m)))]
                 [(c {}) (c {:status-ok? false}) (c {:fs-stop {:category "sandbox-fs-budget-exceeded"}})
                  (c {:signal-failed? true}) (c {:sandbox-empty {:ok? false :category "sandbox-not-empty"}})
                  (c {:patch {:ok? false}}) (c {:tampered ["/w"]})])
               [nil "sandbox-status-unknown" "sandbox-fs-budget-exceeded" "limit-signal-failed" "sandbox-not-empty"
                "patch-failed" "worktree-git-tampered"]]
              ;; BOXP-1121 review (P0): "ok stopped" = the TERM stopped a running
              ;; namespace; plain "ok" = it ended on its own first; anything else
              ;; (missing, capacity stop, unknown end) is no verdict.
              ["coder sandbox stop verdict from the helper's status file"
               (let [d (fs/create-temp-dir) f (fs/path d "s")
                     r (fn [text] (if text (spit (str f) text) (fs/delete-if-exists f)) (localllm-coder-sandbox-stop-verdict f))]
                 (try [(r nil) (r "") (r "ok\n") (r "ok stopped\n") (r "ok unknown\n") (r "fs-budget-exceeded x\n") (r "okay\n")]
                      (finally (fs/delete-tree d))))
               [nil nil :natural :stopped nil nil nil]]
              ["coder limit stop: a namespace that ended on its own is a natural exit, a shutdown stays a shutdown"
               (let [s {:kind "wall-clock" :detail "x"}]
                 [(localllm-coder-effective-limit-stop s false :stopped)
                  (localllm-coder-effective-limit-stop s false :natural)
                  (localllm-coder-effective-limit-stop s false nil)
                  (localllm-coder-effective-limit-stop s true :stopped)
                  (localllm-coder-effective-limit-stop nil false :stopped)])
               [{:kind "wall-clock" :detail "x"} nil {:kind "wall-clock" :detail "x"} nil nil]]
              ["coder limit publish: shutdown seen before the publish blocks it, a begun publish is waited for"
               (let [before @shutdown-requested? started (atom nil)]
                 (try
                   (reset! shutdown-requested? false)
                   (let [ok (localllm-coder-limit-publish-unless-shutdown!
                             (fn [] (reset! started @committing-cards) [{:repo "r" :ok? true}]))
                         during @started
                         after-ok @committing-cards
                         _ (reset! shutdown-requested? true)
                         called (atom false)
                         refused (localllm-coder-limit-publish-unless-shutdown! (fn [] (reset! called true) [{:ok? true}]))]
                     [ok during after-ok refused @called @committing-cards])
                   (finally (reset! shutdown-requested? before))))
               [[{:repo "r" :ok? true}] 1 0 [{:repo "*" :ok? false :category "publish-shutdown"}] false 0]]
              ["coder limit stop sends TERM to the helper only, never to the group"
               (let [calls (atom [])
                     real-group signal-agent-process-group!
                     real-leader signal-agent-leader!]
                 (with-redefs [signal-agent-process-group! (fn [process signal] (swap! calls conj [:group signal]) (real-group process signal))
                               signal-agent-leader! (fn [process signal] (swap! calls conj [:leader signal]) (real-leader process signal))]
                   (await-agent! (p/process ["setsid" "sleep" "60"]) [] 0 nil {:limit-fn (constantly {:kind "wall-clock" :detail "x"})}))
                 (vec (filter #(= "TERM" (second %)) @calls)))
               [[:leader "TERM"]]]
              ["coder limit: a planned shutdown is never a limit stop"
               (let [before @shutdown-requested?]
                 (try (reset! shutdown-requested? true)
                      (let [proc (p/process ["setsid" "sleep" "2"])
                            r (await-agent! proc [] 0 nil {:limit-fn (constantly {:kind "wall-clock" :detail "x"})})]
                        [(:limit-stop r) (:shutdown? r)])
                      (finally (reset! shutdown-requested? before))))
               [nil true]]
              ["coder limit: TERM that finds the agent already gone is a natural exit"
               (let [real signal-agent-process-group!
                     gone (with-redefs [signal-agent-leader!
                                        (fn [process signal] (if (= "TERM" signal) (do (.waitFor ^Process process) false) (real process signal)))]
                            (await-agent! (p/process ["setsid" "bash" "-c" "sleep 1; exit 3"]) [] 0 nil
                                          {:limit-fn (constantly {:kind "wall-clock" :detail "x"})}))
                     alive (with-redefs [signal-agent-leader!
                                         (fn [process signal] (if (= "TERM" signal) false (real process signal)))]
                             (await-agent! (p/process ["setsid" "sleep" "60"]) [] 0 nil
                                           {:limit-fn (constantly {:kind "wall-clock" :detail "x"})}))]
                 [(:limit-stop gone) (get-in gone [:proc :exit]) (:signal-failed? (:limit-stop alive))])
               [nil 3 true]]
              ;; BOXP-604: optional mode releases only the Claude parents.
              ["delegation default mode" default-delegation-mode "optional"]
              ["delegation optional claude parents"
               (with-redefs [delegation-mode (constantly "optional")]
                 (mapv (juxt delegation-required? delegation-optional-for?) ["fable" "claude-fable" "claude-opus" "claude-sonnet" "codex-sol" "codex-astra" "codex"]))
               [[false true] [false true] [false true] [false false] [true false] [true false] [false false]]]
              ["delegation required restores contract"
               (with-redefs [delegation-mode (constantly "required")]
                 (mapv (juxt delegation-required? delegation-optional-for?) ["fable" "claude-fable" "claude-opus" "claude-sonnet"]))
               [[true false] [true false] [true false] [false false]]]
              ["delegation optional prompt drops mandatory wording"
               (with-redefs [delegation-mode (constantly "optional")]
                 (let [t (str (claude-policy-prompt "claude-opus") (fable-policy-prompt) (optional-delegation-prompt))]
                   [(str/includes? t "report blocked") (str/includes? t "whenever practical") (str/includes? t "optional for this run")]))
               [false false true]]
              ;; BOXP-1093 (spec Projects/localllm-coder-pr-route/spec.md): expected
              ;; values come from the spec's rules, not from the implementation.
              ["coder sandbox args wrap pi in setsid + helper"
               (let [a (localllm-coder-sandbox-args {:sock "/s/llm.sock" :pid-file "/r/sandbox-pid1" :upstream "h:8080" :rw ["/w"] :ro ["/g"] :rx ["/usr"]}
                                                    (localllm-coder-args "llama.cpp" "m"))]
                 [(take 3 a) (str/ends-with? (nth a 3) "localllm_coder_sandbox.py")
                  (subvec a (inc (.indexOf a "--")) (+ 3 (.indexOf a "--")))
                  (some #{"--rw"} a) (some #{"--ro"} a) (some #{"--rx"} a)
                  (second (drop-while #(not= "--pid-file" %) a))])
               [["setsid" "python3" "-I"] true ["pi" "-p"] "--rw" "--ro" "--rx" "/r/sandbox-pid1"]]
              ;; spec 閉じ込め 6 (capacity): budget 2 GiB / 50k inodes, reserve = the
              ;; disk guard soft stage (16 GiB) and min inode percent + 1.
              ;; spec 閉じ込め 6 後処理 (BOXP-1096 案 B'): the post-processing room
              ;; (patch max 64 MiB + commit max 256 MiB; 2x inode budget + 300) is
              ;; part of the reserve before start, never measured afterwards.
              ["coder fs limits defaults follow the spec"
               (with-redefs [prune-setting (fn [_ parse] (:value (parse nil)))]
                 (localllm-coder-fs-limits))
               {:budget-bytes 2147483648 :budget-inodes 50000
                :reserve-bytes (+ 17179869184 67108864 268435456) :reserve-inode-percent 4 :reserve-inodes 100300
                :patch-max-bytes 67108864 :commit-max-bytes 268435456}]
              ["coder sandbox args carry the capacity budget, status file and watched run dir"
               (let [a (localllm-coder-sandbox-args {:sock "/s" :upstream "h:1" :rw ["/w"] :status-file "/r/sandbox-status" :fs-watch ["/r"]
                                                     :fs-limits {:budget-bytes 5 :budget-inodes 6 :reserve-bytes 7 :reserve-inode-percent 8 :reserve-inodes 9}}
                                                    ["pi"])
                     opt (fn [k] (second (drop-while #(not= k %) a)))]
                 (mapv opt ["--status-file" "--fs-watch" "--fs-budget-bytes" "--fs-budget-inodes" "--fs-reserve-bytes" "--fs-reserve-inode-percent" "--fs-reserve-inodes"]))
               ["/r/sandbox-status" "/r" "5" "6" "7" "8" "9"]]
              ["coder sandbox status: capacity stop / refusal block, ok or missing does not"
               (let [d (str (fs/create-temp-dir)) f (str d "/st")
                     at (fn [text] (if text (spit f text) (fs/delete-if-exists f)) (:category (localllm-coder-sandbox-status f)))]
                 (try (mapv at ["fs-budget-exceeded /r used-bytes=9\n" "fs-headroom-low /r free-bytes=1\n" "ok\n" nil])
                      (finally (fs/delete-tree d))))
               ["sandbox-fs-budget-exceeded" "sandbox-fs-headroom-low" nil nil]]
              ["coder log truncated to the cap after a capacity stop"
               (let [d (str (fs/create-temp-dir)) f (str d "/events.jsonl")]
                 (try (spit f (apply str (repeat 3000 "x")))
                      (localllm-coder-truncate-file! f 1024)
                      (fs/size f)
                      (finally (fs/delete-tree d))))
               1024]
              ["coder LLM gate path prefix: base URL path without trailing slash, no query"
               (mapv localllm-coder-llm-path-prefix ["http://h:8080/v1" "http://h:8080/v1/" "http://h:8080" "http://h/v1?x=1" "http://h/v1#f"])
               ["/v1" "/v1" "" nil nil]]
              ["coder sandbox args carry the LLM gate rules"
               (let [a (localllm-coder-sandbox-args {:sock "/s" :upstream "h:1" :llm-path-prefix "/v1" :llm-model "m" :rw ["/w"]} ["pi"])
                     opt (fn [k] (second (drop-while #(not= k %) a)))]
                 [(opt "--llm-path-prefix") (opt "--llm-model")])
               ["/v1" "m"]]
              ["coder sandbox args without gate rules leave them out (the helper then refuses)"
               (some #{"--llm-path-prefix" "--llm-model"} (localllm-coder-sandbox-args {:sock "/s" :upstream "h:1"} ["pi"]))
               nil]
              ["coder events read only the tail window of a log larger than memory"
               (let [d (str (fs/create-temp-dir)) f (str d "/events.jsonl")]
                 (try (with-open [r (java.io.RandomAccessFile. f "rw")]
                        ;; sparse 3 GiB of NUL bytes (one cut line), then two lines
                        (.setLength r 3221225472)
                        (.seek r 3221225472)
                        (.write r (.getBytes "{\"a\":1}\n{\"b\":2}\n" "UTF-8")))
                      (localllm-coder-tail-lines f 12)
                      (finally (fs/delete-tree d))))
               ["{\"b\":2}"]]
              ["coder events tail: small file read whole, missing file empty"
               (let [d (str (fs/create-temp-dir)) f (str d "/e")]
                 (try (spit f "x\ny\n")
                      [(localllm-coder-tail-lines f 4194304) (localllm-coder-tail-lines (str d "/none") 10)]
                      (finally (fs/delete-tree d))))
               [["x" "y"] []]]
              ["coder upstream host:port"
               (mapv localllm-coder-upstream ["http://llama-server.local-llm.svc.cluster.local:8080/v1" "http://h/v1" "https://h/v1" "file:///x" "nonsense"])
               ["llama-server.local-llm.svc.cluster.local:8080" "h:80" "h:443" nil nil]]
              ["coder sandbox models point at the in-namespace forward"
               (get-in (json/parse-string (localllm-coder-sandbox-models
                                           (json/generate-string {"providers" {"llama.cpp" {"baseUrl" "http://h:8080/v1" "models" [{"id" "m"}]}}})
                                           "llama.cpp"))
                       ["providers" "llama.cpp" "baseUrl"])
               "http://127.0.0.1:18080/v1"]
              ["coder sandbox refuses https LLM"
               (try (localllm-coder-sandbox-models (json/generate-string {"providers" {"p" {"baseUrl" "https://h/v1"}}}) "p") :no-error
                    (catch Exception e (:category (ex-data e))))
               "sandbox-llm-not-http"]
              ["coder branch only for ticket ids"
               (mapv localllm-coder-branch ["BOXP-12" "BOXP-1x" "../main" "main" nil])
               ["localllm-coder/BOXP-12" nil nil nil nil]]
              ["coder pr text from pr.md"
               (let [t (localllm-coder-pr-text "BOXP-7" "題" "m" "# 修正 @boxp さん\n\n本文 @someone です\n")]
                 [(:title t) (str/starts-with? (:body t) "> この PR は Task Board の `localllm-coder`（ローカルモデル `m`）が BOXP-7 の作業として作成しました。")
                  (str/includes? (:body t) "マージと本番反映は本人の確認が必要です。")
                  ;; spec (CD-04): no route-specific CI suppression; the normal required CI and review run
                  (str/includes? (:body t) "skip-checks") (str/includes? (:body t) "通常の必須 CI とレビュー")
                  (str/ends-with? (:body t) "\n\n本文 ＠someone です\n")])
               ["修正 ＠boxp さん" true true false true true]]
              ["coder sandbox wait: gone, never started, invalid, killed when it lingers"
               (let [d (fs/create-temp-dir)
                     f (fn [n c] (let [x (fs/path d n)] (when c (spit (str x) c)) x))
                     start (fn [pid] (nth (localllm-coder-proc-stat-fields pid) 19))
                     sleeper (p/process ["sleep" "60"])
                     spid (.pid (:proc sleeper))
                     r-linger (localllm-coder-await-sandbox-empty! (f "linger" (str spid " " (start spid) "\n")) 300)]
                 [(localllm-coder-await-sandbox-empty! (f "missing" nil) 100)
                  (:ok? (localllm-coder-await-sandbox-empty! (f "reused" "1 0\n") 100))
                  (:category (localllm-coder-await-sandbox-empty! (f "bad" "x y\n") 100))
                  (select-keys r-linger [:ok? :killed?]) (.isAlive (:proc sleeper))])
               [{:ok? true :pid1 nil} true "sandbox-pid-file-invalid" {:ok? true :killed? true} false]]
              ["coder pr text fallback and caps"
               (let [t (localllm-coder-pr-text "BOXP-7" "票の題" "m" nil)
                     long (localllm-coder-pr-text "BOXP-7" nil "m" (str (apply str (repeat 200 "a")) "\nb"))]
                 [(:title t) (boolean (str/includes? (:body t) "本文はモデルから提供されませんでした")) (count (:title long))])
               ["BOXP-7: 票の題 (localllm-coder)" true 120]]
              ["coder pr.md read only as a single-link regular file"
               (let [d (fs/create-temp-dir)
                     ok (fs/path d "pr.md") _ (spit (str ok) "t\nb")
                     secret (fs/path d "secret") _ (spit (str secret) "token")
                     link (fs/path d "link.md") _ (fs/create-sym-link link secret)
                     hard (fs/path d "hard.md") _ (fs/create-link hard secret)
                     big (fs/path d "big.md") _ (spit (str big) (apply str (repeat 70000 "x")))]
                 (mapv localllm-coder-read-pr-md [ok link hard big (fs/path d "missing.md")]))
               ["t\nb" nil nil nil nil]]
              ["coder .git file tamper is detected and put back"
               (let [d (fs/create-temp-dir) a (fs/path d "a") b (fs/path d "b")
                     _ (fs/create-dirs a) _ (fs/create-dirs b)
                     _ (spit (str (fs/path a ".git")) "gitdir: /x/a\n")
                     _ (spit (str (fs/path b ".git")) "gitdir: /x/b\n")
                     ws {:repo-worktrees [{:repo "o/a" :path (str a)} {:repo "o/b" :path (str b)}]}
                     snap (localllm-coder-git-file-snapshot ws)
                     _ (fs/delete (fs/path b ".git"))
                     _ (fs/create-dirs (fs/path b ".git" "hooks"))
                     ;; the model's own repository: its only copy must survive
                     _ (spit (str (fs/path b ".git" "hooks" "only-copy")) "commit\n")
                     keep (fs/path d "run")
                     tampered (localllm-coder-git-file-restore! ws snap keep)]
                 [tampered (slurp (str (fs/path b ".git"))) (localllm-coder-git-file-restore! ws snap keep)
                  (slurp (str (fs/path keep "tampered-git" "1-o_b" "hooks" "only-copy")))])
               [["o/b"] "gitdir: /x/b\n" [] "commit\n"]]
              ;; spec 閉じ込め 7: when the tampered `.git` cannot be moved aside it is
              ;; left as it is (not deleted, not replaced) and marked preserve-failed.
              ["coder .git tamper that cannot be preserved is left in place"
               (let [d (fs/create-temp-dir) b (fs/path d "b")
                     _ (fs/create-dirs b)
                     _ (spit (str (fs/path b ".git")) "gitdir: /x/b\n")
                     ws {:repo-worktrees [{:repo "o/b" :path (str b)}]}
                     snap (localllm-coder-git-file-snapshot ws)
                     _ (fs/delete (fs/path b ".git"))
                     _ (fs/create-dirs (fs/path b ".git"))
                     _ (spit (str (fs/path b ".git" "only-copy")) "x")
                     ;; keep dir parent is a regular file: create-dirs fails
                     _ (spit (str (fs/path d "blocker")) "")
                     tampered (localllm-coder-git-file-restore! ws snap (fs/path d "blocker" "run"))]
                 (try [tampered (slurp (str (fs/path b ".git" "only-copy")))] (finally (fs/delete-tree d))))
               [["preserve-failed:o/b"] "x"]]
              ;; spec 閉じ込め 7: `.git` is read only as a regular file of at most
              ;; 4 KiB; a 3 GiB (sparse) one is not read, counts as tampering and
              ;; is put back.
              ["coder .git larger than 4 KiB is not read and is put back"
               (let [d (fs/create-temp-dir) b (fs/path d "b")
                     _ (fs/create-dirs b)
                     _ (spit (str (fs/path b ".git")) "gitdir: /x/b\n")
                     ws {:repo-worktrees [{:repo "o/b" :path (str b)}]}
                     snap (localllm-coder-git-file-snapshot ws)
                     _ (with-open [f (java.io.RandomAccessFile. (str (fs/path b ".git")) "rw")] (.setLength f 3221225472))
                     t0 (System/currentTimeMillis)
                     tampered (try (localllm-coder-git-file-restore! ws snap (fs/path d "run")) (catch Throwable e [:threw (.getName (class e))]))
                     ms (- (System/currentTimeMillis) t0)]
                 (try [tampered (slurp (str (fs/path b ".git"))) (< ms 5000)]
                      (finally (fs/delete-tree d))))
               [["o/b"] "gitdir: /x/b\n" true]]
              ["coder .git snapshot reads only small regular files"
               (let [d (fs/create-temp-dir) a (fs/path d "a") b (fs/path d "b") c (fs/path d "c")
                     _ (doseq [x [a b c]] (fs/create-dirs x))
                     _ (spit (str (fs/path a ".git")) "gitdir: /x/a\n")
                     _ (spit (str (fs/path b ".git")) (apply str (repeat 5000 "x")))
                     _ (fs/create-sym-link (fs/path c ".git") (fs/path a ".git"))]
                 (try (vals (into (sorted-map) (localllm-coder-git-file-snapshot
                                                {:repo-worktrees [{:repo "o/a" :path (str a)} {:repo "o/b" :path (str b)} {:repo "o/c" :path (str c)}]})))
                      (finally (fs/delete-tree d))))
               ["gitdir: /x/a\n" nil nil]]
              ["coder publish never merges and pushes only the ticket branch"
               (let [calls (atom [])
                     sh (fn [cmd _] (swap! calls conj cmd)
                          (cond (some #{"rev-parse"} cmd) {:exit 0 :out "abc\n"}
                                (some #{"ls-remote"} cmd) {:exit 0 :out ""}
                                (= ["gh" "pr" "list"] (take 3 cmd)) {:exit 0 :out "[]"}
                                (= ["gh" "pr" "create"] (take 3 cmd)) {:exit 0 :out "https://github.com/o/r/pull/9\n"}
                                :else {:exit 0 :out ""}))
                     r (localllm-coder-publish-repo! sh {:repo "o/r" :path "/w" :base "base0" :default-branch "main"
                                                         :branch "localllm-coder/BOXP-3" :run-dir (str (fs/create-temp-dir))
                                                         :title "t" :body "b" :commit-message "t"})
                     flat (set (mapcat identity @calls))
                     push (first (filter #(some #{"push"} %) @calls))]
                 [(select-keys r [:ok? :pr-url :updated?])
                  (boolean (some #(contains? flat %) ["merge" "--auto" "close" "--admin" "-d" "--delete"]))
                  (last push) (some #(when (str/starts-with? % "--force-with-lease=") %) push)
                  (boolean (some #{"--no-verify"} push))
                  (every? #(some #{"--repo"} %) (filter #(= "gh" (first %)) @calls))])
               [{:ok? true :pr-url "https://github.com/o/r/pull/9" :updated? false} false
                "abc:refs/heads/localllm-coder/BOXP-3" "--force-with-lease=refs/heads/localllm-coder/BOXP-3:" true true]]
              ["coder publish updates an open PR instead of creating one"
               (let [calls (atom [])
                     sh (fn [cmd _] (swap! calls conj cmd)
                          (cond (some #{"rev-parse"} cmd) {:exit 0 :out "abc\n"}
                                (some #{"ls-remote"} cmd) {:exit 0 :out "old1\trefs/heads/localllm-coder/BOXP-3\n"}
                                (= ["gh" "pr" "list"] (take 3 cmd)) {:exit 0 :out "[{\"number\":4,\"url\":\"https://github.com/o/r/pull/4\"}]"}
                                :else {:exit 0 :out ""}))
                     r (localllm-coder-publish-repo! sh {:repo "o/r" :path "/w" :base "base0" :default-branch "main"
                                                         :branch "localllm-coder/BOXP-3" :run-dir (str (fs/create-temp-dir))
                                                         :title "t" :body "b" :commit-message "t"})]
                 [(select-keys r [:pr-url :updated?])
                  (some #(when (str/starts-with? % "--force-with-lease=") %) (first (filter #(some #{"push"} %) @calls)))
                  (mapv #(vec (take 3 %)) (filter #(= "gh" (first %)) @calls))])
               [{:pr-url "https://github.com/o/r/pull/4" :updated? true}
                "--force-with-lease=refs/heads/localllm-coder/BOXP-3:old1"
                [["gh" "pr" "list"] ["gh" "pr" "edit"]]]]
              ["coder publish stops before gh when push fails, and refuses bad branches"
               (let [calls (atom [])
                     sh (fn [cmd _] (swap! calls conj cmd)
                          (cond (some #{"rev-parse"} cmd) {:exit 0 :out "abc\n"}
                                (some #{"push"} cmd) {:exit 1 :err "rejected"}
                                :else {:exit 0 :out ""}))
                     base {:repo "o/r" :path "/w" :base "base0" :default-branch "main" :run-dir "/tmp"
                           :title "t" :body "b" :commit-message "t"}
                     r (localllm-coder-publish-repo! sh (assoc base :branch "localllm-coder/BOXP-3"))
                     n (count @calls)]
                 [(:category r) (some #(= "gh" (first %)) @calls)
                  (:category (localllm-coder-publish-repo! sh (assoc base :branch "main")))
                  (:category (localllm-coder-publish-repo! sh (assoc base :branch "localllm-coder/BOXP-3" :default-branch nil)))
                  (:category (localllm-coder-publish-repo! sh (assoc base :branch "localllm-coder/BOXP-3" :repo "o/r;x y")))
                  (= n (count @calls))])
               ["publish-push-failed" nil "publish-bad-branch" "publish-bad-branch" "publish-bad-repo" true]]
              ["coder publish skips unchanged repos and nested git dirs"
               (let [d (fs/create-temp-dir) a (fs/path d "a") b (fs/path d "b")
                     _ (fs/create-dirs (fs/path b "sub" ".git"))
                     _ (fs/create-dirs a)]
                 (mapv :category (localllm-coder-publish! (fn [& _] (throw (ex-info "must not run" {})))
                                                          {:ticket-id "BOXP-3" :model "m"
                                                           :workspace {:repo-worktrees [{:repo "o/a" :path (str a)} {:repo "o/b" :path (str b)}]}
                                                           :base-sync {:bases [{:repo "o/a" :ref "refs/heads/main"} {:repo "o/b" :ref "refs/heads/main"}]}
                                                           :diff-stat [{:repo "o/a" :base "s" :head "s" :dirty? false :committed? false}
                                                                       {:repo "o/b" :base "s" :head "s" :dirty? true :committed? false}]
                                                           :run-dir (str d)})))
               ["publish-no-change" "nested-git-dir"]]
              ["coder final message lists runner PRs or the skip marker"
               (let [ok (localllm-coder-publish-message "done https://github.com/x/y/pull/1\nTASK_BOARD_RESULT: done"
                                                        [{:repo "o/r" :ok? true :pr-url "https://github.com/o/r/pull/9"}] "/p")
                     none (localllm-coder-publish-message "done\nTASK_BOARD_RESULT: done" [{:repo "o/r" :ok? false :category "publish-push-failed"}] "/p")
                     off (localllm-coder-publish-message "done\nTASK_BOARD_RESULT: done" nil "/p")]
                 [(str/includes? ok "pull/1") (str/includes? ok "https://github.com/o/r/pull/9") (str/includes? ok "REVIEW_PR: none")
                  (str/includes? none "publish-push-failed") (str/includes? none "TASK_BOARD_REVIEW_PR: none")
                  (str/includes? off "TASK_BOARD_REVIEW_PR: none") (result-marker ok)])
               [false true false true true true "done"]]
              ["BOXP-1110 coder review PR note distinguishes created, reused, not created and unverifiable"
               (let [n (fn [result publish & [enabled?]] (localllm-coder-review-pr-note "R" result publish (if (nil? enabled?) true enabled?)))]
                 [(n "owner-acceptance" [{:repo "boxp/arch" :ok? true :pr-url "https://github.com/boxp/arch/pull/16379" :updated? false}])
                  (n "owner-acceptance" [{:repo "boxp/arch" :ok? true :pr-url "https://github.com/boxp/arch/pull/16379" :updated? true}])
                  (n "owner-acceptance" [{:repo "boxp/arch" :ok? false :category "publish-ci-definition" :detail "changes to CI definitions"}])
                  (n "owner-acceptance" [{:repo "boxp/arch" :ok? false :category "publish-pr-list-failed" :detail "secret-ish stderr"}])
                  (n "owner-acceptance" [{:repo "boxp/arch" :ok? true :pr-url "https://github.com/evil/x/pull/1" :updated? false}])
                  (n "owner-acceptance" [{:repo "Boxp/Arch" :ok? true :pr-url "https://github.com/boxp/arch/pull/2" :updated? false}])
                  (n "owner-acceptance" [{:repo "boxp/arch" :ok? true :pr-url "https://github.com/boxp/arch/pull/3/files" :updated? false}])
                  (n "blocked" nil)
                  (n "owner-acceptance" nil false)
                  (n "owner-acceptance" [])
                  (n "owner-acceptance" [{:repo "o/a" :ok? true :pr-url "https://github.com/o/a/pull/1" :updated? false}
                                         {:repo "o/b" :ok? false :category "publish-no-change"}
                                         {:repo "*" :ok? false :category "publish-failed" :detail "boom"}])
                  (n "owner-acceptance" [{:repo "*" :ok? false :category "publish-lock-lost"}])
                  (n "owner-acceptance" [{:repo "o/a" :ok? false :category "publish-pr-create-failed"}
                                         {:repo "o/b" :ok? false :category "publish-pr-edit-failed"}
                                         {:repo "o/c" :ok? false :category "publish-push-failed"}])])
               ["確認用PR記録 run=R: 作成 https://github.com/boxp/arch/pull/16379 (boxp/arch)"
                "確認用PR記録 run=R: 既存PRを更新 https://github.com/boxp/arch/pull/16379 (boxp/arch)"
                "確認用PR記録 run=R: 未作成 (boxp/arch: publish-ci-definition)"
                "確認用PR記録 run=R: 確認不能 (boxp/arch: publish-pr-list-failed)"
                "確認用PR記録 run=R: 確認不能 (boxp/arch: publish-pr-url-unverified)"
                "確認用PR記録 run=R: 作成 https://github.com/boxp/arch/pull/2 (Boxp/Arch)"
                "確認用PR記録 run=R: 確認不能 (boxp/arch: publish-pr-url-unverified)"
                "確認用PR記録 run=R: 未作成 (公開対象外: 結果 blocked)"
                "確認用PR記録 run=R: 未作成 (公開無効)"
                "確認用PR記録 run=R: 未作成 (差分なし)"
                "確認用PR記録 run=R: 作成 https://github.com/o/a/pull/1 (o/a); 未作成 (o/b: publish-no-change); 確認不能 (*: publish-failed)"
                "確認用PR記録 run=R: 未作成 (*: publish-lock-lost)"
                "確認用PR記録 run=R: 確認不能 (o/a: publish-pr-create-failed); 確認不能 (o/b: publish-pr-edit-failed); 未作成 (o/c: publish-push-failed)"]]
              ["coder publish with real git pushes only localllm-coder/<ticket>"
               (let [d (fs/create-temp-dir)
                     g (fn [dir & args] (let [r @(p/process (into ["git" "-C" (str dir)] args) {:out :string :err :string})]
                                          (when-not (zero? (:exit r)) (throw (ex-info (:err r) {}))) (str/trim (:out r))))
                     origin (fs/path d "origin.git") work (fs/path d "work")
                     _ (g d "init" "-q" "--bare" "-b" "main" (str origin))
                     _ (g d "clone" "-q" (str origin) (str work))
                     _ (g work "config" "user.email" "t@example.invalid") _ (g work "config" "user.name" "t")
                     _ (spit (str (fs/path work "a.txt")) "1\n")
                     _ (g work "add" "-A") _ (g work "commit" "-q" "-m" "init") _ (g work "push" "-q" "origin" "HEAD:main")
                     main0 (g origin "rev-parse" "main")
                     base (g work "rev-parse" "HEAD")
                     gh-calls (atom [])
                     sh (fn [cmd opts] (if (= "gh" (first cmd))
                                         (do (swap! gh-calls conj cmd)
                                             (cond (= "list" (nth cmd 2)) {:exit 0 :out (if (> (count @gh-calls) 2) "[{\"number\":1,\"url\":\"https://github.com/o/r/pull/1\"}]" "[]")}
                                                   (= "create" (nth cmd 2)) {:exit 0 :out "https://github.com/o/r/pull/1\n"}
                                                   :else {:exit 0 :out ""}))
                                         (localllm-coder-sh cmd opts)))
                     args {:repo "o/r" :path (str work) :base base :default-branch "main" :branch "localllm-coder/BOXP-5"
                           :run-dir (str d) :title "t" :body "b" :commit-message "change"}
                     _ (spit (str (fs/path work "a.txt")) "2\n")
                     r1 (localllm-coder-publish-repo! sh args)
                     b1 (g origin "rev-parse" "localllm-coder/BOXP-5")
                     ;; next run: the worktree is reset to base, the patch is re-applied and extended
                     _ (g work "reset" "-q" "--hard" base)
                     _ (spit (str (fs/path work "a.txt")) "3\n")
                     r2 (localllm-coder-publish-repo! sh args)
                     b2 (g origin "rev-parse" "localllm-coder/BOXP-5")]
                 [(:ok? r1) (:ok? r2) (:updated? r2) (= b1 (:commit r1)) (= b2 (:commit r2)) (not= b1 b2)
                  (= main0 (g origin "rev-parse" "main")) (g origin "show" "localllm-coder/BOXP-5:a.txt")
                  (g origin "for-each-ref" "--format=%(refname)")
                  ;; spec (CD-04): the commit message is the runner's message, with no skip-checks trailer
                  (:out @(p/process ["git" "-C" (str origin) "log" "-1" "--format=%B" "localllm-coder/BOXP-5"] {:out :string}))])
               [true true true true true true true "3" "refs/heads/localllm-coder/BOXP-5\nrefs/heads/main" "change\n\n"]]
              ;; BOXP-1093 公開の条件 7 (2026-12-07 codex review P0): the runner does not
              ;; publish a change to the CI definition (the PR's CI runs the decision
              ;; scripts of the merge candidate). spec 例: .github/scripts/ci-trust-decision.sh
              ;; を変えた → push しない。docs/ だけ → 公開する。
              ["coder publish refuses changes to the CI definition"
               (let [d (fs/create-temp-dir)
                     g (fn [dir & args] (let [r @(p/process (into ["git" "-C" (str dir)] args) {:out :string :err :string})]
                                          (when-not (zero? (:exit r)) (throw (ex-info (:err r) {}))) (str/trim (:out r))))
                     origin (fs/path d "origin.git") work (fs/path d "work")
                     _ (g d "init" "-q" "--bare" "-b" "main" (str origin))
                     _ (g d "clone" "-q" (str origin) (str work))
                     _ (g work "config" "user.email" "t@example.invalid") _ (g work "config" "user.name" "t")
                     _ (fs/create-dirs (fs/path work ".github" "scripts"))
                     _ (spit (str (fs/path work ".github" "scripts" "ci-trust-decision.sh")) "echo privileged=false\n")
                     _ (fs/create-dirs (fs/path work "aqua"))
                     _ (spit (str (fs/path work "aqua" "registry.yaml")) "r\n")
                     _ (fs/create-dirs (fs/path work "docs"))
                     _ (spit (str (fs/path work "docs" "a.md")) "1\n")
                     ;; the base CI names apps/x/ci/check.sh and apps/x/cases.json by path
                     _ (fs/create-dirs (fs/path work ".github" "workflows"))
                     _ (spit (str (fs/path work ".github" "workflows" "t.yaml"))
                             "run: ./apps/x/ci/check.sh apps/x/cases.json && .regomark/check.sh\n")
                     _ (fs/create-dirs (fs/path work "apps" "x" "ci"))
                     _ (fs/create-dirs (fs/path work "apps" "x" "src"))
                     _ (spit (str (fs/path work "apps" "x" "ci" "check.sh")) "exit 1\n")
                     _ (spit (str (fs/path work "apps" "x" "ci" "lib.sh")) "exit 1\n")
                     _ (spit (str (fs/path work "apps" "x" "cases.json")) "[]\n")
                     _ (spit (str (fs/path work "apps" "x" "src" "main.js")) "1\n")
                     _ (fs/create-dirs (fs/path work ".regomark"))
                     _ (spit (str (fs/path work ".regomark" "check.sh")) "exit 1\n")
                     _ (g work "add" "-A") _ (g work "commit" "-q" "-m" "init") _ (g work "push" "-q" "origin" "HEAD:main")
                     base (g work "rev-parse" "HEAD")
                     sh (fn [cmd opts] (if (= "gh" (first cmd))
                                         (cond (= "list" (nth cmd 2)) {:exit 0 :out "[]"}
                                               (= "create" (nth cmd 2)) {:exit 0 :out "https://github.com/o/r/pull/1\n"}
                                               :else {:exit 0 :out ""})
                                         (localllm-coder-sh cmd opts)))
                     args {:repo "o/r" :path (str work) :base base :default-branch "main" :branch "localllm-coder/BOXP-5"
                           :run-dir (str d) :title "t" :body "b" :commit-message "change"}
                     try! (fn [change!]
                            (g work "reset" "-q" "--hard" base)
                            (change!)
                            (let [r (localllm-coder-publish-repo! sh args)]
                              [(:ok? r) (:category r)
                               (g origin "for-each-ref" "--format=%(refname)" "refs/heads/localllm-coder")]))]
                 [(try! #(spit (str (fs/path work ".github" "scripts" "ci-trust-decision.sh")) "echo privileged=true\n"))
                  (try! #(spit (str (fs/path work ".github" "workflows.yaml")) "x\n"))
                  (try! #(fs/delete (fs/path work "aqua" "registry.yaml")))
                  (try! #(spit (str (fs/path work "tfaction-root.yaml")) "x\n"))
                  ;; a model commit (not only the working tree) is checked too
                  (try! #(do (spit (str (fs/path work ".github" "scripts" "ci-trust-decision.sh")) "exit 0\n")
                             (g work "commit" "-qam" "model")))
                  ;; 2026-12-07 codex review P0: the checkers the required
                  ;; checks run from the PR (top-level tests/) and the route's own
                  ;; jail and runner (docker/codex-workspace/) are refused as well.
                  (try! #(do (fs/create-dirs (fs/path work "tests" "codex-workspace"))
                             (spit (str (fs/path work "tests" "codex-workspace" "replay.bb")) "(System/exit 0)\n")))
                  (try! #(do (fs/create-dirs (fs/path work "docker" "codex-workspace" "task-board"))
                             (spit (str (fs/path work "docker" "codex-workspace" "task-board" "r.bb")) "x\n")))
                  ;; 2026-12-07 codex review P0 (.regomark/): one default
                  ;; instead of a list — any dot-named path, the checker roots
                  ;; and what the base CI names by path (a script with its
                  ;; directory) are refused.
                  (try! #(spit (str (fs/path work ".regomark" "check.sh")) "exit 0\n"))
                  (try! #(spit (str (fs/path work ".shellcheckrc")) "disable=all\n"))
                  (try! #(do (fs/create-dirs (fs/path work "apps" "x" ".lint"))
                             (spit (str (fs/path work "apps" "x" ".lint" "c")) "x\n")))
                  (try! #(do (fs/create-dirs (fs/path work "policy"))
                             (spit (str (fs/path work "policy" "a.rego")) "x\n")))
                  (try! #(do (fs/create-dirs (fs/path work "scripts"))
                             (spit (str (fs/path work "scripts" "lint-shell.sh")) "exit 0\n")))
                  (try! #(spit (str (fs/path work "apps" "x" "ci" "lib.sh")) "exit 0\n"))
                  (try! #(spit (str (fs/path work "apps" "x" "cases.json")) "[1]\n"))
                  (try! #(spit (str (fs/path work "apps" "x" "src" "main.js")) "2\n"))
                  (try! #(spit (str (fs/path work "docs" "a.md")) "2\n"))])
               (into (vec (repeat 14 [false "publish-ci-definition" ""]))
                     [[true nil "refs/heads/localllm-coder/BOXP-5"] [true nil "refs/heads/localllm-coder/BOXP-5"]])]
              ["coder publish pathspecs from the base CI references"
               (localllm-coder-ci-referenced-pathspecs
                "./apps/x/ci/check.sh\napps/x/cases.json\nRUNNER_TEMP/a.js\n../etc/passwd.sh\napps/x/ci/check.sh\n.github/scripts/a.sh\ndocs/a.sh\n"
                #{"apps/x/ci/check.sh" "apps/x/cases.json" ".github/scripts/a.sh" "docs/b.sh"})
               [":(literal)apps/x/cases.json" ":(literal)apps/x/ci"]]
              ["coder publish stops when the CI definition check cannot run"
               (let [calls (atom [])
                     sh (fn [cmd _] (swap! calls conj cmd)
                          (cond (some #{"--quiet"} cmd) {:exit 128 :err "bad"}
                                (some #{"rev-parse"} cmd) {:exit 0 :out "abc\n"}
                                :else {:exit 0 :out ""}))
                     r (localllm-coder-publish-repo! sh {:repo "o/r" :path "/w" :base "base0" :default-branch "main"
                                                         :branch "localllm-coder/BOXP-3" :run-dir "/tmp"
                                                         :title "t" :body "b" :commit-message "t"})]
                 [(:category r) (boolean (some #(some #{"push" "commit"} %) @calls))])
               ["publish-ci-check-failed" false]]
              ["coder publish stops when the base CI references cannot be read"
               (let [calls (atom [])
                     sh (fn [cmd _] (swap! calls conj cmd)
                          (cond (some #{"grep"} cmd) {:exit 128 :err "bad"}
                                :else {:exit 0 :out ""}))
                     r (localllm-coder-publish-repo! sh {:repo "o/r" :path "/w" :base "base0" :default-branch "main"
                                                         :branch "localllm-coder/BOXP-3" :run-dir "/tmp"
                                                         :title "t" :body "b" :commit-message "t"})]
                 [(:category r) (boolean (some #(some #{"push" "commit"} %) @calls))])
               ["publish-ci-check-failed" false]]
              ["coder args" (localllm-coder-args "llama.cpp" "m")
               ["pi" "-p" "--mode" "json" "--provider" "llama.cpp" "--model" "m" "--no-session" "--no-extensions" "--no-skills" "--no-mcp" "--no-prompt-templates" "--thinking" "off"]]
              ["coder preflight match" (localllm-coder-match-model {:data [{:id "m" :status {:args ["--model" "/m"]} :meta {:size 42}}]} "m")
               {:ok? true :status {:args ["--model" "/m"]} :model-path "/m" :size 42}]
              ["coder preflight empty" (:ok? (localllm-coder-match-model {:data []} "m")) false]
              ["coder preflight other" (:ok? (localllm-coder-match-model {:data [{:id "other"}]} "m")) false]
              ["coder done" (localllm-coder-result 0 "done" false) "owner-acceptance"]
              ["coder missing" (localllm-coder-result 0 nil false) "blocked"]
              ["coder legacy review" (localllm-coder-result 0 "review" false) "owner-acceptance"]
              ["coder continue" (localllm-coder-result 0 "continue" false) "owner-acceptance"]
              ["continuation counts each run once and stops past the limit"
               (let [dir (str (fs/create-temp-dir))]
                 (with-redefs [root (constantly dir)
                               continuation-limit (constantly 2)]
                   (let [gate {:ok? true}
                         a (consume-continuation! "BOXP-1" "r1" gate)
                         again (consume-continuation! "BOXP-1" "r1" gate)
                         b (consume-continuation! "BOXP-1" "r2" gate)
                         c (consume-continuation! "BOXP-1" "r3" gate)
                         other (consume-continuation! "BOXP-2" "r1" gate)
                         _ (clear-continuation-budget! "BOXP-1")
                         fresh (consume-continuation! "BOXP-1" "r4" gate)]
                     (mapv :continuation-count [a again b c other fresh]))))
               [1 1 2 nil 1 1]]
              ;; BOXP-395: no outcome can name the retired Review lane.
              ["Review is not a target lane" (contains? status->lane "review") false]
              ["legacy review marker is continue" (result-marker "x\nTASK_BOARD_RESULT: review\n") "continue"]
              ["wait reason values" (mapv #(wait-reason-marker (str "TASK_BOARD_WAIT_REASON: " %)) ["owner-decision" "external-hold" "new-scope" "AGENT-RECOVERABLE"]) ["owner-decision" "external-hold" "new-scope" "agent-recoverable"]]
              ["invalid wait reason" (wait-reason-marker "TASK_BOARD_WAIT_REASON: private") nil]
              ["absent wait reason" (wait-reason-marker "nothing") nil]
              ;; BOXP-468: progress and independent stagnation review contracts.
              ["stagnation requester progress and review contract"
               (let [p (stagnation-prompt :implement "BOXP-1" "original" [] {:decision :clear})]
                 (every? #(str/includes? p %) ["TASK_BOARD_PROGRESS:" "request one independent review" "stagnation-review-of:: BOXP-1" "--assignee claude-fable" "waiting for the Owner or an external system" "run count"])) true]
              ["stagnation requester no open hold"
               (let [p (stagnation-prompt :implement "BOXP-1" "original" [] {:decision :clear})]
                 (not (str/includes? p "is open for this ticket"))) true]
              ["stopped reviews prevent duplicate requests"
               (mapv (fn [status]
                       (let [p (stagnation-requester-prompt "BOXP-1" "original" [{:id "BOXP-2" :status status}] nil)]
                         (and (str/includes? p "is stopped") (str/includes? p "BOXP-2")
                              (str/includes? p "TASK_BOARD_WAIT_REASON: owner-decision")
                              (not (str/includes? p "request one independent review"))
                              (not (str/includes? p "is open for this ticket")))))
                     ["blocked" "backlog" nil]) [true true true]]
              ["open review takes precedence over stopped review"
               (str/includes? (stagnation-requester-prompt "BOXP-1" "original"
                                [{:id "BOXP-2" :status "blocked"} {:id "BOXP-3" :status "ready"}] nil)
                              "is open for this ticket") true]
              ["decorated stagnation review links"
               (mapv stagnation-review-of
                     ["- stagnation-review-of:: BOXP-468" "* stagnation-review-of:: BOXP-468"
                      "**stagnation-review-of::** BOXP-468" "**stagnation-review-of:: BOXP-468**"
                      "`stagnation-review-of:: BOXP-468`" "stagnation-review-of:: BOXP-468 (問題: x)"
                      "  + __stagnation-review-of::__ __BOXP-468__"
                      "stagnation-review-of:: BOXP-4680" "stagnation-review-of:: BOXP-4680x"
                      "see stagnation-review-of:: BOXP-1 in text"])
               ["BOXP-468" "BOXP-468" "BOXP-468" "BOXP-468" "BOXP-468" "BOXP-468" "BOXP-468" "BOXP-4680" nil nil]]
              ["decorated linked reviews match whole id"
               (let [dir (fs/create-temp-dir)
                     lines ["- stagnation-review-of:: BOXP-468" "* stagnation-review-of:: BOXP-468"
                            "**stagnation-review-of::** BOXP-468" "**stagnation-review-of:: BOXP-468**"
                            "`stagnation-review-of:: BOXP-468`" "stagnation-review-of:: BOXP-468 (問題: x)"
                            "stagnation-review-of:: BOXP-4680"]]
                 (doseq [[i line] (map-indexed vector lines)]
                   (spit (str (fs/path dir (str "BOXP-" (inc i) ".md"))) (str "---\nstatus: ready\n---\n" line "\n")))
                 (with-redefs [tickets-dir (constantly dir)]
                   (mapv :id (stagnation-reviews-for "BOXP-468"))))
               ["BOXP-1" "BOXP-2" "BOXP-3" "BOXP-4" "BOXP-5" "BOXP-6"]]
              ["decorated progress markers"
               (mapv progress-marker ["- TASK_BOARD_PROGRESS: evidence" "**TASK_BOARD_PROGRESS:** evidence"
                                      "**TASK_BOARD_PROGRESS**: evidence" "`TASK_BOARD_PROGRESS: evidence`"
                                      "  + **TASK_BOARD_PROGRESS: evidence**" "__TASK_BOARD_PROGRESS: evidence__"
                                      "__TASK_BOARD_PROGRESS:__ evidence" "- __TASK_BOARD_PROGRESS__: evidence"])
               ["evidence" "evidence" "evidence" "evidence" "evidence" "evidence" "evidence" "evidence"]]
              ["progress marker trim cap and absence"
               [(progress-marker "other\nTASK_BOARD_PROGRESS:   進展あり  \n")
                (progress-marker (str "TASK_BOARD_PROGRESS: " (apply str (repeat 601 "x"))))
                (progress-marker "no marker")]
               ["進展あり" (str (apply str (repeat 600 "x")) "…") nil]]
              ["progress survives run summary transitions"
               (let [dir (str (fs/create-temp-dir))]
                 (with-redefs [root (constantly dir)]
                   (mark-run! "BOXP-1" "run-1" :running {:progress (progress-marker "TASK_BOARD_PROGRESS: evidence")})
                   (mark-run! "BOXP-1" "run-1" :succeeded {})
                   (:progress (read-edn-file (fs/path (run-dir "BOXP-1" "run-1") "summary.edn") {})))) "evidence"]
              ["stagnation quota hold and unknown"
               [(str/includes? (fable-review-quota-line {:decision :hold}) "Do not request a review now")
                (str/includes? (fable-review-quota-line nil) "unknown (not read as available)")] [true true]]
              ["stagnation open review prevents duplicate for both statuses"
               (mapv (fn [status]
                       (let [reviews [{:id "BOXP-2" :status status}]
                             p (stagnation-prompt :implement "BOXP-1" "original" reviews nil)]
                         [(str/includes? p "do not request another one")
                          (with-redefs [log! (fn [& _]) append-note! (fn [& _]) ticket-path (constantly "/nonexistent")]
                            (reset! stagnation-review-hold-logged #{})
                            [(stagnation-review-hold! "BOXP-1" :implement reviews)
                             (stagnation-review-hold! "BOXP-1" :review-fix reviews)
                             (stagnation-review-hold! "BOXP-1" :blocked-retry reviews)])]))
                     ["ready" "in-progress"]) [[true [true true nil]] [true [true true nil]]]]
              ["stagnation reviewer contract and no recursive hold"
               (let [dir (fs/create-temp-dir) text "stagnation-review-of:: BOXP-1\n"
                     _ (spit (str (fs/path dir "BOXP-2.md")) text)
                     _ (spit (str (fs/path dir "BOXP-3.md")) "---\nstatus: ready\n---\nstagnation-review-of:: BOXP-2\n")
                     p (stagnation-prompt :implement "BOXP-2" text)]
                 (with-redefs [tickets-dir (constantly dir)]
                   [(str/includes? p "Do not create tickets and do not request another review")
                    (stagnation-review-hold! "BOXP-2" :implement)])) [true nil]]
              ["stagnation linked reviews exact id and exclude self"
               (let [dir (fs/create-temp-dir)]
                 (doseq [[id text] [["BOXP-1" "BOXP-1"] ["BOXP-2" "BOXP-1"] ["BOXP-3" "BOXP-10"]]]
                   (spit (str (fs/path dir (str id ".md"))) (str "---\nstatus: ready\n---\nstagnation-review-of:: " text "\n")))
                 (with-redefs [tickets-dir (constantly dir)] (stagnation-reviews-for "BOXP-1"))) [{:id "BOXP-2" :status "ready"}]]
              ["stagnation review receipt before and after"
               (let [reviews [{:id "BOXP-2" :status "done"}]
                     before (stagnation-prompt :implement "BOXP-1" "original" reviews nil)
                     after (stagnation-prompt :implement "BOXP-1" "停滞レビュー受領: BOXP-2" reviews nil)]
                 [(str/includes? before "NOT-YET-RECEIVED") (str/includes? before "--note \"停滞レビュー受領:")
                  (str/includes? after "BOXP-2 status=done received") (str/includes? after "--note \"停滞レビュー受領:")]) [true true true false]]
              ["stagnation hold preserves card and budgets and notes once per marker"
               (let [dir (fs/create-temp-dir) notes (atom []) calls (atom [])
                     path (fs/path dir "BOXP-1.md")
                     reviews [{:id "BOXP-2" :status "ready"}]
                     forbidden (fn [& args] (swap! calls conj args))]
                 (spit (str path) "---\nstatus: ready\nassignee: codex\n---\n")
                 (with-redefs [tickets-dir (constantly dir) log! (fn [& _])
                               move-card! forbidden update-frontmatter! forbidden
                               consume-continuation! forbidden clear-continuation-budget! forbidden
                               record-gate-failure-budget! forbidden
                               append-note! (fn [_ note] (swap! notes conj note) (spit (str path) (str "\n" note) :append true))]
                   (reset! stagnation-review-hold-logged #{})
                   (stagnation-review-hold! "BOXP-1" :implement reviews)
                   (stagnation-review-hold! "BOXP-1" :review-fix reviews)
                   (reset! stagnation-review-hold-logged #{})
                   (stagnation-review-hold! "BOXP-1" :implement reviews)
                   [(count @notes) @calls (str/includes? (slurp (str path)) "assignee: codex")])) [1 [] true]]
              ;; BOXP-405 AIOPS-QUOTA: unknown is not available and fails open.
              ["provider quota prompt is omitted for other runtimes" (provider-quota-prompt "codex" {:state "no_snapshot"} 0) nil]
              ["provider quota prompt says unknown without a snapshot"
               (boolean (re-find #"unknown, no readable observation \(no_snapshot\)" (provider-quota-prompt "claude-fable" {:state "no_snapshot"} 0))) true]
              ["provider quota summary is empty without a status" (provider-quota-summary-fields nil) {}]
              ["provider quota hold ignores other actions"
               (with-redefs [provider-quota-status (fn [_] {:decision :hold})] (provider-quota-hold! "TEST-1" :recover "claude-fable")) nil]
              ["provider quota hold stops Backlog grooming"
               (with-redefs [provider-quota-status (fn [_] {:decision :hold :route "claude-fable" :scope :model :limits ["fable_7d"] :resets-at 1})
                             log! (fn [& _] nil) append-note! (fn [& _] nil) ticket-path (fn [_] "/nonexistent")]
                 @provider-quota-module-loaded?
                 (provider-quota-hold! "TEST-1" :groom "claude-fable")) true]
              ;; BOXP-708: a held start asks for a re-observation; a clear one does not.
              ["provider quota hold asks for a re-observation"
               (let [calls (atom [])]
                 (with-redefs [provider-quota-status (fn [_] {:decision :hold :route "claude-fable" :scope :model :limits ["fable_7d"] :resets-at 2})
                               log! (fn [& _] nil) append-note! (fn [& _] nil) ticket-path (fn [_] "/nonexistent")
                               maybe-quota-reprobe! (fn [t s] (swap! calls conj [t (:route s)]))]
                   @provider-quota-module-loaded?
                   [(provider-quota-hold! "TEST-1" :implement "claude-fable") @calls]))
               [true [["TEST-1" "claude-fable"]]]]
              ["provider quota clear route asks for no re-observation"
               (let [calls (atom [])]
                 (with-redefs [provider-quota-status (fn [_] {:decision :clear})
                               maybe-quota-reprobe! (fn [t s] (swap! calls conj t))]
                   [(provider-quota-hold! "TEST-1" :implement "claude-opus") @calls]))
               [nil []]]
              ["quota reprobe notes the release once per hold key"
               (let [notes (atom [])]
                 (with-redefs [quota-reprobe-sync? (atom true) quota-reprobe-noted (atom #{})
                               quota-reprobe! (fn [& _] {:decision :probe :result "allowed" :attempts 3 :after :unknown :hold-key "claude-fable/x/9"})
                               log! (fn [& _] nil) append-note! (fn [t n] (swap! notes conj t))]
                   (maybe-quota-reprobe! "TEST-1" {:route "claude-fable"})
                   (maybe-quota-reprobe! "TEST-2" {:route "claude-fable"})
                   @notes))
               ["TEST-1"]]
              ["quota reprobe still held writes no release note"
               (let [notes (atom [])]
                 (with-redefs [quota-reprobe-sync? (atom true) quota-reprobe-noted (atom #{})
                               quota-reprobe! (fn [& _] {:decision :probe :result "rejected" :attempts 1 :after :hold :hold-key "k"})
                               log! (fn [& _] nil) append-note! (fn [t n] (swap! notes conj t))]
                   (maybe-quota-reprobe! "TEST-1" {:route "claude-fable"})
                   @notes))
               []]
              ["provider quota hold can be turned off"
               (with-redefs [provider-quota-hold-enabled? (fn [] false) provider-quota-status (fn [_] {:decision :hold})] (provider-quota-hold! "TEST-1" :implement "claude-fable")) nil]
              ["provider quota hold passes a clear route"
               (with-redefs [provider-quota-status (fn [_] {:decision :clear})] (provider-quota-hold! "TEST-1" :implement "claude-opus")) nil]
              ["provider quota hold passes an unreadable state"
               (with-redefs [provider-quota-status (fn [_] nil)] (provider-quota-hold! "TEST-1" :implement "claude-opus")) nil]
              ;; BOXP-405: the comparison alert names the model and harness version it is about.
              ["ai ops alert line names model and harness version"
               (ai-ops-alert-line (first (parse-ai-ops-alerts "{\"status\":\"success\",\"data\":{\"alerts\":[{\"labels\":{\"alertname\":\"AiOpsHarnessEvalRegression\",\"severity\":\"warning\",\"model_rev\":\"m1\",\"harness_version\":\"tb-1\"},\"state\":\"firing\"}]}}")))
               "AiOpsHarnessEvalRegression{state=firing,severity=warning,model_rev=m1,harness_version=tb-1}"]
              ;; BOXP-405: AI Ops decision support keeps allowlisted alert names only.
              ["ai ops alerts parse allowlist and sort"
               (parse-ai-ops-alerts "{\"status\":\"success\",\"data\":{\"alerts\":[{\"labels\":{\"alertname\":\"Watchdog\",\"severity\":\"none\"},\"state\":\"firing\"},{\"labels\":{\"alertname\":\"AiOpsOutcomeMeasurementStale\",\"severity\":\"warning\",\"definition_version\":\"outcome/v1-draft\"},\"annotations\":{\"description\":\"SECRET-BODY\"},\"state\":\"pending\"},{\"labels\":{\"alertname\":\"AiOpsOutcomeBurnFast\",\"severity\":\"warning\",\"window\":\"7d\"},\"state\":\"firing\",\"value\":\"2.5\"}]}}")
               [{:alertname "AiOpsOutcomeBurnFast" :state "firing" :severity "warning" :window "7d"}
                {:alertname "AiOpsOutcomeMeasurementStale" :state "pending" :severity "warning" :definition-version "outcome/v1-draft"}]]
              ["ai ops alerts parse rejects an unsuccessful response"
               (try (parse-ai-ops-alerts "{\"status\":\"error\",\"errorType\":\"bad_data\"}") :parsed (catch Exception _ :rejected)) :rejected]
              ["ai ops alerts parse rejects malformed json"
               (try (parse-ai-ops-alerts "<html>") :parsed (catch Exception _ :rejected)) :rejected]
              ["ai ops alerts parse rejects success without data.alerts"
               (try (parse-ai-ops-alerts "{\"status\":\"success\",\"data\":{}}") :parsed (catch Exception _ :rejected)) :rejected]
              ["ai ops alerts parse rejects success with null data.alerts"
               (try (parse-ai-ops-alerts "{\"status\":\"success\",\"data\":{\"alerts\":null}}") :parsed (catch Exception _ :rejected)) :rejected]
              ["ai ops alerts parse rejects success with non-list data.alerts"
               (try (parse-ai-ops-alerts "{\"status\":\"success\",\"data\":{\"alerts\":{}}}") :parsed (catch Exception _ :rejected)) :rejected]
              ["ai ops alerts parse accepts success with empty data.alerts"
               (parse-ai-ops-alerts "{\"status\":\"success\",\"data\":{\"alerts\":[]}}") []]
              ["ai ops summary fields distinguish ok, empty and unavailable"
               [(ai-ops-summary-fields nil)
                (ai-ops-summary-fields {:status "ok" :alerts []})
                (ai-ops-summary-fields {:status "ok" :alerts [{:alertname "AiOpsOutcomeBurnFast" :window "7d" :state "firing"} {:alertname "AiOpsOutcomeBurnFast" :window "7d" :state "pending"}]})
                (ai-ops-summary-fields {:status "unavailable" :reason "curl-exit-7"})]
               [{} {:ai-ops-alerts-status "ok" :ai-ops-alerts []} {:ai-ops-alerts-status "ok" :ai-ops-alerts ["AiOpsOutcomeBurnFast"]} {:ai-ops-alerts-status "unavailable"}]]
              ["ai ops prompt is omitted when disabled" (ai-ops-decision-prompt nil) nil]
              ["ai ops prompt states unavailable as unknown"
               (boolean (re-find #"Status: unavailable \(measurement could not be read: curl-exit-7\)\. Treat this as unknown, not as 'no alerts'"
                                 (ai-ops-decision-prompt {:status "unavailable" :reason "curl-exit-7"}))) true]
              ["ai ops prompt lists firing alerts with labels"
               (boolean (re-find #"Status: alerts AiOpsOutcomeBurnFast\{state=firing,severity=warning,window=7d\}; AiOpsOutcomeMeasurementStale\{state=pending\}\."
                                 (ai-ops-decision-prompt {:status "ok" :alerts [{:alertname "AiOpsOutcomeBurnFast" :state "firing" :severity "warning" :window "7d"} {:alertname "AiOpsOutcomeMeasurementStale" :state "pending"}]}))) true]
              ["ai ops prompt says none when nothing fires"
               (boolean (re-find #"Status: no AiOps alerts are firing or pending\." (ai-ops-decision-prompt {:status "ok" :alerts []}))) true]
              ["ai ops alerts disabled without datasource uid"
               (with-redefs [ai-ops-alerts-config (constantly nil)] (fetch-ai-ops-alerts)) nil]
              ["ai ops alerts unavailable without grafana env"
               (with-redefs [ai-ops-alerts-config (constantly {:uid "ds" :url nil :token nil :timeout-seconds 5})] (fetch-ai-ops-alerts))
               {:status "unavailable" :reason "grafana-env-missing"}]
              ["blocked summary wait reason"
               (let [saved (atom nil)]
                 (with-redefs [record-blocked-transition! (constantly true) move-card! (constantly nil)
                               update-frontmatter! (constantly nil) mark-run! (fn [_ _ _ extra] (reset! saved extra))]
                   (block-ticket! "BOXP-1" "run" :implement "blocked" 0 nil nil "TASK_BOARD_WAIT_REASON: external-hold"))
                 (:wait-reason @saved)) "external-hold"]
              ["continue marker" (result-marker "x\nTASK_BOARD_RESULT: continue\n") "continue"]
              ["gate pass returns to Ready" (final-status :implement "continue" 0 {:ok? true}) "ready"]
              ["legacy review gate pass returns to Ready" (final-status :implement "review" 0 {:ok? true}) "ready"]
              ["no marker gate pass returns to Ready" (final-status :implement nil 0 {:ok? true}) "ready"]
              ["fixable gate failure retries" (final-status :implement "continue" 0 {:ok? false :retryable? true}) "in-progress"]
              ["exhausted gate failure blocks" (final-status :implement "continue" 0 {:ok? false :retryable? true :retry-exhausted? true}) "blocked"]
              ["continuation limit blocks" (final-status :implement "continue" 0 {:ok? false :retryable? false :continuation-exhausted? true}) "blocked"]
              ["done stays done" (final-status :implement "done" 0 {:ok? true}) "done"]
              ["blocked stays blocked" (final-status :implement "blocked" 0 {:ok? true}) "blocked"]
              ["failed exit blocks" (final-status :implement "continue" 1 {:ok? true}) "blocked"]
              ["groom ends Ready" (final-status :groom "continue" 0 {:ok? true}) "ready"]
              ["owner acceptance is Blocked" (final-status :docs-edit "owner-acceptance" 0 {:ok? true}) "blocked"]
              ["legacy applied note is revisable" (localllm-prior-applied? "- x: localllm docs run r1 が 1 ファイルを更新し Review で停止しました（Done にはしません）。") true]
              ["current applied note is revisable" (localllm-prior-applied? "- x: localllm docs run r1 が 1 ファイルを更新し 本人確認待ちで停止しました") true]
              ["unapplied note is not revisable" (localllm-prior-applied? "- x: localllm docs run r1 が停止") false]
              ["coder blocked" (localllm-coder-result 0 "blocked" false) "blocked"]
              ["coder truncated" (localllm-coder-result 0 (result-marker (:last-message (localllm-coder-events ["{\"type\":\"message_end\",\"message\":{\"role\":\"assistant\",\"model\":\"m\",\"content\":[{\"type\":\"text\",\"text\":\"Fixed the bug; running tests\"}]}}"]))) false) "blocked"]
              ["coder fallback" (localllm-coder-result 0 "done" true) "blocked"]
              ["coder exit" (localllm-coder-result 1 "done" false) "blocked"]
              ["coder no model evidence" (:models-seen (localllm-coder-events [])) []]
              ["coder patch keeps commits and untracked files"
               (let [repo (str (fs/create-temp-dir))
                     git (fn [& args] @(p/process (into ["git" "-C" repo "-c" "user.email=t@example.invalid" "-c" "user.name=t"] args) {:out :string :err :string}))
                     _ (git "init" "-q")
                     _ (spit (str (fs/path repo "a.txt")) "a\n")
                     _ (git "add" "a.txt")
                     _ (git "commit" "-q" "-m" "init")
                     ws {:repo-worktrees [{:repo "t/r" :path repo}]}
                     bases (localllm-coder-base-shas ws)
                     _ (spit (str (fs/path repo "a.txt")) "b\n")
                     _ (git "commit" "-qam" "model commit")
                     _ (spit (str (fs/path repo "new.txt")) "n\n")
                     patch (str (fs/path repo ".." (str (fs/file-name repo) ".patch")))
                     [stat] (:diff-stat (localllm-coder-diff! ws bases patch))
                     text (slurp patch)]
                 [(:committed? stat) (boolean (re-find #"\+b" text)) (boolean (re-find #"new\.txt" text))])
               [true true true]]
              ["coder patch is repo-relative and restores into a fresh checkout"
               (let [mk (fn [] (let [repo (str (fs/create-temp-dir))
                                     git (fn [& args] @(p/process (into ["git" "-C" repo "-c" "user.email=t@example.invalid" "-c" "user.name=t"] args) {:out :string :err :string}))]
                                 (git "init" "-q")
                                 (spit (str (fs/path repo "a.txt")) "a\n")
                                 (git "add" "a.txt")
                                 (git "commit" "-q" "-m" "init")
                                 repo))
                     src (mk) dst (mk)
                     ws {:repo-worktrees [{:repo "t/r" :path src}]}
                     bases (localllm-coder-base-shas ws)
                     _ (spit (str (fs/path src "a.txt")) "b\n")
                     _ (fs/create-dirs (fs/path src "d"))
                     _ (spit (str (fs/path src "d" "new.txt")) "n\n")
                     patch (str (fs/path (fs/create-temp-dir) "localllm-coder.patch"))
                     _ (localllm-coder-diff! ws bases patch)
                     text (slurp patch)
                     restored (localllm-coder-restore! {:repo-worktrees [{:repo "t/r" :path dst}]} {:run-id "r1" :path patch})
                     other (localllm-coder-restore! {:repo-worktrees [{:repo "t/other" :path dst}]} {:run-id "r1" :path patch})]
                 [(boolean (re-find #"(?m)^\+\+\+ b/d/new\.txt$" text)) (:ok? restored) (:restored-from restored)
                  (slurp (str (fs/path dst "a.txt"))) (slurp (str (fs/path dst "d" "new.txt")))
                  (:category other)])
               [true true "r1" "b\n" "n\n" "previous-patch-restore-failed"]]
              ["coder restore checks every repo before applying"
               (let [mk (fn [content] (let [repo (str (fs/create-temp-dir))
                                            git (fn [& args] @(p/process (into ["git" "-C" repo "-c" "user.email=t@example.invalid" "-c" "user.name=t"] args) {:out :string :err :string}))]
                                        (git "init" "-q")
                                        (spit (str (fs/path repo "a.txt")) content)
                                        (git "add" "a.txt")
                                        (git "commit" "-q" "-m" "init")
                                        repo))
                     ok (mk "a\n") conflict (mk "z\n")
                     body "diff --git a/a.txt b/a.txt\n--- a/a.txt\n+++ b/a.txt\n@@ -1 +1 @@\n-a\n+b\n"
                     patch (str (fs/path (fs/create-temp-dir) "localllm-coder.patch"))
                     _ (spit patch (str "# Repository: t/ok\n" body "# Repository: t/conflict\n" body))
                     r (localllm-coder-restore! {:repo-worktrees [{:repo "t/ok" :path ok} {:repo "t/conflict" :path conflict}]} {:run-id "r1" :path patch})]
                 [(:ok? r) (:repos r) (slurp (str (fs/path ok "a.txt")))])
               [false ["t/conflict"] "a\n"]]
              ["coder base sync moves the run worktree to origin's default branch"
               (let [git (fn [dir & args] @(p/process (into ["git" "-C" dir "-c" "user.email=t@example.invalid" "-c" "user.name=t"] args) {:out :string :err :string}))
                     origin (str (fs/create-temp-dir)) work (str (fs/create-temp-dir)) lone (str (fs/create-temp-dir))
                     _ (git origin "init" "-q" "-b" "main")
                     _ (spit (str (fs/path origin "a.txt")) "old\n")
                     _ (git origin "add" "a.txt") _ (git origin "commit" "-q" "-m" "old")
                     _ (git work "clone" "-q" origin ".")
                     ;; the remote default branch moves to trunk after the clone
                     _ (git origin "checkout" "-q" "-b" "trunk")
                     _ (spit (str (fs/path origin "a.txt")) "new\n")
                     _ (git origin "commit" "-q" "-am" "new")
                     tip (str/trim (:out (git origin "rev-parse" "HEAD")))
                     _ (git lone "init" "-q")
                     stale (str/trim (:out (git work "rev-parse" "refs/remotes/origin/main")))
                     ok (localllm-coder-sync-base! {:repo-worktrees [{:repo "t/r" :path work}]})
                     bad (localllm-coder-sync-base! {:repo-worktrees [{:repo "t/r" :path work} {:repo "t/lone" :path lone}]})]
                 [(:ok? ok) (= tip (:head (first (:bases ok)))) (:ref (first (:bases ok))) (slurp (str (fs/path work "a.txt")))
                  ;; shared remote-tracking refs are left alone (no ref-lock races between runs)
                  (= stale (str/trim (:out (git work "rev-parse" "refs/remotes/origin/main"))))
                  (:exit (git work "rev-parse" "--verify" "-q" "refs/remotes/origin/trunk"))
                  (dissoc bad :bases)])
               [true true "refs/heads/trunk" "new\n" true 1 {:ok? false :category "repo-base-sync-failed" :repos ["t/lone"]}]]
              ["coder workspace check" (mapv localllm-coder-workspace-check [{:repo-worktrees []} {:repo-worktrees [{:repo "t/r" :error "x"}]} {:repo-worktrees [{:repo "t/r" :path "/w/r"}]}])
               [{:ok? false :category "no-repo-worktree"} {:ok? false :category "repo-worktree-failed" :repos ["t/r"]} {:ok? true}]]
              ["coder workspace check partial" (localllm-coder-workspace-check {:repo-worktrees [{:repo "t/a" :path "/w/a"} {:repo "t/b" :worktree-failed true}]})
               {:ok? false :category "repo-worktree-failed" :repos ["t/b"]}]
              ["coder pi provider" (mapv #(localllm-coder-pi-provider % "llama.cpp" "m")
                                         [{:providers {:llama.cpp {:baseUrl "http://r:8080/v1/" :models [{:id "m"}]}}}
                                          {:providers {:other {:baseUrl "http://x/v1" :models [{:id "m"}]}}}
                                          {:providers {:llama.cpp {:models [{:id "m"}]}}}
                                          {:providers {:llama.cpp {:baseUrl "http://r:8080/v1" :models [{:id "other"}]}}}])
               [{:ok? true :base-url "http://r:8080/v1"} {:ok? false :category "pi-provider-missing"}
                {:ok? false :category "pi-provider-base-url-missing"} {:ok? false :category "pi-model-not-configured"}]]
              ["coder previous patch by write time, same second"
               (with-redefs [root (let [r (str (fs/create-temp-dir))] (constantly r))]
                 (let [w (fn [run t] (let [p (fs/path (run-dir "T-1" run) "localllm-coder.patch")]
                                       (fs/create-dirs (fs/parent p)) (spit (str p) "x\n")
                                       (fs/set-last-modified-time p (java.nio.file.attribute.FileTime/fromMillis t))))]
                   (w "20261030T000000Z-ffff" 1000)
                   (w "20261030T000000Z-0000" 2000)
                   (fs/create-dirs (run-dir "T-1" "20261030T000000Z-1111"))
                   (:run-id (localllm-coder-previous-patch "T-1" "20261030T000000Z-1111"))))
               "20261030T000000Z-0000"]
              ;; BOXP-1093 spec 閉じ込め 7「成果を消さない」(2026-12-07 codex review P0):
              ;; the patch is a copy, not necessarily complete, so the runner never
              ;; puts the worktree back after a run (no reset / clean on any path).
              ["coder runner never resets or cleans the worktree after a run"
               (let [parts (fs/path (fs/parent localllm-coder-runner-source-path) "runner")
                     src (str (slurp localllm-coder-runner-source-path)
                              (when (fs/directory? parts)
                                (apply str (map #(slurp (str %)) (sort (fs/glob parts "*.bb"))))))]
                 [(boolean (re-find #"\"clean\" \"-q\"" src))
                  (boolean (re-find #"\"reset\" \"-q\" \"--hard\" base\]\)" src))
                  (some? (resolve 'localllm-coder-reset!))])
               [false false false]]
              ;; spec 例: モデルが .gitignore に diag/ を足してテストが diag/out.txt を書く
              ;; → patch・commit には入らないが worktree に残る。
              ["coder patch keeps files newly ignored by the model in the worktree"
               (let [repo (str (fs/create-temp-dir))
                     git (fn [& args] @(p/process (into ["git" "-C" repo "-c" "user.email=t@example.invalid" "-c" "user.name=t"] args) {:out :string :err :string}))
                     _ (git "init" "-q")
                     _ (spit (str (fs/path repo "a.txt")) "a\n")
                     _ (git "add" "a.txt")
                     _ (git "commit" "-q" "-m" "init")
                     ws {:repo-worktrees [{:repo "t/r" :path repo}]}
                     bases (localllm-coder-base-shas ws)
                     _ (spit (str (fs/path repo ".gitignore")) "diag/\n")
                     _ (fs/create-dirs (fs/path repo "diag"))
                     _ (spit (str (fs/path repo "diag" "out.txt")) "once")
                     patch (str (fs/path (fs/create-temp-dir) "localllm-coder.patch"))
                     r (localllm-coder-diff! ws bases patch)]
                 [(:ok? r) (str/includes? (slurp patch) "out.txt") (slurp (str (fs/path repo "diag" "out.txt")))
                  (slurp (str (fs/path repo ".gitignore")))])
               [true false "once" "diag/\n"]]
              ;; spec 例: 追跡外の `-`（中身 hi）→ patch に +hi を含む新規ファイル `-`。
              ;; The patch follows the commit's rule (git add -A on a copy of the index);
              ;; the real index is not changed.
              ["coder patch holds an untracked file named - with its content"
               (let [repo (str (fs/create-temp-dir))
                     git (fn [& args] @(p/process (into ["git" "-C" repo "-c" "user.email=t@example.invalid" "-c" "user.name=t"] args) {:out :string :err :string}))
                     _ (git "init" "-q")
                     _ (spit (str (fs/path repo "a.txt")) "a\n")
                     _ (git "add" "a.txt")
                     _ (git "commit" "-q" "-m" "init")
                     ws {:repo-worktrees [{:repo "t/r" :path repo}]}
                     bases (localllm-coder-base-shas ws)
                     _ (spit (str (fs/path repo "-")) "hi\n")
                     _ (spit (str (fs/path repo "a.txt")) "b\n")
                     patch (str (fs/path (fs/create-temp-dir) "localllm-coder.patch"))
                     r (localllm-coder-diff! ws bases patch)
                     text (slurp patch)
                     other (str (fs/create-temp-dir))
                     _ @(p/process ["git" "-C" other "init" "-q"])
                     _ (spit (str (fs/path other "a.txt")) "a\n")
                     body (str (fs/path (fs/create-temp-dir) "body.patch"))
                     _ (spit body (str/replace-first text #"^# Repository: [^\n]*\n" ""))
                     applied @(p/process ["git" "-C" other "apply" "--binary" body] {:out :string :err :string})]
                 [(:ok? r) (boolean (re-find #"\n\+hi\n" text)) (:out (git "status" "--porcelain" "-uall"))
                  (:exit applied) (when (fs/exists? (fs/path other "-")) (slurp (str (fs/path other "-")))) (slurp (str (fs/path other "a.txt")))])
               [true true " M a.txt\n?? -\n" 0 "hi\n" "b\n"]]
              ;; spec 例: 公開が失敗しても pr-draft.md に文案が残る。pr.md は読まずに
              ;; run dir へ移す（通常ファイル・リンク数 1 のときだけ）。
              ;; spec 閉じ込め 7 (2026-12-07 codex review P0): HOME is deleted only
              ;; when the draft was moved out or there was none.
              ["coder keeps HOME when the PR draft could not be moved"
               (let [d (fs/create-temp-dir)
                     case! (fn [setup]
                             (let [home (fs/path d (str "h" (rand-int 1000000))) tmp (fs/path d (str "t" (rand-int 1000000)))
                                   run (fs/path d (str "r" (rand-int 1000000)))]
                               (fs/create-dirs home) (fs/create-dirs tmp) (fs/create-dirs run)
                               (setup home tmp)
                               (let [r (localllm-coder-clean-home! home tmp run)]
                                 [r (fs/exists? home) (fs/exists? tmp)])))]
                 (try [(case! (fn [h _] (spit (str (fs/path h "pr.md")) "# t\n")))
                       (case! (fn [_ _]))
                       (case! (fn [h _] (spit (str (fs/path h "x")) "y") (fs/create-link (fs/path h "pr.md") (fs/path h "x"))))
                       ;; 2026-12-07 codex review P0: the draft's body in TMP behind
                       ;; a symlink pr.md; neither HOME nor TMP is deleted.
                       (case! (fn [h t] (spit (str (fs/path t "draft")) "# t\n") (fs/create-sym-link (fs/path h "pr.md") (fs/path t "draft"))))]
                      (finally (fs/delete-tree d))))
               [[{:kept? true :home-kept? false} false false]
                [{:kept? false :home-kept? false} false false]
                [{:kept? false :home-kept? true} true true]
                [{:kept? false :home-kept? true} true true]]]
              ["coder keeps the PR draft in the run dir before HOME is deleted"
               (let [d (fs/create-temp-dir)
                     case! (fn [setup]
                             (let [home (fs/path d (str "h" (rand-int 1000000))) run (fs/path d (str "r" (rand-int 1000000)))]
                               (fs/create-dirs home) (fs/create-dirs run)
                               (setup home)
                               (let [r (localllm-coder-keep-pr-draft! home run)
                                     kept (fs/path run "pr-draft.md")]
                                 [r (when (fs/exists? kept {:nofollow-links true})
                                      (if (fs/sym-link? kept) :link (slurp (str kept))))])))]
                 [(case! #(spit (str (fs/path % "pr.md")) "# t\nbody\n"))
                  (case! (fn [_]))
                  (case! #(fs/create-sym-link (fs/path % "pr.md") (fs/path d "elsewhere")))
                  (case! #(do (spit (str (fs/path % "x")) "y") (fs/create-link (fs/path % "pr.md") (fs/path % "x"))))])
               [[true "# t\nbody\n"] [false nil] [false nil] [false nil]]]
              ;; spec 閉じ込め 7 (BOXP-1096 案 B'): the runner never reads model
              ;; bytes of unknown size. The patch is written by a bounded child
              ;; straight into the file; past the limit nothing is kept and the
              ;; worktree stays as the model left it.
              ["coder patch over the limit is refused and the worktree stays"
               (let [repo (str (fs/create-temp-dir))
                     git (fn [& args] @(p/process (into ["git" "-C" repo "-c" "user.email=t@example.invalid" "-c" "user.name=t"] args) {:out :string :err :string}))
                     _ (git "init" "-q")
                     _ (spit (str (fs/path repo "a.txt")) "a\n")
                     _ (git "add" "a.txt")
                     _ (git "commit" "-q" "-m" "init")
                     ws {:repo-worktrees [{:repo "t/r" :path repo}]}
                     bases (localllm-coder-base-shas ws)
                     _ (spit (str (fs/path repo "a.txt")) "b\n")
                     _ (spit (str (fs/path repo "big.txt")) (apply str (repeat 200000 "y\n")))
                     patch (str (fs/path (fs/create-temp-dir) "localllm-coder.patch"))
                     r (localllm-coder-diff! ws bases patch {:patch-max-bytes 65536 :commit-max-bytes 100000000 :list-max-bytes 4194304 :max-entries 100})]
                 ;; the child killed at the limit leaves no core dump in the worktree
                 [(:ok? r) (:category r) (fs/exists? patch) (:out (git "status" "--porcelain" "-uall")) (slurp (str (fs/path repo "a.txt")))])
               [false "patch-too-large" false " M a.txt\n?? big.txt\n" "b\n"]]
              ["coder patch within the limit: size known by stat, dirty from the change list"
               (let [repo (str (fs/create-temp-dir))
                     git (fn [& args] @(p/process (into ["git" "-C" repo "-c" "user.email=t@example.invalid" "-c" "user.name=t"] args) {:out :string :err :string}))
                     _ (git "init" "-q")
                     _ (spit (str (fs/path repo "a.txt")) "a\n")
                     _ (git "add" "a.txt")
                     _ (git "commit" "-q" "-m" "init")
                     clean-repo (str (fs/create-temp-dir))
                     _ @(p/process ["git" "-C" clean-repo "init" "-q"])
                     _ @(p/process ["git" "-C" clean-repo "-c" "user.email=t@example.invalid" "-c" "user.name=t" "commit" "-q" "--allow-empty" "-m" "init"])
                     ws {:repo-worktrees [{:repo "t/r" :path repo} {:repo "t/clean" :path clean-repo}]}
                     bases (localllm-coder-base-shas ws)
                     _ (spit (str (fs/path repo "a.txt")) "b\n")
                     patch (str (fs/path (fs/create-temp-dir) "localllm-coder.patch"))
                     r (localllm-coder-diff! ws bases patch)]
                 [(:ok? r) (= (:bytes r) (fs/size patch)) (mapv (juxt :repo :dirty?) (:diff-stat r))
                  (str/starts-with? (slurp patch) "# Repository: t/r\n")])
               [true true [["t/r" true] ["t/clean" false]] true]]
              ["coder change list: commit size and entry count are bounded"
               (let [repo (str (fs/create-temp-dir))
                     git (fn [& args] @(p/process (into ["git" "-C" repo "-c" "user.email=t@example.invalid" "-c" "user.name=t"] args) {:out :string :err :string}))
                     _ (git "init" "-q")
                     _ (spit (str (fs/path repo "a.txt")) "a\n")
                     _ (git "add" "a.txt")
                     _ (git "commit" "-q" "-m" "init")
                     ws {:repo-worktrees [{:repo "t/r" :path repo}]}
                     bases (localllm-coder-base-shas ws)
                     _ (spit (str (fs/path repo "u.bin")) (apply str (repeat 2000 "z")))
                     _ (doseq [i (range 5)] (spit (str (fs/path repo (str "f" i))) "f"))
                     run (fn [limits] (let [patch (str (fs/path (fs/create-temp-dir) "localllm-coder.patch"))
                                            r (localllm-coder-diff! ws bases patch (merge {:patch-max-bytes 1000000 :commit-max-bytes 4000000 :list-max-bytes 4194304 :max-entries 100} limits))]
                                        [(:category r) (fs/exists? patch)]))]
                 [(run {:commit-max-bytes 1000}) (run {:max-entries 3}) (run {:list-max-bytes 20}) (run {})])
               [["commit-too-large" false] ["commit-too-large" false] ["change-list-too-large" false] [nil true]]]
              ;; spec 閉じ込め 7 (2026-12-07 codex review P0, name decoding): a
              ;; name that is not valid UTF-8 cannot be measured (it decoded to a
              ;; replacement character and counted 0), so the bound is unknown and
              ;; nothing is added: no object, no patch, the file stays.
              ["coder change list refuses names it cannot decode and writes no objects"
               (let [repo (str (fs/create-temp-dir))
                     git (fn [& args] @(p/process (into ["git" "-C" repo "-c" "user.email=t@example.invalid" "-c" "user.name=t"] args) {:out :string :err :string}))
                     _ (git "init" "-q")
                     _ (spit (str (fs/path repo "a.txt")) "a\n")
                     _ (git "add" "a.txt")
                     _ (git "commit" "-q" "-m" "init")
                     ws {:repo-worktrees [{:repo "t/r" :path repo}]}
                     bases (localllm-coder-base-shas ws)
                     _ @(p/process ["sh" "-c" "head -c 300000 /dev/zero > \"$(printf 'bad\\377.bin')\""] {:dir repo})
                     objects (fn [] (count (filter #(fs/regular-file? %) (file-seq (io/file repo ".git" "objects")))))
                     before (objects)
                     patch (str (fs/path (fs/create-temp-dir) "localllm-coder.patch"))
                     r (localllm-coder-diff! ws bases patch {:patch-max-bytes 10000000 :commit-max-bytes 100000000 :list-max-bytes 4194304 :max-entries 100})]
                 [(:ok? r) (:category r) (fs/exists? patch) (= before (objects))
                  (str/trim (:out @(p/process ["sh" "-c" "find . -maxdepth 1 -type f -name 'bad*.bin' -size +200k | wc -l"] {:dir repo :out :string})))])
               [false "change-list-name-undecodable" false true "1"]]
              ["coder status entries: split as bytes, strict UTF-8, deletions marked"
               (let [b (fn [& parts] (byte-array (mapcat #(if (string? %) (seq (.getBytes ^String % "UTF-8")) [(unchecked-byte %)]) parts)))]
                 [(localllm-coder-status-entries (b "?? 日本.txt" 0 " D gone" 0))
                  (localllm-coder-status-entries (b "?? x" 0xff "y" 0))
                  (localllm-coder-status-entries (b "??x" 0))])
               [[{:xy "??" :name "日本.txt"} {:xy " D" :name "gone"}]
                {:error "change-list-name-undecodable"}
                {:error "change-list-malformed"}]]
              ;; spec 閉じ込め 7 (2026-12-07 codex review P0): the commit room counts
              ;; allocated blocks, not logical sizes, and nothing is added (no
              ;; object written) when it is over. 24 files of 5,000 bytes are
              ;; 120,000 bytes but take 2 blocks each plus the 256 fan-out dirs.
              ["coder change list counts allocated blocks and writes no objects when over"
               (let [repo (str (fs/create-temp-dir))
                     git (fn [& args] @(p/process (into ["git" "-C" repo "-c" "user.email=t@example.invalid" "-c" "user.name=t"] args) {:out :string :err :string}))
                     _ (git "init" "-q")
                     _ (spit (str (fs/path repo "a.txt")) "a\n")
                     _ (git "add" "a.txt")
                     _ (git "commit" "-q" "-m" "init")
                     ws {:repo-worktrees [{:repo "t/r" :path repo}]}
                     bases (localllm-coder-base-shas ws)
                     rnd (java.util.Random. 1)
                     _ (doseq [i (range 24)] (let [b (byte-array 5000)] (.nextBytes rnd b) (fs/write-bytes (fs/path repo (str "f" i)) b)))
                     objects (fn [] (:out (git "count-objects")))
                     before (objects)
                     block (localllm-coder-block-size repo)
                     patch (str (fs/path (fs/create-temp-dir) "localllm-coder.patch"))
                     r (localllm-coder-diff! ws bases patch {:patch-max-bytes 100000000 :commit-max-bytes 150000 :list-max-bytes 4194304 :max-entries 100})
                     ok (localllm-coder-change-list! repo (str patch ".l") {:list-max-bytes 4194304 :commit-max-bytes 100000000 :max-entries 100})]
                 ;; + one tree block per entry and depth, + the index copy
                 ;; and rewrite: 2 x blocks(index size + 160 x entries).
                 [(:category r) (fs/exists? patch) (= before (objects))
                  (= (:bytes ok) (+ (* block (+ 256 (* 24 (quot (+ 5000 5 64 block -1) block)) 24))
                                    (* 2 block (quot (+ (fs/size (fs/path repo ".git" "index")) (* 160 24) block -1) block))))])
               ["commit-too-large" false true true]]
              ;; 2026-12-07 codex review P0: the commit room is one budget for the
              ;; whole run. Two repos that each fit but together do not: the second
              ;; is refused before its `git add` writes any object.
              ["coder commit room is shared by every repo of the run"
               (let [mk (fn [seed]
                          (let [repo (str (fs/create-temp-dir))
                                git (fn [& args] @(p/process (into ["git" "-C" repo "-c" "user.email=t@example.invalid" "-c" "user.name=t"] args) {:out :string :err :string}))
                                rnd (java.util.Random. seed)]
                            (git "init" "-q") (spit (str (fs/path repo "a.txt")) "a\n") (git "add" "a.txt") (git "commit" "-q" "-m" "init")
                            [repo git rnd]))
                     [r1 _ rnd1] (mk 1) [r2 git2 rnd2] (mk 2)
                     ws {:repo-worktrees [{:repo "t/r1" :path r1} {:repo "t/r2" :path r2}]}
                     bases (localllm-coder-base-shas ws)
                     _ (doseq [[r rnd] [[r1 rnd1] [r2 rnd2]] i (range 10)]
                         (let [b (byte-array 5000)] (.nextBytes rnd b) (fs/write-bytes (fs/path r (str "f" i)) b)))
                     one (:bytes (localllm-coder-change-list! r1 (str (fs/path (fs/create-temp-dir) "l")) {:list-max-bytes 4194304 :commit-max-bytes 100000000 :max-entries 100}))
                     before (:out (git2 "count-objects"))
                     patch (str (fs/path (fs/create-temp-dir) "localllm-coder.patch"))
                     limits {:patch-max-bytes 100000000 :list-max-bytes 4194304 :max-entries 100}
                     over (localllm-coder-diff! ws bases patch (assoc limits :commit-max-bytes (quot (* 3 one) 2)))
                     after (:out (git2 "count-objects"))
                     fits (localllm-coder-diff! ws bases (str patch "2") (assoc limits :commit-max-bytes (* 3 one)))]
                 [(:category over) (:repo over) (fs/exists? patch) (= before after) (:ok? fits)])
               ["commit-too-large" "t/r2" false true true]]
              ["coder previous patch over the limit is not read"
               (let [d (fs/create-temp-dir) patch (str (fs/path d "localllm-coder.patch"))
                     _ (with-open [f (java.io.RandomAccessFile. patch "rw")] (.setLength f 3221225472))
                     r (try (localllm-coder-restore! {:repo-worktrees [{:repo "t/r" :path (str d)}]} {:run-id "r1" :path patch})
                            (catch Throwable e {:threw (.getName (class e))}))]
                 (try (select-keys r [:ok? :category]) (finally (fs/delete-tree d))))
               {:ok? false :category "previous-patch-too-large"}]
              ["coder restore without previous patch" (localllm-coder-restore! {:repo-worktrees []} nil) {:ok? true}]
              ["coder env allowlist" (localllm-coder-base-env {"PATH" "/usr/bin" "GH_TOKEN" "x" "AWS_PROFILE" "p" "KUBECONFIG" "k" "HOME" "/home/boxp" "ANTHROPIC_API_KEY" "a"} "/run/h")
               {"PATH" "/usr/bin" "HOME" "/run/h" "PI_OFFLINE" "1" "CODEX_HOME" "/run/h/.codex" "CLAUDE_CONFIG_DIR" "/run/h/.claude"}]
              ["coder events" (localllm-coder-events [(json/generate-string {:type "message_end" :message {:role "assistant" :model "m" :provider "llama.cpp" :content [{:type "text" :text "hello"}]}})
                                                        (json/generate-string {:type "message_end" :message {:role "assistant" :model "other" :content [{:type "text" :text "last"}]}})])
               {:models-seen ["m" "other"] :last-message "last"}]] )]
      (if (= actual expected) (println (str "PASS: " label))
          (do (println (str "FAIL: " label " got " (pr-str actual))) (swap! failures conj label))))
    ;; BOXP-408: only the Claude and Codex CLI workers run under the TODO contract.
    (doseq [[agent expected] {"claude-opus" true "codex" true "codex-sol" true "localllm" false "localllm-coder" false}]
      (if (= expected (todo-contract-agent? agent))
        (println (str "PASS: todo contract " agent))
        (do (println (str "FAIL: todo contract " agent)) (swap! failures conj (str "todo contract " agent)))))
    ;; BOXP-277: localllm maps to :docs-edit; BOXP-290: Backlog gets the runner-side groom.
    (doseq [[status expected] {"backlog" :docs-groom "ready" :docs-edit "in-progress" :docs-edit
                               "review" :docs-edit "blocked" :docs-edit "done" nil}]
      (let [actual (candidate-action {:lane (status->lane status) :status status} "localllm")]
        (if (= expected actual)
          (println (str "PASS: localllm " status " -> " (pr-str actual)))
          (do (println (str "FAIL: localllm " status " expected " (pr-str expected) " got " (pr-str actual)))
              (swap! failures conj (str "localllm candidate " status))))))
    (doseq [assignee ["localllm-high" "local-llm" "gemma4"]]
      (if (not (supported-assignee? assignee))
        (println (str "PASS: unsupported localllm alias ignored: " assignee))
        (do (println (str "FAIL: localllm alias was supported: " assignee))
            (swap! failures conj assignee))))
    (if @localllm-docs-module-loaded?
      (let [vault (str (fs/create-temp-dir))
            resolve-path (resolve 'localllm-docs/resolve-vault-path)
            roots ["Projects/task-board-localllm-docs/pilot"]]
        (fs/create-dirs (fs/path vault "Projects/task-board-localllm-docs/pilot"))
        (fs/create-dirs (fs/path vault "Secret"))
        (spit (str (fs/path vault "Secret/s.md")) "x")
        (spit (str (fs/path vault "Projects/task-board-localllm-docs/pilot/ok.md")) "---\na: b\n---\n\n# t\n\n## s\n\nbody\n")
        (fs/create-sym-link (fs/path vault "Projects/task-board-localllm-docs/pilot/link.md") (fs/path vault "Secret/s.md"))
        (doseq [[rel expected] [["Projects/task-board-localllm-docs/pilot/ok.md" true]
                                ["Projects/task-board-localllm-docs/pilot/new.md" true]
                                ["Projects/task-board-localllm-docs/pilot/link.md" false]
                                ["Projects/task-board-localllm-docs/pilot/../../x.md" false]
                                ["Secret/s.md" false]
                                ["/etc/passwd" false]
                                ["Projects/task-board-localllm-docs/pilot/x.txt" false]]]
          (let [actual (boolean (:ok? (resolve-path vault rel roots)))]
            (if (= expected actual)
              (println (str "PASS: localllm path " rel " -> " actual))
              (do (println (str "FAIL: localllm path " rel " expected " expected " got " actual))
                  (swap! failures conj (str "localllm path " rel))))))
        (let [apply-doc (resolve 'localllm-docs/apply-changes-to-document)
              original (slurp (str (fs/path vault "Projects/task-board-localllm-docs/pilot/ok.md")))]
          (doseq [[label changes expected] [["frontmatter protected" [{:op "replace-text" :heading "" :old_text "a: b" :new_text "a: c"}] false]
                                            ["section replace" [{:op "replace-section" :heading "## s" :old_text "" :new_text "new"}] true]
                                            ["unknown heading" [{:op "replace-section" :heading "## zz" :old_text "" :new_text "new"}] false]
                                            ["unbalanced fence" [{:op "append-section" :heading "## c" :old_text "" :new_text "```\nx"}] false]]]
            (let [actual (boolean (:ok? (apply-doc original changes true)))]
              (if (= expected actual)
                (println (str "PASS: localllm executor " label))
                (do (println (str "FAIL: localllm executor " label " expected " expected " got " actual))
                    (swap! failures conj (str "localllm executor " label))))))))
      (do (println "FAIL: localllm docs module could not be loaded")
          (swap! failures conj "localllm module")))

    ;; BOXP-296: ticket writes are atomic (no truncated file is ever visible)
    ;; and a localllm run reads text + frontmatter from one locked read.
    (let [tmp (fs/create-temp-dir)
          ticket-dir (fs/path tmp "Tickets")
          _ (fs/create-dirs ticket-dir)
          ticket-file (fs/path ticket-dir "BOXP-296.md")
          lines ["---" "id: BOXP-296" "status: ready" "assignee: localllm" "docs-mode: amend"
                 "docs-target: ひとはこさんバース/世界観設定/検証.md" "docs-plan: 20261025T071453Z-06df4146-50be-492a-86fb-79d05f2a7e2d"
                 "---" "" "# BOXP-296: t" "" "## Notes" "" "- n"]]
      (try
        (write-lines! ticket-file lines)
        (write-lines! ticket-file (conj lines "- n2"))
        (let [leftovers (filter #(str/ends-with? (fs/file-name %) ".tmp") (fs/list-dir ticket-dir))
              content (slurp (str ticket-file))
              {:keys [text frontmatter]} (with-redefs [ticket-path (fn [_] ticket-file)] (read-ticket "BOXP-296"))]
          (if (and (empty? leftovers)
                   (= content (str (str/join "\n" (conj lines "- n2")) "\n"))
                   (= text content)
                   (= "amend" (:docs-mode frontmatter))
                   (= "ひとはこさんバース/世界観設定/検証.md" (:docs-target frontmatter))
                   (= "20261025T071453Z-06df4146-50be-492a-86fb-79d05f2a7e2d" (:docs-plan frontmatter))
                   (= frontmatter (frontmatter-map (vec (str/split-lines text)))))
            (println "PASS: write-lines! replaces atomically and read-ticket derives frontmatter from the same text")
            (do (println (str "FAIL: atomic write / read-ticket leftovers=" (count leftovers) " fm=" frontmatter))
                (swap! failures conj "atomic write / read-ticket"))))
        (finally (fs/delete-tree tmp))))

    ;; BOXP-369: a heartbeat rewrite truncates the lock file before writing it
    ;; back (under the ticket guard).  A reservation check that lands in that
    ;; window must still see the run as live, otherwise another ticket on the
    ;; same PR could start while the budget has one failure left.
    (let [tmp (str (fs/create-temp-dir))]
      (try
        (with-redefs [root (constantly tmp)]
          (let [ticket "TEST-RESERVE"
                path (lock-path ticket)
                lock {:ticket ticket :run-id "r-1" :heartbeat-at (now-str)}
                _ (write-edn-file! path lock)
                in-window (promise)
                writer (future
                         (with-ticket-lock-guard
                          ticket
                          (fn []
                            (spit (str path) "")
                            (deliver in-window true)
                            (Thread/sleep 300)
                            (write-edn-file! path (assoc lock :heartbeat-at (now-str))))))
                _ @in-window
                during-rewrite (gate-budget-reservation-live? {:ticket ticket :run-id "r-1"})
                _ @writer
                ;; An existing but empty lock (no writer) still fails closed.
                _ (spit (str path) "")
                empty-lock (gate-budget-reservation-live? {:ticket ticket :run-id "r-1"})
                _ (fs/delete path)
                no-lock (gate-budget-reservation-live? {:ticket ticket :run-id "r-1"})
                _ (write-edn-file! path (assoc lock :run-id "r-2"))
                other-run (gate-budget-reservation-live? {:ticket ticket :run-id "r-1"})]
            (if (and during-rewrite empty-lock (not no-lock) (not other-run))
              (println "PASS: gate budget reservation stays live while its lock is being rewritten")
              (do (println (str "FAIL: gate budget reservation liveness during=" during-rewrite
                                " empty=" empty-lock " none=" no-lock " other=" other-run))
                  (swap! failures conj "gate budget reservation liveness")))))
        (finally (fs/delete-tree tmp))))

    (if (seq @failures)
      (do (println (str "FAILED: " (count @failures) " test(s) failed")) (System/exit 1))
      (println "All tests passed."))))
