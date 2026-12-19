# terraform/google/decision-eval

Decision 候補（Gemini）の無料枠を合成例 40 件・1 回だけ測るための、請求先なしの一時プロジェクト
`boxp-decision-eval-1305` と測定用の API キー（BOXP-1305、本人承認 CD-05）。**測定が済んだら撤去する。**

| もの | 内容 |
| --- | --- |
| `google_project.decision_eval` | 本人が作成済みのプロジェクトを import。請求先は読むだけ（`ignore_changes`）。IAM は触らない |
| `google_project_service.enabled` | Gemini API と API キー管理の有効化（どちらも請求先なしで有効にできる） |
| `google_apikeys_key.decision_eval_gemini` | Gemini API だけに使える鍵。請求先が空でなければ作らない（precondition） |
| SSM `/lolice/decision-eval/gemini-api-key` | 上の鍵の値（SecureString、`value_wo`）。lolice の ExternalSecret が 1 回限りの Job に渡す |

## merge の前提

- 本人がプロジェクトを作り、`grant-project.sh boxp-decision-eval-1305` の読み戻しが
  `plan=roles/viewer:OK apply=roles/owner:OK` であること（2026-12-19 に票で確認）。
- PR の plan で、output `billing_account_empty` が `true`、import されるプロジェクトの表示に
  `billing_account` の行が無いこと。請求先が付いていれば precondition で plan が失敗する。
  請求先の読取は CI の実行主体が属する `boxp-terraform-ci` の Cloud Billing API 経由（`../bootstrap.sh` が有効化）。
  同じ読取で `boxp-longhorn-drive` の請求先は表示された（arch#15963 の plan）。
- merge すると apply が走り、その場で実鍵ができる。

## 秘密の残る場所

- state（S3 `tfaction-state`）に鍵の値が 1 か所残る。2 回目以降の plan ファイル（非公開 S3）にも入る。
- plan / apply の表示には出ない（sensitive）。`TF_LOG=DEBUG` は使わない。

## 撤去

1. lolice から Job と ExternalSecret を消す。
2. `key.tf` の資源を消す PR を merge する（鍵と SSM の削除要求が出る。鍵に期限の項目は無く、削除が失効）。
3. プロジェクトと API 有効化を state から外し（`removed` ブロック、`destroy = false`）、次の PR でディレクトリを消す。
   プロジェクト自体を消すかは本人の判断（Terraform からは消さない。`deletion_policy = "PREVENT"`）。

## CI の認証

共通基盤（[`../README.md`](../README.md)）の `tfaction-plan` / `tfaction-apply` を使う。追加の認証設定はない。

## 鍵の作成に要る基盤側の設定

`google_apikeys_key` の呼び出しは、CI の実行主体（サービスアカウント）が属する `boxp-terraform-ci` に割り当てられる。
そこで `apikeys.googleapis.com` が無効だと、測定用プロジェクトで有効でも 403 になる（apply run 50429117742・50429971604）。
本人が 2026-12-19 に `gcloud services enable apikeys.googleapis.com --project boxp-terraform-ci` を実行済みで、`../bootstrap.sh` の一覧にも足した。

## 撤去の進み具合

- 2026-12-19 02:47 UTC: 測定済み（lolice の Job `decision-eval-gemini-1` が合成例 40 件を 1 回送って Completed）。
- 手順 2: `key.tf` を消した（この変更の apply で鍵と SSM `/lolice/decision-eval/gemini-api-key` が削除される）。
  lolice 側の ExternalSecret を消す PR が merge されてから merge する。
- 手順 3（state から外してディレクトリを消す）は次の PR。
- 2026-12-19 03:02 UTC: 手順 2 完了（arch#17049 の apply run 50434979673 で鍵と SSM が削除、2 destroyed）。
- 手順 3 の前半: プロジェクトと API 有効化を `removed` ブロック（`destroy = false`）で state から外した。
  plan は「0 to add, 0 to change, 0 to destroy」で、state から外れる 3 件だけが表示される。
  ディレクトリの削除は次の PR。
