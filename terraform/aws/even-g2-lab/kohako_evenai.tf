# BOXP-1040 TD-03: connection token for the Even AI Custom Agent adapter
# (boxp/lolice argoproj/even-g2-lab/deployment-kohako-evenai.yaml, read through
# external-secret-kohako-evenai-token.yaml). The Owner reads it from SSM and
# pastes it into Even App > Even AI > Custom agent > Token.
#
# The value never enters the plan, the state or CI logs:
# - ephemeral random_password is generated at apply time and is not persisted;
# - aws_ssm_parameter.value_wo is write-only (Terraform >= 1.11): only
#   value_wo_version is stored, the value is sent to SSM and forgotten.
# Rotation: bump kohako_evenai_connection_token_version; apply writes a new
# random value, ESO syncs it within 5m and Reloader restarts the adapter. The
# Owner then updates the Even App token.
locals {
  kohako_evenai_connection_token_version = 1
}

ephemeral "random_password" "kohako_evenai_connection_token" {
  length  = 48
  special = false
}

resource "aws_ssm_parameter" "kohako_evenai_connection_token" {
  name             = "kohako-evenai-connection-token"
  description      = "BOXP-1040: Even AI Custom Agent connection token for lolice even-g2-lab/kohako-evenai"
  type             = "SecureString"
  value_wo         = ephemeral.random_password.kohako_evenai_connection_token.result
  value_wo_version = local.kohako_evenai_connection_token_version

  tags = {
    Project = "lolice"
    Purpose = "even-g2-lab-kohako-evenai"
  }
}
