#!/usr/bin/env bb
;; BOXP-1109: publication gate. Expected values come from
;; Projects/task-board-publication-gate/spec.md (Obsidian vault), not from the
;; implementation. All data is synthetic: a local bare remote, a fake reviewer
;; and a fake gh. Run from the repository root.
(require '[clojure.test :refer [deftest is testing run-tests]] '[clojure.string :as str]
         '[babashka.fs :as fs] '[babashka.process :as p] '[cheshire.core :as json])

(def root (str (fs/absolutize ".")))
(def gate (str (fs/path root "docker/codex-workspace/task-board/publication_gate.bb")))
(def hooks-dir (str (fs/path root "docker/codex-workspace/task-board/publication-hooks")))
(def shim (str (fs/path root "docker/codex-workspace/task-board/publication-bin/gh")))

(load-file gate)
(alias 'pg 'publication-gate)

(def marker "SYNTHETIC-NONPUBLIC-MARKER")
(def fake-token (str "ghp_" (apply str (repeat 36 "a"))))

;; ---------------------------------------------------------------------------
;; Fixtures

(defn tmp [] (str (fs/create-temp-dir {:prefix "pubgate-test-"})))

(defn fake-reviewer
  "A reviewer that saves its input, counts calls, and blocks when it sees the marker."
  [dir]
  (let [path (str (fs/path dir "reviewer.sh"))]
    (spit path (str "#!/bin/sh\n"
                    "cat > \"" dir "/review-input-$$.txt\"\n"
                    "echo x >> \"" dir "/review-count\"\n"
                    "if grep -q '" marker "' \"" dir "/review-input-$$.txt\"; then\n"
                    "  echo 'PUBLICATION_RESULT: blocked'\n"
                    "  echo 'PUBLICATION_FINDING: commit | synthetic non-public marker'\n"
                    "else\n"
                    "  echo 'PUBLICATION_RESULT: publishable'\n"
                    "fi\n"))
    (fs/set-posix-file-permissions path "rwxr-xr-x")
    (str "sh " path)))

(defn review-count [dir]
  (let [f (fs/path dir "review-count")]
    (if (fs/exists? f) (count (str/split-lines (slurp (str f)))) 0)))

(defn review-inputs [dir]
  (str/join "\n" (map #(slurp (str %)) (fs/glob dir "review-input-*.txt"))))

(defn fake-gh
  "A real-gh stand-in: answers repo view with `visibility`, records other calls
  (args and the content of a --body-file) to calls.log."
  [dir visibility]
  (let [path (str (fs/path dir "real-gh"))]
    (spit path (str "#!/bin/sh\n"
                    "if [ \"$1\" = repo ] && [ \"$2\" = view ]; then\n"
                    "  case \"$*\" in *nameWithOwner*) echo '{\"nameWithOwner\":\"example/project\",\"visibility\":\"" visibility "\"}';;\n"
                    "  *) echo " visibility ";; esac; exit 0\n"
                    "fi\n"
                    "echo \"ARGS $*\" >> \"" dir "/calls.log\"\n"
                    "prev=''\n"
                    "for a in \"$@\"; do\n"
                    "  if [ \"$prev\" = --body-file ]; then echo \"BODY $(cat \"$a\")\" >> \"" dir "/calls.log\"; fi\n"
                    "  prev=$a\n"
                    "done\n"))
    (fs/set-posix-file-permissions path "rwxr-xr-x")
    path))

(defn base-env [dir & {:keys [reviewer visibility context?] :or {visibility "PUBLIC" context? true}}]
  (let [state (str (fs/path dir "state"))]
    (fs/create-dirs state)
    (when context? (spit (str (fs/path state "context.md")) "# Synthetic ticket\n\n## Summary\n\nSynthetic context.\n"))
    {"GIT_CONFIG_COUNT" "1" "GIT_CONFIG_KEY_0" "core.hooksPath" "GIT_CONFIG_VALUE_0" hooks-dir
     "GIT_AUTHOR_NAME" "Test" "GIT_AUTHOR_EMAIL" "test@example.invalid"
     "GIT_COMMITTER_NAME" "Test" "GIT_COMMITTER_EMAIL" "test@example.invalid"
     "CODEX_TASK_BOARD_PUBLICATION_DIR" state
     "CODEX_TASK_BOARD_PUBLICATION_REVIEWER" (or reviewer (fake-reviewer dir))
     "CODEX_TASK_BOARD_PUBLICATION_REAL_GH" (fake-gh dir visibility)}))

(defn sh [env dir & args]
  @(p/process (vec args) {:dir dir :extra-env env :out :string :err :string :in ""}))

(defn repo-with-remote
  "A work repo whose origin is a bare repo with one published commit on main."
  [dir env]
  (let [remote (str (fs/path dir "remote.git")) work (str (fs/path dir "work"))]
    (sh env dir "git" "init" "-q" "--bare" "-b" "main" remote)
    (sh env dir "git" "init" "-q" "-b" "main" work)
    (sh env work "git" "remote" "add" "origin" remote)
    (spit (str (fs/path work "README.md")) "base\n")
    (sh env work "git" "add" "-A")
    (sh env work "git" "commit" "-q" "-m" "base")
    ;; The base is already public: push it without the gate.
    (sh (dissoc env "GIT_CONFIG_COUNT") work "git" "push" "-q" "origin" "main")
    (sh env work "git" "fetch" "-q" "origin")
    {:remote remote :work work}))

(defn commit! [env work file text msg]
  (spit (str (fs/path work file)) text)
  (sh env work "git" "add" "-A")
  (sh env work "git" "commit" "-q" "-m" msg))

(defn remote-ref [env dir remote ref]
  (str/trim (:out (sh env dir "git" "ls-remote" remote ref))))

;; ---------------------------------------------------------------------------
;; Rule 4: the reviewer's answer

(deftest classify-review-follows-rule-4
  (is (= :publishable (:verdict (pg/classify-review "PUBLICATION_RESULT: publishable"))))
  (is (= :blocked (:verdict (pg/classify-review "PUBLICATION_RESULT: blocked\nPUBLICATION_FINDING: a.md:1 | schedule"))))
  (testing "anything else is undecidable (not sent)"
    (is (= :invalid (:verdict (pg/classify-review ""))))
    (is (= :invalid (:verdict (pg/classify-review "looks fine"))))
    (is (= :invalid (:verdict (pg/classify-review "PUBLICATION_RESULT: publishable\nPUBLICATION_RESULT: blocked"))))
    (is (= :invalid (:verdict (pg/classify-review "PUBLICATION_RESULT: blocked"))))
    (is (= :invalid (:verdict (pg/classify-review "PUBLICATION_RESULT: blocked\nPUBLICATION_FINDING: no separator"))))
    (is (= :invalid (:verdict (pg/classify-review "PUBLICATION_RESULT: publishable\nPUBLICATION_FINDING: a | b"))))))

;; ---------------------------------------------------------------------------
;; Rule 3: which gh calls are reviewed, passed or refused

(deftest gh-decision-follows-rule-3
  (let [action #(:action (pg/gh-decision %))]
    (testing "reviewed"
      (is (= :review (action ["pr" "create" "--title" "t" "--body-file" "pr.md"])))
      (is (= :review (action ["pr" "create" "-t" "t" "-b" "body" "--draft"])))
      (is (= :review (action ["pr" "edit" "12" "--body-file=pr.md"])))
      (is (= :review (action ["pr" "comment" "12" "--body" "x"])))
      (is (= :review (action ["pr" "review" "12" "--comment" "-b" "x"])))
      (is (= :review (action ["issue" "create" "--title" "t" "--body" "b"])))
      (is (= :review (action ["issue" "comment" "3" "-F" "-"]))))
    (testing "undecidable text is refused"
      (is (= :refuse (action ["pr" "create" "--fill"])))
      (is (= :refuse (action ["pr" "create" "--title" "t" "--body" "b" "--web"])))
      (is (= :refuse (action ["pr" "create" "--title" "t"])))
      (is (= :refuse (action ["pr" "comment" "12" "--editor"])))
      (is (= :refuse (action ["api" "-X" "PATCH" "repos/o/r/pulls/1" "-f" "body=x"])))
      (is (= :refuse (action ["api" "repos/o/r/issues/1/comments" "-f" "body=x"])))
      (is (= :refuse (action ["api" "repos/o/r/pulls/1" "--input" "b.json"])))
      (is (= :refuse (action ["api" "graphql" "-f" "query=mutation { x }"])))
      (is (= :refuse (action ["gist" "create" "a.txt"])))
      (is (= :refuse (action ["release" "create" "v1"]))))
    (testing "passed without review"
      (is (= :pass (action ["pr" "view" "12" "--json" "title"])))
      (is (= :pass (action ["pr" "edit" "12" "--add-label" "x"])))
      (is (= :pass (action ["pr" "review" "12" "--approve"])))
      (is (= :pass (action ["pr" "merge" "12" "--squash"])))
      (is (= :pass (action ["api" "repos/o/r/pulls/1"])))
      (is (= :pass (action ["api" "-X" "GET" "search/issues" "-f" "q=x"])))
      (is (= :pass (action ["api" "graphql" "-f" "query=query { viewer { login } }"]))))))

;; ---------------------------------------------------------------------------
;; Rule 8: Bash guard

(deftest bash-guard-follows-rule-8
  (is (pg/bypass-reason "git push --no-verify origin x"))
  (is (pg/bypass-reason "git -c core.hooksPath=/dev/null push"))
  (is (pg/bypass-reason "GIT_CONFIG_COUNT=0 git push"))
  (is (pg/bypass-reason "env -u GIT_CONFIG_COUNT git push"))
  (is (pg/bypass-reason "CODEX_TASK_BOARD_PUBLICATION_REVIEWER=true git push"))
  (is (pg/bypass-reason "/usr/local/bin/gh pr create --fill"))
  (is (nil? (pg/bypass-reason "git push origin HEAD")))
  (is (nil? (pg/bypass-reason "gh pr create --title t --body-file pr.md")))
  (is (nil? (pg/bypass-reason "git commit -m x && gh pr view 1")))
  (let [out (:out @(p/process ["bb" gate "bash-guard"]
                              {:in (json/generate-string {:tool_input {:command "git push --no-verify"}}) :out :string}))]
    (is (= "deny" (get-in (json/parse-string out true) [:hookSpecificOutput :permissionDecision]))))
  (is (str/blank? (:out @(p/process ["bb" gate "bash-guard"]
                                    {:in (json/generate-string {:tool_input {:command "git status"}}) :out :string})))))

;; ---------------------------------------------------------------------------
;; Rules 2, 4, 6, 7: push

(deftest push-with-nonpublic-intermediate-commit-is-not-sent
  (let [dir (tmp) env (base-env dir) {:keys [remote work]} (repo-with-remote dir env)]
    (sh env work "git" "checkout" "-q" "-b" "feature")
    (commit! env work "a.md" "draft\n" (str "wip: " marker))
    (commit! env work "a.md" "clean\n" "clean up")
    (let [r (sh env work "git" "push" "origin" "feature")]
      (is (not (zero? (:exit r))) "the push fails")
      (is (str/includes? (:err r) "NOT sent"))
      (is (str/includes? (:err r) "synthetic non-public marker") "the finding is shown to the agent")
      (is (= "" (remote-ref env dir remote "refs/heads/feature")) "nothing reached the remote")
      (is (str/includes? (review-inputs dir) (str "wip: " marker)) "the intermediate commit message was reviewed"))
    (testing "the log records no content"
      (let [log (slurp (str (fs/path dir "state" "log.jsonl")))]
        (is (not (str/includes? log marker)))
        (is (str/includes? log "\"blocked\""))))
    (testing "after rewriting the unpublished commits, the push goes through"
      (sh env work "git" "reset" "-q" "--soft" "main")
      (sh env work "git" "commit" "-q" "-m" "clean change")
      (let [r (sh env work "git" "push" "origin" "feature")]
        (is (zero? (:exit r)) (:err r))
        (is (not= "" (remote-ref env dir remote "refs/heads/feature")))))))

(deftest same-content-is-not-reviewed-twice-and-changed-content-is
  (let [dir (tmp) env (base-env dir) {:keys [remote work]} (repo-with-remote dir env)]
    (sh env work "git" "checkout" "-q" "-b" "feature")
    (commit! env work "a.md" "one\n" "one")
    (is (zero? (:exit (sh env work "git" "push" "-q" "origin" "feature"))))
    (is (= 1 (review-count dir)))
    (testing "deleting the remote branch is not reviewed"
      (is (zero? (:exit (sh env work "git" "push" "-q" "origin" ":feature"))))
      (is (= 1 (review-count dir))))
    (testing "the same content again uses the recorded approval"
      (sh env work "git" "update-ref" "-d" "refs/remotes/origin/feature")
      (is (zero? (:exit (sh env work "git" "push" "-q" "origin" "feature"))))
      (is (= 1 (review-count dir))))
    (testing "one more commit is reviewed"
      (commit! env work "a.md" "two\n" "two")
      (is (zero? (:exit (sh env work "git" "push" "-q" "origin" "feature"))))
      (is (= 2 (review-count dir))))
    (testing "no new commit: nothing to review"
      (is (zero? (:exit (sh env work "git" "push" "-q" "origin" "feature"))))
      (is (= 2 (review-count dir))))
    (is (some? remote))))

(deftest secret-values-are-redacted-before-review
  (let [dir (tmp) env (base-env dir) {:keys [work]} (repo-with-remote dir env)]
    (sh env work "git" "checkout" "-q" "-b" "feature")
    (commit! env work "config.txt" (str "value " fake-token "\n") "add config")
    (sh env work "git" "push" "-q" "origin" "feature")
    (is (pos? (review-count dir)))
    (is (not (str/includes? (review-inputs dir) fake-token)))
    (is (str/includes? (review-inputs dir) "[REDACTED]"))))

(deftest undecidable-pushes-are-not-sent
  (testing "reviewer timeout"
    (let [dir (tmp) env (assoc (base-env dir :reviewer "sleep 5") "CODEX_TASK_BOARD_PUBLICATION_TIMEOUT_SECONDS" "1")
          {:keys [remote work]} (repo-with-remote dir env)]
      (sh env work "git" "checkout" "-q" "-b" "feature")
      (commit! env work "a.md" "x\n" "x")
      (let [r (sh env work "git" "push" "origin" "feature")]
        (is (not (zero? (:exit r))))
        (is (str/includes? (:err r) "timeout"))
        (is (= "" (remote-ref env dir remote "refs/heads/feature"))))))
  (testing "malformed reviewer answer"
    (let [dir (tmp) env (base-env dir :reviewer "echo ok")
          {:keys [remote work]} (repo-with-remote dir env)]
      (sh env work "git" "checkout" "-q" "-b" "feature")
      (commit! env work "a.md" "x\n" "x")
      (is (not (zero? (:exit (sh env work "git" "push" "origin" "feature")))))
      (is (= "" (remote-ref env dir remote "refs/heads/feature")))))
  (testing "missing task context"
    (let [dir (tmp) env (base-env dir :context? false)
          {:keys [remote work]} (repo-with-remote dir env)]
      (sh env work "git" "checkout" "-q" "-b" "feature")
      (commit! env work "a.md" "x\n" "x")
      (is (not (zero? (:exit (sh env work "git" "push" "origin" "feature")))))
      (is (= 0 (review-count dir)))
      (is (= "" (remote-ref env dir remote "refs/heads/feature")))))
  (testing "over the size limit"
    (let [dir (tmp) env (assoc (base-env dir) "CODEX_TASK_BOARD_PUBLICATION_MAX_BYTES" "200")
          {:keys [remote work]} (repo-with-remote dir env)]
      (sh env work "git" "checkout" "-q" "-b" "feature")
      (commit! env work "a.md" (apply str (repeat 400 "y")) "big")
      (is (not (zero? (:exit (sh env work "git" "push" "origin" "feature")))))
      (is (= "" (remote-ref env dir remote "refs/heads/feature")))))
  (testing "tag push"
    (let [dir (tmp) env (base-env dir) {:keys [remote work]} (repo-with-remote dir env)]
      (sh env work "git" "tag" "-a" "v1" "-m" "release")
      (is (not (zero? (:exit (sh env work "git" "push" "origin" "v1")))))
      (is (= "" (remote-ref env dir remote "refs/tags/v1"))))))

(deftest private-repository-is-not-reviewed
  ;; Rule 5 needs a GitHub remote URL; the hook is called directly (no network).
  (doseq [[visibility reviews] [["PRIVATE" 0] ["PUBLIC" 1] ["INTERNAL" 1]]]
    (let [dir (tmp) env (base-env dir :visibility visibility) {:keys [work]} (repo-with-remote dir env)]
      (commit! env work "a.md" (str "x " marker "\n") "x")
      (let [sha (str/trim (:out (sh env work "git" "rev-parse" "HEAD")))
            r @(p/process ["bb" gate "pre-push" "origin" "git@github.com:example/project.git"]
                          {:dir work :extra-env env :out :string :err :string
                           :in (str "refs/heads/main " sha " refs/heads/main 0000000000000000000000000000000000000000\n")})]
        (is (= (if (zero? reviews) 0 1) (:exit r)) visibility)
        (is (= reviews (review-count dir)) visibility)))))

(deftest repository-hooks-still-run
  (let [dir (tmp) env (base-env dir) {:keys [remote work]} (repo-with-remote dir env)
        hook (str (fs/path work ".git" "hooks" "pre-push"))
        commit-hook (str (fs/path work ".git" "hooks" "pre-commit"))]
    (spit hook (str "#!/bin/sh\necho ran > \"" dir "/own-pre-push\"\nexit 0\n"))
    (spit commit-hook (str "#!/bin/sh\necho ran > \"" dir "/own-pre-commit\"\nexit 0\n"))
    (fs/set-posix-file-permissions hook "rwxr-xr-x")
    (fs/set-posix-file-permissions commit-hook "rwxr-xr-x")
    (sh env work "git" "checkout" "-q" "-b" "feature")
    (commit! env work "a.md" "x\n" "x")
    (is (fs/exists? (fs/path dir "own-pre-commit")))
    (is (zero? (:exit (sh env work "git" "push" "-q" "origin" "feature"))))
    (is (fs/exists? (fs/path dir "own-pre-push")))
    (testing "a refusing repository hook still stops the push after the gate passes"
      (spit hook "#!/bin/sh\nexit 1\n")
      (commit! env work "a.md" "y\n" "y")
      (is (not (zero? (:exit (sh env work "git" "push" "-q" "origin" "feature")))))
      (is (some? remote)))))

;; ---------------------------------------------------------------------------
;; Rules 3, 5, 6: gh shim

(deftest gh-shim-reviews-and-sends-the-reviewed-copy
  (let [dir (tmp) env (base-env dir) body (str (fs/path dir "pr.md"))
        calls (fn [] (let [f (fs/path dir "calls.log")] (if (fs/exists? f) (slurp (str f)) "")))]
    (spit body "Synthetic PR body.\n")
    (let [r (sh env dir shim "pr" "create" "--title" "Add x" "--body-file" body)]
      (is (zero? (:exit r)) (:err r))
      (is (str/includes? (calls) "ARGS pr create --title Add x --body-file"))
      (is (str/includes? (calls) "BODY Synthetic PR body."))
      (is (not (str/includes? (calls) (str "--body-file " body))) "the reviewed copy is sent, not the original")
      (is (= 1 (review-count dir))))
    (testing "the same text again is not reviewed"
      (is (zero? (:exit (sh env dir shim "pr" "edit" "9" "--title" "Add x" "--body-file" body))))
      (is (= 2 (review-count dir)) "edit is another kind of call: reviewed once"))
    (is (zero? (:exit (sh env dir shim "pr" "edit" "9" "--title" "Add x" "--body-file" body))))
    (is (= 2 (review-count dir)))
    (testing "non-public text is not sent"
      (spit body (str "Body with " marker "\n"))
      (let [before (calls) r (sh env dir shim "pr" "edit" "9" "--body-file" body)]
        (is (not (zero? (:exit r))))
        (is (= before (calls)) "the real gh was not called")))
    (testing "--fill is refused without calling gh"
      (let [before (calls)]
        (is (not (zero? (:exit (sh env dir shim "pr" "create" "--fill")))))
        (is (= before (calls)))))
    (testing "other gh calls pass through"
      (is (zero? (:exit (sh env dir shim "pr" "view" "9"))))
      (is (str/includes? (calls) "ARGS pr view 9")))))

(deftest gh-shim-private-repository-is-not-reviewed
  (let [dir (tmp) env (base-env dir :visibility "PRIVATE")]
    (is (zero? (:exit (sh env dir shim "pr" "create" "--title" "t" "--body" (str "x " marker)))))
    (is (= 0 (review-count dir)))))

;; ---------------------------------------------------------------------------
;; Rule 1: runner wiring

(System/setProperty "babashka.file" "/tmp/load-runner.bb")
(load-file "docker/codex-workspace/task-board/task_board_runner.bb")

(deftest runner-environment-follows-rule-1
  (let [e (publication-gate-env {"PATH" "/usr/bin" "GIT_CONFIG_COUNT" "2"} "/run/x/publication-gate" ["--model" "m"])]
    (is (= "3" (get e "GIT_CONFIG_COUNT")) "appended after existing entries")
    (is (= "core.hooksPath" (get e "GIT_CONFIG_KEY_2")))
    (is (str/ends-with? (get e "GIT_CONFIG_VALUE_2") "/publication-hooks"))
    (is (re-matches #".*/publication-bin:/usr/bin" (get e "PATH")))
    (is (= "/run/x/publication-gate" (get e "CODEX_TASK_BOARD_PUBLICATION_DIR")))
    (is (= ["--model" "m"] (json/parse-string (get e "CODEX_TASK_BOARD_PUBLICATION_REVIEW_ARGS")))))
  (is (= "1" (get (publication-gate-env {"PATH" "/usr/bin"} "/d" []) "GIT_CONFIG_COUNT")))
  (is (str/includes? (publication-gate-prompt) "Publication gate")))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
