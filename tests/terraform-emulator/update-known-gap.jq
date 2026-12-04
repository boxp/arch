# 更新フェーズの再planで許す既知のエミュレーター差分だけを判定する(BOXP-1014)。
# AWS provider は aws_ssm_parameter の値更新時、description が変わらなければ PutParameter に Description を送らない。
# 実 AWS は既存の説明を保持するが、エミュレーターは上書きで説明を消すため、再planで description の再設定だけが出る。
# 入力: terraform show -json <plan>。出力: true(差分がこの既知差分だけ) / false(それ以外を含む、または差分なし)。
def drop: del(.description, .version);
[.resource_changes[]? | select(.change.actions != ["no-op"])] as $changed
| ($changed | length) > 0
  and ((.output_changes // {}) | to_entries | all(.value.actions == ["no-op"]))
  and ($changed | all(
    .type == "aws_ssm_parameter"
    and .change.actions == ["update"]
    and ((.change.before.description // "") == "")
    and ((.change.after.description // "") != "")
    and ((.change.before | drop) == (.change.after | drop))
    and ([(.change.after_unknown // {}) | del(.version) | .. | select(. == true)] | length == 0)
  ))
