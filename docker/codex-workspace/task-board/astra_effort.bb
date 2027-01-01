#!/usr/bin/env bb
;; PreToolUse for an explicitly approved Astra parent only. No tool input or
;; transcript content goes into the evidence. A denial lasts for this run.
(require '[babashka.fs :as fs] '[cheshire.core :as json] '[clojure.java.io :as io])

(def evidence-dir (first *command-line-args*))
(def denied (str (fs/path evidence-dir "astra-denied")))
(defn current-context? [{:keys [session_id turn_id transcript_path]}]
  (with-open [events (io/reader (str (fs/path evidence-dir "events.jsonl")))
              transcript (io/reader transcript_path)]
    (let [start (json/parse-string (.readLine events) true)
          meta-row (json/parse-string (.readLine transcript) true)]
      (and (seq session_id) (seq turn_id)
           (= "thread.started" (:type start))
           (= "session_meta" (:type meta-row))
           (= session_id (:thread_id start) (get-in meta-row [:payload :id]))
           (some (fn [line]
                   (let [{:keys [type payload]} (json/parse-string line true)]
                     (when (and (= type "turn_context") (= turn_id (:turn_id payload)))
                       (= ["gpt-6.3-astra" "persistent"] [(:model payload) (:effort payload)]))))
                 (line-seq transcript))))))

(when-not (try
            (when (and (not (fs/exists? denied))
                       (current-context? (json/parse-string (slurp *in*) true)))
              (spit (str (fs/path evidence-dir "astra-confirmed")) "gpt-6.3-astra persistent\n")
              true)
            (catch Exception _ false))
  (try (spit denied "unverified\n") (catch Exception _ nil))
  (println (json/generate-string
            {:hookSpecificOutput {:hookEventName "PreToolUse" :permissionDecision "deny"
                                  :permissionDecisionReason "Astra persistent 未確認。作業を停止し blocked を返してください。"}})))
