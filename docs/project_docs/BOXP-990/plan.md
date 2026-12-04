# BOXP-990 INC-10: SSM 値露出の影響確認と plan 非公開化以外の是正

## 目的
BOXP-978 の plan 非公開化（plan_file_s3）とは別に、過去の公開成果物・旧 run・旧ブランチ・PR コメント/ログの露出範囲と残存を値を取得せずに確かめ、再発防止を足す。

## 調べた結果（値なし、詳細は Obsidian `Projects/arch-required-ci-migration/inc10-exposure-followup-BOXP-990`）
- 切替後に作られた公開 plan 成果物は 0 件。既存の plan json/binary は 6,785 件（SSM target 3,237 件）が期限内（最終 2027-03-03）。
- PR 235 件のコメントで SSM の値行は全て `(sensitive value)` か `(known after apply)`、平文 0 行。破壊系 2 run のログも同じ。
- 旧 run の再実行（R28）は 1,046 run が対象で 2027-01-02 頃に自然に閉じる。旧ブランチ base の PR（R27）は今 0 件。

## このリポジトリの変更
- `policy/terraform/ssm_parameter_value_exposure.rego`: SSM の値が PR コメント・ログに平文で出る書き方を plan 時に deny。
  - S1: `aws_ssm_parameter` の `insecure_value` を使わない
  - S2: SSM パラメータを参照する output は `sensitive = true`
- `policy/terraform/ssm_parameter_value_exposure_test.rego`: 仕様（Obsidian `arch-required-ci` §11）の例 E1〜E9。
- 既存の tfaction conftest（`tfaction-root.yaml` の `policy/terraform`）と `wc-conftest-verify.yaml` で動く。CI 定義は変えない。

## 確認
- テストを先に書き、ポリシーが無い状態で失敗（rule 未定義）→ 追加後 10 件成功（E10 追加後 11 件）。
- 変異確認: 「より細かい属性参照」除外を外すと E7、`sensitive` 判定を外すと E5 が失敗。
- 現行 main で `insecure_value`・`nonsensitive(`・SSM を参照する output は 0 件のため、既存 plan を落とさない。

## 既知の限界（codex review P2 を受けて明記）
- 順序: tfaction v2.3.5 は plan 出力を Actions ログ・tfcmt コメントへ出した後に conftest を走らせる。このポリシーは公開前の遮断ではなく、該当 PR を失敗させてマージ・apply を止める検出として働く。公開前遮断は plan 出力の非公開保持が要り、tfaction 側の変更になるため本 PR の範囲外。なお SecureString の `value` は provider が sensitive 扱いのため、`nonsensitive()` を使わない限り terraform 自体が非 sensitive output を拒否する。
- 直接参照のみ: output が `local` 経由で SSM 値を参照する場合、plan JSON には local への参照しか出ず検出できない。`for` 式で ARN だけを取り出す書き方は全体参照として拒否される（安全側）。`for_each` キーに `]` を含む場合の取りこぼしも残る。
- 名前の先頭が同じ別リソース（例 `a` と `ab`）の属性参照で全体参照が除外される誤りは修正済み（E10）。

## しないこと
成果物・run・ブランチの削除、鍵の交換、OIDC 信頼条件の変更、旧 run の再実行（本人判断）。

Lean/TLA+: 使わない。状態や順序のない入力→出力の判定で、例 E1〜E9 の直接テストで足りるため。
