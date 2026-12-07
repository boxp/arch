#!/usr/bin/env bb
;; BOXP-1109: the runner's normal code review, run BEFORE anything reaches
;; GitHub. Spec (Obsidian vault): Projects/task-board-prepush-review/spec.md.
;;
;; Entry points (all fail-closed: what the review did not pass is not sent):
;;   pre-push <remote> <url>   git pre-push hook (ref lines on stdin)
;;   gh <args...>              gh shim: reviews PR / issue text, then execs the real gh
;;   bash-guard                PreToolUse(Bash) hook: refuses common bypasses
;;
;; The review itself is the runner's run-codex-review! (same prompt, stop
;; criteria, ticket context and review history as the PR gate). This file only
;; works out what a push or a gh call would publish and hands it over.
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
(def runner-path (str (fs/path self-dir "task_board_runner.bb")))

(defn env
  ([k] (env k nil))
  ([k default] (let [v (System/getenv k)] (if (str/blank? v) default v))))

(defn eprintln [& xs]
  (binding [*out* *err*] (apply println xs)))

;; ---------------------------------------------------------------------------
;; The runner (one source for the review), loaded only when a review is needed.

(def runner
  (delay
    (binding [*ns* (create-ns 'user)]
      (load-file runner-path))
    (fn [sym] (or (resolve (symbol "user" (name sym)))
                  (throw (ex-info (str "runner function missing: " sym) {:reason "runner-unavailable"}))))))

(defn runner-fn [sym] (@runner sym))

(defn run-dir []
  (or (env "CODEX_TASK_BOARD_PREPUSH_RUN_DIR")
      (throw (ex-info "run directory unknown" {:reason "run-dir-unknown"}))))

(defn ticket-id []
  (or (env "CODEX_TASK_BOARD_PREPUSH_TICKET")
      (throw (ex-info "ticket unknown" {:reason "ticket-unknown"}))))

(defn sha256 [^String s]
  (let [d (.digest (java.security.MessageDigest/getInstance "SHA-256") (.getBytes s "UTF-8"))]
    (apply str (map #(format "%02x" %) d))))

(defn log! [m]
  (try
    (let [d (fs/path (run-dir) "prepush-review")]
      (fs/create-dirs d)
      (spit (str (fs/path d "log.jsonl"))
            (str (json/generate-string (assoc m :at (str (java.time.Instant/now)))) "\n")
            :append true))
    (catch Exception _ nil)))

(defn report-refusal! [what r]
  (eprintln (str "pre-push review: " what " was NOT sent (" (:reason r) ")."))
  (doseq [{:keys [severity location description]} (:items r)]
    (eprintln (str "  - " severity " " location ": " description)))
  (when-let [m (:message r)] (eprintln (str "  " m)))
  (eprintln (str "Nothing reached GitHub. Fix the findings locally (rewrite the unpublished commits or the text)"
                 " and retry; the new version is reviewed again. Do not bypass the review.")))

(defn refusal
  "What a failing run-codex-review! result tells the agent (no raw output)."
  [r]
  {:reason (name (or (:failure-kind r) :failed))
   :items (:blocking-items r)
   :message (or (some-> (:blocking-findings r) :path (#(str "findings: " %)))
                (some->> (:review-artifact r) (str "review output: "))
                (when-not (:blocking-items r) (:message r)))})

;; ---------------------------------------------------------------------------
;; git / gh helpers

(def zero-sha-re #"0+")

(defn run-bounded [cmd opts ms]
  (let [proc (p/process cmd (merge {:out :string :err :string} opts))
        r (deref proc ms ::timeout)]
    (if (= ::timeout r) (do (p/destroy-tree proc) {:exit 124 :out "" :err "timeout"}) r)))

(defn git! [& args]
  (let [r @(p/process (into ["git"] args) {:out :string :err :string})]
    (when-not (zero? (:exit r))
      (throw (ex-info (str "git failed: " (first args)) {:reason "git-failed"})))
    (:out r)))

(defn git-ok [& args]
  (let [r @(p/process (into ["git"] args) {:out :string :err :string})]
    (when (zero? (:exit r)) (str/trim (:out r)))))

(defn real-gh []
  (or (env "CODEX_TASK_BOARD_PREPUSH_REAL_GH")
      (let [shim (str (fs/path self-dir "prepush-bin"))]
        (some (fn [d] (let [f (fs/path d "gh")]
                        (when (and (fs/exists? d) (not= (str (fs/canonicalize d)) shim) (fs/executable? f))
                          (str f))))
              (remove str/blank? (str/split (env "PATH" "") #":"))))))

(defn gh-json [args]
  (when-let [gh (real-gh)]
    (let [r (run-bounded (into [gh] args) {:extra-env {"GH_PROMPT_DISABLED" "1"}} 30000)]
      (when (zero? (:exit r)) (try (json/parse-string (:out r) true) (catch Exception _ nil))))))

(defn slug-from-url [url]
  (second (re-find #"github\.com[:/]+([A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+?)(?:\.git)?/?$" (str url))))

(defn open-pr
  "{:url :base} of the open PR of `branch`, or nil."
  [slug branch]
  (when slug
    (when-let [pr (first (gh-json ["pr" "list" "--repo" slug "--head" branch "--state" "open"
                                   "--json" "url,baseRefName" "--limit" "1"]))]
      {:url (:url pr) :base (:baseRefName pr)})))

(defn default-branch [remote slug]
  (or (some-> (git-ok "symbolic-ref" "--short" (str "refs/remotes/" remote "/HEAD"))
              (str/replace-first (str remote "/") ""))
      (some-> (gh-json ["repo" "view" slug "--json" "defaultBranchRef"]) :defaultBranchRef :name)
      "main"))

;; ---------------------------------------------------------------------------
;; pre-push

(defn new-commits
  "Commits the push sends that the remote does not have yet (oldest first)."
  [remote local-sha remote-sha]
  (let [exclude (cond-> [(str "--remotes=" remote)]
                  (and remote-sha (not (re-matches zero-sha-re remote-sha))
                       (git-ok "cat-file" "-e" (str remote-sha "^{commit}")))
                  (conj (str "^" remote-sha)))]
    (remove str/blank? (str/split-lines (apply git! "rev-list" "--reverse" local-sha "--not" exclude)))))

(defn review-text
  "What the review reads for one pushed ref: the messages of every commit the
  push sends (intermediate commits included; they become public too) and the
  diff GitHub will show for the PR (merge base .. head)."
  [shas merge-base local-sha]
  (str "=== Commit messages this push publishes (oldest first)\n"
       (str/join "\n" (for [sha shas]
                        (git! "show" "-s" "--format=commit %H%nAuthor: %an <%ae>%n%n%B" sha)))
       "\n=== Diff (merge base " merge-base " .. " local-sha ")\n"
       (git! "-c" "core.quotepath=false" "diff" "--no-color" "--no-ext-diff" "--no-textconv" merge-base local-sha)))

(defn already-passed?
  "A passing pre-push review of this run for the same repository, head, merge
  base and stop criteria (a retried push is not reviewed again)."
  [slug head merge-base]
  (let [criteria ((runner-fn 'codex-review-criteria))]
    (some #(and (= slug (:slug %)) (= head (:head %)) (= merge-base (:merge-base %))
                (= criteria (:criteria %)) (true? (get-in % [:result :ok?])))
          ((runner-fn 'prepush-review-records) (run-dir)))))

(defn review-ref!
  "nil when the ref may be pushed, otherwise the refusal."
  [remote url line]
  (let [[local-ref local-sha remote-ref remote-sha] (str/split (str/trim line) #"\s+")]
    (cond
      (or (str/blank? local-ref) (re-matches zero-sha-re (str local-sha))) nil ; deletion
      (or (str/starts-with? (str remote-ref) "refs/tags/") (str/starts-with? (str local-ref) "refs/tags/"))
      {:reason "tag-push-undecidable"}
      :else
      (let [shas (new-commits remote local-sha remote-sha)]
        (when (seq shas)
          (let [slug (or (slug-from-url url) (str "unknown/" (subs (sha256 (str url)) 0 12)))
                branch (str/replace-first (str remote-ref) #"^refs/heads/" "")
                pr (open-pr (slug-from-url url) branch)
                base (or (:base pr) (default-branch remote (slug-from-url url)))
                _ (run-bounded ["git" "fetch" "-q" remote base] {} 60000)
                merge-base (or (git-ok "merge-base" (str "refs/remotes/" remote "/" base) local-sha)
                               (throw (ex-info "merge base unknown" {:reason "merge-base-unknown"})))]
            (if (already-passed? slug local-sha merge-base)
              (do (log! {:kind "push" :repo slug :head local-sha :ok true :reason "already-reviewed"}) nil)
              (let [started (System/nanoTime)
                    r ((runner-fn 'prepush-review!) (run-dir)
                       {:ticket-id (ticket-id) :slug slug :pr-url (:url pr) :head local-sha
                        :merge-base merge-base :diff (review-text shas merge-base local-sha)})]
                (log! {:kind "push" :repo slug :head local-sha :ok (boolean (:ok? r))
                       :reason (some-> (:failure-kind r) name) :ms (quot (- (System/nanoTime) started) 1000000)})
                (when-not (:ok? r) (refusal r))))))))))

(defn pre-push! [remote url]
  (try
    (let [lines (remove str/blank? (str/split-lines (slurp *in*)))
          refusals (doall (keep #(review-ref! remote url %) lines))]
      (if (empty? refusals)
        0
        (do (doseq [r refusals] (report-refusal! "push" r)) 1)))
    (catch clojure.lang.ExceptionInfo e
      (let [r {:reason (or (:reason (ex-data e)) "error")}]
        (log! {:kind "push" :ok false :reason (:reason r)})
        (report-refusal! "push" r)
        1))
    (catch Exception e
      (log! {:kind "push" :ok false :reason "error"})
      (report-refusal! "push" {:reason "error" :message (.getMessage e)})
      1)))

;; ---------------------------------------------------------------------------
;; gh shim: PR / issue text goes through the same review before it is sent.

(def gated-commands
  {["pr" "create"] {:need-title? true :need-body? true}
   ["pr" "edit"] {}
   ["pr" "comment"] {:need-body? true}
   ["pr" "review"] {}
   ["issue" "create"] {:need-title? true :need-body? true}
   ["issue" "edit"] {}
   ["issue" "comment"] {:need-body? true}
   ;; A comment given to close / reopen is published as well.
   ["pr" "close"] {}
   ["pr" "reopen"] {}
   ["issue" "close"] {}
   ["issue" "reopen"] {}
   ;; The subject / body of a merge commit becomes public history.
   ["pr" "merge"] {}})

(def refused-commands #{["gist" "create"] ["gist" "edit"] ["release" "create"] ["release" "edit"] ["release" "upload"]})

(def undecidable-flags #{"--fill" "--fill-first" "--fill-verbose" "--web" "-w" "--editor" "-e" "--template" "-T" "--recover"})

(def title-flags #{"--title" "-t" "--subject"})
(def body-flags #{"--body" "-b"})
;; Only for close / reopen: there --comment/-c carries the text (for pr review it is a switch).
(def comment-flags #{"--comment" "-c"})
(def body-file-flags #{"--body-file" "-F"})

(defn split-flag [a]
  (if-let [[_ n v] (re-matches #"(--[A-Za-z0-9-]+)=(.*)" (str a))] [n v] [a nil]))

(def value-flags
  "Flags whose value is a separate argument, so it is not taken for a command word."
  #{"-R" "--repo" "--hostname" "-t" "--title" "-b" "--body" "-F" "--body-file" "-c" "--comment" "--subject"})

(defn command-of
  "The first two command words, skipping flags (also global flags such as
  `gh --repo o/r pr create`) and their values."
  [args]
  (loop [[a & more] args, words []]
    (cond
      (or (nil? a) (= 2 (count words))) words
      (str/starts-with? (str a) "-") (recur (if (and (value-flags a) (not (str/includes? (str a) "="))) (rest more) more) words)
      :else (recur more (conj words a)))))

(defn parse-text-args [args & [comment-text?]]
  (loop [[a & more] args, acc {}]
    (if (nil? a)
      acc
      (let [[n inline] (split-flag a)
            take-value (fn [] (if inline [inline more] [(first more) (rest more)]))]
        (cond
          (undecidable-flags n) (recur more (assoc acc :undecidable n))
          (title-flags n) (let [[v r] (take-value)] (recur r (assoc acc :title v :title? true)))
          (or (body-flags n) (and comment-text? (comment-flags n))) (let [[v r] (take-value)] (recur r (assoc acc :body v :body? true)))
          (body-file-flags n) (let [[v r] (take-value)] (recur r (assoc acc :body-file v :body? true)))
          (#{"--repo" "-R"} n) (let [[v r] (take-value)] (recur r (assoc acc :repo v)))
          :else (recur more acc))))))

(defn api-write? [args]
  (let [rest-args (rest (drop-while #(not= "api" %) args))]
    (loop [[a & more] rest-args, st {:method nil :fields [] :input? false :endpoint nil}]
      (if (nil? a)
        (let [method (some-> (:method st) str/upper-case)
              graphql? (= "graphql" (:endpoint st))]
          (cond
            graphql? (boolean (or (:input? st) (some #(re-find #"(?i)\bmutation\b" %) (:fields st))))
            (and method (not (#{"GET" "HEAD"} method))) true
            (and (nil? method) (or (seq (:fields st)) (:input? st))) true
            :else false))
        (let [[n inline] (split-flag a)
              value (fn [] (if inline [inline more] [(first more) (rest more)]))]
          (cond
            (#{"-X" "--method"} n) (let [[v r] (value)] (recur r (assoc st :method v)))
            (#{"-f" "-F" "--field" "--raw-field"} n) (let [[v r] (value)] (recur r (update st :fields conj (str v))))
            (= "--input" n) (let [[_ r] (value)] (recur r (assoc st :input? true)))
            (#{"-H" "--header" "-q" "--jq" "-t" "--template" "--hostname" "--cache" "-p" "--preview"} n)
            (let [[_ r] (value)] (recur r st))
            (str/starts-with? (str n) "-") (recur more st)
            (nil? (:endpoint st)) (recur more (assoc st :endpoint a))
            :else (recur more st)))))))

(defn gh-decision
  "{:action :pass|:refuse|:review ...} for gh `args` (pure; no I/O)."
  [args]
  (let [cmd (command-of args)]
    (cond
      (refused-commands cmd) {:action :refuse :reason (str "gh " (str/join " " cmd) " publishes content the review cannot see")}
      (and (= "api" (first cmd)) (api-write? args))
      {:action :refuse :reason "gh api writes are not reviewed; use gh pr/issue create, edit or comment with explicit text"}
      (gated-commands cmd)
      (let [{:keys [need-title? need-body?]} (gated-commands cmd)
            t (parse-text-args args (#{"close" "reopen"} (second cmd)))]
        (cond
          (:undecidable t) {:action :refuse :reason (str (:undecidable t) " leaves the text undecided; pass --title and --body/--body-file")}
          (or (and need-title? (not (:title? t))) (and need-body? (not (:body? t))))
          {:action :refuse :reason "the title or body is not given; pass --title and --body/--body-file"}
          (not (or (:title? t) (:body? t))) {:action :pass}
          :else {:action :review :cmd cmd :text t}))
      :else {:action :pass})))

(defn replace-body-file [args path]
  (loop [[a & more] args, out []]
    (if (nil? a)
      out
      (let [[n inline] (split-flag a)]
        (cond
          (and (body-file-flags n) inline) (recur more (conj out (str n "=" path)))
          (body-file-flags n) (recur (rest more) (conj out n path))
          :else (recur more (conj out a)))))))

(defn text-approved-path [] (fs/path (run-dir) "prepush-review" "text-approved.edn"))

(defn text-approved? [fp]
  (try (let [f (text-approved-path)]
         (and (fs/exists? f) (contains? (set (edn/read-string (slurp (str f)))) fp)))
       (catch Exception _ false)))

(defn record-text-approved! [fp]
  (let [f (text-approved-path)
        current (try (if (fs/exists? f) (set (edn/read-string (slurp (str f)))) #{}) (catch Exception _ #{}))
        tmp (str f ".tmp-" (java.util.UUID/randomUUID))]
    (fs/create-dirs (fs/parent f))
    (spit tmp (pr-str (conj current fp)))
    (fs/move tmp (str f) {:replace-existing true :atomic-move true})))

(defn review-gh-text!
  "Reviews the text a gh call publishes with the normal review. Returns
  {:ok? ..} or a refusal map."
  [slug content]
  (let [criteria ((runner-fn 'codex-review-criteria))
        fp (sha256 (str slug "\n" criteria "\n" content))]
    (if (text-approved? fp)
      (do (log! {:kind "gh" :repo slug :ok true :reason "already-reviewed"}) {:ok? true})
      (let [url (str "https://github.com/" slug "/pull/text-" (subs fp 0 12))
            r ((runner-fn 'run-codex-review!) (run-dir) url
               {:ticket-id (ticket-id) :pr-urls [url] :head nil
                :local-diff (str "=== Text this gh call publishes on GitHub (title, body or comment; it is not code)\n" content)})]
        (log! {:kind "gh" :repo slug :ok (boolean (:ok? r)) :reason (some-> (:failure-kind r) name)})
        (if (:ok? r) (do (record-text-approved! fp) {:ok? true}) (refusal r))))))

(defn gh-shim! [args]
  (let [gh (real-gh)
        d (gh-decision args)
        exec! (fn [args] (p/exec (into [gh] args)))]
    (when-not gh
      (eprintln "pre-push review: the real gh was not found")
      (System/exit 127))
    (case (:action d)
      :pass (exec! args)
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
            r (try (review-gh-text! slug content)
                   (catch clojure.lang.ExceptionInfo e {:reason (or (:reason (ex-data e)) "error")})
                   (catch Exception e {:reason "error" :message (.getMessage e)}))]
        (if-not (:ok? r)
          (do (report-refusal! (str "gh " (str/join " " (:cmd d))) r) (System/exit 1))
          (exec! (if body-file
                   (let [copy (str (fs/path (run-dir) "prepush-review" (str "sent-" (sha256 body-text) ".md")))]
                     (spit copy body-text)
                     (replace-body-file args copy))
                   args)))))))

;; ---------------------------------------------------------------------------
;; Bash guard (PreToolUse)

(def bypass-patterns
  [[#"(?s)\bgit\b.*\bpush\b.*--no-verify|(?s)\bgit\b.*--no-verify.*\bpush\b" "git push --no-verify skips the pre-push review"]
   [#"core\.hooksPath" "changing core.hooksPath removes the pre-push review"]
   [#"\bGIT_CONFIG_(?:COUNT|PARAMETERS|KEY_\d+|VALUE_\d+)\s*=|\bunset\b[^\n;&|]*\bGIT_CONFIG_|-u\s*GIT_CONFIG_" "changing GIT_CONFIG_* removes the pre-push review"]
   [#"\bCODEX_TASK_BOARD_PREPUSH_\w*\s*=|\bunset\b[^\n;&|]*\bCODEX_TASK_BOARD_PREPUSH_|-u\s*CODEX_TASK_BOARD_PREPUSH_" "the pre-push review settings must not be changed"]
   [#"(?:^|[\s;&|(`'\"])(?:/usr/local/bin|/usr/bin|/bin|/opt/[^\s;&|]*)/gh(?:\s|$|[;&|)])" "calling the real gh directly skips the pre-push review"]])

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
