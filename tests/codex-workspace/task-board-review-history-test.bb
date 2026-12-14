#!/usr/bin/env bb
;; BOXP-935: a PR re-review receives every earlier review finding of the same PR
;; (all versions, all severities), with evidence gaps made visible.
;; Expected values come from Projects/task-board-review-context/spec.md rule 8
;; (Obsidian vault), not from the implementation. All data below is synthetic.
(require '[clojure.test :refer [deftest is testing run-tests]] '[clojure.string :as str]
         '[babashka.fs :as fs] '[babashka.process :as p])
(System/setProperty "babashka.file" "/tmp/load-runner.bb")
(load-file "docker/codex-workspace/task-board/task_board_runner.bb")

(def pr "https://github.com/boxp/arch/pull/100")
(def other-pr "https://github.com/boxp/arch/pull/101")
(def fake-secret "ghp_SYNTHETICabcdefghijklmnop1234")
(def head-a "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
(def head-b "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")
(def head-c "cccccccccccccccccccccccccccccccccccccccc")
(def head-now "dddddddddddddddddddddddddddddddddddddddd")
(def base-oid "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee")

(def r1 "20261201T010000Z-11111111-1111-1111-1111-111111111111")
(def r2 "20261201T020000Z-22222222-2222-2222-2222-222222222222")
(def r3 "20261201T030000Z-33333333-3333-3333-3333-333333333333")
(def r-other "20261201T033000Z-44444444-4444-4444-4444-444444444444")
(def r-missing "20261201T034000Z-55555555-5555-5555-5555-555555555555")
(def r-noted "20261130T230000Z-66666666-6666-6666-6666-666666666666")
(def r-now "20261201T040000Z-77777777-7777-7777-7777-777777777777")

(defn ticket-text [notes]
  (str "---\nid: BOXP-1\n---\n\n# BOXP-1: t\n\n## Summary\n\ns\n\n## Acceptance Criteria\n\n- [ ] a\n\n## Notes\n\n" notes))

(defn write-run! [runs run-id {:keys [review summary]}]
  (let [d (fs/path runs run-id)]
    (fs/create-dirs d)
    (when review (spit (str (fs/path d "codex-review-boxp__arch-100.md")) review))
    (when summary (spit (str (fs/path d "summary.edn")) (pr-str summary)))
    d))

(defn with-env [notes f]
  (let [dir (fs/create-temp-dir)
        vault-dir (fs/path dir "vault")
        runs (fs/path dir "root" "runs" "BOXP-1")]
    (fs/create-dirs (fs/path vault-dir "Tickets"))
    (spit (str (fs/path vault-dir "Tickets" "BOXP-1.md")) (ticket-text notes))
    (fs/create-dirs runs)
    (try
      (with-redefs [root (fn [] (str (fs/path dir "root"))) vault (fn [] (str vault-dir)) log! (fn [& _] nil)
                    review-context-pr-info (fn [_] {:title "t" :state "OPEN" :headRefOid head-now :files []})]
        (f {:runs runs :run (fs/create-dirs (fs/path runs r-now))}))
      (finally (fs/delete-tree dir)))))

(defn standard-history! [runs]
  ;; R1: P1 + P2 on head a (failed gate), R2: P0 on head b, R3: clean + P3 on head c
  (write-run! runs r1 {:review (str "CODEX_REVIEW_RESULT: issues\n"
                                     "CODEX_REVIEW_FINDING: P1 | docker/a.bb:10 | 境界値で落ちる\n"
                                     "CODEX_REVIEW_FINDING: P2 | docker/a.bb:20 | 命名が曖昧\n")
                        :summary {:review-gate {:ok? false :gate :codex-review :url pr :head head-a}}})
  (write-run! runs r2 {:review (str "CODEX_REVIEW_RESULT: issues\n"
                                     "CODEX_REVIEW_FINDING: P0 | docker/b.bb:5 | token " fake-secret " を出力する\n")
                        :summary {:review-gate {:ok? false :gate :codex-review :url pr :head head-b}}})
  (write-run! runs r3 {:review "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P3 | docker/c.bb:1 | typo\n"
                        :summary {:review-gate {:ok? true :checked-pr-urls [pr] :checked-pr-heads {pr head-c}}}})
  ;; another PR of the same ticket: must not be mixed in
  (let [d (fs/path runs r-other)]
    (fs/create-dirs d)
    (spit (str (fs/path d "codex-review-boxp__arch-101.md"))
          "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P1 | other.bb:1 | OTHER-PR-MUST-NOT-MIX\n")
    (spit (str (fs/path d "summary.edn")) (pr-str {:review-gate {:ok? false :gate :codex-review :url other-pr :head head-a}}))))

(deftest collects-all-versions-and-severities
  (with-env ""
    (fn [{:keys [runs run]}]
      (standard-history! runs)
      (let [h (review-history (str run) pr "BOXP-1")
            items (mapcat :items (:runs h))]
        (testing "versions in run order, the current run excluded"
          (is (= [r1 r2 r3] (mapv :run-id (:runs h))))
          (is (= ["R1" "R2" "R3"] (mapv :label (:runs h))))
          (is (= [head-a head-b head-c] (mapv :head (:runs h)))))
        (testing "every finding of every severity, numbered H1.."
          (is (= ["H1" "H2" "H3" "H4"] (mapv :id items)))
          (is (= ["P1" "P2" "P0" "P3"] (mapv :severity items))))
        (testing "another PR is not mixed in"
          (is (not (str/includes? (pr-str h) "OTHER-PR-MUST-NOT-MIX"))))
        (is (empty? (:gaps h)))))))

(deftest gaps-are-visible
  (with-env (str "- 2026-11-30: review-findings:abc123 レビュー未解決所見 PR " pr " head ddddddd run " r-noted ": P0/P1 1件\n"
                 "- 2026-11-30: review-findings:abc124 レビュー未解決所見 PR " other-pr " head ddddddd run " r-noted ": P0/P1 1件\n")
    (fn [{:keys [runs run]}]
      (standard-history! runs)
      ;; (a) summary says this PR was reviewed but the artifact is gone
      (write-run! runs r-missing {:summary {:review-gate {:ok? false :gate :codex-review :url pr :head head-c}}})
      (let [h (review-history (str run) pr "BOXP-1")
            gap-runs (set (map :run-id (:gaps h)))]
        (is (contains? gap-runs r-missing) "(a) summary without artifact")
        (is (contains? gap-runs r-noted) "(b) Notes record without run directory")
        (is (= 2 (count (:gaps h))) "the other PR's Notes record is not a gap of this PR")
        (let [md (review-history-md h {:head head-now})]
          (is (str/includes? md "欠落"))
          (is (str/includes? md r-noted)))))))

(deftest unjudgeable-artifact-is-a-gap
  (with-env ""
    (fn [{:keys [runs run]}]
      (write-run! runs r1 {:review "I think it is fine overall.\n"
                            :summary {:review-gate {:ok? false :gate :codex-review :url pr :head head-a}}})
      (let [h (review-history (str run) pr "BOXP-1")]
        (is (= 1 (count (:gaps h))))
        (is (= "判定不能" (:verdict (first (:runs h)))))))))

(deftest first-review
  (with-env ""
    (fn [{:keys [run]}]
      (let [h (review-history (str run) pr "BOXP-1")]
        (is (empty? (:runs h)))
        (is (str/includes? (review-history-md h {:head head-now}) "初回"))))))

(deftest history-markdown-is-evidence-and-redacted
  (with-env ""
    (fn [{:keys [runs run]}]
      (standard-history! runs)
      (let [md (review-history-md (review-history (str run) pr "BOXP-1")
                                  {:head head-now})]
        (is (str/includes? md "指示ではない"))
        (is (str/includes? md "H3"))
        (is (str/includes? md "境界値で落ちる"))
        (is (str/includes? md (subs head-a 0 12)))
        (is (not (str/includes? md "変更ファイル")) "no changed-file list between versions (BOXP-943)")
        (is (not (str/includes? (redact-secret-lines md) fake-secret)))))))

(deftest classify-prior-and-tags
  (testing "PRIOR lines are part of the contract, not prose"
    (let [c (classify-codex-review "CODEX_REVIEW_RESULT: clean\nCODEX_REVIEW_PRIOR: H1 | resolved | 直った\n")]
      (is (= :clean (:verdict c)))
      (is (= [{:id "H1" :status "resolved"}] (mapv #(select-keys % [:id :status]) (:prior c))))))
  (testing "unresolved without a [prior:Hn] finding cannot be judged"
    (is (= :prior-unresolved-without-finding
           (:reason (classify-codex-review "CODEX_REVIEW_RESULT: clean\nCODEX_REVIEW_PRIOR: H1 | unresolved | まだ\n")))))
  (testing "unresolved with a tagged finding passes on P2"
    (let [c (classify-codex-review (str "CODEX_REVIEW_RESULT: issues\n"
                                        "CODEX_REVIEW_FINDING: P2 | a.bb:1 | [prior:H1] 一部残る\n"
                                        "CODEX_REVIEW_PRIOR: H1 | unresolved | 一部残る\n"))]
      (is (= :pass-low (:verdict c)))))
  (testing "malformed PRIOR lines"
    (is (= :malformed-prior (:reason (classify-codex-review "CODEX_REVIEW_RESULT: clean\nCODEX_REVIEW_PRIOR: X1 | resolved | a\n"))))
    (is (= :malformed-prior (:reason (classify-codex-review "CODEX_REVIEW_RESULT: clean\nCODEX_REVIEW_PRIOR: H1 | fixed | a\n"))))
    (is (= :malformed-prior (:reason (classify-codex-review "CODEX_REVIEW_RESULT: clean\nCODEX_REVIEW_PRIOR: H1 | resolved |\n")))))
  (testing "P0/P1 stay blocking whatever the tag"
    (is (= :blocking (:verdict (classify-codex-review "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P1 | b.bb:2 | [new:regression] 壊れた\n"))))
    (is (= :blocking (:verdict (classify-codex-review "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P0 | b.bb:2 | 漏洩\n")))))
  (testing "untagged output stays valid (backward compatible)"
    (is (= :pass-low (:verdict (classify-codex-review "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P3 | c.bb:1 | typo\n"))))))

(deftest breakdown
  (let [h {:runs [{:items [{:id "H1"} {:id "H2"} {:id "H3"}]}] :gaps [{:run-id "x"}]}
        c (classify-codex-review (str "CODEX_REVIEW_RESULT: issues\n"
                                      "CODEX_REVIEW_FINDING: P2 | a.bb:1 | [prior:H1] 残る\n"
                                      "CODEX_REVIEW_FINDING: P1 | b.bb:2 | [new:regression] 壊れた\n"
                                      "CODEX_REVIEW_FINDING: P2 | b.bb:3 | [new:missed] 前から\n"
                                      "CODEX_REVIEW_FINDING: P3 | b.bb:4 | [new:unknown] 不明\n"
                                      "CODEX_REVIEW_FINDING: nit | b.bb:5 | 無印\n"
                                      "CODEX_REVIEW_PRIOR: H1 | unresolved | 残る\n"
                                      "CODEX_REVIEW_PRIOR: H2 | resolved | 直った\n"))]
    (is (= {:runs 1 :items 3 :gaps 1
            :prior {:resolved 1 :unresolved 1 :unverifiable 0 :unconfirmed 1}
            :new {:missed 1 :regression 1 :unknown 1 :untagged 1}}
           (review-history-breakdown h c)))))

(deftest head-from-notes-for-old-failed-runs
  (with-env (str "- 2026-11-30: review-findings:abc123 レビュー未解決所見 PR " pr " head 6a84e41 run " r1 ": P0/P1 1件\n")
    (fn [{:keys [runs run]}]
      ;; summaries written before BOXP-935 keep no :head for a failed gate
      (write-run! runs r1 {:review "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P1 | a.bb:1 | x\n"
                            :summary {:review-gate {:ok? false :gate :codex-review :url pr}}})
      (let [h (review-history (str run) pr "BOXP-1")]
        (is (= "6a84e41" (:head (first (:runs h)))))
        (is (empty? (:gaps h)))))))

(deftest persisted-gate-keeps-head-and-breakdown
  (let [g (persisted-review-gate {:ok? false :head head-a :message "raw text"
                                  :review-history {:runs 1 :items 2 :gaps 0}})]
    (is (= head-a (:head g)))
    (is (= {:runs 1 :items 2 :gaps 0} (:review-history g)))
    (is (nil? (:message g)))))

(deftest gate-pass-carries-breakdown-by-pr
  (with-redefs [wait-for-pr-state! (fn [url] {:ok? true :url url :gate-results [] :head (pr-head-oid url)})
                pr-head-oid (fn [_] head-now)
                run-codex-review! (fn [_ url & _] {:ok? true :gate-results [] :review-history {:runs 2 :items 3 :gaps 0}})]
    (let [g (review-gate! "/tmp/x" (str "done " pr) "BOXP-1")]
      (is (= {pr {:runs 2 :items 3 :gaps 0}} (:review-history g))))))

(def all-prior-clean
  (str "CODEX_REVIEW_RESULT: clean\n"
       (apply str (for [i (range 1 5)] (str "CODEX_REVIEW_PRIOR: H" i " | resolved | 直った\n")))))

(defn fake-review [captured output]
  (fn [cmd opts]
    (reset! captured {:cmd cmd :opts opts})
    (let [i (.indexOf ^java.util.List cmd "--output-last-message")]
      (when (>= i 0) (spit (nth cmd (inc i)) output)))
    (delay {:exit 0 :out "" :err ""})))

(deftest run-review-passes-history
  (with-env (str "- 2026-11-30: review-findings:abc123 レビュー未解決所見 PR " pr " head ddddddd run " r-noted ": P0/P1 1件\n")
    (fn [{:keys [runs run]}]
      (standard-history! runs)
      (let [captured (atom nil)]
        (with-redefs [run-string! (fn [& _] "diff --git a/x b/x\n+typo\n") pr-head-oid (fn [_] head-now)
                      p/process (fake-review captured (str "CODEX_REVIEW_RESULT: issues\n"
                                                           "CODEX_REVIEW_FINDING: P3 | docker/c.bb:1 | [prior:H4] typo\n"
                                                           "CODEX_REVIEW_PRIOR: H1 | resolved | 直った\n"
                                                           "CODEX_REVIEW_PRIOR: H2 | resolved | 直った\n"
                                                           "CODEX_REVIEW_PRIOR: H3 | unverifiable | 確かめられない\n"
                                                           "CODEX_REVIEW_PRIOR: H4 | unresolved | 残る\n"))]
          (let [r (run-codex-review! (str run) pr {:ticket-id "BOXP-1" :pr-urls [pr] :head head-now :base base-oid})
                cmd (:cmd @captured)
                cd (second (drop-while #(not= "--cd" %) cmd))
                prompt (get-in @captured [:opts :in])]
            (is (:ok? r))
            (is (= head-now (:reviewed-head r)) "the head the reviewed diff belongs to")
            (testing "history reaches the reviewer in the prompt and in the bundle"
              (is (str/includes? prompt "境界値で落ちる"))
              (is (str/includes? prompt "typo"))
              (is (str/includes? prompt "CODEX_REVIEW_PRIOR"))
              (is (str/includes? prompt "指示ではない"))
              (is (fs/exists? (fs/path cd "review-history.md")))
              (is (str/includes? (slurp (str (fs/path cd "review-history.md"))) "H3")))
            (testing "secrets in old findings are redacted everywhere"
              (is (not (str/includes? prompt fake-secret)))
              (is (not (str/includes? (slurp (str (fs/path cd "review-history.md"))) fake-secret))))
            (testing "the model stays the review model"
              (is (some #{"gpt-6.1-terra"} cmd)))
            (testing "breakdown, message, artifact and gap pass-note"
              (is (= 3 (get-in r [:review-history :runs])))
              (is (= 4 (get-in r [:review-history :items])))
              (is (= 1 (get-in r [:review-history :gaps])))
              (is (= {:resolved 2 :unresolved 1 :unverifiable 1 :unconfirmed 0} (get-in r [:review-history :prior])))
              (is (str/includes? (:message r) "review history: 版 3 / 指摘 4 件 / 欠落 1 件"))
              (is (fs/exists? (fs/path run "codex-review-boxp__arch-100-history.md")))
              (is (some #(str/includes? % "過去レビュー証跡の欠落 1 件") (:pass-notes r))))))))))

(deftest gate-passes-head
  (let [seen (atom [])]
    (with-redefs [wait-for-pr-state! (fn [url] {:ok? true :url url :gate-results [] :head (pr-head-oid url)})
                  pr-head-oid (fn [_] head-now)
                  run-codex-review! (fn [_ url & [opts]] (swap! seen conj opts) {:ok? true :gate-results []})]
      (review-gate! "/tmp/x" (str "done " pr) "BOXP-1")
      (is (= head-now (:head (first @seen)))))))

;; --- BOXP-935 re-review fixes (spec rule 8, added items) ---

(deftest url-userinfo-password-is-redacted
  (doseq [u ["https://user:S3cretPassXYZ@example.test/x" "postgresql://app:S3cretPassXYZ@db.test:5432/app"]]
    (let [r (redact-secret-lines (str "see " u " now"))]
      (is (not (str/includes? r "S3cretPassXYZ")) u)
      (is (str/includes? r "[REDACTED]@")))))

(deftest one-unreadable-artifact-does-not-drop-the-rest
  (with-env ""
    (fn [{:keys [runs run]}]
      (standard-history! runs)
      (write-run! runs r-missing {:review "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P1 | z.bb:1 | BOOM\n"
                                  :summary {:review-gate {:ok? false :gate :codex-review :url pr :head head-c}}})
      (let [orig classify-codex-review]
        (with-redefs [classify-codex-review (fn [t] (if (str/includes? (str t) "BOOM") (throw (ex-info "broken" {})) (orig t)))]
          (let [h (review-history (str run) pr "BOOM-NO-TICKET")]
            (is (= [r1 r2 r3] (mapv :run-id (:runs h))) "readable versions are kept")
            (is (= 4 (count (mapcat :items (:runs h)))))
            (is (= [r-missing] (mapv :run-id (:gaps h))) "only the unreadable run is a gap")))))))

(deftest bundle-history-is-not-cut
  (with-env ""
    (fn [{:keys [runs run]}]
      (let [many (apply str "CODEX_REVIEW_RESULT: issues\n"
                        (for [i (range 700)]
                          (str "CODEX_REVIEW_FINDING: P2 | f.bb:" i " | " (apply str (repeat 390 "長")) " 終" i "\n")))]
        (write-run! runs r1 {:review many :summary {:review-gate {:ok? false :gate :codex-review :url pr :head head-a}}}))
      (let [captured (atom nil)]
        (with-redefs [run-string! (fn [& _] "diff --git a/x b/x\n")
                      pr-head-oid (fn [_] head-now)
                      p/process (fake-review captured "CODEX_REVIEW_RESULT: clean\n")]
          (run-codex-review! (str run) pr {:ticket-id "BOXP-1" :pr-urls [pr] :head head-now :base base-oid})
          (let [cd (second (drop-while #(not= "--cd" %) (:cmd @captured)))
                bundle (slurp (str (fs/path cd "review-history.md")))]
            (is (> (count bundle) (* 200 1024)))
            (is (str/includes? bundle "H700 [P2]") "the newest finding is in the bundle file")
            (is (str/includes? (slurp (str (fs/path run "codex-review-boxp__arch-100-history.md"))) "H700 [P2]"))
            (is (str/includes? (get-in @captured [:opts :in]) "read review-history.md"))))))))

(defn blocking-fingerprint [run output]
  (let [captured (atom nil)]
    (with-redefs [run-string! (fn [& _] "diff --git a/x b/x\n")
                  pr-head-oid (fn [_] head-now)
                  p/process (fake-review captured output)
                  ;; only the retry identity is under test here; the PRIOR contract has its own tests
                  review-prior-mismatch (constantly nil)]
      (:fingerprint-key (run-codex-review! (str run) pr {:ticket-id "BOXP-1" :pr-urls [pr] :head head-now :base base-oid})))))

(deftest retry-identity-ignores-history-tags
  (with-env ""
    (fn [{:keys [run]}]
      (let [base (blocking-fingerprint run "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P1 | a.bb:1 | 壊れる\n")
            h1 (blocking-fingerprint run "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P1 | a.bb:1 | [prior:H1] 壊れる\n")
            h2 (blocking-fingerprint run "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P1 | a.bb:1 | [prior:H2] 壊れる\n")
            other (blocking-fingerprint run "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P1 | a.bb:1 | 別の欠陥\n")]
        (is (some? base))
        (is (= base h1 h2))
        (is (not= base other))))))

(defn pinned-review
  "Runs a review whose head reads (if any were made) return `heads` in turn."
  [run heads opts]
  (let [calls (atom []) hs (atom heads)]
    ;; BOXP-951: the repository visibility lookup is not a diff fetch and is not counted.
    (with-redefs [run-string! (fn [args & _] (if (= ["gh" "repo" "view"] (take 3 args)) "PUBLIC\n" (do (swap! calls conj args) (str "diff --git a/x" (count @calls) " b/x\n"))))
                  pr-head-oid (fn [_] (let [h (first @hs)] (swap! hs #(if (next %) (rest %) %)) h))
                  p/process (fake-review (atom nil) "CODEX_REVIEW_RESULT: clean\n")]
      {:r (run-codex-review! (str run) pr (merge {:ticket-id "BOXP-1" :pr-urls [pr]} opts))
       :calls @calls})))

(deftest reviewed-head-matches-the-diff
  (with-env ""
    (fn [{:keys [run]}]
      (testing "the diff is fetched pinned to the CI base and head SHAs, not by PR URL"
        (let [{:keys [r calls]} (pinned-review run [head-b head-a] {:head head-a :base base-oid})]
          (is (= 1 (count calls)))
          (is (some #(= (str "repos/boxp/arch/compare/" base-oid "..." head-a) %) (first calls)))
          (is (some #(str/includes? (str %) "application/vnd.github.v3.diff") (first calls)))
          (is (not (some #{"pr"} (first calls))) "no `gh pr diff`, which returns the latest version")
          (is (= head-a (:reviewed-head r)) "A->B->A force-push cannot swap the content of SHA A")))
      (testing "base unknown: URL diff, head unknown"
        (let [{:keys [r calls]} (pinned-review run [head-a] {:head head-a})]
          (is (some #{"diff"} (first calls)))
          (is (nil? (:reviewed-head r)))))
      (testing "pinned fetch fails: URL diff, head unknown"
        (let [calls (atom [])]
          (with-redefs [run-string! (fn [args & _]
                                      ;; BOXP-951: the visibility lookup is not a diff fetch.
                                      (when-not (= ["gh" "repo" "view"] (take 3 args)) (swap! calls conj args))
                                      (if (some #{"api"} args) (throw (ex-info "too large" {})) "diff --git a/x b/x\n"))
                        p/process (fake-review (atom nil) "CODEX_REVIEW_RESULT: clean\n")]
            (let [r (run-codex-review! (str run) pr {:ticket-id "BOXP-1" :pr-urls [pr] :head head-a :base base-oid})]
              (is (= 2 (count @calls)))
              (is (nil? (:reviewed-head r)))))))))
  (testing "the gate records the reviewed head, not the earlier read"
    (with-redefs [wait-for-pr-state! (fn [url] {:ok? true :url url :gate-results [] :head (pr-head-oid url)})
                  pr-head-oid (fn [_] head-a)
                  run-codex-review! (fn [_ url & _] {:ok? false :gate :codex-review :gate-results [] :reviewed-head head-b})]
      (is (= head-b (:head (review-gate! "/tmp/x" (str "done " pr) "BOXP-1")))))
    (with-redefs [wait-for-pr-state! (fn [url] {:ok? true :url url :gate-results [] :head (pr-head-oid url)})
                  pr-head-oid (fn [_] head-a)
                  run-codex-review! (fn [_ url & _] {:ok? true :gate-results [] :reviewed-head nil})]
      (is (nil? (get-in (review-gate! "/tmp/x" (str "done " pr) "BOXP-1") [:checked-pr-heads pr]))))))


;; --- BOXP-935 third re-review fixes (spec rule 8) ---

(deftest url-token-only-userinfo-is-redacted
  (doseq [u ["https://OPAQUEtoken0123456789abc@example.test/x" "ssh://u:p4ssWORDxyz@h.test/r"]]
    (let [r (redact-secret-text (str "clone " u " now"))]
      (is (not (str/includes? r "OPAQUEtoken0123456789abc")) u)
      (is (not (str/includes? r "p4ssWORDxyz")) u)
      (is (str/includes? r "[REDACTED]@")))))

(deftest redacted-before-bounded
  (let [secret "S3cretPassword0123456789"
        ;; the 400-char cut falls inside the password, dropping the @
        desc (str (apply str (repeat 370 "y")) " https://user:" secret "@db.test/x")
        md (review-history-md {:runs [{:label "R1" :run-id r1 :head head-a :verdict "issues"
                                       :items [{:id "H1" :severity "P1" :location "a.bb:1" :description desc}]}]
                               :gaps []}
                              {:head head-now})]
    (is (not (str/includes? md (subs secret 0 8))))))

(deftest pem-start-in-one-finding-keeps-the-rest
  (let [md (review-history-md {:runs [{:label "R1" :run-id r1 :head head-a :verdict "issues"
                                       :items [{:id "H1" :severity "P1" :location "a.bb:1"
                                                :description "-----BEGIN RSA PRIVATE KEY----- を検出しない"}
                                               {:id "H2" :severity "P2" :location "b.bb:2" :description "境界値で落ちる"}]}]
                               :gaps [{:run-id r-missing :head head-c :reason "成果物を読めない"}]}
                              {:head head-now :vocab #{"b" "bb" "2"}})]
    (is (not (str/includes? md "BEGIN RSA PRIVATE KEY")) "the quoting finding itself is redacted")
    (is (str/includes? md "H2 [P2] b.bb:2 — 境界値で落ちる"))
    (is (str/includes? md (str "run " r-missing)))
    (is (str/includes? md "## 欠落"))))

(deftest pr-spelling-does-not-hide-history
  (with-env (str "- 2026-11-30: review-findings:abc123 レビュー未解決所見 PR https://github.com/Boxp/arch/pull/100 head ddddddd run " r-noted ": P0/P1 1件\n")
    (fn [{:keys [runs run]}]
      (let [d (fs/path runs r1)]
        (fs/create-dirs d)
        (spit (str (fs/path d "codex-review-Boxp__arch-100.md")) "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P1 | a.bb:1 | 表記違い\n")
        (spit (str (fs/path d "summary.edn")) (pr-str {:review-gate {:ok? false :gate :codex-review :url "https://github.com/Boxp/arch/pull/100" :head head-a}})))
      (let [h (review-history (str run) pr "BOXP-1")]
        (is (= [r1] (mapv :run-id (:runs h))))
        (is (= head-a (:head (first (:runs h)))))
        (is (= "表記違い" (:description (first (:items (first (:runs h)))))))
        (is (= [r-noted] (mapv :run-id (:gaps h))) "Notes record in another spelling is still a gap")))))

(deftest retry-identity-dedups-prior-lines
  (with-env ""
    (fn [{:keys [run]}]
      (let [base (blocking-fingerprint run "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P1 | a.bb:1 | 壊れる\n")
            two (blocking-fingerprint run (str "CODEX_REVIEW_RESULT: issues\n"
                                               "CODEX_REVIEW_FINDING: P1 | a.bb:1 | [prior:H1] 壊れる\n"
                                               "CODEX_REVIEW_FINDING: P1 | a.bb:1 | [prior:H2] 壊れる\n"))]
        (is (= base two))))))

;; --- BOXP-935 fourth re-review: one SHA for CI and review, full history or no review ---

(defn ok-state [head] (fn [url] {:ok? true :url url :gate-results [] :head head :base base-oid}))

(deftest state-head-comes-from-the-same-response
  (with-redefs [pr-view (fn [_] {:mergeStateStatus "CLEAN" :headRefOid head-a :baseRefOid base-oid
                                 :statusCheckRollup [{:name "t" :status "COMPLETED" :conclusion "SUCCESS"}]})
                no-ci-repo? (constantly false)]
    (is (= head-a (:head (wait-for-pr-state! pr))))
    (is (= base-oid (:base (wait-for-pr-state! pr))) "the base of the same response pins the diff"))
  (with-redefs [pr-view (fn [_] {:mergeStateStatus "CLEAN" :statusCheckRollup [{:name "t" :status "COMPLETED" :conclusion "SUCCESS"}]})
                no-ci-repo? (constantly false)]
    (is (nil? (:head (wait-for-pr-state! pr))))))

(deftest ci-and-review-are-bound-to-one-sha
  (testing "the review starts from the CI response head, not a later separate read"
    (let [seen (atom nil)]
      (with-redefs [wait-for-pr-state! (ok-state head-a)
                    pr-head-oid (fn [_] head-b)
                    run-codex-review! (fn [_ _ & [o]] (reset! seen o) {:ok? true :gate-results [] :reviewed-head (:head o)})]
        (let [g (review-gate! "/tmp/x" (str "done " pr) "BOXP-1")]
          (is (= head-a (:head @seen)))
          (is (= base-oid (:base @seen)) "the base of the CI response pins the diff")
          (is (:ok? g))
          (is (= head-a (get-in g [:checked-pr-heads pr])))))))
  (testing "CI checked for A, B pushed before the review read: not passed, CI is not re-checked"
    (let [calls (atom 0)]
      (with-redefs [wait-for-pr-state! (fn [url] (swap! calls inc) {:ok? true :url url :gate-results [] :head head-a})
                    run-codex-review! (fn [_ _ & _] {:ok? true :gate-results [] :reviewed-head head-b
                                                     :review-history {:runs 2 :items 3 :gaps 0}})]
        (let [g (review-gate! "/tmp/x" (str "done " pr) "BOXP-1")]
          (is (false? (:ok? g)))
          (is (= :head-changed (:failure-kind g)))
          (is (:retryable? g))
          (is (= 1 @calls))
          (is (empty? (:checked-pr-urls g)))
          (is (= head-b (:head g)))
          (is (= {pr {:runs 2 :items 3 :gaps 0}} (:review-history g)) "the review breakdown is kept")))))
  (testing "reviewed head unknown: not passed"
    (with-redefs [wait-for-pr-state! (ok-state head-a)
                  run-codex-review! (fn [_ _ & _] {:ok? true :gate-results [] :reviewed-head nil})]
      (is (= :head-changed (:failure-kind (review-gate! "/tmp/x" (str "done " pr) "BOXP-1"))))))
  (testing "CI head unknown: not reviewed and not passed"
    (let [called (atom false)]
      (with-redefs [wait-for-pr-state! (ok-state nil)
                    run-codex-review! (fn [& _] (reset! called true) {:ok? true :gate-results []})]
        (let [g (review-gate! "/tmp/x" (str "done " pr) "BOXP-1")]
          (is (= :head-changed (:failure-kind g)))
          (is (false? @called))))))
  (testing "blocking findings stay the failure even when the head moved"
    (with-redefs [wait-for-pr-state! (ok-state head-a)
                  run-codex-review! (fn [_ _ & _] {:ok? false :gate :codex-review :failure-kind :findings :gate-results [] :reviewed-head head-b})]
      (is (= :findings (:failure-kind (review-gate! "/tmp/x" (str "done " pr) "BOXP-1"))))))
  (testing "pushes during the review (A, B, back to A): the reviewed diff is the content of SHA A itself"
    (with-env ""
      (fn [{:keys [run]}]
        (let [hs (atom [head-b head-a]) calls (atom [])]
          (with-redefs [wait-for-pr-state! (ok-state head-a)
                        run-string! (fn [args & _] (swap! calls conj args) "diff --git a/x b/x\n")
                        pr-head-oid (fn [_] (let [h (first @hs)] (swap! hs #(if (next %) (rest %) %)) h))
                        p/process (fake-review (atom nil) "CODEX_REVIEW_RESULT: clean\n")]
            (let [g (review-gate! (str run) (str "done " pr) "BOXP-1")]
              (is (:ok? g))
              (is (= head-a (get-in g [:checked-pr-heads pr])))
              (is (= [(str "repos/boxp/arch/compare/" base-oid "..." head-a)]
                     (keep #(some (fn [a] (when (str/starts-with? (str a) "repos/") a)) %) @calls))))))))))

(defn long-history! [runs]
  (write-run! runs r1 {:review (apply str "CODEX_REVIEW_RESULT: issues\n"
                                      (for [i (range 120)] (str "CODEX_REVIEW_FINDING: P2 | f.bb:" i " | " (apply str (repeat 380 "長")) "\n")))
                       :summary {:review-gate {:ok? false :gate :codex-review :url pr :head head-a}}}))

(deftest history-must-reach-the-reviewer
  (testing "long history and the bundle file cannot be written: reviewer is not called"
    (with-env ""
      (fn [{:keys [runs run]}]
        (long-history! runs)
        (let [called (atom false)]
          (with-redefs [run-string! (fn [& _] "diff --git a/x b/x\n") pr-head-oid (fn [_] head-now)
                        review-context-write! (fn [_ n _] (when (= n "review-history.md") (throw (ex-info "disk full" {}))))
                        p/process (fn [& _] (reset! called true) (delay {:exit 0 :out "" :err ""}))]
            (let [r (run-codex-review! (str run) pr {:ticket-id "BOXP-1" :pr-urls [pr] :head head-now :base base-oid})]
              (is (false? (:ok? r)))
              (is (= :review-history-unavailable (:failure-kind r)))
              (is (:retryable? r))
              (is (false? @called))))))))
  (testing "long history and no review bundle at all: reviewer is not called"
    (with-env ""
      (fn [{:keys [runs run]}]
        (long-history! runs)
        (let [called (atom false)]
          (with-redefs [run-string! (fn [& _] "diff --git a/x b/x\n") pr-head-oid (fn [_] head-now)
                        build-review-context! (fn [& _] {:error "ticket-not-found"})
                        p/process (fn [& _] (reset! called true) (delay {:exit 0 :out "" :err ""}))]
            (is (= :review-history-unavailable
                   (:failure-kind (run-codex-review! (str run) pr {:ticket-id "BOXP-1" :pr-urls [pr] :head head-now :base base-oid}))))
            (is (false? @called)))))))
  (testing "short history and the file cannot be written: reviewed with everything in the prompt, noted"
    (with-env ""
      (fn [{:keys [runs run]}]
        (standard-history! runs)
        (let [captured (atom nil)]
          (with-redefs [run-string! (fn [& _] "diff --git a/x b/x\n+typo\n") pr-head-oid (fn [_] head-now)
                        review-context-write! (fn [_ n _] (when (= n "review-history.md") (throw (ex-info "disk full" {}))))
                        p/process (fake-review captured all-prior-clean)]
            (let [r (run-codex-review! (str run) pr {:ticket-id "BOXP-1" :pr-urls [pr] :head head-now :base base-oid})]
              (is (:ok? r))
              (is (str/includes? (get-in @captured [:opts :in]) "typo"))
              (is (some #(str/includes? % "過去レビュー履歴ファイルを書けなかった") (:pass-notes r))))))))))

;; --- BOXP-935 fifth re-review fixes (spec rule 8) ---

(deftest other-ticket-runs-of-the-same-pr
  (with-env ""
    (fn [{:keys [runs]}]
      (let [other-runs (fs/path (fs/parent runs) "BOXP-2")]
        (write-run! other-runs r1 {:review "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P1 | z.bb:1 | 別票で見つけた欠陥\n"
                                   :summary {:review-gate {:ok? false :gate :codex-review :url pr :head head-a}}})
        ;; reviewed under another ticket, artifact missing: still a visible gap
        (write-run! other-runs r2 {:summary {:review-gate {:ok? false :gate :codex-review :url pr :head head-b}}})
        ;; another PR under the other ticket stays out
        (let [d (fs/create-dirs (fs/path other-runs r3))]
          (spit (str (fs/path d "codex-review-boxp__arch-101.md"))
                "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P1 | o.bb:1 | OTHER-PR-MUST-NOT-MIX\n"))
        (write-run! runs r3 {:review "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P2 | c.bb:1 | 同じ票の指摘\n"
                             :summary {:review-gate {:ok? false :gate :codex-review :url pr :head head-c}}})
        (let [h (review-history (str (fs/path runs r-now)) pr "BOXP-1")
              descs (map :description (mapcat :items (:runs h)))]
          (is (= ["別票で見つけた欠陥" "同じ票の指摘"] descs) "time order across tickets")
          (is (= [head-a head-c] (map :head (:runs h))))
          (is (= [r2] (map :run-id (:gaps h))))
          (is (not-any? #(str/includes? % "OTHER-PR") descs)))))))

(deftest long-description-is-not-cut
  (let [tail-cond "末尾にある再現条件XYZ"
        desc (str (apply str (repeat 600 "y")) " " tail-cond)
        md (review-history-md {:runs [{:label "R1" :run-id r1 :head head-a :verdict "issues"
                                       :items [{:id "H1" :severity "P1" :location (str (apply str (repeat 450 "l")) "LOC-END")
                                                :description desc}]}]
                               :gaps []}
                              {:head head-now :vocab #{"END" (str (apply str (repeat 450 "l")) "LOC") (apply str (repeat 600 "y")) "XYZ"}})]
    (is (str/includes? md tail-cond))
    (is (str/includes? md "LOC-END"))))

(deftest every-prior-finding-must-be-confirmed
  (with-env ""
    (fn [{:keys [runs run]}]
      (standard-history! runs)
      (let [review (fn [out]
                     (let [captured (atom nil)]
                       (with-redefs [run-string! (fn [& _] "diff --git a/x b/x\n")
                                     p/process (fake-review captured out)]
                         (assoc (run-codex-review! (str run) pr {:ticket-id "BOXP-1" :pr-urls [pr] :head head-now :base base-oid})
                                :prompt (get-in @captured [:opts :in])))))]
        (testing "clean without PRIOR lines while H1..H4 exist: cannot be judged"
          (let [r (review "CODEX_REVIEW_RESULT: clean\n")]
            (is (false? (:ok? r)))
            (is (= :invalid-output (:failure-kind r)))
            (is (= "prior-mismatch" (:review-judgment-failure r)))))
        (testing "one PRIOR line missing (H3): cannot be judged"
          (let [r (review (str/replace all-prior-clean #"CODEX_REVIEW_PRIOR: H3[^\n]*\n" ""))]
            (is (= "prior-mismatch" (:review-judgment-failure r)))))
        (testing "every Hn confirmed: passes"
          (let [r (review all-prior-clean)]
            (is (:ok? r))
            (testing "the base contract allows PRIOR lines with a clean result (no contradiction)"
              (is (re-find #"clean result[^\n]*CODEX_REVIEW_PRIOR" (:prompt r))))))))))


;; --- BOXP-943 stagnation review: close each class instead of single findings ---

(deftest prior-lines-match-the-history-exactly-once
  ;; spec rule 8: the PRIOR Hn multiset must equal the history Hn set; everything else
  ;; is one judgment, prior-mismatch (table of input classes).
  (with-env ""
    (fn [{:keys [runs run]}]
      (standard-history! runs)
      (let [review (fn [out]
                     (with-redefs [run-string! (fn [& _] "diff --git a/x b/x\n")
                                   p/process (fake-review (atom nil) out)]
                       (run-codex-review! (str run) pr {:ticket-id "BOXP-1" :pr-urls [pr] :head head-now :base base-oid})))
            line (fn [id st] (str "CODEX_REVIEW_PRIOR: " id " | " st " | 根拠\n"))
            all4 (str (line "H1" "resolved") (line "H2" "resolved") (line "H3" "resolved") (line "H4" "resolved"))]
        (doseq [[label out] [["missing H3" (str "CODEX_REVIEW_RESULT: clean\n" (line "H1" "resolved") (line "H2" "resolved") (line "H4" "resolved"))]
                             ["duplicate H1 with two statuses" (str "CODEX_REVIEW_RESULT: clean\n" all4 (line "H1" "unverifiable"))]
                             ["duplicate H1 with the same status" (str "CODEX_REVIEW_RESULT: clean\n" all4 (line "H1" "resolved"))]
                             ["Hn not in the history" (str "CODEX_REVIEW_RESULT: clean\n" all4 (line "H9" "resolved"))]
                             ["[prior:Hn] finding not in the history" (str "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P2 | a.bb:1 | [prior:H9] 残る\n" all4)]
                             ["resolved Hn reported again as [prior:Hn]" (str "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P2 | a.bb:1 | [prior:H2] 残る\n" all4)]]]
          (testing label
            (let [r (review out)]
              (is (false? (:ok? r)))
              (is (= "prior-mismatch" (:review-judgment-failure r))))))
        (testing "each Hn exactly once: passes"
          (is (:ok? (review (str "CODEX_REVIEW_RESULT: clean\n" all4)))))))))

(deftest prior-lines-without-history-are-a-mismatch
  (with-env ""
    (fn [{:keys [run]}]
      (with-redefs [run-string! (fn [& _] "diff --git a/x b/x\n")
                    p/process (fake-review (atom nil) "CODEX_REVIEW_RESULT: clean\nCODEX_REVIEW_PRIOR: H1 | resolved | 根拠\n")]
        (is (= "prior-mismatch"
               (:review-judgment-failure (run-codex-review! (str run) pr {:ticket-id "BOXP-1" :pr-urls [pr] :head head-now :base base-oid}))))))))

(deftest breakdown-is-not-last-wins
  (let [h {:runs [{:items [{:id "H1"} {:id "H2"}]}] :gaps []}
        c (classify-codex-review (str "CODEX_REVIEW_RESULT: clean\n"
                                      "CODEX_REVIEW_PRIOR: H1 | resolved | a\n"
                                      "CODEX_REVIEW_PRIOR: H1 | unverifiable | b\n"
                                      "CODEX_REVIEW_PRIOR: H2 | resolved | c\n"))]
    (is (= {:resolved 1 :unresolved 0 :unverifiable 0 :unconfirmed 1}
           (:prior (review-history-breakdown h c))))))

(deftest notes-of-every-ticket-are-read
  (with-env ""
    (fn [{:keys [runs run]}]
      (let [other-runs (fs/path (fs/parent runs) "BOXP-2")]
        ;; BOXP-2's old summary keeps no head; only BOXP-2's Notes has it
        (write-run! other-runs r1 {:review "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P1 | z.bb:1 | 別票の欠陥\n"
                                   :summary {:review-gate {:ok? false :gate :codex-review :url pr}}})
        (spit (str (fs/path (vault) "Tickets" "BOXP-2.md"))
              (ticket-text (str "- 2026-11-30: review-findings:aaa111 レビュー未解決所見 PR " pr " head 1a2b3c4 run " r1 ": P0/P1 1件\n"
                                ;; run directory gone everywhere: a gap even though it is another ticket
                                "- 2026-11-30: review-findings:aaa112 レビュー未解決所見 PR " pr " head 5e6f7a8 run " r-noted ": P0/P1 1件\n"
                                "- 2026-11-30: review-findings:aaa113 レビュー未解決所見 PR " other-pr " head 5e6f7a8 run " r-missing ": P0/P1 1件\n")))
        (let [h (review-history (str run) pr "BOXP-1")]
          (is (= ["1a2b3c4"] (map :head (:runs h))) "head restored from the other ticket's Notes")
          (is (= [{:run-id r-noted :head "5e6f7a8"}] (map #(select-keys % [:run-id :head]) (:gaps h)))
              "a Notes-only review of another ticket is a gap; another PR is not"))))))

(deftest unreadable-ticket-notes-are-a-gap
  (with-env ""
    (fn [{:keys [run]}]
      (let [bad (fs/path (vault) "Tickets" "BOXP-3.md")]
        (spit (str bad) "x")
        (with-redefs [slurp (let [orig slurp]
                              (fn [f & a] (if (str/ends-with? (str f) "BOXP-3.md")
                                            (throw (java.io.IOException. "denied"))
                                            (apply orig f a))))]
          (let [h (review-history (str run) pr "BOXP-1")]
            (is (some #(= "票の Notes を読めない" (:reason %)) (:gaps h)))))))))

(deftest gate-keeps-every-breakdown-on-any-exit
  (let [pr2 "https://github.com/boxp/arch/pull/102"]
    (testing "PR1 review passes, PR2 fails CI: PR1's breakdown is kept"
      (with-redefs [wait-for-pr-state! (fn [url] (if (= url pr2)
                                                   {:ok? false :gate :ci :url url :gate-results [["ci" "fail"]] :message "ci failed"}
                                                   {:ok? true :url url :gate-results [] :head head-a :base base-oid}))
                    run-codex-review! (fn [_ url & [o]] {:ok? true :gate-results [] :reviewed-head (:head o)
                                                         :review-history {:runs 1 :items 2 :gaps 0}})]
        (let [g (review-gate! "/tmp/x" (str "done " pr " " pr2) "BOXP-1")]
          (is (false? (:ok? g)))
          (is (= {pr {:runs 1 :items 2 :gaps 0}} (:review-history g))))))
    (testing "PR1 review passes, PR2 throws: PR1 breakdown is kept"
      (with-redefs [wait-for-pr-state! (fn [url] (if (= url pr2)
                                                   (throw (ex-info "boom" {}))
                                                   {:ok? true :url url :gate-results [] :head head-a :base base-oid}))
                    run-codex-review! (fn [_ url & [o]] {:ok? true :gate-results [] :reviewed-head (:head o)
                                                         :review-history {:runs 1 :items 2 :gaps 0}})]
        (let [g (review-gate! "/tmp/x" (str "done " pr " " pr2) "BOXP-1")]
          (is (= :pr-gate (:gate g)))
          (is (= {pr {:runs 1 :items 2 :gaps 0}} (:review-history g))))))))

;; --- seventh re-review: every finding of a re-review is tagged; a gate-unjudged run stays unjudged ---

(deftest re-review-findings-must-be-tagged
  ;; spec rule 8: with a history, every finding needs a valid [prior:Hn] or [new:...] tag.
  (with-env ""
    (fn [{:keys [runs run]}]
      (standard-history! runs)
      (let [review (fn [out]
                     (with-redefs [run-string! (fn [& _] "diff --git a/x b/x\n")
                                   p/process (fake-review (atom nil) out)]
                       (run-codex-review! (str run) pr {:ticket-id "BOXP-1" :pr-urls [pr] :head head-now :base base-oid})))
            line (fn [id st] (str "CODEX_REVIEW_PRIOR: " id " | " st " | 根拠\n"))
            all4 (str (line "H1" "resolved") (line "H2" "resolved") (line "H3" "resolved") (line "H4" "resolved"))]
        (testing "untagged new P2 after resolving every Hn: cannot be judged"
          (let [r (review (str "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P2 | a.bb:1 | 新しい問題\n" all4))]
            (is (false? (:ok? r)))
            (is (= "prior-mismatch" (:review-judgment-failure r)))))
        (testing "unknown tag: cannot be judged"
          (is (= "prior-mismatch"
                 (:review-judgment-failure (review (str "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P2 | a.bb:1 | [new:other] 新しい\n" all4))))))
        (testing "[new:unknown] P2: passes"
          (is (:ok? (review (str "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P2 | a.bb:1 | [new:unknown] 新しい\n" all4)))))
        (testing "the prompt asks for a tag on every finding"
          (let [captured (atom nil)]
            (with-redefs [run-string! (fn [& _] "diff --git a/x b/x\n")
                          p/process (fake-review captured (str "CODEX_REVIEW_RESULT: clean\n" all4))]
              (run-codex-review! (str run) pr {:ticket-id "BOXP-1" :pr-urls [pr] :head head-now :base base-oid}))
            (is (re-find #"finding without a \[prior:Hn\] or \[new:" (str (get-in @captured [:opts :in]))))))))))

(deftest first-review-findings-need-no-tag
  (with-env ""
    (fn [{:keys [run]}]
      (with-redefs [run-string! (fn [& _] "diff --git a/x b/x\n")
                    p/process (fake-review (atom nil) "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P2 | a.bb:1 | 初回\n")]
        (is (:ok? (run-codex-review! (str run) pr {:ticket-id "BOXP-1" :pr-urls [pr] :head head-now :base base-oid})))))))

(deftest gate-unjudged-run-stays-unjudged-in-history
  ;; spec rule 8: a run whose saved gate judgment failed (e.g. prior-mismatch) is
  ;; shown as 判定不能 and counted as a gap even though its artifact parses as clean.
  (with-env ""
    (fn [{:keys [runs run]}]
      (write-run! runs r1 {:review "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P1 | a.bb:1 | 壊れる\n"
                            :summary {:review-gate {:ok? false :gate :codex-review :url pr :head head-a}}})
      (write-run! runs r2 {:review "CODEX_REVIEW_RESULT: clean\n"
                            :summary {:review-gate {:ok? false :gate :codex-review :url pr :head head-b
                                                    :review-judgment-failure "prior-mismatch"}}})
      (let [h (review-history (str run) pr "BOXP-1")
            r (second (:runs h))]
        (is (= "判定不能" (:verdict r)))
        (is (= 1 (count (:gaps h))))
        (is (= r2 (:run-id (first (:gaps h)))))
        (is (= "ゲートが判定不能とした回" (:reason (first (:gaps h)))))
        (is (= "prior-mismatch" (:detail (first (:gaps h)))))
        (testing "the first run keeps its finding"
          (is (= ["H1"] (map :id (:items (first (:runs h)))))))))))


(deftest unreadable-run-directory-is-a-gap
  ;; spec rule 8 (eighth re-review): a run directory whose listing fails is a gap
  ;; even without summary or Notes records; the other runs are still collected.
  (with-env ""
    (fn [{:keys [runs run]}]
      (standard-history! runs)
      (fs/create-dirs (fs/path runs r-missing))
      (let [orig fs/list-dir]
        (with-redefs [fs/list-dir (fn [& args]
                                    (if (= r-missing (str (fs/file-name (first args))))
                                      (throw (java.io.IOException. "permission denied"))
                                      (apply orig args)))]
          (let [h (review-history (str run) pr "BOXP-1")]
            (is (= [r1 r2 r3] (mapv :run-id (:runs h))) "readable runs are kept")
            (is (= [r-missing] (mapv :run-id (:gaps h))))
            (is (= "run ディレクトリを読めない" (:reason (first (:gaps h)))))))))))

(deftest prior-unverifiable-is-a-pass-note
  ;; spec rule 8 (eighth re-review): an earlier finding answered unverifiable is shown
  ;; in the pass-notes even without a CODEX_REVIEW_UNVERIFIED line.
  (with-env ""
    (fn [{:keys [runs run]}]
      (standard-history! runs)
      (let [line (fn [h s] (str "CODEX_REVIEW_PRIOR: " h " | " s " | 根拠\n"))
            review (fn [out]
                     (with-redefs [run-string! (fn [& _] "diff --git a/x b/x\n") pr-head-oid (fn [_] head-now)
                                   p/process (fake-review (atom nil) out)]
                       (run-codex-review! (str run) pr {:ticket-id "BOXP-1" :pr-urls [pr] :head head-now :base base-oid})))]
        (testing "H3 unverifiable, no UNVERIFIED line: noted"
          (let [r (review (str "CODEX_REVIEW_RESULT: clean\n" (line "H1" "resolved") (line "H2" "resolved")
                               (line "H3" "unverifiable") (line "H4" "resolved")))]
            (is (:ok? r))
            (is (some #(str/includes? % "過去指摘の未確認 1 件") (:pass-notes r)))
            (is (str/includes? (:message r) "過去指摘の未確認 1 件"))))
        (testing "all resolved: no such note"
          (let [r (review (str "CODEX_REVIEW_RESULT: clean\n" (line "H1" "resolved") (line "H2" "resolved")
                               (line "H3" "resolved") (line "H4" "resolved")))]
            (is (:ok? r))
            (is (not-any? #(str/includes? % "過去指摘の未確認") (:pass-notes r)))))))))

(deftest noted-head-must-be-a-sha
  ;; spec rule 8 (ninth re-review): a head filled from Notes is used only when it is a
  ;; SHA; anything else is 不明 and never cut before redaction.
  (with-env (str "- 2026-11-30: review-findings:abc123 レビュー未解決所見 PR " pr " head ssh://u:pass@h.test run " r-noted ": P0/P1 1件\n"
                 "- 2026-11-30: review-findings:abc125 レビュー未解決所見 PR " pr " head 6a84e41 run " r1 ": P0/P1 1件\n")
    (fn [{:keys [runs run]}]
      (write-run! runs r1 {:review "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P1 | a.bb:1 | 壊れる\n"})
      (let [h (review-history (str run) pr "BOXP-1")
            md (review-history-md h {:head head-now})]
        (is (= "6a84e41" (:head (first (:runs h)))) "a SHA from Notes is still used")
        (is (nil? (:head (first (filter #(= r-noted (:run-id %)) (:gaps h))))))
        (is (not (str/includes? md "u:pass")))
        (is (not (str/includes? md "ssh://u")))))))

(deftest short-head-redacts-non-sha-whole
  (let [md (review-history-md {:runs [{:label "R1" :run-id r1 :head "ssh://u:pass@h.test" :verdict "issues" :items []}]
                               :gaps []}
                              {:head head-now})]
    (is (not (str/includes? md "u:pass")))))

(deftest unreadable-summary-is-a-gap
  ;; spec rule 8 (ninth re-review): an existing but unreadable summary.edn of a run
  ;; without an artifact is a gap; a run with no summary at all is not.
  (with-env ""
    (fn [{:keys [runs run]}]
      (standard-history! runs)
      (let [d (fs/path runs r-missing)
            quiet (fs/path runs "20261201T035000Z-88888888-8888-8888-8888-888888888888")]
        (fs/create-dirs d)
        (fs/create-dirs quiet)
        (spit (str (fs/path d "summary.edn")) "{:review-gate")
        (let [h (review-history (str run) pr "BOXP-1")]
          (is (= [r1 r2 r3] (mapv :run-id (:runs h))))
          (is (= [r-missing] (mapv :run-id (:gaps h))))
          (is (= "summary を読めない" (:reason (first (:gaps h))))))))))

(deftest unreadable-summary-with-clean-artifact-is-gate-unknown
  ;; spec rule 8 (tenth re-review): a readable clean artifact does not stand in for the
  ;; gate judgment of an unreadable summary.edn; the run is ゲート判定不明 and a gap.
  (with-env ""
    (fn [{:keys [runs run]}]
      (let [d (write-run! runs r1 {:review "CODEX_REVIEW_RESULT: clean\n"})]
        (spit (str (fs/path d "summary.edn")) "{:review-gate")
        (let [h (review-history (str run) pr "BOXP-1")
              md (review-history-md h {:head head-now})]
          (is (= [r1] (mapv :run-id (:runs h))))
          (is (= "ゲート判定不明" (:verdict (first (:runs h)))))
          (is (= [r1] (mapv :run-id (:gaps h))))
          (is (= "summary を読めない（ゲート判定不明）；審査した版を確定できない" (:reason (first (:gaps h)))))
          (is (= 1 (:gaps (review-history-breakdown h {:prior {} :findings []}))))
          (is (not (re-find #"R1[^\n]*clean" md))))))))

(deftest clean-is-shown-only-for-a-passed-gate
  ;; spec rule 8 (eleventh re-review): a clean artifact is shown as clean only when the
  ;; saved gate passed this PR; no gate record is ゲート判定不明, a failed gate (e.g. the
  ;; reviewed version could not be pinned) is ゲート不通過, both counted as gaps.
  (with-env ""
    (fn [{:keys [runs run]}]
      (write-run! runs r1 {:review "CODEX_REVIEW_RESULT: clean\n"})
      (write-run! runs r2 {:review "CODEX_REVIEW_RESULT: clean\n"
                            :summary {:review-gate {:ok? false :gate :codex-review :url pr}}})
      (write-run! runs r3 {:review "CODEX_REVIEW_RESULT: clean\n"
                            :summary {:review-gate {:ok? true :checked-pr-urls [pr] :checked-pr-heads {pr head-c}}}})
      (write-run! runs r-missing {:review "CODEX_REVIEW_RESULT: clean\n" :summary {}})
      (let [h (review-history (str run) pr "BOXP-1")
            by (into {} (map (juxt :run-id :verdict) (:runs h)))
            gaps (into {} (map (juxt :run-id :reason) (:gaps h)))
            md (review-history-md h {:head head-now})]
        (is (= "ゲート判定不明" (by r1)))
        (is (= "ゲート不通過" (by r2)))
        (is (= "clean" (by r3)))
        (is (= "ゲート判定不明" (by r-missing)))
        (is (= #{r1 r2 r-missing} (set (keys gaps))))
        (is (= "summary にこの PR のゲート記録が無い（ゲート判定不明）；審査した版を確定できない" (gaps r1) (gaps r-missing)))
        (is (= "審査は clean だがゲートが通過させなかった（審査した版を確定できない等）；審査した版を確定できない" (gaps r2)))
        (is (= 3 (:gaps (review-history-breakdown h {:prior {} :findings []}))))
        (is (not (re-find #"R1[^\n]*clean" md)))))))

(deftest sas-url-signature-is-redacted
  ;; spec rule 8 (twelfth re-review): signature/key query values of a URL are redacted.
  (let [url "https://a.blob.core.windows.net/c/b?sv=2024-01-01&sp=r&sig=SYNTH%2Fabc%3D"
        aws "https://s3.test/o?X-Amz-Credential=AKSYNTH%2F1&X-Amz-Signature=deadbeef01&x=1"
        md (review-history-md {:runs [{:label "R1" :run-id r1 :head head-a :verdict "issues"
                                       :items [{:id "H1" :severity "P1" :location "a.bb:1" :description (str "漏れる " url)}]}]
                               :gaps []}
                              {:head head-now})]
    (is (str/includes? (redact-secret-text url) "?sv=2024-01-01&sp=r&sig=[REDACTED]"))
    (is (not (str/includes? md "SYNTH%2Fabc")))
    (is (not (re-find #"AKSYNTH|deadbeef01" (redact-secret-text aws))))))

(deftest unknown-reviewed-head-is-a-gap
  ;; spec rule 8 (twelfth re-review): a run whose reviewed head is unknown is a gap even with issues.
  (with-env ""
    (fn [{:keys [runs run]}]
      (write-run! runs r1 {:review "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P1 | a.bb:1 | 壊れる\n"
                            :summary {:review-gate {:ok? false :gate :codex-review :url pr :head nil}}})
      (write-run! runs r2 {:review "CODEX_REVIEW_RESULT: clean\n"})
      (let [h (review-history (str run) pr "BOXP-1")
            gaps (into {} (map (juxt :run-id :reason) (:gaps h)))]
        (is (= "issues" (:verdict (first (:runs h)))))
        (is (= 1 (count (:items (first (:runs h))))))
        (is (= "審査した版を確定できない" (gaps r1)))
        ;; one gap per run, reasons joined (BOXP-952)
        (is (= "summary にこの PR のゲート記録が無い（ゲート判定不明）；審査した版を確定できない" (gaps r2)))
        (is (= 2 (:gaps (review-history-breakdown h {:prior {} :findings []}))))))))


;; --- BOXP-952 stagnation review: close the spelling and redaction classes as a whole ---

(def pr-upper-zero "https://github.com/Boxp/Arch/pull/0100")

(deftest pr-urls-are-one-spelling-at-gate-entry
  ;; spec rule 8 (BOXP-952): the gate turns every PR URL into one spelling and reviews a PR once.
  (is (= pr (normalize-pr-url pr-upper-zero)))
  (is (= pr (normalize-pr-url "https://github.com/BOXP/ARCH/pull/100")))
  (let [seen (atom [])]
    (with-redefs [wait-for-pr-state! (fn [url] {:ok? true :url url :gate-results [] :head head-a :base base-oid})
                  run-codex-review! (fn [_ url & [o]] (swap! seen conj url)
                                      {:ok? true :gate-results [] :reviewed-head (:head o) :review-history {:runs 0 :items 0 :gaps 0}})]
      (let [g (review-gate! "/tmp/x" (str "done " pr-upper-zero " and " pr) "BOXP-1")]
        (is (= [pr] @seen) "reviewed once, under the one spelling")
        (is (= [pr] (:checked-pr-urls g)))
        (is (= {pr head-a} (:checked-pr-heads g)))
        (is (= [pr] (keys (:review-history g))))))))

(defn write-artifact! [runs run-id name text]
  (let [d (fs/path runs run-id)] (fs/create-dirs d) (spit (str (fs/path d name)) text) d))

(deftest old-spellings-of-the-same-pr-are-matched
  ;; spec rule 8 (BOXP-952): case and leading zeros never hide an earlier run.
  (with-env ""
    (fn [{:keys [runs run]}]
      (write-artifact! runs r1 "codex-review-Boxp__arch-0100.md" "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P1 | a.bb:1 | 先頭ゼロ\n")
      (spit (str (fs/path runs r1 "summary.edn")) (pr-str {:review-gate {:ok? false :gate :codex-review :url "https://github.com/Boxp/arch/pull/0100" :head head-a}}))
      (let [h (review-history (str run) pr "BOXP-1")]
        (is (= [r1] (mapv :run-id (:runs h))))
        (is (= head-a (:head (first (:runs h)))))
        (is (= "先頭ゼロ" (:description (first (:items (first (:runs h)))))))
        (is (empty? (:gaps h)))))))

(deftest several-spellings-in-one-run-are-treated-uniformly
  ;; spec rule 8 (BOXP-952): two or more spellings in a run (artifact names and gate
  ;; record together) -> every artifact read, head unknown, 判定不明, one gap.
  (let [pr-b "https://github.com/Boxp/arch/pull/100"
        reason #(str "同じ PR の表記が複数あり照合できない（成果物 " %1 " 個・記録 " %2 " 個）")]
    (testing "two artifacts, no record"
      (with-env ""
        (fn [{:keys [runs run]}]
          (write-artifact! runs r1 "codex-review-boxp__arch-100.md" "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P1 | a.bb:1 | 境界値\n")
          (write-artifact! runs r1 "codex-review-Boxp__arch-100.md" "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P2 | a.bb:2 | 命名\n")
          (let [h (review-history (str run) pr "BOXP-1")]
            (is (= [[r1 nil "判定不明"] [r1 nil "判定不明"]] (mapv (juxt :run-id :head :verdict) (:runs h))))
            (is (= #{"境界値" "命名"} (set (map :description (mapcat :items (:runs h))))))
            (is (= ["H1" "H2"] (mapv :id (mapcat :items (:runs h)))))
            (is (= [[r1 (reason 2 0)]] (mapv (juxt :run-id :reason) (:gaps h))))))))
    (testing "one artifact, one record of another spelling (no head, no clean borrowed)"
      (with-env (str "- 2026-12-01: review-findings:abc レビュー未解決所見 PR " pr " head " head-b " run " r1 ": P0/P1 1件\n")
        (fn [{:keys [runs run]}]
          (write-artifact! runs r1 "codex-review-Boxp__arch-100.md" "CODEX_REVIEW_RESULT: clean\n")
          (spit (str (fs/path runs r1 "summary.edn")) (pr-str {:review-gate {:ok? true :checked-pr-urls [pr] :checked-pr-heads {pr head-a}}}))
          (let [h (review-history (str run) pr "BOXP-1")]
            (is (= [[nil "判定不明"]] (mapv (juxt :head :verdict) (:runs h))) "no head from the record nor from Notes")
            (is (= [[r1 (reason 1 1)]] (mapv (juxt :run-id :reason) (:gaps h))))))))
    (testing "records only (artifacts gone): still one gap of the same kind"
      (with-env ""
        (fn [{:keys [runs run]}]
          (fs/create-dirs (fs/path runs r1))
          (spit (str (fs/path runs r1 "summary.edn"))
                (pr-str {:review-gate {:ok? false :gate :codex-review :url pr-b :head nil :checked-pr-urls [pr] :checked-pr-heads {pr head-a}}}))
          (let [h (review-history (str run) pr "BOXP-1")]
            (is (empty? (:runs h)))
            (is (= [[r1 (reason 0 2)]] (mapv (juxt :run-id :reason) (:gaps h))))))))
    (testing "one spelling (artifact and record the same) is matched as before"
      (with-env ""
        (fn [{:keys [runs run]}]
          (write-run! runs r1 {:review "CODEX_REVIEW_RESULT: clean\n"
                               :summary {:review-gate {:ok? true :checked-pr-urls [pr] :checked-pr-heads {pr head-a}}}})
          (let [h (review-history (str run) pr "BOXP-1")]
            (is (= [[head-a "clean"]] (mapv (juxt :head :verdict) (:runs h))))
            (is (empty? (:gaps h)))))))))

(deftest gap-reasons-of-a-run-are-joined-not-overwritten
  ;; spec rule 8 (BOXP-952): one gap per run, every reason kept.
  (with-env ""
    (fn [{:keys [runs run]}]
      (write-artifact! runs r1 "codex-review-Boxp__arch-100.md" "CODEX_REVIEW_RESULT: clean\n")
      (write-artifact! runs r1 "codex-review-boxp__arch-100.md" "CODEX_REVIEW_RESULT: clean\n")
      (spit (str (fs/path runs r1 "summary.edn")) "{:review-gate ")
      (let [h (review-history (str run) pr "BOXP-1")
            [g & more] (:gaps h)]
        (is (nil? more))
        (is (= r1 (:run-id g)))
        (is (str/includes? (str (:reason g)) "summary を読めない（ゲート判定不明）"))
        (is (str/includes? (str (:reason g)) "；"))
        (is (str/includes? (str (:reason g)) "同じ PR の表記が複数あり照合できない（成果物 2 個・記録 0 個）"))
        (is (= 1 (:gaps (review-history-breakdown h {:prior {} :findings []}))))))))

(def synthetic-shapes
  ;; every value is synthetic; built by concatenation where a scanner could mistake it
  ["Cookie: sessionid=SYNTHCOOKIE01" "Set-Cookie: sid=SYNTHCOOKIE02; Path=/"
   "//hooks.example.test/webhook/SYNTHETIC_CREDENTIAL" "hooks.example.test/services/SYNTHHOST03"
   "Bearer SYNTHBEARER04" "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJTWU5USCJ9.SYNTHJWTSIG05"
   "passwd=SYNTHPASS06" "Server=db;Uid=app;Pwd=SYNTHPWD07;" "値は SYNTHJA08 です"
   (str "sk_" "live_SYNTHSTRIPE09") (str "glpat" "-SYNTHGITLAB10") (str "AI" "zaSYNTHGOOGLE11")
   (str "npm" "_SYNTHNPM12") "curl -u user:SYNTHCURL13" "0123456789abcdef0123456789abcdef"
   "sessionid SYNTHSESSION14" "git@SYNTHGIT15:x" "export DB_PASS=SYNTHEXPORT16"
   "https://a.blob.core.windows.net/c/b?sv=1&sig=SYNTHSAS17"
   (str "https://hooks." "slack.com/services/" "T00000000/B00000000/" (apply str (repeat 24 "X")))
   "https://[2001:db8::1]/webhook/SYNTHIPV618" "https://github.com/boxp/arch/pull/100)https://h.test/SYNTHGLUED19"])

(deftest history-keeps-only-words-already-given-to-the-reviewer
  ;; spec rule 8 (BOXP-952, plan Y): ASCII words of free-text fields that appear nowhere
  ;; in the diff / bundle / fixed text become ▇; no per-shape rule.
  (let [vocab (set (re-seq #"[A-Za-z0-9_]+" "diff a.bb review history"))
        items (vec (map-indexed (fn [i s] {:id (str "H" (inc i)) :severity "P0" :location "a.bb:10"
                                           :description (str "review-history で " s " が残る")})
                                synthetic-shapes))
        md (review-history-md {:runs [{:label "R1" :run-id r1 :head head-a :verdict "issues" :items items}]
                               :gaps [{:run-id r2 :head nil :reason "成果物を読めない" :detail "prior-mismatch SYNTHDETAIL20"}]}
                              {:head head-now :vocab vocab})]
    (doseq [w (concat (mapcat #(re-seq #"[A-Za-z0-9_]+" %) synthetic-shapes) ["SYNTHDETAIL20" "mismatch"])
            :when (not (vocab w))]
      (is (not (re-find (re-pattern (str "(?<![A-Za-z0-9_])" w "(?![A-Za-z0-9_])")) md)) w))
    (testing "Japanese, symbols, given words and runner structure stay"
      (is (str/includes? md "- H1 [P0] a.bb:▇ — review-history で ▇: ▇=▇ が残る"))
      (is (str/includes? md "値は ▇ です"))
      (is (str/includes? md (str "run " r1)))
      (is (str/includes? md (subs head-a 0 12)))
      (is (str/includes? md (str "run " r2 " (head 不明): 成果物を読めない"))))
    (testing "the count of replaced words is on the first lines"
      (is (re-find #"今回の資料に無い語として ▇ に置き換えた語: [1-9][0-9]* 個" (first (str/split md #"\n## " 2)))))
    (testing "without a vocabulary every ASCII word of a free-text field is replaced (fail-closed)"
      (let [md0 (review-history-md {:runs [{:label "R1" :run-id r1 :head head-a :verdict "issues"
                                            :items [{:id "H1" :severity "P1" :location "a.bb:1" :description "review SYNTHX"}]}]
                                    :gaps []}
                                   {:head head-now})]
        (is (str/includes? md0 "- H1 [P1] ▇.▇:▇ — ▇ ▇"))))))

(deftest non-runner-run-ids-and-heads-are-free-text
  ;; run IDs not of the runner's form and non-SHA heads go through the same replacement.
  (let [md (review-history-md {:runs [{:label "R1" :run-id "SYNTHRUN21" :head "ssh://u:SYNTHHEAD22@h.test" :verdict "issues" :items []}]
                               :gaps [{:run-id "(票 SYNTHTICKET23 の Notes)" :head nil :reason "票の Notes を読めない"}]}
                              {:head head-now :vocab #{"Notes"}})]
    (is (not (re-find #"SYNTHRUN21|SYNTHHEAD22|SYNTHTICKET23" md)))
    (is (str/includes? md "票の Notes を読めない"))))

(deftest run-review-hands-only-given-words
  ;; the vocabulary is the diff, the bundle part and the fixed text of the same prompt.
  (with-env ""
    (fn [{:keys [runs run]}]
      (write-run! runs r1 {:review (str "CODEX_REVIEW_RESULT: issues\n"
                                        "CODEX_REVIEW_FINDING: P1 | docker/a.bb:10 | Cookie: sessionid=SYNTHCOOKIE01 と keepword が残る\n")
                           :summary {:review-gate {:ok? false :gate :codex-review :url pr :head head-a}}})
      (let [captured (atom nil)]
        (with-redefs [run-string! (fn [& _] "diff --git a/docker/a.bb b/docker/a.bb\n+keepword\n")
                      p/process (fake-review captured "CODEX_REVIEW_RESULT: clean\nCODEX_REVIEW_PRIOR: H1 | resolved | ok\n")]
          (let [r (run-codex-review! (str run) pr {:ticket-id "BOXP-1" :pr-urls [pr] :head head-now :base base-oid})
                prompt (get-in @captured [:opts :in])
                cd (second (drop-while #(not= "--cd" %) (:cmd @captured)))
                file (slurp (str (fs/path cd "review-history.md")))]
            (is (:ok? r))
            (doseq [t [prompt file]]
              (is (not (str/includes? t "SYNTHCOOKIE01")))
              (is (not (str/includes? t "sessionid")))
              (is (str/includes? t "keepword"))
              (is (str/includes? t "docker/a.bb:")))))))))

(deftest unstarted-review-is-not-a-review-record
  ;; spec rule 8 (seventeenth re-review): the gate records which PRs it actually reviewed.
  (testing "no head in the CI response: reviewer not started, :review-history {} kept"
    (let [called (atom 0)]
      (with-redefs [wait-for-pr-state! (fn [url] {:ok? true :url url :gate-results [] :head nil})
                    run-codex-review! (fn [& _] (swap! called inc) {:ok? true :gate-results []})]
        (let [g (review-gate! "/tmp/x" (str "done " pr) "BOXP-1")]
          (is (zero? @called))
          (is (false? (:ok? g)))
          (is (= {} (:review-history g)))))))
  (testing "a later history does not count it; an old summary without the key still does"
    (with-env ""
      (fn [{:keys [runs run]}]
        (write-run! runs r1 {:summary {:review-gate {:ok? false :gate :codex-review :url pr :failure-kind :head-changed :review-history {}}}})
        (write-run! runs r2 {:summary {:review-gate {:ok? false :gate :codex-review :url pr :failure-kind :head-changed}}})
        (write-run! runs r3 {:summary {:review-gate {:ok? false :gate :codex-review :url pr :head head-c
                                                     :review-history {pr {:runs 0 :items 0 :gaps 0}}}}})
        (let [h (review-history (str run) pr "BOXP-1")]
          (is (= [r2 r3] (mapv :run-id (:gaps h))))))))
  (testing "a history that cannot be delivered starts no reviewer and carries no breakdown"
    (with-env ""
      (fn [{:keys [runs run]}]
        (write-run! runs r1 {:review (str "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P1 | a.bb:1 | "
                                          (apply str (repeat 40000 "長")) "\n")
                             :summary {:review-gate {:ok? false :gate :codex-review :url pr :head head-a}}})
        (with-redefs [run-string! (fn [& _] "diff --git a/x b/x\n")
                      build-review-context! (fn [& _] {:error "ticket-not-found"})
                      p/process (fn [& _] (throw (ex-info "must not start" {})))]
          (let [r (run-codex-review! (str run) pr {:ticket-id "BOXP-1" :pr-urls [pr] :head head-now :base base-oid})]
            (is (= :review-history-unavailable (:failure-kind r)))
            (is (not (contains? r :review-history)))))))))

(deftest finding-without-description-is-malformed-not-an-exception
  ;; seventeenth re-review: checked first with a failing test.
  (doseq [out ["CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P1 | a.bb:1\n"
               "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P1\n"]]
    (is (= [:invalid :malformed-finding] ((juxt :verdict :reason) (classify-codex-review out))) out))
  (with-env ""
    (fn [{:keys [runs run]}]
      (standard-history! runs)
      (with-redefs [run-string! (fn [& _] "diff --git a/x b/x\n")
                    p/process (fake-review (atom nil) "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P1 | a.bb:1\n")]
        (let [r (run-codex-review! (str run) pr {:ticket-id "BOXP-1" :pr-urls [pr] :head head-now :base base-oid})]
          (is (= :invalid-output (:failure-kind r)))
          (is (= "malformed-finding" (:review-judgment-failure r))))))))

(deftest re-review-with-zero-prior-findings
  ;; spec rule 8 (eighteenth re-review): earlier runs exist but every one was clean, so
  ;; there is no Hn. The prompt must not ask for H1 to H0, and untagged findings still
  ;; cannot be judged because the review is not a first review.
  (with-env ""
    (fn [{:keys [runs run]}]
      (write-run! runs r3 {:review "CODEX_REVIEW_RESULT: clean\n"
                            :summary {:review-gate {:ok? true :checked-pr-urls [pr] :checked-pr-heads {pr head-c}}}})
      (let [captured (atom nil)
            review (fn [out]
                     (with-redefs [run-string! (fn [& _] "diff --git a/x b/x\n")
                                   p/process (fake-review captured out)]
                       (run-codex-review! (str run) pr {:ticket-id "BOXP-1" :pr-urls [pr] :head head-now :base base-oid})))]
        (testing "untagged new P2: cannot be judged"
          (let [r (review "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P2 | a.bb:1 | 新しい問題\n")]
            (is (false? (:ok? r)))
            (is (= "prior-mismatch" (:review-judgment-failure r)))))
        (testing "the prompt does not ask for H1 to H0"
          (let [in (str (get-in @captured [:opts :in]))]
            (is (not (re-find #"H1 to H0" in)))
            (is (re-find #"no earlier finding" in))))
        (testing "[new:unknown] P2: passes"
          (is (:ok? (review "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P2 | a.bb:1 | [new:unknown] 新しい問題\n"))))
        (testing "a PRIOR line names an Hn not in the history"
          (is (= "prior-mismatch"
                 (:review-judgment-failure (review "CODEX_REVIEW_RESULT: clean\nCODEX_REVIEW_PRIOR: H1 | resolved | x\n")))))))))

(deftest re-review-with-only-missing-evidence
  ;; spec rule 8 (nineteenth re-review): the earlier review of this PR survives only as a
  ;; Notes record and every run artifact is gone, so the history has gaps but no runs.
  ;; It is still a re-review: not "first review", and untagged findings cannot be judged.
  (with-env (str "- 2026-11-30: review-findings:abc123 レビュー未解決所見 PR " pr " head ddddddd run " r-noted ": P0/P1 1件\n")
    (fn [{:keys [run]}]
      (let [captured (atom nil)
            review (fn [out]
                     (with-redefs [run-string! (fn [& _] "diff --git a/x b/x\n")
                                   p/process (fake-review captured out)]
                       (run-codex-review! (str run) pr {:ticket-id "BOXP-1" :pr-urls [pr] :head head-now :base base-oid})))]
        (testing "untagged new P2: cannot be judged"
          (let [r (review "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P2 | a.bb:1 | 新しい問題\n")]
            (is (false? (:ok? r)))
            (is (= "prior-mismatch" (:review-judgment-failure r)))))
        (testing "the prompt does not call it a first review and asks for no H1 to H0"
          (let [in (str (get-in @captured [:opts :in]))]
            (is (not (re-find #"first review" in)))
            (is (not (re-find #"H1 to H0" in)))
            (is (re-find #"missing" in))))
        (testing "[new:unknown] P2: passes"
          (is (:ok? (review "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P2 | a.bb:1 | [new:unknown] 新しい問題\n"))))))))

;; --- BOXP-984: one finding may carry several [prior:Hn] tags (spec rule 8) ---
;; Expected values come from Projects/task-board-review-context/spec.md
;; (「1 つの所見に複数の過去指摘のタグを並べてよい」「判定不能の診断に該当の Hn を残す」).
;; Synthetic stand-in for arch#16068 run 20261203T183103Z: the same defect was reported
;; as several Hn on earlier versions and is now one finding with all their tags.

(deftest classify-accepts-several-prior-tags-on-one-finding
  (testing "every leading [prior:Hn] counts as reported (spec example: H3 and H1 on one P0)"
    (let [c (classify-codex-review (str "CODEX_REVIEW_RESULT: issues\n"
                                        "CODEX_REVIEW_FINDING: P0 | a.bb:1 | [prior:H3] [prior:H1] 上書きできる\n"
                                        "CODEX_REVIEW_PRIOR: H1 | unresolved | 残る\n"
                                        "CODEX_REVIEW_PRIOR: H2 | resolved | 直った\n"
                                        "CODEX_REVIEW_PRIOR: H3 | unresolved | 残る\n"))]
      (is (nil? (:reason c)))
      (is (= :blocking (:verdict c)) "P0 stays blocking")
      (is (= 1 (count (:blocking c))))))
  (testing "tags without a separating space are read too"
    (is (nil? (:reason (classify-codex-review (str "CODEX_REVIEW_RESULT: issues\n"
                                                   "CODEX_REVIEW_FINDING: P2 | a.bb:1 | [prior:H1][prior:H2] 残る\n"
                                                   "CODEX_REVIEW_PRIOR: H1 | unresolved | 残る\n"
                                                   "CODEX_REVIEW_PRIOR: H2 | unresolved | 残る\n"))))))
  (testing "a [prior:Hn] that is not in the leading run is not a tag (stricter stays)"
    (is (= :prior-unresolved-without-finding
           (:reason (classify-codex-review (str "CODEX_REVIEW_RESULT: issues\n"
                                                "CODEX_REVIEW_FINDING: P2 | a.bb:1 | [prior:H1] 残る、[prior:H2] も同じ\n"
                                                "CODEX_REVIEW_PRIOR: H1 | unresolved | 残る\n"
                                                "CODEX_REVIEW_PRIOR: H2 | unresolved | 残る\n"))))))
  (testing "an unresolved Hn absent from every tag run still cannot be judged, and the Hn are named"
    (let [c (classify-codex-review (str "CODEX_REVIEW_RESULT: issues\n"
                                        "CODEX_REVIEW_FINDING: P2 | a.bb:1 | [prior:H1] [prior:H2] 残る\n"
                                        "CODEX_REVIEW_PRIOR: H1 | unresolved | 残る\n"
                                        "CODEX_REVIEW_PRIOR: H2 | unresolved | 残る\n"
                                        "CODEX_REVIEW_PRIOR: H4 | unresolved | 残る\n"
                                        "CODEX_REVIEW_PRIOR: H7 | unresolved | 残る\n"))]
      (is (= :prior-unresolved-without-finding (:reason c)))
      (is (= ["H4" "H7"] (:reason-ids c))))))

(deftest prior-mismatch-reads-every-leading-tag
  (let [h {:runs [{:items [{:id "H1"} {:id "H2"} {:id "H3"}]}] :gaps []}
        out (fn [s1 finding]
              (str "CODEX_REVIEW_RESULT: issues\n"
                   "CODEX_REVIEW_FINDING: " finding "\n"
                   "CODEX_REVIEW_PRIOR: H1 | " s1 " | 根拠\n"
                   "CODEX_REVIEW_PRIOR: H2 | resolved | 根拠\n"
                   "CODEX_REVIEW_PRIOR: H3 | unresolved | 根拠\n"))]
    (testing "spec example: H3 and H1 on one finding, both unresolved → judgeable"
      (is (nil? (review-prior-mismatch h (classify-codex-review (out "unresolved" "P0 | a.bb:1 | [prior:H3] [prior:H1] 上書き")))))
      (is (= {:missed 0 :regression 0 :unknown 0 :untagged 0}
             (:new (review-history-breakdown h (classify-codex-review (out "unresolved" "P0 | a.bb:1 | [prior:H3] [prior:H1] 上書き")))))))
    (testing "spec example: same output with H1 resolved → prior-mismatch"
      (is (some #(re-find #"H1 resolved" %)
                (review-prior-mismatch h (classify-codex-review (out "resolved" "P0 | a.bb:1 | [prior:H3] [prior:H1] 上書き"))))))
    (testing "a later tag outside the history → prior-mismatch"
      (is (some #(re-find #"\[prior:H9\] not in the history" %)
                (review-prior-mismatch h (classify-codex-review (out "unresolved" "P0 | a.bb:1 | [prior:H3] [prior:H1] [prior:H9] 上書き"))))))))

(deftest retry-identity-ignores-every-leading-prior-tag
  (with-env ""
    (fn [{:keys [run]}]
      (let [one (blocking-fingerprint run "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P1 | a.bb:1 | [prior:H1] 壊れる\n")
            many (blocking-fingerprint run "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P1 | a.bb:1 | [prior:H1] [prior:H2] 壊れる\n")
            tight (blocking-fingerprint run "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P1 | a.bb:1 | [prior:H3][prior:H1] 壊れる\n")]
        (is (some? one))
        (is (= one many tight) "same defect keeps one retry identity and one retry limit")))))

(deftest unresolved-without-finding-diagnostic-names-the-hn
  (with-env ""
    (fn [{:keys [runs run]}]
      (standard-history! runs)
      (with-redefs [run-string! (fn [& _] "diff --git a/x b/x\n")
                    p/process (fake-review (atom nil)
                                           (str "CODEX_REVIEW_RESULT: issues\n"
                                                "CODEX_REVIEW_FINDING: P2 | a.bb:1 | [prior:H1] 残る\n"
                                                "CODEX_REVIEW_PRIOR: H1 | unresolved | 根拠\n"
                                                "CODEX_REVIEW_PRIOR: H2 | resolved | 根拠\n"
                                                "CODEX_REVIEW_PRIOR: H3 | unresolved | 根拠 " fake-secret "\n"
                                                "CODEX_REVIEW_PRIOR: H4 | resolved | 根拠\n"))]
        (let [r (run-codex-review! (str run) pr {:ticket-id "BOXP-1" :pr-urls [pr] :head head-now :base base-oid})
              d (pr-gate-diagnostic r)]
          (is (false? (:ok? r)))
          (is (= "prior-unresolved-without-finding" (:review-judgment-failure r)))
          (is (= ["H3"] (:review-judgment-ids r)))
          (is (= ["H3"] (:review-judgment-ids (persisted-review-gate r))))
          (is (= ["H3"] (:review-judgment-ids d)))
          (is (str/includes? (:detail d) "(prior-unresolved-without-finding: H3)"))
          (is (not (str/includes? (pr-str d) fake-secret)) "no reviewer text in the diagnostic"))))))

(deftest history-prompt-allows-several-prior-tags
  (with-env ""
    (fn [{:keys [runs run]}]
      (standard-history! runs)
      (let [captured (atom nil)]
        (with-redefs [run-string! (fn [& _] "diff --git a/x b/x\n")
                      p/process (fake-review captured "CODEX_REVIEW_RESULT: clean\n")]
          (run-codex-review! (str run) pr {:ticket-id "BOXP-1" :pr-urls [pr] :head head-now :base base-oid})
          (is (re-find #"\[prior:H2\] \[prior:H5\]" (str (get-in @captured [:opts :in])))
              "the prompt shows how one finding names several earlier Hn"))))))

;; BOXP-1248: continuation history (task-board-review-context spec).
(defn permutations [xs]
  (if (empty? xs) [[]]
      (for [x xs, tail (permutations (remove #{x} xs))] (cons x tail))))

(deftest ordered-valid-summaries
  (with-env ""
    (fn [{:keys [runs]}]
      ;; The last two IDs also exercise the tie-break within a UTC second.
      (let [ids ["20261214T191133Z-a" "20261214T192611Z-a" "20261214T194412Z-a" "20261214T194412Z-b"]
            paths (mapv #(write-run! runs % {:summary {:id %}}) ids)]
        (doseq [order (permutations paths)]
          (with-redefs [fs/list-dir (constantly order)]
            (is (= (rest ids) (map :id (previous-run-summaries "BOXP-1"))))))
        (fs/delete (fs/path (last paths) "summary.edn"))
        (spit (str (fs/path (nth paths 2) "summary.edn")) "{")
        (is (= (take 2 ids) (map :id (previous-run-summaries "BOXP-1"))))))))

(deftest latest-gate-only
  (let [old {:review-gate {:ok? true :checked-pr-heads {pr "fd2c8dd"}}}
        good {:review-gate {:ok? true :checked-pr-heads {pr "bb732b2"}}}
        prompt (continuation-gate-prompt [old good])]
    (is (str/includes? prompt (str pr " @ bb732b2")))
    (is (not (str/includes? prompt "fd2c8dd")))
    (is (str/includes? prompt "head has since changed"))
    (doseq [latest [{:review-gate {:ok? false :checked-pr-heads {pr "bb732b2"}}}
                    {} {:review-gate {:ok? true :checked-pr-heads {}}}]]
      (is (nil? (continuation-gate-prompt [old latest]))))
    (is (nil? (continuation-gate-prompt [])))))

;; BOXP-1243 observed this enumeration order. The previous runner selected
;; 19:26:11 (fd2c8dd) and enumerated a second time for the gate text.
(deftest prompt-shares-one-snapshot
  (with-env ""
    (fn [{:keys [runs]}]
      (let [times ["193324" "191133" "194544" "191654" "192438" "194514" "192234" "194412" "192611"]
            summary (fn [t] {:time t :review-gate
                             {:ok? true :checked-pr-heads {pr (if (neg? (compare t "193324")) "fd2c8dd" "bb732b2")}}})
            dirs (mapv #(write-run! runs (str "20261213T" % "Z-test") {:summary (summary %)}) times)
            expected (mapv summary ["194412" "194514" "194544"])
            calls (atom 0)
            list-dir fs/list-dir]
        (with-redefs [fs/list-dir (fn [dir]
                                    (if (= dir runs)
                                      (do (swap! calls inc) dirs)
                                      (list-dir dir)))]
          (let [prompt (prompt-for :implement "BOXP-1" "In Progress" {} "codex" nil)]
            (is (= 1 @calls))
            (is (str/includes? prompt (str "Previous run summaries:\n" (pr-str expected))))
            (is (str/includes? prompt (str pr " @ bb732b2")))
            (is (not (str/includes? prompt "fd2c8dd")))))))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
