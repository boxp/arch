#!/usr/bin/env bb
;; BOXP-1109: the normal code review runs before push. Expected values come from
;; Projects/task-board-prepush-review/spec.md (Obsidian vault), not from the
;; implementation. All data is synthetic: a local bare remote, a fake codex, a
;; fake gh and a throwaway vault. The review service runs in its own bb process
;; (as inside the runner) with the synthetic environment. Run from the repository root.
(require '[clojure.test :refer [deftest is testing run-tests]] '[clojure.string :as str]
         '[babashka.fs :as fs] '[babashka.process :as p] '[cheshire.core :as json] '[clojure.edn :as edn])

(def repo-root (str (fs/absolutize ".")))
(def hook-script (str (fs/path repo-root "docker/codex-workspace/task-board/prepush_review.bb")))
(def hooks-dir (str (fs/path repo-root "docker/codex-workspace/task-board/prepush-hooks")))
(def shim (str (fs/path repo-root "docker/codex-workspace/task-board/prepush-bin/gh")))

(load-file hook-script)
(alias 'pr 'prepush-review)

(def p0-marker "SYNTHETIC-P0-DEFECT")
(def p2-marker "SYNTHETIC-P2-NOTE")

;; ---------------------------------------------------------------------------
;; Fixtures

(defn tmp [] (str (fs/create-temp-dir {:prefix "prepush-test-"})))

(defn script! [path text]
  (spit path text)
  (fs/set-posix-file-permissions path "rwxr-xr-x")
  path)

(defn fake-bin
  "A bin dir with a fake codex (the normal review: P0 on the P0 marker, P2 on the
  P2 marker, clean otherwise; CODEX_FAKE=fail|garbage for broken reviews) and a
  fake gh (no open PR, repo view, compare, other calls logged)."
  [dir]
  (let [bin (str (fs/path dir "bin"))]
    (fs/create-dirs bin)
    (script! (str (fs/path bin "codex"))
             (str "#!/bin/sh\n"
                  "out=''; prev=''\n"
                  "for a in \"$@\"; do [ \"$prev\" = --output-last-message ] && out=$a; prev=$a; done\n"
                  ;; Without --output-last-message (pre-push reviews) the verdict is
                  ;; only in the --json events on stdout, as codex exec prints it.
                  "if [ -z \"$out\" ]; then out=\"" dir "/last-$$.txt\"; trap 'emit' EXIT; fi\n"
                  "emit() { [ -f \"$out\" ] && jq -Rsc '{type:\"item.completed\",item:{type:\"agent_message\",text:.}}' < \"$out\"; rm -f \"$out\"; }\n"
                  "in=\"" dir "/review-input-$$.txt\"\n"
                  "cat > \"$in\"\n"
                  "echo x >> \"" dir "/review-count\"\n"
                  "case \"$CODEX_FAKE\" in fail) exit 1;; garbage) echo 'looks fine' > \"$out\"; exit 0;;\n"
                  "  unverified) printf 'CODEX_REVIEW_RESULT: clean\\nCODEX_REVIEW_UNVERIFIED: a.md | could not confirm whether this may be published\\n' > \"$out\"; exit 0;; esac\n"
                  "if grep -q '" p0-marker "' \"$in\"; then\n"
                  "  printf 'CODEX_REVIEW_RESULT: issues\\nCODEX_REVIEW_FINDING: P0 | a.md:1 | synthetic blocking defect\\n' > \"$out\"\n"
                  "elif grep -q '" p2-marker "' \"$in\"; then\n"
                  "  printf 'CODEX_REVIEW_RESULT: issues\\nCODEX_REVIEW_FINDING: P2 | a.md:1 | synthetic note detect: x fix: y\\n' > \"$out\"\n"
                  "else echo 'CODEX_REVIEW_RESULT: clean' > \"$out\"; fi\n"))
    (script! (str (fs/path bin "gh"))
             (str "#!/bin/sh\n"
                  "case \"$1 $2\" in\n"
                  "  'pr list') echo '[]'; exit 0;;\n"
                  "  'repo view') case \"$*\" in *nameWithOwner*) echo '{\"nameWithOwner\":\"example/project\"}';; *defaultBranchRef*) echo '{\"defaultBranchRef\":{\"name\":\"main\"}}';; *) echo PUBLIC;; esac; exit 0;;\n"
                  "esac\n"
                  "echo \"ARGS $*\" >> \"" dir "/calls.log\"\n"
                  "prev=''\n"
                  "for a in \"$@\"; do\n"
                  "  if [ \"$prev\" = --body-file ]; then echo \"BODY $(cat \"$a\")\" >> \"" dir "/calls.log\"; fi\n"
                  "  prev=$a\n"
                  "done\n"))
    bin))

(defn base-env [dir]
  (let [bin (fake-bin dir)
        vault (str (fs/path dir "vault"))
        run-dir (str (fs/path dir "root" "runs" "BOXP-1" "run-1"))]
    (fs/create-dirs (fs/path vault "Tickets"))
    (fs/create-dirs run-dir)
    (spit (str (fs/path vault "Tickets" "BOXP-1.md"))
          "---\nid: BOXP-1\n---\n\n# BOXP-1: Synthetic ticket\n\n## Summary\n\nSynthetic summary.\n\n## Acceptance Criteria\n\n- [ ] synthetic criterion\n\n## Notes\n\n- synthetic note\n")
    {"PATH" (str bin ":" (System/getenv "PATH"))
     "GIT_CONFIG_COUNT" "1" "GIT_CONFIG_KEY_0" "core.hooksPath" "GIT_CONFIG_VALUE_0" hooks-dir
     "GIT_AUTHOR_NAME" "Test" "GIT_AUTHOR_EMAIL" "test@example.invalid"
     "GIT_COMMITTER_NAME" "Test" "GIT_COMMITTER_EMAIL" "test@example.invalid"
     "CODEX_TASK_BOARD_VAULT" vault
     "CODEX_TASK_BOARD_ROOT" (str (fs/path dir "root"))
     "CODEX_TASK_BOARD_PREPUSH_RUN_DIR" run-dir
     "CODEX_TASK_BOARD_PREPUSH_TICKET" "BOXP-1"
     "CODEX_TASK_BOARD_PREPUSH_REAL_GH" (str (fs/path bin "gh"))
     "CODEX_TASK_BOARD_REVIEW_CRITERIA" ""}))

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
    ;; The base is already public: push it without the hook.
    (sh (dissoc env "GIT_CONFIG_COUNT") work "git" "push" "-q" "origin" "main")
    (sh env work "git" "fetch" "-q" "origin")
    {:remote remote :work work}))

(defn commit! [env work file text msg]
  (spit (str (fs/path work file)) text)
  (sh env work "git" "add" "-A")
  (sh env work "git" "commit" "-q" "-m" msg))

(defn remote-ref [env dir remote ref]
  (str/trim (:out (sh env dir "git" "ls-remote" remote ref))))

(defn review-count [dir]
  (let [f (fs/path dir "review-count")]
    (if (fs/exists? f) (count (str/split-lines (slurp (str f)))) 0)))

(defn review-inputs [dir]
  (str/join "\n" (map #(slurp (str %)) (fs/glob dir "review-input-*.txt"))))

(defn log-entries
  "The review service log (observation only; passes live in the service memory)."
  [env]
  (let [f (fs/path (get env "CODEX_TASK_BOARD_PREPUSH_RUN_DIR") "prepush-review" "log.jsonl")]
    (if (fs/exists? f) (mapv #(json/parse-string % true) (str/split-lines (slurp (str f)))) [])))

(def runner-path (str (fs/path repo-root "docker/codex-workspace/task-board/task_board_runner.bb")))

(defn start-service!
  "The runner review service for the run directory of `env`, in its own bb
  process with that environment (as the runner hosts it during an agent run)."
  [env]
  (let [boot (str (fs/path (tmp) "service.bb"))
        marker (fs/path (get env "CODEX_TASK_BOARD_PREPUSH_RUN_DIR") "prepush-review" "service")]
    (spit boot (str "(System/setProperty \"babashka.file\" \"/tmp/load-runner.bb\")\n"
                    "(load-file " (pr-str runner-path) ")\n"
                    "(start-prepush-review-service! (System/getenv \"CODEX_TASK_BOARD_PREPUSH_RUN_DIR\") \"BOXP-1\")\n"
                    "@(promise)\n"))
    (let [proc (p/process ["bb" boot] {:extra-env env :out :inherit :err :inherit :dir repo-root})]
      (loop [n 0] (when (and (not (fs/exists? marker)) (< n 400)) (Thread/sleep 100) (recur (inc n))))
      proc)))

(defn stop-service! [env proc]
  (p/destroy-tree proc)
  (fs/delete-if-exists (fs/path (get env "CODEX_TASK_BOARD_PREPUSH_RUN_DIR") "prepush-review" "service")))

(defmacro with-service [env & body]
  `(let [env# ~env proc# (start-service! env#)]
     (try ~@body (finally (stop-service! env# proc#)))))

;; ---------------------------------------------------------------------------
;; Rules 2-4: push is reviewed by the normal review first

(defn head-of [env work] (str/trim (:out (sh env work "git" "rev-parse" "HEAD"))))

(deftest p0-finding-stops-the-push-and-the-rewritten-version-is-reviewed-again
  (let [dir (tmp) env (base-env dir) {:keys [remote work]} (repo-with-remote dir env)]
    (with-service env
      (sh env work "git" "checkout" "-q" "-b" "feature")
      (commit! env work "a.md" (str "draft " p0-marker "\n") "draft")
      (commit! env work "b.md" "more\n" "more")
      (let [r (sh env work "git" "push" "origin" "feature")]
        (is (not (zero? (:exit r))) "the push fails")
        (is (str/includes? (:err r) "NOT sent"))
        (is (str/includes? (:err r) "synthetic blocking defect") "the finding is shown to the agent")
        (is (= "" (remote-ref env dir remote "refs/heads/feature")) "nothing reached the remote"))
      (testing "the review is the normal review: same prompt head, ticket context, commit messages and diff"
        (let [in (review-inputs dir)]
          (is (str/starts-with? in "CODEX_REVIEW_GATE\n"))
          (is (str/includes? in "S1 credentials, personal or private content") "v3 stop criteria, non-public information included")
          (is (str/includes? in "TASK CONTEXT (from the Task Board ticket BOXP-1"))
          (is (str/includes? in "=== Commit messages this push publishes"))
          (is (str/includes? in "=== Change of each commit this push publishes"))
          (is (str/includes? in "draft"))
          (is (str/includes? in "+more"))))
      (testing "a fix commit on top still publishes the defect in the intermediate commit: refused"
        (commit! env work "a.md" "fixed\n" "fix")
        (is (not (zero? (:exit (sh env work "git" "push" "origin" "feature")))))
        (is (= "" (remote-ref env dir remote "refs/heads/feature"))))
      (testing "after rewriting the unpublished commits, the new version is reviewed again and goes through"
        (sh env work "git" "reset" "-q" "--soft" "main")
        (sh env work "git" "commit" "-q" "-m" "feature")
        (let [n (review-count dir) r (sh env work "git" "push" "origin" "feature")]
          (is (zero? (:exit r)) (:err r))
          (is (= (inc n) (review-count dir)) "the new version was reviewed")
          (is (= (head-of env work) (first (str/split (remote-ref env dir remote "refs/heads/feature") #"\s"))))
          (is (= ["push" true] ((juxt :kind :ok) (last (log-entries env))))))))))

(deftest a-defect-only-in-an-intermediate-commit-is-reviewed
  (testing "in the message"
    (let [dir (tmp) env (base-env dir) {:keys [remote work]} (repo-with-remote dir env)]
      (with-service env
        (sh env work "git" "checkout" "-q" "-b" "feature")
        (commit! env work "a.md" "x\n" (str "wip " p0-marker))
        (commit! env work "a.md" "y\n" "clean")
        (is (not (zero? (:exit (sh env work "git" "push" "origin" "feature")))))
        (is (= "" (remote-ref env dir remote "refs/heads/feature"))))))
  (testing "in a file added and removed again (the final diff is empty)"
    (let [dir (tmp) env (base-env dir) {:keys [remote work]} (repo-with-remote dir env)]
      (with-service env
        (sh env work "git" "checkout" "-q" "-b" "feature")
        (commit! env work "secret.md" (str p0-marker "\n") "add")
        (fs/delete (fs/path work "secret.md"))
        (sh env work "git" "add" "-A")
        (sh env work "git" "commit" "-q" "-m" "remove")
        (is (not (zero? (:exit (sh env work "git" "push" "origin" "feature")))))
        (is (= "" (remote-ref env dir remote "refs/heads/feature")))))))

(deftest the-push-destination-decides-what-is-new
  ;; The fetch remote already has the commit (remote-tracking ref), the push URL does not.
  (let [dir (tmp) env (base-env dir) {:keys [remote work]} (repo-with-remote dir env)
        other (str (fs/path dir "other.git"))]
    (sh env dir "git" "init" "-q" "--bare" "-b" "main" other)
    (sh (dissoc env "GIT_CONFIG_COUNT") work "git" "push" "-q" other "main")
    (sh env work "git" "checkout" "-q" "-b" "feature")
    (commit! env work "a.md" (str "draft " p0-marker "\n") "draft")
    (sh (dissoc env "GIT_CONFIG_COUNT") work "git" "push" "-q" "origin" "feature")
    (sh env work "git" "fetch" "-q" "origin")
    (sh env work "git" "remote" "set-url" "--push" "origin" other)
    (with-service env
      (let [r (sh env work "git" "push" "origin" "feature")]
        (is (not (zero? (:exit r))) (:err r))
        (is (= "" (remote-ref env dir other "refs/heads/feature")) "nothing reached the push destination")))
    (is (some? remote))))

(deftest a-new-branch-on-already-published-commits-is-still-reviewed
  ;; The destination already has the commit (another branch published it without
  ;; this review); a new branch on it opens a new comparison against the base.
  (let [dir (tmp) env (base-env dir) {:keys [remote work]} (repo-with-remote dir env)]
    (sh env work "git" "checkout" "-q" "-b" "first")
    (commit! env work "a.md" (str "draft " p0-marker "\n") "draft")
    (sh (dissoc env "GIT_CONFIG_COUNT") work "git" "push" "-q" "origin" "first")
    (sh env work "git" "checkout" "-q" "-b" "second")
    (with-service env
      (let [r (sh env work "git" "push" "origin" "second")]
        (is (not (zero? (:exit r))) (:err r))
        (is (= "" (remote-ref env dir remote "refs/heads/second")))
        (is (= 1 (review-count dir)) "the base .. head diff was reviewed")))))

(deftest clean-and-p2-pass-retries-are-not-reviewed-again
  (let [dir (tmp) env (base-env dir) {:keys [remote work]} (repo-with-remote dir env)]
    (with-service env
      (sh env work "git" "checkout" "-q" "-b" "feature")
      (commit! env work "a.md" (str "note " p2-marker "\n") "one")
      (is (zero? (:exit (sh env work "git" "push" "-q" "origin" "feature"))) "P2 does not stop the push")
      (is (= 1 (review-count dir)))
      (testing "deleting the remote branch is not reviewed"
        (is (zero? (:exit (sh env work "git" "push" "-q" "origin" ":feature"))))
        (is (= 1 (review-count dir))))
      (testing "the same head and merge base again uses the pass held by the service"
        (is (zero? (:exit (sh env work "git" "push" "-q" "origin" "feature"))))
        (is (= 1 (review-count dir)))
        (is (= "already-reviewed" (:reason (last (log-entries env))))))
      (testing "one more commit is reviewed"
        (commit! env work "a.md" "two\n" "two")
        (is (zero? (:exit (sh env work "git" "push" "-q" "origin" "feature"))))
        (is (= 2 (review-count dir))))
      (testing "no new commit: nothing to review"
        (is (zero? (:exit (sh env work "git" "push" "-q" "origin" "feature"))))
        (is (= 2 (review-count dir)))))
    (is (some? remote))))

(deftest undecidable-reviews-stop-the-push
  (doseq [mode ["fail" "garbage" "unverified"]]
    (testing mode
      (let [dir (tmp) env (assoc (base-env dir) "CODEX_FAKE" mode) {:keys [remote work]} (repo-with-remote dir env)]
        (with-service env
          (sh env work "git" "checkout" "-q" "-b" "feature")
          (commit! env work "a.md" "x\n" "x")
          (let [r (sh env work "git" "push" "origin" "feature")]
            (is (not (zero? (:exit r))))
            (when (= mode "unverified") (is (str/includes? (:err r) "unverified"))))
          (is (= "" (remote-ref env dir remote "refs/heads/feature")))
          (testing "and nothing was recorded as passed: the retry is reviewed again"
            (let [n (review-count dir)]
              (sh env work "git" "push" "origin" "feature")
              (is (= (inc n) (review-count dir)))))))))
  (testing "without the review service the push is refused"
    (let [dir (tmp) env (base-env dir) {:keys [remote work]} (repo-with-remote dir env)]
      (sh env work "git" "checkout" "-q" "-b" "feature")
      (commit! env work "a.md" "x\n" "x")
      (let [r (sh env work "git" "push" "origin" "feature")]
        (is (not (zero? (:exit r))))
        (is (str/includes? (:err r) "review-service-unavailable")))
      (is (= "" (remote-ref env dir remote "refs/heads/feature")))))
  (testing "without the run directory the push is refused"
    (let [dir (tmp) env (dissoc (base-env dir) "CODEX_TASK_BOARD_PREPUSH_RUN_DIR") {:keys [remote work]} (repo-with-remote dir env)]
      (sh env work "git" "checkout" "-q" "-b" "feature")
      (commit! env work "a.md" "x\n" "x")
      (is (not (zero? (:exit (sh env work "git" "push" "origin" "feature")))))
      (is (= "" (remote-ref env dir remote "refs/heads/feature")))))
  (testing "tag push"
    (let [dir (tmp) env (base-env dir) {:keys [remote work]} (repo-with-remote dir env)]
      (with-service env
        (sh env work "git" "tag" "-a" "v1" "-m" "release")
        (is (not (zero? (:exit (sh env work "git" "push" "origin" "v1")))))
        (is (= "" (remote-ref env dir remote "refs/tags/v1")))))))

(deftest repository-hooks-still-run
  (let [dir (tmp) env (base-env dir) {:keys [remote work]} (repo-with-remote dir env)
        hook (str (fs/path work ".git" "hooks" "pre-push"))
        commit-hook (str (fs/path work ".git" "hooks" "pre-commit"))]
    (with-service env
      (script! hook (str "#!/bin/sh\necho ran > \"" dir "/own-pre-push\"\nexit 0\n"))
      (script! commit-hook (str "#!/bin/sh\necho ran > \"" dir "/own-pre-commit\"\nexit 0\n"))
      (sh env work "git" "checkout" "-q" "-b" "feature")
      (commit! env work "a.md" "x\n" "x")
      (is (fs/exists? (fs/path dir "own-pre-commit")))
      (is (zero? (:exit (sh env work "git" "push" "-q" "origin" "feature"))))
      (is (fs/exists? (fs/path dir "own-pre-push")))
      (testing "a refusing repository hook still stops the push after the review passes"
        (spit hook "#!/bin/sh\nexit 1\n")
        (commit! env work "a.md" "y\n" "y")
        (is (not (zero? (:exit (sh env work "git" "push" "-q" "origin" "feature")))))
        (is (some? remote))))))

;; ---------------------------------------------------------------------------
;; Rule 5: gh text

(deftest gh-decision-follows-rule-5
  (let [action #(:action (pr/gh-decision %))]
    (is (= :review (action ["pr" "create" "--title" "t" "--body-file" "pr.md"])))
    (is (= :review (action ["pr" "edit" "12" "--body-file=pr.md"])))
    (is (= :review (action ["issue" "comment" "3" "-F" "-"])))
    (is (= :refuse (action ["pr" "create" "--fill"])))
    (is (= :refuse (action ["pr" "create" "--title" "t"])))
    (is (= :refuse (action ["api" "-X" "PATCH" "repos/o/r/pulls/1" "-f" "body=x"])))
    (is (= :refuse (action ["api" "graphql" "-f" "query=mutation { x }"])))
    (is (= :refuse (action ["release" "create" "v1"])))
    (is (= :pass (action ["pr" "view" "12" "--json" "title"])))
    (is (= :pass (action ["pr" "edit" "12" "--add-label" "x"])))
    (is (= :review (action ["pr" "close" "12" "--comment" "done"])))
    (is (= :review (action ["issue" "reopen" "3" "-c" "again"])))
    (is (= :pass (action ["pr" "close" "12"])))
    (is (= :review (action ["pr" "review" "12" "--comment" "-b" "x"])))
    (is (= :review (action ["pr" "merge" "12" "--squash" "--subject" "s" "--body" "b"])))
    (is (= :review (action ["--repo" "o/r" "pr" "create" "--title" "t" "--body" "x"])) "global flags before the command")
    (is (= :review (action ["-R" "o/r" "issue" "comment" "3" "--body" "x"])))
    (is (= :pass (action ["pr" "merge" "12" "--squash"])))
    (is (= :pass (action ["api" "graphql" "-f" "query=query { viewer { login } }"])))
    (testing "values spanning lines and short flag clusters are read as gh reads them"
      (let [d (pr/gh-decision ["pr" "edit" "12" "--body=line one\nline two"])]
        (is (= :review (:action d)))
        (is (= "line one\nline two" (get-in d [:text :body]))))
      (is (= "Text" (get-in (pr/gh-decision ["pr" "comment" "3" "-bText"]) [:text :body])))
      (is (= "x.md" (get-in (pr/gh-decision ["pr" "create" "-dt" "T" "-Fx.md"]) [:text :body-file])))
      (is (= :refuse (action ["pr" "create" "-dw" "-t" "T" "-b" "x"])) "-w inside a cluster")
      (is (= :refuse (action ["pr" "create" "-f"])) "-f is --fill")
      (is (= "LGTM" (get-in (pr/gh-decision ["pr" "review" "12" "-ab" "LGTM"]) [:text :body])) "-a is a switch in pr review")
      (is (= "b" (get-in (pr/gh-decision ["pr" "merge" "12" "-sb" "b"]) [:text :body])) "-s is a switch in pr merge"))
    (testing "gh api values read from a file or stdin are refused"
      (is (= :refuse (action ["api" "graphql" "-F" "query=@q.graphql"])))
      (is (= :refuse (action ["api" "graphql" "--field=query=@-"])))
      (is (= :refuse (action ["api" "graphql" "-Fquery=@q.graphql"])))
      (is (= :refuse (action ["api" "/graphql" "-f" "query=mutation { x }"])))
      (is (= :refuse (action ["api" "repos/o/r/issues" "--input" "b.json"]))))
    (testing "the call is rebuilt from what was read; a body file is sent through stdin"
      (is (= ["pr" "edit" "--body-file" "-" "--" "9"] (:argv (pr/gh-decision ["pr" "edit" "9" "-Fx.md"]))))
      (is (= ["pr" "create" "-t" "-F" "--body-file" "-"] (:argv (pr/gh-decision ["pr" "create" "-t" "-F" "-F" "b.md"])))
          "a title that looks like a flag stays the title"))
    (testing "allow-list: aliases, unknown commands and unread flags are refused"
      (is (= :refuse (action ["pr" "new" "--title" "t" "--body" "x"])) "gh pr new")
      (is (= :refuse (action ["issue" "new" "--title" "t" "--body" "x"])) "gh issue new")
      (is (= :refuse (action ["my-alias" "x"])) "aliases and extensions")
      (is (= :refuse (action ["label" "create" "x"])))
      (is (= :refuse (action ["pr" "update-branch" "9"])) "updates the PR head on GitHub without the pre-push review")
      (is (= :refuse (action ["pr" "edit" "9" "--attach" "a.png"])) "attachments")
      (is (= :refuse (action ["issue" "comment" "3" "--attach=a.png" "--body" "x"])))
      (is (= :refuse (action ["pr" "merge" "9" "--admin" "--squash"])) "bypassing protection")
      (is (= :refuse (action ["pr" "create" "-t" "T" "-b" "x" "--editor"]))))
    (testing "a pr review without --approve must give its text"
      (is (= :refuse (action ["pr" "review" "12"])) "interactive review")
      (is (= :refuse (action ["pr" "review" "12" "--comment"])))
      (is (= :pass (action ["pr" "review" "12" "--approve"]))))
    (testing "a text command runs only as it was read (help strings as values, `--`)"
      (is (= :pass (action ["pr" "edit" "--help"])) "a bare help call")
      (is (= :pass (action ["pr" "create" "-h"])))
      (let [d (pr/gh-decision ["pr" "edit" "9" "--title" "--help" "--body" "secret"])]
        (is (= :review (:action d)) "--help as the value of --title is not a help call")
        (is (= "secret" (get-in d [:text :body]))))
      (is (= :refuse (action ["pr" "edit" "9" "--help" "--body" "x"])) "help mixed with other flags")
      (let [d (pr/gh-decision ["pr" "edit" "--title" "T" "--" "9" "--body" "unreviewed"])]
        (is (= :review (:action d)))
        (is (= ["pr" "edit" "--title" "T" "--" "9" "--body" "unreviewed"] (:argv d))
            "words after -- stay positional in the rebuilt call"))
      (is (= ["pr" "edit" "--add-label" "x" "--" "9"] (:argv (pr/gh-decision ["pr" "edit" "9" "--add-label" "x"])))
          "a call without text is also rebuilt, not forwarded as given")
      (is (= ["issue" "create" "--repo" "o/other" "--title" "t" "--body" "b"]
             (:argv (pr/gh-decision ["--repo" "o/other" "issue" "create" "--title" "t" "--body" "b"])))
          "the target repository is kept in the rebuilt call"))
    (is (= :pass (action ["run" "rerun" "123" "--failed"])))
    (is (= :pass (action ["pr" "checks" "12"])))))

(deftest gh-shim-reviews-text-and-sends-the-reviewed-copy
  (let [dir (tmp) env (base-env dir) body (str (fs/path dir "pr.md"))
        calls (fn [] (let [f (fs/path dir "calls.log")] (if (fs/exists? f) (slurp (str f)) "")))]
   (with-service env
    (spit body "Synthetic PR body.\n")
    (let [r (sh env dir shim "pr" "create" "--title" "Add x" "--body-file" body)]
      (is (zero? (:exit r)) (:err r))
      (is (str/includes? (calls) "BODY Synthetic PR body."))
      (is (not (str/includes? (calls) (str "--body-file " body))) "the reviewed copy is sent, not the original")
      (is (= 1 (review-count dir)))
      (is (str/starts-with? (review-inputs dir) "CODEX_REVIEW_GATE\n") "the normal review"))
    (testing "the same text again is not reviewed"
      (is (zero? (:exit (sh env dir shim "pr" "create" "--title" "Add x" "--body-file" body))))
      (is (= 1 (review-count dir))))
    (testing "text with a P0 finding is not sent"
      (spit body (str "Body with " p0-marker "\n"))
      (let [before (calls) r (sh env dir shim "pr" "edit" "9" "--body-file" body)]
        (is (not (zero? (:exit r))))
        (is (str/includes? (:err r) "synthetic blocking defect"))
        (is (= before (calls)) "the real gh was not called")))
    (testing "--fill is refused without calling gh"
      (let [before (calls)]
        (is (not (zero? (:exit (sh env dir shim "pr" "create" "--fill")))))
        (is (= before (calls)))))
    (testing "other gh calls pass through"
      (is (zero? (:exit (sh env dir shim "pr" "view" "9"))))
      (is (str/includes? (calls) "ARGS pr view 9")))))
  (testing "text the review could not fully verify is not sent"
   (let [dir (tmp) env (assoc (base-env dir) "CODEX_FAKE" "unverified") body (str (fs/path dir "pr.md"))]
    (spit body "Synthetic body.\n")
    (with-service env
      (let [r (sh env dir shim "pr" "create" "--title" "t" "--body-file" body)]
        (is (not (zero? (:exit r))))
        (is (not (fs/exists? (fs/path dir "calls.log"))) "the real gh was not called"))))))

;; ---------------------------------------------------------------------------
;; Rule 8: Bash guard

(deftest bash-guard-follows-rule-8
  (is (pr/bypass-reason "git push --no-verify origin x"))
  (is (pr/bypass-reason "git -c core.hooksPath=/dev/null push"))
  (is (pr/bypass-reason "GIT_CONFIG_COUNT=0 git push"))
  (is (pr/bypass-reason "CODEX_TASK_BOARD_PREPUSH_RUN_DIR=/tmp git push"))
  (is (pr/bypass-reason "/usr/local/bin/gh pr create --fill"))
  (is (nil? (pr/bypass-reason "git push origin HEAD")))
  (is (nil? (pr/bypass-reason "gh pr create --title t --body-file pr.md")))
  (let [out (:out @(p/process ["bb" hook-script "bash-guard"]
                              {:in (json/generate-string {:tool_input {:command "git push --no-verify"}}) :out :string}))]
    (is (= "deny" (get-in (json/parse-string out true) [:hookSpecificOutput :permissionDecision])))))

;; ---------------------------------------------------------------------------
;; Rules 1, 6, 7: runner wiring and the PR gate's reuse

(System/setProperty "babashka.file" "/tmp/load-runner.bb")
(load-file "docker/codex-workspace/task-board/task_board_runner.bb")

(deftest runner-environment-follows-rule-1
  (let [e (prepush-review-env {"PATH" "/usr/bin" "GIT_CONFIG_COUNT" "2"} "BOXP-1" "/run/x")]
    (is (= "3" (get e "GIT_CONFIG_COUNT")) "appended after existing entries")
    (is (= "core.hooksPath" (get e "GIT_CONFIG_KEY_2")))
    (is (str/ends-with? (get e "GIT_CONFIG_VALUE_2") "/prepush-hooks"))
    (is (re-matches #".*/prepush-bin:/usr/bin" (get e "PATH")))
    (is (= "/run/x" (get e "CODEX_TASK_BOARD_PREPUSH_RUN_DIR")))
    (is (= "BOXP-1" (get e "CODEX_TASK_BOARD_PREPUSH_TICKET"))))
  (is (str/includes? (prepush-review-prompt) "Pre-push review")))

(def head-a (apply str (repeat 40 "a")))
(def head-b (apply str (repeat 40 "b")))
(def mb-1 (apply str (repeat 40 "1")))
(def mb-2 (apply str (repeat 40 "2")))
(def pr-url "https://github.com/example/project/pull/7")

(defn with-record [f]
  (let [run (str (fs/path (tmp) "BOXP-1" "run"))]
    (fs/create-dirs run)
    (record-prepush-review! run {:slug "example/project" :head head-a :merge-base mb-1 :criteria "v3"
                                 :result {:ok? true :gate-results [["codex-review" "pass"]] :review-criteria "v3"
                                          :message "codex review reported no actionable findings."}})
    (f run)))

(deftest pr-gate-reuses-exactly-the-same-diff-only
  (with-record
    (fn [run]
      (with-redefs [github-merge-base (fn [slug _ head] (when (= ["example/project" head-a] [slug head]) mb-1))]
        (testing "same repository, head, merge base and criteria: reused"
          (let [r (prepush-review-reuse run pr-url head-a "base")]
            (is (:ok? r))
            (is (= head-a (:reviewed-head r)))
            (is (:prepush-reused r))
            (is (= pr-url (:url r)))))
        (testing "another head: not reused"
          (is (nil? (prepush-review-reuse run pr-url head-b "base"))))
        (testing "another repository: not reused"
          (is (nil? (prepush-review-reuse run "https://github.com/example/other/pull/7" head-a "base"))))
        (testing "other criteria: not reused"
          (with-redefs [codex-review-criteria (fn [& _] "v1")]
            (is (nil? (prepush-review-reuse run pr-url head-a "base")))))
        (testing "reuse switched off: not reused"
          (with-redefs [prepush-review-reuse-enabled? (fn [] false)]
            (is (nil? (prepush-review-reuse run pr-url head-a "base"))))))
      (testing "the merge base moved (base rebased into the branch): not reused"
        (with-redefs [github-merge-base (fn [& _] mb-2)]
          (is (nil? (prepush-review-reuse run pr-url head-a "base")))))
      (testing "merge base unknown: not reused"
        (with-redefs [github-merge-base (fn [& _] nil)]
          (is (nil? (prepush-review-reuse run pr-url head-a "base"))))))))

(deftest a-pass-written-to-a-file-is-not-trusted
  ;; The agent can write files in the run directory; the gate trusts only the
  ;; passes the review service holds in the runner memory.
  (let [run (str (fs/path (tmp) "BOXP-1" "run"))]
    (fs/create-dirs (fs/path run "prepush-review"))
    (spit (str (fs/path run "prepush-review" "reviewed.edn"))
          (pr-str [{:slug "example/project" :head head-a :merge-base mb-1 :criteria "v3"
                    :result {:ok? true :gate-results [["codex-review" "pass"]]}}]))
    (with-redefs [github-merge-base (fn [& _] mb-1)]
      (is (nil? (prepush-review-reuse run pr-url head-a "base"))))))

(deftest every-pre-push-review-has-its-own-output-files
  (let [suffixes (atom [])]
    (with-redefs [run-codex-review! (fn [_ _ opts] (swap! suffixes conj (:artifact-suffix opts))
                                      {:ok? true :reviewed-head (:head opts) :review-criteria "v3"})]
      (let [run (str (tmp))
            fs* (doall (for [h [head-a head-b]]
                         (future (prepush-review! run {:ticket-id "BOXP-1" :slug "example/project" :pr-url pr-url
                                                       :head h :merge-base mb-1 :diff "d"}))))]
        (run! deref fs*)
        (is (= 2 (count (distinct @suffixes))))
        (doseq [s @suffixes]
          (is (nil? (review-history-artifact-pr-id (str (codex-review-artifact-base pr-url) s ".md")))
              "not taken for a gate artifact of the PR"))))))

(deftest pre-push-verdict-comes-from-the-codex-output-not-a-file
  ;; The agent can write files in the run directory: a pre-push review reads its
  ;; verdict from the codex process output held in memory, never from a file.
  (let [run (str (tmp))
        cmds (atom [])
        p0 (json/generate-string {:type "item.completed"
                                  :item {:type "agent_message"
                                         :text "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P0 | a.md:1 | [new:missed] synthetic blocking defect"}})]
    (with-redefs [babashka.process/process
                  (fn [cmd & _] (swap! cmds conj cmd) (delay {:exit 0 :out (str "{\"type\":\"turn.started\"}\n" p0 "\n") :err ""}))
                  build-review-context! (fn [& _] {:error "synthetic"})
                  codex-review-criteria (fn [& _] "v1")]
      (doseq [s ["-prepush-x1-pp" "-prepush-x2-pp"]]
        (spit (str (fs/path run (str (codex-review-artifact-base pr-url) s ".md"))) "CODEX_REVIEW_RESULT: clean\n"))
      (let [r1 (run-codex-review! run pr-url {:ticket-id "BOXP-1" :head head-a :local-diff "d" :artifact-suffix "-prepush-x1-pp"})
            r2 (run-codex-review! run pr-url {:ticket-id "BOXP-1" :head head-b :local-diff "d" :artifact-suffix "-prepush-x2-pp"})]
        (is (false? (:ok? r1)) "a clean file written beforehand does not pass")
        (is (= :findings (:failure-kind r1)) (pr-str (select-keys r1 [:review-judgment-failure :message])))
        (is (= :findings (:failure-kind r2)))
        (is (not-any? #(some #{"--output-last-message"} %) @cmds) "codex is not asked to write the verdict to a file")
        (is (str/includes? (slurp (str (fs/path run (str (codex-review-artifact-base pr-url) "-prepush-x1-pp.md")))) "P0")
            "each review keeps its own copy for people")))))

(deftest reduced-assurance-is-not-a-pass
  (with-redefs [run-codex-review! (fn [& _] {:ok? true :reviewed-head head-a :review-criteria "v3"
                                              :pass-notes ["過去指摘の未確認 1 件 (CODEX_REVIEW_PRIOR unverifiable/unconfirmed; x)"]})]
    (let [run (str (tmp))
          r (prepush-review! run {:ticket-id "BOXP-1" :slug "example/project" :pr-url pr-url
                                  :head head-a :merge-base mb-1 :diff "d"})]
      (is (false? (:ok? r)) "an earlier finding judged unverifiable refuses the push")
      (is (= [] (prepush-review-records run))))))

(deftest unverified-points-are-not-a-pass
  (with-redefs [run-codex-review! (fn [& _] {:ok? true :reviewed-head head-a :review-criteria "v3"
                                              :unverified {:count 1 :path "/u.md"}})]
    (let [run (str (tmp))
          r (prepush-review! run {:ticket-id "BOXP-1" :slug "example/project" :pr-url pr-url
                                  :head head-a :merge-base mb-1 :diff "d"})]
      (is (false? (:ok? r)))
      (is (= :unverified (:failure-kind r)))
      (is (= [] (prepush-review-records run))))))

(deftest review-gate-runs-the-review-only-without-a-reusable-pass
  (with-record
    (fn [run]
      (let [ran (atom [])]
        (with-redefs [wait-for-pr-state! (fn [url] {:ok? true :url url :gate-results [["ci" "pass"]] :head head-a :base "base"})
                      github-merge-base (fn [& _] mb-1)
                      run-codex-review! (fn [_ url & _] (swap! ran conj url) {:ok? true :gate-results [["codex-review" "pass"]] :reviewed-head head-a})]
          (let [g (review-gate! run (str "PR: " pr-url) "BOXP-1")]
            (is (:ok? g) (:message g))
            (is (= [] @ran) "the same review is not run a second time")
            (is (= {pr-url head-a} (:checked-pr-heads g)))
            (is (some #{["ci" "pass"]} (:gate-results g)) "CI is still checked")))
        (with-redefs [wait-for-pr-state! (fn [url] {:ok? true :url url :gate-results [["ci" "pass"]] :head head-b :base "base"})
                      github-merge-base (fn [& _] mb-1)
                      run-codex-review! (fn [_ url & _] (swap! ran conj url) {:ok? true :gate-results [["codex-review" "pass"]] :reviewed-head head-b})]
          (is (:ok? (review-gate! run (str "PR: " pr-url) "BOXP-1")))
          (is (= [pr-url] @ran) "a head pushed without a pre-push pass is reviewed by the gate"))))))

;; ---------------------------------------------------------------------------
;; localllm-coder: the runner's own publish goes through the same review

(defn localllm-fixture []
  (let [dir (tmp) env (base-env dir) {:keys [remote work]} (repo-with-remote dir env)
        run (str (fs/path dir "run"))]
    (fs/create-dirs run)
    (doseq [[k v] [["user.name" "Test"] ["user.email" "test@example.invalid"]]]
      (sh {} work "git" "config" k v))
    {:dir dir :remote remote :work work :run run
     :args {:repo "example/project" :path work :base (head-of {} work) :default-branch "main"
            :branch "localllm-coder/BOXP-1" :run-dir run :title "Synthetic title" :body "Synthetic body"
            :commit-message "Synthetic commit\n\nTicket: BOXP-1\n"}}))

(defn localllm-sh [cmd _]
  (if (= "gh" (first cmd))
    (case (second (rest cmd))
      "list" {:exit 0 :out "[]" :err ""}
      "create" {:exit 0 :out "https://github.com/example/project/pull/1\n" :err ""}
      {:exit 0 :out "" :err ""})
    @(p/process cmd {:out :string :err :string})))

(defmacro with-fake-review [reviewed & body]
  `(with-redefs [prepush-open-pr (fn [& _#] nil)
                 run-codex-review! (fn [_# _# opts#]
                                     (swap! ~reviewed conj (:local-diff opts#))
                                     (if (str/includes? (:local-diff opts#) p0-marker)
                                       {:ok? false :failure-kind :findings :reviewed-head (:head opts#)}
                                       {:ok? true :reviewed-head (:head opts#) :review-criteria "v3"
                                        :gate-results [["codex-review" "pass"]]}))]
     ~@body))

(deftest localllm-publish-is-reviewed-before-the-push
  (testing "a P0 in the worktree: nothing is committed or pushed"
    (let [{:keys [dir remote work run args]} (localllm-fixture) reviewed (atom [])]
      (spit (str (fs/path work "a.md")) (str p0-marker "\n"))
      (with-fake-review reviewed
        (let [review (localllm-coder-prepublish-review! run "BOXP-1" args)
              r (localllm-coder-publish-repo! localllm-sh (assoc args :review review))]
          (is (false? (:ok? review)))
          (is (str/includes? (first @reviewed) "Synthetic commit") "the commit message is reviewed")
          (is (str/includes? (first @reviewed) "Synthetic body") "the PR text is reviewed")
          (is (= "publish-review-refused" (:category r)))
          (is (= "" (remote-ref {} dir remote "refs/heads/localllm-coder/BOXP-1")))))))
  (testing "a clean review: exactly the reviewed tree is pushed, and kept for the gate"
    (let [{:keys [dir remote work run args]} (localllm-fixture) reviewed (atom [])]
      (spit (str (fs/path work "a.md")) "clean\n")
      (with-fake-review reviewed
        (let [review (localllm-coder-prepublish-review! run "BOXP-1" args)
              r (localllm-coder-publish-repo! localllm-sh (assoc args :review review))]
          (is (:ok? review))
          (is (:ok? r) (pr-str r))
          (is (= (:commit r) (first (str/split (remote-ref {} dir remote "refs/heads/localllm-coder/BOXP-1") #"\s"))))
          (is (= (:tree review) (str/trim (:out (sh {} work "git" "rev-parse" (str (:commit r) "^{tree}"))))))
          (record-localllm-prepublish-passes! run {"example/project" review} [r])
          (is (= [(:commit r)] (map :head (prepush-review-records run))))))))
  (testing "the worktree changed after the review: not pushed"
    (let [{:keys [dir remote work run args]} (localllm-fixture) reviewed (atom [])]
      (spit (str (fs/path work "a.md")) "clean\n")
      (with-fake-review reviewed
        (let [review (localllm-coder-prepublish-review! run "BOXP-1" args)
              _ (spit (str (fs/path work "a.md")) (str p0-marker "\n"))
              r (localllm-coder-publish-repo! localllm-sh (assoc args :review review))]
          (is (:ok? review))
          (is (= "publish-review-mismatch" (:category r)))
          (is (= "" (remote-ref {} dir remote "refs/heads/localllm-coder/BOXP-1")))))))
  (testing "publish! without a review for a repo does not publish it"
    (with-redefs [localllm-coder-publish-plan (fn [_] [{:args {:repo "example/project"}}])
                  localllm-coder-publish-repo! (fn [_ a] (if (:ok? (:review a)) {:ok? true} {:ok? false :category "publish-review-refused"}))]
      (is (= [{:ok? false :category "publish-review-refused"}] (localllm-coder-publish! nil {:reviews {}}))))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
