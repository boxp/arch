#!/usr/bin/env bb
;; 段 2a: the home apply port (reorder / note) inside the runner.
;; Expected values come from the vault spec Projects/kohako-home/kanban-board-spec.md
;; (section 段 2a: 操作・結果・例). All boards and tickets here are synthetic.
(require '[clojure.test :refer [deftest is testing run-tests]] '[clojure.string :as str] '[babashka.fs :as fs]
         '[cheshire.core :as json])
(System/setProperty "babashka.file" "/tmp/load-runner.bb")
(load-file "docker/codex-workspace/task-board/task_board_runner.bb")
(load-file "docker/codex-workspace/task-board/home_apply.bb")

(defn card [n & [extra]] (str "- [ ] [[Tickets/BOXP-" n "|BOXP-" n ": 合成 " n "]] #ticket status::ready" (when extra (str " " extra))))
(def A (card 7001)) (def B (card 7002)) (def C (card 7003)) (def X (card 7009))

(defn board [& {:keys [backlog ready]}]
  (vec (concat ["---" "" "kanban-plugin: board" "" "---" "" "## Backlog" ""] backlog
               ["" "" "## Ready" ""] ready
               ["" "" "## Done" "" "" "***" "" "## Archive" "" (card 7001 "status::done") ""
                "%% kanban:settings" "```" "{\"kanban-plugin\":\"board\"}" "```" "%%"])))

(defn ready-cards [lines]
  (let [s (.indexOf lines "## Ready") e (.indexOf lines "## Done")]
    (filterv #(str/starts-with? % "- [") (subvec lines (inc s) e))))

(defn reorder [lines req] (home-apply/reorder lines (merge {:lane "Ready"} req)))

;; ---------------------------------------------------------------------------
;; 例（合成の盤）

(deftest spec-example-table
  (let [b (board :backlog [X] :ready [A B C])]
    (testing "C before A"
      (let [r (reorder b {:line C :before A})]
        (is (= :applied (:result r)))
        (is (= [C A B] (ready-cards (:lines r))))))
    (testing "A to the end"
      (let [r (reorder b {:line A :before nil})]
        (is (= :applied (:result r)))
        (is (= [B C A] (ready-cards (:lines r))))))
    (testing "before = line"
      (is (= :conflict (:result (reorder b {:line B :before B})))))
    (testing "line changed after it was seen (rev differs)"
      (is (= :conflict (:result (reorder b {:line (str A " rev::zz") :before nil})))))
    (testing "before in another lane"
      (is (= :conflict (:result (reorder b {:line A :before X})))))
    (testing "Archive is not a lane the port writes"
      (is (= :rejected (:result (home-apply/validate {:op_id "op-0000001" :op "reorder" :lane "Archive" :line A :before nil})))))
    (testing "duplicate card of the same ticket outside Archive"
      (let [b2 (board :backlog [(card 7001 "priority::high")] :ready [A B C])]
        (is (= :held (:result (reorder b2 {:line A :before nil}))))))
    (testing "the Archive copy alone does not hold"
      (is (= :applied (:result (reorder b {:line B :before A})))))))

(deftest reorder-conflicts-when-not-exactly-one
  (let [b (board :ready [A B A C])]
    (is (= :conflict (:result (reorder b {:line A :before nil}))) "line twice in the lane")
    (is (= :conflict (:result (reorder b {:line C :before A}))) "before twice in the lane"))
  (let [b (board :ready ["メモの続き" A B])]
    (is (= :conflict (:result (reorder b {:line "メモの続き" :before nil}))) "not a card line")))

(deftest only-text-card-is-not-held
  (let [b (board :ready ["- [ ] 文だけ" A "- [ ] 文だけ2"])
        r (reorder b {:line "- [ ] 文だけ" :before nil})]
    (is (= :applied (:result r)))
    (is (= [A "- [ ] 文だけ2" "- [ ] 文だけ"] (ready-cards (:lines r))))))

;; ---------------------------------------------------------------------------
;; 検証の方針（段 2a）: every order of a small lane x every request.

(defn permutations [xs]
  (if (empty? xs) [[]] (for [x xs p (permutations (remove #{x} xs))] (cons x p))))

(defn model [order line before]
  ;; independent model of the spec: take `line` out, put it before `before` or last.
  (let [rest (vec (remove #{line} order))]
    (if (nil? before) (conj rest line)
        (let [i (.indexOf rest before)] (vec (concat (subvec rest 0 i) [line] (subvec rest i)))))))

(deftest enumerate-all-orders-and-requests
  (doseq [order (permutations [A B C])
          :let [b (board :backlog [X] :ready (concat ["- [ ] 文だけ"] order ["読めない行"]))
                ready-all (fn [ls] (let [s (.indexOf ls "## Ready") e (.indexOf ls "## Done")] (subvec ls (inc s) e)))]
          line [A B C X]
          before [nil A B C X]
          :let [r (reorder b {:line line :before before})]]
    (cond
      (or (= line X) (= before X) (= line before))
      (do (is (= :conflict (:result r)) [order line before])
          (is (nil? (:lines r)) "nothing to write"))

      :else
      (let [out (:lines r)
            expected (model (cons "- [ ] 文だけ" order) line before)]
        (is (= :applied (:result r)))
        (is (= (count b) (count out)) "no line added or lost")
        (is (= (remove #{line} b) (remove #{line} out)) "other lines keep content and relative order")
        (is (= expected (filterv #(str/starts-with? % "- [") (ready-all out))) [order line before])
        (is (= "読めない行" (last (remove str/blank? (ready-all out))))
            "a null before goes after the last card, not after a non-card line")))))

;; ---------------------------------------------------------------------------
;; validate (rejected)

(deftest validate-shapes
  (let [ok {:op_id "op-0000001" :op "reorder" :lane "Ready" :line A :before nil}]
    (is (nil? (home-apply/validate ok)))
    (is (nil? (home-apply/validate {:op_id "abcdefgh" :op "note" :ticket "BOXP-7001" :text "見たよ"})))
    (doseq [bad [(assoc ok :op "move") (assoc ok :op_id "short") (assoc ok :op_id "bad id!!!")
                 (assoc ok :op_id (apply str (repeat 65 "a"))) (assoc ok :lane "Review") (assoc ok :lane "Archive")
                 (assoc ok :line nil) (assoc ok :before 3)
                 {:op_id "abcdefgh" :op "note" :ticket "BOXP-x" :text "a"}
                 {:op_id "abcdefgh" :op "note" :ticket "BOXP-1/../x" :text "a"}
                 {:op_id "abcdefgh" :op "note" :ticket "BOXP-7001" :text ""}
                 {:op_id "abcdefgh" :op "note" :ticket "BOXP-7001" :text " \n \n"}
                 {:op_id "abcdefgh" :op "note" :ticket "BOXP-7001" :text (apply str (repeat 4001 "a"))}]]
      (is (= :rejected (:result (home-apply/validate bad))) (pr-str bad)))
    (is (nil? (home-apply/validate {:op_id "abcdefgh" :op "note" :ticket "BOXP-7001" :text (apply str (repeat 4000 "a"))})))))

(deftest note-text
  (is (= "kohako-home op:op-0000001 メモ: 見たよ\n  次も" (home-apply/note-text "op-0000001" "見たよ\n\n次も")))
  (is (= "kohako-home op:op-0000001 メモ: a\n  b" (home-apply/note-text "op-0000001" "a\r\n\r\nb\r\n"))))

;; ---------------------------------------------------------------------------
;; HTTP handler with fake effects

(def token "tok-0123456789abcdef")

(defn fake-env [ledger]
  {:token token :ledger-path ledger
   :reorder! (fn [ticket f] (let [r (f (board :ready [A B C]))] (dissoc r :lines)))
   :note! (fn [ticket text] (if (= ticket "BOXP-7999") {:result :rejected :reason "no_ticket"} {:result :applied}))})

(defn req [body & {:keys [method uri auth] :or {method :post uri "/apply" auth (str "Bearer " token)}}]
  {:request-method method :uri uri :headers (cond-> {} auth (assoc "authorization" auth))
   :body (java.io.ByteArrayInputStream. (.getBytes (if (string? body) body (json/generate-string body)) "UTF-8"))})

(defn call [env r] (let [resp ((home-apply/handler env) r)] (assoc resp :json (try (json/parse-string (:body resp) true) (catch Exception _ nil)))))

(deftest http-handler
  (let [dir (fs/create-temp-dir) ledger (str (fs/path dir "home-apply" "ops.jsonl")) env (fake-env ledger)
        body {:op_id "op-0000001" :op "reorder" :lane "Ready" :line C :before A}]
    (is (= 401 (:status (call env (req body :auth "Bearer nope")))))
    (is (= 401 (:status (call env (req body :auth nil)))))
    (is (= 404 (:status (call env (req body :uri "/other")))))
    (is (= 405 (:status (call env (req body :method :get)))))
    (is (= 413 (:status (call env (req (apply str (repeat 70000 "a")))))))
    (is (= 400 (:status (call env (req "not json")))))
    (testing "applied then replayed without writing again"
      (let [calls (atom 0) env (update env :reorder! (fn [f] (fn [t g] (swap! calls inc) (f t g))))
            r1 (call env (req body)) r2 (call env (req (assoc body :line B)))]
        (is (= 200 (:status r1)))
        (is (= {:op_id "op-0000001" :result "applied" :replayed false} (:json r1)))
        (is (= {:op_id "op-0000001" :result "applied" :replayed true} (:json r2)))
        (is (= 1 @calls))))
    (testing "conflict is 200 with a reason"
      (let [r (call env (req {:op_id "op-0000002" :op "reorder" :lane "Ready" :line B :before B}))]
        (is (= 200 (:status r)))
        (is (= "conflict" (get-in r [:json :result])))
        (is (string? (get-in r [:json :reason])))))
    (testing "rejected is 400 and recorded"
      (let [r (call env (req {:op_id "op-0000003" :op "note" :ticket "BOXP-7999" :text "a"}))]
        (is (= 400 (:status r)))
        (is (= "rejected" (get-in r [:json :result])))))
    (testing "note text never reaches the ledger"
      (call env (req {:op_id "op-0000004" :op "note" :ticket "BOXP-7001" :text "秘密のメモ"}))
      (let [s (slurp ledger)]
        (is (not (str/includes? s "秘密のメモ")))
        (is (= 4 (count (str/split-lines s))))))
    (testing "a failed write is 500 and not recorded"
      (let [env (assoc env :reorder! (fn [_ _] (throw (ex-info "disk" {}))))
            r (call env (req {:op_id "op-0000005" :op "reorder" :lane "Ready" :line A :before nil}))]
        (is (= 500 (:status r)))
        (is (not (str/includes? (slurp ledger) "op-0000005")))))))

(deftest port-stays-closed-without-both-settings
  (is (nil? (home-apply/settings {})))
  (is (nil? (home-apply/settings {"CODEX_TASK_BOARD_HOME_APPLY_PORT" "8092"})))
  (is (nil? (home-apply/settings {"CODEX_TASK_BOARD_HOME_APPLY_TOKEN" token})))
  (is (nil? (home-apply/settings {"CODEX_TASK_BOARD_HOME_APPLY_PORT" "8092" "CODEX_TASK_BOARD_HOME_APPLY_TOKEN" "short"})))
  (is (= {:port 8092 :token token}
         (home-apply/settings {"CODEX_TASK_BOARD_HOME_APPLY_PORT" "8092" "CODEX_TASK_BOARD_HOME_APPLY_TOKEN" token}))))

;; ---------------------------------------------------------------------------
;; Runner effects on a synthetic vault (real files, runner locks)

(deftest runner-effects-on-synthetic-vault
  (let [dir (fs/create-temp-dir) vault-dir (str dir)]
    (fs/create-dirs (fs/path dir "Boards")) (fs/create-dirs (fs/path dir "Tickets"))
    (spit (str (fs/path dir "Boards" "Task Board.md")) (str (str/join "\n" (board :ready [A B C])) "\n"))
    (spit (str (fs/path dir "Tickets" "BOXP-7001.md")) "---\nid: BOXP-7001\n---\n# BOXP-7001: 合成\n\n## Notes\n\n- 2026-01-01: 前のメモ\n")
    (with-redefs [vault (constantly vault-dir) today (constantly "2026-12-03")]
      (let [env (home-apply-env "tok-0123456789abcdef" (str (fs/path dir "ledger" "ops.jsonl")))
            h (home-apply/handler env)
            post (fn [b] (let [r (h (req b))] (assoc r :json (json/parse-string (:body r) true))))]
        (is (= "applied" (get-in (post {:op_id "op-r000001" :op "reorder" :lane "Ready" :line C :before A}) [:json :result])))
        (is (= [C A B] (ready-cards (vec (str/split-lines (slurp (str (fs/path dir "Boards" "Task Board.md"))))))))
        (let [before (slurp (str (fs/path dir "Boards" "Task Board.md")))]
          (is (= "conflict" (get-in (post {:op_id "op-r000002" :op "reorder" :lane "Ready" :line B :before B}) [:json :result])))
          (is (= before (slurp (str (fs/path dir "Boards" "Task Board.md")))) "a conflict writes nothing"))
        (is (= "applied" (get-in (post {:op_id "op-n000001" :op "note" :ticket "BOXP-7001" :text "見たよ\n\n次も"}) [:json :result])))
        (is (str/ends-with? (slurp (str (fs/path dir "Tickets" "BOXP-7001.md")))
                            "- 2026-01-01: 前のメモ\n- 2026-12-03: kohako-home op:op-n000001 メモ: 見たよ\n  次も\n"))
        (testing "ledger lost: the note marker in the ticket still prevents a second line"
          (fs/delete-tree (fs/path dir "ledger"))
          (post {:op_id "op-n000001" :op "note" :ticket "BOXP-7001" :text "見たよ\n\n次も"})
          (is (= 1 (count (re-seq #"op:op-n000001" (slurp (str (fs/path dir "Tickets" "BOXP-7001.md"))))))))
        (is (= "rejected" (get-in (post {:op_id "op-n000002" :op "note" :ticket "BOXP-7999" :text "a"}) [:json :result])))
        (is (not (fs/exists? (fs/path dir "Tickets" "BOXP-7999.md"))))))))

;; 結果 held（reason conflict_copy）: 盤に Obsidian Sync の競合の写しがある時は並べ替えを書かない。メモは held にしない。

(deftest conflict-copy-names
  (is (home-apply/conflict-copy-name? "Task Board.md" "Task Board (Conflicted copy pc 202612040900).md"))
  (is (home-apply/conflict-copy-name? "BOXP-7001.md" "BOXP-7001 (Conflicted copy).md"))
  (is (not (home-apply/conflict-copy-name? "BOXP-7001.md" "BOXP-70011 (Conflicted copy).md")))
  (is (not (home-apply/conflict-copy-name? "BOXP-7001.md" "BOXP-7002 (Conflicted copy).md")))
  (is (not (home-apply/conflict-copy-name? "Task Board.md" "Task Board.md")))
  (is (not (home-apply/conflict-copy-name? "Task Board.md" "Task Board (copy).md"))))

(deftest conflict-copy-holds-the-write
  (let [dir (fs/create-temp-dir) vault-dir (str dir)
        board-file (str (fs/path dir "Boards" "Task Board.md"))
        t1 (str (fs/path dir "Tickets" "BOXP-7001.md"))
        t2 (str (fs/path dir "Tickets" "BOXP-7002.md"))]
    (fs/create-dirs (fs/path dir "Boards")) (fs/create-dirs (fs/path dir "Tickets"))
    (spit board-file (str (str/join "\n" (board :ready [A B C])) "\n"))
    (doseq [[f n] [[t1 7001] [t2 7002]]]
      (spit f (str "---\nid: BOXP-" n "\n---\n# BOXP-" n ": 合成\n\n## Notes\n\n- 2026-01-01: 前のメモ\n")))
    (with-redefs [vault (constantly vault-dir) today (constantly "2026-12-04")]
      (let [h (home-apply/handler (home-apply-env token (str (fs/path dir "ledger" "ops.jsonl"))))
            post (fn [b] (json/parse-string (:body (h (req b))) true))
            t1-before (slurp t1)]
        (spit (str (fs/path dir "Tickets" "BOXP-7001 (Conflicted copy).md")) "写し")
        (testing "a note is not held by a copy: it is appended (the text must not live only in the browser)"
          (is (= "applied" (:result (post {:op_id "op-c000001" :op "note" :ticket "BOXP-7001" :text "a"}))))
          (is (str/includes? (slurp t1) "kohako-home op:op-c000001 メモ: a"))
          (is (str/starts-with? (slurp t1) t1-before)))
        (testing "a ticket without a copy is written"
          (is (= "applied" (:result (post {:op_id "op-c000002" :op "note" :ticket "BOXP-7002" :text "a"})))))
        (testing "a ticket copy does not hold a reorder (the board has no copy)"
          (is (= "applied" (:result (post {:op_id "op-c000003" :op "reorder" :lane "Ready" :line C :before A}))))
          (is (= [C A B] (ready-cards (vec (str/split-lines (slurp board-file)))))))
        (spit (str (fs/path dir "Boards" "Task Board (Conflicted copy pc 202612040900).md")) "写し")
        (testing "board copy holds a reorder and the board stays"
          (let [b (slurp board-file)]
            (is (= {:result "held" :reason "conflict_copy"}
                   (select-keys (post {:op_id "op-c000004" :op "reorder" :lane "Ready" :line A :before C}) [:result :reason])))
            (is (= b (slurp board-file)))))))))

;; ---------------------------------------------------------------------------
;; One request or a busy port must not stop the runner process (its poll loop).

(deftest missing-file-during-a-request-is-500-not-exit
  (let [dir (fs/create-temp-dir) vault-dir (str dir)]
    (fs/create-dirs (fs/path dir "Tickets"))
    (with-redefs [vault (constantly vault-dir)]
      (let [h (home-apply/handler (home-apply-env token (str (fs/path dir "ledger" "ops.jsonl"))))]
        (testing "board missing at the moment of a reorder"
          (is (= 500 (:status (h (req {:op_id "op-m000001" :op "reorder" :lane "Ready" :line A :before nil}))))))
        (testing "ticket gone between the existence check and the read"
          (is (thrown? clojure.lang.ExceptionInfo
                       (binding [*fail-throws?* true] (read-lines (str (fs/path dir "Tickets" "BOXP-7998.md"))))))
          (with-redefs [fs/exists? (let [orig fs/exists?]
                                     (fn [p & more] (or (str/ends-with? (str p) "BOXP-7998.md") (apply orig p more))))]
            (is (= 500 (:status (h (req {:op_id "op-m000002" :op "note" :ticket "BOXP-7998" :text "a"})))))))))))

(deftest busy-port-leaves-the-port-closed-and-returns
  (with-open [ss (java.net.ServerSocket. 0)]
    (let [port (.getLocalPort ss)]
      (is (nil? (maybe-start-home-apply! {"CODEX_TASK_BOARD_HOME_APPLY_PORT" (str port)
                                          "CODEX_TASK_BOARD_HOME_APPLY_TOKEN" token}))))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
