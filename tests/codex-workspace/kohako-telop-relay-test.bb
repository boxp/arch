#!/usr/bin/env bb
;; BOXP-944: kohako-telop の中継（docker/codex-workspace/kohako-telop/relay.bb）を偽の ssh・偽の runner で確かめる。
;; 期待値は vault crystal701-clock-spec §7.1（plan が :write の時だけ Hydrogen を起動し、結果を accept / fail で返す）。
(require '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.string :as str] '[clojure.test :refer [deftest is testing run-tests]])

(def script (str (fs/absolutize "docker/codex-workspace/kohako-telop/relay.bb")))

(defn sandbox
  "plan = 偽 golyat-4 が telop-plan に返す EDN、runner-exit = 偽 runner の終了コード"
  [plan runner-exit & [ssh-exit]]
  (let [d (str (fs/create-temp-dir))]
    (spit (str d "/ssh.sh")
          (str "#!/usr/bin/env bash\n"
               "echo \"$*\" >> " d "/ssh-calls\n"
               "if [[ \"$*\" == *telop-accept* ]]; then cat > " d "/accepted; echo '{:status :ok}'; exit 0; fi\n"
               "if [[ \"$*\" == *telop-fail* ]]; then echo '{:status :failed}'; exit 0; fi\n"
               "echo 'noise on stdout'\n"
               "echo '" plan "'\n"
               "exit " (or ssh-exit 0) "\n"))
    (spit (str d "/runner.sh")
          (str "#!/usr/bin/env bash\n"
               "echo \"$1 $CODEX_CRON_RUN_ID $CODEX_CRON_AGY_PRINT_TIMEOUT\" >> " d "/runner-calls\n"
               "cp " d "/root/prompt.md " d "/prompt-seen\n"
               "mkdir -p \"" d "/runs/$1/$CODEX_CRON_RUN_ID\"\n"
               "printf '見出し: 近況\\n1: Opusは作業中です。\\n' > \"" d "/runs/$1/$CODEX_CRON_RUN_ID/last-message.md\"\n"
               "exit " runner-exit "\n"))
    (doseq [f ["ssh.sh" "runner.sh"]] (fs/set-posix-file-permissions (str d "/" f) "rwx------"))
    {:d d :env {"KOHAKO_TELOP_SSH" (str d "/ssh.sh host") "KOHAKO_TELOP_REMOTE" "REMOTE"
                "KOHAKO_TELOP_RUNNER" (str d "/runner.sh") "KOHAKO_TELOP_ROOT" (str d "/root")
                "KOHAKO_TELOP_RUNS" (str d "/runs")}}))

(defn tick [s] @(p/process ["bb" script "tick"] {:extra-env (:env s) :out :string :err :string}))
(defn lines [s f] (let [x (str (:d s) "/" f)] (if (fs/exists? x) (str/split-lines (slurp x)) [])))

(deftest writes-only-when-planned
  (testing ":unchanged → Hydrogen を起動しない"
    (let [s (sandbox "{:action :unchanged}" 0) r (tick s)]
      (is (zero? (:exit r)) (:err r))
      (is (= ["host REMOTE telop-plan"] (lines s "ssh-calls")))
      (is (empty? (lines s "runner-calls")))))
  (doseq [a [":night" ":no-facts" ":gemini-guard"]]
    (let [s (sandbox (str "{:action " a "}") 0)]
      (tick s)
      (is (empty? (lines s "runner-calls")) a)))
  (testing ":write → 既存 runner で kohako-telop-write を起動し、出力を accept に渡す"
    (let [s (sandbox "{:action :write :prompt \"事実の紙\"}" 0) r (tick s)]
      (is (zero? (:exit r)) (:err r))
      (is (= "事実の紙" (slurp (str (:d s) "/prompt-seen"))))
      (is (re-matches #"kohako-telop-write \d{8}T\d{6}Z 4m" (first (lines s "runner-calls"))))
      (is (= ["host REMOTE telop-plan" "host REMOTE telop-accept"] (lines s "ssh-calls")))
      (is (= "見出し: 近況\n1: Opusは作業中です。\n" (slurp (str (:d s) "/accepted"))))))
  (testing "既定では vault の runs も探す（job に :output-root が無い時の run-codex-cron.sh の既定）"
    (let [s (sandbox "{:action :write :prompt \"p\"}" 0)
          s (-> s (update :env dissoc "KOHAKO_TELOP_RUNS")
                (assoc-in [:env "CODEX_TASK_BOARD_VAULT"] (str (:d s) "/vault")))]
      (spit (str (:d s) "/runner.sh")
            (str/replace (slurp (str (:d s) "/runner.sh")) (str (:d s) "/runs/") (str (:d s) "/vault/Infrastructure/Codex Cron/runs/")))
      (let [r (tick s)]
        (is (zero? (:exit r)) (:err r))
        (is (= ["host REMOTE telop-plan" "host REMOTE telop-accept"] (lines s "ssh-calls"))))))
  (testing "Hydrogen が失敗 → telop-fail"
    (let [s (sandbox "{:action :write :prompt \"p\"}" 3) r (tick s)]
      (is (zero? (:exit r)) (:err r))
      (is (= ["host REMOTE telop-plan" "host REMOTE telop-fail hydrogen-exit-3"] (lines s "ssh-calls")))))
  (testing "golyat-4 に届かない → 失敗で終わり、Hydrogen は起動しない"
    (let [s (sandbox "{:action :write :prompt \"p\"}" 0 255) r (tick s)]
      (is (= 1 (:exit r)))
      (is (empty? (lines s "runner-calls"))))))

(let [{:keys [fail error]} (run-tests)] (System/exit (if (zero? (+ fail error)) 0 1)))
