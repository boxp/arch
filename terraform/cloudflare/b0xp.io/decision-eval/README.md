# terraform/cloudflare/b0xp.io/decision-eval

BOXP-1305（CD-05）: Clef 2（Workers AI）を合成例 40 件・1 回だけ測るための一時的なトークン。**測定が済んだら撤去する。**

| もの | 内容 |
| --- | --- |
| `cloudflare_account_token.decision_eval_clef2` | Workers AI Read だけ・このアカウントだけ・`expires_on` で失効 |
| SSM `/lolice/decision-eval/cloudflare-api-token` | 上のトークンの値（SecureString、`value_wo`）。lolice の ExternalSecret が 1 回限りの Job に渡す |

## merge の前提（本人の確認）

- CI 用 Cloudflare トークンに「Account API Tokens Write」があること。本人が 2026-12-19 に追加し（CD-05 で追加と保持を承認）、同日 01:36 UTC の plan が権限グループの読取を通って成功した（それまでは 403 code 9109）。発行（書込）が通るかは apply で確かまる。通らなければ apply が失敗し、何も作られない。
- merge すると apply が走り、その場で実トークンができる。

## 秘密の残る場所

- state（S3 `tfaction-state`）にトークンの値が 1 か所残る。2 回目以降の plan ファイル（非公開 S3）にも入る。
- plan / apply の表示には出ない（sensitive）。`TF_LOG=DEBUG` は使わない。

## 撤去

1. lolice から Job と ExternalSecret を消す。
2. このディレクトリの `token.tf` の資源を消す PR を merge する（トークンと SSM の削除要求が出る）。
3. Cloudflare の画面でトークンが無いことを本人が確かめる。

## 撤去の進み具合

- 2026-12-19 03:00 UTC: 測定済み（lolice の Job `decision-eval-clef2-1` が合成例 40 件を 1 回送って Completed）。
- 手順 2: `token.tf` を消した（この変更の apply でトークンと SSM `/lolice/decision-eval/cloudflare-api-token` が削除される）。
  lolice 側の ExternalSecret を消す PR（boxp/lolice#2043）が merge されてから merge する。
- ディレクトリの削除は次の PR。CI 用トークンの「Account API Tokens Write」は本人の承認（CD-05）で残す。
