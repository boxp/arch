#!/usr/bin/env bb
(ns vault-writer-test
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing run-tests]]))

(def root (-> (io/file *file*) .getParentFile .getParentFile .getParent))
(load-file (str root "/docker/codex-workspace/task-board/autonomy_control.bb"))
;; The libraries are .bb scripts loaded explicitly, not classpath libraries.
(in-ns 'vault-writer-test)
(alias 'control 'autonomy-control)
(alias 'writer 'vault-writer)

(def runner-script (str root "/docker/codex-workspace/task-board/task_board_runner.bb"))
(def helper-script (str root "/docker/hermes-agent/skills/obsidian-task-board/bin/task-board.bb"))
(def worker-script (str root "/tests/codex-workspace/fixtures/autonomy/vault-writer-worker.bb"))

(def tickets ["BOXP-901" "BOXP-902" "BOXP-903" "BOXP-904"])

(defn card [ticket lane]
  (str "- [ ] [[Tickets/" ticket "|" ticket ": Synthetic " ticket "]] #ticket status::"
       (writer/lane->status lane) " priority::medium assignee::boxp"))

(defn ticket-content [ticket]
  (str "---\nid: " ticket "\ntype: task\nstatus: ready\npriority: medium\nassignee: boxp\n"
       "control_revision: 3\ntags:\n  - ticket\n---\n\n# " ticket ": Synthetic " ticket
       "\n\n## Summary\n\nSynthetic fixture.\n\n## Notes\n\n- seed\n"))

(defn board-content []
  (str "---\n\nkanban-plugin: board\n\n---\n\n## Backlog\n\n## Ready\n\n"
       (str/join "\n" (map #(card % "Ready") tickets))
       "\n\n\n## In Progress\n\n## Blocked\n\n## Done\n\n\n"))

(defn new-vault []
  (let [dir (fs/create-temp-dir {:prefix "vault-writer-"})
        vault (fs/path dir "vault")]
    (fs/create-dirs (fs/path vault "Boards"))
    (fs/create-dirs (fs/path vault "Tickets"))
    (spit (str (fs/path vault "Boards" "Task Board.md")) (board-content))
    (doseq [ticket tickets]
      (spit (str (fs/path vault "Tickets" (str ticket ".md"))) (ticket-content ticket)))
    {:vault (str vault)
     :state-dir (str (fs/path dir "state"))
     :store-dir (str (fs/path dir "control"))}))

(defn new-writer
  ([env] (new-writer env {}))
  ([env opts]
   (writer/open-writer (merge {:vault (:vault env)
                               :state-dir (:state-dir env)
                               :generation 1
                               :verify-generation #(= 1 %)
                               :now (constantly (java.time.Instant/parse "2026-10-01T12:00:00Z"))}
                              opts))))

(defn board [env] (slurp (str (fs/path (:vault env) "Boards" "Task Board.md"))))
(defn ticket-file [env ticket] (str (fs/path (:vault env) "Tickets" (str ticket ".md"))))
(defn ticket [env id] (slurp (ticket-file env id)))
(defn journal [env]
  (let [path (fs/path (:state-dir env) writer/journal-file-name)]
    (if (fs/exists? path) (slurp (str path)) "")))

(defn lane-of [env id]
  (loop [lines (str/split-lines (board env)) lane nil]
    (when-let [line (first lines)]
      (cond
        (str/starts-with? line "## ") (recur (rest lines) (subs line 3))
        (str/includes? line (str "[[Tickets/" id "|")) lane
        :else (recur (rest lines) lane)))))

(defn occurrences [text needle]
  (count (re-seq (re-pattern (java.util.regex.Pattern/quote needle)) text)))

(defn vault-snapshot
  "Every file under the vault with its content, to prove nothing was written."
  [env]
  (into (sorted-map)
        (map (fn [path] [(str (fs/relativize (:vault env) path)) (slurp (str path))])
             (filter fs/regular-file? (fs/glob (:vault env) "**")))))

(defn category [result] (get-in result [:diagnostic :category]))
(defn ok? [result] (true? (:ok? result)))
(defn rejected? [expected result]
  (and (false? (:ok? result))
       (= expected (category result))
       (= #{:ok? :diagnostic} (set (keys result)))))

(defn pending [w] (:pending (writer/pending-transitions w)))

(defn crash-at
  "A writer whose transition dies at step, leaving files as a killed process would."
  [env step]
  (new-writer env {:failpoint #(when (= step %) (throw (Error. "simulated kill")))}))

(defn crashed-transition! [env step request]
  (try
    (writer/transition! (crash-at env step) request)
    (catch Error _ :killed)))

(def to-backlog {:ticket "BOXP-904" :from-lane "Ready" :to-lane "Backlog"
                :frontmatter {"assignee" "boxp"} :note "- moved to backlog"
                :expected-revision 3})

(deftest atomic-write-replaces-content-without-leftovers
  (let [dir (fs/create-temp-dir {:prefix "vault-writer-atomic-"})
        path (fs/path dir "file.md")]
    (spit (str path) "old\n")
    (fs/set-posix-file-permissions path "rw-r-----")
    (writer/atomic-write! path "new ✓\n")
    (is (= "new ✓\n" (slurp (str path))))
    (is (= "rw-r-----" (fs/posix->str (fs/posix-file-permissions path))))
    (is (= ["file.md"] (map fs/file-name (fs/list-dir dir))) "no temp file is left behind")))

(deftest vault-lock-serializes-threads-and-is-reentrant
  (let [env (new-vault)
        counter (fs/path (:state-dir env) "counter")
        bump #(writer/with-vault-lock
                (:state-dir env)
                (fn []
                  (let [n (if (fs/exists? counter) (parse-long (slurp (str counter))) 0)]
                    (Thread/sleep 1)
                    (spit (str counter) (str (inc n))))))]
    (run! deref (mapv (fn [_] (future (dotimes [_ 10] (bump)))) (range 6)))
    (is (= "60" (slurp (str counter))))
    (is (= :inner (writer/with-vault-lock
                    (:state-dir env)
                    #(writer/with-vault-lock (:state-dir env) (fn [] :inner)))))))

(deftest transition-moves-card-and-projects-ticket
  (let [env (new-vault)
        w (new-writer env)
        result (writer/transition! w to-backlog)]
    (is (ok? result))
    (is (string? (:transition-id result)))
    (is (= "Backlog" (lane-of env "BOXP-904")))
    (is (str/includes? (board env) "## Backlog\n\n- [ ] [[Tickets/BOXP-904|"))
    (is (str/includes? (board env) "status::backlog priority::medium"))
    (is (str/ends-with? (board env) "## Done\n\n\n") "untouched trailing lines are preserved")
    (is (= (str/replace (board-content) (str (card "BOXP-904" "Ready") "\n") "")
           (str/replace (board env) (str (card "BOXP-904" "Backlog") "\n") ""))
        "every other Board line is byte-identical")
    (is (str/includes? (ticket env "BOXP-904") "\nstatus: backlog\n"))
    (is (str/ends-with? (ticket env "BOXP-904") "- seed\n- moved to backlog\n"))
    (is (= [] (pending w)))
    (is (= 2 (count (str/split-lines (journal env)))) "prepared and committed records")
    (testing "Done marks the card closed"
      (is (ok? (writer/transition! w {:ticket "BOXP-904" :from-lane "Backlog" :to-lane "Done"})))
      (is (str/includes? (board env) "- [x] [[Tickets/BOXP-904|"))
      (is (str/includes? (board env) "status::done priority::medium assignee::boxp done::2026-10-01")))))

(deftest notes-are-appended-inside-the-notes-section
  (let [env (new-vault)
        w (new-writer env)
        head "---\nid: BOXP-904\nstatus: ready\n---\n\n# BOXP-904: Synthetic\n"
        append! (fn [content]
                  (spit (ticket-file env "BOXP-904") content)
                  (is (ok? (writer/update-ticket! w {:ticket "BOXP-904" :note "- added"})))
                  (is (ok? (writer/update-ticket! w {:ticket "BOXP-904" :note "- added"}))
                      "the same line is appended once")
                  (ticket env "BOXP-904"))]
    (is (= (str head "\n## Notes\n\n- seed\n- added\n\n## Later\n\ntext\n")
           (append! (str head "\n## Notes\n\n- seed\n\n## Later\n\ntext\n"))))
    (is (= (str head "\n## Notes\n\n- added\n\n## Later\n")
           (append! (str head "\n## Notes\n\n## Later\n"))))
    (is (= (str head "\n## Notes\n\n- added\n") (append! (str head "\n## Notes\n"))))
    (is (= (str head "\n## Notes\n\n- added\n") (append! (str head "\n## Notes"))))
    (is (= (str head "\n## Notes\n\n- added\n") (append! head)))
    (testing "frontmatter updates replace existing keys and add new ones inside the block"
      (is (ok? (writer/update-ticket! w {:ticket "BOXP-904"
                                         :frontmatter {"status" "backlog" "execution_intent" "pause"}})))
      (is (str/starts-with? (ticket env "BOXP-904")
                            "---\nid: BOXP-904\nstatus: backlog\nexecution_intent: pause\n---\n")))
    (testing "a ticket without frontmatter is not rewritten"
      (spit (ticket-file env "BOXP-904") "# BOXP-904: Synthetic\n")
      (is (rejected? :invalid-vault-state
                     (writer/update-ticket! w {:ticket "BOXP-904" :frontmatter {"status" "x"}})))
      (is (= "# BOXP-904: Synthetic\n" (ticket env "BOXP-904"))))))

(deftest stale-expectations-and-bad-requests-write-nothing
  (let [env (new-vault)
        w (new-writer env)
        before (vault-snapshot env)]
    (is (rejected? :conflict (writer/transition! w (assoc to-backlog :from-lane "Blocked"))))
    (is (rejected? :conflict (writer/transition! w (assoc to-backlog :expected-revision 2))))
    (is (rejected? :conflict (writer/update-ticket! w {:ticket "BOXP-904" :note "- stale"
                                                       :expected-revision 4})))
    (doseq [request [(assoc to-backlog :ticket "../BOXP-904")
                     (assoc to-backlog :ticket "boxp-904")
                     (assoc to-backlog :to-lane "Ready")
                     (assoc to-backlog :to-lane "Archive")
                     (assoc to-backlog :note "- two\n- lines")
                     (assoc to-backlog :frontmatter {"status" "done"})
                     (assoc to-backlog :frontmatter {"bad key" "x"})
                     (assoc to-backlog :frontmatter {"assignee" "boxp\nstatus: done"})
                     (assoc to-backlog :expected-revision "3")
                     (assoc to-backlog :guard :not-a-fn)]]
      (is (rejected? :invalid-request (writer/transition! w request))))
    (is (rejected? :invalid-request (writer/update-ticket! w {:ticket "BOXP-904"})))
    (is (= before (vault-snapshot env)))
    (is (= "" (journal env)))))

(deftest waiting-lane-is-a-source-only-lane
  ;; BOXP-883: a Waiting card must have exactly one wait record (W0), which only
  ;; the runner's wait-reserve writes. The writer moves a card out of Waiting
  ;; (an Owner or helper taking it back) but never into it.
  (let [env (new-vault)
        board-file (str (fs/path (:vault env) "Boards" "Task Board.md"))]
    (spit board-file
          (-> (board env)
              (str/replace (str (card "BOXP-904" "Ready") "\n") "")
              (str/replace "## Blocked\n" (str "## Waiting\n\n" (str/replace (card "BOXP-904" "Ready") "status::ready" "status::waiting wait::2026-12-02T00:05Z") "\n\n## Blocked\n"))))
    (let [w (new-writer env)]
      (testing "into Waiting is refused and writes nothing"
        (let [before (vault-snapshot env)]
          (is (rejected? :invalid-request
                         (writer/transition! w {:ticket "BOXP-903" :from-lane "Ready" :to-lane "Waiting"})))
          (is (= before (vault-snapshot env)))))
      (testing "out of Waiting moves the card and projects the status"
        (is (ok? (writer/transition! w {:ticket "BOXP-904" :from-lane "Waiting" :to-lane "Ready"})))
        (is (= "Ready" (lane-of env "BOXP-904")))
        (is (str/includes? (board env) "status::ready"))
        (is (not (str/includes? (board env) "wait::")) "the wait summary leaves with the card")
        (is (str/includes? (ticket env "BOXP-904") "status: ready"))))))

(deftest broken-vault-state-is-reported-not-repaired
  (let [env (new-vault)
        w (new-writer env)]
    (testing "duplicate card"
      (spit (str (fs/path (:vault env) "Boards" "Task Board.md"))
            (str/replace (board env) "## Blocked\n" (str "## Blocked\n\n" (card "BOXP-904" "Blocked") "\n")))
      (let [before (vault-snapshot env)]
        (is (rejected? :invalid-vault-state (writer/transition! w to-backlog)))
        (is (= before (vault-snapshot env)))))
    (testing "missing ticket file and missing card"
      (fs/delete (ticket-file env "BOXP-903"))
      (is (rejected? :invalid-vault-state
                     (writer/transition! w {:ticket "BOXP-903" :from-lane "Ready"
                                            :to-lane "Backlog"})))
      (is (rejected? :invalid-vault-state
                     (writer/transition! w {:ticket "BOXP-999" :from-lane "Ready"
                                            :to-lane "Backlog"})))
      (is (not (fs/exists? (ticket-file env "BOXP-903"))))
      (is (= "Ready" (lane-of env "BOXP-903"))))
    (is (= "" (journal env)))))

(deftest stale-generation-and-lost-lease-cannot-write
  (let [env (new-vault)
        before (vault-snapshot env)]
    (testing "a writer of another generation, or without a verifier, writes nothing"
      (doseq [w [(new-writer env {:generation 2})
                 (new-writer env {:verify-generation nil})
                 (new-writer env {:verify-generation (constantly "yes")})]]
        (is (rejected? :stale-generation (writer/transition! w to-backlog)))
        (is (rejected? :stale-generation (writer/update-ticket! w {:ticket "BOXP-904" :note "- x"})))
        (is (rejected? :stale-generation (writer/recover! w)))
        (is (rejected? :stale-generation (writer/write-state! w "state.edn" identity)))))
    (testing "an unreachable control original fails closed"
      (is (rejected? :unavailable
                     (writer/transition!
                      (new-writer env {:verify-generation
                                       (fn [_] (throw (Exception. "SYNTHETIC_SECRET")))})
                      to-backlog))))
    (testing "a worker whose lease was taken over cannot project its result"
      (let [lease (atom {:run-id "run-old"})
            guard #(= "run-old" (:run-id @lease))]
        (reset! lease {:run-id "run-new"})
        (is (rejected? :lease-lost
                       (writer/transition! (new-writer env) (assoc to-backlog :guard guard))))))
    (is (= before (vault-snapshot env)))
    (is (= "" (journal env)))))

(deftest generation-change-during-a-transition
  (testing "before the Board write the fenced writer writes nothing more, not even the journal"
    (let [env (new-vault)
          current (atom 1)
          w (new-writer env {:verify-generation #(= @current %)
                             :failpoint #(when (= :after-prepare %) (reset! current 2))})
          new (new-writer env {:generation 2 :verify-generation #(= @current %)})
          before (vault-snapshot env)]
      (is (rejected? :stale-generation (writer/transition! w to-backlog)))
      (is (= before (vault-snapshot env)))
      (is (= 1 (count (str/split-lines (journal env)))) "only the prepared record exists")
      (is (= [:aborted] (mapv :outcome (:outcomes (writer/recover! new)))))
      (is (= before (vault-snapshot env)))
      (is (= [] (pending new)))))
  (testing "a generation change during recovery stops the old writer mid-way"
    (let [env (new-vault)
          current (atom 1)
          checks (atom 0)
          other {:ticket "BOXP-903" :from-lane "Ready" :to-lane "Backlog" :note "- other"}]
      (is (= :killed (crashed-transition! env :after-board to-backlog)))
      (is (= :killed (crashed-transition! env :after-board other)))
      ;; recover! verifies once on entry; the generation changes right after.
      (let [old (new-writer env {:verify-generation (fn [generation]
                                                      (when (= 2 (swap! checks inc))
                                                        (reset! current 2))
                                                      (= @current generation))})
            before (vault-snapshot env)
            journal-before (journal env)]
        (is (rejected? :stale-generation (writer/recover! old)))
        (is (= before (vault-snapshot env)) "no ticket was projected by the fenced writer")
        (is (= journal-before (journal env)) "and no terminal record was appended"))
      (let [new (new-writer env {:generation 2 :verify-generation #(= @current %)})]
        (is (= [:recovered :recovered] (mapv :outcome (:outcomes (writer/recover! new)))))
        (is (str/includes? (ticket env "BOXP-904") "\nstatus: backlog\n"))
        (is (str/includes? (ticket env "BOXP-903") "\nstatus: backlog\n")))))
  (testing "after the Board write the old writer stops and the new generation recovers"
    (let [env (new-vault)
          current (atom 1)
          verify #(= @current %)
          old (new-writer env {:verify-generation verify
                               :failpoint #(when (= :after-board %) (reset! current 2))})
          new (new-writer env {:generation 2 :verify-generation verify})]
      (is (rejected? :stale-generation (writer/transition! old to-backlog)))
      (is (= "Backlog" (lane-of env "BOXP-904")))
      (is (str/includes? (ticket env "BOXP-904") "\nstatus: ready\n")
          "the fenced writer did not write the ticket")
      (is (rejected? :stale-generation (writer/recover! old)))
      (is (= [{:ticket "BOXP-904" :outcome :recovered}]
             (mapv #(dissoc % :id) (:outcomes (writer/recover! new)))))
      (is (str/includes? (ticket env "BOXP-904") "\nstatus: backlog\n")))))

(deftest recovery-after-a-kill-between-each-write
  (testing "killed after the journal entry: nothing was applied, so it is aborted"
    (let [env (new-vault)
          before (vault-snapshot env)
          w (new-writer env)]
      (is (= :killed (crashed-transition! env :after-prepare to-backlog)))
      (is (= before (vault-snapshot env)))
      (is (= 1 (count (pending w))))
      (is (rejected? :unresolved-journal (writer/transition! w to-backlog)))
      (is (rejected? :unresolved-journal
                     (writer/update-ticket! w {:ticket "BOXP-904" :note "- blocked"})))
      (is (ok? (writer/update-ticket! w {:ticket "BOXP-903" :note "- other tickets continue"})))
      (is (= [:aborted] (mapv :outcome (:outcomes (writer/recover! w)))))
      (is (= "Ready" (lane-of env "BOXP-904")))
      (is (= [] (pending w)))
      (is (ok? (writer/transition! w to-backlog)) "the transition can be decided again")))
  (testing "killed after the Board write: the ticket projection is completed"
    (let [env (new-vault)
          w (new-writer env)]
      (is (= :killed (crashed-transition! env :after-board to-backlog)))
      (is (= "Backlog" (lane-of env "BOXP-904")))
      (is (str/includes? (ticket env "BOXP-904") "\nstatus: ready\n"))
      (testing "a note appended meanwhile by another writer survives recovery"
        (spit (ticket-file env "BOXP-904") (str (ticket env "BOXP-904") "- concurrent note\n")))
      (is (= [:recovered] (mapv :outcome (:outcomes (writer/recover! w)))))
      (is (str/includes? (ticket env "BOXP-904") "\nstatus: backlog\n"))
      (is (str/ends-with? (ticket env "BOXP-904")
                          "- seed\n- concurrent note\n- moved to backlog\n"))
      (is (= [] (:outcomes (writer/recover! w))) "recovery is not repeated")))
  (testing "killed after the ticket write: recovery does not duplicate the note"
    (let [env (new-vault)
          w (new-writer env)]
      (is (= :killed (crashed-transition! env :after-ticket to-backlog)))
      (is (= 1 (count (pending w))))
      (is (= [:recovered] (mapv :outcome (:outcomes (writer/recover! w)))))
      (is (= 1 (occurrences (ticket env "BOXP-904") "- moved to backlog")))
      (is (= [] (pending w))))))

(deftest recovery-never-replays-over-a-newer-change
  (testing "the owner moved the card after the crash"
    (let [env (new-vault)
          w (new-writer env)]
      (is (= :killed (crashed-transition! env :after-board to-backlog)))
      (spit (str (fs/path (:vault env) "Boards" "Task Board.md"))
            (-> (board env)
                (str/replace (str (card "BOXP-904" "Backlog") "\n") "")
                (str/replace "## Blocked\n" (str "## Blocked\n\n" (card "BOXP-904" "Blocked") "\n"))))
      (let [before (vault-snapshot env)]
        (is (= [:superseded] (mapv :outcome (:outcomes (writer/recover! w)))))
        (is (= before (vault-snapshot env)) "the current lane wins and nothing is replayed")
        (is (= [] (pending w))))))
  (testing "the control revision projection changed after the crash"
    (let [env (new-vault)
          w (new-writer env)]
      (is (= :killed (crashed-transition! env :after-board to-backlog)))
      (spit (ticket-file env "BOXP-904")
            (str/replace (ticket env "BOXP-904") "control_revision: 3" "control_revision: 4"))
      (let [before (vault-snapshot env)]
        (is (= [:superseded] (mapv :outcome (:outcomes (writer/recover! w)))))
        (is (= before (vault-snapshot env))))))
  (testing "another writer updated the ticket after the crash"
    (let [reassign (assoc to-backlog :frontmatter {"assignee" "codex-sol"})]
      (doseq [[label change] [["the same frontmatter key"
                               #(str/replace % "assignee: boxp" "assignee: claude-fable")]
                              ["an unrelated part of the ticket" #(str % "- concurrent note\n")]]]
        (testing label
          (let [env (new-vault)
                w (new-writer env)]
            (is (= :killed (crashed-transition! env :after-board reassign)))
            (spit (ticket-file env "BOXP-904") (change (ticket env "BOXP-904")))
            (let [before (vault-snapshot env)]
              (is (= [:superseded] (mapv :outcome (:outcomes (writer/recover! w)))))
              (is (= before (vault-snapshot env))
                  "the journaled frontmatter is not replayed over a changed ticket")
              (is (= [] (pending w)))))))
      (testing "an untouched ticket still gets the journaled frontmatter"
        (let [env (new-vault)
              w (new-writer env)]
          (is (= :killed (crashed-transition! env :after-board reassign)))
          (is (= [:recovered] (mapv :outcome (:outcomes (writer/recover! w)))))
          (is (str/includes? (ticket env "BOXP-904") "\nassignee: codex-sol\n"))
          (is (str/includes? (ticket env "BOXP-904") "\nstatus: backlog\n"))))
      (testing "a later update made after the ticket write is kept"
        (let [env (new-vault)
              w (new-writer env)]
          (is (= :killed (crashed-transition! env :after-ticket reassign)))
          (spit (ticket-file env "BOXP-904")
                (str/replace (ticket env "BOXP-904") "assignee: codex-sol" "assignee: claude-fable"))
          (let [before (vault-snapshot env)]
            (is (= [:superseded] (mapv :outcome (:outcomes (writer/recover! w)))))
            (is (= before (vault-snapshot env))))))))
  (testing "a broken vault stays pending for a human"
    (let [env (new-vault)
          w (new-writer env)]
      (is (= :killed (crashed-transition! env :after-board to-backlog)))
      (spit (str (fs/path (:vault env) "Boards" "Task Board.md"))
            (str/replace (board env) "## Blocked\n" (str "## Blocked\n\n" (card "BOXP-904" "Blocked") "\n")))
      (let [before (vault-snapshot env)]
        (is (= [:unresolved] (mapv :outcome (:outcomes (writer/recover! w)))))
        (is (= before (vault-snapshot env)))
        (is (= 1 (count (pending w))))))))

(deftest journal-damage-handling
  (let [journal-path #(str (fs/path (:state-dir %) writer/journal-file-name))]
    (testing "an interrupted append is dropped and truncated before the next record"
      (let [env (new-vault)
            w (new-writer env)]
        (is (ok? (writer/transition! w {:ticket "BOXP-902" :from-lane "Ready" :to-lane "Backlog"})))
        (spit (journal-path env) "0123abcd {:id \"torn\" :phase :prep" :append true)
        (is (= [] (pending w)))
        (is (ok? (writer/transition! w to-backlog)))
        (is (not (str/includes? (journal env) "torn")))
        (is (= 4 (count (str/split-lines (journal env)))))
        (is (= [] (pending w)))))
    (testing "damage before the tail, or an unknown version, stops every write"
      (doseq [damage [#(str "garbage line\n" %)
                      #(str/replace % ":journal-version 1" ":journal-version 2")]]
        (let [env (new-vault)
              w (new-writer env)]
          (is (ok? (writer/transition! w {:ticket "BOXP-902" :from-lane "Ready" :to-lane "Backlog"})))
          (spit (journal-path env) (damage (journal env)))
          (let [before (vault-snapshot env)
                damaged (journal env)]
            (is (rejected? :journal-corrupt (writer/transition! w to-backlog)))
            (is (rejected? :journal-corrupt (writer/update-ticket! w {:ticket "BOXP-904" :note "- x"})))
            (is (rejected? :journal-corrupt (writer/recover! w)))
            (is (rejected? :journal-corrupt (writer/pending-transitions w)))
            (is (= before (vault-snapshot env)))
            (is (= damaged (journal env)))))))))

(deftest state-swaps-are-serializable
  (let [env (new-vault)
        w (new-writer env)
        path (fs/path (:state-dir env) "state.edn")]
    (run! deref (mapv (fn [_] (future (dotimes [_ 10]
                                        (writer/write-state! w "state.edn"
                                                             #(update (or % {}) :n (fnil inc 0))))))
                      (range 6)))
    (is (= {:n 60} (read-string (slurp (str path)))))
    (testing "only plain file names inside the state dir are writable"
      (let [before (vault-snapshot env)
            journal-before (journal env)]
        (doseq [file-name ["../vault/Tickets/BOXP-904.md" "sub/state.edn"
                           (ticket-file env "BOXP-904") "" ".hidden"
                           writer/journal-file-name writer/lock-file-name nil]]
          (is (rejected? :invalid-request (writer/write-state! w file-name (constantly {:n 0})))))
        (is (= before (vault-snapshot env)))
        (is (= journal-before (journal env)))
        (is (= {:n 60} (read-string (slurp (str path)))))))))

;; --- separate processes ------------------------------------------------------

(defn control-store! [env]
  (let [store (control/init-store!
               (control/open-store
                {:dir (:store-dir env)
                 :principals {"synthetic-owner-credential" {:subject "synthetic-owner-subject"
                                                            :role :owner}
                              "synthetic-runner-credential" {:subject "synthetic-runner-subject"
                                                             :role :runner}}}))]
    (assert (ok? (control/request! store "synthetic-owner-credential"
                                   {:op :issue-writer-generation :expected-generation 0})))
    store))

(defn worker [env & args]
  (p/process {:out :string :err :string}
             (str/join " " (map #(str "'" % "'")
                                (concat ["bb" worker-script (first args) (:vault env)
                                         (:state-dir env) (:store-dir env)]
                                        (rest args))))))

(defn shell-loop
  "Run command n times in one child shell with the shared lock opted in."
  [env n command]
  (p/process {:out :string :err :string
              :extra-env {"TASK_BOARD_VAULT_WRITER_LOCK_DIR" (:state-dir env)
                          "CODEX_TASK_BOARD_VAULT" (:vault env)
                          "CODEX_TASK_BOARD_ROOT" (str (fs/path (:state-dir env) "runner-root"))}}
             "bash" "-c" (str "set -e; for i in $(seq 1 " n "); do " command "; done")))

(deftest concurrent-processes-and-helper-lose-no-update
  (let [env (new-vault)
        _ (control-store! env)
        n 15
        procs [(worker env "notes" "alpha" "BOXP-901" n)
               (worker env "notes" "beta" "BOXP-901" n)
               (worker env "moves" "gamma" "BOXP-902" n)
               (worker env "moves" "delta" "BOXP-903" n)
               (shell-loop env n (str "bb '" helper-script "' append-note BOXP-901 --vault '"
                                      (:vault env) "' --source helper --note \"helper-note-$i\" >/dev/null"))
               ;; The helper moves a card while the runner's sync projects statuses.
               (shell-loop env n (str "if (( i % 2 )); then lane=Backlog; else lane=Ready; fi; "
                                      "bb '" helper-script "' update BOXP-904 --vault '" (:vault env)
                                      "' --lane \"$lane\" --priority high >/dev/null"))
               (shell-loop env n (str "bb '" runner-script "' sync >/dev/null"))]
        results (mapv deref procs)]
    (doseq [result results]
      (is (zero? (:exit result)) (:err result)))
    (let [shared (ticket env "BOXP-901")]
      (doseq [i (range 1 (inc n))]
        (is (= 1 (occurrences shared (str "- note alpha " i "\n"))))
        (is (= 1 (occurrences shared (str "- note beta " i "\n"))))
        (is (= 1 (occurrences shared (str "helper-note-" i "\n")))))
      (is (str/includes? shared (str "\nalpha_counter: " n "\n")))
      (is (str/includes? shared (str "\nbeta_counter: " n "\n")))
      (is (str/includes? shared "- seed\n")))
    (doseq [[id name] [["BOXP-902" "gamma"] ["BOXP-903" "delta"]]]
      (is (= "In Progress" (lane-of env id)))
      (is (str/includes? (ticket env id) "\nstatus: in-progress\n"))
      (doseq [i (range 1 (inc n))]
        (is (= 1 (occurrences (ticket env id) (str "- move " name " " i "\n"))))))
    (is (str/includes? (ticket env "BOXP-904") "\npriority: high\n"))
    (is (= "Backlog" (lane-of env "BOXP-904")))
    (is (str/includes? (ticket env "BOXP-904") "\nstatus: backlog\n")
        "the ticket status follows the final lane")
    (doseq [id tickets]
      (is (= 1 (occurrences (board env) (str "[[Tickets/" id "|"))) "exactly one card per ticket"))
    (is (= [] (pending (new-writer env))))
    (is (= (* 2 2 n) (count (str/split-lines (journal env)))))))

(deftest killed-process-is-recovered-by-the-next-writer
  (doseq [[step lane-after-kill] [["after-prepare" "Ready"]
                                  ["after-board" "Backlog"]
                                  ["after-ticket" "Backlog"]]]
    (let [env (new-vault)
          _ (control-store! env)
          result @(worker env "crash" "omega" "BOXP-904" 1 step)
          w (new-writer env)]
      (is (= 137 (:exit result)) step)
      (is (= lane-after-kill (lane-of env "BOXP-904")))
      (is (= 1 (count (pending w))) "the dead process released the lock and left one entry")
      (is (= [(if (= "Ready" lane-after-kill) :aborted :recovered)]
             (mapv :outcome (:outcomes (writer/recover! w)))))
      (when (= "Backlog" lane-after-kill)
        (is (str/includes? (ticket env "BOXP-904") "\nstatus: backlog\n"))
        (is (= 1 (occurrences (ticket env "BOXP-904") "- crash omega\n"))))
      (is (= [] (pending w))))))

(deftest old-generation-process-cannot-write
  (let [env (new-vault)
        store (control-store! env)
        before (vault-snapshot env)]
    (is (ok? (control/request! store "synthetic-owner-credential"
                               {:op :issue-writer-generation :expected-generation 1})))
    (let [result @(worker env "crash" "old" "BOXP-904" 1)]
      (is (= 1 (:exit result)))
      (is (str/includes? (:err result) ":stale-generation")))
    (testing "an unavailable control original also stops the writer"
      (fs/delete-tree (:store-dir env))
      (is (= 1 (:exit @(worker env "crash" "old" "BOXP-904" 1)))))
    (is (= before (vault-snapshot env)))
    (is (= "" (journal env)))))

;; --- helper dry-run ----------------------------------------------------------

(defn helper [env & args]
  @(p/process {:out :string :err :string}
              (str/join " " (map #(str "'" % "'")
                                 (concat ["bb" helper-script] args ["--vault" (:vault env)])))))

(def control-fixture
  (read-string (slurp (str root "/tests/codex-workspace/fixtures/autonomy/control.edn"))))

(defn helper-request
  "The request a helper dry-run previews, exactly as it would be submitted."
  [env & args]
  (let [result (apply helper env (concat args ["--dry-run"]))]
    (assert (zero? (:exit result)) (:err result))
    (read-string (:out result))))

(deftest helper-control-preview-is-accepted-by-the-control-store
  (let [env (new-vault)
        owner "synthetic-owner-credential"
        runner "synthetic-runner-credential"
        store (control/init-store!
               (control/open-store
                {:dir (:store-dir env)
                 :principals {owner {:subject "synthetic-owner-subject" :role :owner}
                              runner {:subject "synthetic-runner-subject" :role :runner}}
                 :allowed-repos ["boxp/arch"]
                 :allowed-paths ["docs/project_docs/BOXP-203/"]
                 :now (constantly "2026-09-30T10:00:00Z")}))
        credential {"owner" owner "runner" runner}
        other {"owner" runner "runner" owner}
        submit (fn [expected-revision & args]
                 (let [{:keys [request requires-actor]}
                       (apply helper-request env "control-intent" "BOXP-901"
                              "--expected-revision" (str expected-revision) args)]
                   (is (rejected? :forbidden
                                  (control/request! store (other requires-actor) request))
                       "the other role cannot send the previewed request")
                   (control/request! store (credential requires-actor) request)))
        intent #(get-in (control/read-control store owner "BOXP-901") [:control :intent])]
    (is (ok? (control/request! store owner {:op :issue-writer-generation :expected-generation 0})))
    (is (ok? (control/request! store owner
                               {:op :issue-control
                                :ticket "BOXP-901"
                                :objective-id "BOXP-901-synthetic"
                                :requirements (get-in control-fixture [:objective :requirements])
                                :intent "run"
                                :agent_route "codex"
                                :scope (:scope control-fixture)
                                :budget {:max_steps 3 :max_wall_minutes 60}})))
    (testing "runner previews map to :restrict-intent with its writer generation"
      (let [result (submit 1 "--intent" "pause" "--actor" "runner" "--writer-generation" "1")]
        (is (ok? result))
        (is (= 2 (:revision result)))
        (is (= "pause" (intent)))))
    (testing "owner previews map to :update-control, including the return to run"
      (is (ok? (submit 2 "--intent" "run")))
      (is (= "run" (intent)))
      (is (ok? (submit 3 "--intent" "wait-human" "--actor" "owner")))
      (is (= "wait-human" (intent))))
    (testing "a stale preview is a CAS conflict, not an invalid request"
      (is (rejected? :conflict (submit 3 "--intent" "cancel")))
      (is (rejected? :stale-generation
                     (submit 4 "--intent" "cancel" "--actor" "runner" "--writer-generation" "2"))))
    (is (= "wait-human" (intent)))))

(deftest helper-dry-run-does-not-create-the-shared-lock
  (let [env (new-vault)
        before (vault-snapshot env)
        run (fn [& args]
              @(p/process {:out :string :err :string
                           :extra-env {"TASK_BOARD_VAULT_WRITER_LOCK_DIR" (:state-dir env)}}
                          (str/join " " (map #(str "'" % "'")
                                             (concat ["bb" helper-script] args
                                                     ["--vault" (:vault env)])))))]
    (doseq [args [["create" "--title" "Synthetic" "--lane" "Backlog" "--dry-run"]
                  ["update" "BOXP-901" "--priority" "high" "--dry-run"]
                  ["append-note" "BOXP-901" "--note" "synthetic" "--dry-run"]
                  ["request-codex" "BOXP-901" "--lane" "Ready" "--note" "synthetic" "--dry-run"]
                  ["delete" "BOXP-901" "--dry-run"]]]
      (let [result (apply run args)]
        (is (zero? (:exit result)) (str (pr-str args) (:err result)))
        (is (str/includes? (:out result) ":dry-run true"))))
    (is (= before (vault-snapshot env)))
    (is (not (fs/exists? (:state-dir env))) "no lock dir or lock file is created")
    (testing "a real write still takes the shared lock"
      (is (zero? (:exit (run "append-note" "BOXP-901" "--note" "synthetic"))))
      (is (fs/exists? (fs/path (:state-dir env) writer/lock-file-name))))))

(deftest helper-control-commands-are-dry-run-only
  (let [env (new-vault)
        before (vault-snapshot env)]
    (testing "previews name the store operation and its single allowed actor without writing"
      (doseq [[args expected]
              [[["--intent" "pause"]
                {:request {:op :update-control :ticket "BOXP-901" :expected-revision 3
                           :intent "pause"}
                 :requires-actor "owner"}]
               [["--intent" "run" "--actor" "owner"]
                {:request {:op :update-control :ticket "BOXP-901" :expected-revision 3
                           :intent "run"}
                 :requires-actor "owner"}]
               [["--intent" "cancel" "--actor" "runner" "--writer-generation" "7"]
                {:request {:op :restrict-intent :ticket "BOXP-901" :expected-revision 3
                           :writer-generation 7 :intent "cancel"}
                 :requires-actor "runner"}]]]
        (let [result (apply helper-request env "control-intent" "BOXP-901"
                            "--expected-revision" "3" args)]
          (is (= (merge expected {:action "control-intent" :id "BOXP-901" :dry-run true
                                  :lane "Ready" :projection {"control_revision" "3"}
                                  :writes []})
                 result)))))
    (testing "--json names the same operation"
      (let [result (helper env "control-intent" "BOXP-901" "--intent" "pause"
                           "--expected-revision" "3" "--dry-run" "--json")]
        (is (zero? (:exit result)) (:err result))
        (is (str/includes? (:out result) "\"op\":\"update-control\""))))
    (testing "without --dry-run, or with invalid input, the helper refuses"
      (doseq [args [["control-intent" "BOXP-901" "--intent" "pause" "--expected-revision" "3"]
                    ["control-intent" "BOXP-901" "--intent" "resume" "--expected-revision" "3" "--dry-run"]
                    ["control-intent" "BOXP-901" "--intent" "pause" "--dry-run"]
                    ["control-intent" "BOXP-901" "--intent" "pause" "--expected-revision" "0" "--dry-run"]
                    ["control-intent" "BOXP-999" "--intent" "pause" "--expected-revision" "3" "--dry-run"]
                    ;; The runner identity can only tighten, and only with its generation.
                    ["control-intent" "BOXP-901" "--intent" "run" "--actor" "runner"
                     "--writer-generation" "1" "--expected-revision" "3" "--dry-run"]
                    ["control-intent" "BOXP-901" "--intent" "pause" "--actor" "runner"
                     "--expected-revision" "3" "--dry-run"]
                    ["control-intent" "BOXP-901" "--intent" "pause" "--actor" "runner"
                     "--writer-generation" "0" "--expected-revision" "3" "--dry-run"]
                    ["control-intent" "BOXP-901" "--intent" "pause" "--actor" "owner"
                     "--writer-generation" "1" "--expected-revision" "3" "--dry-run"]
                    ["control-intent" "BOXP-901" "--intent" "pause" "--actor" "agent"
                     "--expected-revision" "3" "--dry-run"]
                    ;; No control store operation exists for these yet.
                    ["control-decision" "BOXP-901" "--decision-id" "D1" "--option-id" "o"
                     "--expected-revision" "3" "--dry-run"]
                    ["control-retry" "BOXP-901" "--retry-op" "cancel" "--expected-revision" "3"
                     "--dry-run"]]]
        (let [result (apply helper env args)]
          (is (= 1 (:exit result)) (pr-str args))
          (is (= "" (:out result))))))
    (is (= before (vault-snapshot env)))
    (is (not (fs/exists? (:state-dir env))) "no lock, journal or state is created")))


;; BOXP-395: Review is retired as a destination, but a leftover card can still leave it.
(deftest retired-review-lane-is-only-a-source
  (let [env (new-vault)
        w (new-writer env)]
    (testing "nothing can be moved to Review"
      (is (rejected? :invalid-request
                     (writer/transition! w {:ticket "BOXP-904" :from-lane "Ready" :to-lane "Review"}))))
    (testing "a leftover Review card can be moved out"
      (spit (str (fs/path (:vault env) "Boards" "Task Board.md"))
            (-> (board env)
                (str/replace (str (card "BOXP-904" "Ready") "\n") "")
                (str/replace "## Done\n" (str "## Review\n\n" (card "BOXP-904" "Review") "\n\n## Done\n"))))
      (is (ok? (writer/transition! w {:ticket "BOXP-904" :from-lane "Review" :to-lane "Blocked"})))
      (is (= "Blocked" (lane-of env "BOXP-904"))))))
;; BOXP-849: the S1 intake suite exercises this same helper. It is run from here
;; because adding it to the workflow needs a token with the workflow scope.
(deftest s1-intake-suite-passes
  (let [{:keys [exit out err]} (p/shell {:continue true :out :string :err :string :dir root}
                                        "bb" "tests/codex-workspace/task-board-s1-intake-test.bb")]
    (is (zero? exit) (str out err))))

(let [{:keys [fail error]} (run-tests)]
  (when (pos? (+ fail error)) (System/exit 1)))
