#!/usr/bin/env bb
;; BOXP-1034: a P0/P1 review finding the Owner accepted (an Owner-path 【承認】
;; `所見受容: owner/repo#N@head file run-id`) passes the codex-review gate only for
;; the same PR, the same head and the same exact file, when it is a [prior:Hn]
;; finding seen at that head and reported by the named review run. Expected values come from
;; Projects/task-board-review-owner-acceptance/spec.md (Obsidian vault), not from
;; the implementation. All data is synthetic.
(require '[clojure.test :refer [deftest is testing run-tests]] '[clojure.string :as str] '[babashka.fs :as fs])
(System/setProperty "babashka.file" "/tmp/load-runner.bb")
(load-file "docker/codex-workspace/task-board/task_board_runner.bb")
(load-file "docker/codex-workspace/task-board/task_board_todos.bb")
(in-ns 'user)

(def todos-ns (the-ns 'task-board-todos))
(defn todos [sym] @(ns-resolve todos-ns sym))

(def base-ticket "---\nid: BOXP-1\nstatus: in-progress\nassignee: claude-opus\n---\n\n# BOXP-1: t\n\n## Summary\n\ns\n\n## Plan\n\n## Notes\n")

(defn add-condition [text kind body source & {:as extra}]
  (binding [*err* (java.io.StringWriter.)]
    ((todos 'conditions-add) text (merge {:kind kind :text body :source source} extra))))

(def pr-url "https://github.com/boxp/example/pull/16136")
(def head "5512537aa6bab46f699e5274797228258f113833")
(def file "terraform/cloudflare/example/tunnel.tf")
(def run1 "20261204T010000Z-11111111-1111-1111-1111-111111111111")
(def run2 "20261204T020000Z-22222222-2222-2222-2222-222222222222")
(def run3 "20261204T030000Z-33333333-3333-3333-3333-333333333333")
(def run4 "20261204T040000Z-44444444-4444-4444-4444-444444444444")
(def token (str "所見受容: boxp/example#16136@5512537 " file " " run2))

(def approved (add-condition base-ticket "承認" (str token " CD-09 で受容した一時停止の危険") "hermes-agent" :reply-id "r1"))

(def history
  {:runs [{:label "R1" :run-id run1 :head "5512537" :items [{:id "H1" :severity "P0" :location (str file ":9") :description "old"}]}
          {:label "R2" :run-id run2 :head "5512537" :items [{:id "H2" :severity "P0" :location (str file ":17") :description "same"}
                                                             {:id "H3" :severity "P2" :location "terraform/cloudflare/example/main.tf:3" :description "x"}]}
          {:label "R3" :run-id run3 :head "64b933e" :items [{:id "H4" :severity "P0" :location (str file ":17") :description "other head"}]}]
   :gaps []})

(defn finding [sev loc desc]
  {:severity sev :location loc :description desc
   :line (str "CODEX_REVIEW_FINDING: " sev " | " loc " | " desc)})

(def accepted-p0 (finding "P0" (str file ":17") "[prior:H2] 新tokenが届く前に全接続が切れると入口が止まる"))

(defn judge [text blocking & {:keys [h hist url] :or {h head hist history url pr-url}}]
  (owner-accepted-findings {:pr-url url :head h :blocking blocking :history hist
                            :basis (owner-accepted-findings-basis text)}))

(deftest basis-from-conditions
  (testing "an Owner approval carrying the token"
    (is (= [{:cd "CD-01" :pr "boxp/example#16136" :head "5512537" :file file :run run2}]
           (owner-accepted-findings-basis approved))))
  (testing "several tokens in one item"
    (is (= 2 (count (owner-accepted-findings-basis
                     (add-condition base-ticket "承認" (str token " 所見受容: boxp/example#16136@5512537 a/b.tf " run1) "hermes-agent" :reply-id "r1"))))))
  (testing "a constraint or an unconfirmed item is not an acceptance"
    (is (empty? (owner-accepted-findings-basis (add-condition base-ticket "制約" token "claude-opus"))))
    (is (empty? (owner-accepted-findings-basis (add-condition base-ticket "要確認" token "claude-opus")))))
  (testing "a cancelled approval"
    (is (empty? (owner-accepted-findings-basis ((todos 'conditions-cancel) approved {:source "hermes-agent" :reason "撤回"} "CD-01")))))
  (testing "an approval rewritten by hand"
    (is (empty? (owner-accepted-findings-basis (str/replace approved "@5512537" "@64b933e")))))
  (testing "an approval added by hand (no seal entry)"
    (let [hand (str/replace approved #"(?m)^(  - 由来: hermes-agent reply_id=r1)$"
                            (str "$1\n- CD-02【承認】所見受容: boxp/example#16136@5512537 other.tf " run2 "\n  - 由来: hermes-agent reply_id=r9"))]
      (is (= ["CD-01"] (map :cd (owner-accepted-findings-basis hand))))))
  (testing "an unsealed ticket"
    (is (empty? (owner-accepted-findings-basis (str/replace approved #"(?m)^conditions_seal: .*\n" "")))))
  (testing "a token only in Notes"
    (is (empty? (owner-accepted-findings-basis (str base-ticket "- 2026-12-04: " token "\n")))))
  (testing "a head shorter than 7 hex digits is not a token"
    (is (empty? (owner-accepted-findings-basis
                 (add-condition base-ticket "承認" (str "所見受容: boxp/example#16136@551253 " file " " run2) "hermes-agent" :reply-id "r1"))))))

(deftest spec-example-table
  (testing "row 1: same PR, head and file, [prior:Hn] seen at that head -> passes, CD-01"
    (let [r (judge approved [accepted-p0])]
      (is (= ["CD-01"] (:ids r)))
      (is (= 1 (count (:items r))))))
  (testing "a URL spelled differently is the same PR"
    (is (some? (judge approved [accepted-p0] :url "https://github.com/BOXP/Example/pull/16136/files"))))
  (testing "row 2: [new:missed] -> stops"
    (is (nil? (judge approved [(finding "P0" (str file ":17") "[new:missed] 新tokenが届く前に")]))))
  (testing "untagged -> stops"
    (is (nil? (judge approved [(finding "P0" (str file ":17") "新tokenが届く前に")]))))
  (testing "row 3: an extra P1 in a file outside the token -> stops (all are needed)"
    (is (nil? (judge approved [accepted-p0 (finding "P1" "terraform/cloudflare/example/main.tf:3" "[prior:H3] x")]))))
  (testing "row 4: another head -> stops"
    (is (nil? (judge approved [(finding "P0" (str file ":17") "[prior:H4] same")] :h "64b933e000000000000000000000000000000000"))))
  (testing "row 5: unknown reviewed head -> stops"
    (is (nil? (judge approved [accepted-p0] :h nil))))
  (testing "row 6: cancelled approval -> stops"
    (is (nil? (judge ((todos 'conditions-cancel) approved {:source "hermes-agent" :reason "撤回"} "CD-01") [accepted-p0]))))
  (testing "row 7: token only as a constraint -> stops"
    (is (nil? (judge (add-condition base-ticket "制約" token "claude-opus") [accepted-p0]))))
  (testing "another PR -> stops"
    (is (nil? (judge approved [accepted-p0] :url "https://github.com/boxp/example/pull/16137")))))

(deftest prior-linkage
  (testing "a [prior:Hn] from a run at another head does not count"
    (is (nil? (judge approved [(finding "P0" (str file ":17") "[prior:H4] same")]))))
  (testing "every tagged Hn must be at the head and in the file"
    (is (some? (judge approved [(finding "P0" (str file ":17") "[prior:H1] [prior:H2] same")])))
    (is (nil? (judge approved [(finding "P0" (str file ":17") "[prior:H2] [prior:H4] same")])))
    (is (nil? (judge approved [(finding "P0" (str file ":17") "[prior:H2] [prior:H3] same")]))))
  (testing "an Hn outside the history does not count"
    (is (nil? (judge approved [(finding "P0" (str file ":17") "[prior:H9] same")]))))
  (testing "the finding's own file must match even when the Hn's does"
    (is (nil? (judge approved [(finding "P0" "terraform/cloudflare/example/other.tf:1" "[prior:H2] same")]))))
  (testing "no blocking finding -> nothing to accept"
    (is (nil? (judge approved [])))))

(deftest findings-record
  (testing "the Notes record says accepted, not resolved, and closes the unresolved record"
    (let [g {:ok? true :checked-pr-urls [pr-url] :checked-pr-heads {pr-url head}
             :owner-accepted {pr-url {:count 1 :ids ["CD-01"] :path "/r/x-owner-accepted.md"}}}
          prior {pr-url {:id "aaaaaaaaaaaa" :kind :blocking}}
          es (review-findings-entries "BOXP-1" "run9" g prior)
          e (first es)]
      (is (= 1 (count es)))
      (is (str/includes? (:note e) "レビュー本人受容で通過"))
      (is (not (str/includes? (:note e) "レビュー所見解消")))
      (doseq [part ["CD-01" "P0/P1 1件" "aaaaaaaaaaaa" "5512537" "/r/x-owner-accepted.md"]]
        (is (str/includes? (:note e) part) part))
      (let [steps (review-findings-note-steps [(str "- 2026-12-04: " (:note e))])]
        (is (= {pr-url {:id (:id e) :kind :resolved :after (:id e)}}
               (reduce review-findings-state-step {pr-url {:id "aaaaaaaaaaaa" :kind :blocking}} steps))))))
  (testing "a PR passed without acceptance keeps the resolved record"
    (let [g {:ok? true :checked-pr-urls [pr-url] :checked-pr-heads {pr-url head}}
          es (review-findings-entries "BOXP-1" "run9" g {pr-url {:id "aaaaaaaaaaaa" :kind :blocking}})]
      (is (str/includes? (:note (first es)) "レビュー所見解消")))))

;; ---------------------------------------------------------------------------
;; Isolated end-to-end: run-codex-review! and review-gate! with a fake codex and gh.

(def e2e-pr "https://github.com/boxp/arch/pull/100")
(def e2e-head "5512537aa6bab46f699e5274797228258f113833")
(def e2e-base "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee")
(def r-prev "20261204T110000Z-11111111-1111-1111-1111-111111111111")
(def r-now "20261204T120000Z-77777777-7777-7777-7777-777777777777")
(def e2e-file "terraform/x/tunnel.tf")

(defn fake-review [output]
  (fn [cmd _opts]
    (let [i (.indexOf ^java.util.List cmd "--output-last-message")]
      (when (>= i 0) (spit (nth cmd (inc i)) output)))
    (delay {:exit 0 :out "" :err ""})))

(defn with-e2e [ticket f]
  (let [dir (fs/create-temp-dir)
        vault-dir (fs/path dir "vault")
        runs (fs/path dir "root" "runs" "BOXP-1")
        prev (fs/path runs r-prev)]
    (fs/create-dirs (fs/path vault-dir "Tickets"))
    (spit (str (fs/path vault-dir "Tickets" "BOXP-1.md")) ticket)
    (fs/create-dirs prev)
    (spit (str (fs/path prev "codex-review-boxp__arch-100.md"))
          (str "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P0 | " e2e-file ":17 | [new:missed] 入口が止まる\n"))
    (spit (str (fs/path prev "summary.edn")) (pr-str {:review-gate {:ok? false :gate :codex-review :url e2e-pr :head e2e-head}}))
    (try
      (with-redefs [root (fn [] (str (fs/path dir "root"))) vault (fn [] (str vault-dir)) log! (fn [& _] nil)
                    review-context-pr-info (fn [_] {:title "t" :state "OPEN" :headRefOid e2e-head :files []})
                    run-string! (fn [& _] "diff --git a/x b/x\n+x\n")
                    record-codex-review-usage! (fn [& _] nil)]
        (f {:run (fs/create-dirs (fs/path runs r-now))}))
      (finally (fs/delete-tree dir)))))

(def e2e-approved
  (add-condition base-ticket "承認" (str "所見受容: boxp/arch#100@5512537 " e2e-file " " r-prev) "hermes-agent" :reply-id "r1"))

(defn e2e-output [tag]
  (str "CODEX_REVIEW_RESULT: issues\n"
       "CODEX_REVIEW_FINDING: P0 | " e2e-file ":17 | " tag " 入口が止まる\n"
       "CODEX_REVIEW_PRIOR: H1 | unresolved | 残る\n"))

(deftest e2e-accepted-review-passes
  (with-e2e e2e-approved
    (fn [{:keys [run]}]
      (with-redefs [p/process (fake-review (e2e-output "[prior:H1]"))]
        (let [r (run-codex-review! (str run) e2e-pr {:ticket-id "BOXP-1" :pr-urls [e2e-pr] :head e2e-head :base e2e-base})]
          (is (:ok? r))
          (is (= [["codex-review" "pass"]] (:gate-results r)))
          (is (= {:count 1 :ids ["CD-01"] :tokens [{:pr "boxp/arch#100" :head "5512537" :file e2e-file :run r-prev}]}
                 (select-keys (:owner-accepted r) [:count :ids :tokens])))
          (is (= :findings (get-in r [:owner-acceptance-fallback :failure-kind])))
          (is (fs/exists? (get-in r [:owner-accepted :path])))
          (is (str/includes? (slurp (get-in r [:owner-accepted :path])) "accepted by CD-01"))
          (is (some #(str/includes? % "本人受容の P0/P1 1 件") (:pass-notes r))))))))

(deftest e2e-new-finding-stops
  (with-e2e e2e-approved
    (fn [{:keys [run]}]
      (with-redefs [p/process (fake-review (str "CODEX_REVIEW_RESULT: issues\n"
                                                     "CODEX_REVIEW_FINDING: P0 | " e2e-file ":40 | [new:regression] 別の経路で入口が止まる\n"
                                                     "CODEX_REVIEW_PRIOR: H1 | resolved | 直った\n"))]
        (let [r (run-codex-review! (str run) e2e-pr {:ticket-id "BOXP-1" :pr-urls [e2e-pr] :head e2e-head :base e2e-base})]
          (is (not (:ok? r)))
          (is (= :findings (:failure-kind r)))
          (is (nil? (:owner-accepted r))))))))

(deftest e2e-without-approval-stops
  (with-e2e base-ticket
    (fn [{:keys [run]}]
      (with-redefs [p/process (fake-review (e2e-output "[prior:H1]"))]
        (let [r (run-codex-review! (str run) e2e-pr {:ticket-id "BOXP-1" :pr-urls [e2e-pr] :head e2e-head :base e2e-base})]
          (is (not (:ok? r)))
          (is (= :findings (:failure-kind r))))))))

(deftest e2e-gate-keeps-other-gates
  (testing "the gate result carries the acceptance by PR"
    (with-redefs [wait-for-pr-state! (fn [url] {:ok? true :url url :gate-results [] :head e2e-head})
                  run-codex-review! (fn [_ url & _] {:ok? true :gate-results [["codex-review" "pass"]] :reviewed-head e2e-head
                                                     :owner-accepted {:count 1 :ids ["CD-01"] :path "/x"}})]
      (let [g (review-gate! "/tmp/x" (str "done " e2e-pr) "BOXP-1")]
        (is (:ok? g))
        (is (= {e2e-pr {:count 1 :ids ["CD-01"] :path "/x"}} (:owner-accepted g))))))
  (testing "a failing CI state still stops before the review"
    (let [called (atom false)]
      (with-redefs [wait-for-pr-state! (fn [url] {:ok? false :gate :ci :url url :gate-results [["ci" "fail"]] :message "ci failed"})
                    run-codex-review! (fn [& _] (reset! called true) {:ok? true})]
        (let [g (review-gate! "/tmp/x" (str "done " e2e-pr) "BOXP-1")]
          (is (not (:ok? g)))
          (is (false? @called))))))
  (testing "an accepted review of another head than CI's does not pass"
    (with-redefs [wait-for-pr-state! (fn [url] {:ok? true :url url :gate-results [] :head e2e-head})
                  run-codex-review! (fn [_ url & _] {:ok? true :gate-results [["codex-review" "pass"]]
                                                     :reviewed-head "64b933e000000000000000000000000000000000"
                                                     :owner-accepted {:count 1 :ids ["CD-01"] :path "/x"}})]
      (let [g (review-gate! "/tmp/x" (str "done " e2e-pr) "BOXP-1")]
        (is (not (:ok? g)))
        (is (= :head-changed (:failure-kind g)))))))


;; ---------------------------------------------------------------------------
;; codex review of arch#16160 (P0 x3)

(deftest token-needs-the-review-run
  (testing "a token without a run id is not a token"
    (is (empty? (owner-accepted-findings-basis
                 (add-condition base-ticket "承認" (str "所見受容: boxp/example#16136@5512537 " file) "hermes-agent" :reply-id "r1"))))))

(deftest later-finding-at-same-head-is-not-accepted
  ;; The Owner read run2. run4 (same head, later) reported a new P0 in the same file as
  ;; H5; a re-review tags it [prior:H5]. It was never shown to the Owner.
  (let [hist (update history :runs conj {:label "R4" :run-id run4 :head "5512537"
                                         :items [{:id "H5" :severity "P0" :location (str file ":40") :description "later"}]})]
    (testing "tagged only with the later run's Hn -> stops"
      (is (nil? (judge approved [(finding "P0" (str file ":40") "[prior:H5] later")] :hist hist))))
    (testing "tagged with an Hn of an earlier run at the same head that the Owner did not name -> stops"
      (is (nil? (judge approved [(finding "P0" (str file ":9") "[prior:H1] old")] :hist hist))))
    (testing "the accepted finding reported again in run4 and tagged with both -> passes"
      (is (some? (judge approved [(finding "P0" (str file ":17") "[prior:H2] [prior:H5] same")] :hist hist))))))

(deftest exact-path-no-a-b-folding
  (let [hist {:runs [{:label "R1" :run-id run2 :head "5512537"
                      :items [{:id "H1" :severity "P0" :location "a/example.tf:17" :description "x"}
                              {:id "H2" :severity "P0" :location "example.tf:17" :description "y"}]}] :gaps []}
        t (add-condition base-ticket "承認" (str "所見受容: boxp/example#16136@5512537 example.tf " run2) "hermes-agent" :reply-id "r1")]
    (is (= "a/example.tf" (owner-acceptance-file "a/example.tf:17")))
    (is (= "example.tf" (owner-acceptance-file "./example.tf:17")))
    (testing "the root file named by the Owner -> passes"
      (is (some? (judge t [(finding "P0" "example.tf:17" "[prior:H2] y")] :hist hist))))
    (testing "a/example.tf is another file -> stops"
      (is (nil? (judge t [(finding "P0" "a/example.tf:17" "[prior:H1] x")] :hist hist))))
    (testing "b/example.tf reported against the root file's Hn -> stops"
      (is (nil? (judge t [(finding "P0" "b/example.tf:17" "[prior:H2] y")] :hist hist))))))

(def accepted-gate
  {:ok? true :pr-urls [pr-url] :checked-pr-urls [pr-url] :checked-pr-heads {pr-url head}
   :gate-results [["codex-review" "pass"]]
   :owner-accepted {pr-url {:count 1 :ids ["CD-01"] :path "/x"
                            :tokens [{:pr "boxp/example#16136" :head "5512537" :file file :run run2}]}}
   :owner-acceptance-fallbacks {pr-url {:ok? false :gate :codex-review :failure-kind :findings :url pr-url
                                        :retryable? true :fingerprint-key "k" :message "blocked"}}})

(defn recheck-with [ticket]
  (let [dir (fs/create-temp-dir)]
    (try
      (fs/create-dirs (fs/path dir "Tickets"))
      (spit (str (fs/path dir "Tickets" "BOXP-1.md")) ticket)
      (with-redefs [vault (fn [] (str dir)) log! (fn [& _] nil)]
        (recheck-owner-acceptance "BOXP-1" accepted-gate))
      (finally (fs/delete-tree dir)))))

(deftest withdrawal-before-commit-wins
  (testing "still in force -> pass, fallbacks dropped"
    (let [g (recheck-with approved)]
      (is (:ok? g))
      (is (not (contains? g :owner-acceptance-fallbacks)))))
  (testing "withdrawn (cancelled) -> the blocking failure"
    (let [g (recheck-with ((todos 'conditions-cancel) approved {:source "hermes-agent" :reason "撤回"} "CD-01"))]
      (is (not (:ok? g)))
      (is (= :findings (:failure-kind g)))
      (is (:retryable? g))
      (is (= [] (:checked-pr-urls g)))
      (is (nil? (:owner-accepted g)))
      (is (= head (:head g)))
      (is (not (contains? g :owner-acceptance-fallbacks)))))
  (testing "rewritten by hand -> the blocking failure"
    (is (not (:ok? (recheck-with (str/replace approved "@5512537" "@64b933e"))))))
  (testing "ticket gone -> the blocking failure (fail-closed)"
    (let [dir (fs/create-temp-dir)]
      (try (with-redefs [vault (fn [] (str dir)) log! (fn [& _] nil)]
             (is (not (:ok? (recheck-owner-acceptance "BOXP-1" accepted-gate)))))
           (finally (fs/delete-tree dir)))))
  (testing "a failed gate stays as it is"
    (is (= {:ok? false :gate :ci} (recheck-owner-acceptance "BOXP-1" {:ok? false :gate :ci :owner-acceptance-fallbacks {}})))))

(let [{:keys [fail error]} (run-tests 'user)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
