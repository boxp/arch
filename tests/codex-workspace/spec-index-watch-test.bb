#!/usr/bin/env bb
;; BOXP-1209: the daily check of the current-spec index (spec_index_watch.bb).
;; The expected results come from the examples in the vault note
;; Projects/spec-index-watch/spec.md ("例"), not from the script:
;;   - notify only when a problem line appears that the previous record did not have
;;   - append to the notice ticket while it is open, otherwise create one Backlog card for boxp
;;   - write the record only after the check and the notice both succeeded
;;   - the first run counts as "previously none"; a missing vault changes nothing
(require '[clojure.test :refer [deftest is testing run-tests]] '[clojure.string :as str]
         '[clojure.edn :as edn] '[babashka.fs :as fs] '[babashka.process :as p])

(def module "docker/codex-workspace/task-board/spec_index_watch.bb")
(def tmp (str (fs/create-temp-dir {:dir (or (System/getenv "TMPDIR") "/tmp") :prefix "spec-index-watch-test-"})))

(defn note! [vault rel front body]
  (let [path (fs/path vault rel)]
    (fs/create-dirs (fs/parent path))
    (spit (str path)
          (str (when front (str "---\n" (str/join "\n" (map (fn [[k v]] (str k ": " v)) front)) "\n---\n"))
               body "\n"))))

(defn vault!
  "A consistent vault with one feature `budget`."
  [dir]
  (let [vault (str (fs/path dir "vault"))]
    (note! vault "Projects/spec-index.md" nil "# 索引\n\n- budget :: [[Projects/budget/spec]] — 予算\n")
    (note! vault "Projects/budget/spec.md" {"spec_feature" "budget" "spec_status" "current"} "# 現行")
    vault))

(def problem-a "Projects/a/spec.md: marked current for a, but the index does not list that feature")
(def problem-c "Projects/c/spec.md: marked current for c, but the index does not list that feature")
(defn add-a! [vault] (note! vault "Projects/a/spec.md" {"spec_feature" "a" "spec_status" "current"} "# a"))
(defn add-c! [vault] (note! vault "Projects/c/spec.md" {"spec_feature" "c" "spec_status" "current"} "# c"))

(defn helper!
  "A stand-in for task-board.bb: it records its arguments (and the text of --context-file, which the caller deletes), and `create` writes the ticket file
  (status backlog) and prints its id. SPEC_INDEX_WATCH_TEST_FAIL=1 makes it fail."
  [dir]
  (let [path (str (fs/path dir "helper.bb"))]
    (spit path
          (str "(require '[babashka.fs :as fs] '[clojure.string :as str])\n"
               "(def args (let [a (vec *command-line-args*) c (second (drop-while #(not= \"--context-file\" %) a))] (cond-> a c (conj \"--context-body\" (slurp c)))))\n"
               "(spit " (pr-str (str (fs/path dir "calls.edn"))) " (str (pr-str (vec args)) \"\\n\") :append true)\n"
               "(when (= \"1\" (System/getenv \"SPEC_INDEX_WATCH_TEST_FAIL\")) (System/exit 1))\n"
               "(defn arg [f] (second (drop-while #(not= f %) args)))\n"
               "(when (= \"create\" (first args))\n"
               "  (let [n (inc (count (fs/glob (fs/path (arg \"--vault\") \"Tickets\") \"*.md\")))\n"
               "        id (str \"BOXP-\" (+ 900 n))]\n"
               "    (fs/create-dirs (fs/path (arg \"--vault\") \"Tickets\"))\n"
               "    (spit (str (fs/path (arg \"--vault\") \"Tickets\" (str id \".md\"))) \"---\\nstatus: backlog\\n---\\n\")\n"
               "    (println (str \"{\\\"id\\\":\\\"\" id \"\\\"}\"))))\n"))
    path))

(defn setup [name]
  (let [dir (str (fs/path tmp name))]
    (fs/create-dirs dir)
    {:dir dir :vault (vault! dir) :helper (helper! dir) :state (str (fs/path dir "state" "state.edn"))}))

(defn tick [{:keys [vault helper state]} & {:keys [fail]}]
  @(p/process ["bb" module "tick"]
              {:out :string :err :string
               :extra-env {"CODEX_TASK_BOARD_VAULT" vault "TASK_BOARD_HELPER" helper
                           "SPEC_INDEX_WATCH_STATE" state "SPEC_INDEX_WATCH_TEST_FAIL" (if fail "1" "0")}}))

(defn calls [{:keys [dir]}]
  (let [f (fs/path dir "calls.edn")]
    (if (fs/exists? f) (mapv edn/read-string (str/split-lines (slurp (str f)))) [])))
(defn record [{:keys [state]}] (when (fs/exists? state) (edn/read-string (slurp state))))
(defn arg [call flag] (second (drop-while #(not= flag %) call)))
(defn body-of [call]
  (str (arg call "--note") (arg call "--context-body") (arg call "--summary")))

(deftest first-run-without-problems-is-quiet
  (let [s (setup "first-ok")
        r (tick s)]
    (is (zero? (:exit r)) (str (:out r) (:err r)))
    (is (empty? (calls s)) "nothing to tell")
    (is (= [] (:problems (record s))) "the record is written: 0 lines")))

(deftest first-run-with-problems-creates-one-backlog-card
  (let [s (setup "first-problems")]
    (add-a! (:vault s)) (add-c! (:vault s))
    (let [r (tick s) [c & more] (calls s)]
      (is (zero? (:exit r)) (str (:out r) (:err r)))
      (is (empty? more) "exactly one call")
      (is (= "create" (first c)))
      (is (= "Backlog" (arg c "--lane")) "no agent is started")
      (is (= "boxp" (arg c "--assignee")))
      (is (= "boxp/arch" (arg c "--repo")))
      (is (str/includes? (body-of c) problem-a))
      (is (str/includes? (body-of c) problem-c))
      (is (= [problem-a problem-c] (:problems (record s))))
      (is (= "BOXP-901" (:notice (record s)))))))

(deftest unchanged-or-fewer-lines-are-quiet
  (let [s (setup "same")]
    (add-a! (:vault s)) (add-c! (:vault s))
    (tick s)
    (let [n (count (calls s))]
      (testing "the same lines again"
        (is (zero? (:exit (tick s))))
        (is (= n (count (calls s)))))
      (testing "a line went away"
        (fs/delete (fs/path (:vault s) "Projects/c/spec.md"))
        (is (zero? (:exit (tick s))))
        (is (= n (count (calls s))))
        (is (= [problem-a] (:problems (record s))))
        (is (= "BOXP-901" (:notice (record s))) "the notice ticket is kept")))))

(deftest a-new-line-goes-to-the-open-notice-ticket
  (let [s (setup "append")]
    (add-a! (:vault s))
    (tick s)
    (add-c! (:vault s))
    (let [r (tick s) c (last (calls s))]
      (is (zero? (:exit r)) (str (:out r) (:err r)))
      (is (= 2 (count (calls s))))
      (is (= ["append-note" "BOXP-901"] (take 2 c)))
      (is (str/includes? (body-of c) problem-c) "the new line is written")
      (is (not (str/includes? (arg c "--note") (str "新しい行: " problem-a))) "the old line is not new")
      (is (= "BOXP-901" (:notice (record s))))
      (is (= [problem-a problem-c] (:problems (record s)))))))

(deftest a-done-or-missing-notice-ticket-means-a-new-card
  (let [s (setup "done")]
    (add-a! (:vault s))
    (tick s)
    (spit (str (fs/path (:vault s) "Tickets" "BOXP-901.md")) "---\nstatus: done\n---\n")
    (add-c! (:vault s))
    (let [r (tick s) c (last (calls s))]
      (is (zero? (:exit r)) (str (:out r) (:err r)))
      (is (= "create" (first c)))
      (is (str/includes? (body-of c) problem-c))
      (is (= "BOXP-902" (:notice (record s))))))
  (let [s (setup "missing-ticket")]
    (add-a! (:vault s))
    (tick s)
    (fs/delete (fs/path (:vault s) "Tickets" "BOXP-901.md"))
    (add-c! (:vault s))
    (tick s)
    (is (= "create" (first (last (calls s)))))))

(deftest a-missing-index-is-a-new-line
  (let [s (setup "no-index")]
    (add-a! (:vault s))
    (tick s)
    (fs/delete (fs/path (:vault s) "Projects/spec-index.md"))
    (fs/delete (fs/path (:vault s) "Tickets" "BOXP-901.md"))
    (let [r (tick s) c (last (calls s))]
      (is (zero? (:exit r)))
      (is (= "create" (first c)))
      (is (str/includes? (body-of c) "the index is missing")))))

(deftest a-failed-notice-keeps-the-record
  (let [s (setup "fail")]
    (add-a! (:vault s))
    (tick s)
    (let [before (record s)]
      (add-c! (:vault s))
      (let [r (tick s :fail true)]
        (is (= 1 (:exit r)))
        (is (= before (record s)) "the record is unchanged, so the next tick tells again"))
      (tick s)
      (is (str/includes? (body-of (last (calls s))) problem-c)))))

(deftest a-missing-vault-changes-nothing
  (let [s (assoc (setup "no-vault") :vault (str (fs/path tmp "no-such-vault")))
        r (tick s)]
    (is (= 1 (:exit r)))
    (is (empty? (calls s)))
    (is (nil? (record s)))))

(deftest the-vault-is-not-written
  (let [s (setup "read-only")]
    (add-a! (:vault s))
    (let [snapshot (fn [] (into {} (for [f (fs/glob (:vault s) "Projects/**.md")] [(str f) (slurp (str f))])))
          before (snapshot)]
      (tick s)
      (is (= before (snapshot)) "the index and the marks are left as they are"))))

(let [{:keys [fail error]} (run-tests)]
  (fs/delete-tree tmp)
  (System/exit (if (zero? (+ fail error)) 0 1)))
