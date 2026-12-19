# terraform/google/decision-eval

Decision 候補（Gemini）の無料枠を合成例 40 件・1 回だけ測るための、請求先なしの一時プロジェクト
`boxp-decision-eval-1305`（BOXP-1305、本人承認 CD-05）。測定が済んだらディレクトリごと撤去する。

## 段階

| 段階 | 中身 | 状態 |
| --- | --- | --- |
| 1（この PR） | プロジェクトの新規作成（請求先なし）、plan 用サービスアカウントへの viewer、Gemini API と API キー管理の有効化 | PR |
| 2 | output `billing_account` が空であることを確かめたうえで、Gemini API だけに絞った API キーと SSM（`value_wo`） | 未 |
| 3 | 測定後、鍵・SSM・プロジェクトを削除 | 未 |

## 決まり

- 請求先は付けない・書かない。`billing_account` の output が空でなければ鍵は発行しない。
- 段階 1 では秘密を作らない（state に秘密は入らない）。
- プロジェクトは Terraform が新規作成する（本人指示）。組織のない個人アカウントでは、サービスアカウントによる
  作成は Google 側で拒否されうる（[`../README.md`](../README.md)）。拒否されたら代わりの権限は足さず、
  この段階を revert して本人の作成＋ import に切り替える。
- 作成者（`tfaction-apply`）が owner になる。本人のアカウントには役割が付かないので、画面には出ない。
  請求先の確認は output で行う。

## CI の認証

共通基盤（[`../README.md`](../README.md)）の `tfaction-plan` / `tfaction-apply` を使う。追加の認証設定はない。
