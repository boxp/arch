package main

import rego.v1

# SSM パラメータの値を、PR コメント（tfcmt）や Actions ログに平文で出る形へ移す書き方を plan 時に落とす。
# 仕様: Obsidian 現行仕様 arch-required-ci §11（BOXP-990 / INC-10 再発防止）。
# - S1: aws_ssm_parameter の insecure_value（sensitive でない属性）を使わない
# - S2: SSM パラメータを参照する output は sensitive = true にする
# 入力は plan JSON の configuration（モジュール内も含む）。

ssm_exposure_doc := "https://github.com/boxp/arch/blob/main/policy/terraform/ssm_parameter_value_exposure.rego"

# walk の path から "module.a.module.b." の形の接頭辞を作る
ssm_module_prefix(path) := concat("", [sprintf("module.%s.", [path[i + 1]]) |
	some i
	path[i] == "module_calls"
])

ssm_ref_pattern := `^(data\.)?aws_ssm_parameter\.[^.\[]+(\[[^\]]*\])?`

# 値を運ぶ参照: .value / .insecure_value、または資源全体の参照（より細かい属性参照が並んでいない場合）
ssm_value_ref(refs) if {
	some r in refs
	regex.match(`^(data\.)?aws_ssm_parameter\.[^.\[]+(\[[^\]]*\])?\.(value|insecure_value)$`, r)
}

ssm_value_ref(refs) if {
	some r in refs
	regex.match(`^(data\.)?aws_ssm_parameter\.[^.\[]+(\[[^\]]*\])?$`, r)
	not ssm_has_finer_ref(refs, r)
}

ssm_has_finer_ref(refs, r) if {
	some other in refs
	other != r
	startswith(other, r)
}

deny_ssm_parameter_value_exposure contains msg if {
	walk(input.configuration, [path, value])
	path[count(path) - 2] == "resources"
	value.type == "aws_ssm_parameter"
	value.mode == "managed"
	_ := value.expressions.insecure_value
	addr := sprintf("%s%s", [ssm_module_prefix(path), value.address])
	msg := sprintf("%s: [%s](%s)", [addr, "aws_ssm_parameter must not use insecure_value: it is not sensitive and is shown in plain text in PR comments and Actions logs", ssm_exposure_doc])
}

deny_ssm_parameter_value_exposure contains msg if {
	walk(input.configuration, [path, outputs])
	path[count(path) - 1] == "outputs"
	some name, out in outputs
	not out.sensitive == true
	ssm_value_ref(out.expression.references)
	addr := sprintf("%soutput.%s", [ssm_module_prefix(path), name])
	msg := sprintf("%s: [%s](%s)", [addr, "output referring to an SSM parameter must set sensitive = true", ssm_exposure_doc])
}
