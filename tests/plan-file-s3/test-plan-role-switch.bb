#!/usr/bin/env bb
;; Tests the switch of the PR plan to the plan roles that only the current CI can assume
;; (BOXP-991 TD-05, plan A, stage P2). Expected values come from the spec (Obsidian
;; Projects/arch-required-ci-migration/spec.md section 13.1, rules B1-B5, examples U1-U11),
;; not from the implementation.
;; Usage: bb tests/plan-file-s3/test-plan-role-switch.bb [path/to/repo]
(require '[clj-yaml.core :as yaml]
         '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.string :as str])

(def repo (or (first *command-line-args*) "."))
(defn path [& xs] (str (apply fs/path repo xs)))
(def failures (atom 0))
(defn check [label ok? msg]
  (if ok?
    (println "ok:" label msg)
    (do (println "FAIL:" label msg) (swap! failures inc))))

(def account "839695154978")
(defn role [n] (str "arn:aws:iam::" account ":role/GitHubActions_Terraform_AWS_" n))
(def private-wf ".github/workflows/wc-plan-private.yaml")
(def old-wf ".github/workflows/wc-plan.yaml")

;; U1, U2
(check "U1" (not (fs/exists? (path old-wf))) (str old-wf " does not exist"))
(check "U2" (fs/exists? (path private-wf)) (str private-wf " exists"))
(when (fs/exists? (path private-wf))
  (let [{:keys [exit out]} (p/shell {:out :string :err :out :continue true}
                                    (path ".github/scripts/test-plan-paused-target-guard.sh")
                                    (path private-wf))]
    (check "U2" (and (zero? exit) (str/includes? out "ok: G5"))
           (str "the paused-target guard is the first step of " private-wf))))

;; U3
(let [wc-test (yaml/parse-string (slurp (path ".github/workflows/wc-test.yaml")))]
  (check "U3" (= (str "./" private-wf) (get-in wc-test [:jobs :plan :uses]))
         (str "wc-test.yaml jobs.plan.uses is ./" private-wf)))

;; U4
(let [hits (for [f (concat (fs/glob (path ".github/workflows") "*.yaml")
                           (fs/glob (path ".github/workflows") "*.yml"))
                 [i line] (map-indexed vector (str/split-lines (slurp (str f))))
                 :when (re-find #"^\s*(-\s+)?uses:\s*\S*wc-plan\.yaml" line)]
             (str (fs/file-name f) ":" (inc i)))]
  (check "U4" (empty? hits) (str "no workflow uses wc-plan.yaml " (vec hits))))

;; U5-U7
(def root (yaml/parse-string (slurp (path "tfaction-root.yaml"))))
(def groups (into {} (map (juxt :working_directory identity) (:target_groups root))))
(def want-groups ["terraform/aws/**" "terraform/cloudflare/**" "terraform/github/**"
                  "terraform/tailscale/**" "terraform/google/**"])
(check "U6" (= (set want-groups) (set (keys groups)))
       (str "the target groups are " want-groups))
(doseq [wd want-groups
        :let [g (get groups wd) label (if (= wd "terraform/aws/**") "U5" "U6")]]
  (check label (= (role "terraform_plan_v2") (get-in g [:terraform_plan_config :aws_assume_role_arn]))
         (str wd " terraform plan role is terraform_plan_v2"))
  (check label (= (role "tfmigrate_plan_v2") (get-in g [:tfmigrate_plan_config :aws_assume_role_arn]))
         (str wd " tfmigrate plan role is tfmigrate_plan_v2"))
  (check "U7" (= (role "terraform_apply") (get-in g [:terraform_apply_config :aws_assume_role_arn]))
         (str wd " terraform apply role is unchanged"))
  (check "U7" (= (role "tfmigrate_apply") (get-in g [:tfmigrate_apply_config :aws_assume_role_arn]))
         (str wd " tfmigrate apply role is unchanged")))

;; U8, U9
(def roles-tf (slurp (path "terraform/aws/tfaction/plan_role_v2.tf")))
(def tf-role-names
  (set (map second (re-seq #"(?m)^\s*name\s*=\s*\"(GitHubActions_Terraform_AWS_[^\"]+)\"" roles-tf))))
(check "U8" (= #{"GitHubActions_Terraform_AWS_terraform_plan_v2" "GitHubActions_Terraform_AWS_tfmigrate_plan_v2"}
               tf-role-names)
       (str "plan_role_v2.tf creates the roles tfaction-root.yaml uses " tf-role-names))
(check "U9" (= private-wf (second (re-find #"(?m)^\s*plan_role_v2_workflow\s*=\s*\"([^\"]+)\"" roles-tf)))
       (str "the new roles trust " private-wf))

;; U10
(let [lock (slurp (path ".github/workflows/actions.lock"))]
  (check "U10" (str/includes? lock (str "'" private-wf "':")) (str "actions.lock has " private-wf))
  (check "U10" (not (str/includes? lock (str "'" old-wf "':"))) (str "actions.lock has no " old-wf)))

;; U11
(let [ts (slurp (path ".github/workflows/tailscale-wif-plan.yaml"))]
  (check "U11" (= [(role "terraform_plan")]
                  (map second (re-seq #"role-to-assume:\s*(\S+)" ts)))
         "tailscale-wif-plan.yaml keeps the old plan role"))

(if (pos? @failures)
  (do (println (str @failures " failure(s)")) (System/exit 1))
  (println "all ok"))
