# BOXP-937: 必須 CI（test.yaml / status-check）を pull_request へ恒久移行する

設計: Obsidian `Projects/arch-required-ci-migration/design-BOXP-934.md`（BOXP-934、TD-01 改訂版）。
現行仕様: Obsidian `Projects/arch-required-ci-migration/spec.md`（feature `arch-required-ci`）。

## 背景

GitHub は 2026-12-02 から公開 repo の `pull_request_target` を既定で遮断し、arch の必須チェック
`status-check`（`test.yaml`）が出なくなった（BOXP-923 / BOXP-931）。本人は既定遮断を解除しない
（選択②）と決めたので、`test.yaml` を `pull_request` へ移す。

## この PR（段階1 = 設計の PR-1）

- `test.yaml` の起動を `pull_request` に変える。ファイル名・job 名 `status-check` は維持（ruleset 無変更）。
- path-filter（secrets なし、`GITHUB_TOKEN` の pull-requests:read）が `.github/scripts/ci-trust-decision.sh`
  で `privileged`（同一 repo の PR、かつ CI 定義を変えていない）を決める。
- 権限付き job（test=plan、update-aqua-checksums、opa-fmt、hide-comment、disable/enable-auto-merge、
  conftest-verify / ghalint のコメント投稿）は `privileged` のときだけ。
- `ci-definition-guard`: plan が要るのに権限付きで動けない PR（fork、CI 定義と terraform の同時変更）は
  `status-check` を失敗にする。CI 定義を変える PR には警告を出す（マージは本人確認、D-4）。
- `renovate-auto-merge-hold`: 判定が走らない Renovate PR は必須でない check を失敗にして automerge を止める。
- イベント名に依る箇所を直す: `wc-plan.yaml`（3か所）、`test-task-board-lock-model.yml`（`gate` 入力）、
  `wc-enable-auto-merge.yaml`（判定スクリプトを base の commit から取る）、`wc-path-filter.yaml`（App token と
  get-pr-action をやめ、merge commit は `github.sha`）。
- `actions.lock` を `gh actions-lock` で再生成（path-filter の checkout 追加、get-pr-action / app-token 削除）。

## テスト

- `.github/scripts/test-ci-trust-decision.sh`: 期待値は仕様 3章の例 E1〜E9 と 2章の規則（4入力 16通り）、
  不正入力の拒否。実装前に失敗を確認（29件中25件失敗）→ 実装後 29件成功。path-filter が毎回実行する。
- Lean / TLA+ は使わない: 状態を持たない入出力の関数で、全組み合わせを直接のテストで確かめられるため。
  並行・再試行・順序の規則は無い。

## 検証（設計 6.3）

- V-1（この PR 自身）: `status-check` が head に付き、権限付き job は動かない（CI 定義を変える PR）。
- V-2 / V-8: 検証用 PR で確かめる。V-3〜V-5 はマージ後。V-10: event policy 0件のまま。

## 後段（別 PR）

- 段階3〜4: Tailscale の PR plan 用 identity の作り直し（設計 5.3.2: PR-A〜PR-E）。D-2 / D-3 の本人確認後。
  それまで `terraform/tailscale/**` を変える PR の plan は失敗する。
- BOXP-936 の暫定対策とは重複適用しない。

## 切戻し

単純な revert は不可（`pull_request_target` に戻すと遮断される）。修正は前へ進める PR で行う
（この定義なら修正 PR は自分の定義で `status-check` を出せる）。

## 段階3 PR-A（2026-12-03 追加）

段階1（#16038）はマージ済み（c96cdbd5）。マージ後の他 PR の `pull_request` run で `status-check` が head に付くことを確認済み。

PR-A は `apply.yaml` に一回限りの job `tailscale-oneshot-add` を足す（設計 5.3.2、PR-E で削除）。

- 起動: main の push で、`setup` の targets に `terraform/tailscale/lolice` が `skip_terraform: true` で含まれるときだけ（PR-B を `skip:terraform/tailscale/lolice` 付きでマージしたとき）。
- 中身: main のコードで init → `plan -out` → `show -json` → `.github/scripts/tailscale-oneshot-plan-check.sh` →
  `decision=apply` のときだけ保存した plan を apply し、新しい client ID（秘密ではない）を job summary に出す。
- 検査（仕様 R1〜R5）: 変更は `tailscale_federated_identity.github_actions_arch_ci_plan_pr` の create 1件と
  output `arch_ci_plan_pr_wif_client_id` の create 1件だけ。scope は全て `:read`、tag は `tag:subnet-router` だけ、
  issuer は GitHub、subject はちょうど `repo:boxp/arch:pull_request`、`custom_claim_rules` は repository=boxp/arch・
  event_name=pull_request・base_ref=main 必須（workflow_ref/job_workflow_ref は設計 5.1 の値のときだけ可）。
  moved/import（actions が no-op でも `previous_address`・`importing` あり）も変更に数える。output は `after_sensitive: false`・
  `sensitive` でなく、参照は新 identity の `.id` だけ（apply 後に値を表示するため）。それ以外は何も適用せず失敗。変更なしは noop。
- テスト: `.github/scripts/test-tailscale-oneshot-plan-check.sh`（仕様の例 P1〜P23。P1〜P13 は実装前 13件失敗 → 成功、gate 指摘で足した P14〜P23 は修正前 9件失敗 → 全件成功）。
  gate 指摘（provisioner / action_invocations の見逃し、output 式の切り詰め）で足した P24〜P27・C1〜C6 は修正前 5件失敗 → 全件成功。
  provisioner・Terraform actions の起動を含む plan は reject（R6）。apply 後に表示する client ID は output でなく state の resource の `id` から取り、
  機密でない output の値と一致するときだけ表示（R7、`.github/scripts/tailscale-oneshot-client-id.sh`）。
  `wc-path-filter.yaml` で PR ごとに実行し、job 内でも apply 前に実行する。
  3回続いた同一ファイルの指摘（moved/import、provisioner/actions、actions だけの plan が noop で素通り）は「副作用を列挙して拒否し、列挙外と noop 判定の前段を素通りさせる」同じ原因と判断し、
  検査を fail-closed に改めた: plan 全体の検査（errored/complete、トップレベルと各変更のキーを既知の許可リストに限定、provisioner/actions/deferred）を全て noop 判定より前に置く（R1・R6→R2）。
  P28〜P38 は修正前 10件失敗 → 全件成功。Terraform 1.17.2 の実 plan（terraform_data）で noop/create が許可リストを通り、moved が reject されることも確認。
  apply 後に中断した再実行（noop）でも既存 state に R7 を当てて client ID を出す（R8、job の表示 step を apply と noop の両方で実行）。
- Lean / TLA+: 使わない（状態を持たない入力→出力の関数で、例の直接テストで規則を全て確かめられる）。

マージは CI 定義の変更なので本人確認（D-4）。この PR 単体では何も作られない（PR-B のマージまで job は動かない）。
PR-B 以降（trust 作成・`gh variable set`・旧 identity 削除）は D-2 / D-3 の本人回答後。

### R0: HCL の変更の検査（2026-12-03 追加、gate 4回目の指摘）

gate の指摘（ephemeral resource が plan JSON の `resource_changes` にも `configuration` にも出ない、`substr(.id, 0, 4)` が `.id` と同じ参照一覧になる）は、
これまでの指摘と同じく「plan JSON は apply が実行する内容を完全には表さない」ことが原因と判断した。plan JSON の許可リストを足すのをやめ、
権限付きの init/plan より前に `.github/scripts/tailscale-oneshot-source-check.sh` で push（`github.event.before`..`github.sha`）の HCL 変更そのものを fail-closed で検査する。

- 変わったファイルは `wif.tf` と `outputs.tf`（両方必須）、ほかは `docs/project_docs/` だけ。
- 両ファイルとも before の末尾への追記だけ（途中への挿入・既存行の変更は不可）。
- 追記を正規化（コメント行・空行を除き空白を詰める）した結果が、設計 5.1 の identity 1件（読み取り5種、`tag:subnet-router`、subject `repo:boxp/arch:pull_request`、
  repository/event_name/base_ref 必須、workflow_ref/job_workflow_ref は設計の値のときだけ任意）と output 1件（`value` はちょうど `.id`、`sensitive` 行なし）の雛形と完全一致。
  `description` だけは式を含まない文字列なら可。
- テスト: `.github/scripts/test-tailscale-oneshot-source-check.sh`（仕様の例 S1〜S19。実装前は ok の4件が失敗 → 全件成功、reject は全て意図した理由）。
  Terraform 1.17.2 で `fmt -check`・`validate` を通る PR-B 想定のブロックが R0 を通ることも確認（Tailscale provider 0.30.0 は description を50字までに制限するので、PR-B の description は50字以内にする）。
- plan 検査 R1〜R8 は、state 側の差分（別の resource の drift など）を見る第2層として残す。
- 限界: PR-B は単独の push（他の変更と一緒にマージしない）にする必要がある。

### R10: 他 resource の drift（2026-12-03 追加、gate 指摘）

保存済み plan の apply は、refresh で見つかった既存 resource の drift（`resource_drift`）の更新後の値も state へ保存する。
apply にする plan は `resource_drift` が無いか空のときだけ通し、それ以外は reject（R2 の noop の後、R3 の前に判定。noop は apply しないので影響なし）。
テスト P39〜P41（SSM パラメータの drift を含む P1 は reject、同じ drift の P2 は noop、空配列は apply）。P39 は修正前に失敗（apply）→ 全件成功。

## 段階3 追補: 手動作成した読み取り専用 trust の取り込み（CD-05）

- apply 用 identity では `tag:subnet-router` 単独の trust を作れず（400）、本人が管理画面で `github_actions_arch_ci_plan_pr` と同じ条件の trust を手動作成した（client ID `TJTdCWbQQ911CNTRL-k4LVmHMEU611CNTRL`、非秘密）。
- `TAILSCALE_WIF_CI_PLAN_CLIENT_ID` をこの ID へ切替（旧値は Obsidian の BOXP-937 Notes に控えた）。
- `wif.tf` に `import` ブロックを足し、この PR 自身の pull_request plan で (1) 新 identity で認証できること、(2) import 対象の属性が `wif.tf` と一致し import 以外の差分がないことを確認する。マージ後は通常 apply が state に取り込むだけ。
- 仕様・Lean・TLA+: 設定の取り込みだけで新しい規則はないため不要。照合は外部（Tailscale API）の応答で決まる。
- 取り込み PR の plan は `tags` だけが不一致（手動作成分はタグなし、wif.tf は `tag:subnet-router`）で 1 import・1 change になった。apply 用 identity では `tag:subnet-router` を付与できない（400）ため、本人選択②（CD-08）に従い wif.tf 側の `tags` を外して手動作成分に合わせる。provider 0.30.0 の `tags` は省略時に空集合が既定値で、読み取り専用スコープ（`devices:core:read` 等）ではタグは必須でない。期待する plan は 1 import・0 change。
