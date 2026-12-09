provider "github" {
  owner = "boxp"
  # The token comes from $GITHUB_TOKEN, which the workflows set only for the
  # terraform commands of terraform/github/** targets (BOXP-1114):
  # plan = GH_TOKEN_PLAN (read), apply = GH_TOKEN_APPLY (main-only environment).
}
