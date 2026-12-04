#!/usr/bin/env bb
;; BOXP-1034: a P0/P1 review finding the Owner accepted passes the codex-review gate
;; only for the same PR and head, when it is a [prior:Hn] finding seen at that head at
;; exactly the same location and one of its Hn is the very finding `key` of the review
;; `run-id`. The acceptance is the Owner's latest instruction in force: an Owner-path
;; 【承認】 `所見受容: owner/repo#N@head run-id key` with the Owner's reply, the same
;; whether the Owner wrote it or Kohako (hermes-agent) relayed it; a later withdrawal
;; (【取消】 or `所見受容取消:`) wins over it and a later acceptance over the withdrawal.
;; Kohako's own proposal (no reply) and a worker's item are not the Owner's.
;; Expected values come from Projects/task-board-review-owner-acceptance/spec.md
;; (Obsidian vault), not from the implementation. All data is synthetic.
(require '[clojure.test :refer [deftest is testing run-tests]] '[clojure.string :as str] '[babashka.fs :as fs])
(System/setProperty "babashka.file" "/tmp/load-runner.bb")
(load-file "docker/codex-workspace/task-board/task_board_runner.bb")
(load-file "docker/codex-workspace/task-board/task_board_todos.bb")
(in-ns 'user)

(def todos-ns (the-ns 'task-board-todos))
(defn todos [sym] @(ns-resolve todos-ns sym))

(def base-ticket "---\nid: BOXP-1\nstatus: in-progress\nassignee: claude-opus\n---\n\n# BOXP-1: t\n\n## Summary\n\ns\n\n## Plan\n\n## Notes\n")

(defn add-condition [text kind body source & {:as extra}]
  (binding [*err* (java.io.StringWriter.)]
    ((todos 'conditions-add) text (merge {:kind kind :text body :source source} extra))))

(defn cancel [text cd & {:as extra}]
  (binding [*err* (java.io.StringWriter.)]
    ((todos 'conditions-cancel) text (merge {:source "hermes-agent" :reason "撤回"} extra) cd)))

(def pr-url "https://github.com/boxp/example/pull/16136")
(def head "5512537aa6bab46f699e5274797228258f113833")
(def file "terraform/cloudflare/example/tunnel.tf")
(def run1 "20261204T010000Z-11111111-1111-1111-1111-111111111111")
(def run2 "20261204T020000Z-22222222-2222-2222-2222-222222222222")
(def run3 "20261204T030000Z-33333333-3333-3333-3333-333333333333")
(def run4 "20261204T040000Z-44444444-4444-4444-4444-444444444444")

(def h2 {:id "H2" :severity "P0" :location (str file ":17") :description "[new:missed] 新tokenが届く前に全接続が切れる"})
(def h6 {:id "H6" :severity "P0" :location (str file ":30") :description "[new:missed] 別の経路で入口が止まる"})

(def history
  {:runs [{:label "R1" :run-id run1 :head "5512537" :items [{:id "H1" :severity "P0" :location (str file ":17") :description "old"}]}
          {:label "R2" :run-id run2 :head "5512537" :items [h2
                                                             {:id "H3" :severity "P2" :location "terraform/cloudflare/example/main.tf:3" :description "x"}
                                                             h6]}
          {:label "R3" :run-id run3 :head "64b933e" :items [{:id "H4" :severity "P0" :location (str file ":17") :description "other head"}]}]
   :gaps []})

(defn token
  "The token for `item` of `run` (defaults: H2 of run2, boxp/example#16136@5512537)."
  [& {:keys [item run pr hd] :or {item h2 run run2 pr "boxp/example#16136" hd "5512537"}}]
  (let [[repo n] (str/split pr #"#")]
    (str "所見受容: " repo "#" n "@" hd " " run " " (owner-acceptance-key item))))

(def tok (token))
(def tok-basis {:pr "boxp/example#16136" :head "5512537" :run run2 :key (owner-acceptance-key h2)})
;; Kohako relays the Owner's reply (the usual path).
(def approved (add-condition base-ticket "承認" (str tok " CD-09 で受容した一時停止の危険") "hermes-agent" :reply-id "r1"))

(defn finding [sev loc desc]
  {:severity sev :location loc :description desc
   :line (str "CODEX_REVIEW_FINDING: " sev " | " loc " | " desc)})

(def accepted-p0 (finding "P0" (str file ":17") "[prior:H2] 新tokenが届く前に全接続が切れると入口が止まる"))

(defn judge [text blocking & {:keys [h hist url] :or {h head hist history url pr-url}}]
  (owner-accepted-findings {:pr-url url :head h :blocking blocking :history hist
                            :basis (owner-accepted-findings-basis text)}))

(defn basis-keys [text] (mapv #(select-keys % [:pr :head :run :key]) (owner-accepted-findings-basis text)))

(deftest key-names-one-finding
  (testing "the key ignores the leading tags, not the location or the text"
    (is (= (owner-acceptance-key h2) (owner-acceptance-key (assoc h2 :description "[prior:H1] 新tokenが届く前に全接続が切れる"))))
    (is (not= (owner-acceptance-key h2) (owner-acceptance-key h6)))
    (is (not= (owner-acceptance-key h2) (owner-acceptance-key (assoc h2 :location (str file ":17:5")))))
    (is (re-matches #"[0-9a-f]{16}" (owner-acceptance-key h2)))))

;; Spec rule 1: whose instruction it is depends on its origin, not on who typed the line.
(deftest owner-instruction-by-origin
  (testing "relayed by Kohako (hermes-agent, reply_id) -> the Owner's"
    (is (= [tok-basis] (basis-keys approved)))
    (is (= "CD-01" (:cd (first (owner-accepted-findings-basis approved))))))
  (testing "relayed by Kohako from an event -> the Owner's"
    (is (= [tok-basis] (basis-keys (add-condition base-ticket "承認" tok "hermes-agent" :event "e1")))))
  (testing "the Owner directly (owner / boxp) -> the same weight"
    (is (= [tok-basis] (basis-keys (add-condition base-ticket "承認" tok "owner" :reply-id "r1"))))
    (is (= [tok-basis] (basis-keys (add-condition base-ticket "承認" tok "boxp" :event "e1")))))
  (testing "Kohako's own proposal (no Owner reply) -> not an instruction"
    (let [t (str/replace approved #" reply_id=r1" "")]
      (is (not (str/includes? t "reply_id")))
      (is (empty? (basis-keys t)))))
  (testing "Kohako's or a worker's 【制約】/【要確認】 -> not an acceptance"
    (is (empty? (basis-keys (add-condition base-ticket "制約" tok "hermes-agent"))))
    (is (empty? (basis-keys (add-condition base-ticket "制約" tok "claude-opus"))))
    (is (empty? (basis-keys (add-condition base-ticket "要確認" tok "claude-opus")))))
  (testing "a worker-sourced line written by hand as 【承認】 -> not the Owner's"
    (let [t (str/replace approved "由来: hermes-agent" "由来: claude-opus")]
      (is (empty? (basis-keys t)))))
  (testing "several tokens in one item"
    (is (= 2 (count (basis-keys (add-condition base-ticket "承認" (str tok " " (token :item h6)) "hermes-agent" :reply-id "r1")))))))

(deftest basis-from-conditions
  (testing "a cancelled approval"
    (is (empty? (basis-keys (cancel approved "CD-01")))))
  (testing "an approval rewritten by hand"
    (is (empty? (basis-keys (str/replace approved "@5512537" "@64b933e")))))
  (testing "an unsealed ticket"
    (is (empty? (basis-keys (str/replace approved #"(?m)^conditions_seal: .*\n" "")))))
  (testing "a token only in Notes"
    (is (empty? (basis-keys (str base-ticket "- 2026-12-04: " tok "\n")))))
  (testing "a head shorter than 7 hex digits is not a token"
    (is (empty? (basis-keys (add-condition base-ticket "承認" (token :hd "551253") "hermes-agent" :reply-id "r1")))))
  (testing "a leftover signature field does not change the token"
    (is (= [tok-basis] (basis-keys (add-condition base-ticket "承認" (str tok " sig:AAAA") "hermes-agent" :reply-id "r1"))))))

;; Spec rule 1b: the latest Owner instruction in force about a token decides.
(deftest latest-instruction-wins
  (testing "withdrawn by 【取消】 -> not in force"
    (is (empty? (basis-keys (cancel approved "CD-01")))))
  (testing "withdrawn later by a 所見受容取消 item (any source; narrowing) -> not in force"
    (is (empty? (basis-keys (add-condition approved "制約" (str/replace tok "所見受容:" "所見受容取消:") "hermes-agent"))))
    (is (empty? (basis-keys (add-condition approved "制約" (str/replace tok "所見受容:" "所見受容取消:") "claude-opus")))))
  (testing "accepted again after the withdrawal -> in force (the later one)"
    (let [t (-> (cancel approved "CD-01") (add-condition "承認" (str tok " 再受容") "hermes-agent" :reply-id "r2"))]
      (is (= [tok-basis] (basis-keys t)))
      (is (= "CD-02" (:cd (first (owner-accepted-findings-basis t)))))))
  (testing "accepted again after a 所見受容取消 -> in force"
    (let [t (-> approved
                (add-condition "制約" (str/replace tok "所見受容:" "所見受容取消:") "hermes-agent")
                (add-condition "承認" (str tok " 再受容") "owner" :reply-id "r3"))]
      (is (= [tok-basis] (basis-keys t)))))
  (testing "a withdrawal after the re-acceptance -> not in force"
    (let [t (-> (cancel approved "CD-01")
                (add-condition "承認" (str tok " 再受容") "hermes-agent" :reply-id "r2")
                (add-condition "制約" (str/replace tok "所見受容:" "所見受容取消:") "hermes-agent"))]
      (is (empty? (basis-keys t)))))
  (testing "a correction (置換) replaces the old token with the new one"
    (let [tok6 (token :item h6)
          t (-> approved (add-condition "承認" tok6 "hermes-agent" :reply-id "r2")
                (cancel "CD-01" :reason-kind "置換" :replaced-by "CD-02" :reason "所見を取り違えた"))]
      (is (= [(assoc tok-basis :key (owner-acceptance-key h6))] (basis-keys t)))))
  (testing "Kohako's own (unreplied) re-acceptance does not override the withdrawal"
    (let [t (-> (cancel approved "CD-01") (add-condition "承認" (str tok " 再受容") "hermes-agent" :reply-id "r2"))
          t (str/replace t #" reply_id=r2" "")]
      (is (empty? (basis-keys t)))))
  (testing "a withdrawal of another token does not touch this one"
    (is (= [tok-basis] (basis-keys (add-condition approved "制約" (str/replace (token :item h6) "所見受容:" "所見受容取消:") "hermes-agent")))))
  (testing "pure rule on an ordered list"
    (is (true? (owner-acceptance-latest-in-force? [[1 :accept] [3 :revoke] [5 :accept]])))
    (is (false? (owner-acceptance-latest-in-force? [[1 :accept] [3 :revoke]])))
    (is (false? (owner-acceptance-latest-in-force? [[5 :revoke] [3 :accept]])))
    (is (false? (owner-acceptance-latest-in-force? [])))))

(deftest spec-example-table
  (testing "row 1: same PR and head, [prior:Hn] is the accepted finding -> passes, CD-01"
    (let [r (judge approved [accepted-p0])]
      (is (= ["CD-01"] (:ids r)))
      (is (= 1 (count (:items r))))))
  (testing "a URL spelled differently is the same PR"
    (is (some? (judge approved [accepted-p0] :url "https://github.com/BOXP/Example/pull/16136/files"))))
  (testing "row 2: [new:missed] -> stops"
    (is (nil? (judge approved [(finding "P0" (str file ":17") "[new:missed] 新tokenが届く前に")]))))
  (testing "untagged -> stops"
    (is (nil? (judge approved [(finding "P0" (str file ":17") "新tokenが届く前に")]))))
  (testing "row 3: an extra P1 not accepted -> stops (all are needed)"
    (is (nil? (judge approved [accepted-p0 (finding "P1" "terraform/cloudflare/example/main.tf:3" "[prior:H3] x")]))))
  (testing "row 4: another head -> stops"
    (is (nil? (judge approved [(finding "P0" (str file ":17") "[prior:H4] same")] :h "64b933e000000000000000000000000000000000"))))
  (testing "row 5: unknown reviewed head -> stops"
    (is (nil? (judge approved [accepted-p0] :h nil))))
  (testing "row 6: cancelled approval -> stops"
    (is (nil? (judge (cancel approved "CD-01") [accepted-p0]))))
  (testing "row 7: token only as a constraint -> stops"
    (is (nil? (judge (add-condition base-ticket "制約" tok "claude-opus") [accepted-p0]))))
  (testing "another PR -> stops"
    (is (nil? (judge approved [accepted-p0] :url "https://github.com/boxp/example/pull/16137")))))

(deftest prior-linkage
  (testing "a [prior:Hn] from a run at another head does not count"
    (is (nil? (judge approved [(finding "P0" (str file ":17") "[prior:H4] same")]))))
  (testing "every tagged Hn must be at the head and at the same location"
    (is (some? (judge approved [(finding "P0" (str file ":17") "[prior:H1] [prior:H2] same")])))
    (is (nil? (judge approved [(finding "P0" (str file ":17") "[prior:H2] [prior:H4] same")])))
    (is (nil? (judge approved [(finding "P0" (str file ":17") "[prior:H2] [prior:H3] same")]))))
  (testing "an Hn outside the history does not count"
    (is (nil? (judge approved [(finding "P0" (str file ":17") "[prior:H9] same")]))))
  (testing "the finding's own location must match the accepted one"
    (is (nil? (judge approved [(finding "P0" "terraform/cloudflare/example/other.tf:17" "[prior:H2] same")])))
    (is (nil? (judge approved [(finding "P0" (str file ":18") "[prior:H2] same")]))))
  (testing "no blocking finding -> nothing to accept"
    (is (nil? (judge approved [])))))

;; codex review of arch#16160 (2nd): the token names one finding, not a file.
(deftest one-finding-not-the-whole-file
  (testing "another P0 of the same review and file, with its own correct Hn -> stops"
    (is (nil? (judge approved [accepted-p0 (finding "P0" (str file ":30") "[prior:H6] 別の経路で入口が止まる")]))))
  (testing "that other P0 alone -> stops"
    (is (nil? (judge approved [(finding "P0" (str file ":30") "[prior:H6] 別の経路で入口が止まる")]))))
  (testing "both accepted -> passes"
    (let [t (add-condition base-ticket "承認" (str tok " " (token :item h6)) "hermes-agent" :reply-id "r1")]
      (is (some? (judge t [accepted-p0 (finding "P0" (str file ":30") "[prior:H6] 別の経路で入口が止まる")]))))))

;; codex review of arch#16160 (2nd): `demo` line 12 col 5 and the real file `demo:12`
;; line 5 are different locations; nothing is cut off.
(deftest suffix-like-file-name-is-not-cut
  (let [hd1 {:id "H1" :severity "P0" :location "demo:12" :description "x"}
        hd2 {:id "H2" :severity "P0" :location "demo:12:5" :description "y"}
        hist {:runs [{:label "R1" :run-id run2 :head "5512537" :items [hd1 hd2]}] :gaps []}
        t (add-condition base-ticket "承認" (token :item hd1) "hermes-agent" :reply-id "r1")]
    (testing "the accepted finding -> passes"
      (is (some? (judge t [(finding "P0" "demo:12" "[prior:H1] x")] :hist hist))))
    (testing "the other file's finding with its own Hn -> stops"
      (is (nil? (judge t [(finding "P0" "demo:12:5" "[prior:H2] y")] :hist hist))))
    (testing "the other file's finding tagged with the accepted Hn -> stops"
      (is (nil? (judge t [(finding "P0" "demo:12:5" "[prior:H1] y")] :hist hist))))
    (testing "a/ and b/ are other locations"
      (is (nil? (judge t [(finding "P0" "a/demo:12" "[prior:H1] x")] :hist hist)))
      (is (nil? (judge t [(finding "P0" "b/demo:12" "[prior:H1] x")] :hist hist))))))

(deftest later-finding-at-same-head-is-not-accepted
  ;; The Owner read run2. run4 (same head, later) reported a new P0 as H5.
  (let [hist (update history :runs conj {:label "R4" :run-id run4 :head "5512537"
                                         :items [{:id "H5" :severity "P0" :location (str file ":40") :description "later"}
                                                 {:id "H7" :severity "P0" :location (str file ":17") :description "same again"}]})]
    (testing "tagged only with the later run's Hn -> stops"
      (is (nil? (judge approved [(finding "P0" (str file ":40") "[prior:H5] later")] :hist hist))))
    (testing "tagged with an Hn of an earlier run the Owner did not name -> stops"
      (is (nil? (judge approved [(finding "P0" (str file ":17") "[prior:H1] old")] :hist hist))))
    (testing "the accepted finding reported again in run4 and tagged with both -> passes"
      (is (some? (judge approved [(finding "P0" (str file ":17") "[prior:H2] [prior:H7] same")] :hist hist))))))

(deftest findings-record
  (testing "the Notes record says accepted, not resolved, and closes the unresolved record"
    (let [g {:ok? true :checked-pr-urls [pr-url] :checked-pr-heads {pr-url head}
             :owner-accepted {pr-url {:count 1 :ids ["CD-01"] :path "/r/x-owner-accepted.md"}}}
          prior {pr-url {:id "aaaaaaaaaaaa" :kind :blocking}}
          es (review-findings-entries "BOXP-1" "run9" g prior)
          e (first es)]
      (is (= 1 (count es)))
      (is (str/includes? (:note e) "レビュー本人受容で通過"))
      (is (not (str/includes? (:note e) "レビュー所見解消")))
      (doseq [part ["CD-01" "P0/P1 1件" "aaaaaaaaaaaa" "5512537" "/r/x-owner-accepted.md"]]
        (is (str/includes? (:note e) part) part))
      (let [steps (review-findings-note-steps [(str "- 2026-12-04: " (:note e))])]
        (is (= {pr-url {:id (:id e) :kind :resolved :after (:id e)}}
               (reduce review-findings-state-step {pr-url {:id "aaaaaaaaaaaa" :kind :blocking}} steps))))))
  (testing "a PR passed without acceptance keeps the resolved record"
    (let [g {:ok? true :checked-pr-urls [pr-url] :checked-pr-heads {pr-url head}}
          es (review-findings-entries "BOXP-1" "run9" g {pr-url {:id "aaaaaaaaaaaa" :kind :blocking}})]
      (is (str/includes? (:note (first es)) "レビュー所見解消")))))

;; ---------------------------------------------------------------------------
;; Isolated end-to-end: run-codex-review! and review-gate! with a fake codex and gh.

(def e2e-pr "https://github.com/boxp/arch/pull/100")
(def e2e-head "5512537aa6bab46f699e5274797228258f113833")
(def e2e-base "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee")
(def r-prev "20261204T110000Z-11111111-1111-1111-1111-111111111111")
(def r-now "20261204T120000Z-77777777-7777-7777-7777-777777777777")
(def e2e-file "terraform/x/tunnel.tf")
(def e2e-item {:severity "P0" :location (str e2e-file ":17") :description "[new:missed] 入口が止まる"})

(defn fake-review [output]
  (fn [cmd _opts]
    (let [i (.indexOf ^java.util.List cmd "--output-last-message")]
      (when (>= i 0) (spit (nth cmd (inc i)) output)))
    (delay {:exit 0 :out "" :err ""})))

(defn with-e2e [ticket f]
  (let [dir (fs/create-temp-dir)
        vault-dir (fs/path dir "vault")
        runs (fs/path dir "root" "runs" "BOXP-1")
        prev (fs/path runs r-prev)]
    (fs/create-dirs (fs/path vault-dir "Tickets"))
    (spit (str (fs/path vault-dir "Tickets" "BOXP-1.md")) ticket)
    (fs/create-dirs prev)
    (spit (str (fs/path prev "codex-review-boxp__arch-100.md"))
          (str "CODEX_REVIEW_RESULT: issues\nCODEX_REVIEW_FINDING: P0 | " e2e-file ":17 | [new:missed] 入口が止まる\n"))
    (spit (str (fs/path prev "summary.edn")) (pr-str {:review-gate {:ok? false :gate :codex-review :url e2e-pr :head e2e-head}}))
    (try
      (with-redefs [root (fn [] (str (fs/path dir "root"))) vault (fn [] (str vault-dir)) log! (fn [& _] nil)
                    review-context-pr-info (fn [_] {:title "t" :state "OPEN" :headRefOid e2e-head :files []})
                    run-string! (fn [& _] "diff --git a/x b/x\n+x\n")
                    record-codex-review-usage! (fn [& _] nil)]
        (f {:run (fs/create-dirs (fs/path runs r-now))}))
      (finally (fs/delete-tree dir)))))

(def e2e-approved
  (add-condition base-ticket "承認" (token :item e2e-item :run r-prev :pr "boxp/arch#100") "hermes-agent" :reply-id "r1"))

(defn e2e-output [tag]
  (str "CODEX_REVIEW_RESULT: issues\n"
       "CODEX_REVIEW_FINDING: P0 | " e2e-file ":17 | " tag " 入口が止まる\n"
       "CODEX_REVIEW_PRIOR: H1 | unresolved | 残る\n"))

(deftest e2e-accepted-review-passes
  (with-e2e e2e-approved
    (fn [{:keys [run]}]
      (with-redefs [p/process (fake-review (e2e-output "[prior:H1]"))]
        (let [r (run-codex-review! (str run) e2e-pr {:ticket-id "BOXP-1" :pr-urls [e2e-pr] :head e2e-head :base e2e-base})]
          (is (:ok? r))
          (is (= [["codex-review" "pass"]] (:gate-results r)))
          (is (= {:count 1 :ids ["CD-01"] :tokens [{:pr "boxp/arch#100" :head "5512537" :run r-prev :key (owner-acceptance-key e2e-item)}]}
                 (select-keys (:owner-accepted r) [:count :ids :tokens])))
          (is (= :findings (get-in r [:owner-acceptance-fallback :failure-kind])))
          (is (fs/exists? (get-in r [:owner-accepted :path])))
          (is (str/includes? (slurp (get-in r [:owner-accepted :path])) "accepted by CD-01"))
          (is (some #(str/includes? % "本人受容の P0/P1 1 件") (:pass-notes r))))))))

(deftest e2e-blocking-artifact-shows-keys
  (with-e2e base-ticket
    (fn [{:keys [run]}]
      (with-redefs [p/process (fake-review (e2e-output "[prior:H1]"))]
        (let [r (run-codex-review! (str run) e2e-pr {:ticket-id "BOXP-1" :pr-urls [e2e-pr] :head e2e-head :base e2e-base})
              text (slurp (get-in r [:blocking-findings :path]))]
          (is (not (:ok? r)))
          (is (str/includes? text (str "- " (owner-acceptance-key e2e-item) " P0 | " e2e-file ":17")))
          (is (str/includes? text r-now)))))))

(deftest e2e-new-finding-stops
  (with-e2e e2e-approved
    (fn [{:keys [run]}]
      (with-redefs [p/process (fake-review (str "CODEX_REVIEW_RESULT: issues\n"
                                                     "CODEX_REVIEW_FINDING: P0 | " e2e-file ":40 | [new:regression] 別の経路で入口が止まる\n"
                                                     "CODEX_REVIEW_PRIOR: H1 | resolved | 直った\n"))]
        (let [r (run-codex-review! (str run) e2e-pr {:ticket-id "BOXP-1" :pr-urls [e2e-pr] :head e2e-head :base e2e-base})]
          (is (not (:ok? r)))
          (is (= :findings (:failure-kind r)))
          (is (nil? (:owner-accepted r))))))))

(deftest e2e-without-approval-stops
  (with-e2e base-ticket
    (fn [{:keys [run]}]
      (with-redefs [p/process (fake-review (e2e-output "[prior:H1]"))]
        (let [r (run-codex-review! (str run) e2e-pr {:ticket-id "BOXP-1" :pr-urls [e2e-pr] :head e2e-head :base e2e-base})]
          (is (not (:ok? r)))
          (is (= :findings (:failure-kind r))))))))

(deftest e2e-kohako-own-proposal-stops
  ;; Kohako's own 【承認】 (no Owner reply) is not the Owner's instruction.
  (with-e2e (str/replace e2e-approved #" reply_id=r1" "")
    (fn [{:keys [run]}]
      (with-redefs [p/process (fake-review (e2e-output "[prior:H1]"))]
        (let [r (run-codex-review! (str run) e2e-pr {:ticket-id "BOXP-1" :pr-urls [e2e-pr] :head e2e-head :base e2e-base})]
          (is (not (:ok? r)))
          (is (= :findings (:failure-kind r))))))))

(deftest e2e-gate-keeps-other-gates
  (testing "the gate result carries the acceptance by PR"
    (with-redefs [wait-for-pr-state! (fn [url] {:ok? true :url url :gate-results [] :head e2e-head})
                  run-codex-review! (fn [_ url & _] {:ok? true :gate-results [["codex-review" "pass"]] :reviewed-head e2e-head
                                                     :owner-accepted {:count 1 :ids ["CD-01"] :path "/x"}})]
      (let [g (review-gate! "/tmp/x" (str "done " e2e-pr) "BOXP-1")]
        (is (:ok? g))
        (is (= {e2e-pr {:count 1 :ids ["CD-01"] :path "/x"}} (:owner-accepted g))))))
  (testing "a failing CI state still stops before the review"
    (let [called (atom false)]
      (with-redefs [wait-for-pr-state! (fn [url] {:ok? false :gate :ci :url url :gate-results [["ci" "fail"]] :message "ci failed"})
                    run-codex-review! (fn [& _] (reset! called true) {:ok? true})]
        (let [g (review-gate! "/tmp/x" (str "done " e2e-pr) "BOXP-1")]
          (is (not (:ok? g)))
          (is (false? @called))))))
  (testing "an accepted review of another head than CI's does not pass"
    (with-redefs [wait-for-pr-state! (fn [url] {:ok? true :url url :gate-results [] :head e2e-head})
                  run-codex-review! (fn [_ url & _] {:ok? true :gate-results [["codex-review" "pass"]]
                                                     :reviewed-head "64b933e000000000000000000000000000000000"
                                                     :owner-accepted {:count 1 :ids ["CD-01"] :path "/x"}})]
      (let [g (review-gate! "/tmp/x" (str "done " e2e-pr) "BOXP-1")]
        (is (not (:ok? g)))
        (is (= :head-changed (:failure-kind g)))))))

;; ---------------------------------------------------------------------------
;; Withdrawal before the commit wins.

(def accepted-gate
  {:ok? true :pr-urls [pr-url] :checked-pr-urls [pr-url] :checked-pr-heads {pr-url head}
   :gate-results [["codex-review" "pass"]]
   :owner-accepted {pr-url {:count 1 :ids ["CD-01"] :path "/x"
                            :tokens [{:pr "boxp/example#16136" :head "5512537" :run run2 :key (owner-acceptance-key h2)}]}}
   :owner-acceptance-fallbacks {pr-url {:ok? false :gate :codex-review :failure-kind :findings :url pr-url
                                        :retryable? true :fingerprint-key "k" :message "blocked"}}})

(defn recheck-with [ticket & [{:keys [run-id on-read after] :or {run-id "run-x"}}]]
  (let [dir (fs/create-temp-dir)
        basis-fn owner-accepted-findings-basis]
    (try
      (fs/create-dirs (fs/path dir "Tickets"))
      (spit (str (fs/path dir "Tickets" "BOXP-1.md")) ticket)
      (with-redefs [vault (fn [] (str dir)) log! (fn [& _] nil)
                    run-dir (fn [t r] (str (fs/path dir "runs" t r)))
                    owner-accepted-findings-basis (fn [text] (when on-read (on-read dir)) (basis-fn text))]
        (let [g (recheck-owner-acceptance "BOXP-1" accepted-gate run-id)
              rec (fs/path dir "runs" "BOXP-1" (str run-id) "owner-acceptance-commit.edn")]
          (assoc g ::after (when after (after))
                 ::commit (when (fs/exists? rec) (read-string (slurp (str rec))))
                 ::ticket-after (slurp (str (fs/path dir "Tickets" "BOXP-1.md"))))))
      (finally (fs/delete-tree dir)))))

;; [prior:H2] (codex review of arch#16160 head 691531a): the decision is persisted
;; inside the same lock section that reads the ticket, so a withdrawal is either
;; seen (before) or ordered after the committed decision; never in between.
(deftest acceptance-commit-point-is-inside-the-lock
  (testing "in force -> the decision is persisted with its tokens"
    (let [g (recheck-with approved)]
      (is (:ok? g))
      (is (= "BOXP-1" (:ticket (::commit g))))
      (is (= [{:pr "boxp/example#16136" :head "5512537" :run run2 :key (owner-acceptance-key h2)}]
             (get-in (::commit g) [:accepted pr-url])))))
  (testing "withdrawn -> nothing persisted"
    (is (nil? (::commit (recheck-with (cancel approved "CD-01"))))))
  (testing "no run id -> fail closed, nothing persisted"
    (let [g (recheck-with approved {:run-id nil})]
      (is (not (:ok? g)))
      (is (nil? (::commit g)))))
  (testing "a withdrawal racing the commit waits for the lock and lands after the persisted decision"
    (let [writer (atom nil)
          g (recheck-with approved
                          {:after (fn [] (deref @writer 5000 :timeout))
                           :on-read (fn [dir]
                                      (reset! writer
                                              (future
                                                (with-ticket-command-lock "BOXP-1"
                                                  (fn []
                                                    (let [p (str (fs/path dir "Tickets" "BOXP-1.md"))
                                                          committed? (fs/exists? (fs/path dir "runs" "BOXP-1" "run-x" "owner-acceptance-commit.edn"))]
                                                      (spit p (cancel (slurp p) "CD-01"))
                                                      committed?)))))
                                      (Thread/sleep 200)
                                      (is (not (realized? @writer)) "the Owner's write waits for the commit section"))})]
      (is (:ok? g))
      (is (some? (::commit g)))
      (is (true? (::after g)) "the withdrawal lands after the decision was persisted"))))

(deftest withdrawal-before-commit-wins
  (testing "still in force -> pass, fallbacks dropped"
    (let [g (recheck-with approved)]
      (is (:ok? g))
      (is (not (contains? g :owner-acceptance-fallbacks)))))
  (testing "withdrawn (cancelled) -> the blocking failure"
    (let [g (recheck-with (cancel approved "CD-01"))]
      (is (not (:ok? g)))
      (is (= :findings (:failure-kind g)))
      (is (:retryable? g))
      (is (= [] (:checked-pr-urls g)))
      (is (nil? (:owner-accepted g)))
      (is (= head (:head g)))
      (is (not (contains? g :owner-acceptance-fallbacks)))))
  (testing "rewritten by hand -> the blocking failure"
    (is (not (:ok? (recheck-with (str/replace approved "@5512537" "@64b933e"))))))
  (testing "a later 所見受容取消 before the commit -> the blocking failure"
    (is (not (:ok? (recheck-with (add-condition approved "制約" (str/replace tok "所見受容:" "所見受容取消:") "hermes-agent"))))))
  (testing "withdrawn and accepted again before the commit -> still a pass"
    (is (:ok? (recheck-with (-> (cancel approved "CD-01") (add-condition "承認" tok "hermes-agent" :reply-id "r2"))))))
  (testing "ticket gone -> the blocking failure (fail-closed)"
    (let [dir (fs/create-temp-dir)]
      (try (with-redefs [vault (fn [] (str dir)) log! (fn [& _] nil)]
             (is (not (:ok? (recheck-owner-acceptance "BOXP-1" accepted-gate)))))
           (finally (fs/delete-tree dir)))))
  (testing "a failed gate stays as it is"
    (is (= {:ok? false :gate :ci} (recheck-owner-acceptance "BOXP-1" {:ok? false :gate :ci :owner-acceptance-fallbacks {}})))))

;; Spec rule 6: the reviewer is told the same rule the runner applies.
(deftest reviewer-reads-owner-instructions
  (let [p (review-context-prompt {:ticket-id "BOXP-1" :core "c" :pr-url pr-url :pr-urls [pr-url]} "v3")]
    (doseq [part ["Who wrote a ticket line does not decide whose instruction it is"
                  "the same weight whether the Owner wrote it or Kohako relayed it"
                  "the latest one in force decides"
                  "Kohako's own proposal"
                  "are not the Owner's instructions"]]
      (is (str/includes? p part) part))))

(let [{:keys [fail error]} (run-tests 'user)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
