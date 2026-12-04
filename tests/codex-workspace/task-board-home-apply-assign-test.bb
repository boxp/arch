#!/usr/bin/env bb
;; 段 2b-3b: the home apply port `assign` (give a ticket back to the owner).
;; Expected values come from the vault spec Projects/kohako-home/kanban-board-spec.md
;; (section 段 2b-3b: 操作 assign・例). All boards and tickets here are synthetic.
(require '[clojure.test :refer [deftest is testing run-tests]] '[clojure.string :as str] '[babashka.fs :as fs]
         '[cheshire.core :as json])
(System/setProperty "babashka.file" "/tmp/load-runner.bb")
(load-file "docker/codex-workspace/task-board/task_board_runner.bb")
(load-file "docker/codex-workspace/task-board/home_apply.bb")

(def lanes ["Backlog" "Ready" "In Progress" "Waiting" "Blocked" "Done"])
(def lane-status {"Backlog" "backlog" "Ready" "ready" "In Progress" "in-progress" "Waiting" "waiting"
                  "Blocked" "blocked" "Done" "done"})

(defn card [n lane & {:keys [assignee rev done] :or {assignee "claude-opus" rev "r1"}}]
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

(defn ticket [& {:keys [status assignee rev closed wait] :or {status "ready" assignee "claude-opus" rev "r1" closed ""}}]
  (vec (concat ["---" "id: BOXP-7001" (str "status: " status) "priority: medium" (str "assignee:" (when (seq assignee) (str " " assignee)))
                (str "board_rev: " rev) (str "closed:" (when (seq closed) (str " " closed)))]
               (when wait [(str "wait_state: " wait)])
               ["---" "# BOXP-7001: 合成の票" "" "## Summary" "" "合成" "" "## Notes" "" "- 2026-01-01: 前のメモ"])))

(def base {:op_id "op-a000001" :op "assign" :ticket "BOXP-7001" :lane "Ready" :line A :from "claude-opus" :to "boxp"})
(defn assign [b t req & {:keys [running?]}]
  (home-apply/assign {:board b :ticket t :date "2026-12-04" :rev "r2" :running? (boolean running?)} (merge base req)))

(defn fm [t k] (some #(second (re-matches (re-pattern (str k ":\\s*(.*)")) %)) t))
(defn owned [line rev] (-> line (str/replace #"assignee::\S+" "assignee::boxp") (str/replace #"rev::\S+" (str "rev::" rev))))
(defn rk [r] (select-keys r [:result :reason]))

;; ---------------------------------------------------------------------------
;; 例（合成の盤・票）

(deftest spec-example-table
  (let [b (board {"Ready" [A B] "Backlog" [C]}) t (ticket)]
    (testing "from claude-opus to boxp"
      (let [r (assign b t {})
            want (owned A "r2")]
        (is (= :applied (:result r)))
        (is (= "- [ ] [[Tickets/BOXP-7001|BOXP-7001: 合成の票]] #ticket status::ready priority::medium assignee::boxp rev::r2" want))
        (is (= (assoc b (.indexOf b A) want) (:board r)) "the same place, only that line")
        (is (= "boxp" (fm (:ticket r) "assignee")))
        (is (= "r2" (fm (:ticket r) "board_rev")))
        (is (= "ready" (fm (:ticket r) "status")))
        (is (= "- 2026-12-04: kohako-home op:op-a000001 担当: claude-opus → boxp" (peek (:ticket r))))
        (is (= (-> t (assoc 4 "assignee: boxp") (assoc 5 "board_rev: r2")
                   (conj "- 2026-12-04: kohako-home op:op-a000001 担当: claude-opus → boxp"))
               (:ticket r)) "nothing else in the ticket")))
    (testing "a Done card keeps done:: and closed"
      (let [d (card 7001 "Done" :assignee "codex" :done "2026-12-01")
            bd (board {"Done" [d] "Ready" [B]})
            r (assign bd (ticket :status "done" :assignee "codex" :closed "2026-12-01") {:lane "Done" :line d :from "codex"})]
        (is (= :applied (:result r)))
        (is (= "- [x] [[Tickets/BOXP-7001|BOXP-7001: 合成の票]] #ticket status::done priority::medium assignee::boxp rev::r2 done::2026-12-01"
               (nth (:board r) (.indexOf bd d))))
        (is (= "2026-12-01" (fm (:ticket r) "closed")))))
    (testing "seen assignee differs: conflict changed"
      (is (= {:result :conflict :reason "changed"} (rk (assign b t {:from "codex"}))))
      (let [r (assign b (ticket :assignee "codex") {})]
        (is (= {:result :conflict :reason "changed"} (rk r)))
        (is (nil? (:board r))) (is (nil? (:ticket r)))))
    (testing "rejected shapes"
      (is (= {:result :rejected :reason "no_change"} (home-apply/validate (merge base {:from "boxp"}))))
      (doseq [to ["claude-opus" "" nil "BOXP"]]
        (is (= {:result :rejected :reason "bad_value"} (home-apply/validate (merge base {:to to}))) (pr-str to)))
      (doseq [lane ["In Progress" "Waiting"]]
        (is (= {:result :rejected :reason "lane_locked"} (home-apply/validate (merge base {:lane lane})))))
      (doseq [lane ["Draft" "Archive" "Nope"]]
        (is (= {:result :rejected :reason "bad_lane"} (home-apply/validate (merge base {:lane lane})))))
      (doseq [from ["Bad Name" "" nil "-x" "a::b" (apply str (repeat 65 "a"))]]
        (is (= {:result :rejected :reason "bad_from"} (home-apply/validate (merge base {:from from}))) (pr-str from)))
      (is (= {:result :rejected :reason "bad_ticket"} (home-apply/validate (merge base {:ticket "X-1"}))))
      (is (= {:result :rejected :reason "bad_line"} (home-apply/validate (merge base {:line "a\nb"}))))
      (doseq [from ["claude-opus" "codex" "hermes-agent" "a.b_c-1"]]
        (is (nil? (home-apply/validate (merge base {:from from}))) from)))
    (testing "run lock"
      (is (= {:result :busy :reason "running"} (rk (assign b t {} :running? true)))))
    (testing "ticket status differs from the card lane"
      (is (= {:result :held :reason "status"} (rk (assign b (ticket :status "blocked") {})))))
    (testing "pending wait"
      (is (= {:result :held :reason "wait"} (rk (assign b (ticket :wait "pending") {}))))
      (is (= :applied (:result (assign b (ticket :wait "consumed") {})))))
    (testing "revision"
      (let [legacy (card 7001 "Ready" :rev nil)]
        (is (= {:result :held :reason "revision"} (rk (assign (board {"Ready" [legacy B]}) t {:line legacy})))))
      (is (= {:result :held :reason "revision"} (rk (assign b (ticket :rev "r9") {})))))
    (testing "duplicate cards"
      (is (= {:result :held :reason "duplicate_cards"}
             (rk (assign (board {"Ready" [A B] "Backlog" [(card 7001 "Backlog")]}) t {})))))
    (testing "line seen before rev changed / another ticket / another lane"
      (is (= {:result :conflict :reason "line_not_found"} (rk (assign b t {:line (str/replace A "rev::r1" "rev::r0")}))))
      (is (= :conflict (:result (assign b t {:line B}))))
      (is (= :conflict (:result (assign b t {:lane "Backlog"})))))))

;; ---------------------------------------------------------------------------
;; 数え上げ: 列 × カードの担当 × 票の担当 × rev × 票の状態 × wait × run の lock

(deftest enumerate-combinations
  (let [n (atom 0)
        writable #{"Backlog" "Ready" "Blocked" "Done"}]
    (doseq [lane lanes ca ["claude-opus" "codex" "boxp" nil] ta ["claude-opus" "codex" "boxp" ""]
            rev-ok? [true false] status-ok? [true false] wait [nil "pending"] running? [false true]]
      (swap! n inc)
      (let [line (card 7001 lane :assignee ca)
            b (board {lane [line B]})
            t (ticket :status (if status-ok? (lane-status lane) (if (= "Blocked" lane) "ready" "blocked"))
                      :assignee ta :rev (if rev-ok? "r1" "r9") :wait wait)
            req (merge base {:lane lane :line line})
            invalid (home-apply/validate req)
            r (or invalid (assign b t req :running? running?))
            want-apply? (boolean (and (writable lane) (= "claude-opus" ca) (= "claude-opus" ta) rev-ok? status-ok?
                                      (nil? wait) (not running?)))]
        (testing (pr-str [lane ca ta rev-ok? status-ok? wait running?])
          (is (= want-apply? (= :applied (:result r))))
          (if (= :applied (:result r))
            (let [i (.indexOf b line) nb (:board r) nt (:ticket r)]
              (is (= (count b) (count nb)))
              (is (= (assoc b i (owned line "r2")) nb) "only the card line, in place: assignee and rev")
              (is (= "boxp" (fm nt "assignee")))
              (is (= "r2" (fm nt "board_rev")))
              (is (= (lane-status lane) (fm nt "status")) "lane and status unchanged"))
            (do (is (nil? (:board r))) (is (nil? (:ticket r)))))
          (when (and (:board r) (:ticket r))
            (is (not (re-find #"assignee::(?!boxp\b)" (nth (:board r) (.indexOf b line)))) "never written to anyone but boxp")))))
    (is (= (* 6 4 4 2 2 2 2) @n))))

(deftest retry-after-partial-write
  (let [b (board {"Ready" [A B]}) t (ticket)
        first-try (assign b t {})
        t2 (:ticket first-try)]
    (testing "ticket written, board not: the board alone is written with the ticket rev"
      (let [r (home-apply/assign {:board b :ticket t2 :date "2026-12-05" :rev "r3" :running? false} base)]
        (is (= :applied (:result r)))
        (is (nil? (:ticket r)) "ticket not written again")
        (is (= (:board first-try) (:board r)) "rev r2 from the ticket")))
    (testing "both written: nothing to write"
      (let [r (assign (:board first-try) t2 {})]
        (is (= :applied (:result r)))
        (is (nil? (:board r))) (is (nil? (:ticket r)))))
    (testing "a run lock makes the retry busy too"
      (doseq [bb [b (:board first-try)]]
        (let [r (assign bb t2 {} :running? true)]
          (is (= {:result :busy :reason "running"} (rk r)))
          (is (nil? (:board r))) (is (nil? (:ticket r))))))
    (testing "card changed since: conflict changed"
      (let [elsewhere (board {"Backlog" [(card 7001 "Backlog" :assignee "codex" :rev "r5")] "Ready" [B]})]
        (is (= {:result :conflict :reason "changed"} (rk (assign elsewhere t2 {}))))))))

;; ---------------------------------------------------------------------------
;; Runner effects on a synthetic vault (real files, runner locks)

(def token "tok-0123456789abcdef")
(defn req [body]
  {:request-method :post :uri "/apply" :headers {"authorization" (str "Bearer " token)}
   :body (java.io.ByteArrayInputStream. (.getBytes (json/generate-string body) "UTF-8"))})

(deftest runner-assign-on-synthetic-vault
  (let [dir (fs/create-temp-dir) vault-dir (str dir) root-dir (str (fs/path dir "root"))
        board-file (str (fs/path dir "Boards" "Task Board.md"))
        t-file (str (fs/path dir "Tickets" "BOXP-7001.md"))]
    (fs/create-dirs (fs/path dir "Boards")) (fs/create-dirs (fs/path dir "Tickets"))
    (spit board-file (str (str/join "\n" (board {"Ready" [A B]})) "\n"))
    (spit t-file (str (str/join "\n" (ticket)) "\n"))
    (with-redefs [vault (constantly vault-dir) root (constantly root-dir) today (constantly "2026-12-04")
                  new-rev (constantly "r2")]
      (let [h (home-apply/handler (home-apply-env token (str (fs/path dir "ledger" "ops.jsonl"))))
            post (fn [body] (let [r (h (req body))] (assoc (json/parse-string (:body r) true) :status (:status r))))]
        (testing "a run lock makes it busy"
          (fs/create-dirs (fs/path root-dir "locks"))
          (spit (str (lock-path "BOXP-7001")) "{}")
          (let [bf (slurp board-file) tf (slurp t-file)]
            (is (= {:result "busy" :reason "running" :status 200}
                   (select-keys (post (merge base {:op_id "op-a000009"})) [:result :reason :status])))
            (is (= [bf tf] [(slurp board-file) (slurp t-file)])))
          (fs/delete (lock-path "BOXP-7001")))
        (is (= {:op_id "op-a000001" :result "applied" :replayed false :status 200} (post base)))
        (is (str/includes? (slurp board-file) (str "## Ready\n\n" (owned A "r2") "\n" B "\n")))
        (is (str/includes? (slurp t-file) "\nassignee: boxp\n"))
        (is (str/includes? (slurp t-file) "\nboard_rev: r2\n"))
        (is (str/ends-with? (slurp t-file) "kohako-home op:op-a000001 担当: claude-opus → boxp\n"))
        (testing "ledger keeps ticket, lane and from"
          (let [l (slurp (str (fs/path dir "ledger" "ops.jsonl")))]
            (is (str/includes? l "\"op\":\"assign\""))
            (is (str/includes? l "\"from\":\"claude-opus\""))
            (is (str/includes? l "\"ticket\":\"BOXP-7001\""))))
        (testing "a board conflict copy holds it"
          (spit (str (fs/path dir "Boards" "Task Board (Conflicted copy).md")) "写し")
          (let [bf (slurp board-file) tf (slurp t-file)]
            (is (= {:result "held" :reason "conflict_copy"}
                   (select-keys (post (merge base {:op_id "op-a000002"})) [:result :reason])))
            (is (= [bf tf] [(slurp board-file) (slurp t-file)])))
          (fs/delete (fs/path dir "Boards" "Task Board (Conflicted copy).md")))
        (testing "a failed board write is 500; the same op id then writes the board once"
          (spit board-file (str (str/join "\n" (board {"Ready" [(card 7001 "Ready" :assignee "codex" :rev "r2") B]})) "\n"))
          (spit t-file (str (str/join "\n" (ticket :assignee "codex" :rev "r2")) "\n"))
          (let [line (card 7001 "Ready" :assignee "codex" :rev "r2")
                body (merge base {:op_id "op-a000003" :line line :from "codex"})
                board-path-str (str (board-path))]
            (with-redefs [write-lines! (let [orig write-lines!]
                                         (fn [p ls] (if (= (str p) board-path-str) (throw (ex-info "disk" {})) (orig p ls))))
                          new-rev (constantly "r3")]
              (is (= 500 (:status (post body)))))
            (is (str/includes? (slurp t-file) "\nassignee: boxp\n"))
            (is (str/includes? (slurp board-file) line) "the board was not written")
            (with-redefs [new-rev (constantly "r4")]
              (is (= "applied" (:result (post body)))))
            (is (str/includes? (slurp board-file) (owned line "r3")))
            (is (= 1 (count (re-seq #"op:op-a000003" (slurp t-file)))))))))))

;; Like move, the run lock is read and both files are written under the ticket guard.
(deftest assign-holds-the-ticket-guard-while-writing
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
            as (future (h (req (merge base {:op_id "op-a000020"}))))]
        (is (true? (deref writing 5000 false)) "the assign reached its write")
        (let [guard (future (with-ticket-lock-guard "BOXP-7001" (constantly :entered)))]
          (is (= :waiting (deref guard 500 :waiting)) "the guard is held while it writes")
          (deliver go-on true)
          (is (= 200 (:status (deref as 5000 nil))))
          (is (= :entered (deref guard 5000 :timeout))))))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
