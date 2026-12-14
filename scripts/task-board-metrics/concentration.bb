#!/usr/bin/env bb
(require '[babashka.fs :as fs]
         '[babashka.process :refer [shell]]
         '[clojure.string :as str]
         '[edamame.core :as e])

(when (not= 2 (count *command-line-args*))
  (binding [*out* *err*]
    (println "usage: bb concentration.bb START END (UTC dates, end exclusive; clean tracked tree)"))
  (System/exit 2))

(defn midnight [date]
  (.toEpochSecond (.atStartOfDay (java.time.LocalDate/parse date) java.time.ZoneOffset/UTC)))
(def start (midnight (first *command-line-args*)))
(def end (midnight (second *command-line-args*)))
(when (>= start end) (throw (ex-info "invalid window" {})))

(def base "docker/codex-workspace/task-board/")
(def parts (str base "runner"))
(def paths (cons (str base "task_board_runner.bb")
                 (when (fs/exists? parts) (sort (map str (fs/glob parts "**.bb"))))))
(defn git [& args] (:out (apply shell {:out :string} "git" args)))
(when-not (str/blank? (git "status" "--porcelain" "--" (first paths) parts))
  (throw (ex-info "commit or use a clean checkout before blame" {})))

;; --line-porcelain repeats the metadata for each surviving source line.
(defn blame-rows [path]
  (loop [lines (str/split-lines (git "blame" "--line-porcelain" "HEAD" "--" path))
         sha nil time nil out []]
    (if-let [line (first lines)]
      (cond
        (re-find #"^[0-9a-f]{40} " line) (recur (rest lines) (subs line 0 40) nil out)
        (str/starts-with? line "committer-time ") (recur (rest lines) sha (parse-long (subs line 15)) out)
        (str/starts-with? line "\t") (recur (rest lines) sha time (conj out [sha time]))
        :else (recur (rest lines) sha time out))
      out)))

(defn measure [path]
  (let [forms (e/parse-string-all (slurp path) {:all true :auto-resolve {:current 'user}
                                               :readers (fn [_] identity) :features #{:bb :clj}
                                               :read-cond :allow})
        rows (blame-rows path)]
    (for [f forms :when (and (seq? f) (#{'defn 'defn-} (first f)))
          :let [m (meta f) selected (subvec rows (dec (:row m)) (:end-row m))
                commits (set (for [[sha t] selected :when (and (<= start t) (< t end))] sha))]]
      {:file path :name (second f) :commits (count commits)})))

(prn {:start (first *command-line-args*) :end (second *command-line-args*)
      :method :surviving-lines-git-blame
      :shallow (= "true" (str/trim (git "rev-parse" "--is-shallow-repository")))
      :top (take 20 (sort-by (juxt (comp - :commits) (comp str :name)) (mapcat measure paths)))})
