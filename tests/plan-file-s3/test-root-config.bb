#!/usr/bin/env bb
;; Tests the plan_file_s3 setting of tfaction-root.yaml (BOXP-978 TD-02).
;; Expected values come from the spec (Obsidian Projects/arch-required-ci-migration/spec.md,
;; section 10, rule R21, examples Q12/Q12b), not from the implementation.
;; tfaction uses the first target group whose working_directory glob matches (minimatch);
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
(defn effective [wd]
  (let [wd-file (fs/path repo wd "tfaction.yaml")
        wd-conf (when (fs/exists? wd-file) (yaml/parse-string (slurp (str wd-file))))
        g (first-group wd)]
    {:group g
     :plan-file-s3 (or (:plan_file_s3 wd-conf) (:plan_file_s3 g) (:plan_file_s3 root))}))

(def want {:bucket "boxp-arch-tfaction-plan-file" :key_prefix "tfaction_plan/"})

;; Q12: no root setting (tfaction falls back to it, also for the bucket target).
(check "Q12" (nil? (:plan_file_s3 root)) "no root plan_file_s3")

;; Q12b: the bucket target stores its plan in Artifacts (the bucket does not exist
;; before its own apply); its group keeps the same roles as terraform/aws/**.
(let [{:keys [group plan-file-s3]} (effective "terraform/aws/tfaction")
      aws (first (filter #(= "terraform/aws/**" (:working_directory %)) (:target_groups root)))]
  (check "Q12b" (= "terraform/aws/tfaction" (:working_directory group))
         (str "terraform/aws/tfaction uses group " (:working_directory group)))
  (check "Q12b" (nil? plan-file-s3) "terraform/aws/tfaction has no plan_file_s3")
  (check "Q12b" (= (dissoc aws :working_directory :template_dir :plan_file_s3) (dissoc group :working_directory :template_dir))
         "terraform/aws/tfaction keeps the settings of terraform/aws/**"))

;; Every other target (every directory with a tfaction.yaml) inherits the root setting.
(doseq [f (sort (map str (fs/glob repo "terraform/**/tfaction.yaml")))
        :let [wd (str (fs/relativize repo (fs/parent f)))]
        :when (not= wd "terraform/aws/tfaction")]
  (check "Q12b" (= want (select-keys (:plan-file-s3 (effective wd)) [:bucket :key_prefix]))
         (str wd " stores its plan in S3")))

(when (pos? @failures)
  (println @failures "failure(s)")
  (System/exit 1))
(println "all passed")
