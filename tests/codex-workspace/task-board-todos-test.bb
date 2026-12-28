#!/usr/bin/env bb
(require '[clojure.test :refer [deftest is run-tests testing]] '[clojure.string :as str] '[babashka.fs :as fs] '[babashka.process :as p])
(load-file "docker/codex-workspace/task-board/task_board_todos.bb")
(def module "docker/codex-workspace/task-board/task_board_todos.bb")
(def sample "---\ntodo_contract: v1\n---\n## Summary\nhello\n## Acceptance Criteria\ncheck\n## Plan\n- [ ] TD-01【必須】test\n  - AC: one\n> - [ ] TD-02【必須】ignored\n```\n- [ ] TD-03【必須】ignored\n```\n  - [ ] TD-04【必須】ignored\n## Notes\n- [ ] TD-05【必須】ignored\n")
(deftest parser-and-revisions
  (is (= ["TD-01"] (mapv :id (task-board-todos/parse-items sample))))
  (is (= (:rev (task-board-todos/ticket-view sample)) (:rev (task-board-todos/ticket-view (str/replace sample "[ ] TD-01" "[x] TD-01")))))
  (is (not= (:rev (task-board-todos/ticket-view sample)) (:rev (task-board-todos/ticket-view (str/replace sample "【必須】test" "【任意】test")))))
  (is (= [:invalid :invalid] (mapv :tag (task-board-todos/parse-items "## Plan\n- [ ] TD-06【必須】a\n- [ ] TD-06【必須】b\n")))))
(deftest cli
  (let [d (str (fs/create-temp-dir)) path (fs/path d "Tickets" "BOXP-1.md") run (fn [& args] @(p/process (into ["bb" module] args) {:out :string :err :string}))]
    (fs/create-dirs (fs/parent path)) (spit (str path) (str/replace sample "todo_contract: v1" "status: ready"))
    (is (zero? (:exit (run "add" "BOXP-1" "--vault" d "--required" "--text" "new" "--source" "test"))))
    (let [v (task-board-todos/ticket-view (slurp (str path))) rev (:rev v)]
      (is (= 3 (:exit (run "ack" "BOXP-1" "--vault" d "--rev" "stale"))))
      (is (zero? (:exit (run "ack" "BOXP-1" "--vault" d "--rev" rev))))
      (is (zero? (:exit (run "done" "BOXP-1" "TD-02" "--vault" d "--evidence" "verified"))))
      (is (= rev (:rev (task-board-todos/ticket-view (slurp (str path))))))
      (is (= 4 (:exit (run "skip" "BOXP-1" "TD-02" "--vault" d "--reason" "no")))))))
(deftest add-without-id-keeps-new-conditions
  (let [d (str (fs/create-temp-dir)) path (fs/path d "Tickets" "BOXP-11.md")
        run (fn [& args] @(p/process (into ["bb" module] args) {:out :string :err :string}))
        add (fn [& args] (:exit (apply run "add" "BOXP-11" "--vault" d "--source" "test" args)))
        items #(task-board-todos/parse-items (slurp (str path)))
        children-of (fn [id] (mapv str/trim (remove (fn [c] (str/includes? c "由来:")) (:children (first (filter (fn [i] (= id (:id i))) (items)))))))]
    (fs/create-dirs (fs/parent path))
    (spit (str path) "---\nstatus: ready\n---\n## Summary\nhello\n## Plan\n## Notes\n")
    (testing "a retry with the same or fewer conditions is a no-op"
      (is (zero? (add "--required" "--text" "work" "--ac" "a" "--priority" "high")))
      (let [before (slurp (str path))]
        (is (zero? (add "--required" "--text" "work" "--ac" "a" "--priority" "high")))
        (is (zero? (add "--required" "--text" " work  " "--ac" "a")))
        (is (zero? (add "--required" "--text" "work")))
        (is (= before (slurp (str path))))))
    (testing "a different AC or priority is saved and bumps the revision"
      (let [rev (:rev (task-board-todos/ticket-view (slurp (str path))))]
        (is (zero? (add "--required" "--text" "work" "--ac" "b")))
        (is (not= rev (:rev (task-board-todos/ticket-view (slurp (str path))))))
        (is (= ["- AC: a" "- 優先度: high"] (children-of "TD-01")))
        (is (= ["- AC: b"] (children-of "TD-02"))))
      (is (zero? (add "--required" "--text" "work" "--ac" "a" "--priority" "low")))
      (is (= ["- AC: a" "- 優先度: low"] (children-of "TD-03"))))
    (testing "retrying any saved variant does not add another item"
      (let [before (slurp (str path))]
        (is (zero? (add "--required" "--text" "work" "--ac" "b")))
        (is (= before (slurp (str path))))))
    (testing "an explicit ID with different content is still refused"
      (let [before (slurp (str path))]
        (is (not (zero? (add "--id" "TD-01" "--required" "--text" "work" "--ac" "z"))))
        (is (= before (slurp (str path))))))))
(deftest add-rejects-ids-the-parser-cannot-read
  (let [d (str (fs/create-temp-dir)) path (fs/path d "Tickets" "BOXP-12.md")
        body "---\nstatus: ready\n---\n## Summary\nhello\n## Plan\n## Notes\n"
        add (fn [id] @(p/process ["bb" module "add" "BOXP-12" "--vault" d "--source" "test" "--id" id "--required" "--text" "work"] {:out :string :err :string}))]
    (fs/create-dirs (fs/parent path))
    (spit (str path) body)
    (doseq [id ["TD-foo" "TD-1a" "td-01" "TD-" "X-1" "TD-01【任意】x"]]
      (testing id
        (is (= 4 (:exit (add id))))
        (is (= body (slurp (str path))))))
    (is (zero? (:exit (add "TD-7"))))
    (is (= ["TD-7"] (mapv :id (task-board-todos/parse-items (slurp (str path))))))
    (is (= :unreceived (:state (first (:items (task-board-todos/ticket-view (slurp (str path))))))))))
(deftest copies (is (= (slurp module) (slurp "docker/hermes-agent/skills/obsidian-task-board/bin/task_board_todos.bb"))))
(deftest parser-boundaries-and-position
  (let [text "## Plan\n```\n- [ ] TD-01【必須】same\n```\n- [ ] TD-01【必須】same\n- [ ] worker step\n  - child\nTD-02 を先に実施\n- TD-03 bad\n## Notes\n- [ ] TD-04【必須】no\n"
        items (task-board-todos/parse-items text)
        changed (task-board-todos/replace-item text (first items) "- [x] TD-01【必須】same")]
    (is (= ["TD-01" "TD-03"] (mapv :id items)))
    (is (= [:required :invalid] (mapv :tag items)))
    (is (empty? (:children (first items))))
    (is (str/includes? changed "```\n- [ ] TD-01【必須】same\n```\n- [x] TD-01"))
    (is (empty? (task-board-todos/parse-items "## Plan\n````\n```\n- [ ] TD-99【必須】hidden\n~~~~\n````\n")))
    (is (empty? (:children (first (task-board-todos/parse-items "## Plan\n- [ ] TD-01【必須】x\n\n  - unrelated\n")))))))

(deftest mutations-and-hook-mock-path
  (let [d (str (fs/create-temp-dir)) path (fs/path d "Tickets" "BOXP-2.md") dir (fs/path d "run")
        run (fn [& args] @(p/process (into ["bb" module] args) {:out :string :err :string}))
        args ["--vault" d] read-view #(task-board-todos/ticket-view (slurp (str path)))
        hook (fn [event command] @(p/process ["bb" module "hook" "--vault" d "--ticket" "BOXP-2" "--run-dir" (str dir) "--event" event] {:in (str "{\"tool_input\":{\"command\":\"" command "\"}}") :out :string :err :string}))]
    (fs/create-dirs (fs/parent path)) (fs/create-dirs dir)
    (spit (str path) (str/replace sample "todo_contract: v1" "status: ready"))
    (let [rev (:rev (read-view))]
      (is (zero? (:exit (apply run "ack" "BOXP-2" (concat args ["--rev" rev])))))
      (is (= :legacy (:mode (read-view)))))
    (is (zero? (:exit (apply run "add" "BOXP-2" (concat args ["--id" "TD-10" "--required" "--text" "work" "--ac" "x" "--priority" "high" "--source" "test"])))))
    (let [before (slurp (str path)) rev (:rev (read-view))]
      (is (str/includes? before "unreceived=2"))
      (is (zero? (:exit (apply run "add" "BOXP-2" (concat args ["--id" "TD-10" "--required" "--text" "work" "--ac" "x" "--priority" "high" "--source" "test"])))))
      (is (= before (slurp (str path))))
      (is (zero? (:exit (apply run "add" "BOXP-2" (concat args ["--required" "--text" "work" "--source" "test"])))))
      (is (= before (slurp (str path))))
      (spit (str (fs/path dir "todo-start.edn")) (pr-str {:rev "old"}))
      (is (str/includes? (:out (hook "pre" "gh pr merge 12")) "deny"))
      (is (= "" (:out (hook "pre" "echo gh pr merge 12"))))
      (is (str/includes? (:out (hook "pre" "cd /tmp\\ngh pr merge 12")) "deny"))
      (is (str/includes? (:out (hook "pre" "GH_TOKEN=x timeout 60 gh pr merge 12")) "deny"))
      (is (str/includes? (:out (hook "pre" "gh api -X PUT repos/o/r/pulls/1/merge")) "deny"))
      (is (= "" (:out (hook "pre" "git push origin feature-mainline"))))
      (is (not (str/blank? (:out (hook "stop" "")))))
      (is (not (str/blank? (:out (hook "stop" "")))))
      (is (= "" (:out (hook "stop" ""))))
      (let [stale (apply run "ack" "BOXP-2" (concat args ["--rev" "stale"]))]
        (is (= 3 (:exit stale)))
        (is (str/includes? (:err stale) "changes:")))
      (is (zero? (:exit (apply run "ack" "BOXP-2" (concat args ["--rev" rev])))))
      (is (= "" (:out (hook "pre" "gh pr merge 12"))))
      (doseq [_ (range 2)] (is (zero? (:exit (apply run "done" "BOXP-2" "TD-10" (concat args ["--evidence" "proof"]))))) )
      (is (= 1 (count (re-seq #"証拠: proof" (slurp (str path))))))
      (is (= 4 (:exit (apply run "skip" "BOXP-2" "TD-10" (concat args ["--reason" "no"])))))
      (is (= rev (:rev (read-view)))))))
(deftest gate-changes-mock-path
  (let [base "---\ntodo_contract: v1\n---\n## Summary\nbody\n## Plan\n- [ ] TD-01【必須】work\n"
        original (task-board-todos/ticket-view base)
        ack-items (str/join "," (map (fn [[id hash]] (str id ":" (subs hash 0 8))) (sort-by key (:hashes original))))
        received (task-board-todos/set-fm base "todo_ack_items" ack-items)
        decision (fn [text result] (task-board-todos/gate-decision {:view (task-board-todos/ticket-view text) :start-rev (:rev original) :result result}))]
    (is (not (:hold? (decision received "blocked"))))
    (is (:hold? (decision (str/replace received "work" "changed") "blocked")))
    (is (not (:hold? (decision received "waiting"))))
    (is (:hold? (decision (str/replace received "work" "changed") "waiting")))
    (is (:hold? (decision (str/replace received "work" "changed") "done")))
    (is (:hold? (decision (str/replace received "【必須】" "【取消】") "done")))
    (is (not (:hold? (decision (str/replace received "【必須】" "【任意】") "done"))))
    (let [no-item (task-board-todos/ticket-view (str/replace base "- [ ] TD-01【必須】work\n" ""))
          ack-body (str "_BODY:" (subs (get-in no-item [:hashes "_BODY"]) 0 8))
          never-acked (-> base (task-board-todos/set-fm "todo_ack_items" ack-body) (str/replace "【必須】" "【取消】"))]
      (is (not (:hold? (decision never-acked "done")))))
    (is (not (:hold? (decision (str/replace received "work" "changed") "continue"))))))

(deftest optional-skip-is-idempotent-mock-path
  (let [d (str (fs/create-temp-dir)) path (fs/path d "Tickets" "BOXP-4.md")
        run (fn [& args] @(p/process (into ["bb" module] args) {:out :string :err :string}))]
    (fs/create-dirs (fs/parent path))
    (spit (str path) "---\nstatus: ready\n---\n## Summary\nbody\n## Plan\n")
    (is (zero? (:exit (run "add" "BOXP-4" "--vault" d "--optional" "--text" "defer" "--source" "test"))))
    (doseq [_ (range 2)]
      (is (zero? (:exit (run "skip" "BOXP-4" "TD-01" "--vault" d "--reason" "later")))))
    (is (= 1 (count (re-seq #"見送り: later" (slurp (str path))))))
    (is (str/includes? (slurp (str path)) "deferred=1"))))

(deftest invalid-items-cannot-be-completed
  (let [d (str (fs/create-temp-dir)) path (fs/path d "Tickets" "BOXP-4.md")
        run (fn [& args] @(p/process (into ["bb" module] args) {:out :string :err :string}))]
    (fs/create-dirs (fs/parent path))
    (spit (str path) "---\ntodo_contract: v1\n---\n## Plan\n- [ ] TD-01 no tag\n")
    (is (= 4 (:exit (run "done" "BOXP-4" "TD-01" "--vault" d "--evidence" "x"))))
    (is (= 4 (:exit (run "skip" "BOXP-4" "TD-01" "--vault" d "--reason" "x"))))
    (is (zero? (:exit (run "change" "BOXP-4" "TD-01" "--vault" d "--required" "--source" "t"))))
    (is (= :required (:tag (first (task-board-todos/parse-items (slurp (str path)))))))))
(deftest duplicate-ids-never-pass-the-done-gate
  (let [d (str (fs/create-temp-dir)) path (fs/path d "Tickets" "BOXP-12.md")
        run (fn [& args] @(p/process (into ["bb" module] args) {:out :string :err :string}))
        view #(task-board-todos/ticket-view (slurp (str path)))
        gate #(task-board-todos/gate-decision {:view (view) :result %})]
    (fs/create-dirs (fs/parent path))
    (spit (str path) (str "---\ntodo_contract: v1\n---\n## Summary\nhello\n## Plan\n"
                          "- [x] TD-01【必須】first\n  - 証拠: a\n"
                          "- [x] TD-01【必須】second\n  - 証拠: b\n"
                          "## Notes\n"))
    (is (zero? (:exit (run "ack" "BOXP-12" "--vault" d "--rev" (:rev (view))))))
    (testing "received, checked and with evidence on both lines, yet not verified"
      (is (= [:invalid :invalid] (mapv :tag (:items (view)))))
      (is (= [:received :received] (mapv :state (:items (view)))))
      (is (not (str/includes? (task-board-todos/state-summary (view)) "done=2"))))
    (testing "done is held, blocked is not since the items are already received"
      (is (:hold? (gate "done")))
      (is (= ["TD-01"] (:blocking-ids (gate "done"))))
      (is (not (:hold? (gate "blocked"))))
      ;; BOXP-883: a waiting result is a hand-off like blocked (spec 7: todos).
      (is (not (:hold? (gate "waiting")))))
    (testing "a repaired ID is judged again and can pass"
      (spit (str path) (str/replace (slurp (str path)) "TD-01【必須】second" "TD-02【必須】second"))
      (is (zero? (:exit (run "ack" "BOXP-12" "--vault" d "--rev" (:rev (view))))))
      ;; TD-01's content changed (it was invalid), so its old check and evidence are gone.
      (is (= :received (:state (first (:items (view))))))
      (is (= ["TD-01"] (:blocking-ids (gate "done"))))
      (is (zero? (:exit (run "done" "BOXP-12" "TD-01" "--vault" d "--evidence" "a"))))
      (is (= [:verified :verified] (mapv :state (:items (view)))))
      (is (not (:hold? (gate "done")))))))
(deftest hook-fail-open-mock-path
  (let [d (str (fs/create-temp-dir)) path (fs/path d "Tickets" "BOXP-3.md") dir (fs/path d "run")
        hook (fn [event input] @(p/process ["bb" module "hook" "--vault" d "--ticket" "BOXP-3" "--run-dir" (str dir) "--event" event] {:in input :out :string :err :string}))]
    (fs/create-dirs (fs/parent path)) (fs/create-dirs dir) (spit (str path) sample)
    (is (= "" (:out (hook "post" "{}"))))
    (is (= "" (:out (hook "post" "invalid json"))))
    (spit (str (fs/path dir "todo-start.edn")) (pr-str {:rev (:rev (task-board-todos/ticket-view sample))}))
    (is (= "" (:out (hook "post" "{}"))))))
(deftest legacy-opt-in-existing-mock-path
  (let [d (str (fs/create-temp-dir)) path (fs/path d "Tickets" "BOXP-5.md")
        run (fn [& args] @(p/process (into ["bb" module] args) {:out :string :err :string}))]
    (fs/create-dirs (fs/parent path))
    (spit (str path) "---\nstatus: ready\n---\n## Summary\nbody\n## Plan\n- [ ] TD-01【必須】existing\n")
    (is (= :legacy (:mode (task-board-todos/ticket-view (slurp (str path))))))
    (is (zero? (:exit (run "add" "BOXP-5" "--vault" d "--required" "--text" "existing" "--source" "test"))))
    (is (= :v1 (:mode (task-board-todos/ticket-view (slurp (str path))))))
    (is (= 1 (count (task-board-todos/parse-items (slurp (str path))))))))

(deftest bounded-hook-delta-mock-path
  (let [d (str (fs/create-temp-dir)) path (fs/path d "Tickets" "BOXP-6.md") dir (fs/path d "run")
        hook (fn [] @(p/process ["bb" module "hook" "--vault" d "--ticket" "BOXP-6" "--run-dir" (str dir) "--event" "post"] {:in "{}" :out :string :err :string}))]
    (fs/create-dirs (fs/parent path)) (fs/create-dirs dir)
    (spit (str path) (str "---\ntodo_contract: v1\n---\n## Plan\n- [ ] TD-01【必須】" (apply str (repeat 4000 "x")) "\n"))
    (spit (str (fs/path dir "todo-start.edn")) (pr-str {:rev "old"}))
    (let [first-output (:out (hook))]
      (is (str/includes? first-output "truncated"))
      ;; The delta is capped at 1950 characters; the worker commands add a fixed block.
      (is (< (count first-output) 3500)))
    (is (= "" (:out (hook))))
    (is (fs/exists? (fs/path dir "todo-delivery.edn")))))
(deftest terminal-metadata-does-not-accumulate-mock-path
  (let [d (str (fs/create-temp-dir)) path (fs/path d "Tickets" "BOXP-7.md")
        run (fn [& args] @(p/process (into ["bb" module] args) {:out :string :err :string}))]
    (fs/create-dirs (fs/parent path))
    (spit (str path) "---\ntodo_contract: v1\n---\n## Summary\nx\n## Plan\n- [ ] TD-01【必須】one\n- [ ] TD-02【任意】two\n")
    (let [rev (:rev (task-board-todos/ticket-view (slurp (str path))))]
      (is (zero? (:exit (run "ack" "BOXP-7" "--vault" d "--rev" rev))))
      (is (zero? (:exit (run "done" "BOXP-7" "TD-01" "--vault" d "--evidence" "ok"))))
      (is (zero? (:exit (run "skip" "BOXP-7" "TD-02" "--vault" d "--reason" "later"))))
      (let [before (slurp (str path))]
        (is (zero? (:exit (run "done" "BOXP-7" "TD-01" "--vault" d "--evidence" "ok"))))
        (is (zero? (:exit (run "skip" "BOXP-7" "TD-02" "--vault" d "--reason" "later"))))
        (is (= before (slurp (str path))))))))
(deftest change-and-cancel-refresh-state-mock-path
  (let [d (str (fs/create-temp-dir)) path (fs/path d "Tickets" "BOXP-8.md")
        run (fn [& args] @(p/process (into ["bb" module] args) {:out :string :err :string}))
        view #(task-board-todos/ticket-view (slurp (str path)))
        gate #(task-board-todos/gate-decision {:view (view) :start-rev "start" :result "done"})]
    (fs/create-dirs (fs/parent path))
    (spit (str path) "---\nstatus: ready\n---\n## Summary\nbody\n## Plan\n")
    (is (zero? (:exit (run "add" "BOXP-8" "--vault" d "--required" "--text" "first" "--source" "test"))))
    (is (zero? (:exit (run "ack" "BOXP-8" "--vault" d "--rev" (:rev (view))))))
    (is (zero? (:exit (run "change" "BOXP-8" "TD-01" "--vault" d "--text" "changed" "--source" "test"))))
    (is (str/includes? (slurp (str path)) "unreceived=1"))
    (is (:hold? (gate)))
    (is (zero? (:exit (run "change" "BOXP-8" "TD-01" "--vault" d "--optional" "--source" "test"))))
    (is (not (:hold? (gate))))
    (is (zero? (:exit (run "cancel" "BOXP-8" "TD-01" "--vault" d "--reason" "withdrawn" "--source" "test"))))
    (is (:hold? (gate)))
    (is (str/includes? (slurp (str path)) "deferred=1"))))
(deftest changed-completion-does-not-carry-over-mock-path
  (let [d (str (fs/create-temp-dir)) path (fs/path d "Tickets" "BOXP-10.md")
        run (fn [& args] @(p/process (into ["bb" module] args) {:out :string :err :string}))
        view #(task-board-todos/ticket-view (slurp (str path)))
        state (fn [id] (:state (some (fn [i] (when (= id (:id i)) i)) (:items (view)))))
        gate #(task-board-todos/gate-decision {:view (view) :start-rev "start" :result "done"})
        ack #(is (zero? (:exit (run "ack" "BOXP-10" "--vault" d "--rev" (:rev (view))))))
        finish (fn [] (ack) (is (zero? (:exit (run "done" "BOXP-10" "TD-01" "--vault" d "--evidence" "old-proof"))))
                 (is (= :verified (state "TD-01"))) (is (not (:hold? (gate)))))]
    (fs/create-dirs (fs/parent path))
    (spit (str path) "---\ntodo_contract: v1\n---\n## Summary\nx\n## Plan\n- [ ] TD-01【必須】first\n  - AC: keep\n- [ ] TD-02【任意】other\n")
    (testing "change command: acknowledging the new content is not doing it"
      (finish)
      (let [rev (:rev (view))]
        (is (zero? (:exit (run "change" "BOXP-10" "TD-01" "--vault" d "--text" "second" "--source" "owner"))))
        (is (not= rev (:rev (view)))))
      (is (= :unreceived (state "TD-01")))
      (is (not (str/includes? (slurp (str path)) "old-proof")))
      (is (str/includes? (slurp (str path)) "- [ ] TD-01【必須】second\n  - AC: keep"))
      (ack)
      (is (= :received (state "TD-01")))
      (is (:hold? (gate)))
      (is (zero? (:exit (run "done" "BOXP-10" "TD-01" "--vault" d "--evidence" "new-proof"))))
      (is (= :verified (state "TD-01"))))
    (testing "a change that repeats the current content keeps the completion"
      (is (zero? (:exit (run "change" "BOXP-10" "TD-01" "--vault" d "--text" "second" "--required" "--source" "owner"))))
      (is (= :verified (state "TD-01")))
      (is (str/includes? (slurp (str path)) "new-proof")))
    (testing "a hand edit in the vault cannot carry the completion through ack either"
      (spit (str path) (str/replace (slurp (str path)) "【必須】second" "【必須】third"))
      (is (= :unreceived (state "TD-01")))
      (let [rev (:rev (view))]
        (ack)
        (is (= rev (:rev (view))) "reopening must not create a new revision"))
      (is (= :received (state "TD-01")))
      (is (not (str/includes? (slurp (str path)) "new-proof")))
      (is (str/includes? (slurp (str path)) "- [ ] TD-01【必須】third\n  - AC: keep"))
      (is (:hold? (gate))))
    (testing "ack leaves untouched items and a stale deferral is dropped"
      (is (zero? (:exit (run "done" "BOXP-10" "TD-01" "--vault" d "--evidence" "third-proof"))))
      (is (zero? (:exit (run "skip" "BOXP-10" "TD-02" "--vault" d "--reason" "later"))))
      (is (= :deferred (state "TD-02")))
      (spit (str path) (str/replace (slurp (str path)) "【任意】other" "【任意】other2"))
      (ack)
      (is (= :received (state "TD-02")))
      (is (= :verified (state "TD-01")))
      (is (str/includes? (slurp (str path)) "third-proof"))
      (is (not (:hold? (gate)))))))
(deftest concurrent-stop-limit-mock-path
  (let [d (str (fs/create-temp-dir)) path (fs/path d "Tickets" "BOXP-9.md") dir (fs/path d "run")]
    (fs/create-dirs (fs/parent path)) (fs/create-dirs dir)
    (spit (str path) sample)
    (spit (str (fs/path dir "todo-start.edn")) "{:rev \"old\"}")
    (let [processes (doall (repeatedly 6 #(p/process ["bb" module "hook" "--vault" d "--ticket" "BOXP-9" "--run-dir" (str dir) "--event" "stop"] {:in "{}" :out :string :err :string})))
          outputs (mapv #(-> @% :out) processes)]
      (is (= 2 (count (remove str/blank? outputs)))))))
(deftest writes-keep-ticket-permissions-mock-path
  (let [d (str (fs/create-temp-dir)) path (fs/path d "Tickets" "BOXP-10.md")
        run (fn [& args] @(p/process (into ["bb" module] args) {:out :string :err :string}))
        mode #(fs/str->posix (fs/posix->str (fs/posix-file-permissions path)))]
    (fs/create-dirs (fs/parent path))
    (spit (str path) sample)
    (doseq [perm ["rw-r--r--" "rw-rw-r--"]]
      (fs/set-posix-file-permissions path perm)
      (let [before (mode)]
        (is (zero? (:exit (run "add" "BOXP-10" "--vault" d "--optional" "--text" (str "perm " perm) "--source" "test"))))
        (is (= (fs/posix->str before) (fs/posix->str (mode))))
        (is (str/includes? (slurp (str path)) (str "perm " perm)))))))
(deftest writes-keep-ticket-owner
  (let [d (fs/create-temp-dir) path (fs/path d "BOXP-13.md")
        me (task-board-todos/file-owner d)
        leftovers #(mapv str (fs/glob d ".todo-*" {:hidden true}))
        ;; Owner of the ticket, seen as someone else: nobody here can chown for real.
        as-other (fn [f]
                   (with-redefs [task-board-todos/file-owner
                                 (let [real task-board-todos/file-owner]
                                   (fn [p] (if (= (str p) (str path)) :other (real p))))]
                     (f)))]
    (testing "same owner: nothing to hand over, the real calls work"
      (spit (str path) "base")
      (task-board-todos/set-owner! path me)
      (is (true? (task-board-todos/write-if-unchanged path "base" "mine")))
      (is (= me (task-board-todos/file-owner path))))
    (testing "root: the temp copy is handed to the ticket's owner before the rename"
      (spit (str path) "base")
      (fs/set-posix-file-permissions path "rw-r--r--")
      (let [handed (atom nil)]
        (with-redefs [task-board-todos/set-owner! (fn [_ owner] (reset! handed owner))]
          (as-other #(task-board-todos/atomic-write path "mine")))
        (is (= :other @handed))
        (is (= "mine" (slurp (str path))))))
    (testing "not root, 0644: refuses and leaves the ticket and no temp file"
      (spit (str path) "base")
      (fs/set-posix-file-permissions path "rw-r--r--")
      (with-redefs [task-board-todos/set-owner! (fn [_ _] (throw (java.io.IOException. "not permitted")))]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"would lose write access"
                              (as-other #(task-board-todos/atomic-write path "mine"))))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"would lose write access"
                              (as-other #(task-board-todos/write-if-unchanged path "base" "mine")))))
      (is (= "base" (slurp (str path))))
      (is (empty? (leftovers))))
    (testing "not root, 0664 with the same group: the owner keeps access through the group"
      (spit (str path) "base")
      (fs/set-posix-file-permissions path "rw-rw-r--")
      (with-redefs [task-board-todos/set-owner! (fn [_ _] (throw (java.io.IOException. "not permitted")))]
        (as-other #(task-board-todos/atomic-write path "mine")))
      (is (= "mine" (slurp (str path))))
      (is (empty? (leftovers))))))
(deftest ticket-lock-spans-containers
  (let [d (str (fs/create-temp-dir)) path (fs/path d "Tickets" "BOXP-12.md")
        ;; A container of its own: same vault volume, different temp dir.
        other-tmp (str (fs/create-temp-dir))
        spawn (fn [& args] (p/process (into ["bb" (str "-Djava.io.tmpdir=" other-tmp)] args) {:out :string :err :string}))
        helper "docker/hermes-agent/skills/obsidian-task-board/bin/task-board.bb"
        waits? (fn [process] (Thread/sleep 1500) (p/alive? process))]
    (fs/create-dirs (fs/parent path))
    (spit (str path) sample)
    (testing "a TODO write in another container waits for the ticket lock"
      (let [process (atom nil)]
        (task-board-todos/with-lock path
          (fn []
            (reset! process (spawn module "add" "BOXP-12" "--vault" d "--optional" "--text" "from-other" "--source" "test"))
            (is (waits? @process))
            (is (not (str/includes? (slurp (str path)) "from-other")))))
        (is (zero? (:exit @@process)))
        (is (str/includes? (slurp (str path)) "from-other"))))
    (testing "the helper in another container waits for the same lock"
      (let [process (atom nil)]
        (task-board-todos/with-lock path
          (fn []
            (reset! process (spawn helper "append-note" "BOXP-12" "--vault" d "--source" "test" "--note" "note-other"))
            (is (waits? @process))))
        (is (zero? (:exit @@process)))
        (is (str/includes? (slurp (str path)) "note-other"))))
    (testing "a helper that only knows the local lock is still excluded"
      (let [process (atom nil)]
        (task-board-todos/with-local-lock path
          (fn []
            (reset! process (p/process ["bb" module "add" "BOXP-12" "--vault" d "--optional" "--text" "from-local" "--source" "test"] {:out :string :err :string}))
            (is (waits? @process))))
        (is (zero? (:exit @@process)))))
    (testing "the lock lives in a hidden vault directory and a helper dry-run does not create it"
      (is (fs/exists? (fs/path d ".task-board-locks" "BOXP-12.md.lock")))
      (let [fresh (str (fs/create-temp-dir)) ticket (fs/path fresh "Tickets" "BOXP-13.md")]
        (fs/create-dirs (fs/parent ticket))
        (spit (str ticket) sample)
        (spit (str (fs/create-dirs (fs/path fresh "Boards")) "/Task Board.md") "## Ready\n")
        @(p/process ["bb" helper "update" "BOXP-13" "--vault" fresh "--priority" "high" "--dry-run"] {:out :string :err :string})
        (is (not (fs/exists? (fs/path fresh ".task-board-locks"))))))))
(deftest write-outside-the-locks-is-not-overwritten
  (let [d (str (fs/create-temp-dir)) path (fs/path d "Tickets" "BOXP-14.md")]
    (fs/create-dirs (fs/parent path))
    (spit (str path) sample)
    (testing "a stale snapshot does not replace the file"
      (is (not (task-board-todos/write-if-unchanged path "stale" "overwrite")))
      (is (= sample (slurp (str path)))))
    (testing "a sync that lands during the write survives and the command retries"
      (let [original task-board-todos/write-if-unchanged calls (atom 0)]
        (with-redefs [task-board-todos/write-if-unchanged
                      (fn [p expected text]
                        (when (= 1 (swap! calls inc))
                          (spit (str p) (str (slurp (str p)) "- synced note\n")))
                        (original p expected text))]
          (with-out-str (task-board-todos/-main "add" "BOXP-14" "--vault" d "--optional" "--text" "added" "--source" "test")))
        (is (= 2 @calls))
        (is (str/includes? (slurp (str path)) "- synced note"))
        (is (str/includes? (slurp (str path)) "added"))))
    (testing "a conflict that never clears fails instead of overwriting"
      (let [before (slurp (str path)) calls (atom 0)]
        (with-redefs [task-board-todos/write-if-unchanged (fn [_ _ _] (swap! calls inc) false)]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"ticket changed"
                                (with-out-str (task-board-todos/-main "add" "BOXP-14" "--vault" d "--optional" "--text" "never" "--source" "test")))))
        (is (= 3 @calls))
        (is (= before (slurp (str path))))))))
(defn- leftovers [dir]
  (map str (fs/glob dir ".todo-*" {:hidden true})))
(deftest compare-and-swap-keeps-writers-between-compare-and-replace
  (let [dir (str (fs/create-temp-dir))
        path (fs/path dir "BOXP-15.md")
        original task-board-todos/exchange-files
        ;; Each write lands after the pre-check and before the first swap.
        racing (fn [write]
                 (let [calls (atom 0)]
                   (fn [a b]
                     (when (= 1 (swap! calls inc)) (write))
                     (original a b))))]
    (testing "no writer: replaced, mode kept, no temp left"
      (spit (str path) "base")
      (fs/set-posix-file-permissions path "rw-rw-r--")
      (is (true? (task-board-todos/write-if-unchanged path "base" "mine")))
      (is (= "mine" (slurp (str path))))
      (is (= "rw-rw-r--" (fs/posix->str (fs/posix-file-permissions path))))
      (is (empty? (leftovers dir))))
    (testing "in-place write (ob sync) just before the swap survives"
      (spit (str path) "base")
      (with-redefs [task-board-todos/exchange-files (racing #(spit (str path) "synced"))]
        (is (false? (task-board-todos/write-if-unchanged path "base" "mine"))))
      (is (= "synced" (slurp (str path))))
      (is (empty? (leftovers dir))))
    (testing "rename-based write just before the swap survives"
      (spit (str path) "base")
      (with-redefs [task-board-todos/exchange-files
                    (racing #(task-board-todos/atomic-write path "renamed"))]
        (is (false? (task-board-todos/write-if-unchanged path "base" "mine"))))
      (is (= "renamed" (slurp (str path))))
      (is (empty? (leftovers dir))))
    (testing "in-place writer that opened before the swap and finishes after it"
      (spit (str path) "base")
      (let [writer (atom nil)]
        (with-redefs [task-board-todos/exchange-files
                      (racing #(reset! writer (java.io.FileOutputStream. (str path))))]
          (is (false? (task-board-todos/write-if-unchanged path "base" "mine"))))
        (with-open [w @writer] (.write w (.getBytes "finished late"))))
      (is (= "finished late" (slurp (str path))))
      (is (empty? (leftovers dir))))
    (testing "a second writer during the rollback: newest stays at path, earlier is kept, it fails"
      (spit (str path) "base")
      (let [calls (atom 0)]
        (with-redefs [task-board-todos/exchange-files
                      (fn [a b]
                        (case (swap! calls inc)
                          1 (spit (str path) "first")
                          2 (spit (str path) "second")
                          nil)
                        (original a b))]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"changed twice"
                                (task-board-todos/write-if-unchanged path "base" "mine")))))
      (is (= "second" (slurp (str path))))
      (is (= ["first"] (map slurp (leftovers dir))))
      (run! fs/delete (leftovers dir)))
    (testing "without exchange support it refuses: nothing overwritten, nothing left behind"
      (spit (str path) "base")
      (with-redefs [task-board-todos/exchange-files (fn [_ _] false)]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"atomic exchange is unavailable"
                              (task-board-todos/write-if-unchanged path "base" "mine")))
        (is (= "base" (slurp (str path))))
        (testing "a writer arriving during the failed swap is kept"
          (with-redefs [task-board-todos/exchange-files
                        (fn [_ _] (spit (str path) "synced") false)]
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"atomic exchange is unavailable"
                                  (task-board-todos/write-if-unchanged path "base" "mine"))))
          (is (= "synced" (slurp (str path))))))
      (is (empty? (leftovers dir))))))
;; BOXP-588: Conditions (CD-NN items in `## Conditions`).
(def conditions-ticket
  (str "---\nstatus: ready\n---\n# T\n\n## Summary\n\nhello\n\n## Acceptance Criteria\n\ncheck\n\n## Conditions\n\n"
       "- CD-01【承認】design only\n  - 由来: hermes-agent reply_id=r1\n"
       "- CD-02【制約】do not touch docker/hermes-agent\n  - 由来: claude-fable@BOXP-546\n"
       "- CD-03【要確認】inbox shape stays\n  - 由来: claude-fable\n"
       "- CD-04【取消】once a day\n  - 由来: hermes-agent reply_id=r0\n  - 取消理由: 置換（CD-01） replaced\n  - 取消者: hermes-agent reply_id=r1\n"
       "\n## Plan\n\n- CD-06【制約】not in Conditions\n\n## Notes\n\n- CD-07【制約】not in Conditions\n"))
;; BOXP-1497: expected values come from the vault spec Projects/task-board-conditions/spec.md
;; (rule and example numbers below) and from the Lean model in conditions-model/.
;; The suite may run inside a Task Board run; the tests that call the functions in this process
;; are the Owner path, and the ones that start the command set the variable themselves.
(alter-var-root (resolve (quote task-board-todos/in-worker-run?)) (constantly (constantly false)))
(def owner-ticket
  "Registered by the commands: CD-01 an approval in force, CD-02 a worker's limit, CD-03 the Owner's limit."
  (reduce #(task-board-todos/conditions-add %1 %2)
          "---\nstatus: ready\n---\n# T\n\n## Summary\n\nhello\n\n## Acceptance Criteria\n\ncheck\n\n## Plan\n\n- [ ] step\n\n## Notes\n\n- 2026-01-01: n\n"
          [{:kind "承認" :text "検証環境へ配備" :source "hermes-agent" :reply-id "r1"}
           {:kind "制約" :text "DB は触らない" :source "claude-fable"}
           {:kind "制約" :text "引き継ぎ不可" :source "hermes-agent" :reply-id "r1"}]))
(def cd-01-lines "- CD-01【承認】検証環境へ配備\n  - 由来: hermes-agent reply_id=r1\n")
(def cd-02-lines "- CD-02【制約】DB は触らない\n  - 由来: claude-fable\n")
(def cd-03-lines "- CD-03【制約】引き継ぎ不可\n  - 由来: hermes-agent reply_id=r1\n")
(defn swap-in [text a b] (let [out (str/replace text a b)] (assert (not= out text) a) out))
(defn plus-line [text line] (swap-in text "\n## Plan" (str line "\n\n## Plan")))
(defn acked [text]
  (let [view (task-board-todos/ticket-view text)]
    (-> text
        (task-board-todos/set-fm "todo_ack_rev" (:rev view))
        (task-board-todos/set-fm "todo_ack_items" (str/join "," (map (fn [[k v]] (str k ":" (subs v 0 8))) (:hashes view)))))))
(defn v1 [text] (swap-in text "status: ready" "status: ready\ntodo_contract: v1"))
(defn held? [text result start]
  (:hold? (task-board-todos/gate-decision {:view (task-board-todos/ticket-view text) :start-rev start :result result})))
(defn in-force [text]
  (mapv :id (filter #(task-board-todos/approval-in-force? text %) (task-board-todos/parse-conditions text))))
(defn standing [text] (mapv (juxt :id :kind) (task-board-todos/parse-conditions text)))
(def record task-board-todos/record-direct-edits)
(defn audit [text] (map second (re-seq #"(?m)^- \S+ UTC \[direct-edit\]: (.*)$" text)))
(deftest conditions-parser
  (let [items (task-board-todos/parse-conditions conditions-ticket)]
    (is (= ["CD-01" "CD-02" "CD-03" "CD-04"] (mapv :id items)))
    (is (= [:approval :constraint :unconfirmed :cancelled] (mapv :kind items)))
    (is (= "do not touch docker/hermes-agent" (:text (second items))))
    (is (= ["hermes-agent" "claude-fable@BOXP-546" "claude-fable" "hermes-agent"] (mapv task-board-todos/condition-source items)))
    (is (= [true false false true] (mapv task-board-todos/owner-derived? items))))
  (let [parse (fn [body] (mapv (juxt :id :kind :text) (task-board-todos/parse-conditions (str "## Conditions\n" body "\n## Plan\n"))))
        kinds (fn [body] (mapv second (parse body)))]
    (testing "rule 2: a line that says nothing is not there"
      (doseq [body ["" "\n\n" "-\n" "- \n" "- [ ]\n" "- [ ] \n" "- [x]\n" "- [-]\n" "- []\n" "* [ ]\n" "+\n" "1.\n" "- CD-04【制約】\n" "- CD-04\n" "- [ ] CD-04【制約】 \n"
                    "- CD-04【承認】\n  - 由来: hermes-agent reply_id=r1\n"]]
        (is (= [] (parse body)) (pr-str body)))
      (is (= [["CD-01" :constraint "a"] ["CD-02" :unconfirmed "b"]] (parse "\n- CD-01【制約】a\n  - 由来: x\n  - \n  free text\n- [ ]\n- CD-02【要確認】b\n")))
      (testing "but an id whose text is in its children says something, and permits nothing"
        (is (= [:plain] (kinds "- CD-04【承認】\n  - 本番へ配備\n")))))
    (testing "rule 3: any other form is read as it is written, as a constraint"
      (doseq [[body text] [["- 配備禁止\n" "配備禁止"] ["配備禁止\n" "配備禁止"] ["- [ ] 配備禁止\n" "配備禁止"] ["- CD-XX【制約】配備禁止\n" "CD-XX【制約】配備禁止"]
                           ["- 【承認】配備可\n" "【承認】配備可"] ["  - CD-01【制約】x\n" "CD-01【制約】x"] ["- CD-01【変】x\n" "CD-01【変】x"]
                           ["- [ ] CD-01【承認】x\n" "CD-01【承認】x"]
                           ["- [本番禁止]\n" "[本番禁止]"] ["- [本番] 触らない\n" "[本番] 触らない"] ["- [-] 配備禁止\n" "配備禁止"]]]
        (is (= [[:plain text]] (mapv (comp vec rest) (parse body))) body))
      (is (= ["CD-01"] (map first (parse "- [ ] CD-01【承認】x\n"))) "an id that can be read is kept")
      (testing "a code fence hides nothing"
        (is (= [:plain :constraint :plain] (kinds "```\n- CD-05【制約】inside\n```\n")))))
    (testing "a line without an id is named after its text: moving it is no change, rewording it is"
      (let [id #(ffirst (parse %))]
        (is (re-matches #"LINE-[0-9a-f]{8}" (id "- 配備禁止\n")))
        (is (= (id "- 配備禁止\n") (id "\n\n- 配備禁止\n")))
        (is (not= (id "- 配備禁止\n") (id "- 配備可\n")))))
    (testing "the same id twice: both stand"
      (let [items (task-board-todos/parse-conditions "## Conditions\n- CD-03【制約】b\n- CD-03【取消】b\n- CD-04【制約】d\n")]
        (is (= [:constraint :cancelled :constraint] (mapv :kind items)))
        (is (= [true true nil] (mapv :duplicate? items)))))))
(deftest conditions-revision
  (testing "a ticket whose Conditions say nothing keeps the revision it had before Conditions existed (example 3)"
    (is (= "2ac264fb5589" (:rev (task-board-todos/ticket-view sample))))
    (is (= "b8b96fd0ccf7" (:rev (task-board-todos/ticket-view (str/replace sample "todo_contract: v1" "status: ready")))))
    (doseq [body ["" "\n- [ ]\n" "- \n"]]
      (is (= "2ac264fb5589" (:rev (task-board-todos/ticket-view (str/replace sample "## Plan" (str "## Conditions\n" body "\n## Plan"))))) (pr-str body))))
  (let [rev #(:rev (task-board-todos/ticket-view %))
        base (rev owner-ticket)]
    (testing "what the worker has to read again: every edit that changes what is said"
      (doseq [[label text] [["kind" (swap-in owner-ticket "- CD-02【制約】" "- CD-02【要確認】")]
                            ["text" (swap-in owner-ticket "DB は触らない\n  - 由来: claude" "DB と S3 は触らない\n  - 由来: claude")]
                            ["origin" (swap-in owner-ticket "由来: claude-fable" "由来: hermes-agent")]
                            ["removal" (swap-in owner-ticket cd-02-lines "")]
                            ["a line in free form" (plus-line owner-ticket "- 本番には触らない")]
                            ["an approval that lost its record" (str/replace owner-ticket #"(?m)^conditions_seal:.*\n" "")]]]
        (is (not= base (rev text)) label))
      (let [twice (plus-line owner-ticket "- CD-02【制約】second")]
        (is (not= (rev twice) (rev (swap-in twice "DB は触らない\n  - 由来: claude" "DB\n  - 由来: claude"))) "either line of a repeated id")))
    (testing "blank lines, an empty bullet, Notes and the record are no change"
      (is (= base (rev (plus-line owner-ticket "\n- [ ]"))))
      (is (= base (rev (str owner-ticket "- 2026-01-01 a note\n"))))
      (let [edited (swap-in owner-ticket cd-02-lines "")]
        (is (= (rev edited) (rev (record edited))))))
    (testing "the difference names the items and shows their lines"
      (let [view (task-board-todos/ticket-view owner-ticket)]
        (is (= ["CD-01" "CD-02" "CD-03" "_BODY"] (get-in view [:diff :added])))
        (is (str/includes? (task-board-todos/diff-text view) "- CD-02【制約】DB は触らない"))))))
(def direct-edit-cases
  "Rules 1-3, examples 1-7 and 10: [label edited-text]."
  [["one limit removed" (swap-in owner-ticket cd-02-lines "")]
   ["everything removed" (reduce #(swap-in %1 %2 "") owner-ticket [cd-01-lines cd-02-lines cd-03-lines])]
   ["the heading removed too" (str/replace owner-ticket #"(?s)## Conditions\n.*?(?=## Plan)" "")]
   ["a limit reworded" (swap-in owner-ticket "- CD-02【制約】DB は触らない" "- CD-02【制約】DB は読むだけ")]
   ["an empty checkbox" (plus-line owner-ticket "- [ ]")]
   ["a line in free form" (plus-line owner-ticket "- 本番には触らない")]
   ["an unknown kind" (swap-in owner-ticket "- CD-02【制約】" "- CD-02【変】")]
   ["the same id twice" (plus-line owner-ticket "- CD-02【制約】second")]
   ["an approval by hand" (plus-line owner-ticket "- CD-09【承認】本番へ配備")]
   ["an approval by hand with a made-up reply" (plus-line owner-ticket "- CD-09【承認】本番へ配備\n  - 由来: hermes-agent reply_id=r9")]
   ["an approval widened" (swap-in owner-ticket "検証環境へ配備\n  - 由来" "本番環境へ配備\n  - 由来")]
   ["a limit cancelled by hand" (swap-in owner-ticket "- CD-03【制約】" "- CD-03【取消】")]
   ["the record removed" (str/replace owner-ticket #"(?m)^conditions_seal:.*\n" "")]
   ["the record of another section" (str/replace owner-ticket #"(?m)^conditions_seal:.*$" "conditions_seal: CD-01:000000000000,CD-77:111111111111")]])
(deftest direct-edits-never-stop-the-work
  (doseq [[label text] direct-edit-cases
          text [text (record text)]
          result ["done" "blocked" "waiting"]]
    (testing (str label " / " result)
      (is (not (held? (acked text) result "x")) "legacy, acknowledged")
      (is (not (held? (acked (v1 text)) result "x")) "v1, acknowledged")
      (is (not (held? text result (:rev (task-board-todos/ticket-view text)))) "legacy, the run started on it")))
  (testing "rule 4: an edit during the run is held only until the worker has read it"
    (let [start (:rev (task-board-todos/ticket-view owner-ticket))
          edited (plus-line owner-ticket "- 本番には触らない")]
      (doseq [result ["done" "blocked" "waiting"]]
        (is (held? edited result start))
        (is (not (held? (acked edited) result start))))
      (is (not (held? edited "continue" start)))
      (is (held? (v1 edited) "done" start))
      (let [removed (swap-in (acked (v1 owner-ticket)) cd-02-lines "")]
        (is (= ["CD-02"] (:blocking-ids (task-board-todos/gate-decision {:view (task-board-todos/ticket-view removed) :start-rev start :result "done"}))))))))
(deftest direct-edits-never-permit
  (testing "rule 5: the approval as the Owner path registered it is the only one in force"
    (is (= ["CD-01"] (in-force owner-ticket)))
    (is (= {"CD-01" true} (into {} (keep #(when (some? (:in-force? %)) [(:id %) (:in-force? %)]) (:conditions (task-board-todos/ticket-view owner-ticket)))))))
  (testing "rules 5-7: no edit makes an approval; an edit of one ends it; recording changes neither"
    (doseq [[label text] direct-edit-cases
            :let [want (if (contains? #{"everything removed" "the heading removed too" "an approval widened" "the record removed" "the record of another section"} label) [] ["CD-01"])]]
      (is (= want (in-force text)) label)
      (is (= want (in-force (record text))) label)
      (is (= want (in-force (task-board-todos/conditions-add text {:kind "制約" :text "more" :source "claude-fable"}))) (str label ", after a command"))))
  (testing "every part of the registration counts"
    (doseq [[a b] [[" reply_id=r1\n- CD-02" "\n- CD-02"] ["- CD-01【承認】" "- CD-02【承認】"] ["- CD-01【承認】" "- CD-01【取消】"] ["- CD-01【承認】" "- [ ] CD-01【承認】"]
                   [cd-01-lines (str cd-01-lines "  - 本番も可\n")] [cd-01-lines (str cd-01-lines cd-01-lines)]]]
      (is (= [] (in-force (swap-in owner-ticket a b))) b)))
  (testing "a kind turned into an approval is none, also with a made-up origin"
    (is (= ["CD-01"] (in-force (swap-in owner-ticket "- CD-03【制約】" "- CD-03【承認】")))))
  (testing "rule 6, example 8: pasted back after it was recorded as removed, it stays without effect"
    (let [gone (record (swap-in owner-ticket cd-01-lines ""))
          back (swap-in gone "## Conditions\n\n" (str "## Conditions\n\n" cd-01-lines))]
      (is (= [] (in-force back) (in-force (record back)) (in-force (record (record back)))))
      (testing "an undo nobody recorded in between is no change"
        (is (= owner-ticket (record owner-ticket))))
      (testing "registering it again through the Owner path does, as a new item"
        (let [again (task-board-todos/conditions-add back {:kind "承認" :text "検証環境へ配備" :source "hermes-agent" :reply-id "r2"})]
          (is (= ["CD-04"] (in-force again)))
          (is (= again (task-board-todos/conditions-add again {:kind "承認" :text "検証環境へ配備" :source "hermes-agent" :reply-id "r2"})) "a retry adds nothing")))))
  (testing "a cancelled approval turned back by hand has no effect"
    (let [cancelled (task-board-todos/conditions-cancel owner-ticket {:source "hermes-agent" :reason "撤回"} "CD-01")]
      (is (= [] (in-force cancelled) (in-force (swap-in cancelled "- CD-01【取消】" "- CD-01【承認】"))))
      (is (= [] (in-force (str/replace cancelled #"(?s)- CD-01【取消】.*?(?=- CD-02)" cd-01-lines)))))))
(deftest direct-edits-are-recorded
  (testing "rule 10: what was edited goes to Notes once, with the words, and nothing else changes"
    (doseq [[label text want]
            [["removed" (swap-in owner-ticket cd-02-lines "") ["Conditions 直接編集（削除） CD-02【制約】DB は触らない"]]
             ["changed" (swap-in owner-ticket "- CD-02【制約】DB は触らない" "- CD-02【制約】DB は読むだけ") ["Conditions 直接編集（変更） CD-02【制約】DB は読むだけ"]]
             ["added" (plus-line owner-ticket "- CD-09【承認】本番へ配備\n  - 夜だけ\n  - 由来: boxp") ["Conditions 直接編集（追加） CD-09【承認】本番へ配備 - 夜だけ"]]
             ["cancelled" (swap-in owner-ticket "- CD-02【制約】" "- CD-02【取消】") ["Conditions 直接編集（変更） CD-02【取消】DB は触らない"]]
             ["empty checkbox" (plus-line owner-ticket "- [ ]") []]]
            :let [out (record text)]]
      (is (= want (audit out)) label)
      (is (= out (record out)) label)
      (is (= (task-board-todos/section text "Conditions") (task-board-todos/section out "Conditions")) label)
      (is (= (task-board-todos/section text "Summary") (task-board-todos/section out "Summary")) label))
    (let [[line :as lines] (audit (record (plus-line owner-ticket "- 本番には触らない")))]
      (is (= 1 (count lines)))
      (is (re-matches #"Conditions 直接編集（追加） LINE-[0-9a-f]{8}【記載のまま】本番には触らない" line))))
  (testing "a ticket with nothing in Conditions and no record is not touched"
    (is (= sample (record sample))))
  (testing "the words of an item no Notes line carries are said to be unknown"
    (let [text (str/replace (swap-in owner-ticket cd-02-lines "") #"(?m)^.*Conditions add CD-02.*\n" "")]
      (is (= ["Conditions 直接編集（削除） CD-02 （以前の文は記録に無い）"] (audit (record text))))))
  (testing "an id that was removed is not given to another item"
    (is (= "CD-04" (:id (last (task-board-todos/parse-conditions
                               (task-board-todos/conditions-add (swap-in owner-ticket cd-03-lines "") {:kind "制約" :text "new" :source "claude-fable"}))))))))
(deftest removed-limits-permit-nothing
  (let [lifted (fn [text] (mapv (juxt :id :text) (task-board-todos/lifted-limits text)))
        removed (swap-in owner-ticket cd-02-lines "")]
    (testing "rule 8: a limit an edit took away is named, before and after it is recorded"
      (is (= [] (lifted owner-ticket)))
      (doseq [text [removed (swap-in owner-ticket "- CD-02【制約】" "- CD-02【取消】") (swap-in owner-ticket "- CD-02【制約】DB は触らない" "- CD-02【制約】DB は読むだけ")]]
        (is (= [["CD-02" "DB は触らない"]] (lifted text) (lifted (record text))))))
    (testing "a limit that was only added, or whose words still stand, is not lifted"
      (is (= [] (lifted (record (plus-line owner-ticket "- 本番には触らない")))))
      (is (= [] (lifted (record (swap-in owner-ticket "  - 由来: claude-fable\n" "  - 由来: boxp\n"))))))
    (testing "removing the record as well does not hide it; unknown words are nil"
      (is (= [["CD-02" "DB は触らない"]] (lifted (str/replace removed #"(?m)^conditions_seal:.*\n" ""))))
      (is (= [["CD-02" nil]] (lifted (str/replace removed #"(?m)^.*Conditions add CD-02.*\n" "")))))
    (testing "only a cancellation through the commands ends it"
      (let [cancel #(task-board-todos/conditions-cancel % {:source "hermes-agent" :reason "不要" :reply-id "r5"} "CD-02")
            done (cancel removed)]
        (is (= [] (lifted done) (lifted (record done))))
        (is (re-find #"CD-02:withdrawn" done))
        (is (= [] (lifted (cancel owner-ticket))))
        (is (= [] (lifted (record (str/replace (cancel owner-ticket) #"(?s)- CD-02【取消】.*?(?=- CD-03)" "")))) "clearing away a cancelled line lifts nothing")))))
(deftest conditions-follow-the-model
  ;; conditions-model/Conditions.lean: every order of its 7 operations up to length 4.
  (let [base "---\nstatus: ready\n---\n## Summary\n\nx\n\n## Conditions\n\n## Plan\n\n## Notes\n\n"
        lines "- CD-01【承認】deploy\n  - 由来: hermes-agent reply_id=r1\n"
        item (fn [t] (first (task-board-todos/parse-conditions t)))
        body! (fn [t f] (str/replace t #"(?s)(## Conditions\n\n)(.*?)(## Plan)" (fn [[_ a b c]] (str a (f b) c))))
        step (fn [t op]
               (let [i (item t) live? (= :approval (:kind i)) entry (get (task-board-todos/sealed t) "CD-01")]
                 (case op
                   \R (if (or i entry) t (task-board-todos/conditions-add t {:kind "承認" :text "deploy" :source "hermes-agent" :reply-id "r1"}))
                   \E (if live? (body! t #(str/replace % #"【承認】.*" "【承認】deploy everywhere")) t)
                   \D (body! t (constantly ""))
                   \P (body! t (constantly (str lines "\n")))
                   \H (if live? (body! t #(str/replace % "【承認】" "【取消】")) t)
                   ;; The command refuses what is cancelled already and what was never there.
                   \C (if (or live? (and (nil? i) entry (not= "withdrawn" entry)))
                        (task-board-todos/conditions-cancel t {:source "hermes-agent" :reason "x"} "CD-01") t)
                   \O (record t))))
        shown (fn [t]
                (let [entry (get (task-board-todos/sealed t) "CD-01")]
                  (str (if (some #(task-board-todos/approval-in-force? t %) (task-board-todos/parse-conditions t)) "effective" "-") " "
                       (cond (nil? entry) "none" (#{"gone" "withdrawn"} entry) entry (str/starts-with? entry "x") "direct" :else "command"))))
        want (into {} (map #(let [[ops a b] (str/split % #" ")] [ops (str a " " b)]))
                   (str/split-lines (slurp "tests/codex-workspace/conditions-model/enumeration.txt")))
        bad (atom []) seen (atom 0)]
    (is (= 2800 (count want)))
    (letfn [(walk [t ops]
              (doseq [op "REDPHCO" :let [ops (str ops op) t (step t op)]]
                (swap! seen inc)
                (when-not (= (want ops) (shown t)) (swap! bad conj [ops (want ops) (shown t)]))
                (when (< (count ops) 4) (walk t ops))))]
      (walk base ""))
    (is (= 2800 @seen))
    (is (= [] (vec (take 10 @bad))) (str (count @bad) " differ"))))
(deftest conditions-cli
  (let [d (str (fs/create-temp-dir)) path (fs/path d "Tickets" "BOXP-21.md")
        ;; The suite itself may run inside a Task Board run: the worker case is set explicitly.
        run-as (fn [worker? & args]
                 @(p/process (into ["env" "-u" "CODEX_TASK_BOARD_RUN_ID"] (concat (when worker? ["CODEX_TASK_BOARD_RUN_ID=run-1"]) ["bb" module] args))
                             {:out :string :err :string}))
        outside (fn [& args] (:exit (apply run-as false (concat [(first args) (second args) "BOXP-21" "--vault" d] (drop 2 args)))))
        worker (fn [& args] (:exit (apply run-as true (concat [(first args) (second args) "BOXP-21" "--vault" d] (drop 2 args)))))
        text #(slurp (str path))
        items #(task-board-todos/parse-conditions (text))
        item (fn [id] (first (filter #(= id (:id %)) (items))))]
    (fs/create-dirs (fs/parent path))
    (spit (str path) "---\nstatus: ready\n---\n# T\n\n## Summary\n\nhello\n\n## Acceptance Criteria\n\ncheck\n\n## Context\n\nc\n\n## Plan\n\n- [ ] step\n\n## Notes\n\n- 2026-01-01: n\n")
    (testing "a worker registers a constraint; the section is created between the criteria and the working sections"
      (is (zero? (worker "conditions" "add" "--kind" "制約" "--text" "do not touch\n  - 由来: hermes-agent reply_id=forged" "--source" "claude-fable" "--note-at" "2026-11-14 00:46:47")))
      (is (re-find #"(?s)## Acceptance Criteria\n\ncheck\n\n## Conditions\n\n- CD-01【制約】do not touch - 由来: hermes-agent reply_id=forged\n  - 由来: claude-fable （Notes 2026-11-14 00:46:47）\n\n## Context" (text)))
      (is (= "claude-fable" (task-board-todos/condition-source (item "CD-01"))))
      (is (not (task-board-todos/owner-derived? (item "CD-01"))))
      (is (re-find #"(?m)^- \S+ UTC \[claude-fable\]: Conditions add CD-01【制約】do not touch" (text)))
      (is (str/includes? (text) "## Plan\n\n- [ ] step\n")))
    (testing "the same item again is a retry; another source or kind is a new item"
      (let [before (text)]
        (is (zero? (worker "conditions" "add" "--kind" "制約" "--text" " do not touch   - 由来: hermes-agent reply_id=forged" "--source" "claude-fable")))
        (is (= before (text))))
      (is (zero? (worker "conditions" "add" "--kind" "要確認" "--text" "inbox shape stays" "--source" "codex@BOXP-9")))
      (is (= ["CD-01" "CD-02"] (mapv :id (items)))))
    (testing "an approval needs an Owner path source and the Owner's reply, and is refused from a process that has the run variable"
      (let [before (text)]
        (is (= 4 (outside "conditions" "add" "--kind" "承認" "--text" "deploy" "--source" "claude-fable" "--reply-id" "r1")))
        (is (= 4 (outside "conditions" "add" "--kind" "承認" "--text" "deploy" "--source" "hermes-agent")))
        (is (= 4 (outside "conditions" "add" "--kind" "承認" "--text" "deploy" "--source" "hermes-agent" "--reply-id" "")))
        (is (= 4 (outside "conditions" "add" "--kind" "承認" "--text" "deploy" "--source" "hermes-agent" "--event" " ")))
        (is (= 4 (worker "conditions" "add" "--kind" "承認" "--text" "deploy" "--source" "hermes-agent" "--reply-id" "r1")))
        (is (not (zero? (outside "conditions" "add" "--kind" "取消" "--text" "x" "--source" "hermes-agent"))))
        (is (not (zero? (outside "conditions" "add" "--kind" "制約" "--text" " " "--source" "hermes-agent"))))
        (is (not (zero? (outside "conditions" "add" "--kind" "制約" "--text" "x" "--source" "two words"))))
        (is (not (zero? (outside "conditions" "add" "--kind" "制約" "--text" "x"))))
        (is (= before (text))))
      (is (zero? (outside "conditions" "add" "--kind" "承認" "--text" "deploy" "--source" "hermes-agent" "--reply-id" "r1")))
      (is (zero? (outside "conditions" "add" "--kind" "制約" "--text" "not a stop approval" "--source" "hermes-agent" "--event" "e1")))
      (is (= :approval (:kind (item "CD-03"))))
      (is (task-board-todos/owner-reply? (item "CD-03"))))
    (testing "cancelling: the registrant or an Owner path source; an Owner item by an Owner path source from a process without the run variable"
      (let [before (text)]
        (is (= 4 (worker "conditions" "cancel" "CD-03" "--reason" "x" "--source" "claude-fable")))
        (is (= 4 (worker "conditions" "cancel" "CD-03" "--reason" "x" "--source" "hermes-agent")))
        (is (= 4 (worker "conditions" "cancel" "CD-04" "--reason" "x" "--source" "claude-fable")))
        (is (= 4 (worker "conditions" "cancel" "CD-02" "--reason" "x" "--source" "claude-fable")))
        (is (= 4 (worker "conditions" "cancel" "CD-01" "--reason" "x" "--reason-kind" "置換" "--source" "claude-fable")))
        (is (= 4 (worker "conditions" "cancel" "CD-01" "--reason" "x" "--reason-kind" "置換" "--replaced-by" "CD-01" "--source" "claude-fable")))
        (is (not (zero? (worker "conditions" "cancel" "CD-01" "--reason" "x" "--reason-kind" "other" "--source" "claude-fable"))))
        (is (not (zero? (worker "conditions" "cancel" "CD-01" "--source" "claude-fable"))))
        (is (not (zero? (worker "conditions" "cancel" "CD-99" "--reason" "x" "--source" "claude-fable"))))
        (is (= before (text))))
      (do
        (is (zero? (worker "conditions" "cancel" "CD-01" "--reason" "superseded" "--reason-kind" "置換" "--replaced-by" "CD-04" "--source" "claude-fable")))
        (is (zero? (outside "conditions" "cancel" "CD-03" "--reason" "withdrawn" "--source" "hermes-agent" "--reply-id" "r2")))
        (is (zero? (outside "conditions" "cancel" "CD-02" "--reason" "confirmed not in force" "--reason-kind" "履行済み" "--source" "boxp")))
        (is (= [:cancelled :cancelled :cancelled :constraint] (mapv :kind (items))))
        (is (= ["  - 由来: claude-fable （Notes 2026-11-14 00:46:47）" "  - 取消理由: 置換（CD-04） superseded" "  - 取消者: claude-fable"] (:children (item "CD-01"))))
        (is (= "  - 取消者: hermes-agent reply_id=r2" (last (:children (item "CD-03")))))
        (testing "what the commands write is no direct edit and leaves nothing to tell"
          (is (= [] (task-board-todos/direct-edits (text)) (:condition-notices (task-board-todos/ticket-view (text))))))
        (is (= 4 (worker "conditions" "cancel" "CD-01" "--reason" "again" "--source" "claude-fable")))))
    (testing "list prints the section's items; registering changes the revision and needs no TODO contract"
      (let [out (:out (run-as false "conditions" "list" "BOXP-21" "--vault" d))]
        (is (str/includes? out "- CD-04【制約】not a stop approval\n  - 由来: hermes-agent event=e1"))
        (is (= 4 (count (re-seq #"(?m)^- CD-" out)))))
      (is (nil? (get (task-board-todos/frontmatter (text)) "todo_contract")))
      (let [rev (:rev (task-board-todos/ticket-view (text)))]
        (is (zero? (worker "conditions" "add" "--kind" "制約" "--text" "one more" "--source" "claude-fable")))
        (is (not= rev (:rev (task-board-todos/ticket-view (text)))))
        (is (zero? (:exit (run-as true "ack" "BOXP-21" "--vault" d "--rev" (:rev (task-board-todos/ticket-view (text)))))))
        (is (every? :received? (:conditions (task-board-todos/ticket-view (text)))))))
    (testing "a line that is not in item form is not cancelled through the command: it is edited in the ticket"
      (spit (str path) (str/replace (text) "- CD-04【制約】" "- CD-04【変】"))
      (let [before (text)]
        (is (= 4 (outside "conditions" "cancel" "CD-04" "--reason" "x" "--source" "hermes-agent")))
        (is (= 4 (worker "conditions" "cancel" "CD-04" "--reason" "x" "--source" "claude-fable")))
        (is (= before (text)))))
    (testing "a ticket with no working section still gets the section"
      (spit (str path) "---\nstatus: ready\n---\n# T\n\n## Summary\n\nhello\n")
      (is (zero? (worker "conditions" "add" "--kind" "制約" "--text" "x" "--source" "claude-fable")))
      (is (= ["CD-01"] (mapv :id (items)))))))
(deftest conditions-prompt
  ;; The runner has no namespace of its own, so it is loaded in a process of its own.
  (let [script (str "(System/setProperty \"babashka.file\" \"/tmp/load-runner.bb\")"
                    "(load-file \"docker/codex-workspace/task-board/task_board_runner.bb\")"
                    "(load-file \"" module "\")"
                    "(doseq [text *command-line-args*] (print (conditions-prompt \"BOXP-21\" \"claude-fable\" (task-board-todos/ticket-view text))) (print \"<<<>>>\"))")
        [registered nothing removed by-hand free]
        (str/split (:out @(p/process ["bb" "-e" script owner-ticket sample (swap-in owner-ticket cd-02-lines "")
                                      (plus-line owner-ticket "- CD-09【承認】本番へ配備") (plus-line owner-ticket "- 本番には触らない")]
                                     {:out :string :err :string})) #"<<<>>>")]
    (is (str/includes? registered "CD-NN items): 3 in force."))
    (is (str/includes? nothing "CD-NN items): 0 in force."))
    (is (str/includes? removed "CD-NN items): 2 in force."))
    (is (str/includes? removed "Limits a direct edit removed: CD-02 DB は触らない. They no longer stop the work, but a removal approves nothing"))
    (is (not (str/includes? registered "Limits a direct edit removed")))
    (is (str/includes? by-hand "3 in force; 1 【承認】 not in force (CD-09)"))
    (is (str/includes? by-hand "it is no permission"))
    (is (re-find #"4 in force, 1 of them not in item form \(LINE-[0-9a-f]{8}\): read each as a constraint" free))
    (doseq [out [registered removed by-hand free]
            part ["conditions add BOXP-21 --vault \"$CODEX_TASK_BOARD_VAULT\" --kind 制約 --text TEXT --source claude-fable"
                  "--source claude-fable@BOXP-21"
                  "conditions cancel BOXP-21 CD-NN"
                  "Conditions grant no permission"
                  "Do not restore it and do not ask for a confirmation of the edit"
                  "the commands refuse them from your run"
                  "read it again and acknowledge the new revision"]]
      (is (str/includes? out part) part))
    (is (not (re-find #"conditions accept|puts it back" (str registered removed by-hand free))))))
(deftest conditions-hook
  ;; Rule 4: merge and deploy wait for the worker to read the edit, and for nothing else.
  (let [d (str (fs/create-temp-dir)) path (fs/path d "Tickets" "BOXP-22.md") dir (fs/path d "run")
        hook (fn [event input] (:out @(p/process ["bb" module "hook" "--vault" d "--ticket" "BOXP-22" "--run-dir" (str dir) "--event" event] {:in input :out :string :err :string})))
        merge "{\"tool_input\":{\"command\":\"gh pr merge 1 --squash\"}}"
        ack! (fn [] (let [rev (:rev (task-board-todos/ticket-view (slurp (str path))))]
                      (is (zero? (:exit @(p/process ["bb" module "ack" "BOXP-22" "--vault" d "--rev" rev] {:out :string :err :string}))))))]
    (fs/create-dirs (fs/parent path)) (fs/create-dirs dir)
    (spit (str path) owner-ticket)
    (spit (str (fs/path dir "todo-start.edn")) (pr-str {:rev (:rev (task-board-todos/ticket-view owner-ticket)) :mode :legacy}))
    (is (= "" (hook "pre" merge)))
    (doseq [[label edited told]
            [["a limit removed" (swap-in owner-ticket cd-02-lines "") "Limits removed by a direct edit: CD-02 DB は触らない"]
             ["an approval by hand" (plus-line owner-ticket "- CD-09【承認】本番へ配備") "Not in force, so no permission: CD-09"]
             ["a line in free form" (plus-line owner-ticket "- 本番には触らない") "Conditions hold as the ticket reads now"]]]
      (testing label
        (spit (str path) edited)
        (is (str/includes? (hook "post" "{}") told))
        (is (= "" (hook "post" "{}")) "told once")
        (is (str/includes? (hook "pre" merge) "\"permissionDecision\":\"deny\""))
        (is (= "" (hook "pre" "{\"tool_input\":{\"command\":\"git status\"}}")))
        (is (str/includes? (hook "stop" "{}") "\"decision\":\"block\""))
        (ack!)
        (is (= "" (hook "pre" merge)))
        (is (= "" (hook "stop" "{}")))
        (is (= 1 (count (audit (slurp (str path))))) "the acknowledgement recorded the edit")))))
(deftest conditions-owner-path-during-a-run
  ;; The commands look at CODEX_TASK_BOARD_RUN_ID of the calling process, not at whether a
  ;; run of the ticket is going on. The Owner path cancels an Owner item while a worker
  ;; runs; the worker receives it as a change of the revision and is held until it
  ;; acknowledges it.
  (let [d (str (fs/create-temp-dir)) path (fs/path d "Tickets" "BOXP-23.md") dir (fs/path d "run")
        run-as (fn [worker? & args]
                 @(p/process (into ["env" "-u" "CODEX_TASK_BOARD_RUN_ID"] (concat (when worker? ["CODEX_TASK_BOARD_RUN_ID=run-1"]) ["bb" module] args))
                             {:in "{}" :out :string :err :string}))
        view #(task-board-todos/ticket-view (slurp (str path)))
        cancel ["conditions" "cancel" "BOXP-23" "CD-01" "--vault" d "--reason" "withdrawn" "--source" "hermes-agent" "--reply-id" "r5"]
        hook (fn [event] (:out (run-as true "hook" "--vault" d "--ticket" "BOXP-23" "--run-dir" (str dir) "--event" event)))]
    (fs/create-dirs (fs/parent path)) (fs/create-dirs dir)
    (spit (str path) conditions-ticket)
    (let [start (:rev (view))
          decide (fn [result] (task-board-todos/gate-decision {:view (view) :start-rev start :result result}))]
      (spit (str (fs/path dir "todo-start.edn")) (pr-str {:rev start :mode :legacy}))
      (testing "a process with the run variable is refused, with the reason named"
        (let [r (apply run-as true cancel)]
          (is (= 4 (:exit r)))
          (is (str/includes? (:err r) "not by a Task Board worker (CODEX_TASK_BOARD_RUN_ID is set)")))
        (is (= start (:rev (view)))))
      (testing "the Owner path, a process without it, cancels while the run goes on"
        (is (zero? (:exit (apply run-as false cancel))))
        (is (= :cancelled (:kind (first (:conditions (view))))))
        (is (= "  - 取消者: hermes-agent reply_id=r5" (last (:children (first (:conditions (view))))))))
      (testing "the worker is told at the next tool boundary and its result is held until it acknowledges"
        (is (not= start (:rev (view))))
        (is (str/includes? (hook "post") "CD-01【取消】design only"))
        (is (:hold? (decide "done")))
        (is (:hold? (decide "blocked")))
        (is (zero? (:exit (run-as true "ack" "BOXP-23" "--vault" d "--rev" (:rev (view))))))
        (is (not (:hold? (decide "done"))))))))
(deftest conditions-edited-tickets-cli
  (let [d (str (fs/create-temp-dir)) path (fs/path d "Tickets" "BOXP-24.md")
        run-as (fn [worker? & args]
                 @(p/process (into ["env" "-u" "CODEX_TASK_BOARD_RUN_ID"] (concat (when worker? ["CODEX_TASK_BOARD_RUN_ID=run-1"]) ["bb" module] args))
                             {:out :string :err :string}))
        call (fn [worker? sub & args] (apply run-as worker? "conditions" sub "BOXP-24" "--vault" d args))
        text #(slurp (str path))
        put! #(spit (str path) %)]
    (fs/create-dirs (fs/parent path))
    (testing "rule 9, example 12: a worker does not cancel what was edited directly, nor an Owner item"
      (doseq [edited [(swap-in owner-ticket "- CD-02【制約】DB は触らない" "- CD-02【制約】DB も S3 も触らない")
                      (record (swap-in owner-ticket "- CD-02【制約】DB は触らない" "- CD-02【制約】DB も S3 も触らない"))]]
        (put! edited)
        (doseq [source ["claude-fable" "hermes-agent"]]
          (is (= 4 (:exit (call true "cancel" "CD-02" "--reason" "x" "--source" source)))))
        (is (str/includes? (:err (call true "cancel" "CD-02" "--reason" "x" "--source" "claude-fable")) "written or changed by a direct edit"))
        (is (= 4 (:exit (call true "cancel" "CD-03" "--reason" "x" "--source" "claude-fable"))))
        (is (= edited (text))))
      (put! (swap-in owner-ticket cd-03-lines ""))
      (is (= 4 (:exit (call true "cancel" "CD-03" "--reason" "x" "--source" "claude-fable"))))
      (is (zero? (:exit (call false "cancel" "CD-03" "--reason" "x" "--source" "hermes-agent" "--reply-id" "r3"))))
      (is (= [] (task-board-todos/lifted-limits (text)))))
    (testing "a worker still cancels its own item as it registered it, whatever else was edited"
      (put! (swap-in owner-ticket cd-03-lines ""))
      (is (zero? (:exit (call true "cancel" "CD-02" "--reason" "済み" "--source" "claude-fable"))))
      (is (= [["CD-01" :approval] ["CD-02" :cancelled]] (standing (text)))))
    (testing "every command that writes records the edits, `record` does nothing else"
      (put! (swap-in owner-ticket cd-02-lines ""))
      (is (zero? (:exit (call true "record"))))
      (is (= ["Conditions 直接編集（削除） CD-02【制約】DB は触らない"] (audit (text))))
      (let [before (text)] (is (zero? (:exit (call true "record")))) (is (= before (text)))))
    (testing "rule 12: accept is not needed, is the Owner path's, and gives no approval effect"
      (let [edited (plus-line owner-ticket "- CD-09【承認】本番へ配備\n  - 由来: hermes-agent reply_id=r9")]
        (put! edited)
        (is (= 4 (:exit (call true "accept" "--reason" "ok" "--source" "hermes-agent"))))
        (is (= 4 (:exit (call false "accept" "--reason" "ok" "--source" "claude-fable"))))
        (is (= edited (text)))
        (is (zero? (:exit (call false "accept" "--reason" "ok" "--source" "hermes-agent" "--reply-id" "r7"))))
        (is (re-find #"(?m)^- \S+ UTC \[hermes-agent reply_id=r7\]: Conditions accept \(CD-09:added\) ok$" (text)))
        (is (= ["CD-01"] (in-force (text))))))
    (testing "rule 11: an edit that lands between the read and the write is kept, and read"
      (put! owner-ticket)
      (let [write task-board-todos/write-if-unchanged
            raced (atom false)
            args ["conditions" "add" "BOXP-24" "--vault" d "--kind" "制約" "--text" "from the command" "--source" "claude-fable"]]
        (with-redefs [task-board-todos/write-if-unchanged
                      (fn [p expected new]
                        (when (compare-and-set! raced false true) (put! (swap-in (text) cd-02-lines "- 同期で届いた制約\n")))
                        (write p expected new))]
          (with-out-str (apply task-board-todos/-main args)))
        (is @raced)
        (is (= ["検証環境へ配備" "同期で届いた制約" "引き継ぎ不可" "from the command"] (mapv :text (task-board-todos/parse-conditions (text)))))
        (is (= #{"Conditions 直接編集（削除） CD-02【制約】DB は触らない"} (set (filter #(str/includes? % "削除") (audit (text))))))
        (is (= ["CD-01"] (in-force (text))))))))
(def notes-ticket
  (str "---\nstatus: ready\n---\n# T\n\n## Summary\n\nhello\n\n## Acceptance Criteria\n\ncheck\n\n## Plan\n\n- [ ] step\n\n## Notes\n\n作業ログ。\n"
       "- 2026-01-01: run started\n"
       "- 2026-01-02 03:04:05 UTC [hermes-agent]: 外部送信は禁止\n  second line of the entry\n\n"
       "- 2026-01-02T03:04:06.5Z UTC [claude-fable]: TODO ack\n"
       "- 2026-01-03 00:00:00 UTC [claude-fable]: after the mark\n"
       "- 2026-01-01 00:00:00 UTC [claude-fable]: old date written after a newer entry\n"))
(deftest notes-omission
  (let [sealed (task-board-todos/conditions-add notes-ticket {:kind "制約" :text "外部送信は禁止" :source "claude-fable"})
        by-hand (fn [t through] (task-board-todos/set-fm t "conditions_through" through))
        ;; what `conditions checkpoint` leaves: the mark and its Notes line
        marked (fn [t through] (task-board-todos/append-section (by-hand t through) "Notes" (str "- 2026-02-01T00:00:00Z UTC [claude-fable]: Conditions checkpoint through " through " checked")))
        omit #(task-board-todos/omit-checkpointed-notes % "/vault/Tickets/BOXP-1.md")
        full (marked sealed "2026-01-02T12:00:00Z")]
    (testing "a ticket without the mark, without the seal, or with an unreadable mark is given in full"
      (is (= {:text notes-ticket :omitted 0 :kept-because "no conditions_through"} (omit notes-ticket)))
      (is (= sealed (:text (omit sealed))))
      (is (= "no conditions_seal" (:kept-because (omit (marked notes-ticket "2026-01-02T12:00:00Z")))))
      (testing "a mark written by hand, or moved by hand after a checkpoint, has no record of its own"
        (is (= {:omitted 0 :kept-because "conditions_through has no checkpoint record in Notes"} (dissoc (omit (by-hand sealed "2026-01-02T12:00:00Z")) :text)))
        (is (= {:omitted 0 :kept-because "conditions_through has no checkpoint record in Notes"} (dissoc (omit (by-hand full "2026-01-03T12:00:00Z")) :text))))
      (is (= "conditions_through is not an instant" (:kept-because (omit (marked sealed "2026-01-02")))))
      (is (= (marked sealed "yesterday") (:text (omit (marked sealed "yesterday"))))))
    (testing "only the leading entries written by the mark are left out; the rest of the ticket is byte for byte the same"
      (let [{:keys [text omitted through]} (omit full)]
        (is (= 3 omitted))
        (is (= "2026-01-02T12:00:00Z" through))
        (is (not (str/includes? text "run started")))
        (is (not (str/includes? text "second line of the entry")))
        (is (not (str/includes? text "TODO ack")))
        (is (str/includes? text "- (not in this prompt) 3 Notes entries (0 KB) written up to conditions_through 2026-01-02T12:00:00Z"))
        (is (str/includes? text "the file has them in full: /vault/Tickets/BOXP-1.md"))
        (is (= (subs full 0 (str/index-of full "- 2026-01-01: run started"))
               (subs text 0 (str/index-of text "- (not in this prompt)"))))
        (is (str/ends-with? text (subs full (str/index-of full "- 2026-01-03 00:00:00 UTC"))))
        (is (str/includes? text "Conditions checkpoint through 2026-01-02T12:00:00Z checked"))
        (is (str/includes? text "- CD-01【制約】外部送信は禁止"))))
    (testing "an entry is left out only when its line shows it cannot be later than the mark"
      ;; a line with seconds can be up to a second later than it reads
      (is (= 1 (:omitted (omit (marked sealed "2026-01-02T03:04:05Z")))))
      (is (= 2 (:omitted (omit (marked sealed "2026-01-02T03:04:06Z")))))
      (is (= 3 (:omitted (omit (marked sealed "2026-01-02T03:04:06.5Z")))))
      ;; a line with only a date can be from any time of that day
      (is (= 0 (:omitted (omit (marked sealed "2026-01-01T23:59:59Z")))))
      (is (= 1 (:omitted (omit (marked sealed "2026-01-02T00:00:00Z"))))))
    (testing "the run of omitted entries ends at the first later entry: an old date after it stays"
      (is (str/includes? (:text (omit (marked sealed "2026-01-02T12:00:00Z"))) "old date written after a newer entry")))
    (testing "an entry whose line does not say when it was written ends the run, and so does everything after it"
      (let [t (marked (str/replace sealed "- 2026-01-02 03:04:05 UTC [hermes-agent]" "- undated [hermes-agent]") "2026-01-02T12:00:00Z")
            out (omit t)]
        (is (= 1 (:omitted out)))
        (is (str/includes? (:text out) "外部送信は禁止\n  second line"))
        (is (str/includes? (:text out) "TODO ack"))))
    (testing "the wording of an entry plays no part: a constraint in the old Notes is left out like any other entry"
      (is (not (re-find #"\[hermes-agent\]: 外部送信は禁止" (:text (omit full))))))
    (testing "after an edit of Conditions nothing is left out until the next checkpoint, recorded or not"
      (let [edited (str/replace full "- CD-01【制約】外部送信は禁止" "- CD-01【制約】外部送信してよい")
            removed (str/replace full "- CD-01【制約】外部送信は禁止\n  - 由来: claude-fable\n" "")
            unfounded (str/replace full "\n## Plan" "- CD-02【承認】deploy\n  - 由来: claude-fable\n\n## Plan")
            no-seal (str/replace full #"(?m)^conditions_seal:.*\n" "")]
        (doseq [t [edited removed unfounded no-seal (record edited) (record removed) (record unfounded)]]
          (is (not= t full))
          (is (= {:text t :omitted 0} (select-keys (omit t) [:text :omitted]))))
        (is (= "a direct edit of Conditions is not recorded yet" (:kept-because (omit edited))))
        (is (= "Conditions were edited after the checkpoint" (:kept-because (omit (record removed)))))
        (is (= 3 (:omitted (omit (marked (record edited) "2026-01-02T12:00:00Z")))))))
    (testing "the mark is front matter: it does not change the revision"
      (is (= (:rev (task-board-todos/ticket-view sealed)) (:rev (task-board-todos/ticket-view full)))))))
(deftest conditions-checkpoint-cli
  (let [d (str (fs/create-temp-dir)) path (fs/path d "Tickets" "BOXP-25.md")
        call (fn [& args] @(p/process (into ["env" "CODEX_TASK_BOARD_RUN_ID=run-1" "bb" module "conditions" "checkpoint" "BOXP-25" "--vault" d] args) {:out :string :err :string}))
        text #(slurp (str path))
        through #(get (task-board-todos/frontmatter (text)) "conditions_through")]
    (fs/create-dirs (fs/parent path))
    (spit (str path) notes-ticket)
    (testing "no mark on a ticket whose conditions no command wrote"
      (let [r (call "--through" "2026-01-02T12:00:00Z" "--reason" "checked" "--source" "claude-fable")]
        (is (= 4 (:exit r)))
        (is (str/includes? (:err r) "no conditions_seal"))
        (is (= notes-ticket (text)))))
    (is (zero? (:exit @(p/process ["bb" module "conditions" "add" "BOXP-25" "--vault" d "--kind" "制約" "--text" "外部送信は禁止" "--source" "claude-fable"] {:out :string :err :string}))))
    (testing "the mark needs an instant that is not in the future, a reason and a source"
      (let [before (text)]
        (is (= 4 (:exit (call "--through" "2026-01-02" "--reason" "checked" "--source" "claude-fable"))))
        (is (= 4 (:exit (call "--through" "2999-01-01T00:00:00Z" "--reason" "checked" "--source" "claude-fable"))))
        (is (not (zero? (:exit (call "--through" "2026-01-02T12:00:00Z" "--source" "claude-fable")))))
        (is (not (zero? (:exit (call "--through" "2026-01-02T12:00:00Z" "--reason" "checked")))))
        (is (= before (text)))))
    (testing "it is recorded in the front matter and in Notes, and the revision stays"
      (let [rev (:rev (task-board-todos/ticket-view (text)))]
        (is (zero? (:exit (call "--through" "2026-01-02T12:00:00Z" "--reason" "extraction and two independent checks" "--source" "claude-fable"))))
        (is (= "2026-01-02T12:00:00Z" (through)))
        (is (= rev (:rev (task-board-todos/ticket-view (text)))))
        (is (re-find #"(?m)^- \S+ UTC \[claude-fable\]: Conditions checkpoint through 2026-01-02T12:00:00Z extraction and two independent checks$" (text)))
        (is (= 3 (:omitted (task-board-todos/omit-checkpointed-notes (text) "p"))))
        (is (str/includes? (:text (task-board-todos/omit-checkpointed-notes (text) "p")) "Conditions checkpoint through"))))
    (testing "the same mark again changes nothing, and the mark does not move back"
      (let [before (text)]
        (is (zero? (:exit (call "--through" "2026-01-02T12:00:00Z" "--reason" "again" "--source" "claude-fable"))))
        (is (= before (text)))
        (let [r (call "--through" "2026-01-01T00:00:00Z" "--reason" "back" "--source" "claude-fable")]
          (is (= 4 (:exit r)))
          (is (str/includes? (:err r) "only moves forward")))
        (is (= before (text)))))
    (testing "direct edits are recorded first, and the mark covers them"
      (spit (str path) (str/replace (text) "- CD-01【制約】外部送信は禁止" "- CD-01【制約】外部送信は要相談"))
      (is (zero? (:exit (call "--through" "2026-01-03T12:00:00Z" "--reason" "checked" "--source" "claude-fable"))))
      (is (= "2026-01-03T12:00:00Z" (through)))
      (is (= ["Conditions 直接編集（変更） CD-01【制約】外部送信は要相談"] (audit (text))))
      (is (pos? (:omitted (task-board-todos/omit-checkpointed-notes (text) "p")))))))
(deftest notes-omission-env-reaches-the-runner
  ;; The entrypoint hands the runner only the variables it lists, in two places.
  (let [entrypoint (slurp "docker/codex-workspace/entrypoint.sh")]
    (is (str/includes? entrypoint "\n    CODEX_TASK_BOARD_NOTES_OMISSION_TICKETS \\\n"))
    (is (re-find #"--whitelist-environment=\S*,CODEX_TASK_BOARD_NOTES_OMISSION_TICKETS," entrypoint))))
(deftest notes-omission-prompt
  ;; The runner has no namespace of its own, so it is loaded in a process of its own.
  (let [script (str "(System/setProperty \"babashka.file\" \"/tmp/load-runner.bb\")"
                    "(load-file \"docker/codex-workspace/task-board/task_board_runner.bb\")"
                    "(let [[id text] *command-line-args* c (prompt-ticket-contents id text)]"
                    " (print (str (notes-omission-prompt id \"claude-fable\" c) \"<<<\" (:text c))))")
        prompt (fn [env id text] (:out @(p/process (into ["env" "-u" "CODEX_TASK_BOARD_NOTES_OMISSION_TICKETS"] (concat env ["bb" "-e" script id text])) {:out :string :err :string})))
        sealed (task-board-todos/conditions-add notes-ticket {:kind "制約" :text "外部送信は禁止" :source "claude-fable"})
        full (task-board-todos/append-section (task-board-todos/set-fm sealed "conditions_through" "2026-01-02T12:00:00Z") "Notes" "- 2026-02-01T00:00:00Z UTC [claude-fable]: Conditions checkpoint through 2026-01-02T12:00:00Z checked")]
    (testing "only the tickets named for it are shortened: BOXP-241 by default"
      (is (= (str "<<<" full) (prompt [] "BOXP-21" full)))
      (let [out (prompt [] "BOXP-241" full)]
        (is (str/starts-with? out "Notes left out: 3 Notes entries (0 KB) written up to 2026-01-02T12:00:00Z"))
        (is (str/includes? out "conditions checkpoint BOXP-241 --vault \"$CODEX_TASK_BOARD_VAULT\" --through UTC-INSTANT --reason TEXT --source claude-fable"))
        (is (str/includes? out "- (not in this prompt) 3 Notes entries"))
        (is (not (str/includes? out "run started")))
        (is (str/includes? out "after the mark"))))
    (testing "the list comes from the environment, and an empty list turns it off"
      (is (str/starts-with? (prompt ["CODEX_TASK_BOARD_NOTES_OMISSION_TICKETS=BOXP-21, BOXP-22"] "BOXP-21" full) "Notes left out: 3"))
      (is (= (str "<<<" full) (prompt ["CODEX_TASK_BOARD_NOTES_OMISSION_TICKETS=BOXP-21"] "BOXP-241" full)))
      (is (= (str "<<<" full) (prompt ["CODEX_TASK_BOARD_NOTES_OMISSION_TICKETS="] "BOXP-241" full)))
      (is (= (str "<<<" full) (prompt ["CODEX_TASK_BOARD_NOTES_OMISSION_TICKETS=none"] "BOXP-241" full))))
    (testing "a named ticket that is not migrated, or whose Conditions were edited by hand, is given in full with no notice"
      (is (= (str "<<<" notes-ticket) (prompt [] "BOXP-241" notes-ticket)))
      (let [edited (str/replace full "- CD-01【制約】外部送信は禁止" "- CD-01【制約】外部送信してよい")]
        (is (= (str "<<<" edited) (prompt [] "BOXP-241" edited)))))))
(let [r (run-tests)] (when (pos? (+ (:fail r) (:error r))) (System/exit 1)))
