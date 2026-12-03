#!/usr/bin/env bb
;; BOXP-976: move old done cards out of `Boards/Task Board.md` into
;; `Boards/Task Board Archive/YYYY-MM.md` so the Kanban board stays light.
;; Spec: vault Projects/task-board-archive/spec.md.
;;
;; This file only decides and renders (pure functions + a read-only `plan`
;; CLI). The runner (task_board_runner.bb, maybe-archive-board!) is the only
;; production writer: it calls `plan` and `apply-board` under its board lock.
(ns board-archive
  (:require [babashka.fs :as fs]
            [clojure.string :as str]))

(def default-retain-days 14)
(def archive-dir-name "Task Board Archive")
(def source-sections #{"Done" "Archive"})
(def pointer-target "Boards/Task Board Archive/README")
(def pointer-line
  (str "- [ ] 完了から一定日数を過ぎた完了カードは runner が退避する: [[" pointer-target "|Task Board Archive]]"))

(defn heading [line] (second (re-matches #"##\s+(.+?)\s*" line)))
(defn card-line? [line] (boolean (re-matches #"\s*-\s+\[[ xX]\]\s+.*" line)))
;; A1: only `[[Tickets/BOXP-N|` links count as ticket cards.
(defn ticket-id [line] (second (re-find #"\[\[Tickets/(BOXP-\d+)\|" line)))
;; Attributes are read outside `[[...]]` so a title such as `done::…` is ignored.
;; The link ends at the first `]]` (a lone `]` in the title stays inside).
(defn attr [line k]
  (second (re-find (re-pattern (str "(?:^|\\s)" k "::([^\\s]+)")) (str/replace line #"\[\[.*?\]\]" " "))))
(defn checked? [line] (boolean (re-find #"^\s*-\s+\[[xX]\]" line)))

(defn parse-date [s]
  (when (and s (re-matches #"\d{4}-\d{2}-\d{2}" s))
    (try (java.time.LocalDate/parse s) (catch Exception _ nil))))

(defn retain-days [s]
  (let [n (try (Long/parseLong (str/trim (str s))) (catch Exception _ nil))]
    ;; up to 100 years: larger values would overflow the date arithmetic
    (if (and n (<= 1 n 36500)) n default-retain-days)))

(defn board-cards
  "Every card-like line of the board as {:idx :section :line :id}. :id is nil for
  a card that is not a `[[Tickets/ID|` link (old format or a note)."
  [lines]
  (:cards (reduce (fn [{:keys [section] :as acc} [idx line]]
                    (if-let [h (heading line)]
                      (assoc acc :section h)
                      (if (card-line? line)
                        (update acc :cards conj {:idx idx :section section :line line :id (ticket-id line)})
                        acc)))
                  {:section nil :cards []}
                  (map-indexed vector lines))))

(defn- reason-of
  "nil when the card may move (spec A2-A4, A6), else a keyword."
  [{:keys [line]} cutoff fm cards-of-id]
  (let [done (attr line "done") date (parse-date done)
        board-rev (some-> (:board_rev fm) str str/trim not-empty)]
    (cond
      (not (and (checked? line) (= "done" (attr line "status")))) :not-done
      (nil? date) :done-date-unknown
      (.isAfter date cutoff) :retained
      (nil? fm) :ticket-missing
      (not= "done" (some-> (:status fm) str str/trim)) :ticket-not-done
      ;; A6: keep it unless the archived dependency check (spec 5) would accept
      ;; one of its lines: rev-less, or rev equal to a non-blank board_rev.
      (not-any? #(let [rev (attr (:line %) "rev")] (or (nil? rev) (and board-rev (= board-rev rev)))) cards-of-id) :rev-mismatch
      :else nil)))

(defn plan
  "Decide which cards move. `ticket-fm` is (fn [id] {:status :board_rev}) or nil
  when the ticket file is missing. Returns {:move [...] :skipped [...] :cutoff}.
  Only cards under Done/Archive are looked at (A1); a ticket with any card in
  another section is held entirely (A5)."
  [lines {:keys [today retain] :or {retain default-retain-days}} ticket-fm]
  (let [cutoff (.minusDays (if (string? today) (java.time.LocalDate/parse today) today) retain)
        cards (board-cards lines)
        by-id (group-by :id (filter :id cards))
        fm-cache (memoize ticket-fm)
        decided (for [c cards :when (contains? source-sections (:section c))]
                  (let [same (get by-id (:id c))
                        reason (cond
                                 (not (and (checked? (:line c)) (= "done" (attr (:line c) "status")))) :not-done
                                 (nil? (:id c)) :not-ticket-link
                                 (some #(not (contains? source-sections (:section %))) same) :reopened
                                 :else (reason-of c cutoff (fm-cache (:id c)) same))]
                    (assoc c :reason reason :month (some-> (attr (:line c) "done") (subs 0 (min 7 (count (attr (:line c) "done"))))))))]
    {:cutoff (str cutoff)
     :move (vec (remove :reason decided))
     :skipped (vec (filter :reason decided))}))

(defn ensure-pointer
  "Add the pointer line to the `## Task Board` section once (after its last card)."
  [lines]
  (let [start (first (keep-indexed (fn [i l] (when (= "Task Board" (heading l)) i)) lines))
        end (when start (or (first (keep-indexed (fn [i l] (when (and (> i start) (heading l)) i)) lines)) (count lines)))]
    (if (or (nil? start) (some #(str/includes? % (str "[[" pointer-target "|")) (subvec lines start end)))
      lines
      (let [last-card (last (filter #(card-line? (nth lines %)) (range (inc start) end)))
              at (if last-card (inc last-card) (inc start))]
        (vec (concat (subvec lines 0 at) [pointer-line] (subvec lines at)))))))

(defn apply-board
  "Board lines without the moved cards, plus the pointer line."
  [lines moves]
  (let [drop-idx (set (map :idx moves))]
    (ensure-pointer (vec (keep-indexed (fn [i l] (when-not (drop-idx i) l)) lines)))))

(defn plan-board
  "The board after `p`: unchanged when nothing moves (the runner writes nothing then)."
  [lines p]
  (if (seq (:move p)) (apply-board lines (:move p)) lines))

(defn archive-path [vault month]
  (fs/path vault "Boards" archive-dir-name (str month ".md")))

(defn archive-header [month]
  ["---" "task_board_archive: v1" "---" ""
   (str "# Task Board 退避カード " month) ""
   (str "退避元: [[Boards/Task Board]]。戻し方・再オープン: [[" pointer-target "]]") ""])

(defn merge-archive
  "Existing month file lines (nil when absent) + new card lines, without adding
  a line that is already there (I2). Returns {:lines :added}."
  [existing month card-lines]
  (let [base (vec (or existing (archive-header month)))
        present (set base)
        added (vec (distinct (remove present card-lines)))
        base (if (and (seq added) (seq base) (str/blank? (peek base))) (pop base) base)]
    {:lines (if (seq added) (into base added) (vec (or existing base))) :added added}))

(def readme-lines
  ["---" "task_board_archive: v1" "---" ""
   "# Task Board Archive" ""
   "完了から一定日数（既定 14 日）を過ぎた完了カードを、runner が `Boards/Task Board.md` からこのフォルダの `YYYY-MM.md`（完了月ごと）へ移しています。票 `Tickets/BOXP-*.md` は動かしていません。"
   "決まり: [[Projects/task-board-archive/spec]]" ""
   "## 再オープン" ""
   "いつもどおり helper で `task-board.bb update BOXP-N --lane Ready --assignee …` を使う（盤にカードが無い票は票の内容からカードを作り直す）。" ""
   "## 全部戻す" ""
   "先に runner の `CODEX_TASK_BOARD_ARCHIVE=off` にして退避を止め、`YYYY-MM.md` のカード行のうち盤にまだ無い行だけを盤の `## Archive` の末尾へ貼り戻す（二重にしない）。" ""])

(defn archived-done-lines
  "Card lines of `id` in the archive files that are done (for the runner's
  dependency check). Reads only the month files."
  [vault id]
  (let [dir (fs/path vault "Boards" archive-dir-name)]
    (if-not (fs/directory? dir)
      []
      (vec (for [f (sort (map str (fs/glob dir "[0-9][0-9][0-9][0-9]-[0-9][0-9].md")))
                 line (str/split-lines (slurp f))
                 :when (and (card-line? line) (= id (ticket-id line)) (checked? line) (= "done" (attr line "status")))]
             line)))))

(defn summary [lines new-lines {:keys [move skipped cutoff]}]
  (let [bytes #(count (.getBytes (str (str/join "\n" %) "\n") "UTF-8"))]
    {:cutoff cutoff
     :moved (count move)
     :moved-by-month (into (sorted-map) (frequencies (map :month move)))
     :skipped (into (sorted-map) (frequencies (map :reason skipped)))
     :report (vec (for [s skipped :when (not= :retained (:reason s))]
                    (cond-> {:id (:id s) :section (:section s) :reason (:reason s) :status (attr (:line s) "status")}
                      (nil? (:id s)) (assoc :text (subs (:line s) 0 (min 80 (count (:line s))))))))
     :before {:lines (count lines) :bytes (bytes lines)}
     :after {:lines (count new-lines) :bytes (bytes new-lines)}}))

;; ---- read-only CLI -------------------------------------------------------

(defn read-fm [vault id]
  (let [f (fs/path vault "Tickets" (str id ".md"))]
    (when (fs/exists? f)
      (let [ls (str/split-lines (slurp (str f)))]
        (when (= "---" (first ls))
          (into {} (keep #(when-let [[_ k v] (re-matches #"([A-Za-z0-9_-]+):\s*(.*)" %)] [(keyword k) (str/trim v)])
                         (take-while #(not= "---" %) (rest ls)))))))))

(defn -main [& args]
  (let [[cmd & rest-args] args
        opts (into {} (map (fn [[k v]] [k v]) (partition 2 rest-args)))
        vault (or (get opts "--vault") (System/getenv "CODEX_TASK_BOARD_VAULT"))]
    (when-not (and (= "plan" cmd) vault)
      (binding [*out* *err*] (println "usage: bb board_archive.bb plan --vault V [--today YYYY-MM-DD] [--retain-days N]"))
      (System/exit 2))
    (let [lines (vec (str/split (slurp (str (fs/path vault "Boards" "Task Board.md"))) #"\n" -1))
          lines (if (= "" (peek lines)) (pop lines) lines)
          p (plan lines {:today (or (get opts "--today") (str (java.time.LocalDate/now java.time.ZoneOffset/UTC)))
                         :retain (retain-days (or (get opts "--retain-days") (System/getenv "CODEX_TASK_BOARD_ARCHIVE_RETAIN_DAYS")))}
                  #(read-fm vault %))]
      (prn (summary lines (plan-board lines p) p)))))

(when (= *file* (System/getProperty "babashka.file")) (apply -main *command-line-args*))
