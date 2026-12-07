#!/usr/bin/env bb
;; BOXP-1109: the runner's normal code review, run BEFORE anything reaches
;; GitHub. Spec (Obsidian vault): Projects/task-board-prepush-review/spec.md.
;;
;; Entry points (all fail-closed: what the review did not pass is not sent):
;;   pre-push <remote> <url>   git pre-push hook (ref lines on stdin)
;;   gh <args...>              gh shim: reviews PR / issue text, then execs the real gh
;;   bash-guard                PreToolUse(Bash) hook: refuses common bypasses
;;
;; This file does not review anything itself. It hands a request to the review
;; service the runner runs for the agent run (task_board_runner.bb,
;; start-prepush-review-service!) and waits for its answer. The service works
;; out what a push sends from the repository objects and the push destination,
;; runs the same run-codex-review! as the PR gate, and keeps passes in its own
;; memory, so nothing written here can make the PR gate skip its review.
;;
;; Threat model: an agent that publishes a defect or non-public information by
;; mistake. Deliberate bypass by an agent holding the credentials is out of
;; scope (the Bash guard only refuses the common forms).
(ns prepush-review
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(def self-dir (str (fs/parent (fs/canonicalize *file*))))

(defn env
  ([k] (env k nil))
  ([k default] (let [v (System/getenv k)] (if (str/blank? v) default v))))

(defn eprintln [& xs]
  (binding [*out* *err*] (apply println xs)))

(defn run-dir []
  (or (env "CODEX_TASK_BOARD_PREPUSH_RUN_DIR")
      (throw (ex-info "run directory unknown" {:reason "run-dir-unknown"}))))

(defn sha256 [^String s]
  (let [d (.digest (java.security.MessageDigest/getInstance "SHA-256") (.getBytes s "UTF-8"))]
    (apply str (map #(format "%02x" %) d))))

(defn report-refusal! [what r]
  (eprintln (str "pre-push review: " what " was NOT sent (" (:reason r) ")."))
  (doseq [{:keys [severity location description]} (:items r)]
    (eprintln (str "  - " severity " " location ": " description)))
  (when-let [m (:message r)] (eprintln (str "  " m)))
  (eprintln (str "Nothing reached GitHub. Fix the findings locally (rewrite the unpublished commits or the text)"
                 " and retry; the new version is reviewed again. Do not bypass the review.")))

;; ---------------------------------------------------------------------------
;; The review service of the runner

(defn service-dir [] (fs/path (run-dir) "prepush-review"))

(defn- service-up? [] (fs/exists? (fs/path (service-dir) "service")))

(defn request!
  "Hands `req` to the runner's review service and waits for its answer
  ({:ok? ...}). No service, the service stopping or no answer in time: refusal."
  [req]
  (let [d (service-dir)
        id (str (java.util.UUID/randomUUID))
        timeout-ms (* 1000 (parse-long (env "CODEX_TASK_BOARD_PREPUSH_TIMEOUT_SECONDS" "3000")))
        started (System/currentTimeMillis)
        elapsed #(- (System/currentTimeMillis) started)]
    ;; The runner starts the service right after the agent process; wait briefly for it.
    (loop [] (when (and (not (service-up?)) (< (elapsed) 15000)) (Thread/sleep 250) (recur)))
    (if-not (service-up?)
      {:ok? false :reason "review-service-unavailable"
       :message "the runner's review service is not running for this run, so nothing can be reviewed"}
      (let [reqs (fs/path d "requests")
            resp (fs/path d "responses" (str id ".edn"))
            tmp (str (fs/path reqs (str "." id ".tmp")))]
        (spit tmp (pr-str req))
        (fs/move tmp (str (fs/path reqs (str id ".edn"))) {:atomic-move true})
        (loop []
          (cond
            (fs/exists? resp) (let [r (try (edn/read-string (slurp (str resp))) (catch Exception _ nil))]
                                (fs/delete-if-exists resp)
                                (if (and (map? r) (= id (:id r))) r {:ok? false :reason "review-answer-unreadable"}))
            (not (service-up?)) {:ok? false :reason "review-service-stopped"}
            (> (elapsed) timeout-ms) {:ok? false :reason "review-timeout"}
            :else (do (Thread/sleep 500) (recur))))))))

;; ---------------------------------------------------------------------------
;; pre-push

(def zero-sha-re #"0+")

(defn git-ok [& args]
  (let [r @(p/process (into ["git"] args) {:out :string :err :string})]
    (when (zero? (:exit r)) (str/trim (:out r)))))

(defn ref-request
  "The request for one ref line of the hook's stdin, nil for a deletion, or a
  refusal map."
  [url line]
  (let [[local-ref local-sha remote-ref remote-sha] (str/split (str/trim line) #"\s+")]
    (cond
      (or (str/blank? local-ref) (re-matches zero-sha-re (str local-sha))) nil ; deletion
      (not (str/starts-with? (str remote-ref) "refs/heads/"))
      {:refusal {:reason "ref-undecidable" :message "only branch pushes are reviewed; tags and other refs are not sent"}}
      :else
      {:request {:kind :push
                 :git-dir (or (git-ok "rev-parse" "--absolute-git-dir")
                              (throw (ex-info "repository unknown" {:reason "git-failed"})))
                 :url url :local-ref local-ref :local-sha local-sha :remote-ref remote-ref :remote-sha remote-sha}})))

(defn pre-push! [_remote url]
  (try
    (let [lines (remove str/blank? (str/split-lines (slurp *in*)))
          refusals (doall (keep (fn [line]
                                  (let [{:keys [refusal request]} (ref-request url line)]
                                    (or refusal
                                        (when request
                                          (let [r (request! request)] (when-not (:ok? r) r))))))
                                lines))]
      (if (empty? refusals)
        0
        (do (doseq [r refusals] (report-refusal! "push" r)) 1)))
    (catch clojure.lang.ExceptionInfo e
      (report-refusal! "push" {:reason (or (:reason (ex-data e)) "error")})
      1)
    (catch Exception e
      (report-refusal! "push" {:reason "error" :message (.getMessage e)})
      1)))

;; ---------------------------------------------------------------------------
;; gh shim: PR / issue text goes through the same review before it is sent.
;;
;; Allow-list (fail-closed): only the commands and flags listed here are known.
;; A gh command, alias (`pr new`, `gh alias set`), extension or flag that is not
;; listed is refused, so a gh option the shim does not read (attachments,
;; editors, templates, --fill) cannot carry unreviewed text. The real gh runs
;; with GH_PROMPT_DISABLED, so it never asks for text in a prompt or editor.

(def common-flags {"--repo" :repo "-R" :repo})

(defn- flags [& kvs] (merge common-flags (apply hash-map kvs)))

(def text-flags {"--title" :title "-t" :title "--body" :body "-b" :body "--body-file" :body-file "-F" :body-file})

(def text-commands
  "Commands that can publish text: flag -> :title | :body | :body-file | :value
  (takes a value that is not published text) | :switch. :need lists the text a
  call must give explicitly."
  (let [comment-cmd {:need #{:body}
                     :flags (flags "--body" :body "-b" :body "--body-file" :body-file "-F" :body-file
                                   "--edit-last" :switch "--create-if-none" :switch "--yes" :switch)}]
    {["pr" "create"] {:need #{:title :body}
                      :flags (merge (flags "--base" :value "-B" :value "--head" :value "-H" :value
                                           "--draft" :switch "-d" :switch "--dry-run" :switch
                                           "--label" :value "-l" :value "--assignee" :value "-a" :value
                                           "--reviewer" :value "-r" :value "--milestone" :value "-m" :value
                                           "--project" :value "-p" :value "--no-maintainer-edit" :switch)
                                    text-flags)}
     ["pr" "edit"] {:flags (merge (flags "--base" :value "-B" :value "--milestone" :value "-m" :value
                                         "--add-assignee" :value "--add-label" :value "--add-project" :value "--add-reviewer" :value
                                         "--remove-assignee" :value "--remove-label" :value "--remove-project" :value
                                         "--remove-reviewer" :value "--remove-milestone" :switch)
                                  text-flags)}
     ["pr" "comment"] comment-cmd
     ;; Without --approve a review publishes text, so it must be given.
     ["pr" "review"] {:need-unless-switch {:need #{:body} :unless #{"--approve" "-a"}}
                      :flags (flags "--approve" :switch "-a" :switch "--comment" :switch "-c" :switch
                                    "--request-changes" :switch "-r" :switch
                                    "--body" :body "-b" :body "--body-file" :body-file "-F" :body-file)}
     ["pr" "close"] {:flags (flags "--comment" :body "-c" :body "--delete-branch" :switch "-d" :switch)}
     ["pr" "reopen"] {:flags (flags "--comment" :body "-c" :body)}
     ;; The subject / body of a merge commit becomes public history. --admin
     ;; (bypassing branch protection) is not listed.
     ["pr" "merge"] {:flags (flags "--merge" :switch "-m" :switch "--rebase" :switch "-r" :switch
                                   "--squash" :switch "-s" :switch "--delete-branch" :switch "-d" :switch
                                   "--auto" :switch "--disable-auto" :switch "--match-head-commit" :value
                                   "--author-email" :value "-A" :value "--subject" :title "-t" :title
                                   "--body" :body "-b" :body "--body-file" :body-file "-F" :body-file)}
     ["issue" "create"] {:need #{:title :body}
                         :flags (merge (flags "--assignee" :value "-a" :value "--label" :value "-l" :value
                                              "--milestone" :value "-m" :value "--project" :value "-p" :value
                                              "--type" :value "--parent" :value "--blocked-by" :value "--blocking" :value)
                                       text-flags)}
     ["issue" "edit"] {:flags (merge (flags "--milestone" :value "-m" :value "--type" :value "--parent" :value
                                            "--add-assignee" :value "--add-label" :value "--add-project" :value
                                            "--add-blocked-by" :value "--add-blocking" :value "--add-sub-issue" :value
                                            "--remove-assignee" :value "--remove-label" :value "--remove-project" :value
                                            "--remove-blocked-by" :value "--remove-blocking" :value "--remove-sub-issue" :value
                                            "--remove-milestone" :switch "--remove-parent" :switch "--remove-type" :switch)
                                     text-flags)}
     ["issue" "comment"] comment-cmd
     ["issue" "close"] {:flags (flags "--comment" :body "-c" :body "--reason" :value "-r" :value "--duplicate-of" :value)}
     ["issue" "reopen"] {:flags (flags "--comment" :body "-c" :body)}}))

(def pass-commands
  "Commands that publish no text (read-only, local, or CI control). :any = every
  subcommand; a one-word command maps to #{nil}."
  {"pr" #{"view" "list" "status" "checks" "diff" "checkout" "ready" "update-branch"}
   "issue" #{"view" "list" "status"}
   "repo" #{"view" "list" "clone" "set-default"}
   "run" #{"view" "list" "watch" "download" "rerun" "cancel"}
   "workflow" #{"view" "list"}
   "release" #{"view" "list" "download"}
   "label" #{"list"}
   "cache" #{"list"}
   "gist" #{"view" "list"}
   "auth" #{"status"}
   "search" :any
   "browse" :any
   "status" :any
   "help" :any
   "version" :any})

(defn split-flag
  "[name inline-value] of `--name=value` (the value may span lines); [a nil] otherwise."
  [a]
  (if-let [[_ n v] (re-matches #"(?s)(--[A-Za-z0-9-]+)=(.*)" (str a))] [n v] [a nil]))

(defn command-of
  "The first two command words, skipping a leading global --repo/-R and its value."
  [args]
  (loop [[a & more] args, words []]
    (cond
      (or (nil? a) (= 2 (count words))) words
      (#{"--repo" "-R"} a) (recur (rest more) words)
      (str/starts-with? (str a) "-") (recur more words)
      :else (recur more (conj words a)))))

(def help-flags #{"--help" "-h" "--version"})

(defn help-call?
  "Only a bare help call (`gh pr edit --help`): the command words and one help
  flag, nothing else. A help string anywhere else may be the value of a text
  flag (`--title --help`), so the call is read as gh reads it instead."
  [args]
  (let [words (set (command-of args))
        others (remove words args)]
    (and (= 1 (count others)) (contains? help-flags (first others)))))

(defn parse-gated
  "Reads `args` of the gated command `cmd` as gh (pflag) reads them, with the
  flag table of `cmd`. {:text {...} :argv [...]} where :argv is the call
  rebuilt from what was read (the body file replaced by stdin), or {:refuse
  reason} for anything outside the table."
  [cmd args]
  (let [table (:flags (text-commands cmd))
        bad (fn [why] (throw (ex-info why {::refuse why})))
        kind-of (fn [n] (or (table n) (bad (str "gh " (str/join " " cmd) " " n " is not a flag the pre-push review reads"))))]
    (try
      (loop [[a & more] args, words cmd, st {:text {} :flags [] :positional [] :switches #{}}]
        (letfn [(take-flag [n kind inline more]
                  (if (= :switch kind)
                    [(-> st (update :flags conj (if inline (str n "=" inline) n)) (update :switches conj n)) more]
                    (let [[v r] (if (some? inline) [inline more] (if (seq more) [(first more) (rest more)] (bad (str n " needs a value"))))
                          st (case kind
                               :title (assoc-in st [:text :title] v)
                               :body (assoc-in st [:text :body] v)
                               :body-file (assoc-in st [:text :body-file] v)
                               :repo (assoc-in st [:text :repo] v)
                               st)]
                      [(if (= :body-file kind) st (update st :flags conj n v)) r])))]
          (cond
            (nil? a)
            (let [{:keys [body body-file]} (:text st)]
              (when (and (some? body) (some? body-file)) (bad "--body and --body-file are both given"))
              {:text (cond-> (:text st) (or (some? body) (some? body-file)) (assoc :body? true)
                       (some? (get-in st [:text :title])) (assoc :title? true))
               :switches (:switches st)
               :argv (vec (concat cmd (:flags st) (when (some? body-file) ["--body-file" "-"])
                                  ;; Positional words always after --, so none of them is read as a flag.
                                  (when (seq (:positional st)) (cons "--" (:positional st)))))})

            ;; The command words themselves (in order, wherever they stand).
            (and (seq words) (= a (first words))) (recur more (rest words) st)
            (= "--" a) (recur nil words (update st :positional into more))

            (str/starts-with? (str a) "--")
            (let [[n inline] (split-flag a)
                  [st r] (take-flag n (kind-of n) inline more)]
              (recur r words st))

            (re-matches #"(?s)-[A-Za-z].*" (str a))
            ;; A short cluster: -dt T, -bText, -b=Text.
            (let [[st r] (loop [cs (seq (subs a 1)), st st]
                           (let [n (str "-" (first cs)), k (kind-of n), tail (apply str (rest cs))]
                             (cond
                               (= :switch k) (cond
                                               (str/blank? tail) [(first (take-flag n k nil nil)) more]
                                               (str/starts-with? tail "=") [(first (take-flag n k (subs tail 1) nil)) more]
                                               :else (recur (rest cs) (first (take-flag n k nil nil))))
                               (str/blank? tail) (take-flag n k nil more)
                               :else (take-flag n k (if (str/starts-with? tail "=") (subs tail 1) tail) more))))]
              (recur r words st))

            :else (recur more words (update st :positional conj a)))))
      (catch clojure.lang.ExceptionInfo e
        (if-let [why (::refuse (ex-data e))] {:refuse why} (throw e))))))

(def api-value-shorts #{"X" "f" "F" "H" "q" "t" "p"})

(defn expand-short
  "A cluster of short flags as pflag reads it (`-Fk=@f` is -F k=@f); nil when `a` is not one."
  [a value-shorts]
  (let [a (str a)]
    (when (and (re-matches #"(?s)-[A-Za-z].+" a) (not (str/starts-with? a "--")))
      (loop [cs (seq (subs a 1)), out []]
        (if-let [c (first cs)]
          (let [flag (str "-" c)]
            (if (value-shorts (str c))
              (let [v (apply str (rest cs))
                    v (if (str/starts-with? v "=") (subs v 1) v)]
                (if (str/blank? (apply str (rest cs))) (conj out flag) (conj out flag v)))
              (recur (rest cs) (conj out flag))))
          out)))))

(defn api-write?
  "Could this gh api call write to GitHub? Fail-closed: GraphQL with a mutation,
  any value read from a file or stdin (-F k=@file, --input), or a REST call that
  is not GET / HEAD."
  [args]
  (let [rest-args (rest (drop-while #(not= "api" %) args))]
    (loop [[a & more] rest-args, st {:method nil :fields [] :from-file? false :input? false :endpoint nil}]
      (if (nil? a)
        (let [method (some-> (:method st) str/upper-case)
              graphql? (boolean (re-find #"(?:^|/)graphql/?$" (str (:endpoint st))))]
          (cond
            graphql? (boolean (or (:input? st) (:from-file? st) (some #(re-find #"(?i)\bmutation\b" %) (:fields st))))
            (and method (not (#{"GET" "HEAD"} method))) true
            (or (:input? st) (:from-file? st)) (not (#{"GET" "HEAD"} method))
            (and (nil? method) (seq (:fields st))) true
            :else false))
        (if-let [expanded (expand-short a api-value-shorts)]
          (recur (concat expanded more) st)
          (let [[n inline] (split-flag a)
                value (fn [] (if inline [inline more] [(first more) (rest more)]))]
            (cond
              (#{"-X" "--method"} n) (let [[v r] (value)] (recur r (assoc st :method v)))
              (#{"-F" "--field"} n) (let [[v r] (value)]
                                      (recur r (cond-> (update st :fields conj (str v))
                                                 (re-find #"^[^=]*=@" (str v)) (assoc :from-file? true))))
              (#{"-f" "--raw-field"} n) (let [[v r] (value)] (recur r (update st :fields conj (str v))))
              (= "--input" n) (let [[_ r] (value)] (recur r (assoc st :input? true)))
              (#{"-H" "--header" "-q" "--jq" "-t" "--template" "--hostname" "--cache" "-p" "--preview"} n)
              (let [[_ r] (value)] (recur r st))
              (str/starts-with? (str n) "-") (recur more st)
              (nil? (:endpoint st)) (recur more (assoc st :endpoint a))
              :else (recur more st))))))))

(defn gh-decision
  "{:action :pass|:refuse|:review ...} for gh `args` (pure; no I/O)."
  [args]
  (let [cmd (command-of args)
        allowed (get pass-commands (first cmd))]
    (cond
      (or (empty? cmd) (help-call? args)) {:action :pass}
      (= "api" (first cmd))
      (if (api-write? args)
        {:action :refuse :reason "gh api writes are not reviewed; use gh pr/issue create, edit or comment with explicit text"}
        {:action :pass})
      (text-commands cmd)
      (let [{:keys [need need-unless-switch]} (text-commands cmd)
            parsed (parse-gated cmd args)
            {:keys [text switches]} parsed
            need (or need (when (and need-unless-switch (not-any? (:unless need-unless-switch) switches))
                            (:need need-unless-switch)))]
        (cond
          (:refuse parsed) {:action :refuse :reason (:refuse parsed)}
          (or (and (:title need) (not (:title? text))) (and (:body need) (not (:body? text))))
          {:action :refuse :reason "the title or body is not given; pass --title and --body/--body-file"}
          (not (or (:title? text) (:body? text))) {:action :pass :argv (:argv parsed)}
          :else {:action :review :cmd cmd :text text :argv (:argv parsed)}))
      (or (= :any allowed) (contains? allowed (second cmd))) {:action :pass}
      :else {:action :refuse
             :reason (str "gh " (str/join " " cmd) " is not a command the pre-push review knows"
                          " (aliases, extensions and other publishing commands are refused);"
                          " use gh pr/issue create, edit or comment with explicit --title / --body / --body-file")})))

(defn real-gh []
  (or (env "CODEX_TASK_BOARD_PREPUSH_REAL_GH")
      (let [shim (str (fs/path self-dir "prepush-bin"))]
        (some (fn [d] (let [f (fs/path d "gh")]
                        (when (and (fs/exists? d) (not= (str (fs/canonicalize d)) shim) (fs/executable? f))
                          (str f))))
              (remove str/blank? (str/split (env "PATH" "") #":"))))))

(def gh-env {"GH_PROMPT_DISABLED" "1"})

(defn gh-json [args]
  (when-let [gh (real-gh)]
    (let [proc (p/process (into [gh] args) {:out :string :err :string :extra-env gh-env})
          r (deref proc 30000 ::timeout)]
      (if (= ::timeout r)
        (do (p/destroy-tree proc) nil)
        (when (zero? (:exit r)) (try (json/parse-string (:out r) true) (catch Exception _ nil)))))))

(defn gh-shim! [args]
  (let [gh (real-gh)
        d (gh-decision args)]
    (when-not gh
      (eprintln "pre-push review: the real gh was not found")
      (System/exit 127))
    (case (:action d)
      ;; A gated command runs as it was read (:argv), never as given.
      :pass (p/exec (into [gh] (or (:argv d) args)) {:extra-env gh-env})
      :refuse (do (report-refusal! (str "gh " (str/join " " (command-of args))) {:reason (:reason d)})
                  (System/exit 1))
      :review
      (let [{:keys [title body body-file repo]} (:text d)
            body-text (cond
                        (= "-" body-file) (slurp *in*)
                        body-file (try (slurp body-file)
                                       (catch Exception _
                                         (report-refusal! "gh" {:reason "body file unreadable"})
                                         (System/exit 1)))
                        :else body)
            slug (or (:nameWithOwner (gh-json (cond-> ["repo" "view"] repo (conj repo) true (into ["--json" "nameWithOwner"]))))
                     (when repo (str/replace repo #"^.*github\.com/" ""))
                     "unknown/repository")
            content (str "--- gh " (str/join " " (:cmd d)) "\n"
                         (when (some? title) (str "--- title\n" title "\n"))
                         (when (some? body-text) (str "--- body\n" body-text "\n")))
            r (try (request! {:kind :text :slug slug :content content})
                   (catch clojure.lang.ExceptionInfo e {:reason (or (:reason (ex-data e)) "error")})
                   (catch Exception e {:reason "error" :message (.getMessage e)}))]
        (if-not (:ok? r)
          (do (report-refusal! (str "gh " (str/join " " (:cmd d))) r) (System/exit 1))
          ;; The call rebuilt from what was reviewed; a body file is sent through
          ;; stdin, so exactly the reviewed text is published.
          (let [proc (p/process (into [gh] (:argv d))
                                {:in (if (some? body-file) body-text "") :out :inherit :err :inherit :extra-env gh-env})]
            (System/exit (:exit @proc))))))))

;; ---------------------------------------------------------------------------
;; Bash guard (PreToolUse)

(def bypass-patterns
  [[#"(?s)\bgit\b.*\bpush\b.*--no-verify|(?s)\bgit\b.*--no-verify.*\bpush\b" "git push --no-verify skips the pre-push review"]
   [#"core\.hooksPath" "changing core.hooksPath removes the pre-push review"]
   [#"\bGIT_CONFIG_(?:COUNT|PARAMETERS|KEY_\d+|VALUE_\d+)\s*=|\bunset\b[^\n;&|]*\bGIT_CONFIG_|-u\s*GIT_CONFIG_" "changing GIT_CONFIG_* removes the pre-push review"]
   [#"\bCODEX_TASK_BOARD_PREPUSH_\w*\s*=|\bunset\b[^\n;&|]*\bCODEX_TASK_BOARD_PREPUSH_|-u\s*CODEX_TASK_BOARD_PREPUSH_" "the pre-push review settings must not be changed"]
   [#"(?:^|[\s;&|(`'\"])(?:/usr/local/bin|/usr/bin|/bin|/opt/[^\s;&|]*)/gh(?:\s|$|[;&|)])" "calling the real gh directly skips the pre-push review"]
   [#"\bGH_PROMPT_DISABLED\s*=|\bunset\b[^\n;&|]*\bGH_PROMPT_DISABLED|-u\s*GH_PROMPT_DISABLED" "gh must not prompt for unreviewed text"]
   [#"prepush-review/(?:requests|responses|service)\b" "the review service's request and answer files belong to the runner"]])

(defn bypass-reason [command]
  (some (fn [[re why]] (when (re-find re (str command)) why)) bypass-patterns))

(defn bash-guard! []
  (try
    (let [input (json/parse-string (slurp *in*) true)
          command (get-in input [:tool_input :command])]
      (when-let [why (bypass-reason command)]
        (println (json/generate-string
                  {:hookSpecificOutput
                   {:hookEventName "PreToolUse"
                    :permissionDecision "deny"
                    :permissionDecisionReason
                    (str "pre-push review: " why ". Pushes and PR/issue text get the normal code review before they reach GitHub;"
                         " if it refuses, fix the findings locally and retry.")}}))))
    (catch Exception _ nil)))

;; ---------------------------------------------------------------------------

(defn -main [& args]
  (case (first args)
    "pre-push" (System/exit (pre-push! (second args) (nth args 2 nil)))
    "gh" (gh-shim! (vec (rest args)))
    "bash-guard" (bash-guard!)
    (do (eprintln "usage: prepush_review.bb pre-push REMOTE URL | gh ARGS... | bash-guard")
        (System/exit 2))))

(when (= *file* (System/getProperty "babashka.file"))
  (apply -main *command-line-args*))
