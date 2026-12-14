(require '[clojure.walk :as walk]
         '[clojure.set :as set]
         '[clojure.string :as str]
         '[clojure.edn :as edn]
         '[clojure.java.io :as io]
         '[edamame.core :as parser])
(import '[java.time LocalDate] '[java.time.temporal ChronoUnit])

(defn closure [graph roots]
  (loop [todo (seq roots) seen #{}]
    (if-let [x (first todo)]
      (if (seen x) (recur (next todo) seen)
          (recur (into (next todo) (get graph x)) (conj seen x)))
      seen)))

(defn classify [graph roots external self]
  (let [prod (closure graph roots)
        ext (closure graph external)
        own (closure graph self)]
    (into (sorted-map)
          (for [n (keys graph) :when (not (prod n))]
            [n (cond (and (ext n) (own n)) :both
                     (ext n) :external-only (own n) :self-only :else :unreferenced)]))))

(defn condition-status [{:keys [days evidence once] :as condition} today]
  (try
    (let [{:keys [verified-at from to by source confirmed]} evidence
          verified (LocalDate/parse verified-at)
          start (when days (LocalDate/parse from))
          end (when days (LocalDate/parse to))]
      (if (and (true? confirmed) (not (str/blank? by)) (not (str/blank? source))
               (not (.isAfter verified today))
               (or (and (true? once) (not (contains? condition :days)))
                   (<= (.between ChronoUnit/DAYS verified today) 7))
               (or (not (contains? condition :days))
                   (and (pos-int? days) (not (.isAfter start end)) (not (.isAfter end verified))
                        (<= (.between ChronoUnit/DAYS end today) 7)
                        (>= (.between ChronoUnit/DAYS start end) days))))
        :met :unknown))
    (catch Exception _ :unknown)))

(defn symbols-in [form]
  (->> (tree-seq coll? seq form) (filter symbol?) (map #(symbol (name %))) set))

(defn forms [file]
  (parser/parse-string-all (slurp file) {:all true :read-cond :allow :features #{:bb :clj} :auto-resolve {:current (quote user)}}))

(defn source-files []
  (let [dir (io/file "docker/codex-workspace/task-board")]
    (cons (io/file dir "task_board_runner.bb")
          (filter #(and (.isFile %) (str/ends-with? (.getName %) ".bb"))
                  (file-seq (io/file dir "runner"))))))

(defn test-files []
  (filter #(and (.isFile %) (re-find #"\.(bb|clj|sh|py)$" (.getName %)))
          (file-seq (io/file "tests/codex-workspace"))))

(defn test-refs [names self?]
  (let [pattern #"[A-Za-z0-9_*!?+<>=.$%&:/-]+"
        lookup (into {} (map (juxt str identity) names))]
    (into #{} (comp (filter #(= self? (str/includes? (str %) "/runner-selftest/")))
                    (mapcat #(re-seq pattern (slurp %)))
                    (keep #(lookup (subs % (inc (.lastIndexOf % "/"))))))
          (test-files))))

(defn single-definition? [target sources tests]
  ;; Count even strings and comments conservatively. A missing definition never qualifies.
  (let [literal (java.util.regex.Pattern/quote target)
        definition (re-pattern (str "(?m)^\\s*\\(def(?:n-?)?\\s+" literal "(?=\\s)"))]
    (and (= 1 (count (take 2 (mapcat #(re-seq (re-pattern literal) %) (concat sources tests)))))
         (boolean (some #(re-find definition %) sources)))))

(defn split-dispatch [top-level]
  ;; The CLI case is wrapped in a direct-execution guard.
  (let [tests (atom #{})
        prod (walk/postwalk
              (fn [form]
                (if (and (seq? form) (= 'case (first form)) (some #{"test"} form))
                  (let [v (vec form) i (.indexOf v "test")]
                    (swap! tests into (symbols-in (get v (inc i))))
                    (concat (subvec v 0 i) (subvec v (+ i 2))))
                  form))
              top-level)]
    [(symbols-in prod) @tests]))

(defn reachability-report []
  (let [fs (mapcat forms (source-files))
        definition? #(and (seq? %) (contains? '#{def defn defn- defmacro defonce} (first %)) (symbol? (second %)))
        definitions (filter definition? fs)
        graph (into {} (map (fn [f] [(second f) (symbols-in (drop 2 f))]) definitions))
        names (set (keys graph))
        harness #{'run-tests! 'run-tests*!}
        [roots test-branch] (split-dispatch (remove #(or (definition? %)
                                                         (and (seq? %) (= 'declare (first %)))) fs))
        self (set/union harness test-branch (test-refs names true))
        external (set/difference (test-refs names false) harness)
        result (apply dissoc (classify graph roots external self) harness)]
    (println "## CLI 静的到達性（削除の証明ではありません）")
    (println "名前一致による保守的な参照解析。動的参照・別名前空間・文字列経由は要個別確認。")
    (doseq [category [:unreferenced :external-only :self-only :both]]
      (let [items (sort (for [[n c] result :when (= c category)] n))]
        (println (str "- " (name category) " (" (count items) "): " (str/join ", " items)))))))

(defn retirement-report [path today]
  (println "## 期限付き互換コード（条件充足は削除許可ではありません）")
  (let [sources (delay (mapv slurp (source-files)))
        tests (delay (mapv slurp (test-files)))]
    (doseq [{:keys [target ticket conditions]} (edn/read-string (slurp path))]
      (let [statuses (mapv #(if (true? (:single-definition %))
                              (if (single-definition? target @sources @tests) :met :unknown)
                              (condition-status % today)) conditions)
            met? (and (seq conditions) (every? #{:met} statuses))]
        (println (str "### " target " — " (if met? "条件充足" "未確認") "（" ticket "）"))
        (doseq [[condition status] (map vector conditions statuses)]
          (println (str "- " (:description condition) " → " (if (= :met status) "確認済み" "未確認")
                        " / " (cond (:single-definition condition) "現行 runner とテストを検索"
                                    (:evidence condition) (pr-str (:evidence condition))
                                    :else "証拠未記録"))))))))

(when (= *file* (System/getProperty "babashka.file"))
  (case (first *command-line-args*)
    "reachability" (reachability-report)
    "retirements" (retirement-report "docker/codex-workspace/task-board/runner/retirements.edn" (LocalDate/now java.time.ZoneOffset/UTC))
    (throw (ex-info "usage: reachability | retirements" {}))))
