#!/usr/bin/env bb
;; Tests the plan_file_s3 setting of tfaction-root.yaml (BOXP-978 TD-03).
;; Expected values come from the spec (Obsidian Projects/arch-required-ci-migration/spec.md,
;; section 10, rule R29, examples Q19-Q22), not from the implementation.
;; tfaction resolves plan_file_s3 as tfaction.yaml -> first matching target group -> root,
;; using the first target group whose working_directory glob matches (minimatch);
;; the glob here supports only `**` and `*`, which is all tfaction-root.yaml uses.
;; Usage: bb tests/plan-file-s3/test-root-config.bb [path/to/repo]
(require '[clj-yaml.core :as yaml]
         '[babashka.fs :as fs]
         '[clojure.string :as str])

(def repo (or (first *command-line-args*) "."))
(def root (yaml/parse-string (slurp (str (fs/path repo "tfaction-root.yaml")))))
(def failures (atom 0))
(defn check [label ok? msg]
  (if ok?
    (println "ok:" label msg)
    (do (println "FAIL:" label msg) (swap! failures inc))))

(defn glob->re [g]
  (re-pattern
   (str "^"
        (-> (java.util.regex.Pattern/quote g)
            (str/replace "**" "\u0000")
            (str/replace "*" "\\E[^/]*\\Q")
            (str/replace "\u0000" "\\E.*\\Q"))
        "$")))
(defn first-group [wd]
  (first (filter #(re-matches (glob->re (:working_directory %)) wd) (:target_groups root))))
(defn wd-conf [wd]
  (let [f (fs/path repo wd "tfaction.yaml")]
    (when (fs/exists? f) (yaml/parse-string (slurp (str f))))))
(defn effective [wd]
  (let [g (first-group wd)]
    {:group g
     :plan-file-s3 (or (:plan_file_s3 (wd-conf wd)) (:plan_file_s3 g) (:plan_file_s3 root))}))

(def want {:bucket "boxp-arch-tfaction-plan-file" :key_prefix "tfaction_plan/"})
(def targets
  (sort (for [f (fs/glob repo "terraform/**/tfaction.yaml")]
          (str (fs/relativize repo (fs/parent f))))))

;; Q19: the root has the setting.
(check "Q19" (= want (:plan_file_s3 root)) "root plan_file_s3 is the private bucket")

;; Q20: the root is the only place (no target group, no tfaction.yaml).
(doseq [g (:target_groups root)]
  (check "Q20" (nil? (:plan_file_s3 g))
         (str "group " (:working_directory g) " has no plan_file_s3")))
(doseq [wd targets]
  (check "Q20" (nil? (:plan_file_s3 (wd-conf wd)))
         (str wd "/tfaction.yaml has no plan_file_s3")))

;; Q21: the bucket target is not excluded; it uses terraform/aws/**.
(let [{:keys [group plan-file-s3]} (effective "terraform/aws/tfaction")]
  (check "Q21" (= "terraform/aws/**" (:working_directory group))
         (str "terraform/aws/tfaction uses group " (:working_directory group)))
  (check "Q21" (= want plan-file-s3) "terraform/aws/tfaction stores its plan in S3"))

;; Q22: every target (every directory with a tfaction.yaml) stores its plan in S3.
(check "Q22" (some #{"terraform/aws/tfaction"} targets) "terraform/aws/tfaction is a target")
(doseq [wd targets]
  (check "Q22" (= want (:plan-file-s3 (effective wd))) (str wd " stores its plan in S3")))

(when (pos? @failures)
  (println @failures "failure(s)")
  (System/exit 1))
(println "all passed")
