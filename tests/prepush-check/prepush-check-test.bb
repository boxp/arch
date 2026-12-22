#!/usr/bin/env bb
;; BOXP-1379: scripts/prepush-check の判定。期待値は仕様
;; (vault Projects/local-first-dev-cycle/spec.md) の規則と例 E1-E15 から書いた。
;; 一時の git リポジトリと合成の検査だけを使い、ネットワークには接続しない。
(require '[babashka.fs :as fs] '[babashka.process :as p] '[cheshire.core :as json]
         '[clojure.string :as str] '[clojure.test :refer [deftest is run-tests testing]])

(def script (str (fs/canonicalize (fs/path (fs/parent *file*) "../../scripts/prepush-check"))))

(def workflow "on:
  pull_request:
    paths:
      - src/**
      - '!src/skip.txt'
jobs:
  j:
    steps:
      - uses: acme/act@0123
      - name: good
        run: echo ran-good >> \"$MARK\"
      - name: bad
        run: |
          echo ran-bad >> \"$MARK\"
          echo TOKEN=supersecret
          exit 1
      - name: gone
        run: no-such-command-xyz
      - name: slow
        run: sleep 20
      - name: ver
        run: \"true\"
        env:
          TOOL_VERSION: 1.2.3
")

(defn sh [dir & args]
  (apply p/shell {:dir dir :out :string :err :string
                  :extra-env {"GIT_CONFIG_GLOBAL" "/dev/null" "GIT_AUTHOR_NAME" "t" "GIT_AUTHOR_EMAIL" "t@example.invalid"
                              "GIT_COMMITTER_NAME" "t" "GIT_COMMITTER_EMAIL" "t@example.invalid"}} args))

(defn step [id name & {:as more}] (merge {:id id :ci {:file ".github/workflows/w.yaml" :job "j" :step name}} more))

(defn run-with
  "checks の表で一時リポジトリを作り、change を変更して入口を実行する。"
  [{:keys [checks heavy change dirty args commit? path]
    :or {change ["src/a.txt"] commit? true args []}}]
  (fs/with-temp-dir [d {}]
    (let [repo (str (fs/create-dirs (fs/path d "repo"))) mark (str (fs/path d "mark")) log (str (fs/path d "runs.jsonl"))]
      (fs/create-dirs (fs/path repo ".github/workflows"))
      (fs/create-dirs (fs/path repo "scripts"))
      (fs/create-dirs (fs/path repo "src"))
      (spit (str repo "/.github/workflows/w.yaml") workflow)
      (spit (str repo "/scripts/prepush-check.edn") (pr-str {:checks checks :heavy (or heavy [])}))
      (sh repo "git init -q -b main") (sh repo "git add -A") (sh repo "git commit -qm base")
      (sh repo "git update-ref refs/remotes/origin/main HEAD") (sh repo "git checkout -qb topic")
      (when commit?
        (doseq [f change] (fs/create-dirs (fs/parent (fs/path repo f))) (spit (str repo "/" f) "x"))
        (sh repo "git add -A") (sh repo "git commit -qm change"))
      (when dirty (spit (str repo "/" dirty) "y"))
      (let [r (apply p/shell {:dir repo :out :string :err :string :continue true
                              :extra-env (cond-> {"MARK" mark "PREPUSH_LOG" log}
                                           path (assoc "PATH" path))}
                     (str (fs/which "bb")) script args)]
        (assoc r :all (str (:out r) (:err r))
               :summary (or (second (str/split (:out r) #"(?m)^### push 前ローカル検証$")) "")
               :marks (if (fs/exists? mark) (str/split-lines (slurp mark)) [])
               :log (when (fs/exists? log) (mapv #(json/parse-string % true) (str/split-lines (slurp log)))))))))

(def good (step "good" "good"))
(def bad (step "bad" "bad"))
(def no-tool (step "needs-tool" "good" :tools {"zzz-tool" {:via :aqua}}))

(deftest exit-codes
  (testing "E1" (let [r (run-with {:checks [good]})]
                  (is (= 0 (:exit r)) (:all r)) (is (= ["ran-good"] (:marks r))) (is (str/includes? (:summary r) "exit 0"))))
  (testing "E2 残りも走る" (let [r (run-with {:checks [bad good]})]
                        (is (= 1 (:exit r))) (is (= #{"ran-bad" "ran-good"} (set (:marks r))))))
  (testing "E3" (let [r (run-with {:checks [no-tool good] :path "/usr/bin:/bin"})]
                  (is (= 3 (:exit r)) (:all r)) (is (= ["ran-good"] (:marks r))) (is (str/includes? (:all r) "zzz-tool"))
                  (is (str/includes? (:summary r) "needs-tool")) (is (not (re-find #"結果: 合格" (:summary r))))))
  (testing "E4" (let [r (run-with {:checks [no-tool bad] :path "/usr/bin:/bin"})]
                  (is (= 1 (:exit r))) (is (str/includes? (:summary r) "needs-tool")) (is (str/includes? (:summary r) "bad"))))
  (testing "E15" (is (= 3 (:exit (run-with {:checks [(step "gone" "gone")]})))))
  (testing "E11" (is (= 3 (:exit (run-with {:checks [(step "slow" "slow" :timeout 1)]}))))))

(deftest preconditions
  (testing "E5 変更・未追跡" (doseq [f ["src/a.txt" "new.txt"]]
                         (let [r (run-with {:checks [good] :dirty f})] (is (= 2 (:exit r))) (is (= [] (:marks r))))))
  (testing "E6" (let [r (run-with {:checks [good] :dirty "new.txt" :args ["--allow-dirty"]})]
                  (is (= 0 (:exit r))) (is (str/includes? (:summary r) "未コミットの変更を含む"))))
  (testing "E7" (let [r (run-with {:checks [good] :commit? false})] (is (= 2 (:exit r))) (is (= [] (:marks r)))))
  (testing "知らない引数・無い base" (is (= 2 (:exit (run-with {:checks [good] :args ["--nope"]}))))
           (is (= 2 (:exit (run-with {:checks [good] :args ["--base" "no/such"]}))))))

(deftest scope
  (testing "E8" (let [r (run-with {:checks [(step "w" "bad" :when {:workflow-paths ".github/workflows/w.yaml"}) good] :change ["docs/a.md"]})]
                  (is (= 0 (:exit r)) (:all r)) (is (= ["ran-good"] (:marks r))) (is (re-find #"対象外.*w" (:summary r)))))
  (testing "当たれば走る" (is (= 1 (:exit (run-with {:checks [(step "w" "bad" :when {:workflow-paths ".github/workflows/w.yaml"})] :change ["src/deep/a.md"]})))))
  (testing "E14" (is (= [] (:marks (run-with {:checks [(step "w" "bad" :when {:workflow-paths ".github/workflows/w.yaml"})] :change ["src/skip.txt"]})))))
  (testing "変更ファイルだけ渡す・設定の変更で全件"
    (let [c (step "lint" "good" :cmd "printf '%s\\n' \"n=$#\" \"$@\" >> \"$MARK\"" :changed-args true :full-when ["lint.cfg"])]
      (is (= ["n=2" ":(literal)src/a.txt" ":(literal)src/b c.txt"] (:marks (run-with {:checks [c] :change ["src/a.txt" "src/b c.txt"]}))))
      (is (= ["n=0"] (:marks (run-with {:checks [c] :change ["src/a.txt" "lint.cfg"]})))))))

(deftest same-as-ci
  (testing "E9 step・action が無い" (doseq [c [(step "x" "renamed") {:id "x" :ci {:file ".github/workflows/w.yaml" :job "j" :uses "acme/other"} :cmd "true"}]]
                                (let [r (run-with {:checks [c]})] (is (= 3 (:exit r))) (is (str/includes? (:all r) "CI と不一致")))))
  (testing "action がある" (is (= 0 (:exit (run-with {:checks [{:id "x" :ci {:file ".github/workflows/w.yaml" :job "j" :uses "acme/act"} :cmd "true"}]})))))
  (testing "E10" (let [c (fn [v] (step "v" "good" :tools {"bash" {:via :path :version-cmd (str "echo " v) :ci-version [".github/workflows/w.yaml" "TOOL_VERSION: ([0-9.]+)"]}}))]
                   (is (= 0 (:exit (run-with {:checks [(c "1.2.3")]}))))
                   (is (= 3 (:exit (run-with {:checks [(c "1.2.30")]}))))
                   (is (= 3 (:exit (run-with {:checks [(c "1.2.4")]})))))))

(deftest heavy-and-summary
  (testing "E12" (let [h [{:id "big" :when {:paths ["src/**"]} :how "make big"} {:id "other" :when {:paths ["zzz/**"]} :how "no"}]
                       r (run-with {:checks [good] :heavy h})]
                   (is (= 0 (:exit r))) (is (str/includes? (:summary r) "big")) (is (str/includes? (:all r) "make big")) (is (not (str/includes? (:all r) "other")))))
  (testing "E13" (let [r (run-with {:checks [bad]})]
                   (is (str/includes? (:all r) "supersecret") "端末には出る") (is (not (str/includes? (:summary r) "supersecret")))
                   (is (not (str/includes? (pr-str (:log r)) "supersecret")))))
  (testing "記録" (let [e (first (:log (run-with {:checks [bad good]})))]
                  (is (= 1 (:exit e))) (is (= {:bad "fail" :good "pass"} (into {} (map (fn [c] [(keyword (:id c)) (:status c)]) (:checks e)))))
                  (is (= "topic" (:branch e))) (is (re-matches #"[0-9a-f]{40}" (:head e))))))

(deftest image-shim
  ;; 偽の aqua は本物（2.66.1 で確認）と同じく、設定に無い道具を PATH から探す。
  (let [d (str (fs/create-temp-dir)) bin (str (fs/create-dirs (fs/path d "bin")))
        shim (str (fs/canonicalize (fs/path (fs/parent *file*) "../../docker/codex-workspace/aqua-shim.sh")))
        put (fn [path body] (spit path body) (fs/set-posix-file-permissions path "rwxr-xr-x"))
        call (fn [tool] (p/shell {:out :string :err :string :in "" :continue true
                                  :extra-env {"PATH" (str bin ":" (System/getenv "PATH")) "D" d}}
                                 "timeout" "10" (str bin "/" tool) "a b"))]
    (put (str bin "/aqua") "#!/usr/bin/env bash
if [ \"$1\" = exec ]; then shift; fi
shift
t=\"$1\"; shift
p=\"$D/pkg/$t\"; [ -x \"$p\" ] || p=\"$(command -v \"$t\")\"
if [ $# -eq 0 ]; then echo \"$p\"; else exec \"$p\" \"$@\"; fi
")
    (fs/create-dirs (fs/path d "pkg"))
    (put (str d "/pkg/yq") "#!/usr/bin/env bash\necho \"real:$1\"\n")
    (doseq [t ["yq" "shfmt"]] (fs/create-sym-link (fs/path bin t) shim))
    (try
      (testing "設定にある道具は引数ごと渡す" (let [r (call "yq")] (is (= 0 (:exit r))) (is (= "real:a b\n" (:out r)))))
      (testing "E16" (let [r (call "shfmt")] (is (= 127 (:exit r))) (is (str/includes? (:err r) "shfmt"))))
      (finally (fs/delete-tree d)))))

(let [{:keys [fail error]} (run-tests)] (System/exit (if (zero? (+ fail error)) 0 1)))
