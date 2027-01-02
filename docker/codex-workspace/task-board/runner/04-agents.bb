
(def review-designation-marker-re
  ;; Spec rule 3.4 (fail-closed): any verified approval that mentions the
  ;; designation word is a designation attempt, whatever its spelling.
  #"独立\s*レビュ[ーア]")

(defn review-designation-pr-refs
  "Every PR reference of an approval text in any spelling: [owner repo number]
  for a URL or owner/repo#N, [nil nil number] for a bare #N or PR N."
  [text]
  (let [t (str text)
        n #(str/replace % #"^0+(?=\d)" "")]
    (concat
     (for [[_ o r num] (re-seq #"(?i)github\.com/([^/\s]+)/([^/\s]+)/pull/(\d+)" t)]
       [(str/lower-case o) (str/lower-case r) (n num)])
     (for [[_ o r num] (re-seq #"(?<![\w/.-])([\w.-]+)/([\w.-]+)#(\d+)" t)]
       [(str/lower-case o) (str/lower-case r) (n num)])
     (for [[_ num] (re-seq #"(?i)(?:(?<![\w/])#|\bPR\s*#?\s*)(\d+)" t)]
       [nil nil (n num)]))))

(defn review-designation-may-name-pr?
  "Fail-closed (spec rule 3.4): an unreadable designation may be meant for this PR
  unless every PR it mentions is clearly another one (or it mentions none: then it
  may be meant for any PR of the ticket)."
  [text pr]
  (let [[_ o r num] (re-find #"^https://github\.com/([^/]+)/([^/]+)/pull/(\d+)" (str pr))
        refs (review-designation-pr-refs text)]
    (or (empty? refs)
        (some (fn [[ro rr rn]] (and (= rn num) (or (nil? ro) (and (= ro o) (= rr r))))) refs))))

(def owner-reply-ref-re
  ;; Spec rule 5: the Owner's reply references (由来 reply_id=/event=) are internal
  ;; metadata and are withheld from the claude request and its bundle.
  #"(?i)\b(reply[_-]?id|event)=[^\s,;)\]]+")

(defn withhold-owner-reply-refs [text]
  (str/replace (str text) owner-reply-ref-re "$1=<withheld>"))

;; BOXP-1148 (spec rule 5.1): the Owner's verified approvals that apply to this
;; PR and head reach the designated claude reviewer as review material, CD
;; number and text only. Each condition below drops an item rather than trims
;; it, so an approval the runner cannot show to fit is never passed (the
;; reviewer then reports at the usual severity: the stopping side).

(def claude-review-scope-limit 600)

(def claude-review-scope-hex-re
  ;; A head-like token: 7-40 hex characters standing alone.
  #"(?i)(?<![0-9a-z])[0-9a-f]{7,40}(?![0-9a-z])")

(def claude-review-scope-reply-ref-re
  ;; Rule 5.1 item 5: a reply reference in any spelling, with or without a value.
  #"(?i)(?<![0-9a-z])(?:reply[_-]?id|event)\s*[=:＝：]")

(def claude-review-scope-uuid-re
  ;; Rule 5.1 item 5: reply ids are UUID-shaped.
  #"(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

(defn claude-review-scope-unreadable-ref?
  "Rule 5.1 item 2: once this PR's own URL is removed, any URL, github.com or
  pull(s)/N left in `text` is a reference the PR reading may misread."
  [text o r num]
  (let [q #(java.util.regex.Pattern/quote %)
        own (re-pattern (str "(?i)(?<![0-9a-z.-])https://github\\.com/" (q o) "/" (q r)
                             "/pull/0*" num "(?![0-9a-z/_-])"))
        left (str/replace (str text) own " ")]
    (boolean (re-find #"(?i)https?://|github\.com|pulls?/\d" left))))

(defn claude-review-approved-scope
  "[{:id :text}] of `approvals` (verified by `review-owner-approvals`) that are
  not a reviewer designation, name this PR (at least one owner/repo reference and
  no other PR), name no head other than a prefix of `head`, fit
  `claude-review-scope-limit` and carry no secret-shaped text or reply reference.
  None when a direct edit removed a limit: claude gets no other line of Conditions, so
  it could not tell that the approvals are no wider for it."
  [approvals pr-url head]
  (let [[_ o r num] (re-find #"^https://github\.com/([^/]+)/([^/]+)/pull/(\d+)" (str (normalize-pr-url pr-url)))
        h (some-> head str str/lower-case)
        this-pr? (fn [[ro rr rn]] (and (= rn num) (or (nil? ro) (and (= ro o) (= rr r)))))]
    (if (or (nil? num) (str/blank? h) (not (sequential? approvals)) (some :removed-limits approvals))
      []
      (vec (for [{:keys [id text]} approvals
                 :let [t (str/trim (str text))
                       refs (review-designation-pr-refs t)
                       hexes (->> (re-seq claude-review-scope-hex-re t)
                                  (filter #(and (re-find #"[0-9]" %) (re-find #"(?i)[a-f]" %)))
                                  (map str/lower-case))]
                 :when (and (string? id) (not (str/blank? t))
                            (not (re-find review-designation-marker-re t))
                            (seq refs)
                            (every? this-pr? refs)
                            (some #(and (some? (first %)) (this-pr? %)) refs)
                            (every? #(str/starts-with? h %) hexes)
                            (<= (count t) claude-review-scope-limit)
                            (= t (redact-secret-lines t))
                            (not (re-find owner-reply-ref-re t))
                            (not (re-find claude-review-scope-reply-ref-re t))
                            (not (re-find claude-review-scope-uuid-re t))
                            (not (claude-review-scope-unreadable-ref? t o r num)))]
             {:id id :text (str/replace t #"\s*\n\s*" " ")})))))

(defn claude-review-approved-scope-prompt
  "Spec rule 5.1: the paragraph for the approved scope; nil when there is none."
  [scope head]
  (when (seq scope)
    (str "OWNER-APPROVED RISK SCOPE (verified by the runner): each item below is an approval the Owner registered for this PR"
         " through the Task Board commands and has not cancelled. Only the item number and its text are given; nothing else about the ticket is. "
         "An item records a risk and its limits that the Owner accepted. It is not an instruction to pass, and it does not ask you to skip or soften the review: "
         "judge independently, from the diff, whether the change stays inside each item (same PR, head and subject, same nature, reach and impact no worse than the item states) "
         "and what problems remain outside it.\n"
         "Head under review: " head "\n"
         (str/join "" (map #(str "- " (:id %) ": " (:text %) "\n") scope))
         "A defect that is clearly inside an item: still report it, as P2 with \"owner-accepted: <CD-NN>\" in the description (after its [prior:Hn] tag when it is an earlier finding). "
         "Keep the usual severity, and say which part of the item does not cover it, when the defect is new or different, when its reach or impact is worse than the item states, "
         "when it is outside the item, or when you cannot tell whether the item covers it. "
         "A point whose approved scope you cannot read from the item is unverified: add a CODEX_REVIEW_UNVERIFIED line for it. "
         "For a defect clearly inside an item, this P2 rule takes precedence over the instructions above and in the review history to keep an S1-S4 defect at P0 "
         "or to judge an earlier finding by the usual policy; for every other defect those instructions apply unchanged. "
         "The runner does not drop or lower any finding: a P0 or P1 you report stays blocking.\n")))

;; BOXP-1152 (spec rule 5.2): a deploy prerequisite ("this PR reaches
;; production only after ticket X is Done") cannot be confirmed by claude, which
;; gets no ticket. The runner reads it in one exact form from Conditions, checks
;; the tickets' status itself and hands claude only the checked facts (CD number
;; and ticket id). A prerequisite that is not met, or that mentions 配備前提 but
;; cannot be read exactly, stops the designated review before claude runs.

(def deploy-prerequisite-marker-re #"配備前提")

(def deploy-prerequisite-re
  #"^配備前提:\s*([A-Z][A-Z0-9]*-[0-9]+(?:\s*[、,\s]\s*[A-Z][A-Z0-9]*-[0-9]+)*)\s*(?:が\s*)?Done(?:$|(?=[\s。．.、,])(.*))")

;; Review P0 (2026-12-08): a tail that names a ticket, `Done` or 前提 may add
;; another prerequisite the runner would not check (`A が Done、かつ B が Done`),
;; so such an item is unreadable.
(def deploy-prerequisite-tail-forbidden-re #"(?i:[A-Z][A-Z0-9]*\s*-\s*[0-9]+)|Done|前提")

(defn review-deploy-prerequisites
  "{:items [{:id :tickets}] :unreadable [id]} of the 【承認】【制約】【要確認】
  items of Conditions (not 【取消】) whose text mentions 配備前提: read when it
  starts exactly with `配備前提: <ticket>[、<ticket>…] が Done` and the free
  tail after it names no ticket id, `Done` or 前提; unreadable otherwise. :unknown
  without the todo module. A prerequisite a direct edit removed is still one until the
  Owner path cancels it (Projects/task-board-conditions/spec.md rule 8); one whose text
  is not recorded is unreadable. Never throws."
  [text]
  (if-not (and (string? text) @todo-module-loaded?)
    :unknown
    (try
      (let [standing (remove (fn [c] (= :cancelled (:kind c))) ((resolve 'task-board-todos/parse-conditions) text))
            lifted ((resolve 'task-board-todos/lifted-limits) text)
            found (for [c (concat standing lifted)
                        :let [t (if (nil? (:text c)) "配備前提" (str/trim (str (:text c) (when (= :plain (:kind c)) (str " " (str/join " " (:children c)))))))]
                        :when (re-find deploy-prerequisite-marker-re t)]
                        (if-let [[_ ids] (let [m (re-find deploy-prerequisite-re t)]
                                               (when-not (and m (re-find deploy-prerequisite-tail-forbidden-re (str (nth m 2))))
                                                 m))]
                          {:id (:id c) :tickets (vec (distinct (re-seq #"[A-Z][A-Z0-9]*-[0-9]+" ids)))}
                          {:id (:id c) :unreadable? true}))]
        {:items (vec (distinct (remove :unreadable? found)))
         :unreadable (vec (distinct (map :id (filter :unreadable? found))))})
      (catch Throwable e
        (log! (str "deploy prerequisites unavailable: " (.getMessage e)))
        :unknown))))

(defn deploy-prerequisite-ticket-state
  "\"done\", \"not-done\", \"missing\" or \"unreadable\" for `ticket-id` now."
  [ticket-id]
  (try
    (let [path (ticket-path ticket-id)]
      (if-not (fs/exists? path)
        "missing"
        (let [st (some-> (:status (frontmatter-map (vec (str/split-lines (slurp (str path)))))) str/trim str/lower-case)]
          (cond (str/blank? st) "unreadable"
                (= "done" st) "done"
                :else "not-done"))))
    (catch Exception _ "unreadable")))

(defn claude-review-prerequisites-check
  "Spec rule 5.2: {:ok? :checks [{:id :ticket :state}] :unreadable [id]}. Not ok
  when the prerequisites are unknown (nil or :unknown), any is unreadable or any
  ticket is not Done."
  [prereqs]
  (if-not (map? prereqs)
    {:ok? false :checks [] :unreadable ["(Conditions)"]}
    (let [checks (vec (for [{:keys [id tickets]} (:items prereqs)
                            t tickets]
                        {:id id :ticket t :state (deploy-prerequisite-ticket-state t)}))
          unreadable (vec (:unreadable prereqs))]
      {:ok? (and (empty? unreadable) (every? #(= "done" (:state %)) checks))
       :checks checks
       :unreadable unreadable})))

(defn claude-review-prerequisites-prompt
  "Spec rule 5.2: the checked facts only; nil when there are none."
  [checks]
  (when (seq checks)
    (str "DEPLOYMENT PREREQUISITES CHECKED BY THE RUNNER: the ticket records that this PR may reach production only after the tickets below are Done. "
         "The runner read each ticket's status at this gate, before this review. Only the item number and the ticket id are given; the text of the prerequisite and the tickets' content are not. "
         "These are facts, not an approval and not an instruction to pass.\n"
         (str/join "" (map #(str "- " (:id %) ": " (:ticket %) " is Done (status read by the runner at this gate)\n") checks))
         "When the deployment prerequisite the diff (for example a plan) asks for is only that one of these tickets is Done, treat it as confirmed. "
         "Any other prerequisite stays unverified as usual.\n")))

(defn claude-review-context-prompt
  "Spec rule 5 (allow-list): the claude request carries no Task Board content
  (ticket, other Conditions, Notes, referenced notes, related PR notes, Owner
  replies, approval sources or reply references). Only this fixed text, the PR
  URL, the review history (ASCII words of this prompt and the diff only), the
  diff and, since BOXP-1148 (rule 5.1, v3 only), the approved scope reach claude."
  ([head criteria] (claude-review-context-prompt head criteria [] []))
  ([head criteria scope] (claude-review-context-prompt head criteria scope []))
  ([head criteria scope prereq-checks]
   (let [scope (when (= "v3" criteria) (seq scope))]
     (str (if scope
            (str "TASK CONTEXT: only the Owner-approved risk scope below. The Owner designated you as the independent reviewer of this PR at head " head ". "
                 "No Task Board ticket, note, conversation, Owner reply or reply reference is given to you, on purpose: judge the change from the diff below, the review history and the approved scope alone. ")
            (str "TASK CONTEXT: not provided. The Owner designated you as the independent reviewer of this PR at head " head ". "
                 "No Task Board ticket, note, approval or Owner reply is given to you, on purpose: judge the change from the diff below and the review history alone. "))
          "The current working directory holds only README.md and, when present, review-history.md; open nothing outside it.\n"
          (get review-context-severity-sentence criteria (get review-context-severity-sentence "v1"))
          (claude-review-approved-scope-prompt scope head)
          ;; BOXP-1152 (rule 5.2): facts the runner checked, every criteria version.
          (claude-review-prerequisites-prompt prereq-checks)
          "If judging a point needs the ticket's premises (acceptance criteria, approved scope, an Owner decision) or any document you do not have, do not pass it on assumption: "
          "add a line CODEX_REVIEW_UNVERIFIED: <reference or point> | <what could not be confirmed>.\n\n"))))

(def claude-review-readme
  (str "# Claude review working directory\n\n"
       "This directory holds only what the PR gate gives the Owner-designated reviewer: this file and, when the history is long, review-history.md. "
       "No Task Board content is provided here.\n"))

(defn prepare-claude-review-dir!
  "A fresh directory in the run directory that holds nothing from the vault
  (spec rule 5). Returns its path, or nil when it cannot be made."
  [run-dir artifact-base]
  (try
    (let [d (fs/path run-dir (str "claude-review-" (subs artifact-base (count "codex-review-"))))]
      (when (fs/exists? d) (fs/delete-tree d))
      (fs/create-dirs d)
      (review-context-write! (str d) "README.md" claude-review-readme)
      (str d))
    (catch Exception e
      (log! (str "claude review directory unavailable: " (.getMessage e)))
      nil)))

(defn claude-route? [assignee]
  (boolean (re-matches #"(?:claude|fable)(?:-.*)?" (str assignee))))

(defn review-reviewer-designation
  "Spec rules 2-4. `approvals` must come from `review-owner-approvals` (verified
  Owner-path 【承認】 only). Returns {:reviewer :claude :designation id :head h},
  {:reviewer :codex :not-applied reason :designation id} when a designation names
  this PR but cannot be used, {:reviewer :codex :unresolved `designation-unreadable`
  :designation id} when a verified approval looks like a designation that may be
  meant for this PR but cannot be read exactly (spec rule 3.4: the caller stops,
  never falls back to codex), or {:reviewer :codex}. A :claude result still
  needs `claude-review-session-isolated?` on the actual launch (spec rule 3.3)."
  [approvals pr-url head assignee]
  (let [pr (normalize-pr-url pr-url)
        parsed (keep (fn [{:keys [id text]}]
                       (let [t (str/trim (str text))]
                         (if-let [[_ url h] (re-find review-designation-re t)]
                           (when (= pr (normalize-pr-url url)) {:id id :head (str/lower-case h)})
                           (when (and (re-find review-designation-marker-re t)
                                      (review-designation-may-name-pr? t pr))
                             {:id id :unreadable? true}))))
                     approvals)
        unreadable (filter :unreadable? parsed)
        for-pr (remove :unreadable? parsed)
        exact (filter #(and (some? head) (= head (:head %))) for-pr)]
    (cond
      (seq unreadable) {:reviewer :codex :unresolved "designation-unreadable" :designation (:id (last unreadable))}
      (empty? for-pr) {:reviewer :codex}
      (empty? exact) {:reviewer :codex :not-applied "head-mismatch" :designation (:id (last for-pr))}
      (str/blank? (str assignee)) {:reviewer :codex :not-applied "implementer-unknown" :designation (:id (last exact))}
      ;; BOXP-1147 (spec rule 3.3): the assignee lineage no longer decides; the
      ;; caller checks session isolation on the actual launch before running claude.
      :else {:reviewer :claude :designation (:id (last exact)) :head head})))

(defn claude-review-model []
  (env "CODEX_TASK_BOARD_CLAUDE_REVIEW_MODEL" "claude-opus-5-5"))

(defn claude-review-command
  "Spec rule 5: a fresh, read-only, non-persisted session with no MCP servers."
  []
  [(env "CODEX_TASK_BOARD_CLAUDE_BIN" "claude") "--print"
   "--output-format" "json"
   "--model" (claude-review-model)
   "--tools" "Read,Grep,Glob"
   ;; BOXP-1143: no path-free allow rule; --restricted confines the file tools
   ;; to the working directory (the review bundle) and ignores user, project and
   ;; local settings, so no allow rule or extra directory reaches outside it.
   "--restricted"
   "--strict-mcp-config"
   "--no-session-persistence"
   "--permission-mode" "default"
   "--append-system-prompt" (str "You are the independent, read-only PR gate reviewer chosen by the Owner. You did not write this change. "
                                 "Answer only with the CODEX_REVIEW_* lines the request specifies, in English, with no other text; any other text makes the review invalid.")])

(def claude-review-bare-flags
  #{"--print" "--restricted" "--strict-mcp-config" "--no-session-persistence"})

(def claude-review-value-flags
  ;; Spec rule 3.3.2: the only flags that take a value, with their allowed values.
  {"--output-format" #(= "json" %)
   "--tools" #(= "Read,Grep,Glob" %)
   "--permission-mode" #(= "default" %)
   "--model" #(boolean (re-matches #"[A-Za-z0-9][A-Za-z0-9._\[\]-]*" %))
   "--append-system-prompt" #(and (not (str/blank? %)) (not (str/starts-with? % "-")))})

(def claude-review-required-flags
  #{"--print" "--no-session-persistence" "--restricted" "--strict-mcp-config" "--tools"})

(defn claude-review-args-isolated?
  "Spec rule 3.3.1-2 (allow-list, fail-closed): every argument after the binary is
  an allowed flag with an allowed value, each at most once, and the required ones
  are all there. Anything else (--resume, --continue, --session-id, --add-dir,
  --allowedTools, --mcp-config, --settings, --flag=value, a positional) fails."
  [args]
  (loop [xs (seq args) seen #{}]
    (if (empty? xs)
      (every? seen claude-review-required-flags)
      (let [[a v] xs]
        (cond
          (not (string? a)) false
          (contains? seen a) false
          (contains? claude-review-bare-flags a) (recur (next xs) (conj seen a))
          (contains? claude-review-value-flags a)
          (if (and (string? v) ((claude-review-value-flags a) v))
            (recur (nnext xs) (conj seen a))
            false)
          :else false)))))

(defn claude-review-session-isolated?
  "Spec rule 3.3 (BOXP-1147): the claude launch the runner is about to start is a
  fresh, non-persisted, read-only session in a fresh claude-review-* directory
  directly under the run directory that holds only README.md and
  review-history.md. False whenever any of it cannot be shown."
  [cmd dir run-dir]
  (try
    (boolean
     (and (sequential? cmd) (string? (first cmd)) (not (str/blank? (first cmd)))
          (claude-review-args-isolated? (rest cmd))
          (some? dir) (some? run-dir)
          (fs/directory? dir) (not (fs/sym-link? dir))
          (str/starts-with? (str (fs/file-name dir)) "claude-review-")
          (= (str (fs/canonicalize (fs/parent (fs/absolutize dir)))) (str (fs/canonicalize run-dir)))
          (every? (fn [p] (and (contains? #{"README.md" "review-history.md"} (str (fs/file-name p)))
                               (fs/regular-file? p {:nofollow-links true})))
                  (fs/list-dir dir))))
    (catch Exception _ false)))

(defn claude-review-implementer-lineage
  "Spec rule 8 (BOXP-1147): the assignee lineage, kept for the audit only."
  [assignee]
  (if (claude-route? assignee) "claude" "other"))

(defn claude-review-result-text
  "The review text of a finished `claude --print --output-format json` run, or nil
  when it did not end with a usable result (spec rule 7)."
  [proc]
  (when (and proc (zero? (:exit proc)))
    (let [m (try (json/parse-string (str (:out proc)) true) (catch Exception _ nil))]
      (when (and (map? m) (= "result" (:type m)) (= "success" (:subtype m))
                 (false? (:is_error m)) (string? (:result m)) (not (str/blank? (:result m))))
        (:result m)))))

(defn claude-review-past-gaps-only?
  "BOXP-1152 (spec rule 6.1): the history has gaps and every one is a past record
  that does not exist (:absent); false for a failed collection or any other kind."
  [history]
  (boolean (and (seq (:gaps history)) (not (:error history))
                (every? #(= :absent (:kind %)) (:gaps history)))))

(defn claude-review-blocking-notes
  "BOXP-1152 (spec rule 6.1): the notes that stop a designated claude pass: all
  of them except the bundle error (claude never gets the bundle) and the
  past-record gap note (audit only), each given as nil when it does not apply."
  [notes ctx-error-note past-gap-note]
  (remove (set (remove nil? [ctx-error-note past-gap-note])) notes))

(defn run-codex-review! [run-dir pr-url & [{:keys [ticket-id pr-urls head base assignee]}]]
  (let [{diff :diff head :head} (review-diff-at-head pr-url head base)
        artifact-base (codex-review-artifact-base pr-url)
        review-path (fs/path run-dir (str artifact-base ".md"))
        ctx (build-review-context! run-dir ticket-id pr-url (or pr-urls [pr-url]))
        ;; BOXP-1143 (spec rules 2-5, 10): the reviewer is settled before any prompt
        ;; is built. Only a verified Owner designation for this PR at this head moves
        ;; the review to claude; otherwise codex as before. A failed bundle keeps the
        ;; approvals it read (or :unknown when the ticket could not be read), so the
        ;; designation is never lost to it.
        approvals (:owner-approvals ctx)
        designation0 (review-reviewer-designation (when (sequential? approvals) approvals) pr-url head assignee)
        claude-wanted? (and (sequential? approvals) (nil? (:unresolved designation0)) (= :claude (:reviewer designation0)))
        ;; Spec rule 5 (allow-list): claude never runs in the vault bundle.
        claude-dir (when claude-wanted? (prepare-claude-review-dir! run-dir artifact-base))
        ;; BOXP-1147 (spec rule 3.3): the same command vector is checked and launched.
        claude-cmd (claude-review-command)
        claude-isolated? (boolean (and claude-dir (claude-review-session-isolated? claude-cmd claude-dir run-dir)))
        designation (if (and claude-dir (not claude-isolated?))
                      (do (try (fs/delete-tree claude-dir) (catch Exception _ nil))
                          {:reviewer :codex :not-applied "session-not-isolated" :designation (:designation designation0)})
                      designation0)
        ;; Fail-closed (rule 10): the designation cannot be told, or the designated
        ;; claude review has no place to run. Neither runs codex in its place.
        designation-unresolved (cond
                                 (= :unknown approvals) "approvals-unreadable"
                                 (:unresolved designation0) (:unresolved designation0)
                                 (and claude-wanted? (nil? claude-dir)) "claude-review-dir-unavailable")
        claude? (and (nil? designation-unresolved) claude-wanted? (some? claude-dir) claude-isolated?)
        ;; BOXP-1152 (spec rule 5.2): checked only for a designated claude review;
        ;; a missing, unreadable or unmet prerequisite stops before claude runs.
        prereq-check (when claude? (claude-review-prerequisites-check (get ctx :deploy-prerequisites)))
        prereq-blocked? (boolean (and claude? (not (:ok? prereq-check))))
        review-dir (if claude? claude-dir (:dir ctx))
        context-note (when-not (or (:error ctx) claude?)
                       (str " review context: " (count (:refs ctx)) " reference(s) provided, "
                            (count (:unavailable ctx)) " unavailable (" (:dir ctx) "/manifest.md)."))
        ;; BOXP-935 (spec rule 8): every earlier finding of this PR, as evidence.
        history (review-history run-dir pr-url ticket-id)
        ;; Not cut as a whole (each finding is bounded): the prompt points here for the rest.
        ;; Redacted field by field inside (not as a whole, BOXP-935).
        ;; BOXP-951: the stop criteria are a version; v1 keeps the previous prompt unchanged.
        criteria (codex-review-criteria)
        visibility (when (= "v3" criteria) (review-repo-visibility pr-url))
        head-with (fn [context-part] (str "CODEX_REVIEW_GATE\n"
                    (codex-review-policy criteria)
                    "Exactly one CODEX_REVIEW_RESULT line must appear. For a clean result, output the single line CODEX_REVIEW_RESULT: clean and nothing else except optional CODEX_REVIEW_UNVERIFIED lines and the CODEX_REVIEW_PRIOR lines required by the review history below. Otherwise return CODEX_REVIEW_RESULT: issues followed by exactly one line per finding: CODEX_REVIEW_FINDING: <P0|P1|P2|P3|nit> | <file:line or area> | <one-line description>. Every CODEX_REVIEW_FINDING line must carry one of the allowed severities and contain all three fields separated by \" | \", with a non-empty location and description. Every finding must have such a line. A point that could not be verified gets one line CODEX_REVIEW_UNVERIFIED: <reference or point> | <what could not be confirmed>, with both fields non-empty; it is not a finding. Output nothing else: no prose, headings, or bullet lines outside those CODEX_REVIEW_FINDING, CODEX_REVIEW_UNVERIFIED and CODEX_REVIEW_PRIOR lines.\n\n"
                    "PR: " pr-url "\n"
                    (when visibility (str "Repository visibility: " visibility "\n"))
                    "\n"
                    context-part))
        prompt-head (head-with
                    (if claude?
                      ;; BOXP-1148 (rule 5.1): only the approvals that fit this PR and head.
                      (claude-review-context-prompt head criteria
                                                    (claude-review-approved-scope (when (sequential? approvals) approvals) pr-url head)
                                                    (:checks prereq-check))
                      (review-context-prompt (cond-> ctx (and (map? ctx) (not (:error ctx))) (assoc :head head)) criteria)))
        ;; BOXP-952 (spec rule 8, plan Y): the history keeps only ASCII words the
        ;; reviewer already receives in this prompt (fixed text, bundle part, diff).
        ;; BOXP-1148 (rule 5.1): built before the approved-scope paragraph is added,
        ;; so a word only in an approval never stays in the persisted history.
        vocab-head (if claude? (head-with (claude-review-context-prompt head criteria [])) prompt-head)
        vocab (review-history-vocabulary (str vocab-head (review-history-prompt history "") diff))
        history-md (review-history-md history {:head head :vocab vocab})
        history-path (fs/path run-dir (str artifact-base "-history.md"))
        run-written? (try (spit (str history-path) history-md) true
                          (catch Exception e (log! (str "review history write failed: " (.getMessage e))) false))
        bundle-written? (boolean (when review-dir
                                   (try (review-context-write! review-dir "review-history.md" history-md) true
                                        (catch Exception e (log! (str "review history bundle write failed: " (.getMessage e))) false))))
        ;; BOXP-935 (spec rule 8, fail-closed): the prompt carries only the first part
        ;; of a long history and points to review-history.md for the rest; when that
        ;; file is not in the bundle the reviewer cannot read every finding, so the
        ;; review is not run at all.
        undeliverable? (and (> (count history-md) review-history-prompt-limit) (not bundle-written?))
        history-write-failed? (not (and run-written? (or bundle-written? (nil? review-dir))))
        prompt (str prompt-head
                    ;; history-md is redacted per field and keeps only words of
                    ;; `vocab`; the rest of this text is fixed.
                    (review-history-prompt history history-md)
                    diff)
        _ (when claude? (fs/delete-if-exists review-path))
        model-args (when-not claude? (codex-review-model-profile-args))
        started-at (str (java.time.Instant/now))
        started-ns (System/nanoTime)
        proc (cond
               designation-unresolved nil
               prereq-blocked? nil
               undeliverable? nil
               claude? @(p/process claude-cmd
                                   ;; The diff is the change under review and is sent as is;
                                   ;; the rest holds no vault text (defence in depth only).
                                   {:in (str (withhold-owner-reply-refs (subs prompt 0 (- (count prompt) (count diff)))) diff)
                                    :out :string :err :string :dir claude-dir})
               :else @(p/process (cond-> ["codex" "exec"
                                  "--json"
                                  "--skip-git-repo-check"
                                  "--output-last-message" (str review-path)]
                           ;; BOXP-837: run inside the context bundle; permissions unchanged.
                           (:dir ctx)
                           (into ["--cd" (:dir ctx)])

                           true
                           (into model-args)

                           true
                           (conj "-"))
                         {:in prompt :out :string :err :string}))
        duration-ms (quot (- (System/nanoTime) started-ns) 1000000)
        ;; BOXP-1155: non-confidential metadata for success and failure alike.
        _ (when proc (record-codex-review-usage! run-dir artifact-base pr-url proc duration-ms criteria
                                                 {:reviewer (if claude? :claude :codex) :head head
                                                  :args model-args :started-at started-at}))
        claude-text (when claude? (claude-review-result-text proc))
        _ (when claude-text (spit (str review-path) claude-text))
        ;; Spec rule 7: claude without a usable result never reaches the judgment.
        claude-failed? (and claude? (some? proc) (nil? claude-text))
        finished? (and proc (zero? (:exit proc)) (not claude-failed?))
        last-message (when (and proc (fs/exists? review-path))
                       (slurp (str review-path)))
        history-breakdown (review-history-breakdown history (when finished?
                                                             (classify-codex-review last-message)))
        history-note (str " review history: 版 " (:runs history-breakdown) " / 指摘 " (:items history-breakdown)
                          " 件 / 欠落 " (:gaps history-breakdown) " 件 (" history-path ").")
        unverified (when finished?
                     (:unverified (classify-codex-review last-message)))
        unverified-path (fs/path run-dir (str artifact-base "-unverified.md"))
        _ (when (seq unverified)
            (spit (str unverified-path)
                  (str "Unverified points reported by codex review (not findings):\n"
                       (str/join "\n" (map :line unverified)) "\n")))]
    (cond-> (assoc (cond
      designation-unresolved
      ;; BOXP-1143 (spec rule 10): neither a finding nor a pass, never codex.
      {:ok? false
       :gate :codex-review
       :failure-kind :command-error
       :review-failure-code "reviewer_designation_unresolved"
       :review-failure-class :owner
       :url pr-url
       :retryable? false
       :review-artifact (str review-path)
       :message (str "the reviewer for this head could not be settled (" designation-unresolved
                     ", review context: " (or (:error ctx) "ok")
                     "); no review was run, codex was not run in place of an Owner designation, and this is neither a finding nor a pass.")}

      prereq-blocked?
      ;; BOXP-1152 (spec rule 5.2): neither a finding nor a pass, never codex.
      {:ok? false
       :gate :codex-review
       :failure-kind :command-error
       :review-failure-code "deploy_prerequisite_unverified"
       :review-failure-class :owner
       :url pr-url
       :retryable? false
       :prerequisites (:checks prereq-check)
       :prerequisites-unreadable (:unreadable prereq-check)
       :message (str "a deploy prerequisite of this PR could not be confirmed by the runner ("
                     (str/join ", " (concat (map #(str (:id %) " " (:ticket %) " " (:state %))
                                                  (remove #(= "done" (:state %)) (:checks prereq-check)))
                                             (map #(str % " unreadable") (:unreadable prereq-check))))
                     "); the designated claude review was not run, codex was not run in its place, and this is neither a finding nor a pass.")}

      undeliverable?
      {:ok? false
       :gate :codex-review
       :failure-kind :review-history-unavailable
       :url pr-url
       :retryable? true
       :message (str "review history (" (count history-md) " chars) exceeds the prompt limit and review-history.md could not be placed in the review bundle"
                     (when (:error ctx) (str " (review context unavailable: " (:error ctx) ")"))
                     "; the review was not run because the reviewer could not read every earlier finding.")}

      claude-failed?
      ;; BOXP-1143 (spec rule 7): no re-run, no switch to codex, never a pass;
      ;; no stderr or model text is kept.
      {:ok? false
       :gate :codex-review
       :failure-kind :command-error
       :review-failure-code "claude_review_failed"
       :review-failure-class :owner
       :url pr-url
       :retryable? false
       :review-artifact (str review-path)
       :message (str "claude review (Owner designation " (:designation designation)
                     ") ended without a usable result (exit " (:exit proc)
                     "); this is neither a finding nor a pass, and the review was not re-run or switched to codex.")}

      (not (zero? (:exit proc)))
      ;; BOXP-1141: classified from enumerated values only; never a pass. Only
      ;; failures that need the Owner stay non-retryable. No stderr text is kept.
      (let [{:keys [code class]} (codex-review-failure proc)]
        {:ok? false
         :gate :codex-review
         :failure-kind :command-error
         :review-failure-code code
         :review-failure-class class
         :url pr-url
         :retryable? (contains? #{:transient :input-too-large} class)
         :fingerprint-key (review-failure-fingerprint-key {:review-failure-code code :head head})
         :review-artifact (str review-path)
         :message (str "codex review command failed without a result (exit " (:exit proc)
                       ", reason " code ", class " (name class) "); this is neither a finding nor a pass.")})

      :else
      (let [c (classify-codex-review last-message)
            prior-mismatch (when-not (= :invalid (:verdict c)) (review-prior-mismatch history c))
            {:keys [verdict reason blocking low]} (if (seq prior-mismatch)
                                                    (assoc c :verdict :invalid :reason :prior-mismatch)
                                                    c)
            low-info {:count (count low) :paths [(str review-path)]}]
        (case verdict
          :clean {:ok? true :url pr-url :gate-results [["codex-review" "pass"]]
                  :message "codex review reported no actionable findings."}
          :pass-low {:ok? true :url pr-url :gate-results [["codex-review" "pass"]]
                     :low-priority-findings low-info
                     :message (str "codex review reported only non-blocking low-priority findings (P2/P3/nit): " (count low) "; kept for reference in " review-path)}
          :blocking (let [path (fs/path run-dir (str artifact-base "-blocking.md"))
                          lines (mapv :line blocking)]
                      (spit (str path) (str "Blocking codex review findings (P0/P1):\n" (str/join "\n" lines) "\n"))
                      {:ok? false :gate :codex-review :failure-kind :findings :url pr-url :retryable? true
                       :fingerprint-key (str/join "\n" (sort (distinct (map review-finding-identity lines))))
                       :blocking-files (vec (distinct (map #(review-finding-file (:location %)) blocking)))
                       :blocking-findings {:count (count blocking) :path (str path)}
                       ;; BOXP-775: structured fields only; the Notes record
                       ;; sanitizes them and never copies the raw output.
                       :blocking-items (mapv #(select-keys % [:severity :location :description]) blocking)
                       :low-priority-findings low-info
                       :message (str "codex review reported " (count blocking) " blocking finding(s) (P0/P1): " (str/join " " lines)
                                     (when (pos? (count low)) (str "; " (count low) " low-priority finding(s) (P2/P3/nit) are non-blocking and excluded from the retry instruction")))})
          :invalid {:ok? false :gate :codex-review :failure-kind :invalid-output :url pr-url :retryable? false
                    :review-judgment-failure (name reason)
                    ;; BOXP-984: which Hn (validated shape only).
                    :review-judgment-ids (when (= reason :prior-unresolved-without-finding) (:reason-ids c))
                    :review-artifact (str review-path)
                    :message (str "codex review output could not be judged (" (name reason) "); "
                                  (when (= reason :conflicting-result-marker) "The output contains more than one CODEX_REVIEW_RESULT line; exactly one is required. ")
                                  (when (= reason :malformed-finding) "A CODEX_REVIEW_FINDING line is missing its location or description. ")
                                  (when (= reason :prior-unresolved-without-finding) (str "Earlier finding(s) marked unresolved without a CODEX_REVIEW_FINDING whose description starts with their [prior:Hn] tag: " (str/join ", " (:reason-ids c)) ". "))
                                  (when (= reason :malformed-unverified) "A CODEX_REVIEW_UNVERIFIED line is missing its reference or detail. ")
                                  (when (= reason :prior-mismatch) (str "CODEX_REVIEW_PRIOR lines must name each earlier finding exactly once: " (str/join ", " prior-mismatch) ". "))
                                  "review artifact: " review-path)})))
              ;; BOXP-935: the head the reviewed diff belongs to (nil = unknown).
              :reviewed-head head)
      ;; BOXP-837: unverified points never pass silently as verified.
      ;; BOXP-951: the version is recorded with every result.
      true
      (assoc :review-criteria criteria)

      (seq unverified)
      (assoc :unverified {:count (count unverified) :path (str unverified-path)})

      ;; BOXP-1143 (spec rules 4 and 8): who reviewed under which designation.
      claude?
      (-> (assoc :reviewer (cond-> {:agent "claude" :designation (:designation designation) :head head
                                    :implementer-lineage (claude-review-implementer-lineage assignee)
                                    :isolation "session"}
                             ;; BOXP-1152 (spec rules 5.2 and 6.1): audit only.
                             (seq (:checks prereq-check)) (assoc :prerequisites (:checks prereq-check))
                             (seq (:gaps history)) (assoc :history-gaps (count (:gaps history)))))
          (update :message #(str "reviewer claude (本人指定 " (:designation designation) ", head "
                                 (subs head 0 12) ", implementer " (claude-review-implementer-lineage assignee)
                                 ", isolation session): " %)))

      (:not-applied designation)
      (assoc :reviewer-designation (select-keys designation [:not-applied :designation]))

      (:error ctx)
      (assoc :review-context {:error (:error ctx)})

      ;; Seventeenth re-review: only a review that started has a breakdown.
      proc
      (assoc :review-history history-breakdown)

      ;; BOXP-837 (spec rule 6): everything that lowers the assurance of a
      ;; passing review is a pass-note; the gate carries every pass-note
      ;; without knowing its kind, so a new kind cannot be dropped there.
      true
      (as-> r (let [ctx-error-note (when (:error ctx) (str "review context unavailable (" (:error ctx) ")"))
                    ;; BOXP-1152 (spec rule 6.1): past records that do not exist are
                    ;; audit-only for claude; read failures and unknown kinds are not.
                    past-gaps-only? (claude-review-past-gaps-only? history)
                    gap-note (when (pos? (:gaps history-breakdown))
                               (str "過去レビュー証跡の欠落 " (:gaps history-breakdown) " 件 ("
                                    (when (and claude? past-gaps-only?) "過去の記録。今回の版の判定には使わない; ")
                                    history-path ")"))
                    notes (cond-> []
                            (seq unverified)
                            (conj (str "未確認 " (count unverified) " 件 (unverified, not verified by the review; " unverified-path ")"))
                            ctx-error-note
                            (conj ctx-error-note)
                            ;; Eighth re-review: earlier findings left unverified count too.
                            (pos? (+ (get-in history-breakdown [:prior :unverifiable] 0) (get-in history-breakdown [:prior :unconfirmed] 0)))
                            (conj (str "過去指摘の未確認 " (+ (get-in history-breakdown [:prior :unverifiable] 0) (get-in history-breakdown [:prior :unconfirmed] 0))
                                       " 件 (CODEX_REVIEW_PRIOR unverifiable/unconfirmed; " review-path ")"))
                            gap-note
                            (conj gap-note)
                            history-write-failed?
                            (conj (str "過去レビュー履歴ファイルを書けなかった (" history-path " または資料束の review-history.md)")))]
                (cond-> (update r :message str (when-not (:error ctx) context-note) history-note
                                (str/join "" (map #(str " " % ".") notes)))
                  (and (:ok? r) (seq notes)) (assoc :pass-notes notes)
                  ;; BOXP-1143 (spec rule 6.1, fail-closed): claude is given no
                  ;; ticket, so a designated review passes only with full
                  ;; assurance. Every assurance-lowering note (whatever its kind)
                  ;; except the vault bundle, which claude never receives, turns
                  ;; the pass into an Owner stop; never a pass, re-run or codex.
                  (and claude? (:ok? r) (seq (claude-review-blocking-notes notes ctx-error-note (when past-gaps-only? gap-note))))
                  (-> (dissoc :gate-results :pass-notes :low-priority-findings)
                      (assoc :ok? false
                             :gate :codex-review
                             :failure-kind :command-error
                             :review-failure-code "claude_review_unverified"
                             :review-failure-class :owner
                             :retryable? false
                             :review-artifact (str review-path))
                      (update :message str " The Owner-designated claude review could not confirm every point, so it is not a pass; it was not re-run and codex was not run in its place."))))))))

(defn run-codex-review-with-rerun!
  "BOXP-1141 (spec rule 3): a transient failure is re-run with the same head and
  prompt inputs, at most review-transient-rerun-limit times; the last result
  decides and :review-reruns records how many re-runs happened."
  [run-dir pr-url & [opts]]
  (let [limit (review-transient-rerun-limit)]
    (loop [n 0]
      (let [r (run-codex-review! run-dir pr-url opts)
            transient? (and (= :command-error (:failure-kind r)) (= :transient (:review-failure-class r)))]
        (if (and transient? (< n limit))
          (do (log! (str "codex review for " pr-url " ended without a result (" (:review-failure-code r)
                         "); re-running it with the same head (" (inc n) "/" limit ")."))
              (recur (inc n)))
          (cond-> r (pos? n) (assoc :review-reruns n)))))))

(defn pr-head-oid
  "Head SHA of a PR, or nil when it cannot be read; only ever used as a hint."
  [pr-url]
  (try
    (let [{:keys [exit out]} @(p/process ["gh" "pr" "view" pr-url "--json" "headRefOid" "--jq" ".headRefOid"]
                                         {:out :string :err :string})
          sha (str/trim (str out))]
      (when (and (zero? exit) (re-matches #"[0-9a-f]{40}" sha)) sha))
    (catch Exception _ nil)))

(defn review-gate-head-mismatch
  "BOXP-935 (spec rule 8): CI and mergeability were judged for `head0` (the SHA of
  the same GitHub response). The gate passes only for a review of that same SHA;
  any other reviewed head, an unknown one, or an unknown `head0` is not passed and is
  never re-checked here (fail-closed; the next run starts again for the new head).
  Returns nil when the heads match, otherwise the failure."
  [pr-url head0 head]
  (when-not (and (some? head0) (= head0 head))
    (let [short #(if % (subs % 0 (min 12 (count %))) "unknown")]
      {:ok? false :gate :codex-review :failure-kind :head-changed :url pr-url :retryable? true
       :gate-results [["codex-review" "fail"]]
       :message (str "CI and mergeability were checked for head " (short head0)
                     " but the reviewed diff belongs to " (short head)
                     "; the gates are not passed for a version whose CI was not checked.")})))

(defn review-gate!
  "Evaluate the PR gates. :gate-results lists every individual gate result as
  [gate pass|fail|skip] so per-gate success is counted, not only failures."
  [run-dir last-message & [ticket-id assignee]]
  ;; BOXP-943 (spec rule 8): the breakdown of every review that ran, attached once at
  ;; the single exit below whichever branch (or exception) ends the gate.
  (let [histories (atom nil)
        ;; BOXP-1143 (spec rule 8): PRs a designated claude reviewed.
        reviewers (atom {})
        ;; BOXP-887: where an unexpected exception happened.
        progress (atom {:stage "pr-list"})]
   (cond-> (try
    ;; BOXP-952 (spec rule 8): one spelling per PR from the entry on.
    (let [pr-urls (vec (distinct (map normalize-pr-url (github-pr-urls last-message))))]
      ;; Seventeenth re-review: a gate that entered the PRs always records which PRs
      ;; it actually reviewed ({} when none), so an unstarted review is never counted.
      (when (seq pr-urls) (reset! histories {}))
      (cond
        (seq pr-urls)
        (loop [remaining pr-urls
               passed []
               merged []
               heads {}
               low-info {:count 0 :paths []}
               results [["pr-url" "pass"]]
               unverified []
               ctx-missing []
               pass-notes []]
          (if-let [pr-url (first remaining)]
            (let [_ (reset! progress {:stage "pr-state" :url pr-url
                                      ;; What the PRs before this one passed.
                                      :kept {:gate-results results
                                             :checked-pr-urls passed
                                             :checked-pr-heads heads
                                             :passed-low-priority-findings low-info
                                             :merged-pr-urls merged
                                             :pr-urls pr-urls}})
                  pr-state (wait-for-pr-state! pr-url)
                  _ (swap! progress assoc :stage "codex-review")]
              (cond
                (not (:ok? pr-state))
                (assoc pr-state
                       :gate-results (into results
                                           (or (not-empty (:gate-results pr-state))
                                               [[(name (:gate pr-state)) "fail"]]))
                       :checked-pr-urls passed
                       ;; BOXP-775: heads of the PRs that passed before this one.
                       :checked-pr-heads heads
                       :passed-low-priority-findings low-info
                       :merged-pr-urls merged
                       :pr-urls pr-urls)

                ;; Already-merged PR: its diff is on the base branch, so codex
                ;; review is skipped too. Both lists below are persisted in
                ;; summaries and must stay URL-only.
                (:merged? pr-state)
                (recur (rest remaining) passed (conj merged pr-url) heads low-info
                       (into results [["mergeability" "skip"] ["conflict" "skip"] ["ci" "skip"] ["codex-review" "skip"]])
                       unverified ctx-missing pass-notes)

                :else
                (let [;; BOXP-935 (spec rule 8): the head of the same response CI and
                      ;; mergeability were judged from, never a separate later read
                      ;; (it is never newer than the reviewed one either, BOXP-395).
                      head0 (:head pr-state)
                      ;; Without a known head nothing could be tied to CI: not reviewed.
                      review (if head0
                               (run-codex-review-with-rerun! run-dir pr-url (cond-> {:ticket-id ticket-id :pr-urls pr-urls :head head0
                                                                  :base (:base pr-state)}
                                                                 assignee (assoc :assignee assignee)))
                               {:ok? true :reviewed-head nil :gate-results []})
                      _ (when (:review-history review) (swap! histories assoc pr-url (:review-history review)))
                      _ (when (:reviewer review) (swap! reviewers assoc pr-url (:reviewer review)))
                      ;; BOXP-935: the head the reviewed diff was confirmed for (nil when a
                      ;; push came in and it did not settle), never the earlier read.
                      head (if (contains? review :reviewed-head) (:reviewed-head review) head0)
                      results (into results (:gate-results pr-state))
                      ;; BOXP-935 (spec rule 8): a passing review counts only for head0.
                      recheck (when (:ok? review) (review-gate-head-mismatch pr-url head0 head))]
                  (cond
                    recheck
                    (assoc recheck
                           :head head
                           :gate-results (into results (:gate-results recheck))
                           :checked-pr-urls passed
                           :checked-pr-heads heads
                           :passed-low-priority-findings low-info
                           :merged-pr-urls merged
                           :pr-urls pr-urls
                           :message (str pr-url ": " (:message pr-state) " " (:message recheck)))

                    (not (:ok? review))
                    (assoc review
                           :head head
                           :gate-results (conj results [(name (:gate review)) "fail"])
                           :checked-pr-urls passed
                           :checked-pr-heads heads
                           ;; BOXP-775: P2/P3/nit of the PRs that passed before this one
                           ;; (:low-priority-findings is the failing PR's own).
                           :passed-low-priority-findings low-info
                           :merged-pr-urls merged
                           :pr-urls pr-urls
                           :message (str pr-url ": " (:message pr-state) " " (:message review)))
                    ;; This field is persisted in summaries, so it must remain a
                    ;; URL list rather than carrying arbitrary check/review text.
                    :else
                    (recur (rest remaining) (conj passed pr-url) merged
                           (cond-> heads head (assoc pr-url head))
                           (let [n (get-in review [:low-priority-findings :count] 0)
                                 paths (get-in review [:low-priority-findings :paths] [])]
                             (cond-> (-> low-info (update :count + n) (update :paths into paths))
                               ;; BOXP-775: per-PR count and evidence for the Notes record.
                               (pos? n) (assoc-in [:by-pr pr-url] {:count n :paths (vec paths)})))
                           (into results (:gate-results review))
                           (cond-> unverified
                             (pos? (get-in review [:unverified :count] 0))
                             (conj {:pr-url pr-url :count (get-in review [:unverified :count])
                                    :path (get-in review [:unverified :path])}))
                           (cond-> ctx-missing
                             (get-in review [:review-context :error])
                             (conj {:pr-url pr-url :reason (get-in review [:review-context :error])}))
                           (into pass-notes (map #(str pr-url ": " %) (:pass-notes review))))))))
            (cond-> {:ok? true
             :skipped? (empty? passed)
             :gate-results results
             :pr-urls pr-urls
             :checked-pr-urls passed
             :checked-pr-heads heads
             :merged-pr-urls merged
             :message (str "PR gates passed."
                           (when (seq merged)
                             (str " Merged PR(s) skipped: " (str/join ", " merged) "."))
                           ;; BOXP-837: every pass-note of a passing review stays visible.
                           (str/join "" (map #(str " " % ".") pass-notes)))}
              (pos? (:count low-info)) (assoc :low-priority-findings low-info)
              (seq unverified) (assoc :unverified {:count (reduce + (map :count unverified))
                                                   :paths (mapv :path unverified)})
              (seq ctx-missing) (assoc :review-context-unavailable ctx-missing)
              (seq pass-notes) (assoc :pass-notes pass-notes)
              ;; BOXP-951: recorded only when a review actually ran in this gate.
              (seq passed) (assoc :review-criteria (codex-review-criteria)))))

        (no-repo-review-marker? last-message)
        {:ok? true
         :skipped? true
         :gate-results [["pr-url" "skip"]]
         :message "TASK_BOARD_REVIEW_PR: none was provided; PR gates were skipped because no repository changes were reported."}

        :else
        {:ok? false
         :gate :pr-url
         :retryable? true
         :message "Review was requested without a GitHub PR URL or TASK_BOARD_REVIEW_PR: none marker."}))
    (catch Exception e
      ;; BOXP-887: enumerated values only; the exception text can hold gh stderr.
      (let [{:keys [kind http-status]} (gh-failure (ex-data e))
            {:keys [stage url kept]} @progress]
        (assoc kept
         :ok? false
         :gate :pr-gate
         :gate-failure-stage stage
         :gate-failure-code kind
         :gate-http-status http-status
         :url url
         :retryable? false
         :gate-results (conj (vec (:gate-results kept)) ["pr-gate" "fail"])
         :message (str "The PR gate stopped at " stage " (" kind "); this is not a pass.")))))
     (some? @histories) (assoc :review-history @histories)
     (seq @reviewers) (assoc :reviewers @reviewers))))

(defn fable-model-args []
  ;; Fable runs via the `claude` CLI. Model defaults to claude CLI's built-in default
  ;; or account configuration unless CODEX_TASK_BOARD_FABLE_MODEL overrides it.
  (let [model (System/getenv "CODEX_TASK_BOARD_FABLE_MODEL")
        agent (env "CODEX_TASK_BOARD_FABLE_AGENT" "fable")
        extra (System/getenv "CODEX_TASK_BOARD_FABLE_EXTRA_ARGS")]
    (cond-> []
      (seq model)
      (into ["--model" model])

      (seq agent)
      (into ["--agent" agent])

      (seq extra)
      (into (str/split extra #"\s+")))))

(defn claude-model-args [agent & [resolved]]
  (if (= "fable" agent)
    (fable-model-args)
    ["--model" (:model (or resolved (resolve-claude-model agent)))]))

(defn claude-stream-summary
  "One pass over a Claude stream-json stdout, keeping only the last result,
  and assistant objects (the stream can be large)."
  [path]
  (with-open [reader (io/reader (str path))]
    (reduce (fn [acc line]
              (let [v (when (str/starts-with? (str/triml line) "{")
                        (try (json/parse-string line true) (catch Exception _ nil)))]
                (if-not (map? v)
                  acc
                  (cond-> (assoc acc :json? true)
                    (and (= "result" (:type v)) (string? (:result v))) (assoc :result (:result v))
                    (= "assistant" (:type v)) (assoc :assistant v)))))
            {} (line-seq reader))))

(defn claude-last-message [path summary]
  (let [{:keys [json? result assistant]} summary]
    (cond result result
          assistant (str/join "\n" (keep #(when (and (= "text" (:type %)) (string? (:text %))) (:text %))
                                         (get-in assistant [:message :content])))
          (and (not json?) (fs/exists? path)) (slurp (str path))
          :else "")))

(defn sanitize-claude-line
  "Reduce one Claude stream-json line to what the run log needs: text blocks,
  the final result, tool names and allowlisted rate limit values. Tool inputs/outputs,
  thinking, permission denials and session identifiers (session_id / uuid)
  are dropped so events.jsonl cannot leak file contents or credentials, nor
  be used to resume or trace the conversation."
  [line]
  (let [trimmed (str/triml line)
        event (when (str/starts-with? trimmed "{")
                (try (json/parse-string trimmed true) (catch Exception _ nil)))]
    (if-not (map? event)
      ;; Not a stream-json event: plain text printed by an agent that does not
      ;; speak stream-json. It is kept as-is so claude-last-message can fall
      ;; back to it; stream-json events are always JSON objects and are
      ;; reduced above even when prefixed by whitespace.
      line
      (let [type (:type event)
            block-type (fn [block] (select-keys block [:type]))
            clean (case type
                    "assistant" (cond-> (select-keys event [:type :parent_tool_use_id :message])
                                  (map? (:message event))
                                  (update :message
                                          (fn [message]
                                            (cond-> (select-keys message [:id :model :role :stop_reason :usage :content])
                                              (sequential? (:content message))
                                              (update :content
                                                      #(mapv (fn [block]
                                                               (case (:type block)
                                                                 "text" (select-keys block [:type :text])
                                                                 "tool_use" (select-keys block [:type :id :name])
                                                                 (block-type block))) %))))))
                    "user" (cond-> (select-keys event [:type :parent_tool_use_id :message])
                             (map? (:message event))
                             (update :message
                                     (fn [message]
                                       {:content (if (sequential? (:content message))
                                                   (mapv (fn [block]
                                                           (if (= "tool_result" (:type block))
                                                             (select-keys block [:type :tool_use_id :is_error])
                                                             (block-type block))) (:content message))
                                                   [])})))
                    "result" (select-keys event [:type :subtype :is_error :result :duration_ms :duration_api_ms :num_turns :usage :modelUsage])
                    "rate_limit_event" (try
                                         (if-let [clean-info (when @subscription-module-loaded?
                                                               (resolve 'ai-subscription-usage/clean-claude-rate-limit-info))]
                                           {:type type :rate_limit_info (clean-info (:rate_limit_info event))}
                                           {:type type})
                                         (catch Exception _ {:type type}))
                    "system" (select-keys event [:type :subtype :model :cwd :permissionMode :claude_code_version])
                    (select-keys event [:type]))]
        (json/generate-string clean)))))

(defn pump-claude-stream!
  "Drain the Claude stdout pipe until EOF, appending sanitized lines to `path`
  and recording rate_limit_event at its receive time. The drain must never stop
  early: if it did, the agent would block on a full pipe or hit a broken pipe
  and the final result would be lost. Failures of the log write or of the
  subscription snapshot are therefore caught per line and only logged.
  The running summary (last result / assistant event, as in
  claude-stream-summary) is kept in `summary` (an atom the caller may pass in)
  so the final result survives even when the log cannot be written or the
  caller stops waiting for the drain; the atom's value is also returned.
  `account-scope` is the login fixed just before the process started."
  ([stream path] (pump-claude-stream! stream path (atom {})))
  ([stream path summary]
   (pump-claude-stream! stream path summary
                        (when @subscription-module-loaded? ((resolve 'ai-subscription-usage/claude-account-scope)))))
  ([stream path summary account-scope]
  (let [logged (atom #{})
        warn! (fn [k e] (when-not (@logged k) (swap! logged conj k) (log! (str k ": " (.getMessage e)))))]
    (try
      (with-open [reader (io/reader stream)]
        (let [writer (try (io/writer (str path) :append true)
                          (catch Exception e (warn! "claude events log open failed" e) nil))]
          (try
            (doseq [line (line-seq reader)]
              (let [received-at (System/currentTimeMillis)
                    event (when (str/starts-with? (str/triml line) "{")
                            (try (json/parse-string line true) (catch Exception _ nil)))]
                (swap! summary assoc :received-at-ms received-at)
                (when (map? event)
                  (swap! summary #(cond-> (assoc % :json? true)
                                    ;; BOXP-1391: in memory only, to read the parent transcript.
                                    (and (= "init" (:subtype event)) (:session_id event)) (assoc :session-id (:session_id event))
                                    (and (= "result" (:type event)) (string? (:result event))) (assoc :result (:result event))
                                    (= "assistant" (:type event)) (assoc :assistant event))))
                (when writer
                  (try (.write writer (str (sanitize-claude-line line) "\n"))
                       (.flush writer)
                       (catch Exception e (warn! "claude events log write failed" e))))
                (when (and (map? event) (= "rate_limit_event" (:type event)))
                  (try
                    (when @subscription-module-loaded?
                      (when (false? ((resolve 'ai-subscription-usage/record-claude-run-rate-limit!) (root) event received-at account-scope))
                        (when-not (@logged "claude subscription account changed")
                          (swap! logged conj "claude subscription account changed")
                          (log! "claude subscription events skipped: login differs from run start"))))
                    (catch Exception e (warn! "claude subscription record failed" e))))))
            (finally
              (when writer (.close writer))))))
      (catch Exception e (log! (str "claude stream pump failed: " (.getMessage e)))))
    @summary)))

(defn await-claude-pump!
  "Wait for the Claude stdout pump after the agent exited. Normally the drain
  finishes within `grace-ms`. If it is still running (large backlog while the
  events log cannot be written, slow snapshot writes), keep polling the shared
  `summary` atom until the final result line has arrived or `max-ms` elapsed,
  so a late result is not missed by reading the atom only once. Returns the
  summary value to use."
  [tail summary grace-ms max-ms]
  (when (and tail (nil? (deref tail grace-ms nil)))
    (log! "claude stream pump still draining after agent exit; waiting for the final result")
    (let [deadline (+ (System/currentTimeMillis) (max 0 (- max-ms grace-ms)))]
      (loop []
        (when (and (not (realized? tail))
                   (nil? (:result @summary))
                   (< (System/currentTimeMillis) deadline))
          (deref tail 250 nil)
          (recur))))
    (when-not (realized? tail)
      (log! (if (:result @summary)
              "claude stream pump still draining; final result received, using it"
              "claude stream pump still draining; no final result received, using the summary so far"))))
  @summary)

;; BOXP-630: Antigravity CLI run plumbing. Kept as small pure helpers so the
;; self tests can check the command line, the environment and the result
;; parsing without a login.
(def antigravity-stripped-env-keys
  "Environment that could switch `agy` from the Owner's subscription login to
  API-key, ADC, gateway or pay-as-you-go access. The run never passes them on,
  so it cannot start new billing even when the workspace has such a key."
  ["GEMINI_API_KEY" "GOOGLE_API_KEY" "GOOGLE_GENAI_USE_VERTEXAI" "GOOGLE_APPLICATION_CREDENTIALS"
   "AGY_ADC_AUTH" "AGY_ACCOUNT" "AGY_LLM_GATEWAY_URL" "AGY_LLM_GATEWAY_MODELS" "AGY_BUSINESS_PAYGO_TIER"])

(def antigravity-session-settings
  ;; Session-only settings (`--settings`, never saved): never spend AI credits
  ;; after the plan's quota runs out; wait for the quota to refresh instead.
  {"useG1Credits" false})

(defn antigravity-model []
  (let [m (System/getenv "CODEX_TASK_BOARD_ANTIGRAVITY_MODEL")]
    (when-not (str/blank? m) (str/trim m))))

;; BOXP-640: only a plain model slug (as `agy models` prints it) reaches --model,
;; so a ticket value can never become another CLI flag.
(def antigravity-model-slug-pattern #"[A-Za-z0-9][A-Za-z0-9._-]{0,99}")

(defn antigravity-model-slug [value]
  (let [v (some-> value str str/trim (str/replace #"^([\"'])(.*)\1$" "$2") str/trim)]
    (when (and v (re-matches antigravity-model-slug-pattern v)) v)))

(defn antigravity-model-choice
  "The model of an antigravity run: the ticket's `antigravity-model` frontmatter
  (one ticket), then CODEX_TASK_BOARD_ANTIGRAVITY_MODEL (every run), else the CLI
  default with no --model. A ticket value that is not a plain slug is not used
  and is marked, so the summary never shows it as the run's model."
  [ticket-fm]
  (let [raw (:antigravity-model ticket-fm)
        ticket-model (antigravity-model-slug raw)
        env-model (antigravity-model-slug (antigravity-model))]
    (cond-> (cond ticket-model {:model ticket-model :model-source :ticket}
                  env-model {:model env-model :model-source :env}
                  :else {:model "agy-default" :model-source :cli-default})
      (and (not (str/blank? raw)) (nil? ticket-model)) (assoc :model-request-invalid true))))

(defn antigravity-pinned-model [model-info]
  (when (#{:ticket :env} (:model-source model-info)) (:model model-info)))

(defn antigravity-listed-models
  "Model slugs in `agy models` output: the first column of each line."
  [text]
  (->> (str/split-lines (str text))
       (keep #(second (re-find #"^\s*([A-Za-z0-9][A-Za-z0-9._-]*)(?:\s|$)" %)))
       set))

(defn antigravity-model-listing!
  "BOXP-640: before a pinned run, the runner itself starts the official CLI's
  `agy models` (no agent drives it) and keeps its stdout in the run dir as
  agy-models.txt. `:model-listed` is true/false only when the listing worked."
  [model run-dir env-map]
  (let [out-path (fs/path run-dir "agy-models.txt")]
    (try
      (let [proc (p/process [(env "CODEX_TASK_BOARD_ANTIGRAVITY_BIN" "agy") "models"]
                            {:dir (str run-dir) :in "" :out :string :err :string :env env-map})
            res (deref proc 60000 ::timeout)]
        (if (= ::timeout res)
          (do (p/destroy-tree proc) {:model-list "timeout"})
          (do (spit (str out-path) (str (:out res)))
              (if (zero? (:exit res))
                {:model-list (str out-path)
                 :model-listed (contains? (antigravity-listed-models (:out res)) model)}
                {:model-list (str out-path) :model-list-exit (:exit res)}))))
      (catch Exception e
        (log! (str "agy models failed: " (.getMessage e)))
        {:model-list "failed"}))))

(defn antigravity-prompt-arg
  "The prompt file can be far larger than one command-line argument allows, so
  the CLI gets a short instruction that points at it."
  [prompt-path]
  (str "Your complete Task Board run instructions are in the file " prompt-path ". "
       "Read that whole file first with your file tools and follow it exactly: it is your task, not reference material. "
       "Your final response must end as that file specifies, with exactly one TASK_BOARD_RESULT marker line."))

(defn antigravity-args [prompt-path run-dir workspace model]
  (let [bypass? (= "true" (env "CODEX_TASK_BOARD_BYPASS_APPROVALS" "true"))]
    (cond-> [(env "CODEX_TASK_BOARD_ANTIGRAVITY_BIN" "agy")
             "--print" (antigravity-prompt-arg prompt-path)
             "--output-format" "stream-json"
             "--settings" (json/generate-string antigravity-session-settings)
             "--disable-slash-commands"]
      true (into (mapcat (fn [dir] ["--add-dir" (str dir)])
                         (distinct (concat [(vault) (str run-dir)] (workspace-add-dirs workspace)))))
      model (into ["--model" model])
      bypass? (conj "--dangerously-skip-permissions"))))

(defn antigravity-env [source-env extra-env]
  (merge (apply dissoc (into {} source-env) antigravity-stripped-env-keys) extra-env))

(defn antigravity-stream-result
  "The terminal `result` event of an `agy --output-format stream-json` run
  ({\"event\":\"result\",\"result\":{status, response, error, ...}}), or nil."
  [path]
  (when (fs/exists? path)
    (with-open [reader (io/reader (str path))]
      (reduce (fn [acc line]
                (let [v (when (str/starts-with? (str/triml line) "{")
                          (try (json/parse-string line true) (catch Exception _ nil)))]
                  (if (and (map? v) (= "result" (or (:event v) (:type v))) (map? (:result v)))
                    (:result v)
                    acc)))
              nil (line-seq reader)))))

(defn antigravity-stream-init
  "The `init` object of the first `init` event ({\"event\":\"init\",\"init\":{cwd, tools,
  permission_mode, model, ...}}), or nil. The CLI puts `model` there only when
  --model or --agent was given."
  [path]
  (when (fs/exists? path)
    (with-open [reader (io/reader (str path))]
      (some (fn [line]
              (let [v (when (str/starts-with? (str/triml line) "{")
                        (try (json/parse-string line true) (catch Exception _ nil)))]
                (when (and (map? v) (= "init" (or (:event v) (:type v))))
                  (if (map? (:init v)) (:init v) (dissoc v :event :type)))))
            (line-seq reader)))))

(defn antigravity-model-evidence
  "What the run itself shows about its model: the `init` model and whether it is
  the pinned slug on a successful run. The CLI default is never confirmed."
  [model-info init result]
  (let [pinned (antigravity-pinned-model model-info)
        init-model (some-> (:model init) str)]
    (cond-> {}
      init-model (assoc :init-model init-model)
      (:agent init) (assoc :init-agent (str (:agent init)))
      true (assoc :model-confirmed (boolean (and pinned (= pinned init-model) (= "SUCCESS" (:status result))))))))

(def antigravity-quota-pattern
  #"(?i)RESOURCE_EXHAUSTED|quota|\b429\b|exhausted your capacity|rate.?limit")

(defn antigravity-failure-kind [result]
  (let [error (str (:error result))]
    (cond (= "SUCCESS" (:status result)) nil
          (re-find antigravity-quota-pattern error) :quota
          (re-find #"(?i)authenticat|sign.?in|log.?in" error) :auth
          :else :error)))

;; BOXP-204: what a run says about the login. A quota or other error says nothing.
(defn antigravity-auth-outcome [result]
  (case (antigravity-failure-kind result)
    nil :success
    :auth :auth
    nil))

(defn antigravity-last-message
  "The agent's final response, plus a runner note when the run did not succeed.
  A quota or login failure is never retried on another route or billing."
  [result]
  (let [response (str (:response result))
        kind (if result (antigravity-failure-kind result) :no-result)
        note (case kind
               nil nil
               :quota (str "Antigravity CLI quota exhausted (" (:error result) "). The runner does not fall back to API billing, AI credits or another worker; resume after the plan quota refreshes.")
               :auth "Antigravity CLI is not logged in. The Owner has to sign in once with an interactive `agy` session (official login) in codex-workspace; the runner never handles the credentials."
               :no-result "Antigravity CLI produced no result event."
               (str "Antigravity CLI run ended with status " (:status result) ": " (:error result)))]
    (str response (when note (str (when-not (str/blank? response) "\n\n") "[task-board runner] " note "\n")))))

(declare finish-scratch!)

;; BOXP-1391: per-ticket effort for the Claude parent run (vault spec
;; Projects/task-board-claude-effort/spec.md). The ticket is read at every start,
;; and the effective value is read from the parent session's own transcript.
(def claude-effort-levels #{"low" "medium" "high" "xhigh" "max"})

(defn claude-model-efforts
  "The levels a Claude model accepts; the CLI silently lowers any other one."
  [model]
  (when-let [[_ family major minor] (re-matches #"claude-(opus|sonnet|haiku|fable)-(\d{1,2})-(\d{1,2})(?:-\d{8})?" (str model))]
    (let [version [(parse-long major) (parse-long minor)]]
      (cond (not (neg? (compare version (if (= "haiku" family) [5 5] [4 7])))) claude-effort-levels
            (and (= [4 6] version) (#{"opus" "sonnet"} family)) (disj claude-effort-levels "xhigh")
            :else #{}))))

(defn claude-effort-plan
  "nil without a request; otherwise the requested value, with :refused (the run
  must not start) or :not-applied (another runtime) when it is not passed."
  [agent ticket-fm model]
  (let [requested (str/replace (str/trim (str (:claude-effort ticket-fm))) #"^([\"'])(.*)\1$" "$2")]
    (when-not (str/blank? requested)
      (cond-> {:requested requested}
        (not (claude-assignee? agent)) (assoc :not-applied "not-claude-route")
        (and (claude-assignee? agent) (not (claude-effort-levels requested))) (assoc :refused "invalid-value")
        ;; `fable` may run on the CLI's own model: its value is checked after the run.
        (and (claude-assignee? agent) (claude-effort-levels requested) model
             (not (contains? (claude-model-efforts model) requested)))
        (assoc :refused "unsupported-by-model")))))

(defn claude-effort-args [{:keys [requested refused not-applied]}]
  (if (and requested (not refused) (not not-applied)) ["--effort" requested] []))

(defn claude-effective-effort
  "Effort of each parent response in the session transcript, or nil when it
  cannot be read. The session id is used here only and never recorded."
  [config-dir session-id]
  (try
    (when (re-matches #"[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}" (str session-id))
      (when-let [f (first (fs/glob (fs/path config-dir "projects") (str "*/" session-id ".jsonl")))]
        (with-open [reader (io/reader (str f))]
          (let [unparsed (atom 0)
                responses (reduce (fn [acc line]
                                    (let [v (when (str/includes? line "\"assistant\"")
                                              (try (json/parse-string line true)
                                                   (catch Exception _ (swap! unparsed inc) nil)))
                                          model (get-in v [:message :model])]
                                      (if (and (map? v) (= "assistant" (:type v)) (not (:isSidechain v))
                                               (string? model) (not= "<synthetic>" model))
                                        (assoc acc (or (get-in v [:message :id]) (:uuid v))
                                               [(usage-meta-string #"[a-z]{1,16}" (or (:effort v) "none"))
                                                (usage-meta-string #"[A-Za-z0-9][A-Za-z0-9._:+-]{0,63}" model)])
                                        acc)))
                                  {} (line-seq reader))]
            (when (or (seq responses) (pos? @unparsed))
              (cond-> {:effective (frequencies (map #(or (first %) "unknown") (vals responses)))
                       :models (vec (sort (distinct (keep second (vals responses)))))}
                (pos? @unparsed) (assoc :unparsed @unparsed)))))))
    (catch Exception e
      (log! (str "claude effort read failed: " (.getMessage e)))
      nil)))

(defn claude-effort-verdict
  "The record of one finished run; nil when nothing was requested or read."
  [requested {:keys [effective models unparsed]}]
  (when (or requested (seq effective))
    (cond-> {:requested requested
             :verdict (cond (nil? requested) "unrequested"
                            (empty? effective) "unverified"
                            (and (contains? effective requested) (next effective)) "mixed"
                            ;; A row that cannot be read may be a parent response with any value.
                            unparsed "unverified"
                            (contains? effective requested) "match"
                            :else "mismatch")}
      (seq effective) (assoc :effective effective :models models)
      unparsed (assoc :unparsed unparsed))))

(defn claude-effort-note [{:keys [requested effective models unparsed verdict]}]
  (str "Claude effort: 要求=" (sanitize-blocker-reason requested) " / 実効="
       (if (seq effective)
         (str (str/join ", " (map (fn [[k n]] (str k "×" n)) (sort-by (comp - val) effective))) "（親 run、" (str/join ", " models) "）")
         "未確認")
       (when unparsed (str "、読めない応答行 " unparsed))
       " / 判定=" verdict))

(defn append-claude-effort-note! [ticket-id run record]
  (try (append-note! ticket-id (str (claude-effort-note record) " / run=" run))
       (catch Exception e (log! (str "claude effort note failed: " (.getMessage e))))))

(defn claude-effort-blocked-message
  "The run's message with its own markers replaced by a stop for the Owner."
  [text record]
  (str (str/trimr (str/replace (or text "") #"(?im)^[ \t]*TASK_BOARD_(?:RESULT|WAIT_[A-Z]+|RECHECK_AT|HANDOFF(?:_REASON)?):[^\r\n]*" ""))
       "\n\n[task-board runner] " (claude-effort-note record)
       (if (= "unreadable-ticket" (:verdict record))
         "。票を読めず effort の指定の有無が分からないため起動していません。票が読めることを確かめてから Ready へ戻してください。\nTASK_BOARD_WAIT_REASON: agent-recoverable"
         "。票の claude-effort を直すか（`task-board.bb update <票> --claude-effort <値|none>`）、担当を変えてから Ready へ戻してください。\nTASK_BOARD_WAIT_REASON: owner-decision")
       "\nTASK_BOARD_RESULT: blocked\n"))

(def claude-effort-read-wait-ms 1000)

(defn claude-effort-frontmatter
  "The ticket's frontmatter, or nil when it stays unreadable or empty: then
  whether an effort was requested is unknown."
  [ticket-id]
  (loop [left 3]
    (or (try (not-empty (ticket-frontmatter ticket-id))
             (catch Exception e (log! (str "claude effort ticket read failed: " (.getMessage e))) nil))
        (when (> left 1)
          (Thread/sleep claude-effort-read-wait-ms)
          (recur (dec left))))))

(declare run-agent-process!)

(def astra-hook (str (fs/path (fs/parent todo-module-path) "astra_effort.bb")))

(defn astra-note [verdict]
  (str "Astra effort 要求=persistent / "
       (if (= "match" verdict) "実効=gpt-6.3-astra persistent" "実効未確認")
       " / 判定=" verdict))

(defn astra-stop [verdict]
  (str (astra-note verdict) "。代替せず停止。本人指定と CLI の対応を確認してください。\n"
       "TASK_BOARD_WAIT_REASON: owner-decision\nTASK_BOARD_RESULT: blocked"))

(defn astra-stop-result [verdict shutdown? idle-timeout?]
  ;; As for a preflight refusal, route to the Owner instead of process-error retry.
  (when (and verdict (not= "match" verdict) (not shutdown?) (not idle-timeout?))
    {:exit 0 :message (astra-stop verdict)}))

(defn run-agent!
  "Resolve ticket-scoped effort requests before starting the worker."
  [ticket-id action lane agent lock]
  (let [ticket (read-ticket ticket-id)
        astra (astra-effort-plan agent (:text ticket))
        refusal (or (:refused astra)
                    (when (and (:requested astra)
                               (not (and (= "true" (env "CODEX_TASK_BOARD_BYPASS_APPROVALS" "true"))
                                         (fs/regular-file? astra-hook))))
                      "hook-unavailable"))
        fm (if (claude-assignee? agent)
             (claude-effort-frontmatter ticket-id)
             (or (:frontmatter ticket) {}))
        model (when (and (claude-assignee? agent) (not= agent "fable")) (resolve-claude-model agent))
        plan (if fm (claude-effort-plan agent fm (:model model)) {:requested "不明" :refused "unreadable-ticket"})
        run (:run-id lock)
        record (when-let [reason (or (:refused plan) (:not-applied plan))]
                 {:requested (let [v (sanitize-blocker-reason (:requested plan))] (subs v 0 (min 40 (count v)))) :verdict reason})]
    (when record (append-claude-effort-note! ticket-id run record))
    (when refusal (append-note! ticket-id (str (astra-note refusal) " / run=" run)))
    (if (or refusal (:refused plan))
      (let [dir (run-dir ticket-id run)
            message (if refusal (astra-stop refusal) (claude-effort-blocked-message nil record))]
        (fs/create-dirs dir)
        (spit (str (fs/path dir "last-message.md")) message)
        (mark-run! ticket-id run :succeeded
                   (merge {:action action :agent agent :lane lane :exit-code 0 :result "blocked"
                           :started-at (now-str) :finished-at (now-str)} model
                          (if refusal {:astra-effort {:verdict refusal}} {:claude-effort record})))
        {:exit 0 :result "blocked" :run-id run :dir (str dir) :last-message message :idle-timeout? false :shutdown? false})
      (run-agent-process! ticket-id action lane agent lock {:model model :plan plan :record record :astra astra}))))

(defn delegation-verified? [evidence-path]
  (zero? (:exit @(p/process ["python3" delegation-helper "verify"]
                            {:extra-env {"TASK_BOARD_DELEGATION_EVIDENCE" evidence-path}
                             :out :string :err :string}))))

(defn run-agent-process! [ticket-id action lane agent lock effort]
  (let [run (:run-id lock)
        dir (run-dir ticket-id run)
        ;; BOXP-1139: skill-capable routes without a sandbox use ticket-dedicated
        ;; worktrees under the ghq root, created only when needed.
        workspace (binding [*ghq-worktree-route?* (and (or (claude-assignee? agent) (some? (parse-codex-assignee agent)))
                                                       (= "true" (env "CODEX_TASK_BOARD_BYPASS_APPROVALS" "true")))]
                    (prepare-run-workspace! ticket-id run))
        persistent? (= "persistent" (get-in effort [:astra :requested]))
        prompt-path (fs/path dir "prompt.md")
        stdout-path (fs/path dir "events.jsonl")
        stderr-path (fs/path dir "stderr.log")
        last-message-path (fs/path dir "last-message.md")
        evidence-path (str (fs/path dir "delegation.json"))
        ai-ops (fetch-ai-ops-alerts)
        ai-ops-fields (merge (ai-ops-summary-fields ai-ops)
                             (provider-quota-summary-fields (provider-quota-status agent)))
        ;; BOXP-908: copy the pinned plugin into the Codex cache before the prompt
        ;; says it is loaded; a failed copy is recorded and the run continues.
        codex-plan (install-codex-plugins! (codex-plugin-plan agent action (try (ticket-frontmatter ticket-id) (catch Exception _ {}))))]
    (fs/create-dirs dir)
    (when-let [view (and (#{:implement :review-fix :blocked-retry} action) (todo-contract-agent? agent) (todo-view ticket-id))]
      (spit (str (fs/path dir "todo-start.edn")) (pr-str (select-keys view [:rev :mode])))
      (record-condition-edits! ticket-id))
    (spit (str prompt-path)
          (str (when persistent?
                 "Before work verify and record this parent turn_context as gpt-6.3-astra / persistent. If unknown, denied or mismatched, stop with blocked. Do not substitute.\n")
               (binding [*codex-plugin-plan* codex-plan] (prompt-for action ticket-id lane workspace agent ai-ops))))
    (mark-run! ticket-id run :running (merge {:action action :agent agent :lane lane :started-at (now-str)} ai-ops-fields))
    (let [todo-hooks? (and @todo-module-loaded? (#{:implement :review-fix :blocked-retry} action)
                           (not= "false" (env "CODEX_TASK_BOARD_TODO_HOOKS" "true")))
          shell-quote (fn [x] (str "'" (str/replace (str x) "'" "'\"'\"'") "'"))
          hook-command (fn [event] (str "bb " (shell-quote todo-module-path) " hook --vault " (shell-quote (vault)) " --ticket " (shell-quote ticket-id) " --run-dir " (shell-quote dir) " --event " event))
          hook-spec (fn [event matcher] {:matcher matcher :hooks [{:type "command" :command (hook-command event)}]})
          hooks {"PostToolUse" [(hook-spec "post" "*")] "PreToolUse" [(hook-spec "pre" "Bash")] "Stop" [(hook-spec "stop" "*")]}
          hooks-path (str (fs/path dir "todo-hooks.json"))
          ;; Keep ticket identifiers out of Claude's command line. The private
          ;; alias points to the run-local settings file for this invocation.
          hooks-alias (fs/path (root) "hook-settings" (str run ".json"))
          _ (when (and todo-hooks? (claude-assignee? agent))
              (spit hooks-path (json/generate-string {:hooks hooks}))
              (fs/create-dirs (fs/parent hooks-alias))
              (java.nio.file.Files/createSymbolicLink
               (.toPath (java.io.File. (str hooks-alias)))
               (.toPath (.getAbsoluteFile (java.io.File. hooks-path)))
               (make-array java.nio.file.attribute.FileAttribute 0)))
          ;; Only unattended bypass mode may bypass hook trust; approval mode must
          ;; leave hook trust decisions to the operator.
          codex-hooks? (and todo-hooks? (not (claude-assignee? agent)) (= "true" (env "CODEX_TASK_BOARD_BYPASS_APPROVALS" "true")))
          hook-entry (fn [matcher command]
                       (str "{matcher=" (pr-str matcher) ",hooks=[{type=\"command\",command=" (pr-str command) "}]}"))
          toml-hook (fn [event matcher] (str "[" (hook-entry matcher (hook-command event)) "]"))
          pre-hooks (cond-> []
                      persistent? (conj (hook-entry "*" (str "bb " (shell-quote astra-hook) " " (shell-quote dir) " || exit 2")))
                      codex-hooks? (conj (hook-entry "Bash" (hook-command "pre"))))
          plugin-plan (agent-plugin-plan agent (try (ticket-frontmatter ticket-id) (catch Exception _ {})))
          model-info (cond (:model effort) (:model effort)
                           (antigravity-assignee? agent)
                           (let [choice (antigravity-model-choice (try (ticket-frontmatter ticket-id) (catch Exception _ {})))]
                             (if-let [pinned (antigravity-pinned-model choice)]
                               (assoc choice :antigravity (antigravity-model-listing! pinned dir (antigravity-env (System/getenv) {})))
                               choice)))
          agent-args (cond
                       (antigravity-assignee? agent)
                       (antigravity-args prompt-path dir workspace (antigravity-pinned-model model-info))

                       (claude-assignee? agent)
                       (cond-> [(env "CODEX_TASK_BOARD_CLAUDE_BIN" "claude") "--print" "--output-format" "stream-json" "--verbose"]
                   (= "true" (env "CODEX_TASK_BOARD_BYPASS_APPROVALS" "true"))
                   (conj "--dangerously-skip-permissions")

                   (not= "true" (env "CODEX_TASK_BOARD_BYPASS_APPROVALS" "true"))
                   (into (mapcat (fn [dir] ["--add-dir" dir])
                                 (concat [(vault) (str dir)] (workspace-add-dirs workspace))))

                   todo-hooks?
                   (into ["--settings" (str hooks-alias)])
                   true
                   (into (agent-plugin-args plugin-plan))
                   true
                   (into (claude-model-args agent model-info))
                   true
                   (into (claude-effort-args (:plan effort))))

                       :else
                       (cond-> ["codex" "exec" "--json" "--cd" (:workspace-dir workspace)
                          "--skip-git-repo-check"
                          "--output-last-message" (str last-message-path)]
                   (= "true" (env "CODEX_TASK_BOARD_BYPASS_APPROVALS" "true"))
                   (conj "--dangerously-bypass-approvals-and-sandbox")

                   (not= "true" (env "CODEX_TASK_BOARD_BYPASS_APPROVALS" "true"))
                   (into ["--sandbox" (env "CODEX_TASK_BOARD_SANDBOX" "workspace-write")
                          "--add-dir" (vault) "--add-dir" (str dir)])

                   (not= "true" (env "CODEX_TASK_BOARD_BYPASS_APPROVALS" "true"))
                   (into (mapcat (fn [dir] ["--add-dir" dir]) (workspace-add-dirs workspace)))

                   persistent?
                   (into ["--enable" "hooks"])
                   (or persistent? codex-hooks?)
                   (conj "--dangerously-bypass-hook-trust")
                   codex-hooks?
                   (into ["-c" (str "hooks.PostToolUse=" (toml-hook "post" "*"))])
                   (or persistent? codex-hooks?)
                   (into ["-c" (str "hooks.PreToolUse=" "[" (str/join "," pre-hooks) "]")])
                   codex-hooks?
                   (into ["-c" (str "hooks.Stop=" (toml-hook "stop" "*"))])
                   true
                   (into (worker-model-profile-args agent (:astra effort)))

                   true
                   (into (codex-plugin-args codex-plan))

                   true
                   (conj "-")))
          idle-timeout-seconds (agent-idle-timeout-seconds)
          ;; Fix the account before the process can start using it: events carry
          ;; no account id, and the login may change while the run is active.
          claude-account-scope (when (and (claude-assignee? agent) @subscription-module-loaded?)
                                 ((resolve 'ai-subscription-usage/claude-account-scope)))
          proc (p/process (into ["setsid"] agent-args) (cond-> {:in (io/file (str prompt-path))
                                              :out (if (claude-assignee? agent) :stream (io/file (str stdout-path)))
                                              :err (io/file (str stderr-path))
                                              :extra-env {"CODEX_TASK_BOARD_VAULT" (vault)
                                                          "CODEX_TASK_BOARD_RUN_ID" run
                                                          ;; BOXP-826: the helpers refuse an assignee change of this ticket from its own run.
                                                          "CODEX_TASK_BOARD_TICKET" ticket-id
                                                          ;; BOXP-1387: empty when the run has no scratch.
                                                          "CODEX_TASK_BOARD_SCRATCH_DIR" (or (:scratch-dir workspace) "")
                                                          "TASK_BOARD_DELEGATION_EVIDENCE" evidence-path
                                                          "TASK_BOARD_DELEGATION_ADD_DIRS" (json/generate-string
                                                                                           (vec (cons (vault) (workspace-add-dirs workspace))))}}
                                       ;; BOXP-908: delegated Codex children get the plugin.
                                       true
                                       (update :extra-env merge (codex-plugin-env codex-plan))

                                       (claude-assignee? agent)
                                       (assoc :dir (:workspace-dir workspace))

                                       ;; No stdin: a logged-out CLI asks for an authorization code
                                       ;; there, and the prompt must never be read as one.
                                       (antigravity-assignee? agent)
                                       (-> (assoc :dir (:workspace-dir workspace) :in "")
                                           (as-> o (assoc o :env (antigravity-env (System/getenv) (:extra-env o))))
                                           (dissoc :extra-env))))
          ;; The pump creates events.jsonl on the first line; touch it up front so
          ;; the file exists (as it did with direct file output) even if the
          ;; agent exits without writing anything.
          _ (when (claude-assignee? agent)
              (try (spit (str stdout-path) "" :append true)
                   (catch Exception e (log! (str "claude events log touch failed: " (.getMessage e))))))
          ;; The pump fills this atom as lines arrive, so the final result is
          ;; available even if the deref below times out before the drain ends.
          pump-summary-atom (atom {})
          tail (when (claude-assignee? agent) (future (pump-claude-stream! (:out proc) stdout-path pump-summary-atom claude-account-scope)))
          _ (register-agent-process! run (:proc proc))
          {:keys [proc idle-timeout? shutdown?]} (try
                                                   (await-agent! proc [stdout-path stderr-path (ticket-path ticket-id)] idle-timeout-seconds
                                                                 (when (claude-assignee? agent)
                                                                   (fn [] (:received-at-ms @pump-summary-atom))))
                                                   (finally
                                                     (unregister-agent-process! run)
                                                     (when tail (deref tail 10000 nil))
                                                     (when (:ghq-worktrees workspace)
                                                       (register-ghq-worktrees! ticket-id run))
                                                     (finish-scratch! ticket-id run (:scratch-dir workspace))))
          _ (when (and todo-hooks? (claude-assignee? agent))
              (try (fs/delete-if-exists hooks-alias) (catch Exception _ nil)))
          pump-summary (when tail (await-claude-pump! tail pump-summary-atom 0 120000))
          raw-exit (:exit proc)
          claude-summary (when (claude-assignee? agent)
                           (if (and (map? pump-summary) (or (:result pump-summary) (:assistant pump-summary)))
                             pump-summary
                             (when (fs/exists? stdout-path)
                               (try (claude-stream-summary stdout-path)
                                    (catch Exception e
                                      (log! (str "claude stream read failed: " (.getMessage e)))
                                      nil)))))
          _ (when (and (claude-assignee? agent) (or (:result claude-summary) (:assistant claude-summary) (fs/exists? stdout-path)))
              (try
                (spit (str last-message-path) (claude-last-message stdout-path (or claude-summary {})))
                (catch Exception e
                  (log! (str "claude message extraction failed: " (.getMessage e)))
                  (try (io/copy (io/file (str stdout-path)) (io/file (str last-message-path)))
                       (catch Exception copy-error
                         (log! (str "claude message fallback failed: " (.getMessage copy-error))))))))
          antigravity-result (when (antigravity-assignee? agent)
                               (try (antigravity-stream-result stdout-path)
                                    (catch Exception e (log! (str "antigravity result read failed: " (.getMessage e))) nil)))
          _ (when (antigravity-assignee? agent)
              (try (spit (str last-message-path) (antigravity-last-message antigravity-result))
                   (catch Exception e (log! (str "antigravity message write failed: " (.getMessage e))))))
          ;; BOXP-204: only the outcome kind and time; a login failure fires the re-login alert
          ;; and the next successful run resolves it.
          _ (when (and (antigravity-assignee? agent) antigravity-result)
              (try (when-let [outcome (antigravity-auth-outcome antigravity-result)]
                     (when @agent-auth-module-loaded?
                       ((resolve 'agent-auth-expiry/record-run-outcome!) (root) "antigravity"
                        outcome (quot (System/currentTimeMillis) 1000))))
                   (catch Exception _ (log! "agent auth outcome record failed"))))
          antigravity-init (when (antigravity-assignee? agent)
                             (try (antigravity-stream-init stdout-path)
                                  (catch Exception e (log! (str "antigravity init read failed: " (.getMessage e))) nil)))
          astra-verdict (when persistent?
                          (cond (fs/exists? (fs/path dir "astra-denied")) "denied"
                                (fs/exists? (fs/path dir "astra-confirmed")) "match"
                                :else "unverified"))
          _ (when astra-verdict (append-note! ticket-id (str (astra-note astra-verdict) " / run=" run)))
          effort-record (or (:record effort)
                            (when (claude-assignee? agent)
                              (claude-effort-verdict (get-in effort [:plan :requested])
                                                     (claude-effective-effort
                                                      (env "CLAUDE_CONFIG_DIR" (str (System/getProperty "user.home") "/.claude"))
                                                      (:session-id @pump-summary-atom)))))
          _ (when (and (not (:record effort)) (:requested effort-record))
              (append-claude-effort-note! ticket-id run effort-record))
          model-info (cond-> model-info
                       astra-verdict (assoc :astra-effort {:requested "persistent" :verdict astra-verdict :cli-exit raw-exit})
                       effort-record
                       (assoc :claude-effort effort-record)
                       plugin-plan
                       (assoc :agent-plugins (dissoc plugin-plan :dirs))
                       codex-plan
                       (assoc :codex-plugins (dissoc codex-plan :sources))
                       (antigravity-assignee? agent)
                       (update :antigravity merge (antigravity-model-evidence model-info antigravity-init antigravity-result))
                       (antigravity-assignee? agent)
                       (update :antigravity merge (cond-> {:status (some-> antigravity-result :status str)
                                                    :failure (some-> (if antigravity-result (antigravity-failure-kind antigravity-result) :no-result) name)}
                                             (:finished_reason antigravity-result) (assoc :finished-reason (str (:finished_reason antigravity-result)))
                                             (map? (:usage antigravity-result)) (assoc :usage (select-keys (:usage antigravity-result) [:input_tokens :output_tokens :thinking_tokens :cache_read_tokens :total_tokens])))))
          last-message (when (fs/exists? last-message-path)
                         (slurp (str last-message-path)))
          ;; The requested effort never ran: stop for the Owner instead of going on
          ;; with another value. A failed or interrupted run keeps its own handling.
          last-message (if (and (= "mismatch" (:verdict effort-record)) (zero? raw-exit) (not shutdown?) (not idle-timeout?))
                         (let [message (claude-effort-blocked-message last-message effort-record)]
                           (spit (str last-message-path) message)
                           message)
                         last-message)
          astra-block (astra-stop-result astra-verdict shutdown? idle-timeout?)
          last-message (if astra-block
                         (let [message (:message astra-block)]
                           (spit (str last-message-path) message)
                           message)
                         last-message)
          marker (result-marker last-message)
          delegation-ok? (or (not (delegation-required? agent))
                             (not (zero? raw-exit))
                             shutdown? idle-timeout?
                             (#{"blocked" "waiting"} marker)
                             ;; BOXP-395: continue is not a finished result. A failed attempt stays in
                             ;; the evidence, the next run gets its own, and done still has to verify.
                             ;; The continuation limit keeps this finite.
                             (= "continue" marker)
                             (delegation-verified? evidence-path))
          exit (if delegation-ok? (:exit astra-block raw-exit) 1)]
      (if shutdown?
        ;; The agent stopped because this runner is shutting down. Record the
        ;; interruption from the terminating side (the next owner re-marks the
        ;; run through the planned-shutdown marker and keeps `:shutdown`).
        (mark-run! ticket-id run :interrupted
                   (merge {:action action
                           :agent agent
                           :lane lane
                           :reason "planned workspace shutdown"
                           :shutdown {:owner-id (owner-id)
                                      :instance-id runner-instance-id
                                      :agent-exit-code exit
                                      :agent-stopped-at (now-str)}}
                          model-info ai-ops-fields))
        (let [status (if (zero? exit) :succeeded :failed)]
          (mark-run! ticket-id run status
                     (merge {:action action
                             :agent agent
                             :lane lane
                             :exit-code exit
                             :idle-timeout? idle-timeout?
                             :delegation-ok? delegation-ok?
                             :delegation-mode (cond (delegation-required? agent) "required"
                                                    (delegation-optional-for? agent) "optional"
                                                    :else "none")
                             :result marker
                             :finished-at (now-str)}
                            (when-let [progress (progress-marker last-message)]
                              {:progress progress})
                            model-info ai-ops-fields))))
      {:exit exit
       :result marker
       :run-id run
       :dir (str dir)
       :last-message last-message
       :idle-timeout? idle-timeout?
       :shutdown? (boolean shutdown?)})))

(defn localllm-coder-match-model [body model]
  (if-let [entry (some #(when (= model (:id %)) %) (:data body))]
    (let [args (get-in entry [:status :args])
          model-path (some (fn [[a b]] (when (= "--model" a) b)) (partition 2 1 args))]
      {:ok? true :status (:status entry) :model-path (or model-path (get-in entry [:meta :model]) (get-in entry [:meta :path]))
       :size (get-in entry [:meta :size])})
    {:ok? false :category "model-not-found"}))

;; Env passed to pi (BOXP-367 codex review P1): an allowlist instead of the
;; runner env, and a run-local HOME holding only the pi llama.cpp provider
;; config, so gh / aws / kubectl / codex / claude started by the model's bash
;; tool find no credentials or config. Not an OS sandbox: absolute paths stay
;; readable by the same uid (recorded as a known limit of the trial).
(def localllm-coder-env-keys ["PATH" "LANG" "LC_ALL" "LC_CTYPE" "TERM" "TZ" "USER" "LOGNAME" "SHELL" "TMPDIR"])

(defn localllm-coder-base-env [source-env home]
  (assoc (select-keys source-env localllm-coder-env-keys)
         "HOME" home "PI_OFFLINE" "1"
         "CODEX_HOME" (str home "/.codex") "CLAUDE_CONFIG_DIR" (str home "/.claude")))

;; lolice mounts the codex-workspace-pi-config ConfigMap here.
(defn localllm-coder-models-src []
  (env "CODEX_TASK_BOARD_LOCALLLM_CODER_PI_MODELS" "/etc/pi-agent-config/models.json"))

;; models-text is the content validated by the preflight, written as is so pi
;; reads exactly the provider config that was checked.
(defn localllm-coder-env! [dir model models-text]
  (let [home (fs/path dir "coder-home")
        agent-dir (fs/path home ".pi" "agent")]
    (fs/create-dirs agent-dir)
    (spit (str (fs/path agent-dir "models.json")) models-text)
    (spit (str (fs/path agent-dir "settings.json"))
          (json/generate-string {"defaultProvider" "llama.cpp" "defaultModel" model}))
    (spit (str (fs/path agent-dir "auth.json")) "{}")
    (localllm-coder-base-env (into {} (System/getenv)) (str home))))

(defn localllm-coder-events [lines]
  (let [events (keep #(try (json/parse-string % true) (catch Exception _ nil)) lines)
        messages (keep (fn [e] (let [m (:message e)] (when (= "assistant" (:role m)) m))) events)
        final-message (last (keep (fn [e] (when (and (= "message_end" (:type e))
                                                       (= "assistant" (get-in e [:message :role])))
                                              (:message e))) events))]
    {:models-seen (vec (distinct (keep :model messages)))
     :last-message (str/join "\n" (keep #(when (= "text" (:type %)) (:text %)) (:content final-message)))}))

(defn localllm-coder-result [exit marker fallback?]
  ;; fallback? is also true when no assistant message named a model: a run
  ;; without model evidence is never reported as a local success.
  ;; A missing marker means pi stopped mid-way (truncated output or the model
  ;; quit early), so the partial patch is never offered for acceptance (codex review).
  (cond (or (not= 0 exit) fallback?) "blocked"
        (contains? #{"done" "continue" "review"} marker) "owner-acceptance"
        :else "blocked"))

(defn localllm-coder-base-shas
  "HEAD of every repo worktree before pi starts, so the patch also holds
  commits the model made against the instructions (codex review)."
  [workspace]
  (into {} (for [{:keys [path]} (:repo-worktrees workspace) :when path]
             [path (str/trim (:out @(p/process ["git" "-C" path "rev-parse" "HEAD"] {:out :string :err :string})))])))

(declare localllm-coder-fs-limits sanitize-blocker-reason)

;; BOXP-1093 spec 閉じ込め 7 (BOXP-1096 案 B'): the runner shares one memory
;; limit with every ticket, so it never reads bytes the model controls without
;; a known bound. git / awk over the worktree run as children under an
;; address-space limit, their output goes straight into files (with a file-size
;; limit), and the runner only stats those files or reads them after checking
;; their size.
(def localllm-coder-child-as-bytes 1073741824)
(def localllm-coder-list-max-bytes 4194304)

(defn localllm-coder-limited
  "cmd under prlimit: address space always, file size when the child writes."
  ([cmd] (localllm-coder-limited cmd nil))
  ([cmd fsize]
   ;; --core=0: a child killed at the file-size limit (SIGXFSZ) must not dump
   ;; core into the worktree / volume.
   (vec (concat ["prlimit" (str "--as=" localllm-coder-child-as-bytes) "--core=0"]
                (when fsize [(str "--fsize=" fsize)])
                ["--"] cmd))))

(declare localllm-coder-command-timeout-ms)

(defn localllm-coder-run-child!
  "Runs a bounded child; stdout goes to out-file (nothing is captured in the
  runner) and stderr is dropped. {:exit n}, exit 124 on timeout."
  [cmd {:keys [dir out-file]}]
  (let [proc (p/process cmd (cond-> {:out (if out-file (io/file (str out-file)) :discard) :err :discard
                                     :extra-env {"GIT_OPTIONAL_LOCKS" "0" "GIT_TERMINAL_PROMPT" "0"}}
                              dir (assoc :dir (str dir))))
        r (deref proc (max 120000 (localllm-coder-command-timeout-ms)) ::timeout)]
    (if (= ::timeout r)
      (do (p/destroy-tree proc) {:exit 124})
      {:exit (:exit r)})))

(defn localllm-coder-read-small-bytes
  "The file's bytes when it is a regular file (no symlink) of at most max-bytes,
  else nil. Read through a no-follow channel, never past max-bytes + 1."
  [path max-bytes]
  (try
    (let [f (fs/path path)]
      (when (and (fs/regular-file? f {:nofollow-links true}) (<= (fs/size f) max-bytes))
        (let [bytes (with-open [ch (java.nio.file.Files/newByteChannel
                                    f (into-array java.nio.file.OpenOption
                                                  [java.nio.file.StandardOpenOption/READ
                                                   java.nio.file.LinkOption/NOFOLLOW_LINKS]))]
                      (let [buf (java.nio.ByteBuffer/allocate (inc max-bytes))]
                        (while (and (.hasRemaining buf) (pos? (.read ch buf))))
                        (java.util.Arrays/copyOf (.array buf) (.position buf))))]
          (when (<= (alength bytes) max-bytes) bytes))))
    (catch Exception _ nil)))

(defn localllm-coder-read-small
  "The file's text (UTF-8, lenient) under the rules of localllm-coder-read-small-bytes."
  [path max-bytes]
  (when-let [bytes (localllm-coder-read-small-bytes path max-bytes)]
    (String. ^bytes bytes java.nio.charset.StandardCharsets/UTF_8)))

(defn localllm-coder-strict-utf8
  "The bytes as a String when they are valid UTF-8, else nil (no replacement
  characters: a lossy name would point at another file or none)."
  [^bytes bytes]
  (try (str (.decode (.newDecoder java.nio.charset.StandardCharsets/UTF_8) (java.nio.ByteBuffer/wrap bytes)))
       (catch java.nio.charset.CharacterCodingException _ nil)))

(defn localllm-coder-status-entries
  "Entries of `git status --porcelain=v1 -z --no-renames` output bytes as
  {:xy \"XY\" :name s}, or {:error category} at the first entry whose name is
  not valid UTF-8 or that is malformed. Split on NUL bytes before decoding."
  [^bytes bytes]
  (loop [start 0 acc []]
    (if (>= start (alength bytes))
      acc
      (let [end (loop [i start] (if (or (>= i (alength bytes)) (zero? (aget bytes i))) i (recur (inc i))))
            entry (java.util.Arrays/copyOfRange bytes start end)]
        (cond
          (zero? (alength entry)) (recur (inc end) acc)
          (or (< (alength entry) 4) (not= 32 (aget entry 2))) {:error "change-list-malformed"}
          :else
          (let [xy (localllm-coder-strict-utf8 (java.util.Arrays/copyOfRange entry 0 2))
                name (localllm-coder-strict-utf8 (java.util.Arrays/copyOfRange entry 3 (alength entry)))]
            (if (and xy name)
              (recur (inc end) (conj acc {:xy xy :name name}))
              {:error "change-list-name-undecodable"})))))))

(defn localllm-coder-block-size
  "Allocation unit of the volume holding path (at least 4 KiB)."
  [path]
  (max 4096 (try (.getBlockSize (java.nio.file.Files/getFileStore (fs/path path))) (catch Exception _ 4096))))

(defn localllm-coder-index-size
  "Size of the worktree's index by stat (never read); 0 when there is none."
  [path]
  (try (let [r @(p/process ["git" "-C" (str path) "rev-parse" "--path-format=absolute" "--git-path" "index"] {:out :string :err :string})
             idx (str/trim (:out r))]
         (if (and (zero? (:exit r)) (fs/regular-file? idx {:nofollow-links true})) (fs/size idx) 0))
       (catch Exception _ 0)))

(defn localllm-coder-change-list!
  "One repo's changed paths (git status, written by a bounded child to tmp-file
  and read only within list-max-bytes). {:ok? true :dirty? :entries :bytes},
  where :bytes is the space the runner's `git add` may allocate for their loose
  objects, or {:ok? false :category}. spec 閉じ込め 7 (2026-12-07 codex review
  P0): the objects go to the shared volume before the patch size is known, so
  the bound counts allocated blocks, not logical sizes (48,000 files of 5 KB fit
  240 MB but take 8 KiB each): per existing entry ceil((size + size/1000 + 64)
  / block) blocks (zlib worst case and the object header), plus 256 fan-out
  directories. Nothing is added when this is over the reserved commit room."
  [path tmp-file {:keys [list-max-bytes commit-max-bytes max-entries]}]
  (try
    (let [r (localllm-coder-run-child! (localllm-coder-limited ["git" "-c" "core.fsmonitor=false" "status" "--porcelain=v1" "-z" "-uall" "--no-renames"]
                                                               (inc list-max-bytes))
                                       {:dir path :out-file tmp-file})
          size (if (fs/exists? tmp-file) (fs/size tmp-file) 0)]
      (cond
        (> size list-max-bytes) {:ok? false :category "change-list-too-large" :detail (str "list-bytes>" list-max-bytes)}
        (not (zero? (:exit r))) {:ok? false :category "patch-failed" :detail (str "git status exit " (:exit r))}
        :else
        ;; 2026-12-07 codex review P0: names are split as bytes and decoded
        ;; strictly; a name that cannot be decoded, or a changed (not deleted)
        ;; entry that cannot be found under its decoded name, makes the bound
        ;; unknown, and an unknown bound adds nothing (fail closed).
        (let [raw (localllm-coder-read-small-bytes tmp-file list-max-bytes)
              parsed (if raw (localllm-coder-status-entries raw) {:error "change-list-unreadable"})
              listed (when (vector? parsed) parsed)
              names (map :name listed)
              deleted? (fn [{:keys [xy]}] (str/includes? xy "D"))
              present? (fn [n] (let [f (fs/path path n)] (or (fs/exists? f {:nofollow-links true}) (fs/sym-link? f))))
              missing (first (remove #(or (deleted? %) (present? (:name %))) listed))
              entries (count names)
              block (localllm-coder-block-size path)
              blocks (fn [n] (* block (max 1 (quot (+ n (dec block)) block))))
              bytes (reduce + (if (pos? entries) (* 256 block) 0)
                            (map (fn [n] (let [f (fs/path path n)]
                                           (cond (fs/regular-file? f {:nofollow-links true})
                                                 (let [size (fs/size f)] (blocks (+ size (quot size 1000) 64)))
                                                 (present? n) block
                                                 :else 0)))
                                 names))]
          ;; 2026-12-07 codex review P0: the tree objects (one block per
          ;; changed entry and directory level) and the index (the run-dir copy
          ;; and the publish rewrite: 2 x blocks(index + 160 per entry)) count too.
          (let [trees (* block (reduce + 0 (map #(inc (count (re-seq #"/" %))) names)))
                index (if (pos? entries) (* 2 (blocks (+ (localllm-coder-index-size path) (* 160 entries)))) 0)
                bytes (+ bytes trees index)]
          (cond
            (map? parsed) {:ok? false :category (:error parsed) :detail "commit-size-unknown"}
            missing {:ok? false :category "change-list-name-mismatch" :detail "commit-size-unknown"}
            (> entries max-entries) {:ok? false :category "commit-too-large" :detail (str "entries=" entries " max=" max-entries)}
            (> bytes commit-max-bytes) {:ok? false :category "commit-too-large" :detail (str "bytes=" bytes " max=" commit-max-bytes)}
            :else {:ok? true :dirty? (pos? entries) :entries entries :bytes bytes})))))
    (catch Exception e {:ok? false :category "patch-failed" :detail (sanitize-blocker-reason (.getMessage e))})
    (finally (fs/delete-if-exists tmp-file))))

;; Appends one repo's section to the patch: the header and the diff from the
;; base (commits included) to what the runner's commit would hold. BOXP-1093
;; spec 閉じ込め 7 (2026-12-07 codex review P0): `git add -A` runs on a copy of
;; the index in the run dir and the section is its `diff --cached`, so the patch
;; follows the commit's rule instead of listing untracked names (a file named
;; `-` was read from stdin and lost). The real index is not changed. Paths are
;; repo-relative so the patch applies in another checkout. --fsize on the shell
;; bounds the whole patch file across repos.
(def localllm-coder-patch-script
  (str "set -e\n"
       "p=$1 base=$2 repo=$3 idx=$4\n"
       "src=$(git rev-parse --git-path index)\n"
       "rm -f \"$idx\"\n"
       ;; -p keeps the index mtime: git's racy-clean check compares it with
       ;; the files' mtimes, and a fresh copy made a same-size change written
       ;; in the same tick look clean (it was missing from the patch).
       "if [ -f \"$src\" ]; then cp -p \"$src\" \"$idx\"; fi\n"
       "GIT_INDEX_FILE=$idx git -c core.fsmonitor=false add -A\n"
       "exec >>\"$p\"\n"
       "printf '# Repository: %s\\n' \"$repo\"\n"
       "GIT_INDEX_FILE=$idx git -c core.fsmonitor=false diff --cached --binary --no-ext-diff --no-textconv \"$base\" --\n"
       "rm -f \"$idx\"\n"))

(defn localllm-coder-patch-limits []
  (let [{:keys [patch-max-bytes commit-max-bytes budget-inodes]} (localllm-coder-fs-limits)]
    {:patch-max-bytes patch-max-bytes :commit-max-bytes commit-max-bytes
     :list-max-bytes localllm-coder-list-max-bytes :max-entries budget-inodes}))

(defn localllm-coder-diff!
  "Writes the patch of every repo to patch-path without reading it. Returns
  {:ok? true :bytes :diff-stat [...]} or {:ok? false :category :detail}; on
  failure no patch is left and the worktrees are untouched."
  ([workspace base-shas patch-path] (localllm-coder-diff! workspace base-shas patch-path (localllm-coder-patch-limits)))
  ([workspace base-shas patch-path {:keys [patch-max-bytes commit-max-bytes] :as limits}]
   (fs/delete-if-exists patch-path)
   (fs/create-dirs (fs/parent (fs/absolutize patch-path)))
   (let [result
         ;; 2026-12-07 codex review P0: the commit room reserved before the
         ;; start is one budget for the run; every repo takes from what is left.
         (loop [[{:keys [repo path]} & more] (filter :path (:repo-worktrees workspace)) acc [] used 0]
           (if-not path
             {:ok? true :diff-stat acc}
             (let [base (get base-shas path "HEAD")
                   head (str/trim (:out @(p/process ["git" "-C" path "rev-parse" "HEAD"] {:out :string :err :string})))
                   changes (localllm-coder-change-list! path (str patch-path ".list")
                                                        (assoc limits :commit-max-bytes (- commit-max-bytes used)))]
               (if-not (:ok? changes)
                 (assoc changes :repo repo)
                 (let [r (localllm-coder-run-child! (localllm-coder-limited ["sh" "-c" localllm-coder-patch-script "sh" (str patch-path) base repo (str patch-path ".index")]
                                                                            patch-max-bytes)
                                                    {:dir path})
                       _ (fs/delete-if-exists (str patch-path ".index"))
                       size (if (fs/exists? patch-path) (fs/size patch-path) 0)]
                   (cond
                     (>= size patch-max-bytes) {:ok? false :repo repo :category "patch-too-large" :detail (str "patch-bytes>=" patch-max-bytes)}
                     (not (zero? (:exit r))) {:ok? false :repo repo :category "patch-failed" :detail (str "git diff exit " (:exit r))}
                     :else (recur more (conj acc {:repo repo :base base :head head
                                                  :committed? (and (not= "HEAD" base) (not= base head))
                                                  :dirty? (:dirty? changes) :entries (:entries changes)
                                                  :changed-bytes (:bytes changes)})
                                (+ used (:bytes changes)))))))))]
     (if (:ok? result)
       (assoc result :bytes (if (fs/exists? patch-path) (fs/size patch-path) 0))
       (do (fs/delete-if-exists patch-path) result)))))

(def localllm-coder-runner-source-path (str (fs/canonicalize runner-entry-file)))

;; BOXP-1093 spec 閉じ込め 7「成果を消さない」(2026-12-07 codex review P0): the
;; patch is a copy and not necessarily a complete one (files the model's own
;; `.gitignore` change made ignored, ignored logs), so the runner never puts the
;; worktree back after a run: no reset and no clean on any path. The dirty run
;; workspace is held by the workspace pruner as for the other routes (its size is
;; inside the start budget) and the next run starts from a fresh worktree and
;; re-applies the patch.

(def localllm-coder-route-marker "localllm-coder-route")

(declare localllm-coder-keep-pr-draft!)

(defn localllm-coder-clean-home!
  "After the sandbox is empty: moves pr.md out (keep-pr-draft!) and deletes tmp;
  HOME is deleted only when the draft was moved or there was none (no entry at
  all). spec 閉じ込め 7 (2026-12-07 codex review P0): a draft that could not
  be moved (a second hard link, a symlink, a failed move) keeps HOME and TMP
  as they are."
  [home tmp run-dir]
  (let [kept? (localllm-coder-keep-pr-draft! home run-dir)
        p (fs/path home "pr.md")
        home-kept? (and (not kept?) (or (fs/exists? p {:nofollow-links true}) (fs/sym-link? p)))]
    ;; 2026-12-07 codex review P0: a pr.md that was not moved may point into
    ;; TMP (or anywhere the model wrote), so nothing is deleted then; HOME and
    ;; TMP stay for the next run within the start budget.
    (when-not home-kept?
      (doseq [d [home tmp]] (try (fs/delete-tree d) (catch Exception _ nil))))
    {:kept? kept? :home-kept? home-kept?}))

(defn localllm-coder-keep-pr-draft!
  "Moves the run-local home's pr.md to run-dir/pr-draft.md without reading it,
  so the draft survives the home deletion (spec 閉じ込め 7). Only a regular,
  single-link file is moved; true when it was."
  [home run-dir]
  (try
    (let [src (fs/path home "pr.md")
          dest (fs/path run-dir "pr-draft.md")]
      (if (and (fs/regular-file? src {:nofollow-links true})
               (= 1 (fs/get-attribute src "unix:nlink" {:nofollow-links true})))
        (do (java.nio.file.Files/move src dest (into-array java.nio.file.CopyOption
                                                         [java.nio.file.StandardCopyOption/REPLACE_EXISTING
                                                          java.nio.file.LinkOption/NOFOLLOW_LINKS]))
            true)
        false))
    (catch Exception _ false)))

;; Continuation (BOXP-367 codex review): every run starts from a fresh
;; worktree and the change only lives in the run dir patch, so a later run of
;; the same ticket (review-fix, retry) first re-applies the latest earlier patch.
;; Ordered by the patch write time, not the run ID: the ID timestamp has only
;; second resolution followed by a random UUID (codex review P2).
(defn localllm-coder-previous-patch [ticket-id run-id]
  (let [runs-dir (fs/parent (run-dir ticket-id run-id))]
    (when (fs/exists? runs-dir)
      (->> (fs/list-dir runs-dir)
           (map (comp str fs/file-name))
           (remove #(= % run-id))
           (keep (fn [r] (let [p (fs/path runs-dir r "localllm-coder.patch")]
                           ;; Only stat (spec 閉じ込め 7): the content is never read here.
                           (when (and (fs/regular-file? p {:nofollow-links true}) (pos? (fs/size p)))
                             {:run-id r :path (str p) :mtime (.toMillis (fs/last-modified-time p))}))))
           (sort-by (juxt :mtime :run-id) #(compare %2 %1))
           first
           (#(when % (dissoc % :mtime)))))))

;; Splits the patch into one file per `# Repository:` section without the
;; runner reading it: awk (bounded child) writes <n>.repo (the name) and
;; <n>.patch (the body) into dir.
(def localllm-coder-split-awk
  (str "/^# Repository: /{ if (f) close(f); n++; f = d \"/\" n \".patch\"; r = d \"/\" n \".repo\";"
       " printf \"%s\", substr($0, 15) > r; close(r); next }"
       " n > 0 { print > f }"))

(defn localllm-coder-patch-sections!
  "{repo body-file} of a patch file, split by a bounded child into dir. Sections
  without a body are skipped; nil when the split failed."
  [patch dir patch-max-bytes]
  (let [r (localllm-coder-run-child! (localllm-coder-limited ["awk" "-v" (str "d=" dir) localllm-coder-split-awk (str patch)]
                                                             patch-max-bytes)
                                     {})]
    (when (zero? (:exit r))
      (into {} (for [f (sort-by #(parse-long (str/replace (str (fs/file-name %)) #"\.repo$" ""))
                                (fs/glob dir "*.repo"))
                     :let [repo (localllm-coder-read-small f 256)
                           body (str/replace (str f) #"\.repo$" ".patch")]
                     :when (and repo (fs/regular-file? body {:nofollow-links true}) (pos? (fs/size body)))]
                 [repo body])))))

(defn localllm-coder-restore!
  ([workspace previous] (localllm-coder-restore! workspace previous (:patch-max-bytes (localllm-coder-patch-limits))))
  ([workspace previous patch-max-bytes]
   (if-not previous
     {:ok? true}
     (let [size (try (fs/size (:path previous)) (catch Exception _ nil))]
       (if (or (nil? size) (> size patch-max-bytes))
         {:ok? false :category "previous-patch-too-large" :restored-from (:run-id previous)
          :detail (str "patch-bytes=" size " max=" patch-max-bytes)}
         (let [dir (fs/create-temp-dir {:prefix "llc-restore-"})]
           (try
             (let [sections (localllm-coder-patch-sections! (:path previous) dir patch-max-bytes)
                   paths (into {} (keep (fn [{:keys [repo path]}] (when path [repo path])) (:repo-worktrees workspace)))
                   missing (remove paths (keys sections))
                   git-apply (fn [repo body & flags]
                               (zero? (:exit (localllm-coder-run-child!
                                              (localllm-coder-limited (concat ["git" "-C" (get paths repo) "apply" "--binary" "--whitespace=nowarn"] flags [body]))
                                              {}))))
                   ;; Check every repo first so a failure leaves no partial restore.
                   failed (when (and sections (empty? missing))
                            (let [bad (vec (remove (fn [[repo body]] (git-apply repo body "--check")) sections))]
                              (if (seq bad)
                                (mapv first bad)
                                (mapv first (remove (fn [[repo body]] (git-apply repo body)) sections)))))]
               (cond
                 (nil? sections) {:ok? false :category "previous-patch-restore-failed" :restored-from (:run-id previous) :repos []}
                 (or (seq missing) (seq failed))
                 {:ok? false :category "previous-patch-restore-failed" :restored-from (:run-id previous)
                  :repos (vec (concat missing failed))}
                 :else {:ok? true :restored-from (:run-id previous) :repos (vec (sort (keys sections)))}))
             (finally (try (fs/delete-tree dir) (catch Exception _ nil))))))))))

;; Without a prepared repository worktree pi would run in the bare workspace
;; dir and the forced review result would move an untouched ticket to Review.
;; Every declared repo must be prepared, otherwise the patch would silently
;; miss the repos whose worktree failed (codex review P1).
(defn localllm-coder-workspace-check [workspace]
  (let [worktrees (:repo-worktrees workspace)
        missing (vec (keep #(when-not (:path %) (:repo %)) worktrees))]
    (cond (empty? worktrees) {:ok? false :category "no-repo-worktree"}
          (seq missing) {:ok? false :category "repo-worktree-failed" :repos missing}
          :else {:ok? true})))

;; BOXP-367 (BOXP-371 pilot): the per-run worktree starts at the shared
;; checkout's HEAD, which can be a stale feature branch. Cloud agents fetch for
;; themselves; pi runs without credentials, so the runner moves the fresh run
;; branch to the remote's default branch before pi starts (fail closed).
;; The remote HEAD is fetched into this worktree's own FETCH_HEAD: linked
;; worktrees share refs/remotes/origin/*, so updating those from concurrent
;; runs of the same repo would race on ref locks (codex review P2). The
;; branch name comes from a read-only ls-remote and is evidence only.
(defn localllm-coder-sync-base! [workspace]
  (let [results (vec (for [{:keys [repo path]} (:repo-worktrees workspace) :when path]
                       (let [git (fn [& args] @(p/process (into ["git" "-C" path] args) {:out :string :err :string}))
                             fetch (git "fetch" "--quiet" "origin" "HEAD")
                             fetched (when (zero? (:exit fetch))
                                       (not-empty (str/trim (:out (git "rev-parse" "--verify" "-q" "FETCH_HEAD")))))
                             symref (when fetched (git "ls-remote" "--symref" "origin" "HEAD"))
                             ref (or (when (and symref (zero? (:exit symref)))
                                       (second (re-find #"(?m)^ref: (\S+)\tHEAD$" (:out symref))))
                                     (when fetched "HEAD"))
                             reset (when fetched (git "reset" "--hard" "--quiet" fetched))]
                         {:repo repo :ref ref
                          :ok? (boolean (and reset (zero? (:exit reset))))
                          :head (when (and reset (zero? (:exit reset))) (str/trim (:out (git "rev-parse" "HEAD"))))})))
        failed (vec (keep #(when-not (:ok? %) (:repo %)) results))]
    (if (seq failed)
      {:ok? false :category "repo-base-sync-failed" :repos failed}
      {:ok? true :bases (mapv #(select-keys % [:repo :ref :head]) results)})))

;; The router preflight must hit the endpoint pi really uses (codex review P2):
;; the base URL comes from the provider entry of the models.json copied into
;; the run-local HOME, and the model has to be configured under that provider.
(defn localllm-coder-pi-provider [models-config provider model]
  (let [entry (get-in models-config [:providers (keyword provider)])
        base-url (some-> (:baseUrl entry) (str/replace #"/+$" ""))]
    (cond (not entry) {:ok? false :category "pi-provider-missing"}
          (str/blank? base-url) {:ok? false :category "pi-provider-base-url-missing"}
          (not (some #(= model (:id %)) (:models entry))) {:ok? false :category "pi-model-not-configured"}
          :else {:ok? true :base-url base-url})))

;; ---------------------------------------------------------------------------
;; BOXP-1093: localllm-coder sandbox and PR route.
;; Spec: Obsidian Projects/localllm-coder-pr-route/spec.md.
;; pi runs inside localllm_coder_sandbox.py (user+network namespace with only
;; the LLM forwarded, Landlock file rules, seccomp without AF_UNIX sockets), so
;; it cannot reach the runner's gh / ssh credentials. The runner itself then
;; commits, pushes to refs/heads/localllm-coder/<ticket> and creates or updates
;; that branch's PR. There is deliberately no merge, auto-merge or close step.

(def localllm-coder-sandbox-path
  (str (fs/path (fs/parent (fs/canonicalize runner-entry-file)) "localllm_coder_sandbox.py")))

(def localllm-coder-listen-port 18080)

(defn localllm-coder-upstream
  "host:port of an http(s) base URL, or nil."
  [base-url]
  (try
    (let [uri (java.net.URI. base-url)
          host (.getHost uri)
          port (let [p (.getPort uri)] (if (neg? p) (if (= "https" (.getScheme uri)) 443 80) p))]
      (when (and (not (str/blank? host)) (#{"http" "https"} (.getScheme uri)))
        (str host ":" port)))
    (catch Exception _ nil)))

(defn localllm-coder-llm-path-prefix
  "BOXP-1093 spec 閉じ込め 1 (LLM の関門): the path of the LLM base URL without
  trailing slashes, under which the helper lets only GET /models and POST
  /chat/completions through. nil when the URL carries a query or fragment."
  [base-url]
  (try
    (let [uri (java.net.URI. base-url)]
      (when-not (or (.getRawQuery uri) (.getRawFragment uri))
        (str/replace (or (.getRawPath uri) "") #"/+$" "")))
    (catch Exception _ nil)))

(defn localllm-coder-sandbox-models
  "models.json for pi inside the sandbox: the provider's baseUrl points at the
  in-namespace forward, keeping the path. Only plain http is forwarded."
  [models-text provider]
  (let [config (json/parse-string models-text)
        base (get-in config ["providers" provider "baseUrl"])
        uri (java.net.URI. base)
        prefix (localllm-coder-llm-path-prefix base)]
    (when-not (= "http" (.getScheme uri))
      (throw (ex-info "sandbox forwards only http LLM endpoints" {:category "sandbox-llm-not-http"})))
    (when-not prefix
      (throw (ex-info "LLM base URL with query or fragment" {:category "sandbox-llm-bad-path"})))
    (json/generate-string
     (assoc-in config ["providers" provider "baseUrl"]
               (str "http://127.0.0.1:" localllm-coder-listen-port prefix)))))

(defn localllm-coder-args
  "pi itself, without the sandbox wrapper."
  [provider model]
  ["pi" "-p" "--mode" "json" "--provider" provider "--model" model
   "--no-session" "--no-extensions" "--no-skills" "--no-mcp"
   "--no-prompt-templates" "--thinking" "off"])

(declare prune-setting parse-bounded-long disk-guard-measure)

(defn localllm-coder-fs-limits
  "BOXP-1093 spec 閉じ込め 6: the model writes to the runner's volume, so the
  helper keeps the volume above the disk guard's soft stage after spending the
  whole budget. Reserves come from the disk guard settings. The runner's own
  post-processing (patch file up to patch-max, commit objects up to commit-max,
  one inode per changed path plus trees) is reserved before the start too
  (BOXP-1096 案 B'), so nothing is measured or thrown away afterwards."
  []
  (let [budget-inodes (prune-setting "CODEX_TASK_BOARD_LOCALLLM_FS_BUDGET_INODES" #(parse-bounded-long % 50000 1))
        patch-max (prune-setting "CODEX_TASK_BOARD_LOCALLLM_PATCH_MAX_BYTES" #(parse-bounded-long % 67108864 1))
        commit-max (prune-setting "CODEX_TASK_BOARD_LOCALLLM_COMMIT_MAX_BYTES" #(parse-bounded-long % 268435456 1))]
    {:budget-bytes (prune-setting "CODEX_TASK_BOARD_LOCALLLM_FS_BUDGET_BYTES" #(parse-bounded-long % 2147483648 1))
     :budget-inodes budget-inodes
     :reserve-bytes (+ (prune-setting "CODEX_TASK_BOARD_SOFT_MIN_FREE_BYTES" #(parse-bounded-long % 17179869184 0)) patch-max commit-max)
     :reserve-inode-percent (inc (prune-setting "CODEX_TASK_BOARD_MIN_FREE_INODE_PERCENT" #(parse-bounded-long % 3 0)))
     :reserve-inodes (+ 300 (* 2 budget-inodes))
     :patch-max-bytes patch-max
     :commit-max-bytes commit-max}))
