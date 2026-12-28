#!/usr/bin/env bb

(ns task-board
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.java.io]
            [clojure.java.shell :as shell]
            [clojure.string :as str])
  (:import [java.io RandomAccessFile PushbackReader StringReader]
           [java.security MessageDigest]))

(def lanes
  {"Backlog" "backlog"
   "Ready" "ready"
   "In Progress" "in-progress"
   "Blocked" "blocked"
   "Done" "done"})

;; BOXP-395: Review is retired and cannot be a destination. A leftover card stays
;; readable so it can be moved out rather than vanish from the board.
(def readable-lanes (assoc lanes "Review" "review" "Waiting" "waiting"))

;; BOXP-883: a Waiting card must carry exactly one wait record, which only the
;; runner's wait-reserve writes. The helper never puts a card into Waiting, but a
;; card already there can be edited in place (same lane, rev and wait:: summary)
;; or moved out like any other card.
(def card-lanes (assoc lanes "Waiting" "waiting"))

(def status->lane (into {} (map (fn [[lane status]] [status lane]) lanes)))

(def codex-request-lanes #{"Backlog" "Ready" "Blocked"})

(def section-names
  {"summary" "Summary"
   "acceptance" "Acceptance Criteria"
   "context" "Context"
   "plan" "Plan"
   "notes" "Notes"})

(defn die [message]
  (binding [*out* *err*]
    (println message))
  (System/exit 1))

(defn own-run? [id]
  (boolean (and (seq (System/getenv "CODEX_TASK_BOARD_RUN_ID"))
                (= id (System/getenv "CODEX_TASK_BOARD_TICKET")))))

(defn refuse-own-handoff!
  "BOXP-826 / BOXP-918: inside a Task Board run (CODEX_TASK_BOARD_RUN_ID and
  CODEX_TASK_BOARD_TICKET are set by the runner) the helper never writes a new
  revision of the run's own ticket. A new revision is how the runner tells the
  Owner's assignment, so any operation that would write one (an assignee
  change, a lane or status change, request-codex) is refused, whatever the
  ticket or card says: a hand edit of the ticket's assignee followed by a lane
  update can no longer be copied onto the card as the Owner's (fail-closed;
  codex review of arch#16000). The handoff goes through TASK_BOARD_HANDOFF and
  its reason, which the runner checks; the runner moves the card itself."
  [id requested new-rev?]
  (when (and new-rev? (own-run? id))
    (binding [*out* *err*]
      (println (str "refused: " id " is the ticket of this Task Board run; the run does not change its assignee or lane. "
                    "To hand the remaining work to another worker, end with TASK_BOARD_HANDOFF: " (or requested "<name>")
                    ", TASK_BOARD_HANDOFF_REASON: <reason> and TASK_BOARD_RESULT: continue; the runner checks it "
                    "(gates, the ticket's Conditions, the handoff chain limit) and moves the card itself.")))
    (System/exit 4)))

(defn new-rev []
  (str (Long/toString (System/currentTimeMillis) 36) "-" (format "%04x" (rand-int 65536))))

(defn now-date []
  (subs (.toString (java.time.LocalDate/now)) 0 10))

(defn now-timestamp []
  (.format (java.time.ZonedDateTime/now)
           (java.time.format.DateTimeFormatter/ofPattern "yyyy-MM-dd HH:mm:ss z")))

(defn json-escape [s]
  (-> (str s)
      (str/replace "\\" "\\\\")
      (str/replace "\"" "\\\"")
      (str/replace "\b" "\\b")
      (str/replace "\f" "\\f")
      (str/replace "\n" "\\n")
      (str/replace "\r" "\\r")
      (str/replace "\t" "\\t")))

(declare ->json)

(defn ->json [v]
  (cond
    (nil? v) "null"
    (string? v) (str "\"" (json-escape v) "\"")
    (keyword? v) (->json (name v))
    (number? v) (str v)
    (true? v) "true"
    (false? v) "false"
    (map? v) (str "{"
                  (str/join "," (map (fn [[k val]]
                                         (str (->json (name k)) ":" (->json val)))
                                       v))
                  "}")
    (sequential? v) (str "[" (str/join "," (map ->json v)) "]")
    :else (->json (str v))))

(defn print-result [opts data]
  (if (:json opts)
    (println (->json data))
    (println (pr-str data))))

(defn parse-args [args]
  (loop [xs args opts {:positionals []}]
    (if (empty? xs)
      opts
      (let [[x & more] xs]
        (case x
          "--vault" (recur (nnext xs) (assoc opts :vault (first more)))
          "--lane" (recur (nnext xs) (assoc opts :lane (first more)))
          "--title" (recur (nnext xs) (assoc opts :title (first more)))
          "--summary" (recur (nnext xs) (assoc opts :summary (first more)))
          "--summary-file" (recur (nnext xs) (assoc opts :summary (slurp (first more))))
          "--acceptance" (recur (nnext xs) (assoc opts :acceptance (first more)))
          "--acceptance-file" (recur (nnext xs) (assoc opts :acceptance (slurp (first more))))
          "--context" (recur (nnext xs) (assoc opts :context (first more)))
          "--context-file" (recur (nnext xs) (assoc opts :context (slurp (first more))))
          "--plan" (recur (nnext xs) (assoc opts :plan (first more)))
          "--plan-file" (recur (nnext xs) (assoc opts :plan (slurp (first more))))
          "--notes" (recur (nnext xs) (assoc opts :notes (first more)))
          "--notes-file" (recur (nnext xs) (assoc opts :notes (slurp (first more))))
          "--note" (recur (nnext xs) (assoc opts :note (first more)))
          "--note-file" (recur (nnext xs) (assoc opts :note (slurp (first more))))
          "--source" (recur (nnext xs) (assoc opts :source (first more)))
          "--intent" (recur (nnext xs) (assoc opts :intent (first more)))
          "--source-root" (recur (nnext xs) (assoc opts :source-root (first more)))
          "--expected-ticket-sha256" (recur (nnext xs) (assoc opts :expected-ticket-sha256 (first more)))
          "--expected-board-sha256" (recur (nnext xs) (assoc opts :expected-board-sha256 (first more)))
          "--expected-after-board-sha256" (recur (nnext xs) (assoc opts :expected-after-board-sha256 (first more)))
          "--expected-source-sha256" (recur (nnext xs) (assoc opts :expected-source-sha256 (first more)))
          "--expected-helper-sha256" (recur (nnext xs) (assoc opts :expected-helper-sha256 (first more)))
          "--expected-rev" (recur (nnext xs) (assoc opts :expected-rev (first more)))
          "--expected-revision" (recur (nnext xs) (assoc opts :expected-revision (first more)))
          "--actor" (recur (nnext xs) (assoc opts :actor (first more)))
          "--writer-generation" (recur (nnext xs) (assoc opts :writer-generation (first more)))
          "--priority" (recur (nnext xs) (assoc opts :priority (first more)))
          "--assignee" (recur (nnext xs) (assoc opts :assignee (first more)))
          "--claude-effort" (recur (nnext xs) (assoc opts :claude-effort (first more)))
          "--until" (recur (nnext xs) (assoc opts :until (first more)))
          "--for" (recur (nnext xs) (assoc opts :for (first more)))
          "--deadline" (recur (nnext xs) (assoc opts :deadline (first more)))
          "--by" (recur (nnext xs) (assoc opts :by (first more)))
          "--reply-id" (recur (nnext xs) (assoc opts :reply-id (first more)))
          "--repo" (recur (nnext xs) (assoc opts :repo (first more)))
          "--s1-trial" (recur (nnext xs) (assoc opts :s1-trial (or (first more) "")))
          "--force-plan" (recur more (assoc opts :force-plan true))
          "--follow-up" (recur more (assoc opts :follow-up true))
          "--parent" (recur (nnext xs) (assoc opts :parent (first more)))
          "--follow-up-key" (recur (nnext xs) (assoc opts :follow-up-key (first more)))
          "--wait-for" (recur (nnext xs) (assoc opts :wait-for (first more)))
          "--hold" (recur (nnext xs) (assoc opts :hold (first more)))
          "--dry-run" (recur more (assoc opts :dry-run true))
          "--confirm" (recur more (assoc opts :confirm true))
          "--json" (recur more (assoc opts :json true))
          (recur more (update opts :positionals conj x)))))))

(defn vault-path [opts]
  (or (:vault opts)
      (System/getenv "BOXP_OBSIDIAN_VAULT")
      "/home/boxp/Documents/obsidian-headless/BOXP"))

(defn board-path [vault]
  (fs/file vault "Boards" "Task Board.md"))

(defn tickets-dir [vault]
  (fs/file vault "Tickets"))

(defn ticket-path [vault id]
  (fs/file (tickets-dir vault) (str id ".md")))

(defn require-lane [lane]
  (when (= "Waiting" lane)
    (die (str "A card cannot be put into Waiting by hand: Waiting needs a wait record. Use "
              "`task-board.bb request-wait BOXP-N (--until ISO|--for BOXP-M[,..]) [--deadline ISO] "
              "--assignee AGENT --by NAME [--reply-id R]` (the runner applies it with its wait-reserve), "
              "or inside codex-workspace `bb /opt/codex-workspace/task-board/task_board_runner.bb wait-reserve BOXP-N "
              "(--until ISO|--for BOXP-M) --assignee AGENT --by NAME`.")))
  (when-not (contains? lanes lane)
    (die (str "Unsupported lane: " lane ". Expected one of " (str/join ", " (keys lanes)))))
  lane)

(defn read-text [path]
  (when-not (fs/exists? path)
    (die (str "Missing file: " path)))
  (slurp (str path)))

(defn write-text! [path content]
  (fs/create-dirs (fs/parent path))
  (spit (str path) content))

(defn write-text-atomic!
  "BOXP-996 (spec 15, codex review of arch#16091): write a hidden temp file in the
  same directory and rename it over `path`, so an interruption leaves the old or
  the new ticket and never an empty or half-written one (the runner exits on a
  ticket without frontmatter)."
  [path content]
  (let [target (fs/path (str path))
        dir (fs/parent target)
        tmp (fs/path dir (str "." (fs/file-name target) "." (random-uuid) ".tmp"))]
    (fs/create-dirs dir)
    (try
      (spit (str tmp) content)
      (java.nio.file.Files/move tmp target (into-array java.nio.file.CopyOption
                                                       [java.nio.file.StandardCopyOption/ATOMIC_MOVE
                                                        java.nio.file.StandardCopyOption/REPLACE_EXISTING]))
      (finally (fs/delete-if-exists tmp)))))

(defn ticket-lock-dir []
  (fs/path (System/getProperty "java.io.tmpdir") "task-board-locks"))

(defn canonical-path-hash [path]
  (let [canonical (.getCanonicalPath (java.io.File. (str path)))
        digest (MessageDigest/getInstance "SHA-256")
        hash-bytes (.digest digest (.getBytes canonical "UTF-8"))]
    (subs (apply str (map #(format "%02x" (bit-and % 0xff)) hash-bytes)) 0 16)))

(defn with-file-lock [path f]
  (let [safe-name (str/replace (str (fs/file-name path)) #"[^a-zA-Z0-9._-]" "_")
        phash (canonical-path-hash path)
        lock-file (str (fs/path (ticket-lock-dir) (str phash "-" safe-name ".lock")))]
    (fs/create-dirs (ticket-lock-dir))
    (with-open [raf (RandomAccessFile. lock-file "rw")
                channel (.getChannel raf)]
      (let [_lock (.lock channel)]
        (f)))))

(defn with-ticket-lock
  "Also takes the lock on the vault's volume (see task_board_todos.bb with-lock), which
  separate containers share. A dry-run writes nothing and must not create it in the vault."
  [opts ticket-path f]
  (if (:dry-run opts)
    (with-file-lock ticket-path f)
    (let [vault (fs/parent (fs/parent (fs/absolutize ticket-path)))
          safe-name (str/replace (str (fs/file-name ticket-path)) #"[^a-zA-Z0-9._-]" "_")
          lock-file (fs/path vault ".task-board-locks" (str safe-name ".lock"))]
      (fs/create-dirs (fs/parent lock-file))
      (with-open [raf (RandomAccessFile. (str lock-file) "rw")
                  channel (.getChannel raf)]
        (let [_lock (.lock channel)]
          (with-file-lock ticket-path f))))))
(defn with-board-lock [board-path f] (with-file-lock board-path f))

;; BOXP-201 I3: opt-in lock shared with the runner and vault_writer.bb. Unset in
;; deployment, where the per-file locks above behave exactly as before. It is
;; taken before any per-file lock.
(defn with-vault-writer-lock [opts f]
  (let [dir (System/getenv "TASK_BOARD_VAULT_WRITER_LOCK_DIR")]
    ;; A dry-run writes nothing, so it must not create the lock dir or file either.
    (if (or (str/blank? dir) (:dry-run opts))
      (f)
      (do
        (fs/create-dirs dir)
        (with-open [raf (RandomAccessFile. (str (fs/path dir "vault-writer.lock")) "rw")
                    channel (.getChannel raf)]
          (let [_lock (.lock channel)]
            (f)))))))

(defn present [s]
  (when-not (str/blank? (str s)) s))

(defn parse-frontmatter [content]
  (let [lines (str/split-lines content)]
    (when-not (= "---" (first lines))
      (die "Ticket is missing frontmatter start delimiter"))
    (let [end-idx (first (keep-indexed (fn [idx line]
                                         (when (and (pos? idx) (= "---" line)) idx))
                                       lines))]
      (when-not end-idx
        (die "Ticket is missing frontmatter end delimiter"))
      {:frontmatter-lines (subvec (vec lines) 1 end-idx)
       :body-lines (subvec (vec lines) (inc end-idx))})))

(defn fm-get [fm-lines k]
  (some (fn [line]
          (when-let [[_ key value] (re-matches #"^([A-Za-z0-9_-]+):\s*(.*)$" line)]
            (when (= key k) value)))
        fm-lines))

(defn fm-set [fm-lines k value]
  (let [needle (str k ":")
        value (or value "")
        new-line (if (str/blank? value) needle (str k ": " value))
        replaced (atom false)
        out (mapv (fn [line]
                    (if (str/starts-with? line needle)
                      (do (reset! replaced true) new-line)
                      line))
                  fm-lines)]
    (if @replaced
      out
      (conj out new-line))))

(defn render-ticket [fm-lines body-lines]
  (str "---\n"
       (str/join "\n" fm-lines)
       "\n---\n"
       (str/join "\n" body-lines)
       (when-not (str/ends-with? (str/join "\n" body-lines) "\n") "\n")))

(defn ticket-id-from-path [path]
  (second (re-find #"(BOXP-\d+)\.md$" (str path))))

(defn parse-heading [body-lines]
  (some (fn [line]
          (second (re-find #"^#\s+BOXP-\d+:\s*(.+)$" line)))
        body-lines))

(defn replace-heading [body-lines id title]
  (mapv (fn [line]
          (if (re-find #"^#\s+BOXP-\d+:" line)
            (str "# " id ": " title)
            line))
        body-lines))

(defn find-section-range [body-lines section]
  (let [header (str "## " section)
        start (first (keep-indexed #(when (= %2 header) %1) body-lines))]
    (when start
      (let [end (or (first (keep-indexed (fn [idx line]
                                           (when (and (> idx start) (str/starts-with? line "## "))
                                             idx))
                                         body-lines))
                    (count body-lines))]
        [start end]))))

(defn replace-section [body-lines section content]
  (let [content-lines (if (str/blank? (or content ""))
                        []
                        (str/split-lines (str/trimr content)))
        new-lines (vec (concat [(str "## " section) ""] content-lines))]
    (if-let [[start end] (find-section-range body-lines section)]
      (vec (concat (subvec body-lines 0 start)
                   new-lines
                   [""]
                   (drop-while str/blank? (subvec body-lines end))))
      (vec (concat body-lines [""] new-lines [""])))))

(defn append-note-lines [body-lines source note]
  (let [source (or source "hermes-agent")
        entry (str "- " (now-timestamp) " [" source "]: " (str/trim (or note "")))]
    (if-let [[_ end] (find-section-range body-lines "Notes")]
      (vec (concat (subvec body-lines 0 end)
                   (cond-> []
                     (not= "" (get body-lines (dec end) "")) (conj "")
                     true (conj entry))
                   (subvec body-lines end)))
      (vec (concat body-lines ["" "## Notes" "" entry])))))

(defn ticket-data [vault id]
  (let [path (ticket-path vault id)
        content (read-text path)
        {:keys [frontmatter-lines body-lines]} (parse-frontmatter content)]
    {:id id
     :path (str path)
     :frontmatter-lines frontmatter-lines
     :body-lines body-lines
     :title (parse-heading body-lines)
     :status (fm-get frontmatter-lines "status")
     :priority (fm-get frontmatter-lines "priority")
     :assignee (fm-get frontmatter-lines "assignee")
     :claude-effort (present (fm-get frontmatter-lines "claude-effort"))
     :repo (fm-get frontmatter-lines "repo")
     :rev (present (fm-get frontmatter-lines "board_rev"))}))

(defn card-line? [line]
  (boolean (re-find #"- \[[ xX]\] \[\[Tickets/BOXP-\d+\|" line)))

(defn encode-card-title [title]
  (-> (str title)
      (str/replace "\\" "\\\\")
      (str/replace "]" "\\]")))

(defn decode-card-title [title]
  (str/replace title #"\\(.)" "$1"))

(defn parse-card [lane line]
  (when-let [[_ done id title rest] (re-find #"- \[([ xX])\] \[\[Tickets/(BOXP-\d+)\|BOXP-\d+:\s*((?:\\.|[^\]])+)\]\](.*)$" line)]
    {:id id
     :title (str/trim (decode-card-title title))
     :lane lane
     :done (= "x" (str/lower-case done))
     :status (second (re-find #"status::([^\s]+)" rest))
     :priority (second (re-find #"priority::([^\s]+)" rest))
     :assignee (second (re-find #"assignee::([^\s]+)" rest))
     :rev (second (re-find #"(?:^|\s)rev::([^\s]+)" rest))
     :done-date (second (re-find #"done::([^\s]+)" rest))
     :wait (second (re-find #"(?:^|\s)wait::([^\s]+)" rest))
     :repo (vec (map second (re-seq #"repo::([^\s]+)" rest)))
     :raw line}))

(defn board-cards [board]
  (loop [lines (str/split-lines board)
         lane nil
         cards []]
    (if (empty? lines)
      cards
      (let [line (first lines)
            heading (second (re-find #"^##\s+(.+?)\s*$" line))
            ;; A non-lane heading (e.g. "## Notes") ends the current lane: cards
            ;; below it belong to no lane, matching the runner's parse-board-cards.
            lane (cond
                   (nil? heading) lane
                   (contains? readable-lanes heading) heading
                   :else nil)
            card (and lane (parse-card lane line))]
        (recur (rest lines) lane (cond-> cards card (conj card)))))))

(defn card-for [board id]
  (let [cards (filter #(= id (:id %)) (board-cards board))]
    (when (> (count cards) 1)
      (die (str "Multiple board cards found for " id)))
    (first cards)))

(defn remove-card [lines id]
  ;; Foreign sections can contain copies that must survive lane updates.
  (loop [remaining lines lane nil result []]
    (if (empty? remaining)
      result
      (let [line (first remaining)
            heading (second (re-find #"^##\s+(.+?)\s*$" line))
            lane (cond (nil? heading) lane (contains? readable-lanes heading) heading :else nil)]
        (recur (rest remaining) lane
               (if (and lane (card-line? line) (str/includes? line (str "[[Tickets/" id "|")))
                 result
                 (conj result line)))))))

(defn repo-values [repo]
  (cond
    (nil? repo) []
    (sequential? repo) (vec (remove str/blank? repo))
    :else (vec (remove str/blank? (map str/trim (str/split (str repo) #","))))))

(defn card-line [{:keys [id title lane priority assignee repo rev done done-date wait]}]
  (let [status (or (card-lanes lane) (lanes (require-lane lane)))
        checkbox (if (or done (= lane "Done")) "x" " ")
        done-date (or done-date (when (= lane "Done") (now-date)))
        meta (cond-> [(str "status::" status)
                      (str "priority::" (or priority "medium"))]
               (seq assignee) (conj (str "assignee::" assignee))
               (seq (repo-values repo)) (into (map #(str "repo::" %) (repo-values repo)))
               (seq rev) (conj (str "rev::" rev))
               (and (= lane "Waiting") (seq wait)) (conj (str "wait::" wait)))]
    (str "- [" checkbox "] [[Tickets/" id "|" id ": " (encode-card-title title) "]] #ticket " (str/join " " meta)
         (when (and (= lane "Done") (seq done-date)) (str " done::" done-date)))))

(defn insert-card [board id card]
  (let [lane (:lane card)
        _ (when-not (contains? card-lanes lane) (require-lane lane))
        lines (remove-card (vec (str/split-lines board)) id)
        heading (str "## " lane)
        idx (first (keep-indexed #(when (= %2 heading) %1) lines))]
    (when-not idx
      (die (str "Board lane not found: " lane)))
    (let [insert-idx (if (and (< (inc idx) (count lines)) (str/blank? (get lines (inc idx))))
                       (+ idx 2)
                       (inc idx))
          out (vec (concat (subvec lines 0 insert-idx)
                           [(card-line card)]
                           (subvec lines insert-idx)))]
      (str (str/join "\n" out) "\n"))))

(defn apply-ticket-update [ticket updates]
  (let [status (:status updates)
        fm0 (:frontmatter-lines ticket)
        fm1 (reduce (fn [fm [k v]]
                      (fm-set fm k v))
                    fm0
                    (remove (fn [[_ v]] (nil? v))
                            {"board_rev" (:rev updates)
                             "status" status
                             "priority" (:priority updates)
                             "assignee" (:assignee updates)
                             "repo" (:repo updates)
                             "claude-effort" (:claude-effort updates)
                             "closed" (:closed updates)}))
        body0 (:body-lines ticket)
        body1 (if-let [title (:title updates)]
                (replace-heading body0 (:id ticket) title)
                body0)
        body2 (reduce (fn [body [k section]]
                        (let [value ((keyword k) updates)]
                          (if (some? value)
                            (replace-section body section value)
                            body)))
                      body1
                      section-names)
        body3 (if-let [note (:append-note updates)]
                (append-note-lines body2 (:note-source updates) note)
                body2)]
    (render-ticket fm1 body3)))

(defn ticket-number [id]
  (some-> id (str/replace "BOXP-" "") parse-long))

(defn next-ticket-id [vault board]
  (let [file-ids (for [p (fs/glob (tickets-dir vault) "BOXP-*.md")
                       :let [id (ticket-id-from-path p)
                             n (some-> id ticket-number)]
                       :when n]
                   n)
        board-ids (for [card (board-cards board)
                        :let [n (some-> (:id card) ticket-number)]
                        :when n]
                    n)
        ids (concat file-ids board-ids)]
    (str "BOXP-" (inc (apply max 0 ids)))))

(def claude-effort-levels ["low" "medium" "high" "xhigh" "max"])

(defn check-claude-effort
  "BOXP-1391 (vault Projects/task-board-claude-effort/spec.md): opts with
  :claude-effort checked, \"\" for none. Refused before anything is written; the
  runner checks the model when it starts the run."
  [opts assignee]
  (if-not (contains? opts :claude-effort)
    opts
    (let [value (:claude-effort opts)]
      (when-not (some #{value} (conj claude-effort-levels "none"))
        (die (str "--claude-effort expects one of " (str/join ", " claude-effort-levels) ", or none to clear it: " (pr-str value))))
      (when (and (not= "none" value) (present assignee)
                 (not (or (#{"boxp" "fable"} assignee) (str/starts-with? assignee "claude-"))))
        (die (str "--claude-effort applies to Claude assignees only, not " assignee " (Codex: use an assignee such as codex-sol-high)")))
      (when (and (not= "none" value) (contains? opts :s1-trial))
        (die "--claude-effort cannot be combined with --s1-trial"))
      (assoc opts :claude-effort (if (= "none" value) "" value)))))

(defn claude-effort-change-note
  "The Notes line of a change, or nil when the value stays the same."
  [opts ticket]
  (let [old (or (present (fm-get (:frontmatter-lines ticket) "claude-effort")) "") new (:claude-effort opts)]
    (when (and new (not= old new))
      (str "claude-effort: " (or (present old) "指定なし") " → " (or (present new) "指定なし") "（次の起動から）"))))

(defn create-ticket-content [{:keys [id title summary acceptance context plan notes priority assignee repo lane closed-date rev claude-effort]}]
  (let [status (lanes lane)]
    (str "---\n"
         "id: " id "\n"
         "type: task\n"
         (str/join "\n" (fm-set [] "board_rev" rev)) "\n"
         "status: " status "\n"
         "priority: " (or priority "medium") "\n"
         "assignee: " (or assignee "boxp") "\n"
         "reporter: boxp\n"
         "project: BOXP\n"
         "epic:\n"
         "sprint:\n"
         "repo: " (or repo "") "\n"
         "estimate:\n"
         "created: " (now-date) "\n"
         "due:\n"
         "closed:" (when (seq closed-date) (str " " closed-date)) "\n"
         (when (present claude-effort) (str "claude-effort: " claude-effort "\n"))
         "tags:\n"
         "  - ticket\n"
         "---\n\n"
         "# " id ": " title "\n\n"
         "## Summary\n\n"
         (or summary "") "\n\n"
         "## Acceptance Criteria\n\n"
         (or acceptance "- [ ] ") "\n\n"
         "## Context\n\n"
         (or context "- 背景:\n- 関連リンク:\n- 関連ノート:") "\n\n"
         "## Plan\n\n"
         (or plan "- [ ] 調査\n- [ ] 実装または作業\n- [ ] 確認") "\n\n"
         "## Notes\n\n"
         (or notes "作業ログや判断メモを書く。") "\n")))

(defn cmd-list [opts]
  (let [vault (vault-path opts)
        board (read-text (board-path vault))
        lane (:lane opts)
        ;; Listing is reading: Waiting (and the retired Review) may be filtered on.
        _ (when (and lane (not (contains? readable-lanes lane)))
            (die (str "Unsupported lane: " lane ". Expected one of " (str/join ", " (keys readable-lanes)))))
        cards (cond->> (board-cards board)
                lane (filter #(= lane (:lane %))))]
    (print-result opts {:tickets (vec cards)})))

(declare wait-request-view)

(defn cmd-show [opts id]
  (let [vault (vault-path opts)
        board (read-text (board-path vault))
        ticket (ticket-data vault id)
        cards (vec (filter #(= id (:id %)) (board-cards board)))
        card (first cards)]
    (print-result opts {:ticket (select-keys ticket [:id :path :title :status :priority :assignee :claude-effort :repo :rev])
                        :card card
                        :wait-request (wait-request-view (:frontmatter-lines ticket))
                        :consistency {:ticket-rev (:rev ticket) :card-rev (:rev card)
                                      :rev-match (= (:rev ticket) (:rev card))
                                      :assignee-match (= (:assignee ticket) (:assignee card))
                                      :duplicate-cards (count cards) :card-lanes (mapv :lane cards)}})))

(defn cmd-verify-dispatch [opts id]
  (let [expected (or (:expected-rev opts) (die "verify-dispatch requires --expected-rev"))
        epoch (try (Long/parseLong (first (str/split expected #"-")) 36)
                   (catch Exception _ (die "invalid --expected-rev")))
        vault (vault-path opts)
        ticket (ticket-data vault id)
        cards (vec (filter #(= id (:id %)) (board-cards (read-text (board-path vault)))))
        card (first cards)
        notes (when-let [[start end] (find-section-range (:body-lines ticket) "Notes")]
                (subvec (:body-lines ticket) start end))
        started (when (#{"In Progress" "Review" "Waiting" "Blocked" "Done"} (:lane card))
                  (some (fn [[_ run timestamp agent]]
                          (try
                            (let [fmt (java.time.format.DateTimeFormatter/ofPattern "yyyyMMdd'T'HHmmss'Z'")
                                  instant (.toInstant (.atOffset (java.time.LocalDateTime/parse timestamp fmt) java.time.ZoneOffset/UTC))]
                              (when (and (>= (.getEpochSecond instant) (quot epoch 1000))
                                         (or (nil? (:assignee opts)) (= agent (:assignee opts))))
                                run))
                            (catch Exception _ nil)))
                        (re-seq #"Codex task-board run ((\d{8}T\d{6}Z)[^\s]*) started from .* using ([^\s]+?)\.?(?:\s|$)" (str/join "\n" notes))))
        tr (:rev ticket) cr (:rev card) assignee (:assignee opts)
        state (cond
                (> (count cards) 1) "duplicate-cards"
                started "started"
                (and (= tr cr) (not= tr expected)) "reverted"
                (not= tr cr) "pending-sync"
                (and (= tr cr expected) (or (nil? assignee) (= assignee (:assignee ticket)))) "awaiting-pickup"
                :else "unknown")]
    (print-result opts {:action "verify-dispatch" :id id :state state :ticket-rev tr :card-rev cr
                        :ticket-assignee (:assignee ticket) :card-assignee (:assignee card)
                        :lane (:lane card) :started-run started :duplicate-cards (count cards)})
    (when-let [code ({"duplicate-cards" 3 "reverted" 4 "pending-sync" 5 "unknown" 6} state)]
      (System/exit code))))

;; BOXP-849: S1 限定試行の起票入口。仕様: vault Projects/model-usage-attribution/s1-intake-spec.md
;; 適合の判断は起票者（Hermes）が --s1-trial で示し、枠の空きと重複防止はここで台帳を見て決める。
(def s1-origin "BOXP-585")
(def s1-ledger-rel ["Projects" "model-usage-attribution" "trial-s1.md"])
(def s1-row-re #"^\|\s*(\d+)\s*\|.*\|\s*$")

(defn s1-ledger-path [vault] (apply fs/file vault s1-ledger-rel))

(defn s1-ledger-section
  "[start end) of the ledger table section (2章), or nil."
  [lines]
  (when-let [start (first (keep-indexed (fn [i l] (when (and (str/starts-with? l "## ") (str/includes? l "試行枠の台帳")) i)) lines))]
    [start (or (first (keep-indexed (fn [i l] (when (and (> i start) (str/starts-with? l "## ")) i)) lines))
               (count lines))]))

(defn s1-row-cells [line]
  (mapv str/trim (str/split (subs (str/trim line) 1 (dec (count (str/trim line)))) #"\|" -1)))

(defn s1-slots
  "Slot rows of the ledger as [{:n :line-index :free?}], or nil when the table cannot be read."
  [content]
  (let [lines (vec (str/split-lines content))]
    (when-let [[start end] (s1-ledger-section lines)]
      (let [rows (for [i (range start end)
                       :let [line (nth lines i)]
                       :when (re-matches s1-row-re line)
                       :let [cells (s1-row-cells line)]
                       :when (= 6 (count cells))]
                   {:n (parse-long (first cells)) :line-index i
                    :free? (and (= "（空き）" (nth cells 1)) (= "待ち" (nth cells 5)))})]
        (when (seq rows) (vec rows))))))

(defn s1-decision
  "Pure decision for create --s1-trial (spec 2章). slots is nil when the ledger is unavailable."
  [{:keys [assignee lane slots]}]
  (cond
    (not= "claude-opus" assignee) {:s1 "kept:not-default" :assignee assignee}
    (not (#{"Backlog" "Ready"} lane)) {:s1 "kept:lane" :assignee assignee}
    (nil? slots) {:s1 "kept:ledger-unavailable" :assignee assignee}
    :else (if-let [slot (first (filter :free? slots))]
            {:s1 "assigned" :assignee "claude-sonnet" :slot (:n slot) :total (count slots) :line-index (:line-index slot)}
            {:s1 "kept:slots-full" :assignee assignee})))

(defn s1-clean [s] (str/trim (str/replace (str s) #"[|\r\n]+" " ")))

(defn s1-marker [{:keys [slot total]}] (str "S1試行 " slot "/" total "（" s1-origin "）"))

(defn with-s1-ledger-lock
  "Vault-volume lock for the ledger (shared with other containers), then the local lock.
  Calls (f ledger-ok?). Without --s1-trial, in a dry-run or with no ledger it takes no lock
  (a create without --s1-trial never touches the ledger). When the lock cannot be taken,
  f runs with ledger-ok? false and the S1 path keeps the requested assignee
  (spec 2章: every failure of the S1 side path stays out of the create itself)."
  [opts vault s1? f]
  (let [path (s1-ledger-path vault)]
    (if (or (not s1?) (:dry-run opts) (not (fs/exists? path)))
      (f true)
      (let [held (try
                   (let [lock-file (fs/path vault ".task-board-locks" "trial-s1.md.lock")
                         _ (fs/create-dirs (fs/parent lock-file))
                         raf (RandomAccessFile. (str lock-file) "rw")]
                     (try
                       (.lock (.getChannel raf))
                       raf
                       (catch Throwable e (.close raf) (throw e))))
                   (catch Exception e
                     (binding [*out* *err*] (println "S1: ledger lock failed, keeping assignee:" (.getMessage e)))
                     nil))]
        (if held
          (try (with-file-lock path #(f true)) (finally (.close held)))
          (f false))))))

(defn follow-up-ticket-lock [opts path f] (with-ticket-lock opts path f))

;; BOXP-1448: 委任済み作業の残課題の起票。仕様: vault Projects/task-board-follow-up/spec.md
;; このブロックは boxp/dotfiles と boxp/arch (Hermes) の helper で同じ内容にする。
(def follow-up-max-depth 3)
(def follow-up-max-unfinished 5)
(def follow-up-max-total 20)
(def follow-up-assignee-re
  #"fable|claude-(?:fable|opus|sonnet)|codex(?:-[a-z0-9.-]+)?|localllm(?:-coder)?|antigravity")

(defn refuse! [message]
  (binding [*out* *err*] (println (str "refused: " message)))
  (System/exit 4))

(defn run-ticket
  "The ticket of the Task Board run this process belongs to, when it works on that run's own vault."
  [vault]
  (let [run-vault (System/getenv "CODEX_TASK_BOARD_VAULT")]
    (when (and (present (System/getenv "CODEX_TASK_BOARD_RUN_ID")) (present run-vault)
               (= (str (fs/canonicalize vault)) (str (fs/canonicalize run-vault))))
      (present (System/getenv "CODEX_TASK_BOARD_TICKET")))))

(defn refuse-idle-create!
  "F3: a run never leaves a new ticket where nobody picks it up without saying why."
  [opts vault lane]
  (when (and (run-ticket vault) (not (:dry-run opts)) (not= "Done" lane)
             (or (= "Backlog" lane) (contains? #{nil "boxp"} (present (:assignee opts)))))
    (refuse! (str "a Task Board run does not leave a new ticket in Backlog or with boxp. "
                  "Remaining work: create --follow-up --title T --summary S [--assignee AGENT] [--wait-for BOXP-N] (Ready, with an assignee). "
                  "Only when it cannot start without the Owner: create --follow-up --hold \"REASON\" ..."))))

(defn follow-up-frontmatter
  "Frontmatter lines of a ticket, or nil when the file cannot be read as a ticket (another broken ticket never stops a create)."
  [path]
  (try
    (with-open [r (clojure.java.io/reader (str path))]
      (let [[head & more] (line-seq r)
            [fm end] (split-with #(not= "---" %) more)]
        (when (and (= "---" head) (seq end)) (vec fm))))
    (catch Exception _ nil)))

(defn follow-ups-of [vault parent]
  (vec (for [p (sort (map str (fs/glob (tickets-dir vault) "BOXP-*.md")))
             :let [id (ticket-id-from-path p)]
             :when (and id (> (ticket-number id) (ticket-number parent)))
             :let [fm (follow-up-frontmatter p)]
             :when (and fm (= parent (fm-get fm "follow_up_of")))]
         {:id id :fm fm :key (fm-get fm "follow_up_key") :hold? (= "true" (fm-get fm "follow_up_hold"))})))

(defn follow-up-depth
  "0 for a ticket that is not a follow-up itself."
  [vault id]
  (loop [id id depth 0]
    (let [fm (follow-up-frontmatter (ticket-path vault id))
          parent (some-> fm (fm-get "follow_up_of") present)]
      (if (and parent (<= depth follow-up-max-depth)) (recur parent (inc depth)) depth))))

(defn inherited-constraints
  "F8: the parent's constraints in force. Approvals are never copied."
  [ticket]
  ;; BOXP-1497/1503: lines are split into items and children as task_board_todos.bb
  ;; parse-conditions splits them (spec rule 3). A line in any other form is a constraint as
  ;; it is written, so it is copied too. A line written as an approval or a cancellation is
  ;; not, with its children; unlike the parser, a blank line does not end those children.
  (let [lines (->> (:body-lines ticket)
                   (drop-while #(not (re-matches #"## Conditions[ \t]*" %)))
                   rest
                   (take-while #(not (str/starts-with? % "## "))))]
    (:out
     (reduce
      (fn [{:keys [under] :as acc} line]
        (let [words (str/trim (str/replace line #"^\s*(?:[-*+]\s+|[-*+]$)?(?:\[.?\](?:\s+|$))?" ""))
              indented? (and under (re-find #"^\s+\S" line))]
          (cond
            (re-matches #"\s*(?:(?:[-*+]|\d+[.)])\s*)?(?:\[.?\])?\s*" line)
            (if (or indented? (= :skip under)) acc (assoc acc :under nil))
            (and indented? (not (re-find #"^\s*[-*]\s+(?:\[.?\]\s+)?CD-" line)))
            (if (or (= :skip under) (re-find #"^\s*[-*]\s*(?:由来|取消理由|取消者):" line))
              acc
              (update acc :out conj words))
            (re-find #"^CD-\d+【(?:承認|取消)】" words) (assoc acc :under :skip)
            (re-matches #"CD-\d+\s*(?:【[^】]*】)?" words) (assoc acc :under :copy)
            :else (-> acc (assoc :under :copy) (update :out conj words)))))
      {:under nil :out []}
      lines))))

(defn follow-up-context [opts parent constraints deps]
  (str (when-let [c (present (:context opts))] (str (str/trimr c) "\n"))
       "- 親票: [[Tickets/" (:id parent) "|" (:id parent) "]] の残課題\n"
       "- 承認は親票から引き継がない。実機操作・書込み・公開・外部連絡・課金・本番変更など承認が要る操作は、この票に本人の承認がない限り行わず、できる所まで進めて blocked で確認する。"
       (when (seq deps) (str "\n- 依存・排他: " (str/join ", " deps) " が終わるまで着手しない。"))
       (when-let [h (present (:hold opts))] (str "\n- 保留の理由: " (str/trim (str/replace h #"\s+" " "))))
       (when (seq constraints)
         (str "\n- 親票から引き継ぐ制約:\n" (str/join "\n" (map #(str "  - " %) constraints))))))

(defn follow-up-parent-note [id lane assignee hold deps]
  (str "残課題 [[Tickets/" id "|" id "]] を起票: " lane "・担当 " assignee
       (when (seq deps) (str "・" (str/join ", " deps) " の完了待ち"))
       (when hold (str "・保留の理由: " (str/trim (str/replace hold #"\s+" " "))))))

(defn verify-follow-up
  "F10: read both files back; nil when they agree, else what is wrong."
  [vault id lane assignee rev]
  (let [fm (follow-up-frontmatter (ticket-path vault id))
        cards (filterv #(= id (:id %)) (board-cards (read-text (board-path vault))))
        card (first cards)]
    (cond
      (nil? fm) "ticket file is not readable"
      (not= 1 (count cards)) (str (count cards) " cards on the board")
      (not= [lane assignee rev] [(:lane card) (:assignee card) (:rev card)]) "card differs from what was written"
      (not= [(lanes lane) assignee rev] (map #(fm-get fm %) ["status" "assignee" "board_rev"])) "ticket differs from what was written")))

(defn note-follow-up-on-parent! [opts vault parent-id id note]
  (let [path (ticket-path vault parent-id)]
    (follow-up-ticket-lock opts path
      (fn []
        (when-not (str/includes? (read-text path) (str "残課題 [[Tickets/" id "|"))
          (write-text! path (apply-ticket-update (ticket-data vault parent-id)
                                                 {:append-note note :note-source (or (:source opts) "task-board")})))))))

(defn existing-follow-up!
  "F5/F6: the ticket already created for this key. A card lost before the first run is put back at the same rev."
  [opts vault bpath board parent-id {:keys [id fm hold?]}]
  (let [value #(present (fm-get fm %))
        card (card-for board id)
        lane (or (:lane card) (status->lane (value "status")) (value "status"))
        assignee (or (value "assignee") "boxp")
        restore? (and (nil? card) (#{"Ready" "Backlog"} lane) (value "board_rev") (nil? (value "run_epoch")))]
    (when-not (:dry-run opts)
      (when restore?
        (write-text! bpath (insert-card board id {:id id :title (:title (ticket-data vault id)) :lane lane :priority (value "priority")
                                                  :assignee assignee :repo (value "repo") :rev (value "board_rev") :keep-rev true})))
      (note-follow-up-on-parent! opts vault parent-id id (follow-up-parent-note id lane assignee (when hold? "票に記載") nil)))
    {:action "create" :id id :existing true :card-restored (boolean restore?) :parent parent-id :lane lane :assignee assignee
     :rev (value "board_rev") :dry-run (boolean (:dry-run opts))}))

(defn cmd-create-follow-up [opts]
  (let [vault (vault-path opts)
        title (or (present (:title opts)) (die "create requires --title"))
        own (run-ticket vault)
        parent-id (or (present (:parent opts)) own (die "--follow-up requires --parent BOXP-N outside a Task Board run"))
        hold? (contains? opts :hold)
        deps (vec (distinct (remove str/blank? (map str/trim (str/split (or (:wait-for opts) "") #",")))))
        key (str/replace (str/trim (or (present (:follow-up-key opts)) title)) #"\s+" " ")
        bpath (board-path vault)
        result (atom nil)]
    (when-not (re-matches #"BOXP-\d+" parent-id) (die "--parent takes BOXP-N"))
    (when (and own (not= own parent-id)) (refuse! (str "the parent of a follow-up in this run is " own)))
    (when-not (present (:summary opts)) (die "--follow-up requires --summary: the assignee starts from it"))
    (when (and hold? (not (present (:hold opts)))) (die "--hold requires a reason"))
    (when (some #{"--s1-trial"} (:positionals opts)) (die "--follow-up cannot be combined with --s1-trial"))
    (when (contains? opts :s1-trial) (die "--follow-up cannot be combined with --s1-trial"))
    (when (and (:lane opts) (not= (:lane opts) (if hold? "Backlog" "Ready")))
      (die "--follow-up decides the lane: Ready, or Backlog with --hold"))
    (when (and hold? (not (contains? #{nil "boxp"} (present (:assignee opts))))) (die "--hold leaves the ticket with boxp; drop --assignee"))
    (when (and hold? (seq deps)) (die "--hold and --wait-for cannot be combined"))
    (when (and (contains? opts :wait-for) (empty? deps)) (die "--wait-for takes BOXP-N[,BOXP-M]"))
    (when (> (count deps) 5) (die "--wait-for takes at most 5 tickets"))
    (doseq [d deps]
      (when-not (and (re-matches #"BOXP-\d+" d) (fs/exists? (ticket-path vault d))) (die (str "--wait-for: no such ticket " d))))
    (with-board-lock bpath
      (fn []
        (let [parent (ticket-data vault parent-id)
              board (read-text bpath)
              siblings (follow-ups-of vault parent-id)]
          (if-let [found (first (filter #(= key (:key %)) siblings))]
            (reset! result (existing-follow-up! opts vault bpath board parent-id found))
            (let [lane (if hold? "Backlog" "Ready")
                  assignee (if hold? "boxp" (or (present (:assignee opts)) (present (:assignee parent))))
                  _ (when-not (or hold? (and assignee (re-matches follow-up-assignee-re assignee)))
                      (refuse! (str "a follow-up needs an agent that starts it, not " (pr-str assignee)
                                    "; give --assignee, or --hold \"REASON\" when only the Owner can start it")))
                  _ (when (and (not hold?) (>= (follow-up-depth vault parent-id) follow-up-max-depth))
                      (refuse! (str parent-id " is already " follow-up-max-depth " follow-ups deep; use --hold \"REASON\" to ask the Owner")))
                  started (remove :hold? siblings)
                  _ (when (and (not hold?) (>= (count (remove #(= "done" (fm-get (:fm %) "status")) started)) follow-up-max-unfinished))
                      (refuse! (str parent-id " already has " follow-up-max-unfinished " unfinished follow-ups; create it after one of them is done, or use --hold \"REASON\" to ask the Owner")))
                  _ (when (and (not hold?) (>= (count started) follow-up-max-total))
                      (refuse! (str parent-id " already started " follow-up-max-total " follow-ups in total; use --hold \"REASON\" to ask the Owner")))
                  opts (check-claude-effort opts assignee)
                  id (next-ticket-id vault board)
                  rev (new-rev)
                  priority (or (present (:priority opts)) (present (:priority parent)) "medium")
                  note (follow-up-parent-note id lane assignee (:hold opts) deps)
                  content (create-ticket-content (assoc opts :id id :title title :lane lane :assignee assignee :priority priority
                                                        :context (follow-up-context opts parent (inherited-constraints parent) deps)))
                  {:keys [frontmatter-lines body-lines]} (parse-frontmatter content)
                  extra (cond-> [["board_rev" rev] ["follow_up_of" parent-id] ["follow_up_key" key]]
                          hold? (conj ["follow_up_hold" "true"])
                          (System/getenv "CODEX_TASK_BOARD_RUN_ID") (conj ["follow_up_run" (System/getenv "CODEX_TASK_BOARD_RUN_ID")])
                          ;; F7: read by the runner before it picks the Ready card (Waiting spec 15).
                          (seq deps) (conj ["wait_request"
                                            (str "id=wr-" (random-uuid) ";for=" (str/join "," deps) ";assignee=" assignee
                                                 ";by=follow-up-of-" parent-id ";rev=" rev
                                                 ";at=" (.truncatedTo (java.time.Instant/now) java.time.temporal.ChronoUnit/SECONDS))]))
                  ticket (render-ticket (reduce (fn [fm [k v]] (fm-set fm k v)) frontmatter-lines extra) body-lines)]
              (when-not (:dry-run opts)
                (write-text! (ticket-path vault id) ticket)
                (write-text! bpath (insert-card board id {:id id :title title :lane lane :priority priority :assignee assignee
                                                          :repo (:repo opts) :rev rev :keep-rev true}))
                (note-follow-up-on-parent! opts vault parent-id id note))
              (let [problem (when-not (:dry-run opts) (verify-follow-up vault id lane assignee rev))]
                (reset! result (cond-> {:action "create" :id id :existing false :parent parent-id :lane lane :assignee assignee :rev rev
                                        :ticket-path (str (ticket-path vault id)) :dry-run (boolean (:dry-run opts))}
                                 (not (:dry-run opts)) (assoc :verified (nil? problem))
                                 problem (assoc :problem problem)))))))))
    (print-result opts @result)
    (when (= false (:verified @result)) (System/exit 5))))

(defn cmd-create-ticket [opts]
  (let [vault (vault-path opts)
        title (or (:title opts) (die "create requires --title"))
        opts (check-claude-effort opts (:assignee opts))
        lane (require-lane (or (:lane opts) "Backlog"))
        _ (refuse-idle-create! opts vault lane)
        s1? (contains? opts :s1-trial)
        reason (when s1? (s1-clean (:s1-trial opts)))
        _ (when (and s1? (str/blank? reason)) (die "--s1-trial requires a non-blank reason"))
        bpath (board-path vault)
        result-atom (atom nil)
        origin-note (atom nil)]
    (with-board-lock bpath
      (fn []
        (with-s1-ledger-lock opts vault s1?
          (fn [ledger-ok?]
            (let [board (read-text bpath)
                  id (next-ticket-id vault board)
                  path (ticket-path vault id)
                  done-date (when (= lane "Done") (now-date))
                  rev (new-rev)
                  requested (or (:assignee opts) "boxp")
                  lpath (s1-ledger-path vault)
                  ledger (when (and s1? ledger-ok? (fs/exists? lpath))
                           ;; 仕様2章: 読めない台帳（権限なしなど）は「無い」と同じ扱い（kept:ledger-unavailable）。
                           (try (slurp (str lpath))
                                (catch Exception e
                                  (binding [*out* *err*] (println "S1: ledger read failed, keeping assignee:" (.getMessage e)))
                                  nil)))
                  decision0 (when s1? (s1-decision {:assignee requested :lane lane :slots (some-> ledger s1-slots)}))
                  ;; 仕様3章: 台帳を票・盤より先に書く。書けなければ割り当てない（空き枠のまま Sonnet 票を残さない）。
                  ledger-written? (and (= "assigned" (:s1 decision0)) (not (:dry-run opts))
                                       (try
                                         (let [lines (vec (str/split-lines ledger))
                                               row (str "| " (:slot decision0) " | [[Tickets/" id "]] | claude-sonnet | " (now-date) " 起票 | " reason " | 進行中 |")]
                                           (write-text! lpath (str (str/join "\n" (assoc lines (:line-index decision0) row))
                                                                   (when (str/ends-with? ledger "\n") "\n")))
                                           true)
                                         (catch Exception e
                                           (binding [*out* *err*] (println "S1: ledger write failed, keeping assignee:" (.getMessage e)))
                                           false)))
                  decision (if (and (= "assigned" (:s1 decision0)) (not (:dry-run opts)) (not ledger-written?))
                             {:s1 "kept:ledger-unwritable" :assignee requested}
                             decision0)
                  assigned? (= "assigned" (:s1 decision))
                  marker (when assigned? (s1-marker decision))
                  assignee (if assigned? (:assignee decision) (:assignee opts))
                  opts* (cond-> (assoc opts :assignee assignee)
                          assigned? (assoc :summary (str marker (when (present (:summary opts)) (str "\n\n" (:summary opts))))
                                           :notes (str (or (:notes opts) "作業ログや判断メモを書く。") "\n- " (now-timestamp) " [" (or (:source opts) "hermes-agent") "]: "
                                                       marker "。評価は " s1-origin " の Opus、試行票の作業は Sonnet。適合の理由: " reason)))
                  ticket-content (create-ticket-content (assoc opts* :id id :title title :lane lane :closed-date done-date :rev rev))
                  card {:id id :title title :lane lane :priority (:priority opts) :assignee (or assignee "boxp") :repo (:repo opts) :done-date done-date :rev rev}
                  new-board (insert-card board id card)
                  result (cond-> {:action "create" :rev rev :id id :ticket-path (str path) :lane lane :dry-run (boolean (:dry-run opts))}
                           s1? (assoc :s1 (:s1 decision) :assignee (or assignee "boxp"))
                           assigned? (assoc :s1-slot (:slot decision)))]
              (when-not (:dry-run opts)
                (try
                  (write-text! path ticket-content)
                  (write-text! bpath new-board)
                  (catch Exception e
                    ;; 票か盤が書けなかったら、先に埋めた枠を元に戻し、この起票で作った票も消してから失敗させる
                    ;; （盤に載らない Sonnet 票が残ると枠の外で試行が走るため）。
                    (when ledger-written?
                      (write-text! lpath ledger)
                      (fs/delete-if-exists path))
                    (throw e)))
                ;; 仕様3章: 585 への追記は付随。台帳・票・盤は書けているので、失敗しても起票は成功として返す
                ;; （エラー終了すると呼び出し側の再試行で票と枠が重複する）。結果は :s1-origin-note に必ず出す:
                ;; 追記できたときだけ "appended"、それ以外（585 が無い・読めない・壊れている・書けない）はすべて "failed"（fail-closed）。
                (when assigned?
                  (reset! origin-note "failed")
                  (let [opath (ticket-path vault s1-origin)]
                    (if-not (fs/exists? opath)
                      (binding [*out* *err*] (println "S1: origin note failed (ticket created):" s1-origin "not found"))
                      (try
                        ;; die（System/exit）も例外に変えて捕まえる（壊れた 585 で起票全体を失敗させない）。
                        (with-redefs [die (fn [message] (throw (ex-info (str message) {})))]
                          (with-ticket-lock opts opath
                            (fn []
                              (write-text! opath (apply-ticket-update (ticket-data vault s1-origin)
                                                                      {:append-note (str marker " の枠を " id " に割り当てた（起票入口 create --s1-trial、担当 claude-sonnet）。適合の理由: " reason)
                                                                       :note-source (or (:source opts) "hermes-agent")}))))
                          (reset! origin-note "appended"))
                        (catch Throwable e
                          (binding [*out* *err*] (println "S1: origin note failed (ticket created):" (.getMessage e)))
                          (reset! origin-note "failed")))))))
              (reset! result-atom (cond-> result @origin-note (assoc :s1-origin-note @origin-note))))))))
    (print-result opts @result-atom)))

(defn cmd-create [opts]
  (if (:follow-up opts)
    (cmd-create-follow-up opts)
    (do (when-let [flag (first (filter opts [:parent :follow-up-key :wait-for :hold]))]
          (die (str "--" (name flag) " needs --follow-up")))
        (cmd-create-ticket opts))))

(defn cmd-update [opts id]
  (let [vault (vault-path opts)
        path (ticket-path vault id)
        bpath (board-path vault)
        result-atom (atom nil)]
    (with-board-lock bpath
      (fn []
        (with-ticket-lock opts path
          (fn []
            (let [ticket (ticket-data vault id)
                  opts (check-claude-effort opts (or (:assignee opts) (:assignee ticket)))
                  effort-note (claude-effort-change-note opts ticket)
                  _ (when (and (:plan opts) (not (:force-plan opts)) (= "v1" (fm-get (:frontmatter-lines ticket) "todo_contract")))
                      (load-file (str (fs/path (fs/parent (fs/canonicalize *file*)) "task_board_todos.bb")))
                      (let [parse (resolve 'task-board-todos/parse-items) hash-item (resolve 'task-board-todos/item-hash)
                            old (mapv (juxt :id hash-item) (parse (slurp (str path))))
                            new (into {} (map (juxt :id hash-item) (parse (str "## Plan\n" (:plan opts)))))]
                        (when (some (fn [[id hash]] (not= hash (get new id))) old)
                          (die "update --plan changes existing TD items; use --force-plan to override"))))
                  board (read-text bpath)
                  old-card (card-for board id)
                  lane (or (some-> (:lane opts) require-lane) (:lane old-card) (status->lane (:status ticket)) "Backlog")
                  ;; BOXP-883: an edit without --lane keeps a Waiting card in Waiting.
                  status (or (card-lanes lane) (lanes (require-lane lane)))
                  title (or (:title opts) (:title ticket))
                  done-date (or (present (:done-date old-card))
                                (present (fm-get (:frontmatter-lines ticket) "closed"))
                                (when (= lane "Done") (now-date)))
                  ;; A new revision marks a new assignment (lane or assignee);
                  ;; the runner treats it as superseding an in-flight run. Text
                  ;; edits and notes keep the current one.
                  reassigned? (or (not= lane (:lane old-card))
                                  (not= status (:status ticket))
                                  ;; BOXP-960 A'-2: an explicit --assignee is a new assignment
                                  ;; also when only the card names someone else (the update
                                  ;; below no longer copies it without a new revision).
                                  (and (:assignee opts) (or (not= (:assignee opts) (:assignee ticket))
                                                            (and old-card (not= (:assignee opts) (:assignee old-card))))))
                  _ (refuse-own-handoff! id (:assignee opts) reassigned?)
                  ;; BOXP-950 (codex review of arch#16048): a new revision is how the
                  ;; runner tells the Owner's assignment. When the card and the ticket
                  ;; name different assignees (a hand edit of one side, or a runner
                  ;; write stopped halfway) an update without --assignee would copy
                  ;; the ticket's one onto both sides as the Owner's choice, so it is
                  ;; refused: the Owner names the assignee (fail-closed).
                  _ (when (and reassigned? (not (:assignee opts)) old-card
                               (present (:assignee old-card)) (present (:assignee ticket))
                               (not= (:assignee old-card) (:assignee ticket)))
                      (die (str "refused: the card (" (:assignee old-card) ") and the ticket (" (:assignee ticket)
                                ") of " id " name different assignees; give --assignee to say who gets it")))
                  rev (if reassigned? (new-rev) (or (:rev ticket) (:rev old-card)))
                  ;; BOXP-918 / BOXP-950 (BOXP-960 A'-2): an update without a new
                  ;; revision never copies the assignee or a revision between the
                  ;; ticket and the card, whoever calls it (a hand-edited assignee
                  ;; would look like the Owner's once it sits on both sides with a
                  ;; newer revision; codex review of arch#16000 / arch#16048). Only
                  ;; a new revision (lane or assignee change) writes both sides.
                  keep? (not reassigned?)
                  updates {:rev (when-not keep? rev) :append-note (not-empty (str/join "\n" (keep present [(:note opts) effort-note]))) :note-source (or (:source opts) "hermes-agent")
                           :claude-effort (when effort-note (:claude-effort opts))
                           :title (:title opts)
                           :summary (:summary opts)
                           :acceptance (:acceptance opts)
                           :context (:context opts)
                           :plan (:plan opts)
                           :notes (:notes opts)
                           :status status
                           :priority (:priority opts)
                           :assignee (:assignee opts)
                           :repo (:repo opts)
                           :closed (if (= lane "Done") done-date "")}
                  new-ticket (apply-ticket-update ticket updates)
                  card {:id id
                        :title title
                        :lane lane
                        :priority (or (:priority opts) (:priority ticket) (:priority old-card))
                        :assignee (if keep? (:assignee old-card) (or (:assignee opts) (:assignee ticket) (:assignee old-card)))
                        :repo (or (:repo opts) (:repo old-card) (:repo ticket))
                        :done-date done-date :rev (if keep? (:rev old-card) rev)
                        :wait (:wait old-card)}
                  new-board (insert-card board id card)
                  result {:action "update" :rev rev :id id :lane lane :status status :dry-run (boolean (:dry-run opts))}]
              (when-not (:dry-run opts)
                (write-text! path new-ticket)
                (write-text! bpath new-board))
              (reset! result-atom result))))))
    (print-result opts @result-atom)))

(defn cmd-append-note [opts id]
  (let [vault (vault-path opts)
        note (or (:note opts) (die "append-note requires --note or --note-file"))
        path (ticket-path vault id)
        result {:action "append-note" :id id :source (or (:source opts) "hermes-agent") :dry-run (boolean (:dry-run opts))}]
    (if (:dry-run opts)
      (print-result opts result)
      (do
        (with-ticket-lock opts path
          (fn []
            (let [ticket (ticket-data vault id)
                  new-ticket (apply-ticket-update ticket {:append-note note :note-source (:source opts)})]
              (write-text! path new-ticket))))
        (print-result opts result)))))

;; BOXP-996 (vault Projects/task-board-waiting-lane/spec.md 15): a Hermes
;; conversation registers a wait without a relay ticket. The helper only writes
;; a one-shot request into the ticket's frontmatter (`wait_request`), keeping
;; the board, the revision, the lane and the assignee. The runner reads it on
;; its next tick and applies it with its own wait-reserve (ticket guard, recheck
;; lock, write-ahead), then writes `wait_request_result` for the same id.
(def wait-request-value #"[A-Za-z0-9@._:+,-]+")

(defn kv-field [s]
  (into {} (for [kv (str/split (or s "") #";") :when (str/includes? kv "=")]
             (let [[k v] (str/split kv #"=" 2)] [k v]))))

(defn wait-request-view
  "The request and its state: pending until the runner writes a result for the
  same id; nil without a request."
  [fm-lines]
  (let [req (kv-field (fm-get fm-lines "wait_request"))
        res (kv-field (fm-get fm-lines "wait_request_result"))]
    (when-let [id (present (get req "id"))]
      (cond-> {:id id :until (get req "until") :for (get req "for") :deadline (get req "deadline")
               :assignee (get req "assignee") :by (get req "by") :reply (get req "reply")
               :rev (get req "rev") :at (get req "at")}
        (not= id (get res "id")) (assoc :state "pending")
        (= id (get res "id")) (assoc :state (get res "state") :wait (get res "wait")
                                     :reason (get res "reason") :result-at (get res "at"))))))

(defn parse-instant [s label]
  (try (str (java.time.Instant/from (.parse java.time.format.DateTimeFormatter/ISO_OFFSET_DATE_TIME s)))
       (catch Exception _ (die (str label " must be an ISO-8601 instant with an offset, e.g. 2026-12-05T00:00:00Z or 2026-12-05T09:00:00+09:00")))))

(defn cmd-request-wait [opts id]
  (let [vault (vault-path opts)
        path (ticket-path vault id)
        bpath (board-path vault)
        assignee (or (present (:assignee opts)) (die "request-wait requires --assignee (the agent that resumes)"))
        by (or (present (:by opts)) (die "request-wait requires --by"))
        until (some-> (present (:until opts)) (parse-instant "--until"))
        deadline (some-> (present (:deadline opts)) (parse-instant "--deadline"))
        deps (when-let [f (present (:for opts))] (vec (map str/trim (str/split f #","))))
        reply (present (:reply-id opts))
        result-atom (atom nil)]
    (when-not (or until deps) (die "request-wait requires --until and/or --for"))
    (when (and deadline (not deps)) (die "--deadline needs --for (a deadline only applies to dependencies)"))
    (when (some #(not (re-matches #"BOXP-\d+" %)) deps) (die "--for takes BOXP-N[,BOXP-M]"))
    (when (> (count deps) 5) (die "--for takes at most 5 tickets"))
    (when (some #{id} deps) (die "a ticket cannot wait for itself"))
    (when (not= (count deps) (count (distinct deps))) (die "--for lists a ticket twice"))
    (doseq [[label v] [["--assignee" assignee] ["--by" by] ["--reply-id" reply]]]
      (when (and v (not (re-matches wait-request-value v)))
        (die (str label " may only contain letters, digits and @._:+,- (no spaces)"))))
    (refuse-own-handoff! id assignee true)
    (with-board-lock bpath
      (fn []
        (with-ticket-lock opts path
          (fn []
            (let [ticket (ticket-data vault id)
                  card (card-for (read-text bpath) id)
                  pending (wait-request-view (:frontmatter-lines ticket))]
              (when-not card (die (str id " has no card on the board")))
              ;; spec 15: the card and the ticket at the same revision. A Ready card
              ;; usually has no rev:: on either side (update --lane Ready drops it),
              ;; which is the same revision too; the runner re-checks lane and status.
              (when-not (and (= (:rev ticket) (:rev card))
                             (= (:status ticket) (:status card)))
                (die (str id ": the card and the ticket are not at the same revision yet (pending sync); retry after the next sync")))
              (when-not (or (= "Ready" (:lane card))
                            (and (= "Blocked" (:lane card)) (= "boxp" (:assignee card)) (= "boxp" (:assignee ticket))))
                (die (str id " is in " (:lane card) " (assignee " (:assignee card) "): a wait request needs a Ready card, or a Blocked card of boxp"
                          (when (= "Waiting" (:lane card)) "; to change the conditions of a Waiting card, cancel the wait first"))))
              (when (= "pending" (:state pending))
                (die (str id " already has a pending wait request " (:id pending) "; read its result with show --json before requesting again")))
              (let [rid (str "wr-" (random-uuid))
                    at (str (.truncatedTo (java.time.Instant/now) java.time.temporal.ChronoUnit/SECONDS))
                    value (str/join ";" (for [[k v] [["id" rid] ["until" until] ["for" (some->> deps (str/join ","))]
                                                     ["deadline" deadline] ["assignee" assignee] ["by" by]
                                                     ["reply" reply] ["rev" (:rev card)]
                                                     ;; spec 15: the run epoch the request was made in;
                                                     ;; a run started since then makes the runner refuse it.
                                                     ["epoch" (present (fm-get (:frontmatter-lines ticket) "run_epoch"))] ["at" at]]
                                              :when v]
                                          (str k "=" v)))
                    note (str "待機登録依頼: id=" rid
                              (when until (str "; 時刻=" until))
                              (when deps (str "; 依存票=" (str/join "," deps)))
                              (when deadline (str "; 期限=" deadline))
                              "; 再開担当=" assignee "; 依頼者=" by (when reply (str "; reply_id=" reply))
                              "; runner が次の tick で正規の wait-reserve として適用する（結果は wait_request_result）")
                    new-ticket (render-ticket (fm-set (:frontmatter-lines ticket) "wait_request" value)
                                              (append-note-lines (:body-lines ticket) (or (:source opts) by) note))]
                (when-not (:dry-run opts)
                  (write-text-atomic! path new-ticket))
                ;; spec 15: the request is unconfirmed until the runner writes its result
                ;; (another replica may start the run before the request reaches it).
                (reset! result-atom {:action "request-wait" :id id :request-id rid :request value
                                     :rev (:rev card) :dry-run (boolean (:dry-run opts)) :state "pending"
                                     :message (str "依頼を書きました（未確定）。runner が適用するまで待機は登録されていません。"
                                                   "show " id " --json の wait-request.state が applied になってから登録済みと伝え、refused なら reason を伝えてください。")})))))))
    (print-result opts @result-atom)))

(defn cmd-request-codex [opts id]
  (let [vault (vault-path opts)
        lane (require-lane (or (:lane opts) (die "request-codex requires --lane")))
        note (or (:note opts) (die "request-codex requires --note or --note-file"))
        path (ticket-path vault id)
        bpath (board-path vault)
        result-atom (atom nil)]
    (when-not (contains? codex-request-lanes lane)
      (die "request-codex lane must be one of Backlog, Ready, or Blocked"))
    (with-board-lock bpath
      (fn []
        (with-ticket-lock opts path
          (fn []
            (let [ticket (ticket-data vault id)
                  board (read-text bpath)
                  old-card (card-for board id)
                  _ (refuse-own-handoff! id "codex" true)
                  status (lanes lane)
                  rev (new-rev)
                  new-ticket (apply-ticket-update ticket {:rev rev :status status
                                                          :assignee "codex"
                                                          :closed ""
                                                          :append-note note
                                                          :note-source (or (:source opts) "codex request")})
                  card {:id id
                        :title (:title ticket)
                        :lane lane
                        :priority (or (:priority ticket) (:priority old-card) "medium")
                        :assignee "codex"
                        :repo (or (:repo ticket) (:repo old-card)) :rev rev}
                  new-board (insert-card board id card)
                  result {:action "request-codex" :rev rev :id id :lane lane :status status :assignee "codex" :dry-run (boolean (:dry-run opts))}]
              (when-not (:dry-run opts)
                (write-text! path new-ticket)
                (write-text! bpath new-board))
              (reset! result-atom result))))))
    (print-result opts @result-atom)))

(defn cmd-delete [opts id]
  (when-not (or (:dry-run opts) (:confirm opts))
    (die "delete requires --dry-run or --confirm"))
  (when (and (:dry-run opts) (:confirm opts))
    (die "delete cannot combine --dry-run and --confirm"))
  (let [vault (vault-path opts)
        path (ticket-path vault id)
        bpath (board-path vault)
        result-atom (atom nil)]
    (with-board-lock bpath
      (fn []
        (with-ticket-lock opts path
          (fn []
            (let [board (read-text bpath)
                  card (card-for board id)
                  new-board (str (str/join "\n" (remove-card (vec (str/split-lines board)) id)) "\n")
                  result {:action "delete" :id id :ticket-path (str path) :card card :dry-run (boolean (:dry-run opts))}]
              (when (and (:confirm opts) (not (:dry-run opts)))
                (fs/delete-if-exists path)
                (write-text! bpath new-board))
              (reset! result-atom result))))))
    (print-result opts @result-atom)))

(defn frontmatter-projection [ticket]
  (into {} (keep (fn [k]
                   (when-let [value (present (fm-get (:frontmatter-lines ticket) k))]
                     [k value]))
                 ["autonomy_version" "execution_intent" "control_revision"])))

(def restrictive-intents #{"pause" "cancel" "wait-human"})

;; The previewed request must be one the control store accepts as-is: the op
;; name, the exact key set, and the single role allowed to send it. An owner
;; changes intent with :update-control; the runner identity can only tighten it
;; with :restrict-intent, bound to its writer generation.
(defn control-intent-request [opts]
  (let [intent (:intent opts)
        actor (or (:actor opts) "owner")
        generation (:writer-generation opts)]
    (when-not (contains? (conj restrictive-intents "run") intent)
      (die "control-intent requires --intent run, pause, cancel, or wait-human"))
    (case actor
      "owner" (do (when generation
                    (die "--writer-generation only applies to --actor runner"))
                  {:op :update-control :intent intent})
      "runner" (do (when-not (contains? restrictive-intents intent)
                     (die "--actor runner can only request --intent pause, cancel, or wait-human"))
                   (when-not (and generation (re-matches #"[1-9][0-9]{0,8}" generation))
                     (die "--actor runner requires --writer-generation <positive integer>"))
                   {:op :restrict-intent :intent intent
                    :writer-generation (parse-long generation)})
      (die "control-intent requires --actor owner or runner"))))

;; Dry-run only. The control original lives behind an authenticated API that is
;; not deployed yet; this helper never edits a file to express intent, because
;; a file edit is not an authorization. Decision answers and retry changes have
;; no control store operation yet, so there is nothing to preview for them.
(defn cmd-control-intent [opts id]
  (when-not (:dry-run opts)
    (die "control-intent only supports --dry-run: the authenticated control API is not deployed, and editing vault files never grants authorization"))
  (let [revision (:expected-revision opts)
        _ (when-not (and revision (re-matches #"[1-9][0-9]{0,8}" revision))
            (die "control-intent requires --expected-revision <positive integer>"))
        request (control-intent-request opts)
        vault (vault-path opts)
        ticket (ticket-data vault id)
        card (card-for (read-text (board-path vault)) id)]
    (print-result opts {:action "control-intent"
                        :id id
                        :dry-run true
                        :request (assoc request :ticket id :expected-revision (parse-long revision))
                        :requires-actor (or (:actor opts) "owner")
                        :lane (:lane card)
                        :projection (frontmatter-projection ticket)
                        :writes []})))

(defn repair-sha [s]
  (apply str (map #(format "%02x" (bit-and 0xff %))
                  (.digest (MessageDigest/getInstance "SHA-256") (.getBytes s "UTF-8")))))

(defn repair-require [condition message]
  (when-not condition (die (str "reconcile-done: " message))))

(defn repair-owned-path! [path]
  ;; Never follow a symlink into another vault/source or write a root-owned path.
  (let [path (fs/path path)
        uid (Long/parseLong (str/trim (:out (shell/sh "id" "-u"))))]
    (repair-require (and (fs/exists? path)
                         (= (str (fs/absolutize path)) (str (fs/canonicalize path)))
                         (= uid (java.nio.file.Files/getAttribute path "unix:uid"
                                   (make-array java.nio.file.LinkOption 0))))
                    (str "unsafe path or UID: " path))))

(defn repair-source [root id]
  (repair-owned-path! (fs/path root "locks"))
  (repair-require (not (or (fs/exists? (fs/path root "locks" (str id ".edn")))
                           (fs/sym-link? (fs/path root "locks" (str id ".edn")))))
                  "active or unresolved source claim")
  (let [runs (sort (map str (fs/list-dir (fs/path root "runs" id))))
        run (last runs)
        _ (repair-require (some? run) "missing source run")
        _ (doseq [path [(fs/path root "runs") (fs/path root "runs" id) (fs/path run)
                         (fs/path run "summary.edn")]] (repair-owned-path! path))
        raw (read-text (fs/path run "summary.edn"))
        summary (try
                  (with-open [reader (PushbackReader. (StringReader. raw))]
                    (let [value (edn/read {:eof ::end} reader)]
                      (when (= ::end (edn/read {:eof ::end} reader)) value)))
                  (catch Exception _ nil))]
    (repair-require (and (= id (:ticket summary))
                         (re-matches #"[0-9]{8}T[0-9]{6}Z-[a-f0-9-]{36}" (str (fs/file-name run)))
                         (= (str (fs/file-name run)) (:run-id summary))
                         (= :succeeded (:status summary)) (= "done" (:result summary))
                         (try (java.time.Instant/parse (:finished-at summary))
                              (catch Exception _ false)))
                    "latest source run is not proven succeeded/done")
    {:run-id (:run-id summary) :sha256 (repair-sha raw)}))

(defn repair-board [board ticket]
  (repair-require (not (str/includes? board "\r")) "CRLF board is unsupported")
  (let [id (:id ticket)
        ;; Preserve every byte outside the exact stale line, including terminal blanks.
        lines (str/split board #"\n" -1)
        _ (doseq [lane ["In Progress" "Done"]]
            (repair-require (= 1 (count (filter (fn [line] (= line (str "## " lane))) lines)))
                            "missing or duplicate lane heading"))
        candidates (loop [xs lines idx 0 lane nil cards []]
                     (if (empty? xs) cards
                       (let [line (first xs)
                             heading (second (re-find #"^##\s+(.+?)\s*$" line))
                             lane (if heading (when (contains? readable-lanes heading) heading) lane)
                             related? (str/includes? line (str "[[Tickets/" id))
                             card (when (and lane related?) (parse-card lane line))]
                         (when (and lane related?)
                           (repair-require (and card (= id (:id card))
                                                (= line (card-line (assoc card :repo (:repo card)))))
                                           "ambiguous, malformed or annotated target card"))
                         (recur (rest xs) (inc idx) lane
                                (cond-> cards card (conj (assoc card :index idx)))))))
        matches-ticket? (fn [card]
                          (and (= (:title ticket) (:title card))
                               (= (:rev ticket) (:rev card))
                               (= (:priority ticket) (:priority card))
                               (= (repo-values (:repo ticket)) (:repo card))))
        done (filter #(and (= "Done" (:lane %)) (= "done" (:status %))
                           (:done %) (= "boxp" (:assignee %))
                           (= (fm-get (:frontmatter-lines ticket) "closed") (:done-date %))
                           (matches-ticket? %)) candidates)
        stale (filter #(and (= "In Progress" (:lane %)) (= "in-progress" (:status %))
                            (not (:done %)) (nil? (:done-date %))
                            (= "claude-opus" (:assignee %)) (matches-ticket? %)) candidates)]
    (repair-require (and (= 1 (count done)) (<= (count stale) 1)
                         (= (count candidates) (+ 1 (count stale))))
                    "expected one canonical Done card and at most one matching stale card")
    (doseq [card stale]
      (let [next-line (get lines (inc (:index card)) "")]
        (repair-require (or (str/blank? next-line) (card-line? next-line)
                            (str/starts-with? next-line "## ")) "stale card has attached content")))
    {:candidates candidates :kept (first done) :removed (vec stale)
     :after (str/join "\n" (keep-indexed
                               (fn [idx line] (when-not (= idx (:index (first stale))) line)) lines))}))

(defn repair-audit! [vault record]
  (let [path (fs/path vault ".task-board-repair-audit.edn")]
    (when (fs/exists? path) (repair-owned-path! path))
    (spit (str path) (str (pr-str (assoc record :at (str (java.time.Instant/now)))) "\n") :append true)
    (with-open [raf (RandomAccessFile. (str path) "rw")] (.force (.getChannel raf) true))))

(defn repair-exchange! [a b]
  ;; renameat2(RENAME_EXCHANGE): both names keep a file, so the content this
  ;; replacement displaced is preserved and can be compared afterwards.
  (let [{:keys [exit err]} (shell/sh "mv" "--exchange" "--no-target-directory" "--" (str a) (str b))]
    (repair-require (zero? exit) (str "atomic exchange failed: " (str/trim (str err))))))

(defn repair-exchange-supported?
  ;; Probe across the two directories the real exchange uses (retained dir and
  ;; Board dir), so a cross-mount layout is refused before anything is written.
  [dir-a dir-b]
  (let [a (fs/path dir-a (str ".reconcile-433-probe-" (random-uuid) ".a"))
        b (fs/path dir-b (str ".reconcile-433-probe-" (random-uuid) ".b"))]
    (try
      (spit (str a) "a") (spit (str b) "b")
      (and (zero? (:exit (shell/sh "mv" "--exchange" "--no-target-directory" "--" (str a) (str b))))
           (= "b" (slurp (str a))) (= "a" (slurp (str b))))
      (catch Exception _ false)
      (finally (fs/delete-if-exists a) (fs/delete-if-exists b)))))

(defn repair-settle-ms []
  (try (Long/parseLong (or (System/getenv "CODEX_TASK_BOARD_RECONCILE_SETTLE_MS") "1000"))
       (catch Exception _ 1000)))

(defn repair-holder-wait-ms []
  (try (Long/parseLong (or (System/getenv "CODEX_TASK_BOARD_RECONCILE_HOLDER_WAIT_MS") "30000"))
       (catch Exception _ 30000)))

(defn repair-file-key [p]
  (try (.fileKey (java.nio.file.Files/readAttributes (fs/path p) java.nio.file.attribute.BasicFileAttributes
                   (make-array java.nio.file.LinkOption 0)))
       (catch Exception _ nil)))

(defn repair-proc-uid [proc]
  (try (java.nio.file.Files/getAttribute (fs/path proc) "unix:uid"
                                         (make-array java.nio.file.LinkOption 0))
       (catch Exception _ nil)))

(defn repair-proc-label [proc]
  (str (fs/file-name proc) "("
       (or (try (str/trim (first (java.nio.file.Files/readAllLines (fs/path proc "comm"))))
                (catch Exception _ nil)) "?")
       ")"))

(defn repair-scan-holders
  "Scan /proc for the inode at `p`. Returns {:holders [...] :uninspected [...]}
  as pid(comm) labels. Processes of this UID and of root (UID 0, which can
  write any inode regardless of its mode) are always considered; processes of
  another non-root UID only when the inode is group/other writable, since an
  owner-only-writable inode cannot be written by another non-root UID. A
  process whose fd table the kernel refuses to show to
  this same user (different saved ids/capabilities, non-dumpable, LSM) is
  reported as uninspected; the caller treats it as a possible holder unless
  the kernel write lease proves no writer remains. Vanished PIDs are ignored."
  [p]
  (let [k (repair-file-key p)
        uid (Long/parseLong (str/trim (:out (shell/sh "id" "-u"))))
        mode (try (java.nio.file.Files/getAttribute (fs/path p) "unix:mode"
                                                    (make-array java.nio.file.LinkOption 0))
                  (catch Exception _ nil))
        foreign-writable? (or (nil? mode) (not (zero? (bit-and mode 2r000010010))))]
    (repair-require k (str "cannot identify displaced board inode " p))
    (reduce (fn [acc proc]
              (let [owner (repair-proc-uid proc)]
                (if-not (or foreign-writable? (nil? owner) (= uid owner) (zero? owner))
                  acc
                  (let [fds (try (vec (fs/list-dir (fs/path proc "fd")))
                                 (catch java.nio.file.NoSuchFileException _ [])
                                 (catch Exception _ (when (fs/exists? proc) ::unknown)))]
                    (cond
                      (= ::unknown fds) (update acc :uninspected conj (repair-proc-label proc))
                      (some #(= k (repair-file-key %)) fds) (update acc :holders conj (repair-proc-label proc))
                      :else acc)))))
            {:holders [] :uninspected []}
            (filter #(re-matches #"\d+" (str (fs/file-name %))) (fs/list-dir "/proc")))))

(def repair-lease-probe
  ;; F_SETLEASE is not reachable from the JVM. A read lease is granted only
  ;; while no process on this host -- any UID, dumpable or not -- has the inode
  ;; open for writing (or mapped writable), so it proves that no writer can
  ;; still write into the displaced inode. Exit 0 free, 3 open for write,
  ;; 4 unavailable (no python3, unsupported filesystem, leases disabled).
  "import errno, fcntl, os, sys
F_SETLEASE = getattr(fcntl, 'F_SETLEASE', 1024)
try:
    fd = os.open(sys.argv[1], os.O_RDONLY)
except OSError:
    sys.exit(4)
try:
    fcntl.fcntl(fd, F_SETLEASE, fcntl.F_RDLCK)
except OSError as e:
    sys.exit(3 if e.errno in (errno.EAGAIN, errno.EBUSY) else 4)
fcntl.fcntl(fd, F_SETLEASE, fcntl.F_UNLCK)
")

(defn repair-write-lease
  "Kernel check whether any process still has the inode at `p` open for
  writing: :free, :busy or :unavailable."
  [p]
  (if (= "true" (System/getenv "CODEX_TASK_BOARD_TEST_RECONCILE_NO_LEASE"))
    :unavailable
    (let [r (try (shell/sh "python3" "-I" "-c" repair-lease-probe (str p))
                 (catch Exception _ {:exit 4}))]
      (case (:exit r) 0 :free 3 :busy :unavailable))))

(def repair-local-fs-types
  ;; Filesystems whose inodes are only reachable through this kernel. A pod on
  ;; another host cannot hold such an inode open (RWO block volumes attach to a
  ;; single node; pods sharing that node share this kernel, so the kernel lease
  ;; also covers their writers). Network/FUSE filesystems (nfs, cifs, ceph,
  ;; glusterfs, fuse.*, 9p, ...) are not listed: their remote openers are
  ;; invisible to both the lease and /proc. Unknown types fail closed.
  #{"ext2/ext3" "ext4" "xfs" "btrfs" "tmpfs" "overlayfs" "zfs" "f2fs" "ramfs"})

(defn repair-fs-type [p]
  (or (present (System/getenv "CODEX_TASK_BOARD_TEST_RECONCILE_FSTYPE"))
      (let [{:keys [exit out]} (try (shell/sh "stat" "-f" "-c" "%T" (str p))
                                    (catch Exception _ {:exit 1}))]
        (when (zero? exit) (str/trim out)))))

(defn repair-require-single-kernel-detection!
  "Without the shared writer lock the only protection against a writer that
  still holds the pre-exchange Board open is the post-exchange holder check.
  That check (kernel lease, /proc) only sees openers on this kernel, and /proc
  only within this PID namespace. Refuse unless every possible opener is
  provably visible: the Board lives on a local single-kernel filesystem and
  the kernel lease works on it (the lease sees other pods on the same node,
  /proc does not). Otherwise a writer in another pod/host could keep writing
  into the displaced inode after success is reported."
  [bpath]
  (let [fstype (repair-fs-type (fs/parent bpath))
        lease (repair-write-lease bpath)]
    (repair-require (contains? repair-local-fs-types fstype)
                    (str "board filesystem " (pr-str fstype)
                         " may be shared with other hosts and no shared writer lock is set; "
                         "a writer in another pod could hold the old board open undetected; refusing"))
    (repair-require (not= :unavailable lease)
                    (str "kernel write lease unavailable on board filesystem " fstype
                         " and no shared writer lock is set; writers in other pods on this node "
                         "would be invisible to the /proc scan; refusing"))))

(defn repair-wait-holders!
  "Wait until no process can still write into the displaced inode. After that
  no write can reach it any more (its old name now resolves to the new Board),
  so comparing its content afterwards is final for this host. The proof is a
  kernel read lease (repair-write-lease), which also covers same-UID writers
  whose fd table /proc hides (non-dumpable etc.). Only when leases are
  unavailable does the /proc scan decide, and then a process whose fd table
  cannot be inspected counts as a holder (fail closed). Returns the remaining
  holders (empty on success)."
  [p]
  (let [deadline (+ (System/currentTimeMillis) (repair-holder-wait-ms))]
    (loop []
      (let [lease (repair-write-lease p)
            holders (if (= :free lease)
                      []
                      (let [{:keys [holders uninspected]} (repair-scan-holders p)
                            hs (into holders (map #(str % "[fd table not inspectable]") uninspected))]
                        (if (and (= :busy lease) (empty? hs))
                          ["(open for write by a process hidden from /proc)"]
                          hs)))]
        (if (or (empty? holders) (> (System/currentTimeMillis) deadline))
          holders
          (do (Thread/sleep 100) (recur)))))))

(defn repair-retained-dir [vault]
  ;; Inside the vault so displaced Board inodes stay on the same filesystem and
  ;; can be renamed (not copied): a writer still holding the old inode open
  ;; keeps writing into the retained file instead of a deleted one.
  (let [dir (fs/path vault ".task-board-repair-retained")]
    (when (fs/exists? dir) (repair-owned-path! dir))
    (fs/create-dirs dir)
    (repair-owned-path! dir)
    dir))

(defn repair-retain! [tmp]
  ;; Never delete an inode that has been the live Board. With exchange the
  ;; replacement file is created inside the retained dir and recorded in the
  ;; audit (:retain-pending) before the exchange, so the displaced inode is
  ;; already at its tracked retained path; nothing has to be moved afterwards.
  (str tmp))

(defn repair-check-retained!
  "Late-write detection: a writer that opened the Board before the exchange
  and wrote after the settle delay changed a retained displaced inode. Every
  retained inode must still hold exactly the content recorded at apply time."
  [vault]
  (let [path (fs/path vault ".task-board-repair-audit.edn")]
    (if-not (fs/exists? path)
      0
      (do
        (repair-owned-path! path)
        (let [records (keep (fn [line]
                              (when-not (str/blank? line)
                                (let [record (try (edn/read-string line) (catch Exception _ ::bad))]
                                  (repair-require (map? record) "unreadable repair audit record")
                                  (when (:retained-path record) record))))
                            (str/split-lines (read-text path)))]
          ;; The latest record per path wins. :retain-pending is written before
          ;; the exchange; if the apply was killed before its final :retained
          ;; record, the pending record still tracks the inode: its content must
          ;; be the pre-exchange replacement (after) or the displaced Board
          ;; (before), and no process may still hold it open for write.
          (let [latest (reduce (fn [m r] (assoc m (:retained-path r) r)) (array-map) records)
                active (remove #(= :retain-cancelled (:phase %)) (vals latest))]
            (doseq [{:keys [retained-path retained-sha256 retained-accept-sha256 phase]} active]
              (repair-require (fs/exists? retained-path)
                              (str "retained displaced board missing: " retained-path))
              (repair-owned-path! retained-path)
              (let [accept (if (= :retain-pending phase) (set retained-accept-sha256) #{retained-sha256})]
                (repair-require (contains? accept (repair-sha (read-text retained-path)))
                                (str (if (= :retain-pending phase) "interrupted repair: " "")
                                     "late concurrent write detected in retained displaced board " retained-path
                                     "; merge it into the Board manually before any further repair"))
                (when (= :retain-pending phase)
                  (let [holders (repair-wait-holders! retained-path)]
                    (repair-require (empty? holders)
                                    (str "interrupted repair: retained displaced board " retained-path
                                         " still open by pid " (str/join "," holders)
                                         "; wait for the writer to finish and merge it into the Board manually")))
                  (repair-require (contains? accept (repair-sha (read-text retained-path)))
                                  (str "interrupted repair: late concurrent write detected in retained displaced board "
                                       retained-path "; merge it into the Board manually before any further repair")))))
            (count active)))))))

(defn repair-atomic-board!
  "Replace the board with `after` only if the replaced content was exactly
  `before`. With an atomic exchange the displaced file is kept and compared
  after a settle delay (covering an in-place write already in flight), so a
  runner/Sync write that landed after the last check is detected and put
  back instead of being silently overwritten. Displaced inodes are never
  deleted: they are renamed into `retain-dir` so a writer that still holds
  one open writes into a retained file that later runs check
  (repair-check-retained!). Without exchange support only a shared writer
  lock may fall back to a plain atomic move. Returns {:conflict nil
  :retained [...]} or {:conflict reason :preserved [paths] :retained [...]}."
  [path before after {:keys [exchange? preserve-dir retain-dir audit!]}]
  (let [tmp (if exchange?
              (fs/path retain-dir (str "BOXP-433-" (random-uuid) "-displaced.md"))
              (fs/path (fs/parent path) (str ".reconcile-433-" (random-uuid) ".tmp")))
        exchanged? (atom false)
        preserve! (fn [label src]
                    (let [dst (fs/path preserve-dir (str "BOXP-433-" (random-uuid) "-" label ".md"))]
                      (spit (str dst) (read-text src))
                      (str dst)))
        retain! (fn []
                  (let [content (read-text tmp)]
                    [{:retained-path (repair-retain! tmp)
                      :retained-sha256 (repair-sha content)}]))]
    (try
      (spit (str tmp) after)
      (with-open [raf (RandomAccessFile. (str tmp) "rw")] (.force (.getChannel raf) true))
      (java.nio.file.Files/setPosixFilePermissions tmp
        (java.nio.file.Files/getPosixFilePermissions (fs/path path)
          (make-array java.nio.file.LinkOption 0)))
      (when exchange?
        ;; Track the inode before it can become (or displace) the live Board, so a
        ;; crash anywhere after the exchange still leaves an audited retained file.
        (audit! {:phase :retain-pending :retained-path (str tmp)
                 :retained-accept-sha256 [(repair-sha after) (repair-sha before)]}))
      (repair-require (= before (read-text path)) "board changed before atomic replacement")
      (when (= "true" (System/getenv "CODEX_TASK_BOARD_TEST_RECONCILE_CONCURRENT_WRITE"))
        ;; Deterministic hook: another writer replaces the board after the check.
        (let [other (fs/path (fs/parent path) (str ".reconcile-433-other-" (random-uuid) ".tmp"))]
          (spit (str other) (str before "concurrent writer\n"))
          (java.nio.file.Files/move other (fs/path path)
            (into-array java.nio.file.CopyOption [java.nio.file.StandardCopyOption/ATOMIC_MOVE
                                                 java.nio.file.StandardCopyOption/REPLACE_EXISTING]))))
      (if exchange?
        (do
          (repair-exchange! tmp path)
          (reset! exchanged? true)
          (when (= "true" (System/getenv "CODEX_TASK_BOARD_TEST_RECONCILE_CRASH_AFTER_EXCHANGE"))
            ;; Deterministic hook: the process is killed right after the exchange.
            (.halt (Runtime/getRuntime) 137))
          (Thread/sleep (repair-settle-ms))
          (let [displaced (read-text tmp)]
            (if (= displaced before)
              (let [rpath (if (= "true" (System/getenv "CODEX_TASK_BOARD_TEST_RECONCILE_LATE_WRITE"))
                            ;; Deterministic hook: a writer opened the old inode before the
                            ;; exchange and writes through that descriptor after the settle delay.
                            (with-open [out (java.io.FileOutputStream. (str tmp) true)]
                              (let [r (repair-retain! tmp)]
                                (.write out (.getBytes "late writer\n" "UTF-8"))
                                r))
                            (repair-retain! tmp))
                    ;; The command must not report success while a writer can
                    ;; still write into the displaced inode: wait for every
                    ;; descriptor on it to close, then compare once more.
                    holders (repair-wait-holders! rpath)
                    final (read-text rpath)]
                (if (and (empty? holders) (= final before))
                  {:conflict nil :retained [{:retained-path rpath :retained-sha256 (repair-sha final)}]}
                  ;; Late write or a still-open descriptor: put the displaced
                  ;; inode back as the live Board so the writer's update (now or
                  ;; later) lands in the real Board. Every version is preserved.
                  (let [reason (if (seq holders)
                                 (str "displaced board still open by pid " (str/join "," holders)
                                      "; original board restored")
                                 "late write to displaced board; writer content restored")
                        displaced-copy (preserve! "late-displaced" rpath)]
                    (if (= after (read-text path))
                      (do (when (= "true" (System/getenv "CODEX_TASK_BOARD_TEST_RECONCILE_RESTORE_RACE"))
                            ;; Deterministic hook: another writer updates the Board between
                            ;; the pre-restore read and the restoring exchange.
                            (let [other (fs/path (fs/parent path) (str ".reconcile-433-other-" (random-uuid) ".tmp"))]
                              (spit (str other) (str after "racing writer\n"))
                              (java.nio.file.Files/move other (fs/path path)
                                (into-array java.nio.file.CopyOption [java.nio.file.StandardCopyOption/ATOMIC_MOVE
                                                                     java.nio.file.StandardCopyOption/REPLACE_EXISTING]))))
                          (repair-exchange! rpath path)
                          ;; The exchange displaced whatever was live at that instant. If a
                          ;; writer updated the Board after the pre-restore read, that
                          ;; update is now in rpath: preserve it and report it, never drop
                          ;; it silently. The restored (late-writer) inode stays live because
                          ;; a holder may still write through it.
                          (let [now (read-text rpath)
                                retained [{:retained-path rpath :retained-sha256 (repair-sha now)}]]
                            (if (= now after)
                              {:conflict reason :preserved [displaced-copy] :retained retained}
                              (let [newer-copy (preserve! "restore-raced" rpath)]
                                {:conflict (str reason "; board also changed during restore; merge " newer-copy
                                                " (now in " rpath ") into the Board manually")
                                 :preserved [displaced-copy newer-copy] :retained retained}))))
                      {:conflict (str reason " failed: board replaced again; merge " displaced-copy " manually")
                       :preserved [displaced-copy]
                       :retained [{:retained-path rpath :retained-sha256 (repair-sha (read-text rpath))}]}))))
              ;; Someone else wrote between the check and the exchange: put
              ;; their content back. If the board changed again meanwhile,
              ;; restore that newest content too; every version is preserved.
              (let [displaced-copy (preserve! "displaced" tmp)]
                (repair-exchange! tmp path)
                (let [returned (read-text tmp)]
                  (if (= returned after)
                    {:conflict "board changed concurrently; concurrent content restored"
                     :preserved [displaced-copy] :retained (retain!)}
                    (let [returned-copy (preserve! "newer" tmp)
                          displaced-content (read-text displaced-copy)]
                      (repair-exchange! tmp path)
                      ;; Whatever this exchange displaced must be the concurrent content
                      ;; already preserved; anything else is yet another update: preserve it too.
                      (let [again (read-text tmp)
                            extra (when-not (= again displaced-content) [(preserve! "newest" tmp)])]
                        {:conflict (str "board changed repeatedly during repair; newest content restored"
                                        (when extra (str "; merge " (first extra) " into the Board manually")))
                         :preserved (into [displaced-copy returned-copy] extra) :retained (retain!)}))))))))
        (do
          (java.nio.file.Files/move tmp (fs/path path)
            (into-array java.nio.file.CopyOption [java.nio.file.StandardCopyOption/ATOMIC_MOVE
                                                 java.nio.file.StandardCopyOption/REPLACE_EXISTING]))
          {:conflict nil}))
      ;; Only a temp file that never became the live Board may be deleted.
      (finally
        (when-not @exchanged?
          ;; Record the cancellation before deleting, so an interruption leaves
          ;; at worst an untracked file that never was the live Board.
          (when (and exchange? (fs/exists? tmp))
            (audit! {:phase :retain-cancelled :retained-path (str tmp)}))
          (fs/delete-if-exists tmp))))))

(defn cmd-reconcile-done [opts id]
  ;; Deliberately no general force/dedupe operation. This is the approved 433 repair.
  (repair-require (= "BOXP-433" id) "only BOXP-433 is sanctioned")
  (repair-require (= [id] (:positionals opts)) "unexpected arguments")
  (repair-require (every? #{:positionals :vault :source-root :dry-run :json :confirm :expected-rev
                            :expected-ticket-sha256 :expected-board-sha256 :expected-after-board-sha256
                            :expected-source-sha256 :expected-helper-sha256} (keys opts))
                  "unsupported option for sanctioned repair")
  (let [repair-result-backup (atom nil)
        vault (fs/absolutize (vault-path opts))
        root (some-> (:source-root opts) fs/absolutize)
        writer (present (System/getenv "TASK_BOARD_VAULT_WRITER_LOCK_DIR"))
        _ (repair-require root "--source-root required")
        _ (repair-require (not (.startsWith (.normalize root) (.normalize vault))) "source-root must be outside vault")
        guard (fs/path root "lock-guards" (str id ".lock"))
        bpath (board-path vault)
        tpath (ticket-path vault id)]
    (doseq [path (concat [vault root guard bpath tpath] (when writer [(fs/path writer) (fs/path writer "vault-writer.lock")]))] (repair-owned-path! path))
    ;; Same source guard as runner acquire/release. Never edit claims or stale locks.
    (with-open [raf (RandomAccessFile. (str guard) "rw") channel (.getChannel raf)]
      (let [_source-lock (.lock channel)]
        ;; The outer CLI wrapper must NOT take writer lock first: runner acquires
        ;; source guard before committing vault changes as well.
        ((fn [f]
           ;; Require an existing shared domain; never silently invent a new one.
           (if writer
             (with-open [file (RandomAccessFile. (str (fs/path writer "vault-writer.lock")) "rw")
                         writer-channel (.getChannel file)]
               (let [_writer-lock (.lock writer-channel)] (f)))
             (f)))
          #(with-board-lock bpath
             (fn []
               (with-ticket-lock opts tpath
                 (fn []
                   (let [retained-checked (repair-check-retained! vault)
                         board (read-text bpath) ticket (ticket-data vault id)
                         source (repair-source root id)
                         helper-sha (repair-sha (read-text *file*))
                         ticket-sha (repair-sha (read-text tpath))
                         _ (repair-require (and (= id (fm-get (:frontmatter-lines ticket) "id"))
                                                (= "done" (:status ticket)) (= "boxp" (:assignee ticket))
                                                (every? (fn [k] (= 1 (count (filter (fn [line] (str/starts-with? line (str k ":")))
                                                                                   (:frontmatter-lines ticket)))))
                                                        ["id" "status" "assignee" "board_rev" "priority" "repo" "closed"])
                                                (seq (:rev ticket))
                                                (re-matches #"[0-9]{4}-[0-9]{2}-[0-9]{2}"
                                                  (or (fm-get (:frontmatter-lines ticket) "closed") "")))
                                           "ticket is not done/boxp with revision and closed date")
                         {:keys [after] :as change} (repair-board board ticket)
                         hashes {:ticket-sha256 ticket-sha :board-sha256 (repair-sha board)
                                 :after-board-sha256 (repair-sha after)
                                 :source-sha256 (:sha256 source) :helper-sha256 helper-sha}
                         result (merge (dissoc change :after) hashes
                                  {:action "reconcile-done" :id id :rev (:rev ticket)
                                   :status "done" :assignee "boxp" :source-run (:run-id source)
                                   :writer-lock (if writer "shared" "none")
                                   :retained-checked retained-checked
                                   :dry-run (boolean (:dry-run opts)) :noop (= board after)})]
                     (when-not (:dry-run opts)
                       (repair-require (:confirm opts) "apply requires --confirm")
                       (doseq [[k value] (assoc (dissoc hashes :board-sha256) :rev (:rev ticket))]
                         (repair-require (= value (get opts (keyword (str "expected-" (name k)))))
                                         (str "expectation mismatch: " (name k))))
                       (repair-require (and (re-matches #"[a-f0-9]{64}" (or (:expected-board-sha256 opts) ""))
                                            (or (= (:board-sha256 hashes) (:expected-board-sha256 opts))
                                                (and (= board after)
                                                     (= (:board-sha256 hashes) (:expected-after-board-sha256 opts)))))
                                       "board expectation mismatch")
                       (repair-require (= source (repair-source root id)) "source changed")
                       (repair-require (= ticket-sha (repair-sha (read-text tpath))) "ticket changed")
                       (when-not (= board after)
                         (let [dir (fs/path root "repair-backups")
                               _ (when (fs/exists? dir) (repair-owned-path! dir))
                               _ (fs/create-dirs dir)
                               _ (repair-owned-path! dir)
                               retain-dir (repair-retained-dir vault)
                               exchange? (repair-exchange-supported? retain-dir (fs/parent bpath))
                               _ (repair-require (or exchange? writer)
                                                 "atomic exchange (mv --exchange) unavailable and no shared writer lock; refusing unsafe replacement")
                               _ (when-not writer (repair-require-single-kernel-detection! bpath))
                               stamp (.format (java.time.ZonedDateTime/now java.time.ZoneOffset/UTC)
                                              (java.time.format.DateTimeFormatter/ofPattern "yyyyMMdd'T'HHmmssSSS'Z'"))
                               backup (fs/path dir (str id "-" stamp "-board.md"))]
                           (java.nio.file.Files/createFile backup
                             (into-array java.nio.file.attribute.FileAttribute
                               [(java.nio.file.attribute.PosixFilePermissions/asFileAttribute
                                  (java.nio.file.attribute.PosixFilePermissions/fromString "rw-------"))]))
                           (with-open [out (java.io.FileOutputStream. (.toFile backup))]
                             (.write out (.getBytes board "UTF-8"))
                             (.force (.getChannel out) true))
                           (repair-require (= (:board-sha256 hashes) (repair-sha (read-text backup))) "backup hash mismatch")
                           (repair-audit! vault (assoc hashes :phase :prepared :id id :rev (:rev ticket)
                                                     :backup-path (str backup) :source-run (:run-id source)))
                           (let [{:keys [conflict preserved retained]} (repair-atomic-board! bpath board after
                                                                {:exchange? exchange? :preserve-dir dir
                                                                 :retain-dir retain-dir
                                                                 :audit! (fn [r] (repair-audit! vault (assoc r :id id :backup-path (str backup))))})]
                             ;; One audit line per retained inode so later runs can detect late writes.
                             (doseq [r retained]
                               (repair-audit! vault (assoc r :phase :retained :id id :backup-path (str backup))))
                             (when conflict
                               (repair-audit! vault (assoc hashes :phase :conflict :id id :reason conflict
                                                         :preserved preserved :backup-path (str backup)))
                               (die (str "reconcile-done: " conflict "; nothing applied; backup at " backup
                                         "; preserved " (str/join ", " preserved)))))
                           (when (= "true" (System/getenv "CODEX_TASK_BOARD_TEST_RECONCILE_READBACK_MISMATCH"))
                             (spit (str bpath) "test readback mismatch"))
                           (let [observed (read-text bpath)]
                             (if (= observed after)
                               (repair-audit! vault (assoc hashes :phase :applied :id id :rev (:rev ticket)))
                               (do (repair-audit! vault (assoc hashes :phase :conflict :id id :observed-sha256 (repair-sha observed)))
                                   (die (str "reconcile-done: post-apply readback mismatch; backup at " backup)))))
                           (reset! repair-result-backup (str backup)))))
                     (print-result opts (cond-> result @repair-result-backup (assoc :backup-path @repair-result-backup)))))))))))))

(defn usage []
  (die "Usage: task-board.bb <list|show|create|update|append-note|request-codex|request-wait|verify-dispatch|delete|control-intent|reconcile-done> [args]\nverify-dispatch ID --expected-rev R [--assignee A] [--json]: started/awaiting-pickup (0), duplicate-cards (3), reverted (4), pending-sync (5), unknown (6)"))

(defn root-user? []
  (let [uid (try
              (let [{:keys [exit out]} (shell/sh "id" "-u")
                    value (str/trim out)]
                (when (and (zero? exit) (re-matches #"[0-9]+" value)) value))
              (catch Exception _ nil))]
    (if uid
      (boolean (re-matches #"0+" uid))
      (= "root" (System/getProperty "user.name")))))

(defn guard-root-write! [cmd]
  (when (and (#{"create" "update" "append-note" "request-codex" "request-wait" "delete" "reconcile-done"} cmd)
             (root-user?))
    (die (str "Root cannot run Task Board write commands (including --dry-run). Use:\n"
              "kubectl -n hermes-agent exec deploy/hermes-agent -c hermes-agent -- /command/s6-setuidgid hermes bb /opt/data/skills/note-taking/obsidian-task-board/bin/task-board.bb <command> ..."))))

(defn -main [& args]
  (guard-root-write! (first args))
  (let [cmd (first args)
        opts (parse-args (rest args))
        id (first (:positionals opts))]
    (case cmd
      "reconcile-done" (cmd-reconcile-done opts (or id (die "reconcile-done requires ticket id")))
      "list" (cmd-list opts)
      "verify-dispatch" (cmd-verify-dispatch opts (or id (die "verify-dispatch requires ticket id")))
      "show" (cmd-show opts (or id (die "show requires ticket id")))
      "create" (with-vault-writer-lock opts #(cmd-create opts))
      "update" (let [id (or id (die "update requires ticket id"))]
                 (with-vault-writer-lock opts #(cmd-update opts id)))
      "append-note" (let [id (or id (die "append-note requires ticket id"))]
                      (with-vault-writer-lock opts #(cmd-append-note opts id)))
      "request-wait" (let [id (or id (die "request-wait requires ticket id"))]
                       (with-vault-writer-lock opts #(cmd-request-wait opts id)))
      "request-codex" (let [id (or id (die "request-codex requires ticket id"))]
                        (with-vault-writer-lock opts #(cmd-request-codex opts id)))
      "delete" (let [id (or id (die "delete requires ticket id"))]
                 (with-vault-writer-lock opts #(cmd-delete opts id)))
      "control-intent" (cmd-control-intent opts (or id (die "control-intent requires ticket id")))
      (usage))))

(when (= *file* (System/getProperty "babashka.file"))
  (apply -main *command-line-args*))
