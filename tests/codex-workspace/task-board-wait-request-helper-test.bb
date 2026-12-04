#!/usr/bin/env bb
;; BOXP-996: the Hermes Task Board helper writes a one-shot wait request.
;; 期待値は vault Projects/task-board-waiting-lane/spec.md 15 章から取る:
;; Ready または Blocked(boxp) の票だけに依頼を書き、盤・rev・レーン・担当は変えない。
;; 依頼中の票・In Progress・Waiting・条件なし・形式不正・自分の run の票は拒否。
;; show --json は依頼の状態（pending/applied/refused）を返す。
(ns task-board-wait-request-helper-test
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing run-tests]]))

(def root (-> (io/file *file*) .getParentFile .getParentFile .getParent))
(def helper (str root "/docker/hermes-agent/skills/obsidian-task-board/bin/task-board.bb"))

(def board-content
  (str "---\n\nkanban-plugin: board\n\n---\n\n## Backlog\n\n## Ready\n\n"
       "- [ ] [[Tickets/BOXP-2|BOXP-2: ready]] #ticket status::ready priority::medium assignee::claude-opus rev::r2\n\n"
       "## In Progress\n\n"
       "- [ ] [[Tickets/BOXP-3|BOXP-3: running]] #ticket status::in-progress priority::medium assignee::claude-opus rev::r3\n\n"
       "## Waiting\n\n"
       "- [ ] [[Tickets/BOXP-1|BOXP-1: t]] #ticket status::waiting priority::medium assignee::claude-opus rev::r1 wait::BOXP-2\n\n"
       "## Blocked\n\n"
       "- [ ] [[Tickets/BOXP-4|BOXP-4: blocked]] #ticket status::blocked priority::medium assignee::boxp rev::r4\n"
       "- [ ] [[Tickets/BOXP-5|BOXP-5: blocked other]] #ticket status::blocked priority::medium assignee::claude-opus rev::r5\n\n"
       "## Done\n\n"))

(defn ticket-content [id status assignee rev]
  (str "---\nid: " id "\ntype: task\nboard_rev: " rev "\nstatus: " status "\npriority: medium\nassignee: " assignee
       "\ntags:\n  - ticket\n---\n\n# " id ": t\n\n## Summary\n\nS.\n\n## Notes\n\n- seed\n"))

(defn new-vault []
  (let [vault (fs/path (fs/create-temp-dir {:prefix "wait-request-helper-"}) "vault")]
    (fs/create-dirs (fs/path vault "Boards"))
    (fs/create-dirs (fs/path vault "Tickets"))
    (spit (str (fs/path vault "Boards" "Task Board.md")) board-content)
    (doseq [[id status assignee rev] [["BOXP-1" "waiting" "claude-opus" "r1"] ["BOXP-2" "ready" "claude-opus" "r2"]
                                      ["BOXP-3" "in-progress" "claude-opus" "r3"] ["BOXP-4" "blocked" "boxp" "r4"]
                                      ["BOXP-5" "blocked" "claude-opus" "r5"]]]
      (spit (str (fs/path vault "Tickets" (str id ".md"))) (ticket-content id status assignee rev)))
    (str vault)))

(defn run [vault & args]
  @(p/process (into ["bb" helper] (concat args ["--vault" vault]))
              {:out :string :err :string
               :extra-env {"CODEX_TASK_BOARD_RUN_ID" "" "CODEX_TASK_BOARD_TICKET" ""}}))
(defn run-env [env vault & args]
  @(p/process (into ["bb" helper] (concat args ["--vault" vault])) {:out :string :err :string :extra-env env}))
(defn board [vault] (slurp (str (fs/path vault "Boards" "Task Board.md"))))
(defn ticket [vault id] (slurp (str (fs/path vault "Tickets" (str id ".md")))))
(defn fm-value [text k] (second (re-find (re-pattern (str "(?m)^" k ": (.*)$")) text)))
(defn request-fields [text]
  (into {} (for [kv (str/split (or (fm-value text "wait_request") "") #";") :when (str/includes? kv "=")]
             (let [[k v] (str/split kv #"=" 2)] [k v]))))

(def until "2099-01-01T00:00:00Z")

(deftest a-blocked-owner-ticket-gets-a-request
  (let [vault (new-vault)
        before-board (board vault)
        r (run vault "request-wait" "BOXP-4" "--until" until "--assignee" "claude-opus" "--by" "hermes-agent" "--reply-id" "abc-1" "--json")
        t (ticket vault "BOXP-4")
        req (request-fields t)]
    (is (zero? (:exit r)) (:err r))
    (testing "the request carries the conditions, the resume assignee and the revision"
      (is (re-matches #"wr-[0-9a-f-]{36}" (get req "id")))
      (is (= {"until" until "assignee" "claude-opus" "by" "hermes-agent" "reply" "abc-1" "rev" "r4"}
             (select-keys req ["until" "assignee" "by" "reply" "rev"])))
      (is (some? (get req "at")))
      (is (nil? (get req "for"))))
    (testing "the board, the revision, the lane and the assignee stay"
      (is (= before-board (board vault)))
      (is (= ["r4" "blocked" "boxp"] [(fm-value t "board_rev") (fm-value t "status") (fm-value t "assignee")])))
    (testing "a Notes line names the request"
      (is (str/includes? t (str "待機登録依頼: id=" (get req "id")))))
    (testing "the JSON result names the request"
      (is (= (get req "id") (:request-id (json/parse-string (:out r) true)))))
    (testing "show reports the request as pending"
      (let [s (json/parse-string (:out (run vault "show" "BOXP-4" "--json")) true)]
        (is (= {:id (get req "id") :state "pending"} (select-keys (:wait-request s) [:id :state])))))))

(deftest a-ready-ticket-gets-a-dependency-request
  (let [vault (new-vault)
        r (run vault "request-wait" "BOXP-2" "--for" "BOXP-4,BOXP-5" "--deadline" until "--assignee" "claude-sonnet" "--by" "hermes-agent")
        req (request-fields (ticket vault "BOXP-2"))]
    (is (zero? (:exit r)) (:err r))
    (is (= {"for" "BOXP-4,BOXP-5" "deadline" until "assignee" "claude-sonnet" "rev" "r2"}
           (select-keys req ["for" "deadline" "assignee" "rev"])))
    (is (= "ready" (fm-value (ticket vault "BOXP-2") "status")))))

(deftest refused-requests-write-nothing
  (doseq [[label args] [["In Progress" ["BOXP-3" "--until" until]]
                        ["Waiting (cancel first)" ["BOXP-1" "--until" until]]
                        ["Blocked with an agent assignee" ["BOXP-5" "--until" until]]
                        ["no condition" ["BOXP-4"]]
                        ["unreadable time" ["BOXP-4" "--until" "tomorrow"]]
                        ["self dependency" ["BOXP-4" "--for" "BOXP-4"]]
                        ["malformed dependency" ["BOXP-4" "--for" "BOXP-x"]]
                        ["more than 5 dependencies" ["BOXP-4" "--for" "BOXP-11,BOXP-12,BOXP-13,BOXP-14,BOXP-15,BOXP-16"]]
                        ["deadline without a dependency" ["BOXP-4" "--until" until "--deadline" until]]
                        ["a space in by" ["BOXP-4" "--until" until "--by-override"]]]]
    (testing label
      (let [vault (new-vault)
            before [(board vault) (ticket vault "BOXP-1") (ticket vault "BOXP-3") (ticket vault "BOXP-4") (ticket vault "BOXP-5")]
            extra (if (= label "a space in by") ["--assignee" "claude-opus" "--by" "hermes agent"] ["--assignee" "claude-opus" "--by" "hermes-agent"])
            r (apply run vault "request-wait" (concat (remove #{"--by-override"} args) extra))]
        (is (not (zero? (:exit r))) label)
        (is (= before [(board vault) (ticket vault "BOXP-1") (ticket vault "BOXP-3") (ticket vault "BOXP-4") (ticket vault "BOXP-5")]) label))))
  (testing "--assignee and --by are required"
    (let [vault (new-vault)]
      (is (not (zero? (:exit (run vault "request-wait" "BOXP-4" "--until" until "--by" "hermes-agent")))))
      (is (not (zero? (:exit (run vault "request-wait" "BOXP-4" "--until" until "--assignee" "claude-opus"))))))))

(deftest a-pending-request-is-not-overwritten
  (let [vault (new-vault)
        _ (run vault "request-wait" "BOXP-4" "--until" until "--assignee" "claude-opus" "--by" "hermes-agent")
        before (ticket vault "BOXP-4")
        r (run vault "request-wait" "BOXP-4" "--for" "BOXP-2" "--assignee" "claude-opus" "--by" "hermes-agent")]
    (is (not (zero? (:exit r))))
    (is (str/includes? (:err r) "pending"))
    (is (= before (ticket vault "BOXP-4")))))

(deftest a-resolved-request-can-be-followed-by-a-new-one
  (let [vault (new-vault)
        _ (run vault "request-wait" "BOXP-4" "--until" until "--assignee" "claude-opus" "--by" "hermes-agent")
        id (get (request-fields (ticket vault "BOXP-4")) "id")
        path (str (fs/path vault "Tickets" "BOXP-4.md"))]
    ;; the runner's result for that id (spec 15: wait_request_result)
    (spit path (str/replace-first (slurp path) "\nboard_rev:" (str "\nwait_request_result: id=" id ";state=refused;reason=stale;at=2026-12-04T00:00:00Z\nboard_rev:")))
    (testing "show reports the runner's result"
      (let [s (json/parse-string (:out (run vault "show" "BOXP-4" "--json")) true)]
        (is (= {:id id :state "refused" :reason "stale"} (select-keys (:wait-request s) [:id :state :reason])))))
    (let [r (run vault "request-wait" "BOXP-4" "--for" "BOXP-2" "--assignee" "claude-opus" "--by" "hermes-agent")
          req (request-fields (ticket vault "BOXP-4"))]
      (is (zero? (:exit r)) (:err r))
      (is (not= id (get req "id")))
      (is (= "BOXP-2" (get req "for"))))))

(deftest the-run-of-the-ticket-cannot-request
  (let [vault (new-vault)
        before (ticket vault "BOXP-2")
        r (run-env {"CODEX_TASK_BOARD_RUN_ID" "run-1" "CODEX_TASK_BOARD_TICKET" "BOXP-2"}
                   vault "request-wait" "BOXP-2" "--until" until "--assignee" "claude-opus" "--by" "hermes-agent")]
    (is (not (zero? (:exit r))))
    (is (= before (ticket vault "BOXP-2")))))

(deftest a-ticket-the-runner-has-claimed-for-a-run-is-refused
  ;; codex review of arch#16091: the runner's start claim writes status
  ;; in-progress under the shared ticket lock before it moves the card, so a
  ;; request after the claim meets a Ready card whose ticket is no longer ready.
  (let [vault (new-vault)
        path (str (fs/path vault "Tickets" "BOXP-2.md"))
        _ (spit path (str/replace-first (slurp path) "status: ready" "status: in-progress"))
        before (ticket vault "BOXP-2")
        r (run vault "request-wait" "BOXP-2" "--until" until "--assignee" "claude-opus" "--by" "hermes-agent")]
    (is (not (zero? (:exit r))))
    (is (= before (ticket vault "BOXP-2")))))

(deftest dry-run-writes-nothing
  (let [vault (new-vault)
        before (ticket vault "BOXP-4")
        r (run vault "request-wait" "BOXP-4" "--until" until "--assignee" "claude-opus" "--by" "hermes-agent" "--dry-run" "--json")]
    (is (zero? (:exit r)) (:err r))
    (is (true? (:dry-run (json/parse-string (:out r) true))))
    (is (= before (ticket vault "BOXP-4")))))

(deftest manual-waiting-is-still-refused-and-points-to-request-wait
  (let [r (run (new-vault) "update" "BOXP-2" "--lane" "Waiting")]
    (is (not (zero? (:exit r))))
    (is (str/includes? (:err r) "request-wait"))))

;; codex review of arch#16091 (spec 15 P0 対応): the request replaces the ticket
;; through a temp file and a rename, so an interruption never leaves an empty or
;; half-written ticket. A rename gives the path a new file: a hard link made
;; before still holds the old content (an in-place truncate+write would change it).
(deftest the-request-replaces-the-ticket-atomically
  (let [vault (new-vault)
        path (fs/path vault "Tickets" "BOXP-4.md")
        link (fs/path vault "BOXP-4.before")
        before (ticket vault "BOXP-4")]
    (fs/create-link link path)
    (let [r (run vault "request-wait" "BOXP-4" "--until" until "--assignee" "claude-opus" "--by" "hermes-agent" "--json")]
      (is (zero? (:exit r)) (:err r))
      (is (= before (slurp (str link))) "the old file is replaced, not rewritten in place")
      (is (some? (fm-value (ticket vault "BOXP-4") "wait_request")))
      (is (empty? (filter #(str/ends-with? (str (fs/file-name %)) ".tmp") (fs/list-dir (fs/path vault "Tickets"))))
          "no temp file is left"))))

;; spec 15 P1 対応: the helper only writes the request; it is unconfirmed until the
;; runner's result (another replica may start the run before the request arrives).
(deftest the-result-says-the-request-is-unconfirmed
  (let [r (run (new-vault) "request-wait" "BOXP-2" "--until" until "--assignee" "claude-opus" "--by" "hermes-agent" "--json")
        out (json/parse-string (:out r) true)]
    (is (zero? (:exit r)) (:err r))
    (is (= "pending" (:state out)))
    (is (str/includes? (str (:message out)) "未確定"))))

;; spec 15 (codex review of arch#16091 head ea0887e): the request carries the
;; run epoch of the ticket, so the runner tells a request made after a run from
;; one made before it without reading a lane.
(deftest the-request-carries-the-run-epoch-of-the-ticket
  (let [vault (new-vault)
        path (str (fs/path vault "Tickets" "BOXP-2.md"))]
    (spit path (str/replace (slurp path) "status: ready\n" "status: ready\nrun_epoch: re-abc\n"))
    (let [r (run vault "request-wait" "BOXP-2" "--until" until "--assignee" "claude-opus" "--by" "h")]
      (is (zero? (:exit r)) (:err r))
      (is (= "re-abc" (get (request-fields (ticket vault "BOXP-2")) "epoch")))))
  (testing "a ticket no run has claimed yet gives no epoch"
    (let [vault (new-vault)]
      (run vault "request-wait" "BOXP-4" "--until" until "--assignee" "claude-opus" "--by" "h")
      (is (not (contains? (request-fields (ticket vault "BOXP-4")) "epoch"))))))

(defn add-ready-without-rev!
  "本番の Ready カードは rev:: を持たない（Owner や helper の update --lane Ready は rev を落とす）。
  BOXP-6: カード・票とも rev なし。BOXP-7: 票だけ board_rev あり（同期の途中）。"
  [vault]
  (let [bpath (str (fs/path vault "Boards" "Task Board.md"))]
    (spit bpath (str/replace (slurp bpath) "## In Progress\n"
                             (str "- [ ] [[Tickets/BOXP-6|BOXP-6: ready no rev]] #ticket status::ready priority::medium assignee::boxp\n"
                                  "- [ ] [[Tickets/BOXP-7|BOXP-7: ready half synced]] #ticket status::ready priority::medium assignee::boxp\n\n"
                                  "## In Progress\n"))))
  (spit (str (fs/path vault "Tickets" "BOXP-6.md"))
        (str/replace (ticket-content "BOXP-6" "ready" "boxp" "x") "board_rev: x\n" ""))
  (spit (str (fs/path vault "Tickets" "BOXP-7.md")) (ticket-content "BOXP-7" "ready" "boxp" "r7"))
  vault)

(deftest a-ready-ticket-without-a-revision-gets-a-request
  ;; spec 15「受け付ける票」: rev はカードと票で同じであればよく、両方に無いのも同じ。
  (let [vault (add-ready-without-rev! (new-vault))
        before-board (board vault)
        r (run vault "request-wait" "BOXP-6" "--until" until "--assignee" "claude-sonnet" "--by" "hermes-agent")
        t (ticket vault "BOXP-6")
        req (request-fields t)]
    (is (zero? (:exit r)) (:err r))
    (is (re-matches #"wr-[0-9a-f-]{36}" (str (get req "id"))))
    (testing "no rev field when the card has none (the runner then checks the lane and status itself)"
      (is (nil? (get req "rev"))))
    (is (= before-board (board vault)))
    (is (= ["ready" "boxp" nil] [(fm-value t "status") (fm-value t "assignee") (fm-value t "board_rev")]))))

(deftest a-ready-ticket-whose-revision-differs-from-the-card-is-still-pending-sync
  (let [vault (add-ready-without-rev! (new-vault))
        before (ticket vault "BOXP-7")
        r (run vault "request-wait" "BOXP-7" "--until" until "--assignee" "claude-sonnet" "--by" "hermes-agent")]
    (is (not (zero? (:exit r))))
    (is (str/includes? (:err r) "pending sync"))
    (is (= before (ticket vault "BOXP-7")))))

(let [{:keys [fail error]} (run-tests 'task-board-wait-request-helper-test)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
