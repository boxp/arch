#!/usr/bin/env bb
;; BOXP-951: the wording that decides what stops a release in the PR gate codex
;; review is versioned (v1 = wording until 2026-12-03, v3 = adopted after the
;; comparison), switchable by configuration, and recorded per review.
;; Expected values come from Projects/task-board-review-stop-criteria/spec.md
;; (Obsidian vault), not from the implementation. All data is synthetic.
(require '[clojure.test :refer [deftest is testing run-tests]] '[clojure.string :as str]
         '[babashka.fs :as fs] '[babashka.process :as p] '[cheshire.core :as json])
(System/setProperty "babashka.file" "/tmp/load-runner.bb")
(load-file "docker/codex-workspace/task-board/task_board_runner.bb")

(def pr "https://github.com/example/project/pull/7")
(def v3-fixture "tests/codex-workspace/fixtures/review-criteria-v3.txt")
(def v3-text (slurp v3-fixture))
;; sha256 of the wording the comparison verified (spec, "文面の正本").
(def v3-sha256 "310bb741ca49de8b5728655267345578b8ee880e416359a06d75664d3498a4d8")

;; The v1 prompt head, copied from the runner as it was before this change
;; (main 4d7c5293, run-codex-review!). Rule 3: with v1 nothing may differ.
(def v1-head
  (str "CODEX_REVIEW_GATE\n"
       "Review this GitHub PR diff for actionable bugs, regressions, missing tests, or acceptance-criteria gaps.\n"
       "Severity policy: P0 is a critical safety problem (secret/credential leakage, data loss, destructive or irreversible operation, security hole); always blocking.\n"
       "P1 is a concrete defect in this diff with real impact and reproducible evidence (wrong behavior, regression, broken required test, unmet acceptance criterion); blocking.\n"
       "P2 is an improvement worth considering, not blocking. P3 / nit is style, naming, wording or optional cleanup, not blocking.\n"
       "Do not inflate severity: a hypothetical future risk, a preference, or a re-worded P2 is not a P1.\n"
       "Exactly one CODEX_REVIEW_RESULT line must appear."))
(def v1-context-sentence
  "This context does not lower the severity policy: P0 stays always blocking and a concrete P1 defect stays blocking even if the ticket records it as known or out of scope.\n")
(def v3-context-sentence
  "This context does not lower an S1-S4 defect: it stays P0 even if the ticket records it as known or out of scope. For other defects, a limit the ticket or spec records, with a way to notice it, is P2.\n")
(def format-tail
  ;; BOXP-935 (review history, spec rule 8) adds CODEX_REVIEW_PRIOR lines to the
  ;; output contract of both versions; the policy text itself is unchanged.
  "Output nothing else: no prose, headings, or bullet lines outside those CODEX_REVIEW_FINDING, CODEX_REVIEW_UNVERIFIED and CODEX_REVIEW_PRIOR lines.\n\n")

(defn sha256 [s]
  (let [d (.digest (java.security.MessageDigest/getInstance "SHA-256") (.getBytes ^String s "UTF-8"))]
    (apply str (map #(format "%02x" %) d))))

(def real-env env)
(defn env-with [value]
  (fn [k default] (if (= k "CODEX_TASK_BOARD_REVIEW_CRITERIA") (or value default) (real-env k default))))

(defn review!
  "Runs run-codex-review! with a fake codex and a fake gh. `visibility` is what
  `gh repo view` prints, or :fail. Returns {:result :prompt :run :gh-calls}."
  [criteria-env visibility output]
  ;; BOXP-935: an isolated runs/<ticket>/<run> tree, so the review history of
  ;; spec rule 8 never scans unrelated directories next to a bare temp dir.
  (let [run (doto (fs/path (fs/create-temp-dir) "BOXP-1" "run") fs/create-dirs)
        captured (atom nil)
        gh-calls (atom [])]
    (with-redefs [env (env-with criteria-env)
                  run-string! (fn [cmd & _]
                                (swap! gh-calls conj cmd)
                                (cond
                                  (= ["gh" "pr" "diff"] (take 3 cmd)) "diff --git a/x b/x\n"
                                  (= ["gh" "repo" "view"] (take 3 cmd))
                                  (if (= :fail visibility) (throw (ex-info "gh failed" {})) (str visibility "\n"))
                                  :else (throw (ex-info (str "unexpected command " cmd) {}))))
                  p/process (fn [cmd opts]
                              (reset! captured {:cmd cmd :opts opts})
                              (spit (second (drop-while #(not= "--output-last-message" %) cmd)) output)
                              (delay {:exit 0 :out "" :err ""}))]
      (let [r (run-codex-review! (str run) pr)]
        {:result r :prompt (get-in @captured [:opts :in]) :run run :gh-calls @gh-calls}))))

(def clean "CODEX_REVIEW_RESULT: clean\n")

(deftest version-selection
  (testing "rule 2: no value or a blank value selects v3"
    (is (= "v3" (codex-review-criteria nil)))
    (is (= "v3" (codex-review-criteria "")))
    (is (= "v3" (codex-review-criteria "  ")))
    (is (= "v3" (codex-review-criteria "v3"))))
  (testing "rule 3: v1 is selected by configuration"
    (is (= "v1" (codex-review-criteria "v1"))))
  (testing "rule 4 / example 3: an unreadable value is v1; case and blanks are ignored"
    (is (= "v1" (codex-review-criteria "v2")))
    (is (= "v1" (codex-review-criteria " V1 ")))
    (is (= "v1" (codex-review-criteria "latest")))
    (is (= "v3" (codex-review-criteria " V3\n")))))

(deftest v3-wording-is-the-verified-file
  (testing "rule 5: the fixture is the file the comparison verified"
    (is (= v3-sha256 (sha256 v3-text))))
  (testing "rule 5 / example 1: the default prompt carries it unchanged"
    (let [{:keys [prompt result]} (review! nil "PUBLIC" clean)]
      (is (str/starts-with? prompt (str "CODEX_REVIEW_GATE\n" v3-text "Exactly one CODEX_REVIEW_RESULT line must appear.")))
      (is (not (str/includes? prompt "Severity policy: P0 is a critical safety problem")))
      (is (= "v3" (:review-criteria result))))))

(deftest v1-prompt-is-unchanged
  (testing "rule 3 / example 2: with v1 the prompt is the one from before this change"
    (let [{:keys [prompt result gh-calls]} (review! "v1" "PRIVATE" clean)]
      (is (str/starts-with? prompt v1-head))
      (is (str/includes? prompt (str format-tail "PR: " pr "\n\nTASK CONTEXT: unavailable")))
      (is (not (str/includes? prompt "Repository visibility:")))
      (is (not (str/includes? prompt "S1 credentials")))
      (is (not-any? #(= ["gh" "repo" "view"] (take 3 %)) gh-calls))
      (is (= "v1" (:review-criteria result)))))
  (testing "example 3: an unreadable value gives the v1 prompt"
    (let [{:keys [prompt result]} (review! "v2" "PUBLIC" clean)]
      (is (str/starts-with? prompt v1-head))
      (is (= "v1" (:review-criteria result))))))

(deftest repository-visibility-line
  (testing "rule 6 / examples 4-5: the line follows the PR line"
    (is (str/includes? (:prompt (review! nil "PUBLIC" clean))
                       (str format-tail "PR: " pr "\nRepository visibility: public\n\nTASK CONTEXT")))
    (is (str/includes? (:prompt (review! nil "PRIVATE" clean))
                       (str format-tail "PR: " pr "\nRepository visibility: private\n\nTASK CONTEXT")))
    (is (= "example/project" (repo-from-pr-url pr))))
  (testing "rule 6 / example 6: no line when it is not known (the wording then treats it as public)"
    (doseq [v [:fail "INTERNAL" "" "diff --git a/x b/x"]]
      (let [prompt (:prompt (review! nil v clean))]
        (is (nil? (re-find #"(?m)^Repository visibility:" prompt)) (str v))
        (is (str/includes? prompt (str format-tail "PR: " pr "\n\nTASK CONTEXT")) (str v))))))

(deftest context-sentence-follows-the-version
  (let [ctx {:ticket-id "BOXP-1" :core "# BOXP-1: t" :pr-url pr :pr-urls [pr] :refs [] :unavailable []}]
    (testing "rule 7"
      (let [v1 (review-context-prompt ctx "v1")
            v3 (review-context-prompt ctx "v3")]
        (is (str/includes? v1 v1-context-sentence))
        (is (not (str/includes? v1 "S1-S4")))
        (is (str/includes? v3 v3-context-sentence))
        (is (not (str/includes? v3 "does not lower the severity policy")))
        (is (= (str/replace v1 v1-context-sentence "") (str/replace v3 v3-context-sentence "")))))
    (testing "one argument keeps following the configured version"
      (with-redefs [env (env-with "v1")]
        (is (str/includes? (review-context-prompt ctx) v1-context-sentence)))
      (with-redefs [env (env-with nil)]
        (is (str/includes? (review-context-prompt ctx) v3-context-sentence))))))

(deftest version-is-recorded
  (testing "rule 8 / example 9: usage artifact and persisted gate result"
    (doseq [[value expected] [[nil "v3"] ["v1" "v1"]]]
      (let [{:keys [result run]} (review! value "PUBLIC" clean)
            usage (first (filter #(str/ends-with? (str %) "-usage.jsonl") (fs/list-dir run)))
            record (json/parse-string (first (str/split-lines (slurp (str usage)))) true)]
        (is (= expected (:criteria record)))
        (is (= expected (:review-criteria result)))
        (is (= expected (:review-criteria (persisted-review-gate result))))))))

(deftest judgment-is-not-changed
  (testing "example 7: P2 with detect/fix passes and is kept"
    (let [{:keys [result]} (review! nil "PUBLIC" "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P2 | a.bb:1 | detect: x fix: y\n")]
      (is (:ok? result))
      (is (= 1 (get-in result [:low-priority-findings :count])))))
  (testing "rule 9 / example 8: a P1 line without reach still stops; nothing is lowered"
    (let [{:keys [result]} (review! nil "PUBLIC" "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P1 | a.bb:1 | no fields here\n")]
      (is (false? (:ok? result)))
      (is (= :findings (:failure-kind result)))
      (is (= 1 (get-in result [:blocking-findings :count])))
      (is (= "v3" (:review-criteria result)))))
  (testing "an S1 P0 stops in both versions"
    (doseq [value [nil "v1"]]
      (is (false? (:ok? (:result (review! value "PRIVATE" "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P0 | a.bb:1 | reach: r impact: i why-now: w\n"))))))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (pos? (+ fail error)) 1 0)))
