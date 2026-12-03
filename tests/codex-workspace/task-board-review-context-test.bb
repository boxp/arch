#!/usr/bin/env bb
;; BOXP-837: the PR gate codex review receives the ticket's premises and the
;; Obsidian notes the ticket refers to, limited to what the case needs.
;; Expected values come from Projects/task-board-review-context/spec.md (Obsidian
;; vault), not from the implementation. All data below is synthetic and harmless.
(require '[clojure.test :refer [deftest is testing run-tests]] '[clojure.string :as str]
         '[babashka.fs :as fs] '[babashka.process :as p])
(System/setProperty "babashka.file" "/tmp/load-runner.bb")
(load-file "docker/codex-workspace/task-board/task_board_runner.bb")

(def arch-pr "https://github.com/boxp/arch/pull/15920")
(def dot-pr "https://github.com/boxp/dotfiles/pull/96")
(def fake-secret "ghp_SYNTHETICabcdefghijklmnop1234")

(def ticket-text
  (str "---\nid: BOXP-1\nstatus: in-progress\n---\n\n"
       "# BOXP-1: 担当引き継ぎを実装する\n\n"
       "## Summary\n\nProjects/flow/spec.md の次期仕様に従い runner と helper を実装する。BOXP-2 の判断に従う。\n\n"
       "## Acceptance Criteria\n\n- [ ] 新担当だけが旧run終了後に一度だけ着手する\n\n"
       "## Conditions\n\n- CD-01【承認】dotfiles#96 を helper に反映してから arch#15920 を配備する。マージ・配備は未承認。\n"
       "  - 由来: owner\n- CD-02【制約】設定 token=" fake-secret " は使わない\n\n"
       "## Context\n\n- 関連ノート: [[Projects/flow/notes|メモ]] [[健康記録/2026-11]] [[Projects/x/api-token]] [[Projects/missing/spec]]\n"
       "- [[Projects/link-out]]\n\n"
       "## Plan\n\n- [ ] 実装\n\n"
       "## Notes\n\n"
       (str/join "" (map #(str "- 2026-11-29: old note " % "\n") (range 1 21)))
       "- 2026-11-29: latest decision: helper 先行反映\n"))

(def other-ticket-text
  (str "---\nid: BOXP-2\n---\n\n# BOXP-2: 停滞レビュー\n\n## Summary\n\n推奨は C。\n\n"
       "## Acceptance Criteria\n\n- [ ] 報告\n\n## Notes\n\n- 2026-11-29: NOTES-OF-OTHER-TICKET-MUST-NOT-COPY\n"))

(defn with-env [f]
  (let [dir (fs/create-temp-dir)
        vault-dir (fs/path dir "vault")
        run-dir (fs/path dir "run")
        outside (fs/path dir "outside.md")]
    (doseq [d ["Tickets" "Projects/flow" "Projects/x" "健康記録"]] (fs/create-dirs (fs/path vault-dir d)))
    (fs/create-dirs run-dir)
    (spit (str (fs/path vault-dir "Tickets" "BOXP-1.md")) ticket-text)
    (spit (str (fs/path vault-dir "Tickets" "BOXP-2.md")) other-ticket-text)
    (spit (str (fs/path vault-dir "Projects/flow/spec.md")) (str "# spec\n\n規則: 配備順は helper が先。password: " "hunter2SYNTH" "\n"))
    (spit (str (fs/path vault-dir "Projects/flow/notes.md")) "# notes\n\n[[Projects/flow/deeper]]\n")
    (spit (str (fs/path vault-dir "Projects/flow/deeper.md")) "DEEPER-MUST-NOT-COPY\n")
    (spit (str (fs/path vault-dir "Projects/x/api-token.md")) "SENSITIVE-MUST-NOT-COPY\n")
    (spit (str (fs/path vault-dir "健康記録/2026-11.md")) "PRIVATE-HEALTH-MUST-NOT-COPY\n")
    (spit (str outside) "OUTSIDE-MUST-NOT-COPY\n")
    (fs/create-sym-link (fs/path vault-dir "Projects" "link-out.md") outside)
    (try
      (with-redefs [root (fn [] (str (fs/path dir "root"))) vault (fn [] (str vault-dir)) log! (fn [& _] nil)
                    review-context-pr-info (fn [url] {:title (str "title of " url) :state "OPEN"
                                                      :headRefOid "0e01838aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
                                                      :files [{:path "a/b.bb"}]})]
        (f {:vault vault-dir :run run-dir}))
      (finally (fs/delete-tree dir)))))

(defn all-text [dir]
  (str/join "\n" (for [p (fs/glob dir "**") :when (fs/regular-file? p)] (str p "\n" (slurp (str p))))))

(deftest bundle-contents
  (with-env
    (fn [{:keys [run]}]
      (let [ctx (build-review-context! (str run) "BOXP-1" arch-pr [arch-pr dot-pr])
            dir (:dir ctx)
            ticket (slurp (str (fs/path dir "ticket.md")))]
        (is (nil? (:error ctx)))
        (testing "rule 1: dir is inside the run directory"
          (is (str/starts-with? (str (fs/canonicalize dir)) (str (fs/canonicalize run)))))
        (testing "rule 1: ticket sections"
          (doseq [part ["BOXP-1: 担当引き継ぎを実装する" "Projects/flow/spec.md の次期仕様" "新担当だけが旧run終了後に一度だけ着手する"
                        "dotfiles#96 を helper に反映してから arch#15920 を配備する" "関連ノート" "- [ ] 実装"
                        "latest decision: helper 先行反映" "old note 10"]]
            (is (str/includes? ticket part) part))
          (testing "Notes keeps only the last 12 lines"
            (is (not (str/includes? ticket "old note 9\n")))
            (is (not (str/includes? ticket "old note 1\n")))))
        (testing "rule 3: secrets are redacted"
          (is (not (str/includes? (all-text dir) fake-secret)))
          (is (not (str/includes? (all-text dir) "hunter2SYNTH"))))
        (testing "rule 2: allowed references are copied"
          (is (fs/exists? (fs/path dir "refs" "Projects/flow/spec.md")))
          (is (fs/exists? (fs/path dir "refs" "Projects/flow/notes.md")))
          (is (fs/exists? (fs/path dir "refs" "Tickets/BOXP-2.md")))
          (is (= ["Projects/flow/spec.md" "Tickets/BOXP-2.md" "Projects/flow/notes.md"] (mapv :rel (:refs ctx)))))
        (testing "rule 2: referenced ticket without Notes, one hop only, nothing outside"
          (let [t (all-text dir)]
            (is (str/includes? (slurp (str (fs/path dir "refs" "Tickets/BOXP-2.md"))) "推奨は C"))
            (doseq [bad ["NOTES-OF-OTHER-TICKET-MUST-NOT-COPY" "DEEPER-MUST-NOT-COPY" "SENSITIVE-MUST-NOT-COPY"
                         "PRIVATE-HEALTH-MUST-NOT-COPY" "OUTSIDE-MUST-NOT-COPY"]]
              (is (not (str/includes? t bad)) bad))))
        (testing "rule 2: unavailable references with reasons"
          (let [u (into {} (map (juxt :ref :reason) (:unavailable ctx)))]
            (is (= "outside-allowed" (get u "健康記録/2026-11")))
            (is (= "sensitive-name" (get u "Projects/x/api-token")))
            (is (= "not-found" (get u "Projects/missing/spec")))
            (is (= "outside-allowed" (get u "Projects/link-out"))))
          (let [m (slurp (str (fs/path dir "manifest.md")))]
            (is (str/includes? m "未確認"))
            (is (str/includes? m "Projects/missing/spec"))
            (is (str/includes? m "not-found"))))
        (testing "rule 1: related PRs"
          (let [r (slurp (str (fs/path dir "related-prs.md")))]
            (is (str/includes? r arch-pr))
            (is (str/includes? r dot-pr))
            (is (str/includes? r (str "title of " dot-pr)))
            (is (str/includes? r "a/b.bb"))
            (is (re-find #"(?m)^.*15920.*審査中" r))))))))

(deftest sibling-directory-and-key-shaped-content
  (with-env
    (fn [{:keys [vault run]}]
      (fs/create-dirs (fs/path vault "Projects-private"))
      (spit (str (fs/path vault "Projects-private" "x.md")) "SIBLING-MUST-NOT-COPY\n")
      (fs/create-sym-link (fs/path vault "Projects" "link2.md") (fs/path vault "Projects-private" "x.md"))
      (spit (str (fs/path vault "Projects/flow/keys.md"))
            "# keys\n-----BEGIN OPENSSH PRIVATE KEY-----\nPEMBODYSYNTH\n-----END OPENSSH PRIVATE KEY-----\n")
      (spit (str (fs/path vault "Projects/flow/aws.md")) "id AKIAABCDEFGHIJKLMNOP here\n")
      (spit (str (fs/path vault "Projects/flow/pgp.md")) "-----BEGIN PGP PRIVATE KEY BLOCK-----\nPGPBODYSYNTH\n-----END PGP PRIVATE KEY BLOCK-----\n")
      (spit (str (fs/path vault "Tickets" "BOXP-1.md"))
            (str "---\nid: BOXP-1\n---\n\n# BOXP-1: t\n\n## Context\n\n[[Projects/link2]] [[Projects/flow/keys]] [[Projects/flow/aws]] [[Projects/flow/pgp]]\n-----BEGIN PGP PRIVATE KEY BLOCK-----\nTICKETPGPSYNTH\n-----END PGP PRIVATE KEY BLOCK-----\n"
                 "inline key AKIAQRSTUVWXYZABCDEF and\n-----BEGIN RSA PRIVATE KEY-----\nTICKETPEMSYNTH\n-----END RSA PRIVATE KEY-----\n"))
      (let [ctx (build-review-context! (str run) "BOXP-1" arch-pr [arch-pr])
            u (into {} (map (juxt :ref :reason) (:unavailable ctx)))
            t (all-text (:dir ctx))]
        (is (= "outside-allowed" (get u "Projects/link2")))
        (is (= "sensitive-content" (get u "Projects/flow/keys")))
        (is (= "sensitive-content" (get u "Projects/flow/aws")))
        (is (= "sensitive-content" (get u "Projects/flow/pgp")))
        (is (empty? (:refs ctx)))
        (doseq [bad ["SIBLING-MUST-NOT-COPY" "PEMBODYSYNTH" "AKIAABCDEFGHIJKLMNOP" "AKIAQRSTUVWXYZABCDEF" "TICKETPEMSYNTH" "PGPBODYSYNTH" "TICKETPGPSYNTH"]]
          (is (not (str/includes? t bad)) bad)
          (is (not (str/includes? (review-context-prompt ctx) bad)) bad))))))

(deftest slack-tokens-in-ticket-and-pr-titles
  (with-env
    (fn [{:keys [vault run]}]
      (spit (str (fs/path vault "Tickets" "BOXP-1.md"))
            "---\nid: BOXP-1\n---\n\n# BOXP-1: t\n\n## Summary\n\nbot xoxb-1111111111-SLACKSYNTHAAA uses\n\n## Notes\n\n- note xoxp-2222222222-SLACKSYNTHBBB\n")
      (with-redefs [review-context-pr-info (fn [_] {:title "fix xoxb-3333333333-SLACKSYNTHCCC" :state "OPEN"
                                                    :headRefOid "0e01838aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
                                                    :files [{:path "a/xoxa-4444444444-SLACKSYNTHDDD.md"}]})]
        (let [ctx (build-review-context! (str run) "BOXP-1" arch-pr [arch-pr dot-pr])
              t (str (all-text (:dir ctx)) (review-context-prompt ctx))]
          (doseq [bad ["SLACKSYNTHAAA" "SLACKSYNTHBBB" "SLACKSYNTHCCC" "SLACKSYNTHDDD"]]
            (is (not (str/includes? t bad)) bad)))))))

(deftest bare-ticket-wikilink
  (with-env
    (fn [{:keys [vault run]}]
      (spit (str (fs/path vault "Tickets" "BOXP-1.md"))
            "---\nid: BOXP-1\n---\n\n# BOXP-1: t\n\n## Context\n\n[[BOXP-2]] [[BOXP-2|again]]\n")
      (let [ctx (build-review-context! (str run) "BOXP-1" arch-pr [arch-pr])]
        (is (= ["Tickets/BOXP-2.md"] (mapv :rel (:refs ctx))))
        (is (empty? (:unavailable ctx)))))))

(deftest key-shaped-reference-names
  (with-env
    (fn [{:keys [vault run]}]
      (spit (str (fs/path vault "Projects" "ghp_REFNAMESYNTHabcdefghijkl.md")) "x\n")
      (spit (str (fs/path vault "Tickets" "BOXP-1.md"))
            "---\nid: BOXP-1\n---\n\n# BOXP-1: t\n\n## Context\n\n[[Projects/ghp_REFNAMESYNTHabcdefghijkl]] [[Projects/xoxb-1234567890-REFNAMESYNTH2]]\n")
      (let [ctx (build-review-context! (str run) "BOXP-1" arch-pr [arch-pr])
            t (str (all-text (:dir ctx)) (review-context-prompt ctx) (pr-str (:unavailable ctx)))]
        (is (empty? (:refs ctx)))
        (is (= ["sensitive-name" "sensitive-name"] (mapv :reason (:unavailable ctx))))
        (is (not (str/includes? t "REFNAMESYNTH")))))))

(deftest reference-limit
  (with-env
    (fn [{:keys [vault run]}]
      (doseq [i (range 15)] (spit (str (fs/path vault "Projects/flow" (str "n" i ".md"))) (str "n" i)))
      (spit (str (fs/path vault "Tickets" "BOXP-1.md"))
            (str "---\nid: BOXP-1\n---\n\n# BOXP-1: t\n\n## Context\n\n"
                 (str/join " " (map #(str "[[Projects/flow/n" % "]]") (range 15))) "\n"))
      (let [ctx (build-review-context! (str run) "BOXP-1" arch-pr [arch-pr])]
        (is (= 12 (count (:refs ctx))))
        (is (= #{"over-limit"} (set (map :reason (:unavailable ctx)))))
        (is (= 3 (count (:unavailable ctx))))))))

(deftest too-large-reference
  (with-env
    (fn [{:keys [vault run]}]
      (spit (str (fs/path vault "Projects/flow/big.md")) (apply str (repeat (* 257 1024) "x")))
      (spit (str (fs/path vault "Tickets" "BOXP-1.md")) "---\nid: BOXP-1\n---\n\n# BOXP-1: t\n\n## Context\n\n[[Projects/flow/big]]\n")
      (let [ctx (build-review-context! (str run) "BOXP-1" arch-pr [arch-pr])]
        (is (empty? (:refs ctx)))
        (is (= [{:ref "Projects/flow/big" :reason "too-large"}] (mapv #(select-keys % [:ref :reason]) (:unavailable ctx))))))))

(deftest missing-ticket
  (with-env
    (fn [{:keys [run]}]
      (is (= "ticket-not-found" (:error (build-review-context! (str run) "BOXP-404" arch-pr [arch-pr]))))
      (is (= "ticket-unknown" (:error (build-review-context! (str run) nil arch-pr [arch-pr])))))))

(deftest prompt-content
  (with-env
    (fn [{:keys [run]}]
      (let [ctx (build-review-context! (str run) "BOXP-1" arch-pr [arch-pr dot-pr])
            text (review-context-prompt ctx)]
        (doseq [part ["新担当だけが旧run終了後に一度だけ着手する" "dotfiles#96 を helper に反映してから arch#15920 を配備する"
                      arch-pr dot-pr "Projects/flow/spec.md" "Projects/missing/spec" "not-found"
                      "CODEX_REVIEW_UNVERIFIED:" "read-only"]]
          (is (str/includes? text part) part))
        (is (not (str/includes? text fake-secret)))
        (testing "rule 7: the vault location is never handed to the reviewer"
          (is (not (str/includes? text (str (vault))))))
        (testing "rule 4: context never lowers the stopping classes; the sentence follows the criteria version (BOXP-951)"
          (is (re-find #"(?i)does not (?:lower|relax|change) the severity" (review-context-prompt ctx "v1")))
          (is (re-find #"(?i)does not lower an S1-S4 defect: it stays P0" (review-context-prompt ctx "v3")))
          (is (re-find #"(?i)does not lower an S1-S4 defect: it stays P0" text)))))))

(deftest classify-unverified
  (testing "rule 5: unverified lines are part of the contract"
    (let [r (classify-codex-review "CODEX_REVIEW_RESULT: clean\nCODEX_REVIEW_UNVERIFIED: Projects/missing/spec.md | 受け入れ条件の詳細を確認できない\n")]
      (is (= :clean (:verdict r)))
      (is (= 1 (count (:unverified r))))
      (is (= "Projects/missing/spec.md" (:reference (first (:unverified r)))))))
  (testing "rule 5: P1 still blocks with unverified items"
    (let [r (classify-codex-review "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P1 | a.bb:1 | broken\nCODEX_REVIEW_UNVERIFIED: x | y\n")]
      (is (= :blocking (:verdict r)))))
  (testing "rule 5: malformed unverified line is not judged"
    (doseq [t ["CODEX_REVIEW_RESULT: clean\nCODEX_REVIEW_UNVERIFIED:  | 理由\n"
               "CODEX_REVIEW_RESULT: clean\nCODEX_REVIEW_UNVERIFIED: ref only\n"]]
      (let [r (classify-codex-review t)]
        (is (= :invalid (:verdict r)) t)
        (is (= :malformed-unverified (:reason r)) t))))
  (testing "regression: prose and old contract unchanged"
    (is (= :invalid (:verdict (classify-codex-review "CODEX_REVIEW_RESULT: clean\nlooks fine\n"))))
    (is (= :clean (:verdict (classify-codex-review "CODEX_REVIEW_RESULT: clean\n"))))
    (is (= :pass-low (:verdict (classify-codex-review "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P2 | a | b\n"))))))

(defn fake-review [captured output]
  (fn [cmd opts]
    (reset! captured {:cmd cmd :opts opts})
    (let [out-path (second (drop-while #(not= "--output-last-message" %) cmd))]
      (spit out-path output))
    (delay {:exit 0 :out "" :err ""})))

(deftest run-review-with-context
  (with-env
    (fn [{:keys [run]}]
      (let [captured (atom nil)]
        (with-redefs [run-string! (fn [& _] "diff --git a/x b/x\n")
                      p/process (fake-review captured "CODEX_REVIEW_RESULT: clean\nCODEX_REVIEW_UNVERIFIED: Projects/missing/spec | 確認できない\n")]
          (let [r (run-codex-review! (str run) arch-pr {:ticket-id "BOXP-1" :pr-urls [arch-pr dot-pr]})
                cmd (:cmd @captured)
                cd (second (drop-while #(not= "--cd" %) cmd))
                prompt (get-in @captured [:opts :in])]
            (is (:ok? r))
            (testing "rule 4: codex runs in the bundle with the context in the prompt"
              (is (some? cd))
              (is (fs/exists? (fs/path cd "ticket.md")))
              (is (str/starts-with? prompt "CODEX_REVIEW_GATE\n"))
              (is (str/includes? prompt "新担当だけが旧run終了後に一度だけ着手する"))
              (is (str/includes? prompt dot-pr)))
            (testing "rule 7: no sandbox change"
              (is (not-any? #{"--sandbox" "--dangerously-bypass-approvals-and-sandbox" "--add-dir"} cmd)))
            (testing "rule 5: unverified is reported and kept"
              (is (str/includes? (:message r) "未確認 1"))
              (is (some #(str/ends-with? (str %) "-unverified.md") (fs/list-dir run)))
              (is (= 1 (get-in r [:unverified :count]))))
            (testing "runner-detected unavailable references are reported"
              (is (re-find #"review context: .*4 .*unavailable" (:message r))))))))))

(deftest run-review-without-context
  (with-env
    (fn [{:keys [run]}]
      (let [captured (atom nil)]
        (with-redefs [run-string! (fn [& _] "diff --git a/x b/x\n")
                      p/process (fake-review captured "CODEX_REVIEW_RESULT: clean\n")]
          (testing "rule 6: missing ticket keeps the old review and says so"
            (let [r (run-codex-review! (str run) arch-pr {:ticket-id "BOXP-404" :pr-urls [arch-pr]})]
              (is (:ok? r))
              (is (str/includes? (:message r) "review context unavailable (ticket-not-found)"))
              (is (str/includes? (get-in @captured [:opts :in]) "diff --git a/x b/x"))))
          (testing "regression: two-argument call still works"
            (let [r (run-codex-review! (str run) arch-pr)]
              (is (:ok? r))
              (is (str/includes? (:message r) "review context unavailable (ticket-unknown)")))))))))

(deftest blocking-unchanged-with-context
  (with-env
    (fn [{:keys [run]}]
      (with-redefs [run-string! (fn [& _] "diff\n")
                    p/process (fake-review (atom nil) "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P1 | a.bb:1 | broken\n")]
        (let [r (run-codex-review! (str run) arch-pr {:ticket-id "BOXP-1" :pr-urls [arch-pr]})]
          (is (false? (:ok? r)))
          (is (= :findings (:failure-kind r))))))))

(deftest gate-passes-ticket
  (let [seen (atom [])]
    (with-redefs [wait-for-pr-state! (fn [url] {:ok? true :url url :gate-results [] :head (pr-head-oid url) :base "2222222222222222222222222222222222222222"})
                  pr-head-oid (fn [_] "1111111111111111111111111111111111111111")
                  run-codex-review! (fn [_ url & [opts]] (swap! seen conj [url opts]) {:ok? true :gate-results []})]
      (review-gate! "/tmp/x" (str "done " arch-pr " " dot-pr) "BOXP-1")
      (is (= [[arch-pr {:ticket-id "BOXP-1" :pr-urls [arch-pr dot-pr] :head "1111111111111111111111111111111111111111" :base "2222222222222222222222222222222222222222"}]
              [dot-pr {:ticket-id "BOXP-1" :pr-urls [arch-pr dot-pr] :head "1111111111111111111111111111111111111111" :base "2222222222222222222222222222222222222222"}]] @seen)))))

(deftest notes-tail-redacted-before-cut
  (testing "rule 3: a PEM block whose BEGIN line falls outside the last 12 Notes lines is still redacted"
    (let [body-lines (map #(str "MIIEvQIBADANBgkqhkiG9w0BAQEFAASCBKcwggSjAgEAAoIBAQ" % "SYNTHETICKEYBODY") (range 30))
          text (str "# BOXP-9: t\n\n## Summary\n\ns\n\n## Notes\n\n- 2026-11-30: pasted\n"
                    "-----BEGIN PRIVATE KEY-----\n" (str/join "\n" body-lines) "\n-----END PRIVATE KEY-----\n")
          md (review-context-ticket-md (review-context-ticket-parts text true))]
      (is (not (str/includes? md "SYNTHETICKEYBODY")) md)
      (is (str/includes? md "[REDACTED PRIVATE KEY]"))))
  (testing "rule 3: a section cut by the length bound still has no key body after the BEGIN line"
    (let [text (str "# BOXP-9: t\n\n## Summary\n\n" (apply str (repeat 5990 "a")) "\n"
                    "-----BEGIN PRIVATE KEY-----\nMIIEvQSYNTHETICKEYBODY2\n-----END PRIVATE KEY-----\n")
          md (review-context-ticket-md (review-context-ticket-parts text false))]
      (is (not (str/includes? md "SYNTHETICKEYBODY2"))))))

(deftest gate-pass-keeps-unverified
  (testing "rule 5: the final passing gate message and result keep the unverified count"
    (with-redefs [wait-for-pr-state! (fn [u] {:ok? true :gate-results [] :head (pr-head-oid u)})
                  pr-head-oid (fn [_] "1111111111111111111111111111111111111111")
                  run-codex-review! (fn [_ u & _] (if (= u dot-pr)
                                                {:ok? true :gate-results [["codex-review" "pass"]]
                                                 :unverified {:count 1 :path "/p/dot-unverified.md"}
                                                 :pass-notes ["未確認 1 件 (unverified, not verified by the review; /p/dot-unverified.md)"]
                                                 :message "clean 未確認 1 件"}
                                                {:ok? true :gate-results [["codex-review" "pass"]]}))]
      (let [g (review-gate! "/nonexistent" (str arch-pr " " dot-pr) "BOXP-1")]
        (is (:ok? g))
        (is (str/includes? (:message g) "PR gates passed."))
        (is (str/includes? (:message g) (str dot-pr ": 未確認 1 件")))
        (is (str/includes? (:message g) "/p/dot-unverified.md"))
        (is (not (str/includes? (:message g) (str arch-pr ": "))))
        (is (= 1 (get-in g [:unverified :count])))
        (is (= ["/p/dot-unverified.md"] (get-in g [:unverified :paths])))))))

(deftest gate-pass-keeps-context-unavailable
  (testing "rule 6: the final passing gate message and result keep the review-context-unavailable reason"
    (with-redefs [wait-for-pr-state! (fn [u] {:ok? true :gate-results [] :head (pr-head-oid u)})
                  pr-head-oid (fn [_] "1111111111111111111111111111111111111111")
                  run-codex-review! (fn [_ u & _] (if (= u arch-pr)
                                                {:ok? true :gate-results [["codex-review" "pass"]]
                                                 :review-context {:error "ticket-not-found"}
                                                 :pass-notes ["review context unavailable (ticket-not-found)"]
                                                 :message "clean review context unavailable (ticket-not-found)."}
                                                {:ok? true :gate-results [["codex-review" "pass"]]}))]
      (let [g (review-gate! "/nonexistent" (str arch-pr " " dot-pr) "BOXP-1")]
        (is (:ok? g))
        (is (str/includes? (:message g) "PR gates passed."))
        (is (str/includes? (:message g) (str arch-pr ": review context unavailable (ticket-not-found)")))
        (is (not (str/includes? (:message g) (str dot-pr ": "))))
        (is (= [{:pr-url arch-pr :reason "ticket-not-found"}] (:review-context-unavailable g))))))
  (testing "run-codex-review! exposes the context error as data"
    (with-env
      (fn [{:keys [run]}]
        (with-redefs [run-string! (fn [& _] "diff\n")
                      p/process (fake-review (atom nil) "CODEX_REVIEW_RESULT: clean\n")]
          (is (= {:error "ticket-not-found"}
                 (:review-context (run-codex-review! (str run) arch-pr {:ticket-id "BOXP-404" :pr-urls [arch-pr]})))))))))


(deftest secret-bearing-reference-names-class
  (testing "rule 3 (fail-closed): any reference name that redaction would change is refused and never output in clear"
    (with-env
      (fn [{:keys [vault run]}]
        (doseq [n ["authorization=SYNTHAUTH1" "token=SYNTHTOK2" "api_key=SYNTHKEY3" "db-password:SYNTHPW4"]]
          (spit (str (fs/path vault "Projects" (str n ".md"))) "BODY-MUST-NOT-COPY\n"))
        (spit (str (fs/path vault "Tickets" "BOXP-1.md"))
              (str "---\nid: BOXP-1\n---\n\n# BOXP-1: t\n\n## Context\n\n"
                   "[[Projects/authorization=SYNTHAUTH1]] [[Projects/token=SYNTHTOK2]] Projects/api_key=SYNTHKEY3.md [[Projects/db-password:SYNTHPW4]]\n"))
        (let [ctx (build-review-context! (str run) "BOXP-1" arch-pr [arch-pr])
              t (str (all-text (:dir ctx)) (review-context-prompt ctx) (pr-str ctx))]
          (is (empty? (:refs ctx)))
          (is (every? #(= "sensitive-name" %) (map :reason (:unavailable ctx))))
          (is (= 4 (count (:unavailable ctx))))
          (doseq [s ["SYNTHAUTH1" "SYNTHTOK2" "SYNTHKEY3" "SYNTHPW4" "BODY-MUST-NOT-COPY"]]
            (is (not (str/includes? t s)) s)))))))

(deftest bundle-and-prompt-are-redaction-fixed-points
  (testing "rule 3 (fail-closed): every file in the bundle and the prompt context is unchanged by redaction"
    (with-env
      (fn [{:keys [vault run]}]
        (with-redefs [review-context-pr-info (fn [_] {:title "fix token=SYNTHPRTOKEN" :state "OPEN"
                                                      :headRefOid "abc" :files [{:path "x/authorization=SYNTHFILE.md"}]})]
          (let [ctx (build-review-context! (str run) "BOXP-1" arch-pr [arch-pr dot-pr])
                files (for [p (fs/glob (:dir ctx) "**") :when (fs/regular-file? p)] (slurp (str p)))
                prompt (review-context-prompt ctx)]
            (is (seq files))
            (doseq [text (cons prompt files)]
              (is (= text (redact-secret-lines text))))
            (is (not (str/includes? (str/join files) "SYNTHPRTOKEN")))
            (is (not (str/includes? (str/join files) "SYNTHFILE")))))))))

(deftest gate-pass-carries-any-pass-note
  (testing "rule 6 (generic): the gate keeps every :pass-notes entry of a passing review without knowing its kind"
    (with-redefs [wait-for-pr-state! (fn [u] {:ok? true :gate-results [] :head (pr-head-oid u)})
                  pr-head-oid (fn [_] "1111111111111111111111111111111111111111")
                  run-codex-review! (fn [_ u & _] (if (= u dot-pr)
                                                {:ok? true :gate-results [["codex-review" "pass"]]
                                                 :pass-notes ["SOME-FUTURE-NOTE-KIND x"]}
                                                {:ok? true :gate-results [["codex-review" "pass"]]}))]
      (let [g (review-gate! "/nonexistent" (str arch-pr " " dot-pr) "BOXP-1")]
        (is (:ok? g))
        (is (str/includes? (:message g) (str dot-pr ": SOME-FUTURE-NOTE-KIND x")))
        (is (= [(str dot-pr ": SOME-FUTURE-NOTE-KIND x")] (:pass-notes g))))))
  (testing "run-codex-review! reports unverified points and a missing context as pass-notes"
    (with-env
      (fn [{:keys [run]}]
        (with-redefs [run-string! (fn [& _] "diff\n")
                      p/process (fake-review (atom nil) "CODEX_REVIEW_RESULT: clean\nCODEX_REVIEW_UNVERIFIED: Projects/x.md | not provided\n")]
          (let [r (run-codex-review! (str run) arch-pr {:ticket-id "BOXP-404" :pr-urls [arch-pr]})]
            (is (:ok? r))
            (is (= 2 (count (:pass-notes r))))
            (is (some #(str/includes? % "未確認 1 件") (:pass-notes r)))
            (is (some #(str/includes? % "review context unavailable (ticket-not-found)") (:pass-notes r)))))))))
(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
