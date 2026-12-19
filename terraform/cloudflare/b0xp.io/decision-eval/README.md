# terraform/cloudflare/b0xp.io/decision-eval

BOXP-1305（CD-03）: Clef 2（Workers AI）を合成例 40 件・1 回だけ測るための一時的なトークン。**測定が済んだら撤去する。**

| もの | 内容 |
| --- | --- |
| `cloudflare_account_token.decision_eval_clef2` | Workers AI Read だけ・このアカウントだけ・`expires_on` で失効 |
| SSM `/lolice/decision-eval/cloudflare-api-token` | 上のトークンの値（SecureString、`value_wo`）。lolice の ExternalSecret が 1 回限りの Job に渡す |

## merge の前提（本人の確認）

- CI 用 Cloudflare トークンに「Account API Tokens Write」があること（無ければ apply が失敗する。権限は足さない）。
- merge すると apply が走り、その場で実トークンができる。

## 秘密の残る場所

- state（S3 `tfaction-state`）にトークンの値が 1 か所残る。2 回目以降の plan ファイル（非公開 S3）にも入る。
- plan / apply の表示には出ない（sensitive）。`TF_LOG=DEBUG` は使わない。

## 撤去

1. lolice から Job と ExternalSecret を消す。
2. このディレクトリの `token.tf` の資源を消す PR を merge する（トークンと SSM の削除要求が出る）。
3. Cloudflare の画面でトークンが無いことを本人が確かめる。
