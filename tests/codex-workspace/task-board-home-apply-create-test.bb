#!/usr/bin/env bb
;; 段 2b-2b: the home apply port `create` (起票) inside the runner.
;; Expected values come from the vault spec Projects/kohako-home/kanban-board-spec.md
;; (section 段 2b-2b: 操作 create・例). All boards and tickets here are synthetic.
(require '[clojure.test :refer [deftest is testing run-tests]] '[clojure.string :as str] '[babashka.fs :as fs]
         '[cheshire.core :as json])
(System/setProperty "babashka.file" "/tmp/load-runner.bb")
(load-file "docker/codex-workspace/task-board/task_board_runner.bb")
(load-file "docker/codex-workspace/task-board/home_apply.bb")

(defn card [n title status & [extra]]
  (str "- [ ] [[Tickets/BOXP-" n "|BOXP-" n ": " title "]] #ticket status::" status " priority::medium"
       (or extra " rev::r1")))

(defn board [& {:keys [backlog ready archive no-ready?]}]
  (vec (concat ["---" "" "kanban-plugin: board" "" "---" "" "## Draft" "" "- [ ] 文だけ" "" "## Backlog" ""] backlog
               (when-not no-ready? (concat ["" "" "## Ready" ""] ready))
               ["" "" "## In Progress" "" "" "## Blocked" "" "" "## Done" "" ""]
               (when archive (concat ["***" "" "## Archive" ""] archive [""]))
               ["%% kanban:settings" "```" "{\"kanban-plugin\":\"board\"}" "```" "%%"])))

(def B0 (board :backlog [(card 7001 "合成の一" "backlog")] :ready [(card 7002 "合成の二" "ready")]
               :archive [(card 7005 "合成の五" "done")]))
(def ticket-numbers #{7001 7002 7003})
(def base {:op_id "op-c000001" :op "create" :lane "Ready" :title "合成の新しい票" :priority "high" :summary "要約"})
(defn create [b nums req & [marked]]
  (home-apply/create {:board b :ticket-numbers nums :marked marked :date "2026-12-04" :rev "R1"} (merge base req)))
(defn pick [r] (select-keys r [:result :reason :ticket]))
(defn without [v line] (let [i (.indexOf v line)] (vec (concat (subvec v 0 i) (subvec v (inc i))))))

;; The helper's reading rules, written independently: frontmatter values and the title line.
(defn fm [lines k] (some #(second (re-matches (re-pattern (str k ":\\s*(.*)")) %)) (take-while #(not= "---" %) (rest lines))))
(defn body-of [lines name]
  (let [lines (vec lines) start (inc (.indexOf lines (str "## " name)))
        end (or (first (filter #(str/starts-with? (nth lines %) "## ") (range start (count lines)))) (count lines))]
    (str/trim (str/join "\n" (subvec lines start end)))))

(def card-7006 "- [ ] [[Tickets/BOXP-7006|BOXP-7006: 合成の新しい票]] #ticket status::ready priority::high assignee::boxp rev::R1")

(deftest spec-example-table
  (testing "Ready, high, Summary → BOXP-7006 (Archive counts)"
    (let [r (create B0 ticket-numbers {})
          t (:new-ticket r)]
      (is (= {:result :applied :ticket "BOXP-7006"} (pick r)))
      (is (= card-7006 (nth (:board r) (+ 2 (.indexOf (:board r) "## Ready")))) "top of Ready")
      (is (= B0 (without (:board r) card-7006)) "nothing else on the board changes")
      (is (= ["---" "id: BOXP-7006" "type: task" "status: ready" "board_rev: R1" "priority: high" "assignee: boxp"
              "reporter: boxp" "project: BOXP" "epic:" "sprint:" "repo:" "estimate:" "created: 2026-12-04" "due:"
              "closed:" "tags:" "  - ticket" "---" "" "# BOXP-7006: 合成の新しい票" ""]
             (subvec (vec t) 0 22)))
      (is (= "要約" (body-of t "Summary")))
      (is (= "- [ ]" (body-of t "Acceptance Criteria")))
      (is (= "- 背景:\n- 関連リンク:\n- 関連ノート:" (body-of t "Context")))
      (is (= "- [ ] 調査\n- [ ] 実装または作業\n- [ ] 確認" (body-of t "Plan")))
      (is (= "作業ログや判断メモを書く。\n- 2026-12-04: kohako-home op:op-c000001 起票" (body-of t "Notes")))))
  (testing "ticket folder max wins"
    (is (= "BOXP-7010" (:ticket (create (board :backlog [(card 7001 "一" "backlog")] :ready [(card 7002 "二" "ready")])
                                         #{7009} {})))))
  (testing "Backlog without summary: top of Backlog, empty Summary"
    (let [r (create B0 ticket-numbers {:lane "Backlog" :summary nil})]
      (is (= :applied (:result r)))
      (is (str/starts-with? (nth (:board r) (+ 2 (.indexOf (:board r) "## Backlog"))) "- [ ] [[Tickets/BOXP-7006|BOXP-7006: 合成の新しい票]] #ticket status::backlog "))
      (is (= "" (body-of (:new-ticket r) "Summary")))
      (is (= "backlog" (fm (:new-ticket r) "status")))))
  (testing "Blocked"
    (is (= "blocked" (fm (:new-ticket (create B0 ticket-numbers {:lane "Blocked"})) "status"))))
  (testing "title escaping on the card only"
    (let [r (create B0 ticket-numbers {:title "a]b\\c"})]
      (is (some #(str/includes? % "|BOXP-7006: a\\]b\\\\c]]") (:board r)))
      (is (some #{"# BOXP-7006: a]b\\c"} (:new-ticket r)))))
  (testing "bad values are rejected"
    (doseq [t ["a::b" "[[x" "x]]" "a|b" "" " 前" (apply str (repeat 121 "あ")) "a\u0007"]]
      (is (= {:result :rejected :reason "bad_value"} (home-apply/validate (merge base {:title t}))) (pr-str t)))
    (is (nil? (home-apply/validate (merge base {:title (apply str (repeat 120 "あ"))}))))
    (is (= {:result :rejected :reason "bad_value"} (home-apply/validate (merge base {:priority "urgent"}))))
    (doseq [s ["## 節" "a\n# BOXP-1: 偽" "kohako-home op:x" "a\u0007"]]
      (is (= {:result :rejected :reason "bad_value"} (home-apply/validate (merge base {:summary s}))) s))
    (is (nil? (home-apply/validate (merge base {:summary "### 小見出し\n本文"})))))
  (testing "lanes"
    (doseq [l ["In Progress" "Waiting" "Done"]]
      (is (= {:result :rejected :reason "lane_locked"} (home-apply/validate (merge base {:lane l}))) l))
    (doseq [l ["Draft" "Archive" "Review" nil]]
      (is (= {:result :rejected :reason "bad_lane"} (home-apply/validate (merge base {:lane l}))) (pr-str l))))
  (testing "no ## Ready"
    (let [r (create (board :backlog [] :no-ready? true) ticket-numbers {})]
      (is (= {:result :conflict :reason "lane_not_found"} (pick r)))
      (is (nil? (:board r))) (is (nil? (:new-ticket r)))))
  (testing "retry: marked ticket without a card adds the card only, with its rev"
    (let [r (create B0 (conj ticket-numbers 7006) {} {:id "BOXP-7006" :rev "R0"})]
      (is (= {:result :applied :ticket "BOXP-7006"} (pick r)))
      (is (nil? (:new-ticket r)))
      (is (= B0 (without (:board r) (str/replace card-7006 "rev::R1" "rev::R0"))))))
  (testing "retry: marked ticket with its card writes nothing"
    (let [b (let [i (+ 2 (.indexOf B0 "## Ready"))] (vec (concat (subvec B0 0 i) [card-7006] (subvec B0 i))))
          r (create b (conj ticket-numbers 7006) {} {:id "BOXP-7006" :rev "R1"})]
      (is (= {:result :applied :ticket "BOXP-7006"} (pick r)))
      (is (nil? (:board r))) (is (nil? (:new-ticket r))))))

;; ---------------------------------------------------------------------------
;; Enumeration: where the numbers live × lane × summary.

(deftest enumerate-create
  (let [n (atom 0)]
    (doseq [[label b nums] [["files only" (board) #{7001 7040}]
                            ["board only" (board :backlog [(card 7001 "一" "backlog")] :ready [(card 7050 "二" "ready")]) #{}]
                            ["archive only" (board :archive [(card 7060 "六" "done")]) #{7001}]
                            ["empty" (board) #{}]]
            lane ["Backlog" "Ready" "Blocked"]
            summary [nil "" "要約\n\n- 箇条"]]
      (swap! n inc)
      (let [r (create b nums {:lane lane :summary summary})
            id (:ticket r)
            num (parse-long (subs id 5))
            used (into (set nums) (keep #(some-> (home-apply/ticket-id %) (subs 5) parse-long) b))
            added (first (remove (set b) (:board r)))
            t (:new-ticket r)]
        (is (= :applied (:result r)) label)
        (is (= (inc (apply max 0 used)) num) label)
        (is (not (contains? used num)) label)
        (is (= b (without (:board r) added)) label)
        (is (= (+ 2 (.indexOf b (str "## " lane))) (.indexOf (:board r) added)) label)
        (is (= id (home-apply/ticket-id added)))
        (is (str/includes? added (str " status::" ({"Backlog" "backlog" "Ready" "ready" "Blocked" "blocked"} lane) " priority::high assignee::boxp rev::R1")))
        (is (= [id ({"Backlog" "backlog" "Ready" "ready" "Blocked" "blocked"} lane) "high" "boxp" "R1"]
               (mapv #(fm t %) ["id" "status" "priority" "assignee" "board_rev"])))
        (is (some #{(str "# " id ": 合成の新しい票")} t))
        (is (= (str/trim (or summary "")) (body-of t "Summary")))))
    (is (= 36 @n))))

;; ---------------------------------------------------------------------------
;; Runner effects on a synthetic vault (real files, runner locks)

(def token "tok-0123456789abcdef")
(defn req [body]
  {:request-method :post :uri "/apply" :headers {"authorization" (str "Bearer " token)}
   :body (java.io.ByteArrayInputStream. (.getBytes (json/generate-string body) "UTF-8"))})

(deftest runner-create-on-synthetic-vault
  (let [dir (fs/create-temp-dir) vault-dir (str dir)
        board-file (str (fs/path dir "Boards" "Task Board.md"))
        tdir (fs/path dir "Tickets")]
    (fs/create-dirs (fs/path dir "Boards")) (fs/create-dirs tdir)
    (spit board-file (str (str/join "\n" B0) "\n"))
    (doseq [n ticket-numbers] (spit (str (fs/path tdir (str "BOXP-" n ".md"))) (str "---\nid: BOXP-" n "\n---\n# BOXP-" n ": 合成\n")))
    (with-redefs [vault (constantly vault-dir) today (constantly "2026-12-04") new-rev (constantly "R1")]
      (let [h (home-apply/handler (home-apply-env token (str (fs/path dir "ledger" "ops.jsonl"))))
            post (fn [body] (let [r (h (req body))] (assoc (json/parse-string (:body r) true) :status (:status r))))]
        (is (= {:op_id "op-c000001" :result "applied" :ticket "BOXP-7006" :replayed false :status 200} (post base)))
        (is (= (let [i (+ 2 (.indexOf B0 "## Ready"))] (vec (concat (subvec B0 0 i) [card-7006] (subvec B0 i))))
               (str/split-lines (slurp board-file)))
            "card at the top of Ready, nothing else changes")
        (is (str/includes? (slurp (str (fs/path tdir "BOXP-7006.md"))) "# BOXP-7006: 合成の新しい票\n"))
        (testing "replay from the ledger returns the ticket and writes nothing"
          (let [bf (slurp board-file)]
            (is (= {:op_id "op-c000001" :result "applied" :ticket "BOXP-7006" :replayed true :status 200} (post base)))
            (is (= bf (slurp board-file)))))
        (testing "ledger keeps lane and ticket, not title or summary"
          (let [l (slurp (str (fs/path dir "ledger" "ops.jsonl")))]
            (is (str/includes? l "\"ticket\":\"BOXP-7006\""))
            (is (not (str/includes? l "合成の新しい票"))) (is (not (str/includes? l "要約")))))
        (testing "a board conflict copy holds it"
          (spit (str (fs/path dir "Boards" "Task Board (Conflicted copy).md")) "写し")
          (let [bf (slurp board-file)]
            (is (= {:result "held" :reason "conflict_copy"}
                   (select-keys (post (assoc base :op_id "op-c000002")) [:result :reason])))
            (is (= bf (slurp board-file)))
            (is (not (fs/exists? (fs/path tdir "BOXP-7007.md")))))
          (fs/delete (fs/path dir "Boards" "Task Board (Conflicted copy).md")))
        (testing "a ticket file that appears after numbering is never overwritten"
          (let [bf (slurp board-file)
                other "---\nid: BOXP-7007\n---\n# BOXP-7007: ほかの写し\n"]
            (with-redefs [home-apply/create (let [f home-apply/create]
                                              (fn [files r] (spit (str (fs/path tdir "BOXP-7007.md")) other) (f files r)))]
              (is (= {:result "conflict" :reason "id_taken"}
                     (select-keys (post (assoc base :op_id "op-c000003")) [:result :reason]))))
            (is (= other (slurp (str (fs/path tdir "BOXP-7007.md")))))
            (is (= bf (slurp board-file)))))
        (testing "board write fails after the ticket: 500, then the same op id adds the card once"
          (let [body (assoc base :op_id "op-c000004" :title "合成の再試行")
                real write-lines!]
            (with-redefs [write-lines! (fn [p ls] (if (str/ends-with? (str p) "Task Board.md")
                                                    (throw (ex-info "disk" {})) (real p ls)))]
              (is (= 500 (:status (post body)))))
            (is (fs/exists? (fs/path tdir "BOXP-7008.md")))
            (is (not (str/includes? (slurp board-file) "BOXP-7008")))
            (is (= {:result "applied" :ticket "BOXP-7008"} (select-keys (post body) [:result :ticket])))
            (is (= 1 (count (re-seq #"Tickets/BOXP-7008\|" (slurp board-file)))))
            (is (not (fs/exists? (fs/path tdir "BOXP-7009.md"))) "no second ticket")))))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
