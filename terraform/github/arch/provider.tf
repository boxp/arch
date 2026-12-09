provider "github" {
  owner = "boxp"
  # The token comes from $GITHUB_TOKEN, which the workflows set only for the
  # terraform commands of terraform/github/** targets (BOXP-1114):
  # plan = 1-hour token of the plan-only GitHub App (BOXP-1119),
  # apply = 1-hour token of the apply-only GitHub App (main-only environment).
  # Both tokens are scoped to boxp/arch and boxp/lolice.
}
