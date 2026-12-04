#!/usr/bin/env bb
;; 段 2b-3a: the home apply port `move` (lane move of a ticket assigned to the owner).
;; Expected values come from the vault spec Projects/kohako-home/kanban-board-spec.md
;; (section 段 2b-3a: 操作 move・例). All boards and tickets here are synthetic.
(require '[clojure.test :refer [deftest is testing run-tests]] '[clojure.string :as str] '[babashka.fs :as fs]
         '[cheshire.core :as json])
(System/setProperty "babashka.file" "/tmp/load-runner.bb")
(load-file "docker/codex-workspace/task-board/task_board_runner.bb")
(load-file "docker/codex-workspace/task-board/home_apply.bb")

(def lanes ["Backlog" "Ready" "In Progress" "Waiting" "Blocked" "Done"])
(def lane-status {"Backlog" "backlog" "Ready" "ready" "In Progress" "in-progress" "Waiting" "waiting"
                  "Blocked" "blocked" "Done" "done"})

(defn card [n lane & {:keys [assignee rev done] :or {assignee "boxp" rev "r1"}}]
  (str (if (= "Done" lane) "- [x]" "- [ ]") " [[Tickets/BOXP-" n "|BOXP-" n ": 合成の票]] #ticket status::" (lane-status lane)
       " priority::medium" (when assignee (str " assignee::" assignee)) (when rev (str " rev::" rev))
       (when done (str " done::" done))))
(def A (card 7001 "Ready"))
(def B (card 7002 "Ready"))
(def C (card 7003 "Backlog"))

(defn board [m]
  (vec (concat ["---" "" "kanban-plugin: board" "" "---" ""]
               (mapcat (fn [l] (concat [(str "## " l) ""] (get m l) ["" ""])) lanes)
               ["***" "" "## Archive" "" (card 7001 "Done" :rev "r0") ""
                "%% kanban:settings" "```" "{\"kanban-plugin\":\"board\"}" "```" "%%"])))

(defn ticket [& {:keys [status assignee rev closed wait notes] :or {status "ready" assignee "boxp" rev "r1" closed ""}}]
  (vec (concat ["---" "id: BOXP-7001" (str "status: " status) "priority: medium" (str "assignee: " assignee)
                (str "board_rev: " rev) (str "closed:" (when (seq closed) (str " " closed)))]
               (when wait [(str "wait_state: " wait)])
               ["---" "# BOXP-7001: 合成の票" "" "## Summary" "" "合成" "" "## Notes" "" "- 2026-01-01: 前のメモ"]
               notes)))

(def base {:op_id "op-m000001" :op "move" :ticket "BOXP-7001" :lane "Ready" :line A})
(defn move [b t req & {:keys [running?]}]
  (home-apply/move {:board b :ticket t :date "2026-12-04" :rev "r2" :running? (boolean running?)} (merge base req)))

(defn lane-lines
  "The card lines of `## lane` in board lines."
  [b lane]
  (let [i (.indexOf b (str "## " lane))]
    (vec (filter #(str/starts-with? % "- [") (take-while #(not (str/starts-with? % "## ")) (drop (inc i) b))))))

(defn fm [t k] (some #(second (re-matches (re-pattern (str k ":\\s*(.*)")) %)) t))

;; ---------------------------------------------------------------------------
;; 例（合成の盤・票）

(deftest spec-example-table
  (let [b (board {"Ready" [A B] "Backlog" [C]}) t (ticket)]
    (testing "to Backlog"
      (let [r (move b t {:to "Backlog"})
            moved (str/replace (str/replace A "status::ready" "status::backlog") "rev::r1" "rev::r2")]
        (is (= :applied (:result r)))
        (is (= [B] (lane-lines (:board r) "Ready")))
        (is (= [moved C] (lane-lines (:board r) "Backlog")) "top of Backlog")
        (is (= (vec (remove #{A} b)) (vec (remove #{moved} (:board r)))) "only the card line moved")
        (is (= "backlog" (fm (:ticket r) "status")))
        (is (= "r2" (fm (:ticket r) "board_rev")))
        (is (= "" (fm (:ticket r) "closed")))
        (is (= "- 2026-12-04: kohako-home op:op-m000001 移動: Ready → Backlog" (peek (:ticket r))))
        (is (= (count (conj t "x")) (count (:ticket r))) "one Notes line added, nothing else")))
    (testing "to Done completed"
      (let [r (move b t {:to "Done" :close "completed"})]
        (is (= :applied (:result r)))
        (is (= ["- [x] [[Tickets/BOXP-7001|BOXP-7001: 合成の票]] #ticket status::done priority::medium assignee::boxp rev::r2 done::2026-12-04"]
               (lane-lines (:board r) "Done")))
        (is (= "done" (fm (:ticket r) "status")))
        (is (= "2026-12-04" (fm (:ticket r) "closed")))
        (is (= "- 2026-12-04: kohako-home op:op-m000001 移動: Ready → Done（完了）" (peek (:ticket r))))))
    (testing "to Done cancelled with reasons"
      (doseq [[reason label] [["unneeded" "不要になった"] ["moved" "別の票へ移した"] ["other" "その他"]]]
        (let [r (move b t {:to "Done" :close "cancelled" :reason reason})]
          (is (= :applied (:result r)))
          (is (= (str "- 2026-12-04: kohako-home op:op-m000001 移動: Ready → Done（取りやめ: " label "）") (peek (:ticket r)))))))
    (testing "rejected shapes"
      (is (= {:result :rejected :reason "no_change"} (home-apply/validate (merge base {:to "Ready"}))))
      (doseq [[lane to] [["Ready" "In Progress"] ["Ready" "Waiting"] ["Waiting" "Ready"] ["In Progress" "Done"]]]
        (is (= {:result :rejected :reason "lane_locked"} (home-apply/validate (merge base {:lane lane :to to})))))
      (doseq [[lane to] [["Ready" "Draft"] ["Ready" "Archive"] ["Draft" "Ready"] ["Ready" "Nope"]]]
        (is (= {:result :rejected :reason "bad_lane"} (home-apply/validate (merge base {:lane lane :to to})))))
      (doseq [extra [{:to "Done"} {:to "Backlog" :close "completed"} {:to "Done" :close "cancelled"}
                     {:to "Done" :close "completed" :reason "moved"} {:to "Done" :close "maybe"}
                     {:to "Done" :close "cancelled" :reason "why"} {:to "Backlog" :reason "moved"}]]
        (is (= {:result :rejected :reason "bad_value"} (home-apply/validate (merge base extra))) (pr-str extra)))
      (is (= {:result :rejected :reason "bad_ticket"} (home-apply/validate (merge base {:to "Backlog" :ticket "X-1"}))))
      (is (= {:result :rejected :reason "bad_line"} (home-apply/validate (merge base {:to "Backlog" :line "a\nb"}))))
      (is (nil? (home-apply/validate (merge base {:to "Backlog"}))))
      (is (nil? (home-apply/validate (merge base {:to "Done" :close "cancelled" :reason "other"})))))
    (testing "assignee not the owner on both sides"
      (doseq [[ca ta] [["claude-opus" "claude-opus"] ["boxp" "codex"] ["codex" "boxp"] [nil ""]]]
        (let [line (card 7001 "Ready" :assignee ca)
              r (move (board {"Ready" [line B]}) (ticket :assignee ta) {:line line :to "Backlog"})]
          (is (= {:result :held :reason "assignee"} (select-keys r [:result :reason])) (pr-str [ca ta]))
          (is (nil? (:board r))) (is (nil? (:ticket r))))))
    (testing "ticket status differs from the card lane"
      (is (= {:result :held :reason "status"} (select-keys (move b (ticket :status "blocked") {:to "Backlog"}) [:result :reason]))))
    (testing "pending wait"
      (is (= {:result :held :reason "wait"} (select-keys (move b (ticket :wait "pending") {:to "Backlog"}) [:result :reason])))
      (is (= :applied (:result (move b (ticket :wait "consumed") {:to "Backlog"})))))
    (testing "run lock"
      (is (= {:result :busy :reason "running"} (select-keys (move b t {:to "Backlog"} :running? true) [:result :reason]))))
    (testing "revision"
      (let [legacy (card 7001 "Ready" :rev nil)]
        (is (= {:result :held :reason "revision"}
               (select-keys (move (board {"Ready" [legacy B]}) t {:line legacy :to "Backlog"}) [:result :reason]))))
      (is (= {:result :held :reason "revision"} (select-keys (move b (ticket :rev "r9") {:to "Backlog"}) [:result :reason]))))
    (testing "duplicate cards"
      (is (= {:result :held :reason "duplicate_cards"}
             (select-keys (move (board {"Ready" [A B] "Backlog" [(card 7001 "Backlog")]}) t {:to "Blocked"}) [:result :reason]))))
    (testing "line seen before rev changed"
      (is (= {:result :conflict :reason "line_not_found"}
             (select-keys (move b t {:line (str/replace A "rev::r1" "rev::r0") :to "Backlog"}) [:result :reason]))))
    (testing "line of another ticket / another lane"
      (is (= :conflict (:result (move b t {:line B :to "Backlog"}))))
      (is (= :conflict (:result (move b t {:lane "Backlog" :to "Blocked"})))))))

(deftest done-back-to-ready
  (let [d (card 7001 "Done" :done "2026-12-01")
        b (board {"Done" [d] "Ready" [B]})
        t (ticket :status "done" :closed "2026-12-01")
        r (move b t {:lane "Done" :line d :to "Ready"})]
    (is (= :applied (:result r)))
    (is (= [(card 7001 "Ready" :rev "r2") B] (lane-lines (:board r) "Ready")) "done:: removed, [ ] again")
    (is (= [] (lane-lines (:board r) "Done")))
    (is (= "ready" (fm (:ticket r) "status")))
    (is (= "" (fm (:ticket r) "closed")))))

(deftest closed-line-added-when-missing
  (let [t (vec (remove #(str/starts-with? % "closed:") (ticket)))
        r (move (board {"Ready" [A]}) t {:to "Done" :close "completed"})]
    (is (= :applied (:result r)))
    (is (= "2026-12-04" (fm (:ticket r) "closed")))
    (is (< (.indexOf (:ticket r) "closed: 2026-12-04") (.indexOf (:ticket r) "# BOXP-7001: 合成の票")) "inside the frontmatter")))

;; ---------------------------------------------------------------------------
;; 数え上げ: from × to × 担当 × rev × 票の状態 × close

(deftest enumerate-combinations
  (let [assignees {:owner ["boxp" "boxp"] :ai ["claude-opus" "claude-opus"] :empty [nil ""] :split ["boxp" "codex"]}
        n (atom 0)]
    (doseq [from lanes to lanes [ak [ca ta]] assignees rev-ok? [true false] status-ok? [true false]
            close [nil "completed"]]
      (swap! n inc)
      (let [line (card 7001 from :assignee ca)
            b (board {from [line B]})
            t (ticket :status (if status-ok? (lane-status from) "blocked") :assignee ta :rev (if rev-ok? "r1" "r9"))
            t (if (and (not status-ok?) (= "Blocked" from)) (ticket :status "ready" :assignee ta :rev (if rev-ok? "r1" "r9")) t)
            req (cond-> (merge base {:lane from :line line :to to}) close (assoc :close close))
            invalid (home-apply/validate req)
            r (or invalid (move b t req))
            movable #{"Backlog" "Ready" "Blocked" "Done"}
            want-apply? (boolean (and (movable from) (movable to) (not= from to) (= (some? close) (= "Done" to))
                             (= :owner ak) rev-ok? status-ok?))]
        (testing (pr-str [from to ak rev-ok? status-ok? close])
          (is (= want-apply? (= :applied (:result r))))
          (if (= :applied (:result r))
            (let [nb (:board r) nt (:ticket r) moved (first (lane-lines nb to))]
              (is (= (vec (remove #{line} b)) (vec (remove #{moved} nb))) "only the card line moved")
              (is (= (count b) (count nb)))
              (is (= (str "rev::r2") (re-find #"rev::\S+" moved)))
              (is (= "r2" (fm nt "board_rev")))
              (is (= (lane-status to) (fm nt "status")))
              (is (str/includes? moved (str "status::" (lane-status to))))
              (is (= (= "Done" to) (str/starts-with? moved "- [x]")))
              (is (= (= "Done" to) (str/includes? moved "done::")))
              (is (= (if (= "Done" to) "2026-12-04" "") (fm nt "closed")))
              (is (str/includes? moved "assignee::boxp")))
            (do (is (nil? (:board r))) (is (nil? (:ticket r))))))))
    (is (= (* 6 6 4 2 2 2) @n))))

(deftest retry-after-partial-write
  (let [b (board {"Ready" [A B]}) t (ticket)
        first-try (move b t {:to "Done" :close "completed"})
        t2 (:ticket first-try)]
    (testing "ticket written, board not: the board alone is written with the ticket rev"
      (let [r (home-apply/move {:board b :ticket t2 :date "2026-12-05" :rev "r3" :running? false}
                               (merge base {:to "Done" :close "completed"}))]
        (is (= :applied (:result r)))
        (is (nil? (:ticket r)) "ticket not written again")
        (is (= (lane-lines (:board first-try) "Done") (lane-lines (:board r) "Done")) "rev r2 and done:: from closed")))
    (testing "both written: nothing to write"
      (let [r (move (:board first-try) t2 {:to "Done" :close "completed"})]
        (is (= :applied (:result r)))
        (is (nil? (:board r))) (is (nil? (:ticket r)))))
    (testing "a run lock makes the retry busy too: neither board nor ticket is written"
      (doseq [bb [b (:board first-try)]]
        (let [r (move bb t2 {:to "Done" :close "completed"} :running? true)]
          (is (= {:result :busy :reason "running"} (select-keys r [:result :reason])))
          (is (nil? (:board r))) (is (nil? (:ticket r))))))
    (testing "card moved elsewhere since: conflict changed"
      (let [elsewhere (board {"Backlog" [(card 7001 "Backlog" :rev "r5")] "Ready" [B]})
            r (move elsewhere t2 {:to "Done" :close "completed"})]
        (is (= {:result :conflict :reason "changed"} (select-keys r [:result :reason])))))))

;; ---------------------------------------------------------------------------
;; Runner effects on a synthetic vault (real files, runner locks)

(def token "tok-0123456789abcdef")
(defn req [body]
  {:request-method :post :uri "/apply" :headers {"authorization" (str "Bearer " token)}
   :body (java.io.ByteArrayInputStream. (.getBytes (json/generate-string body) "UTF-8"))})

(deftest runner-move-on-synthetic-vault
  (let [dir (fs/create-temp-dir) vault-dir (str dir) root-dir (str (fs/path dir "root"))
        board-file (str (fs/path dir "Boards" "Task Board.md"))
        t-file (str (fs/path dir "Tickets" "BOXP-7001.md"))]
    (fs/create-dirs (fs/path dir "Boards")) (fs/create-dirs (fs/path dir "Tickets"))
    (spit board-file (str (str/join "\n" (board {"Ready" [A B]})) "\n"))
    (spit t-file (str (str/join "\n" (ticket)) "\n"))
    (with-redefs [vault (constantly vault-dir) root (constantly root-dir) today (constantly "2026-12-04")
                  new-rev (constantly "r2")]
      (let [h (home-apply/handler (home-apply-env token (str (fs/path dir "ledger" "ops.jsonl"))))
            post (fn [body] (let [r (h (req body))] (assoc (json/parse-string (:body r) true) :status (:status r))))
            moved (str/replace (str/replace A "status::ready" "status::blocked") "rev::r1" "rev::r2")]
        (testing "a run lock makes it busy"
          (fs/create-dirs (fs/path root-dir "locks"))
          (spit (str (lock-path "BOXP-7001")) "{}")
          (let [bf (slurp board-file) tf (slurp t-file)]
            (is (= {:result "busy" :reason "running" :status 200}
                   (select-keys (post (merge base {:op_id "op-m000009" :to "Blocked"})) [:result :reason :status])))
            (is (= [bf tf] [(slurp board-file) (slurp t-file)])))
          (fs/delete (lock-path "BOXP-7001")))
        (is (= {:op_id "op-m000001" :result "applied" :replayed false :status 200}
               (post (merge base {:to "Blocked"}))))
        (is (str/includes? (slurp board-file) (str "## Blocked\n\n" moved "\n")))
        (is (str/includes? (slurp t-file) "\nstatus: blocked\n"))
        (is (str/includes? (slurp t-file) "\nboard_rev: r2\n"))
        (is (str/ends-with? (slurp t-file) "kohako-home op:op-m000001 移動: Ready → Blocked\n"))
        (testing "ledger keeps ticket, lane and to"
          (let [l (slurp (str (fs/path dir "ledger" "ops.jsonl")))]
            (is (str/includes? l "\"to\":\"Blocked\""))
            (is (str/includes? l "\"ticket\":\"BOXP-7001\""))))
        (testing "a ticket conflict copy holds the move"
          (spit (str (fs/path dir "Tickets" "BOXP-7001 (Conflicted copy).md")) "写し")
          (let [bf (slurp board-file) tf (slurp t-file)]
            (is (= {:result "held" :reason "conflict_copy"}
                   (select-keys (post (merge base {:op_id "op-m000002" :lane "Blocked" :line moved :to "Ready"})) [:result :reason])))
            (is (= [bf tf] [(slurp board-file) (slurp t-file)])))
          (fs/delete (fs/path dir "Tickets" "BOXP-7001 (Conflicted copy).md")))
        (testing "a failed board write is 500; the same op id then writes the board once"
          (let [body (merge base {:op_id "op-m000003" :lane "Blocked" :line moved :to "Done" :close "cancelled" :reason "unneeded"})
                board-path-str (str (board-path))]
            (with-redefs [write-lines! (let [orig write-lines!]
                                         (fn [p ls] (if (= (str p) board-path-str) (throw (ex-info "disk" {})) (orig p ls))))
                          new-rev (constantly "r3")]
              (is (= 500 (:status (post body)))))
            (is (str/includes? (slurp t-file) "\nstatus: done\n"))
            (is (str/includes? (slurp board-file) moved) "the board was not written")
            (testing "while the run lock exists the retry is busy and the board stays"
              (spit (str (lock-path "BOXP-7001")) "{}")
              (let [bf (slurp board-file)]
                (is (= "busy" (:result (post body))))
                (is (= "busy" (:result (post body))) "busy is not replayed from the ledger")
                (is (= bf (slurp board-file))))
              (fs/delete (lock-path "BOXP-7001")))
            (with-redefs [new-rev (constantly "r4")]
              (is (= "applied" (:result (post body)))))
            (is (str/includes? (slurp board-file) "status::done priority::medium assignee::boxp rev::r3 done::2026-12-04"))
            (is (not (str/includes? (slurp board-file) moved)))
            (is (= 1 (count (re-seq #"op:op-m000003" (slurp t-file)))))))))))

;; The run lock is read and the ticket and board are written under the ticket guard, the same
;; guard acquire-lock! takes to create the run lock: while a move is writing, another thread
;; cannot take the guard (so it cannot create the run lock between the read and the write).
(deftest move-holds-the-ticket-guard-while-writing
  (let [dir (fs/create-temp-dir) vault-dir (str dir) root-dir (str (fs/path dir "root"))
        board-file (str (fs/path dir "Boards" "Task Board.md"))
        t-file (str (fs/path dir "Tickets" "BOXP-7001.md"))
        writing (promise) go-on (promise)]
    (fs/create-dirs (fs/path dir "Boards")) (fs/create-dirs (fs/path dir "Tickets"))
    (spit board-file (str (str/join "\n" (board {"Ready" [A B]})) "\n"))
    (spit t-file (str (str/join "\n" (ticket)) "\n"))
    (with-redefs [vault (constantly vault-dir) root (constantly root-dir) today (constantly "2026-12-04")
                  new-rev (constantly "r2")
                  write-lines! (let [orig write-lines!]
                                 (fn [p ls] (deliver writing true) @go-on (orig p ls)))]
      (let [h (home-apply/handler (home-apply-env token (str (fs/path dir "ledger" "ops.jsonl"))))
            mv (future (h (req (merge base {:op_id "op-m000020" :to "Blocked"}))))]
        (is (true? (deref writing 5000 false)) "the move reached its write")
        (let [guard (future (with-ticket-lock-guard "BOXP-7001" (constantly :entered)))]
          (is (= :waiting (deref guard 500 :waiting)) "the guard is held while the move writes")
          (deliver go-on true)
          (is (= 200 (:status (deref mv 5000 nil))))
          (is (= :entered (deref guard 5000 :timeout)) "the guard is free after the move"))))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
