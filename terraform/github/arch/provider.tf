provider "github" {
  owner = "boxp"
  # The token comes from $GITHUB_TOKEN, which the workflows set only for the
  # terraform commands of terraform/github/** targets (BOXP-1114, BOXP-1119):
  # plan  = 1-hour token of the plan-only GitHub App (repository secrets GH_TF_PLAN_APP_*),
  # apply = 1-hour token of the apply-only GitHub App (secrets GH_TF_APPLY_APP_* of the
  #         main-only environment github-terraform-apply).
  # Both tokens are limited to boxp/arch and boxp/lolice.
  # The former PATs (GH_TOKEN_PLAN / GH_TOKEN_APPLY) were revoked and deleted on 2026-12-09.
}
