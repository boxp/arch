#!/usr/bin/env bb
;; BOXP-1209: run the check of the current-spec index once a day and tell the Owner when it grows.
;; The rules are in the vault note Projects/spec-index-watch/spec.md. Summary:
;;   - the problems are exactly those of `spec_index.bb check` (the same function); the vault is only read
;;   - notify only when a line appears that the previous record did not have
;;   - while the notice ticket is open, append to it; otherwise create one Backlog card for boxp
;;     (no agent is started)
;;   - write the record only after the check and the notice both succeeded
;;
;;   bb spec_index_watch.bb tick     (Codex cron job `spec-index-watch`, :runner "command")
;;
;; Environment: CODEX_TASK_BOARD_VAULT, SPEC_INDEX_WATCH_STATE, TASK_BOARD_HELPER.
(require '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.string :as str]
         '[clojure.edn :as edn] '[cheshire.core :as json])

(def here (str (fs/parent (fs/absolutize *file*))))
(load-file (str (fs/path here "spec_index.bb")))

(defn env [k d] (let [v (System/getenv k)] (if (str/blank? v) d v)))
(defn vault [] (env "CODEX_TASK_BOARD_VAULT" "/home/boxp/Documents/obsidian-headless/BOXP"))
(defn state-path [] (env "SPEC_INDEX_WATCH_STATE"
                         (str (fs/path (System/getProperty "user.home") ".codex-task-board" "spec-index-watch" "state.edn"))))
(defn helper [] (env "TASK_BOARD_HELPER"
                     (str (fs/path (System/getProperty "user.home") ".claude/skills/obsidian-task-board/bin/task-board.bb"))))

(defn read-record []
  (let [p (state-path)]
    (if (fs/exists? p) (edn/read-string (slurp p)) {:problems []})))

(defn write-record! [record]
  (let [p (state-path) tmp (str p ".tmp")]
    (fs/create-dirs (fs/parent p))
    (spit tmp (pr-str record))
    (fs/move tmp p {:replace-existing true :atomic-move true})))

(defn ticket-open?
  "The ticket file exists and its status is not done."
  [id]
  (when-let [[_ n] (re-matches #"BOXP-(\d+)" (str id))]
    (let [path (fs/path (vault) "Tickets" (str "BOXP-" n ".md"))]
      (and (fs/exists? path)
           (not= "done" (some-> (spec-index/frontmatter path) (get "status") str/lower-case))))))

(defn sh! [& args]
  (let [r @(p/process (vec args) {:out :string :err :string})]
    (when-not (zero? (:exit r))
      (throw (ex-info (str "failed: " (first (rest args)) " " (str/trim (:err r))) {})))
    (:out r)))

(defn bullets [lines] (str/join "\n" (map #(str "- " %) lines)))

(defn notify!
  "Tell the Owner about the new lines. Returns the id of the notice ticket."
  [notice new-lines current]
  (if (ticket-open? notice)
    (do (sh! "bb" (helper) "append-note" notice "--vault" (vault) "--source" "spec-index-watch"
             "--note" (str "現行仕様索引の食い違いが増えました（いま " (count current) " 件）。新しい行:\n"
                           (bullets new-lines)))
        notice)
    (let [body (fs/create-temp-file {:prefix "spec-index-watch-" :suffix ".md"})]
      (try
        (spit (str body)
              (str "`bb /opt/codex-workspace/task-board/spec_index.bb check --vault " (vault) "` の結果です。\n\n"
                   "### 前回の検査に無かった行（" (count new-lines) " 件）\n\n" (bullets new-lines) "\n\n"
                   "### いまの全件（" (count current) " 件）\n\n" (bullets current) "\n\n"
                   "直し方は Projects/lean-spec-driven-testing/standard.md と Projects/spec-index-watch/spec.md。"
                   "未配備の案や履歴を機械的に現行扱いせず、1 件ずつ配備を確かめてから索引と印を直してください。\n"))
        (-> (sh! "bb" (helper) "create" "--vault" (vault)
                 "--title" (str "現行仕様索引の食い違いが増えました（" (count current) " 件）")
                 "--lane" "Backlog" "--assignee" "boxp" "--priority" "medium" "--repo" "boxp/arch" "--json"
                 "--summary" "毎日の spec_index.bb check で、前回に無かった食い違いが見つかりました。"
                 "--context-file" (str body))
            (json/parse-string true)
            :id)
        (finally (fs/delete-if-exists body))))))

(defn tick! []
  (when-not (fs/directory? (vault))
    (throw (ex-info (str "vault not found: " (vault)) {})))
  (let [record (read-record)
        current (vec (sort (distinct (spec-index/problems (vault)))))
        seen (set (:problems record))
        new-lines (vec (remove seen current))
        notice (if (seq new-lines) (notify! (:notice record) new-lines current) (:notice record))]
    (write-record! (cond-> {:checked-at (str (java.time.Instant/now)) :problems current}
                     notice (assoc :notice notice)))
    (println (str "spec-index-watch: " (count current) " problem(s), " (count new-lines) " new"
                  (when (seq new-lines) (str ", told in " notice))))))

(let [[command] *command-line-args*]
  (if (= "tick" command)
    (try (tick!)
         (catch Exception e
           (binding [*out* *err*] (println "spec-index-watch:" (ex-message e)))
           (System/exit 1)))
    (do (binding [*out* *err*] (println "usage: spec_index_watch.bb tick"))
        (System/exit 1))))
