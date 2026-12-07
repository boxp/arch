# BOXP-1114 (CD-04, plan A): apply role for the GitHub settings targets
# (terraform/github/**).
#
# The apply job of a terraform/github/** target runs in the environment
# github-terraform-apply (only main may deploy to it), because the GitHub provider
# token GH_TOKEN_APPLY is a secret of that environment. A job with an environment
# gets the OIDC sub repo:boxp/arch:environment:github-terraform-apply, which the
# module's apply roles (sub repo:boxp/arch:ref:refs/heads/main only) do not trust.
# Instead of widening the trust of those AdministratorAccess roles, this role trusts
# only that environment sub, from apply.yaml on main, and may only:
#   - read/write the state (and its lock file) of terraform/github/**, and list the
#     state bucket without a prefix condition (a missing first state must be a 404,
#     not a 403, for terraform init; listing shows key names only)
#   - read the plan files of terraform/github/** in the private plan bucket
# tfmigrate is not supported for these targets (no tfmigrate history access).

locals {
  github_apply_environment = "github-terraform-apply"
  github_apply_trust = templatefile("${path.module}/policies/github_apply_role_trust.json.tftpl", {
    oidc_provider_arn = "arn:aws:iam::${data.aws_caller_identity.current.account_id}:oidc-provider/token.actions.githubusercontent.com"
    repo              = "boxp/arch"
    environment       = local.github_apply_environment
    workflow          = ".github/workflows/apply.yaml"
  })
}

resource "aws_iam_role" "github_terraform_apply" {
  name                  = "GitHubActions_Terraform_GitHub_terraform_apply"
  assume_role_policy    = local.github_apply_trust
  force_detach_policies = false
  max_session_duration  = 3600
}

resource "aws_iam_role_policy" "github_terraform_apply" {
  name = "github-terraform-state-and-plan-file"
  role = aws_iam_role.github_terraform_apply.name
  policy = templatefile("${path.module}/policies/github_apply_role_policy.json.tftpl", {
    state_bucket          = "tfaction-state"
    state_key_prefix      = "terraform/github/"
    plan_file_bucket      = aws_s3_bucket.plan_file.id
    plan_file_key_pattern = "${local.plan_file_key_prefix}*/terraform/github/*"
  })
}
