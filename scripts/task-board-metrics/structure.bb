#!/usr/bin/env bb
;; Read forms without evaluating runner code. Supply files in load order.
(require '[babashka.fs :as fs]
         '[clojure.set :as set]
         '[clojure.string :as str]
         '[clojure.walk :as walk]
         '[edamame.core :as e])

(def base "docker/codex-workspace/task-board/")
(def parts (str base "runner"))
(def paths (or (seq *command-line-args*)
               (cons (str base "task_board_runner.bb")
                     (when (fs/exists? parts)
                       (sort (map str (fs/glob parts "**.bb")))))))
(defn symbols [form]
  (let [found (volatile! #{})]
    (walk/postwalk (fn [x] (when (symbol? x) (vswap! found conj x)) x) form)
    @found))

(defn read-source [path]
  (let [src (slurp path)]
    {:file path :lines (count (str/split-lines src))
     :forms (e/parse-string-all src {:all true :auto-resolve {:current 'user}
                                    :readers (fn [_] identity) :features #{:bb :clj}
                                    :read-cond :allow})}))

(def sources (mapv read-source paths))
(defn definition? [f]
  (and (seq? f) (#{'defn 'defn- 'def 'defonce 'defmacro} (first f)) (symbol? (second f))))
(def defs
  (vec (for [{:keys [file forms]} sources
             f forms :when (definition? f)
             :let [{:keys [row end-row]} (meta f)]]
         {:file file :kind (first f) :name (second f) :row row
          :lines (inc (- end-row row)) :syms (disj (symbols (drop 2 f)) (second f))})))
(def names (set (map :name defs)))
(def by-name (into {} (map (juxt :name identity) defs)))
(def order (zipmap (map :name defs) (range)))
(def fns (filter #(#{'defn 'defn-} (:kind %)) defs))

(defn reach [roots skip]
  (loop [seen #{} todo (vec roots)]
    (if-let [n (peek todo)]
      (if (or (seen n) (skip n) (not (names n)))
        (recur seen (pop todo))
        (recur (conj seen n) (into (pop todo) (filter names (:syms (by-name n))))))
      seen)))

(def roots (into #{} (mapcat symbols)
                 (remove #(or (definition? %) (and (seq? %) (= 'declare (first %))))
                         (mapcat :forms sources))))
(def reachable (reach roots #{}))
(defn effect? [d]
  (some (fn [s]
          (or ('#{spit slurp println print prn System/getenv System/exit System/currentTimeMillis shell sh Thread/sleep} s)
              (#{"fs" "p" "io"} (namespace s))
              (and (namespace s) (str/starts-with? (namespace s) "java"))
              (str/ends-with? (name s) "!")))
        (:syms d)))
(def effects
  (loop [v (set (map :name (filter effect? defs)))]
    (let [n (into v (for [d defs :when (some v (:syms d))] (:name d)))]
      (if (= n v) v (recur n)))))

(prn {:file-lines (mapv (juxt :file :lines) sources)
      :max-file-lines (apply max (map :lines sources))
      :definitions (count defs) :functions (count fns)
      :process-card-reachable (count (reach ['process-card-inner!] #{}))
      :unreachable (sort (set/difference names reachable))
      :test-only (sort (set/difference reachable (reach roots '#{run-tests! run-tests*!})))
      :function-lines (reduce + (map :lines fns))
      :pure-function-lines (reduce + (map :lines (remove (comp effects :name) fns)))
      :forward-references (count (for [d fns s (:syms d)
                                       :when (and (names s) (> (order s) (order (:name d))))]
                                   s))
      :declares (count (filter #(and (seq? %) (= 'declare (first %))) (mapcat :forms sources)))
      :longest-functions (mapv #(select-keys % [:name :file :row :lines])
                               (take 15 (sort-by (comp - :lines) fns)))})
