# BOXP-979: boxp/arch の main 直 push を禁止し、本人だけ PR 経由の緊急マージを許す

## 目的

- `main` への direct push を本人 (boxp) を含め例外なく禁止する (BOXP-920 の直 push 事故の再発防止)。
- 緊急時に必須チェック等を越えて PR をマージできる例外は、本人の管理者アカウント boxp だけに「For pull requests only」で残す。
- PR 必須・必須チェック `status-check`・通常の Renovate マージ・その他設定は変えない。

## 変更前の状態 (2026-12-03 読取り)

| 対象 | 内容 |
| --- | --- |
| ruleset `block main branch` (508838) | active / `~DEFAULT_BRANCH` / pull_request (承認 0, `require_extra_approval_for_unattributed_changes`) + required_status_checks `status-check` (integration 15368) / bypass: RepositoryRole admin (id 5) **always** |
| ruleset `status-check` (4136226) | 上と同じ rule 構成 / bypass: RepositoryRole admin (id 5) **always** |
| 従来の branch protection | なし (`Branch not protected`) |
| 継承 ruleset | なし (`rules/branches/main` の出所はすべて `Repository boxp/arch`) |
| collaborators | boxp (admin) のみ。招待 0 |
| deploy keys | 0 |
| bypass に入っている App / bot / deploy key / team | なし |

`always` bypass のため、admin である boxp (およびその資格情報を使うツール) は main へ直 push できる状態だった。

## 判断

- ruleset の bypass actor に個人ユーザーを直接指定する型は無い (Integration / RepositoryRole / Team / DeployKey / OrganizationAdmin 等のみ)。
- 個人 repo で admin ロールを持つのは owner の boxp だけで、collaborator も boxp のみと確認できたため、`RepositoryRole admin` を実効的に boxp 本人限定として使う。
- 両 ruleset の bypass_mode を `always` → `pull_request` に変更し、rules / conditions / enforcement は変えない。
- App・bot・鍵の bypass は追加しない。Renovate は bypass ではなく通常の PR + 必須チェックで merge しており影響なし。

## 実施結果 (2026-12-03)

- `PUT /repos/boxp/arch/rulesets/{508838,4136226}` で bypass_actors のみ `bypass_mode: pull_request` に変更。
- 読戻し: 変更前 JSON との差分は両 ruleset とも `bypass_mode` の 1 行のみ。`current_user_can_bypass` は `always` → `pull_requests_only`。
- `GET /repos/boxp/arch/rules/branches/main` の実効 rule は変更前と完全一致 (PR 必須 + `status-check` 必須 × 2 ruleset)。
- 本番 main への試験 push・試験の強行マージは実施していない。隔離 repo での push 検証は、作った repo を消すための `delete_repo` 権限が現在のトークンに無く、残骸が残るため行っていない。GitHub 自身の評価値 `current_user_can_bypass: pull_requests_only` を検証根拠とする。

## 残る注意点

- PR 経由の緊急 bypass merge は boxp の資格情報 (gh の OAuth トークン等) を使うツールにも可能。自動化から緊急 bypass merge を行わない運用は別途維持する。
- 将来 admin 権限を持つ主体 (repo 移管で org 化、admin collaborator 等) が増えた場合は bypass 主体が本人限定でなくなるため、この ruleset を見直す。

## 仕様先行・Lean/TLA+ について

GitHub ruleset の設定変更のみで、リポジトリ内に新しい振る舞いのコードは無いため、仕様ノート・Lean モデル・TLA+ は対象外。
