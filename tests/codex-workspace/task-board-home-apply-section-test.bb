#!/usr/bin/env bb
;; 段 2b-2a: the home apply port `section` (Summary / Acceptance Criteria / Context) inside the runner.
;; Expected values come from the vault spec Projects/kohako-home/kanban-board-spec.md
;; (section 段 2b-2a: 操作 section・例). All boards and tickets here are synthetic.
(require '[clojure.test :refer [deftest is testing run-tests]] '[clojure.string :as str] '[babashka.fs :as fs]
         '[cheshire.core :as json])
(System/setProperty "babashka.file" "/tmp/load-runner.bb")
(load-file "docker/codex-workspace/task-board/task_board_runner.bb")
(load-file "docker/codex-workspace/task-board/home_apply.bb")

(defn card [n title & [extra]]
  (str "- [ ] [[Tickets/BOXP-" n "|BOXP-" n ": " title "]] #ticket status::ready priority::medium"
       (or extra " rev::r1")))
(def A (card 7001 "合成の票"))
(def B (card 7002 "合成の二"))

(defn board [& {:keys [backlog ready]}]
  (vec (concat ["---" "" "kanban-plugin: board" "" "---" "" "## Backlog" ""] backlog
               ["" "" "## Ready" ""] ready
               ["" "" "## In Progress" "" "" "## Done" "" "" "%% kanban:settings" "```" "{\"kanban-plugin\":\"board\"}" "```" "%%"])))

(def head ["---" "id: BOXP-7001" "status: ready" "priority: medium" "board_rev: r1" "---" "# BOXP-7001: 合成の票" ""])
(def tail ["## Notes" "" "- 2026-01-01: 前のメモ"])
(defn ticket
  "The spec example ticket; :summary/:ac/:context are the body lines (nil = no such heading)."
  [& {:keys [summary ac context] :or {summary ["合成"] ac ["- [ ] 合成の条件"] context []}}]
  (vec (concat head
               (when summary (concat ["## Summary" ""] summary [""]))
               (when ac (concat ["## Acceptance Criteria" ""] ac [""]))
               (when context (concat ["## Context" ""] context (when (seq context) [""])))
               tail)))

(def base {:op_id "op-s000001" :op "section" :ticket "BOXP-7001" :lane "Ready" :line A})
(defn section [b t req] (home-apply/section {:board b :ticket t :date "2026-12-04"} (merge base req)))
(defn pick [r] (select-keys r [:result :reason]))
(def mark "- 2026-12-04: kohako-home op:op-s000001 節を編集: ")

;; The spec's 「節の内容」, written independently of the implementation (the BFF rule).
(defn body-of [lines name]
  (let [lines (vec lines)
        start (inc (.indexOf lines (str "## " name)))
        end (or (first (filter #(str/starts-with? (nth lines %) "## ") (range start (count lines)))) (count lines))]
    (str/trim (str/join "\n" (subvec lines start end)))))

;; ---------------------------------------------------------------------------
;; 例（合成の票）

(deftest spec-example-table
  (let [b (board :ready [A B]) t (ticket)]
    (testing "Summary rewritten with a blank line inside"
      (let [r (section b t {:section "Summary" :from "合成" :to "合成の要約\n\n- 箇条"})]
        (is (= :applied (:result r)))
        (is (nil? (:board r)) "the board is not written")
        (is (= (vec (concat head ["## Summary" "" "合成の要約" "" "- 箇条" ""
                                  "## Acceptance Criteria" "" "- [ ] 合成の条件" ""
                                  "## Context" ""] tail [(str mark "Summary")]))
               (:ticket r)))))
    (testing "empty Context gets text"
      (let [r (section b t {:section "Context" :from "" :to "背景の文"})]
        (is (= :applied (:result r)))
        (is (= "背景の文" (body-of (:ticket r) "Context")))
        (is (= ["## Context" "" "背景の文" "" "## Notes"]
               (let [v (:ticket r) i (.indexOf v "## Context")] (subvec v i (+ i 5)))))))
    (testing "Summary cleared"
      (let [r (section b t {:section "Summary" :from "合成" :to ""})]
        (is (= :applied (:result r)))
        (is (= ["## Summary" "" "## Acceptance Criteria"]
               (let [v (:ticket r) i (.indexOf v "## Summary")] (subvec v i (+ i 3)))))))
    (testing "to that trims to from is no_change"
      (is (= {:result :rejected :reason "no_change"}
             (home-apply/validate (merge base {:section "Summary" :from "合成" :to "  合成  \n\n"})))))
    (testing "seen content is old"
      (let [r (section b t {:section "Summary" :from "古い要約" :to "新しい"})]
        (is (= {:result :conflict :reason "changed"} (pick r)))
        (is (nil? (:ticket r))) (is (nil? (:board r)))))
    (testing "sections that are not written"
      (doseq [s ["Plan" "Notes" "Conditions" "summary" nil]]
        (is (= {:result :rejected :reason "bad_section"}
               (home-apply/validate (merge base {:section s :from "" :to "x"})))
            (pr-str s))))
    (testing "heading lines and the op mark are refused"
      (doseq [bad ["## 新しい節" "    ## 前後の空白を除くと見出し" "前\n# BOXP-7001: 偽" "   ## 字下げ" "a\n#\nb" "a\n##\tタブ" "kohako-home op:x"]]
        (is (= {:result :rejected :reason "bad_value"}
               (home-apply/validate (merge base {:section "Summary" :from "合成" :to bad})))
            bad)))
    (testing "smaller headings and tags are fine"
      (doseq [good ["### 小見出し" "#タグ" "a\n    ## コードの字下げ（4 個）" "a\tb"]]
        (is (nil? (home-apply/validate (merge base {:section "Summary" :from "合成" :to good}))) good)
        (is (= :applied (:result (section b t {:section "Summary" :from "合成" :to good}))) good)))
    (testing "missing or doubled heading"
      (is (= {:result :conflict :reason "section_not_found"}
             (pick (section b (ticket :context nil) {:section "Context" :from "" :to "x"}))))
      (let [t2 (vec (concat head ["## Summary" "" "合成" "" "## Summary" "" "二つ目" ""] tail))]
        (is (= {:result :conflict :reason "section_not_found"}
               (pick (section b t2 {:section "Summary" :from "合成" :to "x"}))))))
    (testing "In Progress is lane_locked"
      (is (= {:result :rejected :reason "lane_locked"}
             (home-apply/validate (merge base {:lane "In Progress" :section "Summary" :from "合成" :to "x"})))))
    (testing "rev-less card is held revision"
      (let [legacy (card 7001 "合成の票" "")]
        (is (= {:result :held :reason "revision"}
               (pick (section (board :ready [legacy B]) t {:line legacy :section "Summary" :from "合成" :to "x"}))))))
    (testing "line_not_found / duplicate_cards as in edit"
      (is (= {:result :conflict :reason "line_not_found"}
             (pick (section b t {:line (str/replace A "rev::r1" "rev::r0") :section "Summary" :from "合成" :to "x"}))))
      (is (= {:result :held :reason "duplicate_cards"}
             (pick (section (board :backlog [A] :ready [A B]) t {:section "Summary" :from "合成" :to "x"})))))
    (testing "retry: the op mark already in Notes writes nothing"
      (let [t-done (conj (ticket :summary ["x"]) (str mark "Summary"))
            r (section b t-done {:section "Summary" :from "合成" :to "x"})]
        (is (= :applied (:result r)))
        (is (nil? (:ticket r))) (is (nil? (:board r)))))))

(deftest shape-limits
  (let [ok (merge base {:section "Context" :from ""})]
    (is (nil? (home-apply/validate (assoc ok :to (apply str (repeat 8000 "あ"))))))
    (is (= "bad_value" (:reason (home-apply/validate (assoc ok :to (apply str (repeat 8001 "あ")))))))
    (is (= "bad_value" (:reason (home-apply/validate (assoc ok :to "a\r\nb")))))
    (is (= "bad_value" (:reason (home-apply/validate (assoc ok :to "a\u0007b")))))
    (is (= "bad_from" (:reason (home-apply/validate (assoc ok :from "a\rb" :to "x")))))
    (is (= "bad_from" (:reason (home-apply/validate (assoc ok :from (apply str (repeat 8001 "a")) :to "x")))))
    (is (= "bad_from" (:reason (home-apply/validate (assoc ok :from nil :to "x")))))
    (is (= "bad_value" (:reason (home-apply/validate (assoc ok :to nil)))))
    (is (= "bad_ticket" (:reason (home-apply/validate (assoc ok :ticket "X-1" :to "x")))))
    (is (= "lane_locked" (:reason (home-apply/validate (assoc ok :lane "Waiting" :to "x")))))))

;; ---------------------------------------------------------------------------
;; Enumeration: every section × every current content × seen content × new content.
;; Invariants (spec 検証の方針): applied changes only that section's body to the trimmed `to`,
;; every other line outside it and every other section body stays; non-applied writes nothing.

(deftest enumerate-sections
  (let [contents [[] ["合成"] ["一" "" "二"] ["  字下げ"] ["### 小" "本文"]]
        tos ["" "合成" "新しい\n\n- 箇条" "  前後  \n" "### 小\n本文"]
        b (board :ready [A B])
        n (atom 0)]
    (doseq [sec ["Summary" "Acceptance Criteria" "Context"]
            cur contents
            seen (map #(str/trim (str/join "\n" %)) contents)
            to tos]
      (let [t (case sec
                "Summary" (ticket :summary cur)
                "Acceptance Criteria" (ticket :ac cur)
                "Context" (ticket :context cur))
            req {:section sec :from seen :to to}
            invalid (home-apply/validate (merge base req))
            r (when-not invalid (section b t req))
            others (remove #{sec} ["Summary" "Acceptance Criteria" "Context" "Notes"])]
        (swap! n inc)
        (cond
          invalid (is (= "no_change" (:reason invalid)) (pr-str req))
          (not= seen (body-of t sec)) (is (and (= :conflict (:result r)) (nil? (:ticket r))) (pr-str req))
          :else
          (let [t2 (:ticket r)]
            (is (= :applied (:result r)) (pr-str req))
            (is (= (str/trim to) (body-of t2 sec)) (pr-str req))
            (doseq [o others] (is (= (body-of t o) (body-of (butlast t2) o)) (pr-str [req o])))
            (is (= (str mark sec) (last t2)))
            (is (= (take (inc (.indexOf t (str "## " sec))) t)
                   (take (inc (.indexOf t (str "## " sec))) t2))
                "lines up to the heading stay")
            (is (nil? (:board r)))))))
    (is (= (* 3 5 5 5) @n))))

;; ---------------------------------------------------------------------------
;; Runner effects on a synthetic vault (real files, runner locks)

(def token "tok-0123456789abcdef")
(defn req [body]
  {:request-method :post :uri "/apply" :headers {"authorization" (str "Bearer " token)}
   :body (java.io.ByteArrayInputStream. (.getBytes (json/generate-string body) "UTF-8"))})

(deftest runner-section-on-synthetic-vault
  (let [dir (fs/create-temp-dir) vault-dir (str dir)
        board-file (str (fs/path dir "Boards" "Task Board.md"))
        t-file (str (fs/path dir "Tickets" "BOXP-7001.md"))
        b (board :ready [A B])]
    (fs/create-dirs (fs/path dir "Boards")) (fs/create-dirs (fs/path dir "Tickets"))
    (spit board-file (str (str/join "\n" b) "\n"))
    (spit t-file (str (str/join "\n" (ticket)) "\n"))
    (with-redefs [vault (constantly vault-dir) today (constantly "2026-12-04")]
      (let [h (home-apply/handler (home-apply-env token (str (fs/path dir "ledger" "ops.jsonl"))))
            post (fn [body] (let [r (h (req body))] (assoc (json/parse-string (:body r) true) :status (:status r))))
            bf (slurp board-file)]
        (is (= {:op_id "op-s000001" :result "applied" :replayed false :status 200}
               (post (merge base {:section "Summary" :from "合成" :to "秘密の要約"}))))
        (is (= bf (slurp board-file)) "the board is not written")
        (is (str/includes? (slurp t-file) "## Summary\n\n秘密の要約\n\n## Acceptance Criteria"))
        (is (str/ends-with? (slurp t-file) "kohako-home op:op-s000001 節を編集: Summary\n"))
        (testing "ledger keeps ticket and section, not contents"
          (let [l (slurp (str (fs/path dir "ledger" "ops.jsonl")))]
            (is (str/includes? l "\"section\":\"Summary\""))
            (is (not (str/includes? l "秘密")))))
        (testing "a ticket conflict copy holds it"
          (spit (str (fs/path dir "Tickets" "BOXP-7001 (Conflicted copy).md")) "写し")
          (let [tf (slurp t-file)]
            (is (= {:result "held" :reason "conflict_copy"}
                   (select-keys (post (merge base {:op_id "op-s000002" :section "Summary" :from "秘密の要約" :to "y"})) [:result :reason])))
            (is (= tf (slurp t-file))))
          (fs/delete (fs/path dir "Tickets" "BOXP-7001 (Conflicted copy).md")))
        (testing "missing ticket file is rejected"
          (is (= "no_ticket" (:reason (post (merge base {:op_id "op-s000003" :ticket "BOXP-7999" :section "Summary" :from "" :to "x"}))))))
        (testing "a failed ticket write is 500 and leaves nothing; the same op id then applies once"
          (let [body (merge base {:op_id "op-s000004" :section "Context" :from "" :to "背景"})
                tf (slurp t-file)]
            (with-redefs [write-lines! (fn [_ _] (throw (ex-info "disk" {})))]
              (is (= 500 (:status (post body)))))
            (is (= tf (slurp t-file)))
            (is (= "applied" (:result (post body))))
            (is (str/includes? (slurp t-file) "## Context\n\n背景\n\n## Notes"))
            (is (= 1 (count (re-seq #"op:op-s000004" (slurp t-file)))))))))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
