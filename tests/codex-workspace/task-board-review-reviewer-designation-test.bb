#!/usr/bin/env bb
;; BOXP-1143: the Owner can name Claude as the regular independent reviewer of
;; one PR at one head through a verified 【承認】 in Conditions. Codex stays the
;; default; the runner never switches by itself, never re-sends a refused
;; request, and a stale designation is never reused. Expected values come from
;; Projects/task-board-review-reviewer-designation/spec.md (Obsidian vault),
;; not from the implementation. All data is synthetic.
(require '[clojure.test :refer [deftest is testing run-tests]] '[clojure.string :as str]
         '[babashka.fs :as fs] '[babashka.process :as p] '[cheshire.core :as json])
(System/setProperty "babashka.file" "/tmp/load-runner.bb")
(load-file "docker/codex-workspace/task-board/task_board_runner.bb")
(load-file "docker/codex-workspace/task-board/task_board_todos.bb")

(def todos-ns (the-ns 'task-board-todos))
(defn todos [sym] @(ns-resolve todos-ns sym))

(def pr "https://github.com/example/project/pull/9")
(def other-pr "https://github.com/example/project/pull/10")
(def head0 "0123456789abcdef0123456789abcdef01234567")
(def old-head "fedcba9876543210fedcba9876543210fedcba98")
(def secret-text "sk-should-never-be-copied")

(def base-ticket
  (str "---\nid: BOXP-1\nstatus: in-progress\nassignee: codex\n---\n\n# BOXP-1: 合成の票\n\n"
       "## Summary\n\n合成データ。\n\n## Acceptance Criteria\n\n- [ ] 動く\n\n"
       "## Plan\n\n## Notes\n\n- 2026-12-08: worker: 独立レビュアー: claude " pr " " head0 "\n"))

(defn add-condition [text kind body source & {:as extra}]
  (binding [*err* (java.io.StringWriter.)]
    ((todos 'conditions-add) text (merge {:kind kind :text body :source source} extra))))

(defn designation-text [url head] (str "独立レビュアー: claude " url " " head))
(def designated (add-condition base-ticket "承認" (designation-text pr head0) "hermes-agent" :reply-id "r1"))

(defn decide [ticket-text url head assignee]
  (review-reviewer-designation (review-owner-approvals ticket-text) url head assignee))

(deftest designation-decision
  (testing "example 1: no designation -> default codex, nothing recorded"
    (is (= {:reviewer :codex} (decide base-ticket pr head0 "codex"))))
  (testing "example 2: verified approval for this PR and head, non-Claude assignee -> claude"
    (is (= {:reviewer :claude :designation "CD-01" :head head0} (decide designated pr head0 "codex")))
    (is (= :claude (:reviewer (decide designated (str pr "/") head0 "codex-sol"))) "rule 3.1: the PR URL is compared after normalisation"))
  (testing "example 5: another head -> codex with head-mismatch"
    (is (= {:reviewer :codex :not-applied "head-mismatch" :designation "CD-01"} (decide designated pr old-head "codex")))
    (is (= {:reviewer :codex :not-applied "head-mismatch" :designation "CD-01"} (decide designated pr nil "codex"))))
  (testing "example 6: a designation for another PR is unrelated"
    (is (= {:reviewer :codex} (decide designated other-pr head0 "codex"))))
  (testing "example 7 (BOXP-1147): the assignee lineage no longer decides; session isolation is checked at launch"
    (doseq [a ["claude" "claude-opus" "claude-fable" "fable" "fable-x"]]
      (is (= {:reviewer :claude :designation "CD-01" :head head0} (decide designated pr head0 a)) a)))
  (testing "rule 3.3: an unknown assignee cannot be shown independent"
    (doseq [a [nil ""]]
      (is (= {:reviewer :codex :not-applied "implementer-unknown" :designation "CD-01"} (decide designated pr head0 a)))))
  (testing "example 8: the same words outside a verified Owner approval do not count"
    (is (= {:reviewer :codex} (decide (add-condition base-ticket "制約" (designation-text pr head0) "hermes-agent") pr head0 "codex")))
    (is (= {:reviewer :codex} (decide (add-condition base-ticket "要確認" (designation-text pr head0) "claude-opus") pr head0 "codex")))
    (is (= {:reviewer :codex} (decide (str/replace designated " reply_id=r1" "") pr head0 "codex"))))
  (testing "example 9: a hand edit in Conditions voids every approval"
    (is (= {:reviewer :codex} (decide (str/replace-first designated head0 (str head0 " 手で追記")) pr head0 "codex"))))
  (testing "example 10: a cancelled designation does not count"
    (let [cancelled (binding [*err* (java.io.StringWriter.)]
                      ((todos 'conditions-cancel) designated {:source "hermes-agent" :reason "撤回"} "CD-01"))]
      (is (= {:reviewer :codex} (decide cancelled pr head0 "codex")))))
  (testing "rule 3.4: a verified approval that reads as a designation of this PR but not exactly -> unresolved (never codex)"
    (doseq [body [(designation-text pr (subs head0 0 12))
                  (str "独立レビュアー: gpt " pr " " head0)
                  (str "独立レビュアー: claude example/project#9 " head0)
                  (str "独立レビュアー: claude PR #9 " head0)
                  (str "独立レビュアー: claude " (str/replace pr "https://" "") " " head0)
                  (str "本件の独立レビュアーは claude。" pr " " head0)
                  "独立レビュアー: claude"]]
      (is (= {:reviewer :codex :unresolved "designation-unreadable" :designation "CD-01"}
             (decide (add-condition base-ticket "承認" body "hermes-agent" :reply-id "r2") pr head0 "codex"))
          body)))
  (testing "rule 3.4: an unreadable designation that only names other PRs is unrelated"
    (doseq [body [(str "独立レビュアー: claude " other-pr " " (subs head0 0 12))
                  (str "独立レビュアー: claude example/project#10 " head0)
                  (str "独立レビュアー: claude https://github.com/example/other/pull/9 abc")]]
      (is (= {:reviewer :codex} (decide (add-condition base-ticket "承認" body "hermes-agent" :reply-id "r2") pr head0 "codex")) body)))
  (testing "an approval about something else is not a designation"
    (is (= {:reviewer :codex} (decide (add-condition base-ticket "承認" "x を受容" "hermes-agent" :reply-id "r2") pr head0 "codex")))))

(def clean "CODEX_REVIEW_RESULT: clean\n")
(def p1 "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P1 | a.clj:1 | wrong result\n")

(defn fake-review!
  "Runs the gate's review step. `ticket` is the ticket text the approvals come
  from; `claude-out` is [exit stdout] of the fake claude; codex always returns clean."
  [ticket assignee claude-out & [{:keys [head ctx codex-out codex-exit] :or {head head0 codex-out clean codex-exit 0}}]]
  (let [run (doto (fs/path (fs/create-temp-dir) "BOXP-1" "run") fs/create-dirs)
        ctx-dir (str (doto (fs/path (fs/create-temp-dir) "bundle") fs/create-dirs))
        calls (atom [])]
    (with-redefs [run-string! (fn [cmd & _]
                                (cond
                                  (= ["gh" "pr" "diff"] (take 3 cmd)) "diff --git a/x b/x\n+changed\n"
                                  (= ["gh" "repo" "view"] (take 3 cmd)) "PRIVATE\n"
                                  :else (throw (ex-info (str "unexpected command " cmd) {}))))
                  review-diff-at-head (fn [_ _ _] {:diff "diff --git a/x b/x\n+changed\n" :head head})
                  build-review-context! (fn [_ ticket-id url urls]
                                          (or ctx
                                          {:dir ctx-dir :ticket-id ticket-id :core "# BOXP-1" :pr-url url
                                           :pr-urls (vec urls) :refs [] :unavailable []
                                           :owner-approvals (review-owner-approvals ticket)
                                           :deploy-prerequisites (review-deploy-prerequisites ticket)}))
                  p/process (fn [cmd opts]
                              (swap! calls conj {:cmd cmd :opts opts})
                              (if (str/includes? (str (first cmd)) "claude")
                                (let [[exit out] claude-out]
                                  (delay {:exit exit :out out :err secret-text}))
                                (let [out-path (second (drop-while #(not= "--output-last-message" %) cmd))]
                                  (spit out-path codex-out)
                                  (delay {:exit codex-exit :out "" :err ""}))))]
      {:result (run-codex-review-with-rerun! (str run) pr {:ticket-id "BOXP-1" :head head0 :assignee assignee})
       :calls @calls :ctx-dir ctx-dir})))

(defn claude-json [result] (json/generate-string {:type "result" :subtype "success" :is_error false :result result}))
(defn claude-calls [calls] (filter #(str/includes? (str (first (:cmd %))) "claude") calls))
(defn codex-calls [calls] (filter #(= "codex" (first (:cmd %))) calls))

(deftest gate-review-step
  (testing "example 1: without a designation codex reviews and claude is never called"
    (let [{r :result calls :calls} (fake-review! base-ticket "codex" [0 (claude-json clean)])]
      (is (true? (:ok? r)))
      (is (= 1 (count (codex-calls calls))))
      (is (empty? (claude-calls calls)))
      (is (nil? (:reviewer r)))))
  (testing "example 2: a designation for this head -> one claude review, no codex, recorded"
    (let [{r :result calls :calls ctx-dir :ctx-dir} (fake-review! designated "codex" [0 (claude-json clean)])
          [c] (claude-calls calls)
          cmd (:cmd c)]
      (is (true? (:ok? r)))
      (is (empty? (codex-calls calls)) "rule 5: codex is not run in the same gate")
      (is (= 1 (count (claude-calls calls))))
      (is (= {:agent "claude" :designation "CD-01" :head head0 :implementer-lineage "other" :isolation "session"} (:reviewer r)))
      (is (str/includes? (:message r) "reviewer claude"))
      (is (str/includes? (:message r) "CD-01"))
      (testing "rule 5: a fresh read-only session in its own directory, never the vault bundle"
        (is (not= ctx-dir (str (:dir (:opts c)))))
        (is (str/includes? (str (fs/file-name (:dir (:opts c)))) "claude-review-"))
        (is (= #{"README.md" "review-history.md"} (set (map #(str (fs/file-name %)) (fs/list-dir (:dir (:opts c)))))))
        (is (some #{"--print"} cmd))
        (is (some #{"--no-session-persistence"} cmd))
        (is (some #{"--strict-mcp-config"} cmd))
        (is (= "Read,Grep,Glob" (second (drop-while #(not= "--tools" %) cmd))))
        (is (some #{"--restricted"} cmd) "rule 5: the file tools stay inside the bundle")
        (is (not-any? #{"--allowedTools" "--allowed-tools" "--add-dir"} cmd) "rule 5: no path-free allow rule or extra directory")
        (is (= "claude-opus-5-5" (second (drop-while #(not= "--model" %) cmd))))
        (is (not-any? #(str/includes? % "dangerously") cmd))
        (is (not-any? #{"--resume" "--continue" "-c" "-r"} cmd))
        (is (str/includes? (second (drop-while #(not= "--append-system-prompt" %) cmd)) "no other text")))
      (testing "rule 5: the runner-built contract and the diff, and no Task Board content"
        (let [in (str (:in (:opts c)))]
          (is (str/starts-with? in "CODEX_REVIEW_GATE"))
          (is (str/includes? in "+changed"))
          (is (str/includes? in "TASK CONTEXT: not provided"))
          (is (not (str/includes? in "# BOXP-1")))
          (is (not (str/includes? in "OWNER APPROVALS")))
          (is (not (str/includes? in "独立レビュアー")))))))
  (testing "example 3: claude P1 -> ordinary findings, back to the assignee"
    (let [{r :result} (fake-review! designated "codex" [0 (claude-json p1)])]
      (is (false? (:ok? r)))
      (is (= :findings (:failure-kind r)))
      (is (true? (:retryable? r)))
      (is (= "CD-01" (get-in r [:reviewer :designation])))))
  (testing "example 4: claude without a result stops; no re-run and no switch to codex"
    (doseq [out [[1 (claude-json clean)] [0 "not json"] [0 (claude-json "")]
                 [0 (json/generate-string {:type "result" :subtype "error_max_turns" :is_error true :result clean})]]]
      (let [{r :result calls :calls} (fake-review! designated "codex" out)
            d (pr-gate-diagnostic r)]
        (is (= 1 (count (claude-calls calls))) (pr-str out))
        (is (empty? (codex-calls calls)))
        (is (false? (:ok? r)))
        (is (= :command-error (:failure-kind r)))
        (is (= "claude_review_failed" (:review-failure-code r)))
        (is (= :owner (:review-failure-class r)))
        (is (false? (:retryable? r)))
        (is (nil? (:review-reruns r)))
        (is (= "claude-review-command-error" (:category d)))
        (is (= "claude" (get-in d [:reviewer :agent])))
        (is (= "blocked" (final-status :implement "continue" 0 r)))
        (is (not (str/includes? (pr-str r) secret-text)) "no stderr text is kept"))))
  (testing "example 5: a stale head -> codex, reason recorded"
    (let [{r :result calls :calls} (fake-review! (add-condition base-ticket "承認" (designation-text pr old-head) "hermes-agent" :reply-id "r1") "codex" [0 (claude-json clean)])]
      (is (empty? (claude-calls calls)))
      (is (= 1 (count (codex-calls calls))))
      (is (= {:not-applied "head-mismatch" :designation "CD-01"} (:reviewer-designation r)))))
  (testing "example 7 (BOXP-1147): an unknown assignee -> codex, reason recorded"
    (let [{r :result calls :calls} (fake-review! designated "" [0 (claude-json clean)])]
      (is (empty? (claude-calls calls)))
      (is (= 1 (count (codex-calls calls))))
      (is (= {:not-applied "implementer-unknown" :designation "CD-01"} (:reviewer-designation r)))))
  (testing "persisted fields keep the reviewer record (structured only)"
    (let [{r :result} (fake-review! designated "codex" [0 (claude-json clean)])]
      (is (= {:agent "claude" :designation "CD-01" :head head0 :implementer-lineage "other" :isolation "session"} (:reviewer (persisted-review-gate r)))))))

(deftest bundle-failure-keeps-the-designation
  (testing "rule 10: a failed bundle keeps the designation; claude (which never uses the bundle) still reviews, codex does not"
    (let [{r :result calls :calls} (fake-review! designated "codex" [0 (claude-json clean)]
                                                 {:ctx {:error "build-failed" :owner-approvals (review-owner-approvals designated)
                                                        :deploy-prerequisites (review-deploy-prerequisites designated)}})]
      (is (= 1 (count (claude-calls calls))))
      (is (empty? (codex-calls calls)))
      (is (true? (:ok? r)))
      (is (= "CD-01" (get-in r [:reviewer :designation])))))
  (testing "rule 10: the claude directory cannot be made -> stop; neither claude nor codex runs"
    (with-redefs [prepare-claude-review-dir! (fn [& _] nil)]
      (let [{r :result calls :calls} (fake-review! designated "codex" [0 (claude-json clean)])
            d (pr-gate-diagnostic r)]
        (is (empty? (claude-calls calls)))
        (is (empty? (codex-calls calls)))
        (is (false? (:ok? r)))
        (is (= :command-error (:failure-kind r)))
        (is (= "reviewer_designation_unresolved" (:review-failure-code r)))
        (is (= :owner (:review-failure-class r)))
        (is (false? (:retryable? r)))
        (is (= "claude-review-command-error" (:category d)))
        (is (= "blocked" (final-status :implement "continue" 0 r))))))
  (testing "rule 3.4: an unreadable designation of this PR stops; neither claude nor codex runs"
    (let [t (add-condition base-ticket "承認" (str "独立レビュアー: claude " pr ".txt " head0) "hermes-agent" :reply-id "r1")
          {r :result calls :calls} (fake-review! t "codex" [0 (claude-json clean)])]
      (is (empty? (claude-calls calls)))
      (is (empty? (codex-calls calls)))
      (is (= "reviewer_designation_unresolved" (:review-failure-code r)))
      (is (false? (:retryable? r)))))
  (testing "rule 10: approvals unreadable (failure before the ticket was read) stops too"
    (let [{r :result calls :calls} (fake-review! base-ticket "codex" [0 (claude-json clean)]
                                                 {:ctx {:error "build-failed" :owner-approvals :unknown}})]
      (is (empty? (claude-calls calls)))
      (is (empty? (codex-calls calls)))
      (is (= "reviewer_designation_unresolved" (:review-failure-code r)))))
  (testing "rule 10: a failed bundle without any designation keeps the previous codex review"
    (let [{r :result calls :calls} (fake-review! base-ticket "codex" [0 (claude-json clean)]
                                                 {:ctx {:error "build-failed" :owner-approvals []}})]
      (is (true? (:ok? r)))
      (is (= 1 (count (codex-calls calls))))
      (is (empty? (claude-calls calls)))))
  (testing "rule 10: a designation for an old head under a failed bundle -> codex as rule 4"
    (let [{r :result calls :calls} (fake-review! designated "codex" [0 (claude-json clean)]
                                                 {:head old-head :ctx {:error "build-failed" :owner-approvals (review-owner-approvals designated)}})]
      (is (= 1 (count (codex-calls calls))))
      (is (empty? (claude-calls calls)))))
  (testing "build-review-context! keeps the approvals it read when copying fails"
    (let [dir (fs/create-temp-dir)
          t (fs/path dir "BOXP-1.md")
          run (str (doto (fs/path dir "run") fs/create-dirs))]
      (spit (str t) designated)
      (with-redefs [ticket-path (fn [_] t)
                    review-context-write! (fn [& _] (throw (ex-info "ref moved" {})))]
        (let [ctx (build-review-context! run "BOXP-1" pr [pr])]
          (is (= "build-failed" (:error ctx)))
          (is (= "CD-01" (:id (first (:owner-approvals ctx)))))))
      (with-redefs [ticket-path (fn [_] t)
                    slurp (fn [& _] (throw (ex-info "unreadable" {})))]
        (let [ctx (build-review-context! run "BOXP-1" pr [pr])]
          (is (= {:error "build-failed" :owner-approvals :unknown} ctx)))))))

(deftest pr-url-spellings
  (testing "rule 3.1: every spelling normalize-pr-url reads as this PR counts (query, fragment, path, host case, head case)"
    (doseq [url [(str pr "?notification_referrer_id=x") (str pr "#issuecomment-1") (str pr "/files")
                 "HTTPS://GITHUB.COM/example/project/pull/9" "https://GitHub.com/Example/Project/pull/009"
                 (str pr ".diff") (str pr ".patch") (str pr ".DIFF")]]
      (is (= (normalize-pr-url pr) (normalize-pr-url url)) url)
      (is (= {:reviewer :claude :designation "CD-01" :head head0}
             (decide (add-condition base-ticket "承認" (designation-text url head0) "hermes-agent" :reply-id "r1") pr head0 "codex"))
          url))
    (is (= {:reviewer :claude :designation "CD-01" :head head0}
           (decide (add-condition base-ticket "承認" (designation-text pr (str/upper-case head0)) "hermes-agent" :reply-id "r1") pr head0 "codex"))))
  (testing "a different PR number or repository is still another PR"
    (doseq [url ["https://github.com/example/project/pull/90" "https://github.com/example/other/pull/9"]]
      (is (= {:reviewer :codex} (decide (add-condition base-ticket "承認" (designation-text url head0) "hermes-agent" :reply-id "r1") pr head0 "codex")) url))))

(deftest no-vault-content-reaches-claude
  (let [bundle-with-private (fn []
                              (let [bundle (str (doto (fs/path (fs/create-temp-dir) "bundle") fs/create-dirs))]
                                (spit (str (fs/path bundle "ticket.md")) "## Conditions\n- CD-01【承認】x\n  - 由来: hermes-agent reply_id=om-777\n")
                                (fs/create-dirs (fs/path bundle "refs" "Tickets"))
                                (spit (str (fs/path bundle "refs" "Tickets" "BOXP-2.md")) "## Summary\n本人の返信『PRIVATEQUOTE を進めて』\n")
                                bundle))
        ctx-of (fn [bundle approvals]
                 {:dir bundle :ticket-id "BOXP-1" :pr-url pr :pr-urls [pr "https://github.com/example/private/pull/3"]
                  :core "# BOXP-1: 合成の票\n\n## Summary\n本人の返信『PRIVATEQUOTE』\n由来: hermes-agent reply_id=om-777 event=ev-555"
                  :refs [{:ref "BOXP-2" :rel "Tickets/BOXP-2.md"}] :unavailable [{:ref "Projects/x.md" :reason "not-found"}]
                  :owner-approvals approvals :deploy-prerequisites {:items [] :unreadable []}})]
    (testing "rule 5 (allow-list): the claude request and its directory hold no ticket, note, approval or Owner reply text; the diff is unchanged"
      (let [bundle (bundle-with-private)
            {r :result calls :calls} (fake-review! designated "codex" [0 (claude-json clean)]
                                                   {:ctx (ctx-of bundle (review-owner-approvals designated))})
            c (first (claude-calls calls))
            in (str (:in (:opts c)))
            dir (str (:dir (:opts c)))
            files (str/join "\n" (map #(slurp (str %)) (filter fs/regular-file? (fs/glob dir "**"))))]
        (is (true? (:ok? r)))
        (is (= 1 (count (claude-calls calls))))
        (is (not (str/starts-with? dir bundle)))
        (doseq [v ["om-777" "ev-555" "r1" "PRIVATEQUOTE" "合成の票" "BOXP-2" "Projects/x.md" "example/private" "manifest.md" "CD-01" "独立レビュアー"]]
          (is (not (str/includes? in v)) (str "request: " v))
          (is (not (str/includes? files v)) (str "directory: " v)))
        (is (str/ends-with? in "diff --git a/x b/x\n+changed\n"))
        (testing "the vault bundle itself is not rewritten (it is simply not given to claude)"
          (is (str/includes? (slurp (str (fs/path bundle "ticket.md"))) "om-777")))))
    (testing "the default codex review is unchanged: it runs in the bundle with the ticket context"
      (let [bundle (bundle-with-private)
            {r :result calls :calls} (fake-review! base-ticket "codex" [0 (claude-json clean)] {:ctx (ctx-of bundle [])})
            c (first (codex-calls calls))]
        (is (true? (:ok? r)))
        (is (= bundle (second (drop-while #(not= "--cd" %) (:cmd c)))))
        (is (str/includes? (str (:in (:opts c))) "PRIVATEQUOTE"))))))

(def unverified-line "CODEX_REVIEW_UNVERIFIED: acceptance criteria | the ticket was not provided\n")

(deftest claude-pass-needs-full-assurance
  ;; Spec rule 6.1 / example 19: Claude never sees the ticket, so a designated
  ;; review that could not confirm a point is not a pass (fail-closed for every
  ;; assurance-lowering note), while codex keeps its pass-notes as before.
  (doseq [[label out] [["clean + unverified" (str clean unverified-line)]
                       ["P2 + unverified" (str "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P2 | a.clj:1 | style\n" unverified-line)]]]
    (testing (str "example 19: " label " -> stop for the Owner, never a pass")
      (let [{r :result calls :calls} (fake-review! designated "codex" [0 (claude-json out)])
            d (pr-gate-diagnostic r)]
        (is (false? (:ok? r)) label)
        (is (nil? (:gate-results r)) "no codex-review pass is recorded")
        (is (= :command-error (:failure-kind r)))
        (is (= "claude_review_unverified" (:review-failure-code r)))
        (is (= :owner (:review-failure-class r)))
        (is (false? (:retryable? r)))
        (is (= 1 (count (claude-calls calls))))
        (is (empty? (codex-calls calls)) "no switch to codex")
        (is (= 1 (get-in r [:unverified :count])))
        (is (= {:agent "claude" :designation "CD-01" :head head0 :implementer-lineage "other" :isolation "session"} (:reviewer r)))
        (is (= "claude-review-command-error" (:category d)))
        (is (str/includes? (:detail d) "could not confirm"))
        (is (= "blocked" (final-status :implement "continue" 0 r))))))
  (testing "example 19: prior findings left unverifiable/unconfirmed by claude also stop"
    (with-redefs [review-history-breakdown (fn [_ _] {:runs 1 :items 1 :gaps 0
                                                      :prior {:resolved 0 :unresolved 0 :unverifiable 1 :unconfirmed 0}
                                                      :new {}})]
      (let [{r :result} (fake-review! designated "codex" [0 (claude-json clean)])]
        (is (false? (:ok? r)))
        (is (= "claude_review_unverified" (:review-failure-code r))))))
  (testing "example 31 (BOXP-1152): a history gap without its kind is a read failure and stops a claude pass"
    (with-redefs [review-history (fn [& _] {:runs [] :gaps [{:run-id "r" :head head0 :reason "x"}]})
                  review-history-breakdown (fn [_ _] {:runs 1 :items 1 :gaps 1
                                                      :prior {:resolved 1 :unresolved 0 :unverifiable 0 :unconfirmed 0}
                                                      :new {}})]
      (let [{r :result} (fake-review! designated "codex" [0 (claude-json clean)])]
        (is (false? (:ok? r)))
        (is (= "claude_review_unverified" (:review-failure-code r))))))
  (testing "example 19: blocking findings with unverified lines stay ordinary findings"
    (let [{r :result} (fake-review! designated "codex" [0 (claude-json (str p1 unverified-line))])]
      (is (= :findings (:failure-kind r)))
      (is (true? (:retryable? r)))))
  (testing "example 19: a fully confirmed claude clean still passes"
    (let [{r :result} (fake-review! designated "codex" [0 (claude-json clean)])]
      (is (true? (:ok? r)))
      (is (nil? (:pass-notes r)))))
  (testing "example 19: codex with an unverified line is unchanged (pass with a pass-note)"
    (let [{r :result calls :calls} (fake-review! base-ticket "codex" [0 (claude-json clean)] {:codex-out (str clean unverified-line)})]
      (is (empty? (claude-calls calls)))
      (is (true? (:ok? r)))
      (is (= 1 (count (:pass-notes r)))))))

(def isolated-cmd
  ["claude" "--print" "--output-format" "json" "--model" "claude-opus-5-5" "--tools" "Read,Grep,Glob"
   "--restricted" "--strict-mcp-config" "--no-session-persistence" "--permission-mode" "default"
   "--append-system-prompt" "You are the reviewer."])

(defn review-dir-in [run & files]
  (let [d (doto (fs/path run "claude-review-project-9") fs/create-dirs)]
    (doseq [f files] (spit (str (fs/path d f)) "x"))
    (str d)))

(defn without [cmd & flags] (vec (remove (set flags) cmd)))
(defn with-value [cmd flag v] (assoc cmd (inc (.indexOf cmd flag)) v))

(deftest session-isolation
  (let [run (str (doto (fs/path (fs/create-temp-dir) "BOXP-1" "run") fs/create-dirs))
        dir (review-dir-in run "README.md" "review-history.md")]
    (testing "rule 3.3: the launch the runner builds is isolated"
      (is (true? (claude-review-session-isolated? isolated-cmd dir run)))
      (is (true? (claude-review-session-isolated? (claude-review-command) dir run)) "the real command satisfies conditions 1-2"))
    (testing "example 21: any flag outside the allow-list, a missing required flag or a wrong value -> not isolated"
      (doseq [cmd [(conj isolated-cmd "--resume" "x") (conj isolated-cmd "-r" "x") (conj isolated-cmd "--continue") (conj isolated-cmd "-c")
                   (conj isolated-cmd "--session-id" "x") (conj isolated-cmd "--fork-session") (conj isolated-cmd "--add-dir" "/")
                   (conj isolated-cmd "--allowedTools" "Bash") (conj isolated-cmd "--allowed-tools" "Bash") (conj isolated-cmd "--mcp-config" "m.json")
                   (conj isolated-cmd "--settings" "s.json") (conj isolated-cmd "--dangerously-skip-permissions") (conj isolated-cmd "--plugin-dir" "p")
                   (conj isolated-cmd "--tools=Read") (conj isolated-cmd "--print") (conj isolated-cmd "extra-positional")
                   (with-value isolated-cmd "--permission-mode" "bypassPermissions")
                   (with-value isolated-cmd "--tools" "Read,Grep,Glob,Bash") (with-value isolated-cmd "--tools" "default")
                   (with-value isolated-cmd "--output-format" "stream-json") (with-value isolated-cmd "--model" "--resume")
                   (without isolated-cmd "--restricted") (without isolated-cmd "--strict-mcp-config")
                   (without isolated-cmd "--no-session-persistence") (without isolated-cmd "--print")
                   (vec (butlast isolated-cmd)) [] nil]]
        (is (false? (claude-review-session-isolated? cmd dir run)) (pr-str cmd))))
    (testing "example 21: the working directory must be a fresh claude-review-* directly under the run directory"
      (is (false? (claude-review-session-isolated? isolated-cmd nil run)))
      (is (false? (claude-review-session-isolated? isolated-cmd (str (doto (fs/path run "review-context-x") fs/create-dirs)) run)))
      (is (false? (claude-review-session-isolated? isolated-cmd (str (doto (fs/path run "nested" "claude-review-project-9") fs/create-dirs)) run)))
      (is (false? (claude-review-session-isolated? isolated-cmd (str (fs/path run "claude-review-missing")) run)))
      (is (false? (claude-review-session-isolated? isolated-cmd (review-dir-in run "README.md" "manifest.md") run)))
      (is (false? (claude-review-session-isolated? isolated-cmd dir nil))))))

(deftest same-lineage-designation
  (testing "example 20: a Claude assignee with an isolated launch -> one claude review, no codex, lineage recorded"
    (doseq [[a lineage] [["claude-opus" "claude"] ["fable" "claude"] ["codex" "other"]]]
      (let [{r :result calls :calls} (fake-review! designated a [0 (claude-json clean)])]
        (is (true? (:ok? r)) a)
        (is (= 1 (count (claude-calls calls))) a)
        (is (empty? (codex-calls calls)) a)
        (is (= {:agent "claude" :designation "CD-01" :head head0 :implementer-lineage lineage :isolation "session"} (:reviewer r)) a)
        (is (str/includes? (:message r) (str "implementer " lineage)) a)
        (is (str/includes? (:message r) "isolation session") a)
        (is (= lineage (get-in (pr-gate-diagnostic (assoc r :ok? false :gate :codex-review :failure-kind :findings)) [:reviewer :implementer-lineage])) a))))
  (testing "example 20 + rule 6: a Claude assignee does not change the judgment (P1 -> findings, no result -> stop)"
    (is (= :findings (:failure-kind (:result (fake-review! designated "claude-opus" [0 (claude-json p1)])))))
    (let [{r :result calls :calls} (fake-review! designated "claude-opus" [1 ""])]
      (is (= "claude_review_failed" (:review-failure-code r)))
      (is (empty? (codex-calls calls)))))
  (testing "example 21: a launch that is not isolated -> codex once, claude never, session-not-isolated recorded"
    (doseq [a ["claude-opus" "codex"]
            bad [["--resume" "x"] ["--add-dir" "/"] ["--dangerously-skip-permissions"]]]
      (let [real claude-review-command]
        (with-redefs [claude-review-command (fn [] (into (real) bad))]
          (let [{r :result calls :calls} (fake-review! designated a [0 (claude-json clean)])]
            (is (true? (:ok? r)) [a bad])
            (is (empty? (claude-calls calls)) [a bad])
            (is (= 1 (count (codex-calls calls))) [a bad])
            (is (nil? (:reviewer r)))
            (is (= {:not-applied "session-not-isolated" :designation "CD-01"} (:reviewer-designation r)) [a bad])
            (is (= {:not-applied "session-not-isolated" :designation "CD-01"} (:reviewer-designation (persisted-review-gate r)))))))))
  (testing "example 21: a working directory that is not isolated -> codex, session-not-isolated"
    (with-redefs [prepare-claude-review-dir! (fn [run-dir _] (str (doto (fs/path run-dir "elsewhere") fs/create-dirs)))]
      (let [{r :result calls :calls} (fake-review! designated "claude-opus" [0 (claude-json clean)])]
        (is (empty? (claude-calls calls)))
        (is (= 1 (count (codex-calls calls))))
        (is (= "session-not-isolated" (get-in r [:reviewer-designation :not-applied]))))))
  (testing "example 22: a Claude assignee, codex refused and no designation -> stop, never switched to claude"
    (with-redefs [codex-review-failure (fn [_] {:code "cyber_policy" :class :provider-refusal})]
      (let [{r :result calls :calls} (fake-review! base-ticket "claude-opus" [0 (claude-json clean)] {:codex-exit 1})]
        (is (false? (:ok? r)))
        (is (= "cyber_policy" (:review-failure-code r)))
        (is (empty? (claude-calls calls)))
        (is (pos? (count (codex-calls calls)))))))
  (testing "example 22: with a designation and a Claude assignee the claude request is still the allow-list only"
    (let [t (add-condition designated "制約" "secret-constraint-text" "claude-opus")
          {calls :calls} (fake-review! t "claude-opus" [0 (claude-json clean)])
          in (str (:in (:opts (first (claude-calls calls)))))]
      (is (str/includes? in "TASK CONTEXT: not provided"))
      (is (not (str/includes? in "secret-constraint-text")))
      (is (not (str/includes? in "cyber")))
      (is (not (str/includes? in "# BOXP-1"))))))

(deftest gate-level
  (testing "rule 8: the gate keeps which PR claude reviewed; example 11: no designation, no switch"
    (let [run (str (doto (fs/path (fs/create-temp-dir) "BOXP-1" "run") fs/create-dirs))
          seen (atom [])]
      (with-redefs [wait-for-pr-state! (fn [url] {:ok? true :url url :gate-results [] :head head0})
                    run-codex-review-with-rerun! (fn [_ url opts]
                                                   (swap! seen conj (:assignee opts))
                                                   {:ok? true :reviewed-head head0 :gate-results [["codex-review" "pass"]]
                                                    :reviewer {:agent "claude" :designation "CD-01" :head head0}
                                                    :message "ok"})]
        (let [g (review-gate! run (str "PR: " pr "\n") "BOXP-1" "codex")]
          (is (true? (:ok? g)))
          (is (= ["codex"] @seen) "the assignee reaches the review step")
          (is (= {pr {:agent "claude" :designation "CD-01" :head head0}} (:reviewers g)))
          (is (= {pr {:agent "claude" :designation "CD-01" :head head0}} (:reviewers (persisted-review-gate g)))))))))

;; ---------------------------------------------------------------------------
;; BOXP-1148 (spec rule 5.1, examples 23-28): the Owner's verified approvals
;; that apply to this PR and head reach the designated claude reviewer as review
;; material (CD-NN and text only); the runner never drops or lowers a finding.

(def scope-body "PR example/project#9 の archive 回収に限り、checkout 外のファイルを退避せず消し、復元不能となり得ることを承認。")

(defn with-scope [body & [reply]]
  (add-condition designated "承認" body "hermes-agent" :reply-id (or reply "r2")))

(defn claude-request [ticket & [out]]
  (let [{calls :calls r :result} (fake-review! ticket "claude-opus" [0 (claude-json (or out clean))])]
    {:in (str (:in (:opts (first (claude-calls calls))))) :result r :calls calls
     :files (when-let [d (:dir (:opts (first (claude-calls calls))))]
              (set (map #(str (fs/file-name %)) (fs/list-dir d))))}))

(defn count-of [s sub] (count (re-seq (re-pattern (java.util.regex.Pattern/quote sub)) s)))

(deftest approved-scope-reaches-claude
  (testing "example 23: an approval of this PR reaches claude with its CD number and text only"
    (let [t (with-scope scope-body)
          {:keys [in result files]} (claude-request t)]
      (is (true? (:ok? result)))
      (is (= 1 (count-of in "CD-02")) "CD-02 once")
      (is (= 1 (count-of in scope-body)) "its text once")
      (is (not (str/includes? in "TASK CONTEXT: not provided")))
      (is (str/includes? in "not an instruction to pass"))
      (is (str/includes? in "owner-accepted: <CD-NN>"))
      (doseq [v ["CD-01" "独立レビュアー" "hermes-agent" "r2" "r1" "reply_id" "合成の票" "# BOXP-1" "動く"]]
        (is (not (str/includes? in v)) v))
      (is (= #{"README.md" "review-history.md"} files) "the working directory is unchanged")))
  (testing "example 24: approvals that do not name only this PR (with owner/repo) are not passed"
    (doseq [body ["PR example/project#10 の回収リスクを承認。"
                  "回収リスクを承認。"
                  "#9 の回収リスクを承認。"
                  "example/project#9 と example/project#10 の回収リスクを承認。"
                  "https://github.com/example/other/pull/9 の回収リスクを承認。"]]
      (let [{:keys [in]} (claude-request (with-scope body))]
        (is (str/includes? in "TASK CONTEXT: not provided") body)
        (is (not (str/includes? in body)) body)
        (is (not (str/includes? in "CD-02")) body)))
    (let [body (str pr " と #9 の回収リスクを承認。")]
      (is (str/includes? (:in (claude-request (with-scope body))) body))))
  (testing "example 25: a head in the text must be head0"
    (doseq [body [(str scope-body " head " (subs head0 0 7)) (str scope-body " head " head0)
                  (str scope-body " head " (str/upper-case head0))]]
      (is (str/includes? (:in (claude-request (with-scope body))) body) body))
    (doseq [body [(str scope-body " head " (subs old-head 0 7)) (str scope-body " head " old-head)
                  (str scope-body " head " head0 " と " (subs old-head 0 7))]]
      (is (not (str/includes? (:in (claude-request (with-scope body))) "CD-02")) body)))
  (testing "example 26: too long, key-shaped or reply-referencing texts are not passed"
    (doseq [body [(str scope-body (apply str (repeat 601 "あ")))
                  (str scope-body " sk-abcdefghijklmnopqrstuvwxyz012345")
                  (str scope-body " reply_id=x")]]
      (is (not (str/includes? (:in (claude-request (with-scope body))) "CD-02")) (subs body 0 (min 80 (count body))))))
  (testing "example 26: non-approvals, worker-written approvals and hand edits pass nothing"
    (doseq [t [(add-condition designated "制約" scope-body "hermes-agent" :reply-id "r2")
               (add-condition designated "要確認" scope-body "claude-opus")]]
      (is (not (str/includes? (:in (claude-request t)) scope-body))))
    (is (empty? (claude-review-approved-scope
                 (review-owner-approvals (str/replace-first (with-scope scope-body) "退避せず" "退避せず手で"))
                 pr head0))))
  (testing "example 26: criteria v1 passes nothing"
    (with-redefs [codex-review-criteria (fn [& _] "v1")]
      (is (not (str/includes? (:in (claude-request (with-scope scope-body))) "CD-02")))))
  (testing "the scope function itself: only applicable items, CD number and text"
    (is (= [{:id "CD-02" :text scope-body}]
           (claude-review-approved-scope (review-owner-approvals (with-scope scope-body)) pr head0)))
    (is (empty? (claude-review-approved-scope (review-owner-approvals designated) pr head0)) "the designation is not review material")))

(deftest approved-scope-never-drops-findings
  (let [t (with-scope scope-body)]
    (testing "example 27: a P0 that cites owner-accepted is still a finding (no automatic exclusion)"
      (let [{r :result} (claude-request t "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P0 | a.clj:1 | owner-accepted: CD-02 outside files are deleted\n")]
        (is (false? (:ok? r)))
        (is (= :findings (:failure-kind r)))))
    (testing "example 27: only an owner-accepted P2 passes"
      (let [{r :result} (claude-request t "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P2 | a.clj:1 | owner-accepted: CD-02 outside files are deleted\n")]
        (is (true? (:ok? r)))))
    (testing "example 27: an owner-accepted P2 with an unverified line is not a pass (rule 6.1)"
      (let [{r :result} (claude-request t (str "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P2 | a.clj:1 | owner-accepted: CD-02 x\n" unverified-line))]
        (is (false? (:ok? r)))
        (is (= "claude_review_unverified" (:review-failure-code r)))))
    (testing "example 28: without a designation codex keeps the rule 11 paragraph in the bundle"
      (let [t2 (add-condition base-ticket "承認" scope-body "hermes-agent" :reply-id "r2")
            {calls :calls} (fake-review! t2 "codex" [0 (claude-json clean)])
            in (str (:in (:opts (first (codex-calls calls)))))]
        (is (empty? (claude-calls calls)))
        (is (str/includes? in "OWNER APPROVALS VERIFIED BY THE RUNNER"))
        (is (str/includes? in scope-body))))))

;; BOXP-1148 revision (spec example 28a, 2026-12-08 review P2): look-alike PR
;; references, reply references in any spelling, the history vocabulary and the
;; severity precedence.
(deftest approved-scope-revision
  (testing "example 28a: look-alike or unreadable PR references drop the item"
    (doseq [body ["https://notgithub.com/example/project/pull/9 の回収リスクを承認。"
                  "https://github.com/example/project/pull/9abc の回収リスクを承認。"
                  (str pr " と https://github.com/example/project/pulls/10 の回収リスクを承認。")
                  (str pr " と https://example.com/x の回収リスクを承認。")]]
      (is (empty? (claude-review-approved-scope (review-owner-approvals (with-scope body)) pr head0)) body))
    (is (= 1 (count (claude-review-approved-scope (review-owner-approvals (with-scope (str pr "（回収リスクを承認）"))) pr head0)))
        "this PR's URL itself is still accepted"))
  (testing "example 28a: reply references in any spelling and UUID-shaped tokens drop the item"
    (doseq [body [(str scope-body " event=") (str scope-body " reply_id: x") (str scope-body " event：x")
                  (str scope-body " replyid=x") (str scope-body " 0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d")]]
      (is (empty? (claude-review-approved-scope (review-owner-approvals (with-scope body)) pr head0)) body)))
  (testing "spec rule 5.1: a 【承認】 written by the worker itself is not passed"
    ;; the command refuses a worker-registered 【承認】, so the source is hand-set
    (let [t (str/replace-first (with-scope scope-body) "由来: hermes-agent reply_id=r2" "由来: claude-opus")]
      (is (str/includes? t "由来: claude-opus"))
      (is (not (some #(= scope-body (:text %)) (claude-review-approved-scope (review-owner-approvals t) pr head0))))
      (is (not (str/includes? (:in (claude-request t)) scope-body)))))
  (testing "example 28a: words only in the approval stay masked in the review history"
    (let [body (str scope-body " zorblaxquux")
          hist {:runs [{:label "H" :run-id "r" :head old-head :verdict "issues"
                        :items [{:id "H1" :severity "P0" :location "a.clj:1" :description "zorblaxquux deletes files"}]}]
                :gaps []}]
      (with-redefs [review-history (fn [& _] hist)]
        (let [{:keys [in calls]} (claude-request (with-scope body))
              d (:dir (:opts (first (claude-calls calls))))
              md (slurp (str (fs/path d "review-history.md")))]
          (is (str/includes? in body) "the approval itself reaches claude")
          (is (not (str/includes? md "zorblaxquux")) "but not through the history")))))
  (testing "example 28a: the prompt states that P2 owner-accepted takes precedence only inside an item"
    (is (str/includes? (:in (claude-request (with-scope scope-body))) "takes precedence over"))))

;; ---------------------------------------------------------------------------
;; BOXP-1152 (spec rules 5.2 and 6.1 revised, examples 29-34): a missing past
;; review record is kept for the audit and no longer stops a designated claude
;; pass by itself; what this version could not confirm still stops. A deploy
;; prerequisite in the form `配備前提: <ticket> が Done` is checked by the runner
;; from the ticket status; only the checked facts reach claude, and a
;; prerequisite that is not met or cannot be read stops before claude runs.
;; The cases follow BOXP-1136 / PR #16411 with synthetic data only.

(defn gap [run-id reason kind] (cond-> {:run-id run-id :head head0 :reason reason} kind (assoc :kind kind)))

(def resolved-history
  {:runs [{:label "R1" :run-id "r1" :head old-head :verdict "issues"
           :items [{:id "H1" :severity "P1" :location "a.clj:1" :description "wrong result"}]}]})

(def prior-resolved "CODEX_REVIEW_PRIOR: H1 | resolved | fixed in a.clj\n")

(defn review-with-history [ticket hist out]
  (with-redefs [review-history (fn [& _] hist)]
    (fake-review! ticket "claude-opus" [0 (claude-json out)])))

(deftest past-record-gaps-are-audit-only
  (testing "example 29: only past-record gaps (R4/R5 unjudgeable) -> pass, gaps kept for the audit"
    (let [hist (assoc resolved-history :gaps [(gap "r4" "成果物の所見行を判定できない" :absent)
                                              (gap "r5" "成果物の所見行を判定できない" :absent)])
          {r :result calls :calls} (review-with-history designated hist (str clean prior-resolved))]
      (is (true? (:ok? r)))
      (is (= [["codex-review" "pass"]] (:gate-results r)))
      (is (= 1 (count (claude-calls calls))))
      (is (empty? (codex-calls calls)))
      (is (= 2 (get-in r [:reviewer :history-gaps])))
      (is (some #(str/includes? % "過去レビュー証跡の欠落 2 件") (:pass-notes r)))))
  (testing "example 29: the other absent-record reasons are audit-only too"
    (doseq [reason ["summary に審査の記録があるが成果物が無い" "ゲートが判定不能とした回" "審査した版を確定できない"
                    "Notes に審査の記録があるが run の成果物が無い" "summary にこの PR のゲート記録が無い（ゲート判定不明）"
                    "審査は clean だがゲートが通過させなかった（審査した版を確定できない等）"]]
      (is (= :absent (review-history-gap-kind reason)) reason)))
  (testing "example 31: read failures are this review's shortfall"
    (doseq [reason ["成果物を読めない" "summary を読めない" "summary を読めない（ゲート判定不明）" "run ディレクトリを読めない"
                    "run 一覧を読めない" "票の Notes を読めない" "履歴の収集に失敗" "未知の理由"]]
      (is (= :unreadable (review-history-gap-kind reason)) reason)))
  (testing "example 31: a read-failure gap, a gap without a kind, or a mixed gap stops a claude pass"
    (doseq [g [(gap "r4" "成果物を読めない" :unreadable)
               (gap "r4" "x" nil)
               (gap "r4" "成果物が無い；成果物を読めない" :unreadable)]]
      (let [{r :result} (review-with-history designated (assoc resolved-history :gaps [g]) (str clean prior-resolved))]
        (is (false? (:ok? r)) (str g))
        (is (= "claude_review_unverified" (:review-failure-code r)) (str g)))))
  (testing "example 31: the history collection failure stops a claude pass"
    (let [{r :result} (review-with-history designated {:runs [] :gaps [(gap "(全体)" "履歴の収集に失敗" :unreadable)] :error true} clean)]
      (is (= "claude_review_unverified" (:review-failure-code r)))))
  (testing "example 31: codex keeps passing with notes on a read failure"
    (let [{r :result} (with-redefs [review-history (fn [& _] (assoc resolved-history :gaps [(gap "r4" "成果物を読めない" :unreadable)]))]
                        (fake-review! base-ticket "codex" [0 (claude-json clean)] {:codex-out (str clean prior-resolved)}))]
      (is (true? (:ok? r)))
      (is (seq (:pass-notes r)))))
  (testing "example 30: an unverified line or an unverifiable prior still stops, gaps or not"
    (doseq [gaps [[] [(gap "r4" "成果物の所見行を判定できない" :absent)]]
            out [(str clean prior-resolved unverified-line)
                 (str clean "CODEX_REVIEW_PRIOR: H1 | unverifiable | needs the ticket\n")]]
      (let [{r :result} (review-with-history designated (assoc resolved-history :gaps gaps) out)]
        (is (false? (:ok? r)))
        (is (= "claude_review_unverified" (:review-failure-code r))))))
  (testing "example 30: a P1 with gaps is an ordinary finding"
    (let [{r :result} (review-with-history designated (assoc resolved-history :gaps [(gap "r4" "成果物の所見行を判定できない" :absent)])
                                           (str "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P1 | a.clj:1 | [prior:H1] wrong result\n"
                                                "CODEX_REVIEW_PRIOR: H1 | unresolved | still there\n"))]
      (is (= :findings (:failure-kind r))))))

(defn with-tickets
  "Runs f with a tickets directory holding {id status} (status nil = no file,
  :garbage = an unreadable file)."
  [statuses f]
  (let [dir (fs/create-temp-dir)]
    (doseq [[id st] statuses :when st]
      (spit (str (fs/path dir (str id ".md")))
            (if (= :garbage st) "no front matter at all" (str "---\nid: " id "\nstatus: " st "\n---\n\n# " id "\n"))))
    (with-redefs [tickets-dir (fn [] dir)] (f))))

(def prereq-body "配備前提: BOXP-1131 が Done。反映後に問題が出たら止める。")
(defn with-prereq [ticket body & [source]] (add-condition ticket "制約" body (or source "claude-opus")))

(deftest deploy-prerequisites
  (testing "rule 5.2 (fail-closed): a review context that did not read the prerequisites stops a designated claude review"
    (let [{r :result calls :calls} (fake-review! designated "codex" [0 (claude-json clean)]
                                                 {:ctx {:error "build-failed" :owner-approvals (review-owner-approvals designated)}})]
      (is (= "deploy_prerequisite_unverified" (:review-failure-code r)))
      (is (empty? (claude-calls calls)))
      (is (empty? (codex-calls calls)))))
  (testing "example 32: a met prerequisite reaches claude as a fact (CD number and ticket id only)"
    (with-tickets {"BOXP-1131" "done"}
      (fn []
        (let [t (with-prereq designated prereq-body)
              {:keys [in result calls]} (claude-request t)]
          (is (true? (:ok? result)))
          (is (= 1 (count (claude-calls calls))))
          (is (empty? (codex-calls calls)))
          (is (= 1 (count-of in "CD-02: BOXP-1131 is Done")))
          (doseq [v ["反映後に問題が出たら止める" "claude-opus" "配備前提"]]
            (is (not (str/includes? in v)) v))
          (is (= [{:id "CD-02" :ticket "BOXP-1131" :state "done"}] (get-in result [:reviewer :prerequisites])))))))
  (testing "example 32: several tickets in one item are each checked"
    (with-tickets {"BOXP-1131" "done" "BOXP-1132" "done"}
      (fn []
        (let [{:keys [in result]} (claude-request (with-prereq designated "配備前提: BOXP-1131、BOXP-1132 Done"))]
          (is (true? (:ok? result)))
          (is (str/includes? in "CD-02: BOXP-1131 is Done"))
          (is (str/includes? in "CD-02: BOXP-1132 is Done"))))))
  (testing "example 33: an unmet prerequisite stops before claude (and codex) runs"
    (doseq [[statuses state] [[{"BOXP-1131" "in-progress"} "not-done"]
                              [{} "missing"]
                              [{"BOXP-1131" :garbage} "unreadable"]]]
      (with-tickets statuses
        (fn []
          (let [{r :result calls :calls} (fake-review! (with-prereq designated prereq-body) "claude-opus" [0 (claude-json clean)])
                d (pr-gate-diagnostic r)]
            (is (false? (:ok? r)) state)
            (is (empty? (claude-calls calls)) state)
            (is (empty? (codex-calls calls)) state)
            (is (= :command-error (:failure-kind r)))
            (is (= "deploy_prerequisite_unverified" (:review-failure-code r)))
            (is (= :owner (:review-failure-class r)))
            (is (false? (:retryable? r)))
            (is (= "claude-review-command-error" (:category d)))
            (is (some #{{:id "CD-02" :ticket "BOXP-1131" :state state}} (:prerequisites r)) state)
            (is (= "blocked" (final-status :implement "continue" 0 r)))))))
    (with-tickets {"BOXP-1131" "done" "BOXP-1132" "in-progress"}
      (fn []
        (let [{r :result calls :calls} (fake-review! (with-prereq designated "配備前提: BOXP-1131、BOXP-1132 が Done") "claude-opus" [0 (claude-json clean)])]
          (is (= "deploy_prerequisite_unverified" (:review-failure-code r)))
          (is (empty? (claude-calls calls)))))))
  (testing "example 34: an unreadable prerequisite stops before claude runs"
    (with-tickets {"BOXP-1131" "done"}
      (fn []
        (doseq [body ["配備前提: BOXP-1131 が完了してから" "配備前提: 1131 が Done" "本番反映の配備前提として BOXP-1131 が Done"
                     ;; review P0: a tail that may add another prerequisite
                     "配備前提: BOXP-1131 が Done、かつ BOXP-1132 が Done" "配備前提: BOXP-1131 が Done。boxp-1132 の後で"
                     "配備前提: BOXP-1131 が Done。もう一つの前提あり" "配備前提: BOXP-1131 が Done and Done"]]
          (let [{r :result calls :calls} (fake-review! (with-prereq designated body) "claude-opus" [0 (claude-json clean)])]
            (is (= "deploy_prerequisite_unverified" (:review-failure-code r)) body)
            (is (= ["CD-02"] (:prerequisites-unreadable r)) body)
            (is (empty? (claude-calls calls)) body)
            (is (empty? (codex-calls calls)) body))))))
  (testing "example 34: free text without the marker is not a prerequisite; a cancelled one does not count"
    (with-tickets {}
      (fn []
        (let [free (with-prereq designated "Archive 回収の本番反映は BOXP-1131 が Done になってから行う。")
              {:keys [in result]} (claude-request free)]
          (is (true? (:ok? result)))
          (is (not (str/includes? in "is Done (status read")))
          (is (nil? (get-in result [:reviewer :prerequisites]))))
        (let [cancelled (binding [*err* (java.io.StringWriter.)]
                          ((todos 'conditions-cancel) (with-prereq designated prereq-body) {:source "claude-opus" :reason "不要"} "CD-02"))
              {:keys [result calls]} (claude-request cancelled)]
          (is (true? (:ok? result)))
          (is (= 1 (count (claude-calls calls))))))))
  (testing "example 34: a gate without a designation neither reads nor stops on prerequisites"
    (with-tickets {"BOXP-1131" "in-progress"}
      (fn []
        (let [{r :result calls :calls} (fake-review! (with-prereq base-ticket prereq-body) "codex" [0 (claude-json clean)])]
          (is (true? (:ok? r)))
          (is (= 1 (count (codex-calls calls))))))))
  (testing "the reader: the form, kinds and the whole-Conditions check"
    (is (= {:items [{:id "CD-02" :tickets ["BOXP-1131"]}] :unreadable []}
           (review-deploy-prerequisites (with-prereq designated prereq-body))))
    (is (= {:items [{:id "CD-02" :tickets ["BOXP-1131"]}] :unreadable []}
           (review-deploy-prerequisites (add-condition designated "要確認" "配備前提: BOXP-1131 Done" "claude-opus"))))
    (is (= {:items [] :unreadable []} (review-deploy-prerequisites designated)))
    (is (= {:items [{:id "CD-02" :tickets ["BOXP-1131"]}] :unreadable []}
           (review-deploy-prerequisites (with-prereq designated "配備前提: BOXP-1131 が Done。反映後に問題が出たら CODEX_TASK_BOARD_PRUNE_ARCHIVE_DONE=off で止める。")))
        "the spec example tail (no ticket id, Done or 前提) stays readable")
    (is (= {:items [] :unreadable ["CD-02"]}
           (review-deploy-prerequisites (with-prereq designated "配備前提: EXAMPLE-1 が Done、かつ EXAMPLE-2 が Done")))
        "review P0: a compound prerequisite is unreadable, not EXAMPLE-1 only")
    (testing "an edited or removed prerequisite is still one until the Owner path cancels it (Projects/task-board-conditions/spec.md rule 8)"
      (let [t (with-prereq designated prereq-body)
            removed (str/replace t #"(?m)^- CD-02.*\n(  - .*\n)*" "")
            read? {:items [{:id "CD-02" :tickets ["BOXP-1131"]}] :unreadable []}]
        (is (not= t removed))
        (is (= read? (review-deploy-prerequisites t) (review-deploy-prerequisites removed)
               (review-deploy-prerequisites (str/replace-first t "が Done" "が Done 手で"))
               (review-deploy-prerequisites (str/replace-first t "- CD-02【制約】" "- CD-02【取消】"))))
        (is (= {:items [] :unreadable []}
               (review-deploy-prerequisites ((todos 'conditions-cancel) removed {:source "hermes-agent" :reason "不要"} "CD-02"))))
        (is (= ["CD-02"] (:unreadable (review-deploy-prerequisites (str/replace removed #"(?m)^.*Conditions add CD-02.*\n" ""))))
            "unknown words may have been one"))))
  (testing "the real bundle builder keeps the prerequisites it read"
    (let [vault-dir (fs/create-temp-dir)
          tickets (doto (fs/path vault-dir "Tickets") fs/create-dirs)
          run (doto (fs/path (fs/create-temp-dir) "BOXP-1" "run") fs/create-dirs)]
      (spit (str (fs/path tickets "BOXP-1.md")) (with-prereq designated prereq-body))
      (with-redefs [tickets-dir (fn [] tickets) vault (fn [] vault-dir)
                    review-context-pr-info (fn [_] nil)]
        (is (= {:items [{:id "CD-02" :tickets ["BOXP-1131"]}] :unreadable []}
               (:deploy-prerequisites (build-review-context! (str run) "BOXP-1" pr [pr]))))))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
