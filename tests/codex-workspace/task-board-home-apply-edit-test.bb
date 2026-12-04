#!/usr/bin/env bb
;; 段 2b-1: the home apply port `edit` (title / priority) inside the runner.
;; Expected values come from the vault spec Projects/kohako-home/kanban-board-spec.md
;; (section 段 2b-1: 操作 edit・例). All boards and tickets here are synthetic.
(require '[clojure.test :refer [deftest is testing run-tests]] '[clojure.string :as str] '[babashka.fs :as fs]
         '[cheshire.core :as json])
(System/setProperty "babashka.file" "/tmp/load-runner.bb")
(load-file "docker/codex-workspace/task-board/task_board_runner.bb")
(load-file "docker/codex-workspace/task-board/home_apply.bb")

(defn card [n title & [pri extra]]
  (str "- [ ] [[Tickets/BOXP-" n "|BOXP-" n ": " title "]] #ticket status::ready priority::" (or pri "medium")
       " rev::r1" (when extra (str " " extra))))
(def A (card 7001 "合成の票"))
(def B (card 7002 "合成の二"))

(defn board [& {:keys [backlog ready progress]}]
  (vec (concat ["---" "" "kanban-plugin: board" "" "---" "" "## Backlog" ""] backlog
               ["" "" "## Ready" ""] ready
               ["" "" "## In Progress" ""] progress
               ["" "" "## Done" "" "" "***" "" "## Archive" "" (card 7001 "合成の票" "low") ""
                "%% kanban:settings" "```" "{\"kanban-plugin\":\"board\"}" "```" "%%"])))

(defn ticket [& {:keys [pri title notes] :or {pri "medium" title "合成の票"}}]
  (vec (concat ["---" "id: BOXP-7001" "status: ready" (str "priority: " pri) "board_rev: r1" "---"
                (str "# BOXP-7001: " title) "" "## Summary" "" "合成" "" "## Notes" "" "- 2026-01-01: 前のメモ"]
               notes)))

(def base {:op_id "op-e000001" :op "edit" :ticket "BOXP-7001" :lane "Ready" :line A})
(defn edit [b t req] (home-apply/edit {:board b :ticket t :date "2026-12-04"} (merge base req)))

(defn changed-lines [before after]
  (vec (keep-indexed (fn [i l] (when (not= l (nth after i)) i)) before)))

;; ---------------------------------------------------------------------------
;; 例（合成の盤・票）

(deftest spec-example-table
  (let [b (board :ready [A B]) t (ticket)]
    (testing "priority medium -> high"
      (let [r (edit b t {:field "priority" :from "medium" :to "high"})
            i (.indexOf b A)]
        (is (= :applied (:result r)))
        (is (= (str/replace A "priority::medium" "priority::high") (nth (:board r) i)) "rev:: stays")
        (is (= [i] (changed-lines b (:board r))) "only that line of the board")
        (is (= "priority: high" (nth (:ticket r) 3)))
        (is (= (conj (assoc t 3 "priority: high") "- 2026-12-04: kohako-home op:op-e000001 優先度: medium → high")
               (:ticket r)))))
    (testing "title with ] is escaped on the card only"
      (let [r (edit b t {:field "title" :from "合成の票" :to "合成の票 [改]"})
            i (.indexOf b A)]
        (is (= :applied (:result r)))
        (is (= "- [ ] [[Tickets/BOXP-7001|BOXP-7001: 合成の票 [改\\]]] #ticket status::ready priority::medium rev::r1"
               (nth (:board r) i)))
        (is (= [i] (changed-lines b (:board r))))
        (is (= (conj (assoc t 6 "# BOXP-7001: 合成の票 [改]")
                     "- 2026-12-04: kohako-home op:op-e000001 題名: 「合成の票」→「合成の票 [改]」")
               (:ticket r)))))
    (testing "seen value is old"
      (let [r (edit b t {:field "priority" :from "low" :to "high"})]
        (is (= {:result :conflict :reason "changed"} (select-keys r [:result :reason])))
        (is (nil? (:board r))) (is (nil? (:ticket r)))))
    (testing "ticket alone changed (card still medium)"
      (is (= :conflict (:result (edit b (ticket :pri "high") {:field "priority" :from "medium" :to "low"})))))
    (testing "card alone changed (ticket still medium)"
      (let [b2 (board :ready [(card 7001 "合成の票" "high") B])]
        (is (= :conflict (:result (edit b2 t {:line (card 7001 "合成の票" "high") :field "priority" :from "high" :to "low"}))))))
    (testing "title differs between card and heading"
      (is (= :conflict (:result (edit b (ticket :title "別の題") {:field "title" :from "合成の票" :to "新しい"})))))
    (testing "line seen before rev changed"
      (is (= {:result :conflict :reason "line_not_found"}
             (select-keys (edit b t {:line (str/replace A "rev::r1" "rev::r0") :field "priority" :from "medium" :to "high"})
                          [:result :reason]))))
    (testing "line of another ticket"
      (is (= :conflict (:result (edit b t {:line B :field "priority" :from "medium" :to "high"})))))
    (testing "line in another lane than seen"
      (is (= :conflict (:result (edit b t {:lane "Backlog" :field "priority" :from "medium" :to "high"})))))
    (testing "duplicate cards outside Archive"
      (let [b2 (board :backlog [(card 7001 "合成の票" "low")] :ready [A B])]
        (is (= {:result :held :reason "duplicate_cards"}
               (select-keys (edit b2 t {:field "priority" :from "medium" :to "high"}) [:result :reason])))))
    (testing "the Archive copy alone does not hold"
      (is (= :applied (:result (edit b t {:field "priority" :from "medium" :to "low"})))))
    (testing "two headings: conflict, nothing written"
      (is (= :conflict (:result (edit b (conj (ticket) "# BOXP-7001: 合成の票") {:field "title" :from "合成の票" :to "新"})))))))

(deftest validate-edit-shapes
  (let [ok (merge base {:field "priority" :from "medium" :to "high"})
        reason #(:reason (home-apply/validate %))]
    (is (nil? (home-apply/validate ok)))
    (is (nil? (home-apply/validate (assoc ok :field "title" :from "a" :to (apply str (repeat 120 "題"))))))
    (is (nil? (home-apply/validate (assoc ok :field "title" :from "a" :to (apply str (repeat 120 "😀")))))) "120 code points, as the BFF counts"
    (doseq [lane ["Draft" "Backlog" "Ready" "Blocked" "Done"]]
      (is (nil? (home-apply/validate (assoc ok :lane lane))) lane))
    (is (= "lane_locked" (reason (assoc ok :lane "In Progress"))))
    (is (= "lane_locked" (reason (assoc ok :lane "Waiting"))))
    (is (= "bad_lane" (reason (assoc ok :lane "Archive"))))
    (is (= "bad_value" (reason (assoc ok :to "urgent"))))
    (is (= "bad_value" (reason (assoc ok :to "High"))))
    (is (= "no_change" (reason (assoc ok :to "medium"))))
    (is (= "bad_field" (reason (assoc ok :field "assignee"))))
    (is (= "bad_ticket" (reason (assoc ok :ticket "BOXP-1/../x"))))
    (is (= "bad_line" (reason (assoc ok :line "a\nb"))))
    (is (= "bad_from" (reason (assoc ok :from nil))))
    (is (= "bad_from" (reason (assoc ok :from "a\nb"))))
    (is (= "bad_from" (reason (assoc ok :from (apply str (repeat 201 "a"))))))
    (let [t (assoc ok :field "title" :from "a")]
      (doseq [bad ["" " " " 前に空白" "後に空白 " "改\n行" "タブ\tあり" (apply str (repeat 121 "題"))
                   ;; 題名に入れない書式: 札の形 `::` は名前を問わず全部、リンクを崩す [[ ]] |
                   "合成 rev::r9" "a::b" "x status::ready" "新しい::" "a [[b" "a ]] b" "a | b"]]
        (is (= "bad_value" (reason (assoc t :to bad))) (pr-str bad))))))

;; ---------------------------------------------------------------------------
;; 検証の方針（段 2b-1）: every combination of current values x seen value x new value.

(deftest enumerate-priority-combinations
  (let [vals ["critical" "high" "medium" "low"]]
    (doseq [card-v vals ticket-v vals from vals to vals
            :when (not= from to)
            :let [line (card 7001 "合成の票" card-v)
                  b (board :ready [line B]) t (ticket :pri ticket-v)
                  r (edit b t {:line line :field "priority" :from from :to to})]]
      (if (and (= card-v from) (= ticket-v from))
        (do (is (= :applied (:result r)))
            (is (= [(.indexOf b line)] (changed-lines b (:board r))))
            (is (= (str/replace line (str "priority::" from) (str "priority::" to)) (nth (:board r) (.indexOf b line))))
            (is (= (count t) (dec (count (:ticket r)))) "one Notes line added")
            (is (= [3] (changed-lines t (pop (:ticket r))))))
        (do (is (= :conflict (:result r)) [card-v ticket-v from to])
            (is (nil? (:board r))) (is (nil? (:ticket r))))))))

(deftest enumerate-title-combinations
  (let [titles ["合成" "合成 [x]" "a\\b" "a|b"]
        enc (fn [s] (-> s (str/replace "\\" "\\\\") (str/replace "]" "\\]")))]
    (doseq [card-v titles head-v titles from titles to titles
            :when (not= from to)
            :let [line (card 7001 (enc card-v))
                  b (board :ready [line B]) t (ticket :title head-v)
                  r (edit b t {:line line :field "title" :from from :to to})]]
      (if (and (= card-v from) (= head-v from))
        (do (is (= :applied (:result r)) [card-v head-v from to])
            (is (= [(.indexOf b line)] (changed-lines b (:board r))))
            (is (= (card 7001 (enc to)) (nth (:board r) (.indexOf b line))))
            (is (= (str "# BOXP-7001: " to) (nth (:ticket r) 6)))
            (is (= [6] (changed-lines t (pop (:ticket r))))))
        (do (is (= :conflict (:result r)) [card-v head-v from to])
            (is (nil? (:board r))) (is (nil? (:ticket r))))))))

;; ---------------------------------------------------------------------------
;; やり直し: the ticket was written (Notes carry the op mark) but the board was not.

(deftest retry-after-partial-write
  (let [b (board :ready [A B])
        mark "- 2026-12-04: kohako-home op:op-e000001 優先度: medium → high"
        t-done (conj (assoc (ticket) 3 "priority: high") mark)
        req {:field "priority" :from "medium" :to "high"}]
    (testing "board still shows from: write the board only"
      (let [r (edit b t-done req)]
        (is (= :applied (:result r)))
        (is (nil? (:ticket r)) "the ticket is not written again")
        (is (= (str/replace A "priority::medium" "priority::high") (nth (:board r) (.indexOf b A))))))
    (testing "board already shows to: nothing to write"
      (let [b2 (board :ready [(str/replace A "priority::medium" "priority::high") B])
            r (edit b2 t-done req)]
        (is (= :applied (:result r)))
        (is (nil? (:board r))) (is (nil? (:ticket r)))))
    (testing "board shows something else: conflict"
      (let [b3 (board :ready [(str/replace A "priority::medium" "priority::low") B])]
        (is (= :conflict (:result (edit b3 t-done req))))))))

;; ---------------------------------------------------------------------------
;; Runner effects on a synthetic vault (real files, runner locks)

(def token "tok-0123456789abcdef")
(defn req [body]
  {:request-method :post :uri "/apply" :headers {"authorization" (str "Bearer " token)}
   :body (java.io.ByteArrayInputStream. (.getBytes (json/generate-string body) "UTF-8"))})

(deftest runner-edit-on-synthetic-vault
  (let [dir (fs/create-temp-dir) vault-dir (str dir)
        board-file (str (fs/path dir "Boards" "Task Board.md"))
        t-file (str (fs/path dir "Tickets" "BOXP-7001.md"))
        b (board :ready [A B])]
    (fs/create-dirs (fs/path dir "Boards")) (fs/create-dirs (fs/path dir "Tickets"))
    (spit board-file (str (str/join "\n" b) "\n"))
    (spit t-file (str (str/join "\n" (ticket)) "\n"))
    (with-redefs [vault (constantly vault-dir) today (constantly "2026-12-04")]
      (let [h (home-apply/handler (home-apply-env token (str (fs/path dir "ledger" "ops.jsonl"))))
            post (fn [body] (let [r (h (req body))] (assoc (json/parse-string (:body r) true) :status (:status r))))]
        (is (= {:op_id "op-e000001" :result "applied" :replayed false :status 200}
               (post (merge base {:field "priority" :from "medium" :to "high"}))))
        (is (str/includes? (slurp board-file) (str/replace A "priority::medium" "priority::high")))
        (is (str/includes? (slurp t-file) "\npriority: high\n"))
        (is (str/ends-with? (slurp t-file) "kohako-home op:op-e000001 優先度: medium → high\n"))
        (testing "ledger keeps ticket and field, not values"
          (let [l (slurp (str (fs/path dir "ledger" "ops.jsonl")))]
            (is (str/includes? l "\"field\":\"priority\""))
            (is (not (str/includes? l "medium")))))
        (testing "rejected is 400 and writes nothing"
          (let [bf (slurp board-file) tf (slurp t-file)]
            (is (= 400 (:status (post (merge base {:op_id "op-e000002" :lane "In Progress" :field "priority" :from "high" :to "low"})))))
            (is (= [bf tf] [(slurp board-file) (slurp t-file)]))))
        (testing "missing ticket file is rejected"
          (is (= "no_ticket" (:reason (post (merge base {:op_id "op-e000003" :ticket "BOXP-7999" :field "priority" :from "medium" :to "high"}))))))
        (testing "a ticket conflict copy holds the edit"
          (spit (str (fs/path dir "Tickets" "BOXP-7001 (Conflicted copy).md")) "写し")
          (let [bf (slurp board-file) tf (slurp t-file)
                line (str/replace A "priority::medium" "priority::high")]
            (is (= {:result "held" :reason "conflict_copy"}
                   (select-keys (post (merge base {:op_id "op-e000004" :line line :field "priority" :from "high" :to "low"})) [:result :reason])))
            (is (= [bf tf] [(slurp board-file) (slurp t-file)])))
          (fs/delete (fs/path dir "Tickets" "BOXP-7001 (Conflicted copy).md")))
        (testing "a board conflict copy holds the edit"
          (spit (str (fs/path dir "Boards" "Task Board (Conflicted copy pc 202612040900).md")) "写し")
          (let [line (str/replace A "priority::medium" "priority::high")]
            (is (= "held" (:result (post (merge base {:op_id "op-e000005" :line line :field "priority" :from "high" :to "low"}))))))
          (fs/delete (fs/path dir "Boards" "Task Board (Conflicted copy pc 202612040900).md")))
        (testing "a failed board write is 500; the same op id then writes the board once"
          (let [line (str/replace A "priority::medium" "priority::high")
                body (merge base {:op_id "op-e000006" :line line :field "title" :from "合成の票" :to "新しい題"})
                board-path-str (str (board-path))]
            (with-redefs [write-lines! (let [orig write-lines!]
                                         (fn [p ls] (if (= (str p) board-path-str) (throw (ex-info "disk" {})) (orig p ls))))]
              (is (= 500 (:status (post body)))))
            (is (str/includes? (slurp t-file) "# BOXP-7001: 新しい題"))
            (is (str/includes? (slurp board-file) line) "the board was not written")
            (is (= "applied" (:result (post body))))
            (is (str/includes? (slurp board-file) "|BOXP-7001: 新しい題]]"))
            (is (= 1 (count (re-seq #"op:op-e000006" (slurp t-file)))))))))))

(deftest revision-must-match
  ;; 段 2b-1 の手順 5: rev の無いカード・rev が票の board_rev と違うカードは held `revision`。
  (let [legacy (str/replace A " rev::r1" "")
        b (board :ready [legacy B]) t (ticket)
        held {:result :held :reason "revision"}
        pick #(select-keys % [:result :reason :board :ticket])]
    (testing "rev-less card"
      (doseq [req [{:line legacy :field "priority" :from "medium" :to "high"}
                   {:line legacy :field "title" :from "合成の票" :to "新しい題"}]]
        (is (= held (pick (edit b t req))) (pr-str req))))
    (testing "ticket board_rev differs from the card rev"
      (is (= held (pick (edit (board :ready [A B]) (assoc (ticket) 4 "board_rev: r2") {:field "priority" :from "medium" :to "high"})))))
    (testing "ticket without board_rev"
      (is (= held (pick (edit (board :ready [A B]) (vec (remove #{"board_rev: r1"} (ticket))) {:field "priority" :from "medium" :to "high"})))))
    (testing "retry with the op mark on a rev-less card writes nothing"
      (let [t-done (conj (assoc (ticket) 3 "priority: high") "- 2026-12-04: kohako-home op:op-e000001 優先度: medium → high")]
        (is (= held (pick (edit b t-done {:line legacy :field "priority" :from "medium" :to "high"}))))))
    (testing "matching rev still applies"
      (is (= :applied (:result (edit (board :ready [A B]) t {:field "priority" :from "medium" :to "high"})))))))

(deftest title-allowed-keeps-single-brackets
  (let [ok (merge base {:field "title" :from "a"})]
    (doseq [good ["合成の票 [改]" "a ] b" "a : b" "PR #1" "a\\b"]]
      (is (nil? (home-apply/validate (assoc ok :to good))) good))
    (testing "an existing title (from) with :: may still be rewritten"
      (is (nil? (home-apply/validate (assoc ok :from "古い rev::r9" :to "新しい")))))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
