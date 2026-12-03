# BOXP-978 step 5 (synthetic check): a sensitive canary value that is not a
# real secret. Its plan must be stored only in the private S3 bucket
# (plan_file_s3); the canary must not appear in any public Artifact or PR
# comment, and the apply must fetch the plan from S3 and pass the hash check.
# terraform_data is built in, so no provider and no cloud resource is used.
variable "canary" {
  type      = string
  sensitive = true
  default   = "BOXP978-CANARY-7f3c9a1e5d2b4086"
}

resource "terraform_data" "canary" {
  input = var.canary
}
