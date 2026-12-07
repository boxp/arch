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
                                (if (map? r) r {:ok? false :reason "review-answer-unreadable"}))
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

(def undecidable-flags #{"--fill" "--fill-first" "--fill-verbose" "-f" "--web" "-w" "--editor" "-e" "--template" "-T" "--recover"})

(def title-flags #{"--title" "-t" "--subject"})
(def body-flags #{"--body" "-b"})
;; Only for close / reopen: there --comment/-c carries the text (for pr review it is a switch).
(def comment-flags #{"--comment" "-c"})
(def body-file-flags #{"--body-file" "-F"})

(defn split-flag
  "[name inline-value] of `--name=value` (the value may span lines); [a nil] otherwise."
  [a]
  (if-let [[_ n v] (re-matches #"(?s)(--[A-Za-z0-9-]+)=(.*)" (str a))] [n v] [a nil]))

(defn expand-short
  "A cluster of short flags as gh (pflag) reads it: `-dwb text` is -d -w -b text,
  `-bText` / `-b=Text` is -b Text. `value-shorts` are the letters that take a
  value (the rest of the cluster, or the next argument). nil when `a` is not a
  cluster."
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

(def text-value-shorts
  "Short flags that take a value, per gated command (gh 2.x; -R is global). A
  letter that is a switch in one command and takes a value in another (pr
  review -a / -r, pr merge -m / -r / -s) is listed only where it takes one."
  {["pr" "create"] #{"t" "b" "F" "T" "a" "B" "H" "l" "m" "p" "r"}
   ["pr" "edit"] #{"t" "b" "F" "B"}
   ["pr" "comment"] #{"b" "F"}
   ["pr" "review"] #{"b" "F"}
   ["pr" "merge"] #{"t" "b" "F" "A"}
   ["pr" "close"] #{"c"}
   ["pr" "reopen"] #{"c"}
   ["issue" "create"] #{"t" "b" "F" "T" "a" "l" "m" "p"}
   ["issue" "edit"] #{"t" "b" "F"}
   ["issue" "comment"] #{"b" "F"}
   ["issue" "close"] #{"c" "r"}
   ["issue" "reopen"] #{"c"}})

(defn value-shorts-of [cmd] (conj (get text-value-shorts cmd #{}) "R"))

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

(defn parse-text-args [args cmd]
  (let [shorts (value-shorts-of cmd)
        comment-text? (#{"close" "reopen"} (second cmd))]
    (loop [[a & more] args, acc {}]
      (if (nil? a)
        acc
        (if-let [expanded (expand-short a shorts)]
          (recur (concat expanded more) acc)
          (let [[n inline] (split-flag a)
                take-value (fn [] (if inline [inline more] [(first more) (rest more)]))]
            (cond
              (= "--" a) acc
              (undecidable-flags n) (recur more (assoc acc :undecidable n))
              (title-flags n) (let [[v r] (take-value)] (recur r (assoc acc :title v :title? true)))
              (or (body-flags n) (and comment-text? (comment-flags n))) (let [[v r] (take-value)] (recur r (assoc acc :body v :body? true)))
              (body-file-flags n) (let [[v r] (take-value)] (recur r (assoc acc :body-file v :body? true)))
              (#{"--repo" "-R"} n) (let [[v r] (take-value)] (recur r (assoc acc :repo v)))
              ;; Some other flag spelled with its value inline: nothing to take.
              :else (recur more acc))))))))

(def api-value-shorts #{"X" "f" "F" "H" "q" "t" "p"})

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
  (let [cmd (command-of args)]
    (cond
      (refused-commands cmd) {:action :refuse :reason (str "gh " (str/join " " cmd) " publishes content the review cannot see")}
      (and (= "api" (first cmd)) (api-write? args))
      {:action :refuse :reason "gh api writes are not reviewed; use gh pr/issue create, edit or comment with explicit text"}
      (gated-commands cmd)
      (let [{:keys [need-title? need-body?]} (gated-commands cmd)
            t (parse-text-args args cmd)]
        (cond
          (:undecidable t) {:action :refuse :reason (str (:undecidable t) " leaves the text undecided; pass --title and --body/--body-file")}
          (or (and need-title? (not (:title? t))) (and need-body? (not (:body? t))))
          {:action :refuse :reason "the title or body is not given; pass --title and --body/--body-file"}
          (not (or (:title? t) (:body? t))) {:action :pass}
          :else {:action :review :cmd cmd :text t}))
      :else {:action :pass})))

(defn replace-body-file [args path cmd]
  (loop [[a & more] args, out []]
    (if (nil? a)
      out
      (let [[n inline] (split-flag a)
            expanded (expand-short a (value-shorts-of cmd))]
        (cond
          (some #{"-F"} expanded) (recur (concat expanded more) out)
          (and (body-file-flags n) inline) (recur more (conj out (str n "=" path)))
          (body-file-flags n) (recur (rest more) (conj out n path))
          :else (recur more (conj out a)))))))

(defn real-gh []
  (or (env "CODEX_TASK_BOARD_PREPUSH_REAL_GH")
      (let [shim (str (fs/path self-dir "prepush-bin"))]
        (some (fn [d] (let [f (fs/path d "gh")]
                        (when (and (fs/exists? d) (not= (str (fs/canonicalize d)) shim) (fs/executable? f))
                          (str f))))
              (remove str/blank? (str/split (env "PATH" "") #":"))))))

(defn gh-json [args]
  (when-let [gh (real-gh)]
    (let [proc (p/process (into [gh] args) {:out :string :err :string :extra-env {"GH_PROMPT_DISABLED" "1"}})
          r (deref proc 30000 ::timeout)]
      (if (= ::timeout r)
        (do (p/destroy-tree proc) nil)
        (when (zero? (:exit r)) (try (json/parse-string (:out r) true) (catch Exception _ nil)))))))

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
            r (try (request! {:kind :text :slug slug :content content})
                   (catch clojure.lang.ExceptionInfo e {:reason (or (:reason (ex-data e)) "error")})
                   (catch Exception e {:reason "error" :message (.getMessage e)}))]
        (if-not (:ok? r)
          (do (report-refusal! (str "gh " (str/join " " (:cmd d))) r) (System/exit 1))
          (exec! (if body-file
                   (let [copy (str (fs/path (run-dir) "prepush-review" (str "sent-" (sha256 body-text) ".md")))]
                     (spit copy body-text)
                     (replace-body-file args copy (:cmd d)))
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
