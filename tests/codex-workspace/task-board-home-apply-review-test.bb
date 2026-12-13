(require '[clojure.test :refer [deftest is run-tests]] '[cheshire.core :as json])
(System/setProperty "babashka.file" "/tmp/load-runner.bb")
(load-file "docker/codex-workspace/task-board/task_board_runner.bb")
(load-file "docker/codex-workspace/task-board/home_apply.bb")
(def anchor {:sha (apply str (repeat 64 "a")) :kind "md" :index 0})
(def add {:op_id "review001" :op "review-add" :path "Projects/a.md" :text "確認" :anchor anchor})
(deftest contract
  (is (nil? (home-apply/validate add)))
  (is (= :rejected (:result (home-apply/validate (assoc add :path "../a.md")))))
  (is (= :rejected (:result (home-apply/validate (assoc-in add [:anchor :index] -1)))))
  (let [created (home-apply/review [] add)
        lines (:lines created)
        row (json/parse-string (first (filter #(clojure.string/starts-with? % "{") lines)) true)]
    (is (= [1 1 "draft" "確認"] ((juxt :id :rev :state :text) row)))
    (is (= :conflict (:result (home-apply/review lines (assoc add :op "review-state" :op_id "review002" :id 1 :rev 2 :state "resolved")))))
    (let [out (home-apply/review lines (assoc add :op "review-state" :op_id "review003" :id 1 :rev 1 :state "resolved"))]
      (is (= :applied (:result out)))
      (is (= :conflict (:result (home-apply/review (:lines out) (assoc add :op "review-edit" :op_id "review004" :id 1 :rev 2))))))))
(deftest model-enumeration
  (doseq [line (clojure.string/split-lines (slurp "tests/codex-workspace/review-model/enumeration.txt"))]
    (let [[s a expected] (map #(last (clojure.string/split % #"\.")) (clojure.string/split line #" "))
          row {:id 1 :rev 1 :state s :text "x" :anchor anchor :ops []}
          request (case a
                    "edit" (assoc add :op "review-edit" :id 1 :rev 1)
                    "resolve" (assoc add :op "review-state" :id 1 :rev 1 :state "resolved")
                    "withdraw" (assoc add :op "review-state" :id 1 :rev 1 :state "withdrawn")
                    "reopen" (assoc add :op "review-state" :id 1 :rev 1 :state "draft")
                    nil)
          out (when request (home-apply/review [(json/generate-string row)] request))
          actual (if (:lines out) (:state (json/parse-string (first (:lines out)) true)) s)]
      (is (= expected actual) line))))

(deftest actual-writes
  (let [dir (str (babashka.fs/path (or (System/getenv "REVIEW_TEST_TMP") (System/getProperty "java.io.tmpdir")) (str (random-uuid))))
        source (babashka.fs/path dir "Projects" "a.md")
        target (babashka.fs/path dir "Reviews" "Projects" "a.md.review.md")]
    (babashka.fs/create-dirs (babashka.fs/parent source))
    (spit (str source) "原本")
    (with-redefs [vault (constantly dir)]
      (let [env (home-apply-env "0123456789abcdef" (str (babashka.fs/path dir "ledger" "ops.jsonl")))
            h (home-apply/handler env)
            post (fn [r] (json/parse-string (:body (h {:request-method :post :uri "/apply" :headers {"authorization" "Bearer 0123456789abcdef"} :body (java.io.ByteArrayInputStream. (.getBytes (json/generate-string r) "UTF-8"))})) true))]
        (is (= "applied" (:result (post add))))
        (is (= "原本" (slurp (str source))))
        (is (= 1 (count (filter #(clojure.string/starts-with? % "{") (clojure.string/split-lines (slurp (str target)))))))
        (is (true? (:replayed (post add))))
        (babashka.fs/delete-tree (babashka.fs/path dir "ledger"))
        (is (= "applied" (:result (post add))))
        (is (= 1 (count (filter #(clojure.string/starts-with? % "{") (clojure.string/split-lines (slurp (str target)))))))))))

(deftest path-and-race
  (let [dir (str (babashka.fs/path (or (System/getenv "REVIEW_TEST_TMP") (System/getProperty "java.io.tmpdir")) (str (random-uuid))))
        proj (babashka.fs/path dir "Projects")
        src (babashka.fs/path proj "a.md")
        target (babashka.fs/path dir "Reviews" "Projects" "a.md.review.md")]
    (babashka.fs/create-dirs proj)
    (spit (str src) "untouched")
    (with-redefs [vault (constantly dir)]
      (let [env (home-apply-env "0123456789abcdef" (str (babashka.fs/path dir "ledger" "ops.jsonl")))
            h (home-apply/handler env)
            post (fn [r] (json/parse-string (:body (h {:request-method :post :uri "/apply" :headers {"authorization" "Bearer 0123456789abcdef"} :body (java.io.ByteArrayInputStream. (.getBytes (json/generate-string r) "UTF-8"))})) true))
            results (doall (map deref (for [n (range 8)] (future (post (assoc add :op_id (format "parallel%02d" n)))))))]
        (is (every? #(= "applied" (:result %)) results))
        (let [rows (map #(json/parse-string % true) (filter #(clojure.string/starts-with? % "{") (clojure.string/split-lines (slurp (str target)))))]
          (is (= (set (range 1 9)) (set (map :id rows)))))
        (is (= "untouched" (slurp (str src))))
        (let [copy (babashka.fs/path (babashka.fs/parent target) "a.md.review (Conflicted copy).md")]
          (spit (str copy) "別端末")
          (is (= "applied" (:result (post (assoc add :op_id "addcopy01")))))
          (is (= "held" (:result (post (assoc add :op "review-edit" :id 1 :rev 1 :op_id "editcopy01")))))
          (is (= "held" (:result (post (assoc add :op "review-state" :id 1 :rev 1 :state "resolved" :op_id "statecopy01")))))
          (babashka.fs/delete copy))
        (babashka.fs/delete target)
        (babashka.fs/create-sym-link target src)
        (is (= "bad_path" (:reason (post (assoc add :op_id "symlink001")))))
        (is (= "untouched" (slurp (str src))))
        (babashka.fs/delete target)
        (spit (str target) "人のノート")
        (is (= "invalid_review" (:reason (post (assoc add :op_id "unknown001")))))
        (is (= "人のノート" (slurp (str target))))))))

(let [r (run-tests)] (when (pos? (+ (:fail r) (:error r))) (System/exit 1)))
