#!/usr/bin/env bb
;; BOXP-944: Crystal701 のコハコの便りの中継（仕様: vault crystal701-clock-spec §7.1）。
;; 判断・検査・保存は golyat-4 の crystal701（telop-plan / telop-accept / telop-fail）が行い、ここは中継だけ。
;; Hydrogen は既存の定期ジョブ経路 run-codex-cron.sh <kohako-telop-write>（runner agy）で起動する。
;; このスクリプト自身は agy を呼ばない（BOXP-630 CD-03）。
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.edn :as edn]
         '[clojure.string :as str])

(defn env [k default] (or (not-empty (System/getenv k)) default))

(def ssh (str/split (env "KOHAKO_TELOP_SSH" "ssh -o BatchMode=yes -o ConnectTimeout=10 boxp@192.168.10.107") #"\s+"))
(def remote (env "KOHAKO_TELOP_REMOTE" "CRYSTAL701_HOME=/home/boxp/crystal701 /home/boxp/crystal701/bin/bb -cp /home/boxp/crystal701/app/src -m crystal701.main"))
(def runner (env "KOHAKO_TELOP_RUNNER" "/opt/codex-workspace/cron/run-codex-cron.sh"))
(def job-id (env "KOHAKO_TELOP_JOB" "kohako-telop-write"))
(def root (env "KOHAKO_TELOP_ROOT" "/home/boxp/.codex-cron/kohako-telop"))
(def runs (env "KOHAKO_TELOP_RUNS" "/home/boxp/.codex-cron/runs"))
(def print-timeout (env "KOHAKO_TELOP_AGY_TIMEOUT" "4m"))

(defn log [& xs] (binding [*out* *err*] (println (str (java.time.Instant/now)) (str/join " " xs))))

(defn on-golyat
  "golyat-4 で crystal701.main <args> を動かす。標準出力の最後の EDN を返す。"
  [args & [stdin]]
  (let [r @(p/process (conj ssh (str remote " " (str/join " " args)))
                      (cond-> {:out :string :err :string}
                        stdin (assoc :in stdin)))]
    (when-not (zero? (:exit r))
      (throw (ex-info (str "golyat-4 " (first args) " failed (exit " (:exit r) "): " (str/trim (:err r))) {})))
    (edn/read-string (last (str/split-lines (str/trim (:out r)))))))

(defn write! []
  (let [run-id (str (.format (java.time.format.DateTimeFormatter/ofPattern "yyyyMMdd'T'HHmmss'Z'")
                             (java.time.ZonedDateTime/now java.time.ZoneOffset/UTC)))
        r @(p/process [runner job-id] {:out :string :err :string
                                       :extra-env {"CODEX_CRON_RUN_ID" run-id
                                                   "CODEX_CRON_AGY_PRINT_TIMEOUT" print-timeout}})
        msg (fs/file runs job-id run-id "last-message.md")]
    (log "hydrogen run" run-id "exit" (:exit r))
    (if (and (zero? (:exit r)) (fs/exists? msg))
      (on-golyat ["telop-accept"] (slurp msg))
      (on-golyat ["telop-fail" (str "hydrogen-exit-" (:exit r))]))))

(defn tick []
  (fs/create-dirs (fs/file root "work"))
  (let [plan (on-golyat ["telop-plan"])]
    (log "plan" (:action plan))
    (if (= :write (:action plan))
      (do (spit (str (fs/file root "prompt.md")) (:prompt plan))
          (let [res (write!)]
            (println (pr-str {:action :write :result res}))))
      (println (pr-str {:action (:action plan)})))))

(case (first *command-line-args*)
  "tick" (try (tick) (catch Exception e (log (ex-message e)) (System/exit 1)))
  (do (println "usage: relay.bb tick") (System/exit 64)))
