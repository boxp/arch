#!/usr/bin/env bb
;; BOXP-1228: 中断された run（metadata.env があり summary.edn がない run）を記録し、再実行してよい run を 1 つ選ぶ。
;; 仕様: vault の Projects/codex-cron-recovery/spec.md
;;
;; usage: codex_cron_recovery.bb <recover|start> <job-dir> [within-minutes]
;; - 呼び出し側 (run-codex-cron.sh) が job の lock を持っていること。持っていれば summary のない run は生きていない。
;; - recover: 再実行する run があれば、判定を書いたあとでその run-id を標準出力に出す。
;; - start: 次の run が始まる直前の記録だけ。何も出さない。

(ns codex-cron-recovery
  (:require [babashka.fs :as fs]
            [clojure.string :as str])
  (:import (java.time Duration Instant)
           (java.time.temporal ChronoUnit)))

(defn parse-instant [s]
  (try (Instant/parse (str s)) (catch Exception _ nil)))

(defn within? [started-at now minutes]
  (when-let [started (parse-instant started-at)]
    (let [age (.getSeconds (Duration/between started now))]
      (<= 0 age (* 60 minutes)))))

(defn decide
  "中断された run 1 件の :retry。上から順に、先に当たったもの。"
  [{:keys [mode minutes trigger newest? started-at now]}]
  (cond
    (= "start" mode) :next-run-started
    (nil? minutes) :not-configured
    (not= "schedule" trigger) :not-scheduled-run
    (not newest?) :superseded
    (not (within? started-at now minutes)) :expired
    :else :started))

(defn parse-minutes [s]
  (when-not (str/blank? s)
    (let [n (parse-long s)]
      (if (and n (pos? n))
        n
        (binding [*out* *err*]
          (println (str "ignoring invalid :retry-interrupted-within-minutes: " s)))))))

(defn read-metadata [dir]
  (into {} (keep #(let [[k v] (str/split % #"=" 2)] (when v [k v])))
        (str/split-lines (slurp (str (fs/path dir "metadata.env"))))))

(defn run-dirs [job-dir]
  (when (fs/directory? job-dir)
    (->> (fs/list-dir job-dir)
         (filter #(fs/exists? (fs/path % "metadata.env")))
         (sort-by fs/file-name))))

(defn write-summary! [dir summary]
  (let [tmp (fs/path dir "summary.edn.tmp")]
    (spit (str tmp) (str (pr-str summary) "\n"))
    (fs/move tmp (fs/path dir "summary.edn") {:atomic-move true :replace-existing false})))

(defn recover! [mode job-dir minutes now]
  (let [dirs (run-dirs job-dir)
        newest (last dirs)]
    (doall
     (for [dir dirs
           :when (not (fs/exists? (fs/path dir "summary.edn")))]
       (let [m (read-metadata dir)
             run-id (str (fs/file-name dir))
             retry (decide {:mode mode :minutes minutes :trigger (get m "trigger") :newest? (= dir newest)
                            :started-at (get m "started_at") :now now})]
         (write-summary! dir (cond-> {:job (get m "job_id")
                                      :name (get m "job")
                                      :runner (get m "runner")
                                      :model (get m "model")
                                      :run-id run-id
                                      :status :interrupted
                                      :exit-code nil
                                      :started-at (get m "started_at")
                                      :finished-at nil
                                      :detected-at (str (.truncatedTo now ChronoUnit/SECONDS))
                                      :trigger (get m "trigger")
                                      :retry retry}
                               (get m "retry_of") (assoc :retry-of (get m "retry_of"))))
         (binding [*out* *err*]
           (println (str "codex cron interrupted run recorded: " job-dir "/" run-id " retry=" (name retry))))
         {:run-id run-id :retry retry})))))

(when (= *file* (System/getProperty "babashka.file"))
  (let [[mode job-dir minutes] *command-line-args*]
    (when-not (and (#{"recover" "start"} mode) job-dir)
      (binding [*out* *err*] (println "usage: codex_cron_recovery.bb <recover|start> <job-dir> [within-minutes]"))
      (System/exit 2))
    (doseq [{:keys [run-id retry]} (recover! mode job-dir (parse-minutes minutes) (Instant/now))
            :when (= :started retry)]
      (println run-id))))
