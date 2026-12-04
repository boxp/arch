# BOXP-991 TD-07: verification only (do not merge). Exercises tfmigrate plan with the
# tfmigrate_plan_v2 role and the private S3 plan-file handoff. Never applied.
migration "state" "boxp991_p3_verify" {
  actions = [
    "mv aws_ecr_lifecycle_policy.even_g2_client_main aws_ecr_lifecycle_policy.boxp991_p3_verify_tmp",
  ]
  force = true
}
