package main

import rego.v1

# 期待値は Obsidian の現行仕様 arch-required-ci §11 の例 E1〜E9 から取る（BOXP-990 / INC-10）。

ssm_msg_s1(addr) := sprintf("%s: [%s](%s)", [addr, "aws_ssm_parameter must not use insecure_value: it is not sensitive and is shown in plain text in PR comments and Actions logs", "https://github.com/boxp/arch/blob/main/policy/terraform/ssm_parameter_value_exposure.rego"])

ssm_msg_s2(addr) := sprintf("%s: [%s](%s)", [addr, "output referring to an SSM parameter must set sensitive = true", "https://github.com/boxp/arch/blob/main/policy/terraform/ssm_parameter_value_exposure.rego"])

ssm_res(addr, expressions) := {"address": addr, "mode": "managed", "type": "aws_ssm_parameter", "name": "a", "expressions": expressions}

ssm_plan(root) := {"configuration": {"root_module": root}}

# E1
test_ssm_e1_secure_value_only_passes if {
	inp := ssm_plan({"resources": [ssm_res("aws_ssm_parameter.a", {
		"name": {"constant_value": "/x/a"},
		"type": {"constant_value": "SecureString"},
		"value": {"references": ["random_password.p.result", "random_password.p"]},
	})]})
	count(deny_ssm_parameter_value_exposure) == 0 with input as inp
}

# E2
test_ssm_e2_insecure_value_denied if {
	inp := ssm_plan({"resources": [ssm_res("aws_ssm_parameter.a", {
		"name": {"constant_value": "/x/a"},
		"insecure_value": {"references": ["random_password.p.result", "random_password.p"]},
	})]})
	deny_ssm_parameter_value_exposure == {ssm_msg_s1("aws_ssm_parameter.a")} with input as inp
}

# E3
test_ssm_e3_insecure_value_in_module_denied if {
	inp := ssm_plan({"module_calls": {"m": {"module": {"resources": [ssm_res("aws_ssm_parameter.b", {
		"insecure_value": {"constant_value": "x"},
	})]}}}})
	deny_ssm_parameter_value_exposure == {ssm_msg_s1("module.m.aws_ssm_parameter.b")} with input as inp
}

# E4
test_ssm_e4_output_without_sensitive_denied if {
	inp := ssm_plan({"outputs": {"token": {"expression": {"references": ["aws_ssm_parameter.a.value", "aws_ssm_parameter.a"]}}}})
	deny_ssm_parameter_value_exposure == {ssm_msg_s2("output.token")} with input as inp
}

# E5
test_ssm_e5_output_with_sensitive_passes if {
	inp := ssm_plan({"outputs": {"token": {
		"sensitive": true,
		"expression": {"references": ["aws_ssm_parameter.a.value", "aws_ssm_parameter.a"]},
	}}})
	count(deny_ssm_parameter_value_exposure) == 0 with input as inp
}

# E6
test_ssm_e6_output_of_data_source_denied if {
	inp := ssm_plan({"outputs": {"p": {"expression": {"references": ["data.aws_ssm_parameter.x.value", "data.aws_ssm_parameter.x"]}}}})
	deny_ssm_parameter_value_exposure == {ssm_msg_s2("output.p")} with input as inp
}

# E7
test_ssm_e7_output_of_arn_only_passes if {
	inp := ssm_plan({"outputs": {"arn": {"expression": {"references": ["aws_ssm_parameter.a.arn", "aws_ssm_parameter.a"]}}}})
	count(deny_ssm_parameter_value_exposure) == 0 with input as inp
}

# E8
test_ssm_e8_module_output_of_whole_resource_denied if {
	inp := ssm_plan({"module_calls": {"m": {"module": {"outputs": {"v": {"expression": {"references": ["aws_ssm_parameter.b"]}}}}}}})
	deny_ssm_parameter_value_exposure == {ssm_msg_s2("module.m.output.v")} with input as inp
}

# E9
test_ssm_e9_no_ssm_passes if {
	inp := ssm_plan({
		"resources": [{"address": "github_issue_label.main", "mode": "managed", "type": "github_issue_label", "name": "main", "expressions": {}}],
		"outputs": {"o": {"expression": {"references": ["github_issue_label.main.id", "github_issue_label.main"]}}},
	})
	count(deny_ssm_parameter_value_exposure) == 0 with input as inp
}

# E10: 名前の先頭が同じ別リソースの属性参照は、資源全体の参照を除外しない
test_ssm_e10_prefix_named_other_resource_does_not_hide_whole_ref if {
	inp := ssm_plan({"outputs": {"o": {"expression": {"references": ["aws_ssm_parameter.a", "aws_ssm_parameter.ab.arn", "aws_ssm_parameter.ab"]}}}})
	deny_ssm_parameter_value_exposure == {ssm_msg_s2("output.o")} with input as inp
}
