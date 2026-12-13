#!/usr/bin/env bb
;; 段 2a: the home apply port (家の盤の適用口).
;; Spec: vault Projects/kohako-home/kanban-board-spec.md, section 段 2a.
;;
;; This file decides and serves only: `reorder` is a pure function of the board
;; lines, `handler` validates, authenticates and keeps the op ledger. The writes
;; themselves are effects passed in by the runner (task_board_runner.bb,
;; home-apply-env), which takes its own locks in the order of move-card!.
;; The port is closed unless both settings exist (see `settings`).
(ns home-apply
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def known-lanes #{"Draft" "Backlog" "Ready" "In Progress" "Waiting" "Blocked" "Done"})
(def max-body-bytes 65536)
(def max-note-chars 4000)

;; ---------------------------------------------------------------------------
;; Board reading (the spec's 「列」: `## name` up to the next `## `, `***` or settings)

(defn card-line? [line] (boolean (re-matches #"\s*-\s+\[[ xX]\]\s.*|\s*-\s+\[[ xX]\]" line)))
(defn ticket-id [line]
  (or (second (re-find #"\[\[Tickets/(BOXP-\d+)\|" line))
      (second (re-find #"\]\(Tickets/(BOXP-\d+)\)" line))))

(defn sections
  "[{:name :start :end}] where lines (start, end) are the body of `## name`."
  [lines]
  (let [n (count lines)
        body-start (if (= "---" (first lines))
                     (or (some (fn [i] (when (= "---" (nth lines i)) (inc i))) (range 1 n)) n)
                     0)]
    (loop [i body-start cur nil acc []]
      (let [close #(if cur (conj acc (assoc cur :end i)) acc)]
        (if (or (>= i n) (str/starts-with? (nth lines i) "%% kanban:settings"))
          (close)
          (let [line (nth lines i)]
            (cond
              (re-matches #"##\s+.*" line)
              (recur (inc i) {:name (str/trim (subs line 2)) :start (inc i)} (close))
              (= "***" (str/trim line)) (recur (inc i) nil (close))
              :else (recur (inc i) cur acc))))))))

(defn- indexes-in [lines {:keys [start end]} target]
  (filterv #(= target (nth lines %)) (range start end)))

(defn reorder
  "Move the card line `line` of lane `lane` before `before` (or after the lane's
  last card when nil). Returns {:result :applied :lines new-lines} or
  {:result :conflict|:held :reason r} (nothing to write)."
  [lines {:keys [lane line before]}]
  (let [lines (vec lines)
        lanes (filterv #(= lane (:name %)) (sections lines))
        sec (when (= 1 (count lanes)) (first lanes))
        idx (when sec (indexes-in lines sec line))
        bidx (when (and sec (some? before)) (indexes-in lines sec before))]
    (cond
      (not sec) {:result :conflict :reason "lane_not_found"}
      (not (card-line? line)) {:result :conflict :reason "not_a_card"}
      (not= 1 (count idx)) {:result :conflict :reason "line_not_found"}
      (= line before) {:result :conflict :reason "before_is_line"}
      (and (some? before) (not= 1 (count bidx))) {:result :conflict :reason "before_not_found"}
      (and (ticket-id line)
           (< 1 (count (for [s (sections lines) :when (not= "Archive" (:name s))
                             i (range (:start s) (:end s))
                             :let [l (nth lines i)]
                             :when (and (card-line? l) (= (ticket-id line) (ticket-id l)))]
                         i))))
      {:result :held :reason "duplicate_cards"}
      :else
      (let [i (first idx)
            without (vec (concat (subvec lines 0 i) (subvec lines (inc i))))
            sec' (update sec :end dec)
            at (if (some? before)
                 (first (indexes-in without sec' before))
                 (if-let [last-card (last (filter #(card-line? (nth without %)) (range (:start sec') (:end sec'))))]
                   (inc last-card)
                   i))]
        {:result :applied
         :lines (vec (concat (subvec without 0 at) [line] (subvec without at)))}))))

;; ---------------------------------------------------------------------------
;; 段 2b-1: `edit` (title / priority). A pure function of the board and ticket lines.

(def edit-lanes #{"Draft" "Backlog" "Ready" "Blocked" "Done"})
(def locked-edit-lanes #{"In Progress" "Waiting"})
(def priorities #{"critical" "high" "medium" "low"})
(def max-title-chars 120)
(def max-from-chars 200)
;; 題名に入れない書式 (fail-closed): the runner and helper read `key::value` anywhere on the
;; card line, so a title must not carry `::` at all; `[[` `]]` `|` would break the link.
(def card-syntax-re #"::|\[\[|\]\]|\|")
(defn code-points [^String s] (.codePointCount s 0 (count s)))

(defn encode-card-title [title] (-> (str title) (str/replace "\\" "\\\\") (str/replace "]" "\\]")))
(defn decode-card-title [title] (str/replace title #"\\(.)" "$1"))

(def ^:private card-link-re #"^(.*?\[\[Tickets/(BOXP-\d+)\|BOXP-\d+:\s*)((?:\\.|[^\]\\])+)(\]\].*)$")

(defn card-title
  "{:head :id :title :tail}: the decoded link title of a card line, or nil."
  [line]
  (when-let [[_ head id title tail] (re-matches card-link-re line)]
    {:head head :id id :raw title :title (str/trim (decode-card-title title)) :tail tail}))

(defn- card-priority-tokens [tail] (vec (re-seq #"(?<=\s)priority::(\S+)" tail)))

(defn card-value [line field]
  (when-let [{:keys [title tail]} (card-title line)]
    (case field
      "title" title
      "priority" (let [ts (card-priority-tokens tail)] (when (= 1 (count ts)) (second (first ts)))))))

(defn set-card-value [line field to]
  (let [{:keys [head raw tail]} (card-title line)]
    (case field
      "title" (str head (encode-card-title to) tail)
      "priority" (str head raw (str/replace tail #"(?<=\s)priority::\S+" (str "priority::" to))))))

(defn- frontmatter-end [lines]
  (when (= "---" (first lines))
    (some (fn [i] (when (= "---" (nth lines i)) i)) (range 1 (count lines)))))

(defn- ticket-value-indexes [lines ticket field]
  (let [end (frontmatter-end lines)]
    (case field
      "priority" (if end (filterv #(re-matches #"priority:.*" (nth lines %)) (range 1 end)) [])
      "title" (let [re (re-pattern (str "#\\s+" (java.util.regex.Pattern/quote ticket) ":.*"))]
                (filterv #(re-matches re (nth lines %)) (range (if end (inc end) 0) (count lines)))))))

(defn- ticket-value [line ticket field]
  (case field
    "priority" (str/trim (subs line (count "priority:")))
    "title" (str/trim (subs line (inc (str/index-of line ":"))))))

(defn- set-ticket-value [ticket field to]
  (case field "priority" (str "priority: " to) "title" (str "# " ticket ": " to)))

(defn- ticket-board-rev
  "The ticket frontmatter board_rev when exactly one line carries it, else nil."
  [lines]
  (let [end (frontmatter-end lines)
        vs (when end (keep #(second (re-matches #"board_rev:\s*(\S+)\s*" (nth lines %))) (range 1 end)))]
    (when (= 1 (count vs)) (first vs))))

(defn- card-line-rev [line] (let [vs (re-seq #"(?<=\s)rev::(\S+)" line)] (when (= 1 (count vs)) (second (first vs)))))

(defn edit-mark [op-id] (str "kohako-home op:" op-id " "))

(defn edit-note [op-id field from to]
  (str (edit-mark op-id)
       (case field "priority" (str "優先度: " from " → " to) "title" (str "題名: 「" from "」→「" to "」"))))

(defn edit
  "Rewrite `field` of `ticket` on its card line `line` (lane `lane`) and in the
  ticket, when both still show `from`. Returns {:result :reason :board :ticket};
  :board / :ticket are the new lines to write (nil = do not write that file)."
  [{:keys [board ticket date]} {:keys [op_id lane line field from to] tid :ticket}]
  (let [board (vec board) ticket (vec ticket)
        secs (sections board)
        lane-secs (filterv #(= lane (:name %)) secs)
        sec (when (= 1 (count lane-secs)) (first lane-secs))
        at (fn [l] (when sec (indexes-in board sec l)))
        idx (at line)
        dup? (< 1 (count (for [s secs :when (not= "Archive" (:name s))
                               i (range (:start s) (:end s))
                               :let [l (nth board i)]
                               :when (and (card-line? l) (= tid (ticket-id l)))]
                           i)))
        mark-re (re-pattern (str "^- [^:]+: " (java.util.regex.Pattern/quote (edit-mark op_id))))
        marked? (some #(re-find mark-re %) ticket)
        new-line (when (and (card-line? line) (= tid (ticket-id line)) (= from (card-value line field)))
                   (set-card-value line field to))
        conflict (fn [r] {:result :conflict :reason r})]
    (cond
      (and marked? (not= 1 (count idx)) new-line (= 1 (count (at new-line))))
      {:result :applied}                                 ; both files were written before
      (or (not= 1 (count idx)) (not (card-line? line)) (not= tid (ticket-id line))) (conflict "line_not_found")
      dup? {:result :held :reason "duplicate_cards"}
      ;; 手順 5 (fail-closed): a rev-less card is told apart from a restored old Board only by its
      ;; exact line, so it is never rewritten here; a rev pending sync is not written either.
      (let [cr (card-line-rev line)] (or (nil? cr) (not= cr (ticket-board-rev ticket))))
      {:result :held :reason "revision"}
      (not= from (card-value line field)) (conflict "changed")
      marked? {:result :applied :board (assoc board (first idx) new-line)}
      :else
      (let [tidx (ticket-value-indexes ticket tid field)]
        (if (or (not= 1 (count tidx)) (not= from (ticket-value (nth ticket (first tidx)) tid field)))
          (conflict "changed")
          {:result :applied
           :board (assoc board (first idx) new-line)
           :ticket (conj (assoc ticket (first tidx) (set-ticket-value tid field to))
                         (str "- " date ": " (edit-note op_id field from to)))})))))

;; ---------------------------------------------------------------------------
;; 段 2b-2a: `section` (Summary / Acceptance Criteria / Context). A pure function of the ticket
;; lines; the board is only read (same card checks as `edit`) and never written.

(def edit-sections #{"Summary" "Acceptance Criteria" "Context"})
(def max-section-chars 8000)
;; 見出しを入れない (fail-closed): `## ` splits sections for the runner, the todo tool and the
;; BFF, `# ` is the title line. Every h1/h2 shape is refused, h3 and below are fine.
(def heading-line-re #"(?m)^ {0,3}#{1,2}(?:[ \t]|$)")
(def section-text-bad-re #"[\x00-\x08\x0b-\x1f\x7f]")

(defn section-range
  "{:start :end}: the body lines of the single `## name` heading after the frontmatter
  (start = line after the heading, end = next `## ` line or EOF), or nil when not exactly one."
  [lines name]
  (let [lines (vec lines)
        from (if-let [e (frontmatter-end lines)] (inc e) 0)
        heads (filterv #(re-matches (re-pattern (str "## " (java.util.regex.Pattern/quote name) "[ \\t]*")) (nth lines %))
                       (range from (count lines)))]
    (when (= 1 (count heads))
      (let [start (inc (first heads))]
        {:start start
         :end (or (first (filter #(str/starts-with? (nth lines %) "## ") (range start (count lines)))) (count lines))}))))

(defn section-body [lines {:keys [start end]}]
  (str/trim (str/join "\n" (subvec (vec lines) start end))))

(defn section
  "Replace the body of `section` in the ticket when it still reads `from`.
  Returns {:result :reason :ticket}; :ticket is the new lines to write (nil = do not write)."
  [{:keys [board ticket date]} {:keys [op_id lane line from to] sname :section tid :ticket}]
  (let [board (vec board) ticket (vec ticket)
        secs (sections board)
        lane-secs (filterv #(= lane (:name %)) secs)
        sec (when (= 1 (count lane-secs)) (first lane-secs))
        idx (when sec (indexes-in board sec line))
        dup? (< 1 (count (for [s secs :when (not= "Archive" (:name s))
                               i (range (:start s) (:end s))
                               :let [l (nth board i)]
                               :when (and (card-line? l) (= tid (ticket-id l)))]
                           i)))
        mark-re (re-pattern (str "^- [^:]+: " (java.util.regex.Pattern/quote (edit-mark op_id))))
        rng (section-range ticket sname)
        to (str/trim to)]
    (cond
      (some #(re-find mark-re %) ticket) {:result :applied}   ; written before (one write, with the mark)
      (or (not= 1 (count idx)) (not (card-line? line)) (not= tid (ticket-id line)))
      {:result :conflict :reason "line_not_found"}
      dup? {:result :held :reason "duplicate_cards"}
      (let [cr (card-line-rev line)] (or (nil? cr) (not= cr (ticket-board-rev ticket))))
      {:result :held :reason "revision"}
      (nil? rng) {:result :conflict :reason "section_not_found"}
      (not= from (section-body ticket rng)) {:result :conflict :reason "changed"}
      :else
      {:result :applied
       :ticket (conj (vec (concat (subvec ticket 0 (:start rng))
                                  (if (str/blank? to) [""] (concat [""] (str/split to #"\n" -1) [""]))
                                  (subvec ticket (:end rng))))
                     (str "- " date ": " (edit-mark op_id) "節を編集: " sname))})))

;; ---------------------------------------------------------------------------
;; 段 2b-2b: `create` (起票). A pure function of the board lines and the ticket numbers in
;; the ticket folder; the runner creates the ticket file only when absent and writes the board.

(def create-lanes {"Backlog" "backlog" "Ready" "ready" "Blocked" "blocked"})
(def locked-create-lanes #{"In Progress" "Waiting" "Done"})

(defn create-mark [op-id] (str (edit-mark op-id) "起票"))

(defn ticket-number [id] (some-> id (subs 5) parse-long))

(defn- insert-at-lane-top
  "Board lines with `line` put first in `## lane` (after the heading, or after its blank line)."
  [board {:keys [start]} line]
  (let [i (if (and (< start (count board)) (str/blank? (nth board start))) (inc start) start)]
    (vec (concat (subvec board 0 i) [line] (subvec board i)))))

(defn create-card-line [id title lane priority rev]
  (str "- [ ] [[Tickets/" id "|" id ": " (encode-card-title title) "]] #ticket status::" (create-lanes lane)
       " priority::" priority " assignee::boxp rev::" rev))

(defn create-ticket-lines [{:keys [id title lane priority summary date rev op-id]}]
  (let [summary (str/trim (or summary ""))]
    (vec (concat ["---" (str "id: " id) "type: task" (str "status: " (create-lanes lane)) (str "board_rev: " rev)
                  (str "priority: " priority) "assignee: boxp" "reporter: boxp" "project: BOXP" "epic:" "sprint:"
                  "repo:" "estimate:" (str "created: " date) "due:" "closed:" "tags:" "  - ticket" "---" ""
                  (str "# " id ": " title) "" "## Summary" ""]
                 (when-not (str/blank? summary) (concat (str/split summary #"\n" -1) [""]))
                 ["## Acceptance Criteria" "" "- [ ] " "" "## Context" "" "- 背景:" "- 関連リンク:" "- 関連ノート:" ""
                  "## Plan" "" "- [ ] 調査" "- [ ] 実装または作業" "- [ ] 確認" "" "## Notes" ""
                  "作業ログや判断メモを書く。" (str "- " date ": " (create-mark op-id))]))))

(defn create
  "files: {:board lines :ticket-numbers #{n} :marked {:id :rev} or nil :date :rev}.
  Returns {:result :reason :ticket :board :new-ticket}; :board / :new-ticket are what to write
  (nil = do not write). :new-ticket must be created only when its file is absent."
  [{:keys [board ticket-numbers marked date rev]} {:keys [op_id lane title priority summary]}]
  (let [board (vec board)
        secs (sections board)
        lane-secs (filterv #(= lane (:name %)) secs)
        sec (when (= 1 (count lane-secs)) (first lane-secs))]
    (cond
      marked
      (let [id (:id marked)]
        (cond
          (some #(and (card-line? %) (= id (ticket-id %))) board) {:result :applied :ticket id}
          (not sec) {:result :conflict :reason "lane_not_found"}
          :else {:result :applied :ticket id
                 :board (insert-at-lane-top board sec (create-card-line id title lane priority (:rev marked)))}))
      (not sec) {:result :conflict :reason "lane_not_found"}
      :else
      (let [n (inc (apply max 0 (concat ticket-numbers (keep #(ticket-number (ticket-id %)) board))))
            id (str "BOXP-" n)]
        {:result :applied :ticket id
         :board (insert-at-lane-top board sec (create-card-line id title lane priority rev))
         :new-ticket (create-ticket-lines {:id id :title title :lane lane :priority priority :summary summary
                                           :date date :rev rev :op-id op_id})}))))


;; ---------------------------------------------------------------------------
;; 段 2b-3a: `move` (lane move of a ticket assigned to the owner on both sides).
;; A pure function of the board and ticket lines; the runner adds the new rev, the
;; date and whether the ticket's run lock exists.

(def move-lanes {"Backlog" "backlog" "Ready" "ready" "Blocked" "blocked" "Done" "done"})
(def locked-move-lanes #{"In Progress" "Waiting"})
(def move-closes #{"completed" "cancelled"})
(def move-reasons {"unneeded" "不要になった" "moved" "別の票へ移した" "other" "その他"})

(defn move-mark [op-id] (str (edit-mark op-id) "移動:"))

(defn- card-tokens [line k] (mapv second (re-seq (re-pattern (str "(?<=\\s)" k "::(\\S+)")) line)))

(defn- fm-indexes [lines k]
  (let [end (frontmatter-end lines)
        re (re-pattern (str (java.util.regex.Pattern/quote k) ":.*"))]
    (if end (filterv #(re-matches re (nth lines %)) (range 1 end)) [])))

(defn- fm-value
  "The single value of frontmatter key `k` (\"\" when empty), nil when absent or repeated."
  [lines k]
  (let [is (fm-indexes lines k)]
    (when (= 1 (count is)) (str/trim (subs (nth lines (first is)) (inc (count k)))))))

(defn- fm-set [lines k v]
  (let [is (fm-indexes lines k)
        line (str k ":" (when (seq v) (str " " v)))]
    (if (seq is)
      (assoc lines (first is) line)
      (let [end (frontmatter-end lines)] (vec (concat (subvec lines 0 end) [line] (subvec lines end)))))))

(defn move-card-line
  "The card line as runner move-card! writes it for lane `to`, with rev `rev` and done date `done`."
  [line to rev done]
  (let [status (move-lanes to)
        l (str/replace-first line #"^\s*-\s+\[[ xX]\]" (if (= "Done" to) "- [x]" "- [ ]"))
        l (str/replace l #"(?<=\s)status::\S+" (str "status::" status))
        l (str/replace l #"(?<=\s)rev::\S+" (str "rev::" rev))
        l (str/replace l #"\s+(?:done|wait)::\S+" "")]
    (if (= "Done" to) (str l " done::" done) l)))

(defn move-note [op-id lane to close reason]
  (str (move-mark op-id) " " lane " → " to
       (when (= "Done" to) (if (= "cancelled" close) (str "（取りやめ: " (move-reasons reason) "）") "（完了）"))))

(defn move
  "Move `ticket`'s card `line` (lane `lane`) to the top of `to`, writing a new rev on both sides.
  files: {:board :ticket :date :rev :running?}. Returns {:result :reason :board :ticket}
  (:board / :ticket nil = do not write that file)."
  [{:keys [board ticket date rev running?]} {:keys [op_id lane line to close reason] tid :ticket}]
  (let [board (vec board) ticket (vec ticket)
        secs (sections board)
        sec-of (fn [name] (let [ss (filterv #(= name (:name %)) secs)] (when (= 1 (count ss)) (first ss))))
        cards (vec (for [s secs :when (not= "Archive" (:name s))
                         i (range (:start s) (:end s))
                         :let [l (nth board i)]
                         :when (and (card-line? l) (= tid (ticket-id l)))]
                     {:lane (:name s) :idx i :line l}))
        mark-re (re-pattern (str "^- [^:]+: " (java.util.regex.Pattern/quote (move-mark op_id))))
        marked? (some #(re-find mark-re %) ticket)
        sec (sec-of lane)
        idx (when sec (indexes-in board sec line))
        to-sec (sec-of to)
        write-board (fn [r d]
                      (let [i (first idx)
                            without (vec (concat (subvec board 0 i) (subvec board (inc i))))
                            ts (first (filter #(= to (:name %)) (sections without)))]
                        (insert-at-lane-top without ts (move-card-line line to r d))))
        conflict (fn [r] {:result :conflict :reason r})
        held (fn [r] {:result :held :reason r})]
    (cond
      ;; The run lock comes before every branch that writes, the retry included (fail-closed).
      running? {:result :busy :reason "running"}
      marked?
      (let [trev (ticket-board-rev ticket)
            [c] cards]
        (cond
          (and (= 1 (count cards)) (= to (:lane c)) (some? trev) (= trev (card-line-rev (:line c)))) {:result :applied}
          (and (= 1 (count cards)) (= lane (:lane c)) (= line (:line c)) (= 1 (count idx)) to-sec trev)
          {:result :applied :board (write-board trev (or (not-empty (fm-value ticket "closed")) date))}
          :else (conflict "changed")))
      (or (not= 1 (count idx)) (not (card-line? line)) (not= tid (ticket-id line))) (conflict "line_not_found")
      (< 1 (count cards)) (held "duplicate_cards")
      (let [cr (card-line-rev line)] (or (nil? cr) (not= cr (ticket-board-rev ticket)))) (held "revision")
      (or (not= [(move-lanes lane)] (card-tokens line "status"))
          (not= (move-lanes lane) (fm-value ticket "status")))
      (held "status")
      (not (and (= ["boxp"] (card-tokens line "assignee")) (= "boxp" (fm-value ticket "assignee")))) (held "assignee")
      (= "pending" (fm-value ticket "wait_state")) (held "wait")
      (not to-sec) (conflict "lane_not_found")
      :else
      (let [closed (if (= "Done" to) date "")]
        {:result :applied
         :board (write-board rev date)
         :ticket (conj (-> ticket (fm-set "status" (move-lanes to)) (fm-set "board_rev" rev) (fm-set "closed" closed))
                       (str "- " date ": " (move-note op_id lane to close reason)))}))))


;; ---------------------------------------------------------------------------
;; 段 2b-3b: `assign` (give a ticket back to the owner `boxp`). Only to the owner: changing
;; the assignee to an AI starts its work and its confirmation is undecided. Same locks, run
;; lock check and new rev as move; the card stays in place.

(def assign-lanes #{"Backlog" "Ready" "Blocked" "Done"})
(def owner "boxp")
(def assignee-re #"[a-z0-9][a-z0-9._-]{0,63}")

(defn assign-mark [op-id] (str (edit-mark op-id) "担当:"))

(defn assign-card-line [line rev]
  (-> line
      (str/replace #"(?<=\s)assignee::\S+" (str "assignee::" owner))
      (str/replace #"(?<=\s)rev::\S+" (str "rev::" rev))))

(defn assign
  "Set `ticket`'s assignee to the owner on its card `line` (lane `lane`) and in the ticket,
  when both still show `from`. files: {:board :ticket :date :rev :running?}.
  Returns {:result :reason :board :ticket} (:board / :ticket nil = do not write that file)."
  [{:keys [board ticket date rev running?]} {:keys [op_id lane line from] tid :ticket}]
  (let [board (vec board) ticket (vec ticket)
        secs (sections board)
        lane-secs (filterv #(= lane (:name %)) secs)
        sec (when (= 1 (count lane-secs)) (first lane-secs))
        idx (when sec (indexes-in board sec line))
        cards (vec (for [s secs :when (not= "Archive" (:name s))
                         i (range (:start s) (:end s))
                         :let [l (nth board i)]
                         :when (and (card-line? l) (= tid (ticket-id l)))]
                     {:lane (:name s) :idx i :line l}))
        mark-re (re-pattern (str "^- [^:]+: " (java.util.regex.Pattern/quote (assign-mark op_id))))
        marked? (some #(re-find mark-re %) ticket)
        conflict (fn [r] {:result :conflict :reason r})
        held (fn [r] {:result :held :reason r})]
    (cond
      ;; The run lock comes before every branch that writes, the retry included (fail-closed).
      running? {:result :busy :reason "running"}
      marked?
      (let [trev (ticket-board-rev ticket)
            [c] cards]
        (cond
          (not= owner (fm-value ticket "assignee")) (conflict "changed")
          (and (= 1 (count cards)) (= [owner] (card-tokens (:line c) "assignee")) (some? trev)
               (= trev (card-line-rev (:line c))))
          {:result :applied}
          (and (= 1 (count cards)) (= lane (:lane c)) (= line (:line c)) (= 1 (count idx)) trev)
          {:result :applied :board (assoc board (first idx) (assign-card-line line trev))}
          :else (conflict "changed")))
      (or (not= 1 (count idx)) (not (card-line? line)) (not= tid (ticket-id line))) (conflict "line_not_found")
      (< 1 (count cards)) (held "duplicate_cards")
      (let [cr (card-line-rev line)] (or (nil? cr) (not= cr (ticket-board-rev ticket)))) (held "revision")
      (or (not= [(move-lanes lane)] (card-tokens line "status"))
          (not= (move-lanes lane) (fm-value ticket "status")))
      (held "status")
      (not (and (= [from] (card-tokens line "assignee")) (= from (fm-value ticket "assignee")))) (conflict "changed")
      (= "pending" (fm-value ticket "wait_state")) (held "wait")
      :else
      {:result :applied
       :board (assoc board (first idx) (assign-card-line line rev))
       :ticket (conj (-> ticket (fm-set "assignee" owner) (fm-set "board_rev" rev))
                     (str "- " date ": " (assign-mark op_id) " " from " → " owner))})))

;; ---------------------------------------------------------------------------
;; Obsidian Sync conflict copies (`ob` names them `{stem} (Conflicted copy {device} {time}).md`
;; or `{stem} (Conflicted copy).md` next to the file). While one exists the board is not
;; reordered. Notes are still appended (held would leave the text only in the browser).

(defn conflict-copy-name? [file-name other]
  (let [stem (str/replace file-name #"\.md$" "")]
    (boolean (and (str/starts-with? other (str stem " (Conflicted copy"))
                  (re-matches #" \(Conflicted copy( [^)]*)?\)\.md" (subs other (count stem)))))))

(defn conflict-copy? [path]
  (let [f (fs/file-name path)
        dir (fs/parent (fs/absolutize path))]
    (boolean (and dir (fs/directory? dir)
                  (some #(conflict-copy-name? f (fs/file-name %)) (fs/list-dir dir))))))

(def conflict-copy-held {:result :held :reason "conflict_copy"})

;; ---------------------------------------------------------------------------
;; Requests

(defn- rejected [reason] {:result :rejected :reason reason})

(defn note-lines [text]
  (->> (str/split-lines (str/replace (str text) "\r" "")) (remove str/blank?) vec))

(defn review-path? [p]
  (and (string? p) (<= 1 (count p) 1500)
       (boolean (re-find #"(?i)\.(md|pdf)$" p))
       (not (re-find #"[\\\x00-\x1f\x7f]" p))
       (every? #(and (seq %) (not (str/starts-with? % "."))) (str/split p #"/" -1))
       (<= (count (str "Reviews/" p ".review.md")) 1500)
       (not (str/starts-with? (str/lower-case p) "reviews/"))))

(defn review-anchor? [a path]
  (let [hex? #(and (string? %) (boolean (re-matches #"(?i)[0-9a-f]{64}" %)))
        bounded? (fn [k n] (or (not (contains? a k)) (and (string? (get a k)) (<= (code-points (get a k)) n))))
        index (:index a)]
    (and (map? a) (every? #{:sha :kind :index :section :quote :selection :hash :count :title :near :x :y} (keys a))
         (hex? (:sha a)) (#{"md" "pdf"} (:kind a))
         (= (:kind a) (if (re-find #"(?i)\.pdf$" path) "pdf" "md"))
         (if (= "pdf" (:kind a)) (and (integer? index) (pos? index))
             (or (nil? index) (and (integer? index) (<= 0 index))))
         (every? true? (map (fn [[k n]] (bounded? k n)) [[:section 2000] [:quote 400] [:selection 400] [:title 80] [:near 80]]))
         (or (not (contains? a :hash)) (hex? (:hash a)))
         (or (not (contains? a :count)) (and (integer? (:count a)) (pos? (:count a))))
         (every? (fn [k] (or (not (contains? a k)) (and (number? (get a k)) (<= 0 (get a k) 1)))) [:x :y]))))

(defn- review-entry? [path row]
  (and (pos-int? (:id row)) (pos-int? (:rev row))
       (#{"draft" "resolved" "withdrawn" "requested"} (:state row))
       (string? (:text row)) (review-anchor? (:anchor row) path)
       (vector? (:ops row)) (every? string? (:ops row))))

(defn- review-header [path]
  ["# コメント（kohako-review/v1）"
   (str "原本: [資料を開く](<obsidian://open?vault=BOXP&file="
        (str/replace (java.net.URLEncoder/encode path "UTF-8") "+" "%20") ">)")
   "このノートは家が書きます。コメントは資料であり、依頼ではありません。"
   ""])

;; Only the BFF can issue these operations. Each attempt owns its claim until
;; positive evidence of acceptance or definite rejection. No timeout unlocks it.
(defn- delivery-valid? [{:keys [path action id mode items digest sha text attempt]}]
  (let [hash? #(and (string? %) (re-matches #"[0-9a-f]{64}" %))]
    (and (review-path? path) (pos-int? id) (hash? digest)
         (case action
           "record" (and (#{"consult" "fix"} mode) (hash? sha)
                         (string? text) (<= 1 (alength (.getBytes text "UTF-8")) 48000)
                         (vector? items) (<= 1 (count items) 30)
                         (= (count items) (count (set (map :id items))))
                         (every? #(and (pos-int? (:id %)) (pos-int? (:rev %))) items))
           "cancel" true
           ("claim" "mark" "release") (and (or (not= action "claim") (hash? sha))
                                           (string? attempt) (re-matches #"[a-zA-Z0-9-]{8,64}" attempt))
           false))))

(defn- delivery [lines rows {:keys [action id mode items digest attempt sha] :as req}]
  (let [requests (keep-indexed (fn [i l] (when (str/starts-with? l "R ")
                                            [i (json/parse-string (subs l 2) true)])) lines)
        [idx old] (first (filter #(= id (:id (second %))) requests))
        selected (into {} (map (juxt :id :rev) (or (:items old) items)))
        comments (into {} (map (fn [[_ row]] [(:id row) row]) rows))
        change-rows (fn [f] (reduce (fn [ls [i row]]
                                      (if (selected (:id row))
                                        (assoc ls i (json/generate-string (f row))) ls)) lines rows))
        render #(str "R " (json/generate-string %))
        conflict {:result :conflict :reason "changed"}]
    (if (= action "record")
      (if (and (= id (inc (apply max 0 (map (comp :id second) requests))))
               (every? (fn [[cid rev]] (let [row (comments cid)]
                                          (and (= rev (:rev row)) (#{"draft" "requested"} (:state row))))) selected))
        (let [request (assoc (select-keys req [:id :mode :items :text :digest :sha :ticket]) :phase "pending")
              next-lines (change-rows #(cond-> (update % :rev inc)
                                         (= mode "consult") (assoc :consult id)
                                         (= mode "fix") (assoc :state "requested" :request id)))]
          {:result :applied :lines (conj next-lines (str "## R-" id) "~~~text" (render request) "~~~" "")})
        conflict)
      (let [phase (case [(:phase old) action]
                    ["pending" "claim"] (when (= sha (:sha old)) "sending")
                    ["pending" "cancel"] "cancelled"
                    ["sending" "release"] (when (= attempt (:attempt old)) "pending")
                    ["sending" "mark"] (when (= attempt (:attempt old)) "sent")
                    nil)]
        (if (and phase (= digest (:digest old)))
          (let [updated (cond-> (assoc old :phase phase)
                          (= action "claim") (assoc :attempt attempt))
                next-lines (if (= action "cancel")
                             (change-rows #(cond-> %
                                             (= id (:request %)) (-> (update :rev inc) (assoc :state "draft") (dissoc :request))
                                             (= id (:consult %)) (-> (update :rev inc) (dissoc :consult))))
                             lines)]
            {:result :applied :lines (assoc next-lines idx (render updated))})
          conflict)))))

(defn review [lines {:keys [op op_id path text anchor id rev state] :as req}]
  ;; Keep the operation IDs in the same atomic write as the comment. A retry
  ;; after a crash between the note replacement and the ledger append is a no-op.
  (let [lines (vec lines)
        rows (keep-indexed (fn [i line]
                             (when (str/starts-with? line "{")
                               [i (try (json/parse-string line true) (catch Exception _ nil))]))
                           lines)
        entries (map second rows)
        [idx old] (first (filter #(= id (:id (second %))) rows))
        allowed? (and old (= rev (:rev old))
                      (if (= op "review-edit")
                        (= "draft" (:state old))
                        (or (and (= "requested" (:state old)) (#{"resolved" "withdrawn"} state))
                            (and (= "draft" (:state old)) (#{"resolved" "withdrawn"} state))
                            (and (#{"resolved" "withdrawn"} (:state old)) (= "draft" state)))))]
    (cond
      (or (not-every? #(review-entry? path %) entries)
          (not= (count entries) (count (set (map :id entries))))
          (and (seq lines) (= (first lines) (first (review-header path)))
               (or (not= (second lines) (second (review-header path)))
                   (not= (count entries) (count (filter #(str/starts-with? % "## C-") lines))))))
      {:result :held :reason "invalid_review"}

      (= op "review-delivery") (delivery lines rows req)

      (some #(some #{op_id} (:ops %)) entries) {:result :applied}

      (= op "review-add")
      (let [id (inc (apply max 0 (map :id entries)))
            row {:id id :at (str (java.time.Instant/now)) :rev 1 :state "draft"
                 :text text :anchor anchor :ops [op_id]}
            base (if (seq lines) lines (review-header path))]
        {:result :applied
         :lines (conj base (str "## C-" id) "~~~json" (json/generate-string row) "~~~" "")})

      (not allowed?) {:result :conflict :reason "changed"}

      :else
      (let [row (cond-> (-> old (update :rev inc) (update :ops conj op_id))
                  (and (= op "review-edit") (not= anchor (:anchor old))) (assoc :at (str (java.time.Instant/now)))
                  (= op "review-edit") (assoc :text text :anchor anchor)
                  (= op "review-state") (-> (assoc :state state) (dissoc :request)))]
        {:result :applied :lines (assoc lines idx (json/generate-string row))}))))

(defn validate
  "nil when the request has the right shape, else {:result :rejected :reason r}."
  [{:keys [op_id op lane line before ticket text field from to] :as req}]
  (cond
    (not (and (string? op_id) (re-matches #"[A-Za-z0-9_-]{8,64}" op_id))) (rejected "bad_op_id")
    (= op "review-delivery") (when-not (delivery-valid? req) (rejected "bad_delivery"))
    (#{"review-add" "review-edit" "review-state"} op)
    (let [{:keys [path anchor id rev state]} req]
      (cond
        (not (review-path? path)) (rejected "bad_path")
        (and (not= op "review-state") (not (and (string? text) (<= 1 (code-points text) 2000) (not (str/blank? text))))) (rejected "bad_text")
        (and (not= op "review-state") (not (review-anchor? anchor path))) (rejected "bad_anchor")
        (and (not= op "review-add") (not (and (integer? id) (pos? id) (integer? rev) (pos? rev)))) (rejected "bad_revision")
        (and (= op "review-state") (not (#{"draft" "resolved" "withdrawn"} state))) (rejected "bad_state")))
    (= "reorder" op)
    (cond
      (not (contains? known-lanes lane)) (rejected "bad_lane")
      (not (and (string? line) (not (str/blank? line)) (not (str/includes? line "\n")))) (rejected "bad_line")
      (not (or (nil? before) (and (string? before) (not (str/includes? before "\n"))))) (rejected "bad_before"))
    (= "edit" op)
    (cond
      (not (and (string? ticket) (re-matches #"BOXP-\d{1,6}" ticket))) (rejected "bad_ticket")
      (contains? locked-edit-lanes lane) (rejected "lane_locked")
      (not (contains? edit-lanes lane)) (rejected "bad_lane")
      (not (and (string? line) (not (str/blank? line)) (not (str/includes? line "\n")))) (rejected "bad_line")
      (not (#{"priority" "title"} field)) (rejected "bad_field")
      (not (and (string? from) (<= (code-points from) max-from-chars) (not (re-find #"[\x00-\x1f\x7f]" from)))) (rejected "bad_from")
      (not (if (= "priority" field)
             (contains? priorities to)
             (and (string? to) (<= 1 (code-points to) max-title-chars) (= to (str/trim to))
                  (not (re-find #"[\x00-\x1f\x7f]" to))
                  (not (re-find card-syntax-re to)))))
      (rejected "bad_value")
      (= from to) (rejected "no_change"))
    (= "section" op)
    (let [{sname :section} req]
      (cond
        (not (and (string? ticket) (re-matches #"BOXP-\d{1,6}" ticket))) (rejected "bad_ticket")
        (contains? locked-edit-lanes lane) (rejected "lane_locked")
        (not (contains? edit-lanes lane)) (rejected "bad_lane")
        (not (and (string? line) (not (str/blank? line)) (not (str/includes? line "\n")))) (rejected "bad_line")
        (not (contains? edit-sections sname)) (rejected "bad_section")
        (not (and (string? from) (<= (code-points from) max-section-chars) (not (re-find section-text-bad-re from))
                  (not (str/includes? from "\r"))))
        (rejected "bad_from")
        (not (and (string? to) (<= (code-points (str/trim to)) max-section-chars)
                  (not (re-find section-text-bad-re to)) (not (str/includes? to "\r"))
                  (not (re-find heading-line-re (str/trim to))) (not (str/includes? to "kohako-home op:"))))
        (rejected "bad_value")
        (= from (str/trim to)) (rejected "no_change")))
    (= "create" op)
    (let [{:keys [title priority summary]} req]
      (cond
        (contains? locked-create-lanes lane) (rejected "lane_locked")
        (not (contains? create-lanes lane)) (rejected "bad_lane")
        (not (and (string? title) (<= 1 (code-points title) max-title-chars) (= title (str/trim title))
                  (not (re-find #"[\x00-\x1f\x7f]" title)) (not (re-find card-syntax-re title))))
        (rejected "bad_value")
        (not (contains? priorities priority)) (rejected "bad_value")
        (not (or (nil? summary)
                 (and (string? summary) (<= (code-points (str/trim summary)) max-section-chars)
                      (not (re-find section-text-bad-re summary)) (not (str/includes? summary "\r"))
                      (not (re-find heading-line-re (str/trim summary))) (not (str/includes? summary "kohako-home op:")))))
        (rejected "bad_value")))
    (= "move" op)
    (let [{:keys [close reason]} req]
      (cond
        (not (and (string? ticket) (re-matches #"BOXP-\d{1,6}" ticket))) (rejected "bad_ticket")
        (or (contains? locked-move-lanes lane) (contains? locked-move-lanes to)) (rejected "lane_locked")
        (not (and (contains? move-lanes lane) (contains? move-lanes to))) (rejected "bad_lane")
        (not (and (string? line) (not (str/blank? line)) (not (str/includes? line "\n")))) (rejected "bad_line")
        (= lane to) (rejected "no_change")
        (not (if (= "Done" to)
               (and (contains? move-closes close)
                    (if (= "cancelled" close) (contains? move-reasons reason) (nil? reason)))
               (and (nil? close) (nil? reason))))
        (rejected "bad_value")))
    (= "assign" op)
    (cond
      (not (and (string? ticket) (re-matches #"BOXP-\d{1,6}" ticket))) (rejected "bad_ticket")
      (contains? locked-move-lanes lane) (rejected "lane_locked")
      (not (contains? assign-lanes lane)) (rejected "bad_lane")
      (not (and (string? line) (not (str/blank? line)) (not (str/includes? line "\n")))) (rejected "bad_line")
      (not (and (string? from) (re-matches assignee-re from))) (rejected "bad_from")
      (not= owner to) (rejected "bad_value")
      (= owner from) (rejected "no_change"))
    (= "note" op)
    (cond
      (not (and (string? ticket) (re-matches #"BOXP-\d{1,6}" ticket))) (rejected "bad_ticket")
      (not (and (string? text) (<= 1 (count text) max-note-chars) (seq (note-lines text)))) (rejected "bad_text"))
    :else (rejected "bad_op")))

(defn note-text
  "The Notes bullet body (after `- {date}: `): first line, then the rest indented."
  [op-id text]
  (let [[first-line & more] (note-lines text)]
    (str/join "\n" (cons (str "kohako-home op:" op-id " メモ: " first-line) (map #(str "  " %) more)))))

;; ---------------------------------------------------------------------------
;; Ledger: <root>/home-apply/ops.jsonl (no note text)

(defn ledger-lookup [path op-id]
  (when (fs/exists? path)
    (some (fn [l] (let [e (try (json/parse-string l true) (catch Exception _ nil))]
                    (when (= op-id (:op_id e)) e)))
          (str/split-lines (slurp (str path))))))

(defn ledger-append! [path entry]
  (fs/create-dirs (fs/parent (fs/path path)))
  (spit (str path) (str (json/generate-string entry) "\n") :append true))

(def ledger-mutex (Object.))

;; ---------------------------------------------------------------------------
;; HTTP

(defn settings
  "{:port :token} when both settings exist and the token is 16+ chars, else nil (closed)."
  [env]
  (let [port (some-> (get env "CODEX_TASK_BOARD_HOME_APPLY_PORT") str/trim parse-long)
        token (get env "CODEX_TASK_BOARD_HOME_APPLY_TOKEN")]
    (when (and port (< 0 port 65536) (string? token) (<= 16 (count token)))
      {:port port :token token})))

(defn- respond [status m]
  {:status status :headers {"Content-Type" "application/json; charset=utf-8"}
   :body (json/generate-string m)})

(defn- token-ok? [token header]
  (let [expected (.getBytes (str "Bearer " token) "UTF-8")
        given (.getBytes (str header) "UTF-8")]
    (java.security.MessageDigest/isEqual expected given)))

(defn- read-body
  "The body as a string, or ::too-large past max-body-bytes."
  [body max-body-bytes]
  (if (nil? body)
    ""
    (let [buf (byte-array (inc max-body-bytes))
          n (loop [off 0]
              (if (> off max-body-bytes) off
                  (let [r (.read ^java.io.InputStream body buf off (- (inc max-body-bytes) off))]
                    (if (neg? r) off (recur (+ off r))))))]
      (if (> n max-body-bytes) ::too-large (String. buf 0 n "UTF-8")))))

(defn- run-op [{:keys [reorder! note!] :as env} {:keys [op lane line before ticket op_id text] :as req}]
  (case op
    ("review-add" "review-edit" "review-state" "review-delivery")
    ((:review! env) (:path req) (= op "review-add")
     (when (and (= op "review-delivery") (#{"record" "claim"} (:action req))) (:sha req))
     (fn [lines] (review lines req)))
    "reorder" (reorder! (ticket-id line) (fn [lines] (reorder lines {:lane lane :line line :before before})))
    "note" (note! ticket (note-text op_id text))
    "edit" ((:edit! env) ticket (fn [files] (edit files req)))
    ;; 段 2b-2a: same locks and conflict-copy checks as edit; only :ticket is ever returned.
    "section" ((:edit! env) ticket (fn [files] (section files req)))
    ;; 段 2b-2b: the runner numbers, creates the ticket only when absent, then writes the board.
    "create" ((:create! env) op_id (fn [files] (create files req)))
    ;; 段 2b-3a: same locks as edit, plus a new rev and whether the ticket run lock exists.
    "move" ((:move! env) ticket (fn [files] (move files req)))
    ;; 段 2b-3b: the same effects as move (guard, locks, new rev, run lock).
    "assign" ((:move! env) ticket (fn [files] (assign files req)))))

(defn- reply [op-id {:keys [result reason ticket]} replayed?]
  (respond (if (= "rejected" (name result)) 400 200)
           (cond-> {:op_id op-id :result (name result) :replayed replayed?}
             (and reason (not= "applied" (name result))) (assoc :reason reason)
             (and ticket (= "applied" (name result))) (assoc :ticket ticket))))

(defn handler
  "Ring handler. env: {:token :ledger-path :reorder! (fn [ticket-id f]) :note! (fn [ticket text])}.
  reorder! calls f with the current board lines under the runner locks, writes
  :lines when :applied and returns {:result :reason}; note! appends once."
  [{:keys [token ledger-path] :as env}]
  (fn [{:keys [request-method uri headers body]}]
    (cond
      (not= "/apply" uri) (respond 404 {:error "not_found"})
      (not= :post request-method) (respond 405 {:error "method_not_allowed"})
      (not (token-ok? token (get headers "authorization"))) (respond 401 {:error "unauthorized"})
      :else
      ;; The JSON escaping of a 48,000-byte request can exceed 64 KiB.
      (let [raw (read-body body (if (= "record" (get headers "x-kohako-review")) 320000 max-body-bytes))]
        (if (= ::too-large raw)
          (respond 413 {:error "too_large"})
          (let [req (try (json/parse-string raw true) (catch Exception _ ::bad))]
            (if-not (and (map? req) (or (= "review-delivery" (:op req)) (<= (alength (.getBytes raw "UTF-8")) max-body-bytes)))
              (respond 400 {:result "rejected" :reason "bad_json" :replayed false})
              (let [op-id (:op_id req)
                    invalid (validate req)]
                (if (and invalid (= "bad_op_id" (:reason invalid)))
                  (reply nil invalid false)
                  (locking ledger-mutex
                    (if-let [prior (ledger-lookup ledger-path op-id)]
                      (reply op-id {:result (:result prior) :reason (:reason prior) :ticket (:ticket prior)} true)
                      (try
                        (let [out (or invalid (run-op env req))]
                          ;; busy is not final (nothing was written and the run lock will go): it is not
                          ;; recorded, so the same op id can be sent again, e.g. to finish a half-written move.
                          (when-not (= :busy (:result out))
                          (ledger-append! ledger-path
                                          (cond-> {:op_id op-id :op (:op req) :result (name (:result out))
                                                   :at (str (java.time.Instant/now))}
                                            (:reason out) (assoc :reason (:reason out))
                                            (= "reorder" (:op req)) (assoc :lane (:lane req))
                                            (= "note" (:op req)) (assoc :ticket (:ticket req))
                                            (= "edit" (:op req)) (assoc :ticket (:ticket req) :field (:field req))
                                            (= "section" (:op req)) (assoc :ticket (:ticket req) :section (:section req))
                                            (= "create" (:op req)) (assoc :lane (:lane req) :ticket (:ticket out))
                                            (= "move" (:op req)) (assoc :ticket (:ticket req) :lane (:lane req) :to (:to req))
                                            (= "assign" (:op req)) (assoc :ticket (:ticket req) :lane (:lane req) :from (:from req)))))
                          (reply op-id out false))
                        (catch Exception e
                          (binding [*out* *err*] (println "home-apply: write failed for" op-id (if (str/starts-with? (str (:op req)) "review-") "review" (.getMessage e))))
                          (respond 500 {:op_id op-id :error "write_failed"}))))))))))))))

(defn start!
  "Start listening on 0.0.0.0:port (reachability is limited by NetworkPolicy).
  Returns the stop fn."
  [{:keys [port]} env]
  (require 'org.httpkit.server)
  ((resolve 'org.httpkit.server/run-server) (handler env) {:port port :ip "0.0.0.0" :max-body (* 1024 1024)}))
