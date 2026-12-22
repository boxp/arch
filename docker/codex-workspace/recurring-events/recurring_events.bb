#!/usr/bin/env bb

(require '[babashka.fs :as fs]
         '[clojure.edn :as edn]
         '[clojure.string :as str])

(import '[java.io RandomAccessFile]
        '[java.security MessageDigest])

(def default-vault "/home/boxp/Documents/obsidian-headless/BOXP")
(def allowed-lanes #{"Backlog" "Ready"})
(def required-fields
  [:id :title :description :schedule :time-zone :lead-days :priority :project
   :initial-lane :ticket-template :enabled])

(def required-non-blank-fields
  [:id :title :description :time-zone :priority :project :initial-lane])

(defn env [k default]
  (or (System/getenv k) default))

(defn vault []
  (or (System/getProperty "recurring.events.vault")
      (env "RECURRING_EVENTS_VAULT" (env "CODEX_TASK_BOARD_VAULT" default-vault))))

(defn fail [message]
  (binding [*out* *err*]
    (println (str "error: " message)))
  (System/exit 1))

(defn invalid-event-note [message]
  (throw (ex-info message {:type :invalid-event-note})))

(defn now-str []
  (str (java.time.Instant/now)))

(defn parse-date [s]
  (java.time.LocalDate/parse (str s)))

(defn valid-date? [s]
  (try
    (parse-date s)
    true
    (catch Exception _
      false)))

(defn today-for-zone [zone]
  (java.time.LocalDate/now (java.time.ZoneId/of zone)))

(defn recurring-root []
  (fs/path (vault) "Infrastructure" "Recurring Events"))

(defn events-dir []
  (fs/path (recurring-root) "Events"))

(defn state-path []
  (fs/path (recurring-root) "state.edn"))

(defn board-path []
  (fs/path (vault) "Boards" "Task Board.md"))

(defn tickets-dir []
  (fs/path (vault) "Tickets"))

(defn read-edn-file [path fallback]
  (if (fs/exists? path)
    (edn/read-string (slurp (str path)))
    fallback))

(defn write-edn-file! [path value]
  (fs/create-dirs (fs/parent path))
  (spit (str path) (str (pr-str value) "\n")))

;; BOXP-1107: 競合回避は lock で行う (Projects/recurring-events/spec.md)。
;; board lock は runner の create! / task_board_todos with-writer と同じ順序で取る:
;; vault writer lock (env があれば) -> <vault>/.task-board-locks/<file>.lock -> tmpdir のローカル lock。
(defn sha256-hex [s]
  (let [digest (.digest (MessageDigest/getInstance "SHA-256") (.getBytes (str s) "UTF-8"))]
    (apply str (map #(format "%02x" (bit-and % 0xff)) digest))))

(defn safe-file-name [path]
  (str/replace (str (fs/file-name path)) #"[^a-zA-Z0-9._-]" "_"))

(defn with-file-lock [lock-file f]
  (fs/create-dirs (fs/parent lock-file))
  (with-open [raf (RandomAccessFile. (str lock-file) "rw")
              channel (.getChannel raf)]
    (let [_lock (.lock channel)]
      (f))))

(defn shared-lock-file [path]
  (fs/path (vault) ".task-board-locks" (str (safe-file-name path) ".lock")))

(defn local-lock-file [path]
  (fs/path (System/getProperty "java.io.tmpdir") "task-board-locks"
           (str (subs (sha256-hex (.getCanonicalPath (java.io.File. (str path)))) 0 16)
                "-" (safe-file-name path) ".lock")))

(defn with-board-lock [f]
  (let [path (board-path)
        inner (fn []
                (with-file-lock (shared-lock-file path)
                  #(with-file-lock (local-lock-file path) f)))
        writer-dir (System/getenv "TASK_BOARD_VAULT_WRITER_LOCK_DIR")]
    (if (str/blank? writer-dir)
      (inner)
      (with-file-lock (fs/path writer-dir "vault-writer.lock") inner))))

(defn apply-lock-file []
  (fs/path (vault) ".task-board-locks" "recurring-events-apply.lock"))

(defn try-with-apply-lock
  "apply 同士は 1 本だけ。取れなければ f を呼ばずに ::busy を返す。"
  [f]
  (let [lock-file (apply-lock-file)]
    (fs/create-dirs (fs/parent lock-file))
    (with-open [raf (RandomAccessFile. (str lock-file) "rw")
                channel (.getChannel raf)]
      (if-let [_lock (.tryLock channel)]
        (f)
        ::busy))))

(defn scalar [value]
  (let [v (str/trim (or value ""))]
    (cond
      (= "" v) nil
      (#{"true" "false"} (str/lower-case v)) (= "true" (str/lower-case v))
      (re-matches #"-?\d+" v) (Long/parseLong v)
      (and (str/starts-with? v "\"") (str/ends-with? v "\"")) (subs v 1 (dec (count v)))
      (and (str/starts-with? v "'") (str/ends-with? v "'")) (subs v 1 (dec (count v)))
      :else v)))

(defn kv-line [line]
  (when-let [[_ k v] (re-matches #"\s*([A-Za-z0-9_-]+):(?:\s*(.*))?" line)]
    [(keyword k) (scalar v)]))

(defn parse-simple-map [lines indent]
  (->> lines
       (keep (fn [line]
               (when (str/starts-with? line (apply str (repeat indent " ")))
                 (kv-line line))))
       (into {})))

(defn parse-items [lines]
  (loop [remaining lines
         current nil
         items []]
    (if-let [line (first remaining)]
      (if-let [[_ rest-line] (re-matches #"\s*-\s+(.*)" line)]
        (recur (rest remaining)
               (into {} (keep identity [(kv-line rest-line)]))
               (cond-> items current (conj current)))
        (recur (rest remaining)
               (if-let [[k v] (kv-line line)] (assoc current k v) current)
               items))
      (cond-> items current (conj current)))))

(defn top-blocks [lines]
  (loop [remaining lines
         current nil
         blocks []]
    (if-let [line (first remaining)]
      (if-let [[_ k v] (re-matches #"^([A-Za-z0-9_-]+):(?:\s*(.*))?$" line)]
        (recur (rest remaining)
               {:key (keyword k) :value (scalar v) :lines []}
               (cond-> blocks current (conj current)))
        (recur (rest remaining)
               (update current :lines conj line)
               blocks))
      (cond-> blocks current (conj current)))))

(defn parse-frontmatter [text]
  (let [lines (str/split-lines text)]
    (when-not (= "---" (first lines))
      (invalid-event-note "event note is missing YAML frontmatter"))
    (let [end (or (first (keep-indexed #(when (and (pos? %1) (= "---" %2)) %1) lines))
                  (invalid-event-note "event note frontmatter is not closed"))
          fm-lines (subvec (vec lines) 1 end)
          body (str/join "\n" (subvec (vec lines) (inc end)))]
      {:frontmatter
       (reduce
        (fn [m {:keys [key value lines]}]
          (assoc m key
                 (case key
                   :schedule
                   (let [base (parse-simple-map lines 2)
                         item-start (.indexOf lines "  items:")
                         item-lines (if (neg? item-start) [] (subvec (vec lines) (inc item-start)))]
                     (cond-> base
                       (seq item-lines) (assoc :items (parse-items item-lines))))

                   :ticket-template
                   (parse-simple-map lines 2)

                   (if (seq lines) (parse-simple-map lines 2) value))))
        {}
        (top-blocks fm-lines))
       :body body})))

(defn event-files []
  (if (fs/exists? (events-dir))
    (->> (fs/list-dir (events-dir) "*.md") sort vec)
    []))

(defn section [body heading]
  (let [lines (vec (str/split-lines body))
        start (first (keep-indexed #(when (= heading %2) %1) lines))
        next-heading (when start
                       (first (keep-indexed #(when (and (> %1 start) (re-matches #"##\s+.*" %2)) %1) lines)))]
    (when start
      (str/trim (str/join "\n" (subvec lines (inc start) (or next-heading (count lines))))))))

(defn ticket-template-section [body]
  (let [lines (vec (str/split-lines body))
        start (first (keep-indexed #(when (= "## Ticket Template" %2) %1) lines))
        end (when start
              (first (keep-indexed #(when (and (> %1 start) (= "## Notes" %2)) %1) lines)))]
    (when start
      (str/trim (str/join "\n" (subvec lines (inc start) (or end (count lines))))))))

(defn valid-occurrence-items [items]
  (mapcat
   (fn [idx item]
     (let [prefix (str "schedule.items[" idx "]")]
       (cond-> []
         (str/blank? (str (:key item))) (conj (str prefix ".key is required"))
         (str/blank? (str (:scheduled-date item))) (conj (str prefix ".scheduled-date is required"))
         (and (not (str/blank? (str (:scheduled-date item))))
              (not (valid-date? (:scheduled-date item))))
         (conj (str prefix ".scheduled-date must be YYYY-MM-DD"))
         (str/blank? (str (:target-period item))) (conj (str prefix ".target-period is required"))
         (str/blank? (str (:title-suffix item))) (conj (str prefix ".title-suffix is required")))))
   (range)
   items))

(defn blank-field-errors [fm]
  (concat
   (keep (fn [field]
           (when (str/blank? (str (get fm field)))
             (str (name field) " must not be blank")))
         required-non-blank-fields)
   (when (str/blank? (str (get-in fm [:ticket-template :title])))
     ["ticket-template.title must not be blank"])))

(defn cron-values [field min max]
  (if (= "*" field)
    :any
    (letfn [(expand [part]
              (let [[base step-s] (str/split part #"/" 2)
                    step (Long/parseLong (or step-s "1"))
                    [a b] (cond
                            (= "*" base) [min max]
                            (str/includes? base "-") (mapv #(Long/parseLong %) (str/split base #"-" 2))
                            :else (let [n (Long/parseLong base)] [n n]))]
                (when-not (pos? step)
                  (throw (ex-info "cron step must be positive" {:field field})))
                (when (or (< a min) (> a max) (< b min) (> b max) (> a b))
                  (throw (ex-info "cron field is out of range" {:field field :min min :max max})))
                (range a (inc b) step)))]
      (set (mapcat expand (str/split field #","))))))

(defn cron-match? [values n]
  (or (= :any values) (contains? values n)))

(defn cron-values-valid? [values]
  (or (= :any values) (seq values)))

(defn valid-cron? [cron]
  (try
    (let [[minute hour dom month dow :as fields] (str/split (or cron "") #"\s+")]
      (and (= 5 (count fields))
           (cron-values-valid? (cron-values minute 0 59))
           (cron-values-valid? (cron-values hour 0 23))
           (cron-values-valid? (cron-values dom 1 31))
           (cron-values-valid? (cron-values month 1 12))
           (cron-values-valid? (cron-values dow 0 7))))
    (catch Exception _
      false)))

(defn valid-event [fm]
  (let [missing (remove #(contains? fm %) required-fields)
        schedule (:schedule fm)
        occurrence-items (:items schedule)
        errors (cond-> (vec (blank-field-errors fm))
                 (seq missing) (conj (str "missing required field(s): " (str/join ", " (map name missing))))
                 (not (integer? (:lead-days fm))) (conj "lead-days must be an integer")
                 (and (integer? (:lead-days fm)) (neg? (:lead-days fm))) (conj "lead-days must be >= 0")
                 (not (boolean? (:enabled fm))) (conj "enabled must be true or false")
                 (not (allowed-lanes (:initial-lane fm))) (conj "initial-lane must be Backlog or Ready")
                 (not (#{"cron" "occurrences"} (:type schedule))) (conj "schedule.type must be cron or occurrences")
                 (and (= "cron" (:type schedule))
                      (not (valid-cron? (:value schedule))))
                 (conj "schedule.value must be a valid 5-field cron")
                 (and (= "occurrences" (:type schedule))
                      (empty? occurrence-items))
                 (conj "schedule.items must not be empty"))]
    (try
      (java.time.ZoneId/of (:time-zone fm))
      (cond-> errors
        (= "occurrences" (:type schedule)) (into (valid-occurrence-items occurrence-items)))
      (catch Exception e
        (cond-> (conj errors (str "invalid time-zone: " (.getMessage e)))
          (= "occurrences" (:type schedule)) (into (valid-occurrence-items occurrence-items)))))))

(defn cron-day-match? [dom-values dow-values date]
  (let [d (.getDayOfMonth date)
        w (let [v (.getValue (.getDayOfWeek date))] (if (= 7 v) 0 v))
        dom-match (cron-match? dom-values d)
        dow-match (or (cron-match? dow-values w)
                      (and (= 0 w) (cron-match? dow-values 7)))]
    (cond
      (and (= :any dom-values) (= :any dow-values)) true
      (= :any dom-values) dow-match
      (= :any dow-values) dom-match
      :else (or dom-match dow-match))))

(defn cron-date? [cron date]
  (let [[minute hour dom month dow] (str/split cron #"\s+")
        m (.getMonthValue date)
        minute-values (cron-values minute 0 59)
        hour-values (cron-values hour 0 23)
        dom-values (cron-values dom 1 31)
        month-values (cron-values month 1 12)
        dow-values (cron-values dow 0 7)]
    (and (cron-values-valid? minute-values)
         (cron-values-valid? hour-values)
         (cron-match? month-values m)
         (cron-day-match? dom-values dow-values date))))

(defn cron-occurrences [fm today]
  (let [lead (:lead-days fm)
        cron (get-in fm [:schedule :value])]
    (->> (range 0 (inc lead))
         (map #(.plusDays today %))
         (filter #(cron-date? cron %))
         (map (fn [date]
                {:event-id (:id fm)
                 :scheduled-date (str date)
                 :occurrence-key (str (:id fm) ":" date)
                 :reason (str "scheduled-date - lead-days <= today <= scheduled-date; cron matched " date)})))))

(defn explicit-occurrences [fm today]
  (let [lead (:lead-days fm)]
    (->> (get-in fm [:schedule :items])
         (map (fn [item]
                (let [scheduled (parse-date (:scheduled-date item))
                      start (.minusDays scheduled lead)]
                  (merge item
                         {:event-id (:id fm)
                          :scheduled-date (str scheduled)
                          :occurrence-key (str (:id fm) ":" (:key item))
                          :in-window? (and (not (.isBefore today start))
                                           (not (.isAfter today scheduled)))
                          :reason (str "scheduled-date - lead-days <= today <= scheduled-date; window "
                                       start ".." scheduled)})))))))

(defn due-occurrences [fm today]
  (case (get-in fm [:schedule :type])
    "cron" (cron-occurrences fm today)
    "occurrences" (filter :in-window? (explicit-occurrences fm today))
    []))

(defn state []
  (read-edn-file (state-path) {:version 1 :created-occurrences {}}))

(defn next-ticket-id []
  ;; BOXP-1107: runner / helper と同じく、Tickets のファイルと Board のカードの最大番号 + 1。
  (let [file-nums (if (fs/exists? (tickets-dir))
                    (->> (fs/list-dir (tickets-dir) "BOXP-*.md")
                         (keep #(some-> (re-find #"BOXP-(\d+)\.md$" (str %)) second Long/parseLong)))
                    [])
        board-nums (if (fs/exists? (board-path))
                     (->> (re-seq #"\[\[Tickets/BOXP-(\d+)\|" (slurp (str (board-path))))
                          (map (comp Long/parseLong second)))
                     [])]
    (str "BOXP-" (inc (apply max 0 (concat file-nums board-nums))))))

;; BOXP-1245: 既存票とみなす場所は 2 つだけ (Projects/recurring-events/spec.md 決まり 5)。
;; Notes などの文中に key が書かれていても既存票とみなさない。
(defn occurrence-line [occurrence-key]
  (str "- occurrence-key: " occurrence-key))

(defn has-occurrence-line? [text occurrence-key]
  (let [expected (occurrence-line occurrence-key)]
    (boolean (some #(= expected (str/trimr %)) (str/split-lines text)))))

(defn card-has-occurrence? [line occurrence-key]
  (when-let [[_ fields] (re-matches #"- \[.\] \[\[Tickets/BOXP-\d+\|.*?\]\](.*)" line)]
    (str/includes? (str (str/replace fields #"\s" " ") " ")
                   (str " occurrence::" occurrence-key " "))))

(defn ticket-exists-for-occurrence? [occurrence-key]
  (boolean
   (when (fs/exists? (tickets-dir))
     (some #(has-occurrence-line? (slurp (str %)) occurrence-key)
           (fs/list-dir (tickets-dir) "BOXP-*.md")))))

(defn board-contains-occurrence? [occurrence-key]
  (boolean
   (when (fs/exists? (board-path))
     (some #(card-has-occurrence? % occurrence-key)
           (str/split-lines (slurp (str (board-path))))))))

(defn render-template [s occ]
  (reduce (fn [acc [k v]]
            (str/replace acc (str "{{" (name k) "}}") (str v)))
          (or s "")
          occ))

(defn normalize-ticket-template [tmpl occ]
  (-> (render-template tmpl occ)
      (str/replace #"(?m)^###\s+" "## ")))

(defn ticket-body [ticket-id fm body occ dry-run?]
  (let [title (render-template (or (get-in fm [:ticket-template :title]) (:title fm)) occ)
        tmpl (normalize-ticket-template (or (ticket-template-section body) "") occ)
        meta (str "- 元イベントファイル: " (:source-file occ) "\n"
                  "- event-id: " (:id fm) "\n"
                  "- occurrence-key: " (:occurrence-key occ) "\n"
                  "- scheduled-date: " (:scheduled-date occ) "\n"
                  "- target-period: " (or (:target-period occ) "") "\n"
                  "- lead-days: " (:lead-days fm) "\n"
                  "- generated-at: " (now-str) "\n"
                  "- dry-run候補理由: " (:reason occ) "\n")]
    (str "---\n"
         "id: " ticket-id "\n"
         "type: task\n"
         "status: " (str/lower-case (:initial-lane fm)) "\n"
         "priority: " (:priority fm) "\n"
         "assignee: " (or (:assignee fm) "boxp") "\n"
         "reporter: recurring-events\n"
         "project: " (:project fm) "\n"
         "epic:\n"
         "sprint:\n"
         "repo: " (or (:repo fm) "") "\n"
         "estimate:\n"
         "created: " (str (today-for-zone (:time-zone fm))) "\n"
         "due: " (:scheduled-date occ) "\n"
         "closed:\n"
         "tags:\n"
         "  - ticket\n"
         "  - recurring-event\n"
         "---\n\n"
         "# " ticket-id ": " title "\n\n"
         (if (str/blank? tmpl)
           (str "## Summary\n\n" (:description fm) "\n\n"
                "## Acceptance Criteria\n\n- [ ] 作業を完了する\n\n"
                "## Context\n\n" meta "\n"
                "## Plan\n\n- [ ] 内容を確認する\n\n"
                "## Notes\n\n")
           (str tmpl "\n\n## Notes\n\n"
                ;; 決まり 6: 票だけ残っても次回に見つけられるよう、この行を必ず持たせる。
                (when-not (has-occurrence-line? tmpl (:occurrence-key occ))
                  (str "- recurring-events metadata\n" meta))))
         (when dry-run?
           "- dry-run: この本文は候補表示であり、まだ作成されていません。\n"))))

(defn card-line [ticket-id title fm occ]
  (str "- [ ] [[Tickets/" ticket-id "|" ticket-id ": " title "]] #ticket status::"
       (str/lower-case (:initial-lane fm)) " priority::" (:priority fm)
       " occurrence::" (:occurrence-key occ)
       (when-let [repo (not-empty (:repo fm))] (str " repo::" repo))))

(defn insert-card [board lane line]
  (let [lines (vec (str/split-lines board))
        heading (str "## " lane)
        start (or (first (keep-indexed #(when (= heading %2) %1) lines))
                  (fail (str "missing lane: " lane)))]
    (vec (concat (subvec lines 0 (inc start))
                 ["" line]
                 (subvec lines (inc start))))))

(defn apply-occurrence!
  "board lock の中で呼ぶ。state / 票 / カードを読み直してから書く。"
  [fm body occ]
  (when (contains? (get (state) :created-occurrences {}) (:occurrence-key occ))
    (throw (ex-info "already-created" {:type ::already-created})))
  (when (or (ticket-exists-for-occurrence? (:occurrence-key occ))
            (board-contains-occurrence? (:occurrence-key occ)))
    (fail (str "needs-human-check: ticket or card already exists for " (:occurrence-key occ))))
  (let [ticket-id (next-ticket-id)
        title (render-template (or (get-in fm [:ticket-template :title]) (:title fm)) occ)
        ticket (ticket-body ticket-id fm body occ false)
        tmp (fs/path (tickets-dir) (str "." ticket-id ".tmp.md"))
        final (fs/path (tickets-dir) (str ticket-id ".md"))
        board (slurp (str (board-path)))
        new-board (str (str/join "\n" (insert-card board (:initial-lane fm) (card-line ticket-id title fm occ))) "\n")]
    (fs/create-dirs (tickets-dir))
    (spit (str tmp) ticket)
    ;; 票は同名が無いときだけ作る (fs/move は既存を上書きせず失敗する)。Board はその後。
    (fs/move tmp final)
    (spit (str (board-path)) new-board)
    (write-edn-file! (state-path)
                     (assoc-in (state) [:created-occurrences (:occurrence-key occ)]
                               {:event-id (:id fm)
                                :scheduled-date (:scheduled-date occ)
                                :created-ticket ticket-id
                                :created-at (now-str)
                                :source-file (:source-file occ)}))
    {:ticket-id ticket-id :title title :lane (:initial-lane fm)}))

(defn event-id-from-path [path]
  (str/replace (fs/file-name path) #"\.md$" ""))

(defn result-event-id [r]
  (let [id (str/trim (str (get-in r [:event :id])))]
    (if (str/blank? id)
      (event-id-from-path (:source-file r))
      id)))

(defn evaluate-event [path today-override]
  (try
    (let [{:keys [frontmatter body]} (parse-frontmatter (slurp (str path)))
          fm frontmatter
          errors (valid-event fm)
          created (get (state) :created-occurrences {})]
      (cond
        (seq errors)
        [{:status :invalid :event fm :source-file (str path) :errors errors}]

        (false? (:enabled fm))
        [{:status :disabled :event fm :source-file (str path)}]

        :else
        (let [today (if today-override (parse-date today-override) (today-for-zone (:time-zone fm)))
              occs (map #(assoc % :source-file (str path)) (due-occurrences fm today))]
          (if (empty? occs)
            [{:status :not-yet :event fm :source-file (str path)}]
            (mapv (fn [occ]
                    (cond
                      (contains? created (:occurrence-key occ))
                      {:status :already-created :event fm :occurrence occ :source-file (str path)}

                      (or (ticket-exists-for-occurrence? (:occurrence-key occ))
                          (board-contains-occurrence? (:occurrence-key occ)))
                      {:status :needs-human-check :event fm :occurrence occ :source-file (str path)}

                      :else
                      {:status :candidate :event fm :body body :occurrence occ :source-file (str path)}))
                  occs)))))
    (catch clojure.lang.ExceptionInfo e
      (if (= :invalid-event-note (:type (ex-data e)))
        [{:status :invalid
          :event {:id (event-id-from-path path)}
          :source-file (str path)
          :errors [(.getMessage e)]}]
        (throw e)))))

(defn print-result [r]
  (let [fm (:event r)
        occ (:occurrence r)]
    (println (str (name (:status r)) "\t" (result-event-id r)
                  (when occ (str "\t" (:occurrence-key occ)))))
    (doseq [e (:errors r)] (println (str "  - " e)))
    (when (= :candidate (:status r))
      (let [ticket-id "BOXP-N"
            title (render-template (or (get-in fm [:ticket-template :title]) (:title fm)) occ)]
        (println (str "  lane: " (:initial-lane fm)))
        (println (str "  title: " title))
        (println "  ticket:")
        (println (ticket-body ticket-id fm (:body r) occ true))))))

(defn parse-args [args]
  (loop [args args opts {} pos []]
    (cond
      (empty? args) {:opts opts :pos pos}
      (= "--vault" (first args)) (do (System/setProperty "recurring.events.vault" (second args))
                                     (recur (drop 2 args) opts pos))
      (= "--today" (first args)) (recur (drop 2 args) (assoc opts :today (second args)) pos)
      :else (recur (rest args) opts (conj pos (first args))))))

(defn dry-run! [today]
  (let [results (mapcat #(evaluate-event % today) (event-files))]
    (doseq [r results] (print-result r))
    (when (empty? results) (println "no events"))))

(defn apply-candidate! [r]
  (try
    (let [created (with-board-lock #(apply-occurrence! (:event r) (:body r) (:occurrence r)))]
      (println (str "created\t" (:ticket-id created) "\t" (:lane created) "\t" (:title created))))
    (catch clojure.lang.ExceptionInfo e
      (if (= ::already-created (:type (ex-data e)))
        (print-result (assoc r :status :already-created))
        (throw e)))))

(defn apply! [today]
  (let [outcome (try-with-apply-lock
                 (fn []
                   (doseq [r (mapcat #(evaluate-event % today) (event-files))]
                     (if (= :candidate (:status r))
                       (apply-candidate! r)
                       (print-result r)))))]
    (when (= ::busy outcome)
      (println "skipped\tapply-already-running"))))

(let [{:keys [opts pos]} (parse-args *command-line-args*)
      command (or (first pos) "dry-run")]
  (case command
    "dry-run" (dry-run! (:today opts))
    "apply" (apply! (:today opts))
    (fail "usage: recurring_events.bb [--vault PATH] [--today YYYY-MM-DD] <dry-run|apply>")))
