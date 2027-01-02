#!/usr/bin/env bb

(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.edn :as edn]
         '[clojure.java.io :as io]
         '[clojure.string :as str])

;; Keep the entry path stable when definitions later move into loaded files.
(def runner-entry-file *file*)

;; BOXP-1246: load definitions in their original order in the current namespace.
(let [dir (fs/path (fs/parent (fs/canonicalize runner-entry-file)) "runner")]
  (doseq [part [
                "01-board-lock.bb"
                "02-recovery-workspace.bb"
                "03-quota-review.bb"
                "04-agents.bb"
                "05-coder-continuation.bb"
                "06-findings-wait.bb"
                "07-handoff.bb"
                "08-process-card.bb"
                "09-worktrees.bb"
                "10-prune-loop.bb"
                "11-self-tests.bb"
                "12-shutdown-home.bb"
                "13-resume-storage.bb"
                "14-card-recovery.bb"
                "15-unreadable-tickets.bb"
                "16-start-guard.bb"
                "17-rollout-gate.bb"
                "18-returned-result.bb"
  ]]
    (load-file (str (fs/path dir part)))))
;; BOXP-1246: end of ordered runner parts.

;; Only dispatch when executed as a script (`bb task_board_runner.bb ...`), so that
;; tests can `load-file` this file to exercise pure functions without side effects.
(when (= *file* (System/getProperty "babashka.file"))
(case (or (first *command-line-args*) "tick")
  "tick" (let [args (vec (rest *command-line-args*))]
           (when-not (contains? #{0 2} (count args)) (usage))
           (when (= 2 (count args))
             (when-not (= "--ticket" (first args)) (usage))
             (reset! only-ticket (second args)))
           (reset! quota-reprobe-sync? true)
           (recover-locks!) (tick!) (drain-in-flight!) (sync-all!)
           ;; One-shot ticks also refresh metrics.prom (loop! does it per poll),
           ;; waiting for the SLI refresh because the process exits next.
           (maybe-write-ai-ops-metrics! true))
  ;; BOXP-306: the operator accept / rollback commands are retired. Both print
  ;; the notice and exit without touching any file (a copied command from an
  ;; old Notes line must not restore or rewrite a note by surprise).
  ("localllm-rollback" "localllm-accept")
  (do (binding [*out* *err*]
        (println (str "error: " (first *command-line-args*) " は廃止されました (BOXP-306)。localllm の変更は対象ノートへ直接反映され、専用の採用 / 取消操作はありません。"
                      "戻す場合は Obsidian の履歴機能を使ってください。ファイルは変更していません。")))
      (System/exit 2))
  ;; BOXP-306: one-off migration of notes written before the change (legacy
  ;; span markers / `localllm-unreviewed` marks removed, current text kept).
  ;; Dry-run unless `--apply`; same write lock as the localllm commits.
  "localllm-migrate-markers" (let [args (vec (rest *command-line-args*))]
                               (when-not (contains? #{[] ["--apply"]} args) (usage))
                               (if @localllm-docs-module-loaded?
                                 (let [r ((resolve 'localllm-docs/migrate-markers!) (vault)
                                          {:apply? (= ["--apply"] args)
                                           :lock-path (str (fs/path (root) "locks" "localllm-docs-write.lock"))})]
                                   (println (pr-str (dissoc r :results)))
                                   (doseq [x (:results r)] (println (pr-str x)))
                                   (when (some #(= :skipped (:status %)) (:results r)) (System/exit 3)))
                                 (fail "localllm_docs.bb could not be loaded")))
  "loop" (do (maybe-start-home-apply!) (loop!))
  "sync" (do (ensure-root!) (sync-all!))
  "prepare-shutdown" (prepare-shutdown!)
  "recover" (recover-locks!)
  "prune-workspaces" (let [args (rest *command-line-args*)]
                       (when-not (contains? #{[] ["--dry-run"]} (vec args))
                         (usage))
                       (prune-workspaces! {:dry-run? (= ["--dry-run"] (vec args))}))
  "reclaim-generated" (let [args (vec (rest *command-line-args*))]
                        (when-not (contains? #{[] ["--dry-run"]} args) (usage))
                        (reclaim-generated-outputs! {:dry-run? (= ["--dry-run"] args)}))
  "criteria-trial-report" (do (when (seq (rest *command-line-args*)) (usage)) (print-criteria-trial-report!))
  "workspace-metrics" (let [args (vec (rest *command-line-args*))
                            hours (if (empty? args) 48
                                    (when (and (= 2 (count args)) (= "--since-hours" (first args)))
                                      (try (Long/parseLong (second args)) (catch Exception _ nil))))]
                        (when-not (and hours (pos? hours)) (usage))
                        (print-workspace-metrics! hours))
  "gate-budget-status" (let [[ticket-id] (rest *command-line-args*)]
                         (when-not (and ticket-id (re-matches #"[A-Z]+-\d+" ticket-id)) (usage))
                         (let [budget (read-gate-failure-budget)
                               pr-ids (distinct (concat (gate-budget-scope-prs budget ticket-id)
                                                        (->> (vals (:failures budget))
                                                             (filter #(= ticket-id (:ticket %))) (keep :pr))))]
                           (prn {:ticket ticket-id
                                 :statuses (into [(gate-budget-status budget :ticket ticket-id)]
                                                 (map #(gate-budget-status budget :pr %) pr-ids))
                                 :failures (->> (vals (:failures budget))
                                                (filter #(= ticket-id (:ticket %)))
                                                (sort-by :recorded-at)
                                                vec)})))
  "gate-budget-exclude-pr" (let [args (vec (rest *command-line-args*))
                                 [ticket-id target] args
                                 by (arg-value args "--by")
                                 pr (when (and target (re-matches #"[^/\s]+/[^/\s#]+#\d+" target))
                                      (canonical-pr-id (str "github.com/" (str/replace target #"#" "/pull/"))))]
                             (when-not (and (= 4 (count args)) (= "--by" (nth args 2))
                                            ticket-id (re-matches #"[A-Z]+-\d+" ticket-id)
                                            pr (not (str/blank? by))) (usage))
                             (prn (gate-budget-exclude-pr! ticket-id pr by)))
  ;; BOXP-369: explicit Owner resume.  Not called by the runner itself.
  "gate-budget-grant" (let [args (vec (rest *command-line-args*))
                            target (first args)
                            amount (some-> (arg-value args "--amount") parse-long)
                            by (arg-value args "--by")
                            [scope key] (cond
                                          (and target (re-matches #"[A-Z]+-\d+" target)) [:ticket target]
                                          (and target (re-matches #"[^/\s]+/[^/\s#]+#\d+" target))
                                          [:pr (canonical-pr-id (str "github.com/" (str/replace target #"#" "/pull/")))]
                                          :else nil)]
                        (when-not (and scope key amount (pos? amount) (not (str/blank? by))) (usage))
                        (prn (gate-budget-grant! scope key amount by)))
  ;; BOXP-883: Owner entries of the Waiting lane (spec R7).
  "wait-list" (do (when (seq (rest *command-line-args*)) (usage))
                  (prn (into {} (filter (comp wait-record? val)) (with-recheck-lock read-rechecks))))
  "wait-audit" (do (when (seq (rest *command-line-args*)) (usage)) (prn (wait-audit)))
  "wait-reserve" (let [args (vec (rest *command-line-args*)) ticket (first args)
                       flags (set (take-nth 2 (rest args)))
                       opts {:until (arg-value args "--until") :for (arg-value args "--for")
                             :deadline (arg-value args "--deadline")
                             :assignee (arg-value args "--assignee") :by (arg-value args "--by")}]
                   (when-not (and (re-matches #"BOXP-\d+" (or ticket "")) (odd? (count args))
                                  (every? #{"--until" "--for" "--deadline" "--assignee" "--by"} flags)
                                  (= (count flags) (quot (count args) 2))
                                  (or (:until opts) (:for opts))
                                  (every? #(not (str/blank? %)) [(:assignee opts) (:by opts)])) (usage))
                   (try (prn (wait-reserve! ticket opts))
                        (catch clojure.lang.ExceptionInfo e
                          (if (= :wait-refused (:type (ex-data e))) (fail (.getMessage e)) (throw e)))))
  "wait-cancel" (let [args (vec (rest *command-line-args*)) ticket (first args)
                      by (arg-value args "--by") to (or (arg-value args "--to") "blocked")]
                  (when-not (and (re-matches #"BOXP-\d+" (or ticket "")) (contains? #{3 5} (count args))
                                 (every? #{"--by" "--to"} (take-nth 2 (rest args)))
                                 (not (str/blank? by)) (contains? #{"blocked" "ready"} to)) (usage))
                  (try (prn (wait-cancel! ticket by to))
                       (catch clojure.lang.ExceptionInfo e
                         (if (= :wait-refused (:type (ex-data e))) (fail (.getMessage e)) (throw e)))))
  ;; BOXP-883 S4: legacy reservations of Blocked tickets to Waiting (dry-run unless --apply).
  "waiting-migrate" (let [args (vec (rest *command-line-args*))
                          tickets (not-empty (set (keep-indexed (fn [i a] (when (= "--ticket" (get args (dec i))) a)) args)))
                          limit (some-> (arg-value args "--limit") parse-long)
                          known (fn [i a] (or (#{"--apply" "--revert"} a)
                                              (and (#{"--ticket" "--limit"} a) (< (inc i) (count args)))
                                              (#{"--ticket" "--limit"} (get args (dec i)))))]
                      (when-not (and (every? true? (map-indexed (fn [i a] (boolean (known i a))) args))
                                     (every? #(re-matches #"BOXP-\d+" %) (or tickets []))
                                     (or (nil? (arg-value args "--limit")) (and limit (pos? limit)))
                                     (not (and limit (some #{"--revert"} args)))) (usage))
                      (try (prn (waiting-migrate! {:apply? (boolean (some #{"--apply"} args)) :revert? (boolean (some #{"--revert"} args))
                                                   :tickets tickets :limit limit}))
                           (catch clojure.lang.ExceptionInfo e
                             (if (= :wait-refused (:type (ex-data e))) (fail (.getMessage e)) (throw e)))))
  ;; BOXP-1370: tickets without a card, read-only.
  "card-audit" (do (when (seq (rest *command-line-args*)) (usage)) (prn (card-audit)))
  "recheck-list" (do (when (seq (rest *command-line-args*)) (usage)) (prn (with-recheck-lock read-rechecks)))
  "recheck-audit" (do (when (seq (rest *command-line-args*)) (usage)) (prn (recheck-audit)))
  "recheck-reserve" (let [args (vec (rest *command-line-args*)) ticket (first args)
                            at (arg-value args "--at") assignee (arg-value args "--assignee") by (arg-value args "--by")]
                        (when-not (and (= 7 (count args)) (re-matches #"BOXP-\d+" (or ticket ""))
                                       (every? #(not (str/blank? %)) [at assignee by])
                                       (= #{"--at" "--assignee" "--by"} (set (take-nth 2 (rest args))))) (usage))
                        (prn (recheck-reserve! ticket at assignee by)))
  "recheck-cancel" (let [[ticket flag by :as args] (vec (rest *command-line-args*))]
                       (when-not (and (= 3 (count args)) (re-matches #"BOXP-\d+" (or ticket "")) (= flag "--by") (not (str/blank? by))) (usage))
                       (prn (recheck-cancel! ticket by)))
  ;; BOXP-708: Owner entry to re-observe a held route now. Skips the backoff,
  ;; the attempt budget and the reset margin; still needs a hold, a 60s gap and
  ;; no probe in flight. Never starts a run.
  "quota-reprobe" (let [[route & more] (rest *command-line-args*)]
                    (when-not (and (claude-assignee? route) (empty? more)) (usage))
                    (let [status (provider-quota-status route)
                          out (when status (quota-reprobe! route status true))]
                      (println (str "quota-reprobe route=" route
                                    " before=" (some-> status :decision name)
                                    " decision=" (some-> out :decision name)
                                    " reason=" (some-> out :reason name)
                                    (when (:result out) (str " result=" (:result out) " attempt=" (:attempts out)))
                                    (when (:after out) (str " after=" (name (:after out))))
                                    (when-not out " (quota state unreadable)")))
                      (System/exit (if (:result out) 0 1))))
  ;; BOXP-1547: what waits at the update gate, and the way in for an urgent update
  ;; (vault spec Projects/codex-workspace-restart/spec.md R13). Opening only leaves a
  ;; request; the loop opens the gate at its next look.
  "rollout-gate-status" (do (when (seq (rest *command-line-args*)) (usage)) (prn (rollout-gate-status)))
  "rollout-gate-open" (let [args (vec (rest *command-line-args*)) by (arg-value args "--by") reason (arg-value args "--reason")]
                        (when-not (and (= 4 (count args)) (= #{"--by" "--reason"} (set (take-nth 2 args)))
                                       (every? #(not (str/blank? %)) [by reason])) (usage))
                        (prn (rollout-gate-request-open! by reason)))
  "test" (run-tests!)
  (usage)))
