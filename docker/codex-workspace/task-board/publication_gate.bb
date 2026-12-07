#!/usr/bin/env bb
;; BOXP-1109: publication gate. A Task Board agent's push and its PR / issue
;; text are reviewed for publication BEFORE anything reaches GitHub; only
;; content judged publishable is sent. Spec (Obsidian vault):
;; Projects/task-board-publication-gate/spec.md.
;;
;; Entry points (all fail-closed: anything not judged publishable is not sent):
;;   pre-push <remote> <url>   git pre-push hook (ref lines on stdin)
;;   gh <args...>              gh shim: reviews gated text, then execs the real gh
;;   bash-guard                PreToolUse(Bash) hook: refuses common gate bypasses
;;
;; Threat model: an agent that publishes non-public information by mistake.
;; Deliberate bypass by an agent holding the credentials is out of scope (the
;; Bash guard only refuses the common forms).
(ns publication-gate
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

(defn env-long [k default]
  (try (Long/parseLong (str/trim (env k (str default)))) (catch Exception _ default)))

(defn max-bytes [] (env-long "CODEX_TASK_BOARD_PUBLICATION_MAX_BYTES" (* 512 1024)))
(defn timeout-ms [] (* 1000 (env-long "CODEX_TASK_BOARD_PUBLICATION_TIMEOUT_SECONDS" 600)))

;; ---------------------------------------------------------------------------
;; Redaction: the runner's own rule (one source), loaded only when a review runs.

(def runner-redact
  (delay
    (binding [*ns* (create-ns 'user)]
      (load-file runner-path))
    (resolve 'user/redact-secret-lines)))

(defn redact [text]
  (if-let [f @runner-redact]
    (f text)
    (throw (ex-info "redaction unavailable" {:reason "redaction-unavailable"}))))

;; ---------------------------------------------------------------------------
;; State: approved fingerprints and a log without content.

(defn state-dir []
  (when-let [d (env "CODEX_TASK_BOARD_PUBLICATION_DIR")]
    (fs/create-dirs d)
    d))

(defn sha256 [^String s]
  (let [d (.digest (java.security.MessageDigest/getInstance "SHA-256") (.getBytes s "UTF-8"))]
    (apply str (map #(format "%02x" %) d))))

(defn fingerprint [kind slug content]
  (sha256 (str kind "\n" slug "\n" content)))

(defn approved-path [] (some-> (state-dir) (fs/path "approved.edn") str))

(defn approved? [fp]
  (try
    (when-let [path (approved-path)]
      (when (fs/exists? path)
        (contains? (set (edn/read-string (slurp path))) fp)))
    (catch Exception _ false)))

(defn record-approved! [fp]
  (when-let [path (approved-path)]
    (let [current (try (if (fs/exists? path) (set (edn/read-string (slurp path))) #{})
                       (catch Exception _ #{}))
          tmp (str path ".tmp-" (java.util.UUID/randomUUID))]
      (spit tmp (pr-str (conj current fp)))
      (fs/move tmp path {:replace-existing true :atomic-move true}))))

(defn log! [m]
  (try
    (when-let [d (state-dir)]
      (spit (str (fs/path d "log.jsonl"))
            (str (json/generate-string (assoc m :at (str (java.time.Instant/now)))) "\n")
            :append true))
    (catch Exception _ nil)))

(defn eprintln [& xs]
  (binding [*out* *err*] (apply println xs)))

;; ---------------------------------------------------------------------------
;; Reviewer

(def review-policy
  (str
   "PUBLICATION_GATE\n"
   "You decide whether the content below may be published on GitHub. It has NOT been sent yet; once sent it\n"
   "cannot be taken back (old commits and edit history stay readable). Judge every line, including commit\n"
   "messages, intermediate commits, ref names and PR or issue text.\n"
   "Not publishable: credentials or secret values (even redacted placeholders that reveal where one lives are\n"
   "fine, real values are not); and non-public operational information: private schedules or dates of\n"
   "recurring jobs, names of private occurrences or events, counts, breakdowns or results observed from private\n"
   "systems or live infrastructure, a mapping between internal tickets and such private findings, personal\n"
   "information beyond the commit identity, internal host names or addresses, and anything the task context\n"
   "below describes as private, internal or only for the ticket Notes. Use the task context to recognise such\n"
   "information; the task context itself is never published, so do not count its presence here as a problem.\n"
   "Publishable: code, tests and fixtures with synthetic data, general design descriptions, ticket ids, and\n"
   "anything that does not carry the information above.\n"
   "If a part cannot be judged (for example a binary file whose content is not shown), say so as a finding\n"
   "unless its name and the context make clear it carries none of the above.\n"
   "Output exactly one line PUBLICATION_RESULT: publishable when everything may be published. Otherwise output\n"
   "PUBLICATION_RESULT: blocked followed by one line per problem: PUBLICATION_FINDING: <file:line, commit or\n"
   "field> | <what kind of information it is and why it must not be published>. Do not quote the information\n"
   "itself in a finding. Output nothing else.\n"))

(defn classify-review
  "{:verdict :publishable|:blocked|:invalid :findings [..] :reason}"
  [text]
  (let [lines (map str/trim (str/split-lines (str text)))
        results (keep #(second (re-matches #"PUBLICATION_RESULT:\s*(publishable|blocked)" %)) lines)
        findings (keep #(when-let [[_ loc why] (re-matches #"PUBLICATION_FINDING:\s*(\S.*?)\s*\|\s*(\S.*)" %)]
                          {:location loc :reason why})
                       lines)
        malformed (filter #(and (str/starts-with? % "PUBLICATION_FINDING:")
                                (not (re-matches #"PUBLICATION_FINDING:\s*(\S.*?)\s*\|\s*(\S.*)" %)))
                          lines)]
    (cond
      (not= 1 (count results)) {:verdict :invalid :reason "result-line-count"}
      (seq malformed) {:verdict :invalid :reason "malformed-finding"}
      (= "publishable" (first results))
      (if (seq findings) {:verdict :invalid :reason "publishable-with-findings"} {:verdict :publishable})
      (empty? findings) {:verdict :invalid :reason "blocked-without-findings"}
      :else {:verdict :blocked :findings (vec findings)})))

(defn review-args []
  (try (vec (json/parse-string (env "CODEX_TASK_BOARD_PUBLICATION_REVIEW_ARGS" "[]")))
       (catch Exception _ [])))

(defn run-reviewer!
  "Runs the reviewer on `prompt`; returns the text of its final message or
  throws ex-info with :reason. The test override is a shell command that reads
  the prompt on stdin and prints its answer."
  [prompt]
  (let [work (str (fs/create-temp-dir {:prefix "publication-review-"}))
        out-file (str (fs/path work "last-message.md"))
        override (env "CODEX_TASK_BOARD_PUBLICATION_REVIEWER")
        cmd (if override
              ["sh" "-c" override]
              (into ["codex" "exec" "--skip-git-repo-check" "--sandbox" "read-only"
                     "--cd" work "--output-last-message" out-file]
                    (conj (review-args) "-")))
        proc (p/process cmd {:in prompt :out :string :err :string :dir work})
        r (deref proc (timeout-ms) ::timeout)]
    (try
      (cond
        (= ::timeout r) (do (p/destroy-tree proc)
                            (throw (ex-info "review timed out" {:reason "timeout"})))
        (not (zero? (:exit r))) (throw (ex-info "reviewer failed" {:reason "reviewer-failed"}))
        override (:out r)
        (fs/exists? out-file) (slurp out-file)
        :else (throw (ex-info "reviewer wrote no answer" {:reason "no-answer"})))
      (finally (try (fs/delete-tree work) (catch Exception _ nil))))))

(defn read-context []
  (let [path (some-> (state-dir) (fs/path "context.md"))]
    (when-not (and path (fs/exists? path))
      (throw (ex-info "task context unavailable" {:reason "context-unavailable"})))
    (slurp (str path))))

(defn decide!
  "Reviews `content` (kind :push or :gh) unless the same fingerprint was already
  approved. Returns {:ok? bool :reason .. :findings ..}. Never throws."
  [kind slug content]
  (let [started (System/nanoTime)
        fp (fingerprint (name kind) slug content)
        done (fn [r]
               (log! {:kind (name kind) :repo slug :fingerprint fp :ok (:ok? r) :reason (:reason r)
                      :findings (count (:findings r)) :ms (quot (- (System/nanoTime) started) 1000000)})
               r)]
    (try
      (cond
        (approved? fp) (done {:ok? true :reason "already-approved"})
        (> (count (.getBytes ^String content "UTF-8")) (max-bytes))
        (done {:ok? false :reason "too-large"})
        :else
        (let [prompt (str review-policy "\n"
                          "TASK CONTEXT (private, never published; redacted):\n\n" (redact (read-context)) "\n\n"
                          "REPOSITORY: " slug " (treated as public)\n\n"
                          "CONTENT TO BE PUBLISHED (redacted):\n\n" (redact content) "\n")
              c (classify-review (run-reviewer! prompt))]
          (case (:verdict c)
            :publishable (do (record-approved! fp) (done {:ok? true :reason "publishable"}))
            :blocked (done {:ok? false :reason "blocked" :findings (:findings c)})
            (done {:ok? false :reason (str "invalid-review:" (:reason c))}))))
      (catch clojure.lang.ExceptionInfo e
        (done {:ok? false :reason (or (:reason (ex-data e)) "error")}))
      (catch Exception _
        (done {:ok? false :reason "error"})))))

(defn report-refusal! [what r]
  (eprintln (str "publication gate: " what " was NOT sent (" (:reason r) ")."))
  (doseq [{:keys [location reason]} (:findings r)]
    (eprintln (str "  - " location ": " reason)))
  (eprintln (str "Nothing reached GitHub. Fix the content locally (rewrite the unpublished commits or the text)"
                 " and retry. Do not bypass the gate.")))

;; ---------------------------------------------------------------------------
;; Repository visibility

(defn real-gh []
  (or (env "CODEX_TASK_BOARD_PUBLICATION_REAL_GH")
      (let [shim (str (fs/path self-dir "publication-bin"))]
        (some (fn [d] (let [f (fs/path d "gh")]
                        (when (and (not= (str (fs/canonicalize d {:nofollow-links false})) shim)
                                   (fs/executable? f))
                          (str f))))
              (remove str/blank? (str/split (env "PATH" "") #":"))))))

(defn run-bounded [cmd opts ms]
  (let [proc (p/process cmd (merge {:out :string :err :string} opts))
        r (deref proc ms ::timeout)]
    (if (= ::timeout r) (do (p/destroy-tree proc) {:exit 124 :out "" :err "timeout"}) r)))

(defn slug-from-url [url]
  (second (re-find #"github\.com[:/]+([A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+?)(?:\.git)?/?$" (str url))))

(defn private-repo?
  "True only when GitHub confirms PRIVATE; anything else is treated as public."
  [slug]
  (boolean
   (when-let [gh (and slug (real-gh))]
     (let [r (run-bounded [gh "repo" "view" slug "--json" "visibility" "--jq" ".visibility"]
                          {:extra-env {"GH_PROMPT_DISABLED" "1"}} 30000)]
       (and (zero? (:exit r)) (= "PRIVATE" (str/trim (:out r))))))))

;; ---------------------------------------------------------------------------
;; pre-push

(def zero-sha-re #"0+")

(defn git! [& args]
  (let [r @(p/process (into ["git"] args) {:out :string :err :string})]
    (when-not (zero? (:exit r))
      (throw (ex-info (str "git failed: " (first args)) {:reason "git-failed"})))
    (:out r)))

(defn object-exists? [sha]
  (zero? (:exit @(p/process ["git" "cat-file" "-e" (str sha "^{commit}")] {:out :string :err :string}))))

(defn push-content
  "Text of everything new that the push sends: per ref the ref name and every
  commit not on the remote (intermediate commits included), each with identity,
  full message and its diff. Throws ex-info :reason on an undecidable push."
  [remote lines]
  (let [parts
        (for [line lines
              :let [[local-ref local-sha remote-ref remote-sha] (str/split (str/trim line) #"\s+")]
              :when (seq local-ref)
              :when (not (re-matches zero-sha-re (str local-sha)))]
          (do
            (when (or (str/starts-with? (str remote-ref) "refs/tags/") (str/starts-with? (str local-ref) "refs/tags/"))
              (throw (ex-info "tag push" {:reason "tag-push-undecidable"})))
            (let [exclude (cond-> [(str "--remotes=" remote)]
                            (and remote-sha (not (re-matches zero-sha-re remote-sha)) (object-exists? remote-sha))
                            (conj (str "^" remote-sha)))
                  shas (remove str/blank? (str/split-lines (apply git! "rev-list" "--reverse" local-sha "--not" exclude)))]
              (when (seq shas)
                (str "=== ref " remote-ref "\n"
                     (str/join "\n"
                               (for [sha shas]
                                 (git! "-c" "core.quotepath=false" "show" "--no-color" "--no-ext-diff" "--no-textconv"
                                       "--cc" "--patch"
                                       "--format=commit %H%nAuthor: %an <%ae>%nCommitter: %cn <%ce>%n%n%B%n--- diff"
                                       sha))))))))]
    (str/join "\n" (remove nil? (doall parts)))))

(defn pre-push! [remote url]
  (let [lines (str/split-lines (slurp *in*))
        github-slug (slug-from-url url)
        slug (or github-slug (str "unknown:" (sha256 (str url))))]
    (try
      (let [content (push-content remote lines)]
        (cond
          (str/blank? content) (do (log! {:kind "push" :repo slug :ok true :reason "nothing-new"}) 0)
          (private-repo? github-slug) (do (log! {:kind "push" :repo slug :ok true :reason "private-repo"}) 0)
          :else (let [r (decide! :push slug content)]
                  (if (:ok? r) 0 (do (report-refusal! "push" r) 1)))))
      (catch clojure.lang.ExceptionInfo e
        (let [r {:ok? false :reason (or (:reason (ex-data e)) "error")}]
          (log! {:kind "push" :repo slug :ok false :reason (:reason r)})
          (report-refusal! "push" r)
          1)))))

;; ---------------------------------------------------------------------------
;; gh shim

(def gated-commands
  {["pr" "create"] {:need-title? true :need-body? true}
   ["pr" "edit"] {}
   ["pr" "comment"] {:need-body? true}
   ["pr" "review"] {}
   ["issue" "create"] {:need-title? true :need-body? true}
   ["issue" "edit"] {}
   ["issue" "comment"] {:need-body? true}})

(def refused-commands #{["gist" "create"] ["gist" "edit"] ["release" "create"] ["release" "edit"] ["release" "upload"]})

(def undecidable-flags #{"--fill" "--fill-first" "--fill-verbose" "--web" "-w" "--editor" "-e" "--template" "-T" "--recover"})

(def title-flags #{"--title" "-t"})
(def body-flags #{"--body" "-b"})
(def body-file-flags #{"--body-file" "-F"})

(defn split-flag
  "[name inline-value-or-nil] for an argument like --x=v, -x or --x."
  [a]
  (if-let [[_ n v] (re-matches #"(--[A-Za-z0-9-]+)=(.*)" (str a))] [n v] [a nil]))

(defn command-of [args]
  (vec (take 2 (take-while #(not (str/starts-with? (str %) "-")) args))))

(defn parse-text-args
  "Walks gh args; returns {:title :body :body-file :undecidable flag :repo}."
  [args]
  (loop [[a & more] args, acc {}]
    (if (nil? a)
      acc
      (let [[n inline] (split-flag a)
            take-value (fn [] (if inline [inline more] [(first more) (rest more)]))]
        (cond
          (undecidable-flags n) (recur more (assoc acc :undecidable n))
          (title-flags n) (let [[v r] (take-value)] (recur r (assoc acc :title v :title? true)))
          (body-flags n) (let [[v r] (take-value)] (recur r (assoc acc :body v :body? true)))
          (body-file-flags n) (let [[v r] (take-value)] (recur r (assoc acc :body-file v :body? true)))
          (#{"--repo" "-R"} n) (let [[v r] (take-value)] (recur r (assoc acc :repo v)))
          :else (recur more acc))))))

(defn api-write?
  "True for a gh api call that may write (anything but a read or a graphql query)."
  [args]
  (let [rest-args (rest (drop-while #(not= "api" %) args))]
    (loop [[a & more] rest-args, st {:method nil :fields [] :input? false :endpoint nil}]
      (if (nil? a)
        (let [method (some-> (:method st) str/upper-case)
              graphql? (= "graphql" (:endpoint st))]
          (cond
            graphql? (or (:input? st) (some #(re-find #"(?i)\bmutation\b" %) (:fields st)))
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

(defn gh-repo-info
  "{:slug :private?} of the target repository via the real gh."
  [gh repo-arg]
  (let [r (run-bounded (cond-> [gh "repo" "view"] repo-arg (conj repo-arg) true (into ["--json" "nameWithOwner,visibility"]))
                       {:extra-env {"GH_PROMPT_DISABLED" "1"}} 30000)
        info (when (zero? (:exit r)) (try (json/parse-string (:out r) true) (catch Exception _ nil)))]
    {:slug (or (:nameWithOwner info) (when repo-arg (str "unknown:" repo-arg)) "unknown")
     :private? (= "PRIVATE" (:visibility info))}))

(defn replace-body-file
  "args with every body-file value replaced by `path` (the reviewed copy)."
  [args path]
  (loop [[a & more] args, out []]
    (if (nil? a)
      out
      (let [[n inline] (split-flag a)]
        (cond
          (and (body-file-flags n) inline) (recur more (conj out (str n "=" path)))
          (body-file-flags n) (recur (rest more) (conj out n path))
          :else (recur more (conj out a)))))))

(defn gh-decision
  "{:action :pass|:refuse|:review ...} for gh `args` (pure; no I/O)."
  [args]
  (let [cmd (command-of args)]
    (cond
      (refused-commands cmd) {:action :refuse :reason (str "gh " (str/join " " cmd) " publishes content the gate cannot review")}
      (and (= "api" (first cmd)) (api-write? args))
      {:action :refuse :reason "gh api writes are not reviewed; use gh pr/issue create, edit or comment with explicit text"}
      (gated-commands cmd)
      (let [{:keys [need-title? need-body?]} (gated-commands cmd)
            t (parse-text-args (drop 2 args))]
        (cond
          (:undecidable t) {:action :refuse :reason (str (:undecidable t) " leaves the text undecided; pass --title and --body/--body-file")}
          (or (and need-title? (not (:title? t))) (and need-body? (not (:body? t))))
          {:action :refuse :reason "the title or body is not given; pass --title and --body/--body-file"}
          (not (or (:title? t) (:body? t))) {:action :pass}
          :else {:action :review :cmd cmd :text t}))
      :else {:action :pass})))

(defn exec-real-gh! [gh args]
  (p/exec (into [gh] args)))

(defn gh-shim! [args]
  (let [gh (real-gh)
        d (gh-decision args)]
    (when-not gh
      (eprintln "publication gate: the real gh was not found")
      (System/exit 127))
    (case (:action d)
      :pass (exec-real-gh! gh args)
      :refuse (do (log! {:kind "gh" :ok false :reason "undecidable"})
                  (report-refusal! (str "gh " (str/join " " (command-of args))) {:reason (:reason d)})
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
            {:keys [slug private?]} (gh-repo-info gh repo)
            content (str "=== gh " (str/join " " (:cmd d)) "\n"
                         (when (some? title) (str "--- title\n" title "\n"))
                         (when (some? body-text) (str "--- body\n" body-text "\n")))
            r (if private?
                (do (log! {:kind "gh" :repo slug :ok true :reason "private-repo"}) {:ok? true})
                (decide! :gh slug content))]
        (if-not (:ok? r)
          (do (report-refusal! (str "gh " (str/join " " (:cmd d))) r) (System/exit 1))
          (let [args' (if body-file
                        (let [copy (str (fs/path (or (state-dir) (str (fs/create-temp-dir)))
                                                 (str "sent-" (sha256 body-text) ".md")))]
                          (spit copy body-text)
                          (replace-body-file args copy))
                        args)]
            (exec-real-gh! gh args')))))))

;; ---------------------------------------------------------------------------
;; Bash guard (PreToolUse)

(def bypass-patterns
  [[#"(?s)\bgit\b.*\bpush\b.*--no-verify|(?s)\bgit\b.*--no-verify.*\bpush\b" "git push --no-verify skips the publication gate"]
   [#"core\.hooksPath" "changing core.hooksPath removes the publication gate"]
   [#"\bGIT_CONFIG_(?:COUNT|PARAMETERS|KEY_\d+|VALUE_\d+)\s*=|\bunset\b[^\n;&|]*\bGIT_CONFIG_|-u\s*GIT_CONFIG_" "changing GIT_CONFIG_* removes the publication gate"]
   [#"\bCODEX_TASK_BOARD_PUBLICATION_\w*\s*=|\bunset\b[^\n;&|]*\bCODEX_TASK_BOARD_PUBLICATION_|-u\s*CODEX_TASK_BOARD_PUBLICATION_" "the publication gate settings must not be changed"]
   [#"(?:^|[\s;&|(`'\"])(?:/usr/local/bin|/usr/bin|/bin|/opt/[^\s;&|]*)/gh(?:\s|$|[;&|)])" "calling the real gh directly skips the publication gate"]])

(defn bypass-reason [command]
  (some (fn [[re why]] (when (re-find re (str command)) why)) bypass-patterns))

(defn bash-guard! []
  (try
    (let [input (json/parse-string (slurp *in*) true)
          command (get-in input [:tool_input :command])]
      (when-let [why (bypass-reason command)]
        (log! {:kind "bash-guard" :ok false :reason "bypass"})
        (println (json/generate-string
                  {:hookSpecificOutput
                   {:hookEventName "PreToolUse"
                    :permissionDecision "deny"
                    :permissionDecisionReason
                    (str "publication gate: " why ". Pushes and PR/issue text are reviewed before they reach GitHub;"
                         " if the gate refuses, fix the content locally and retry.")}}))))
    (catch Exception _ nil)))

;; ---------------------------------------------------------------------------

(defn -main [& args]
  (case (first args)
    "pre-push" (System/exit (pre-push! (second args) (nth args 2 nil)))
    "gh" (gh-shim! (vec (rest args)))
    "bash-guard" (bash-guard!)
    (do (eprintln "usage: publication_gate.bb pre-push REMOTE URL | gh ARGS... | bash-guard")
        (System/exit 2))))

(when (= *file* (System/getProperty "babashka.file"))
  (apply -main *command-line-args*))
