# terraform/cloudflare/b0xp.io/aux-eval-clef2

BOXP-1459（CD-02）: Hermes 補助判定の候補 Clef 2（Workers AI）を、無害な固定例 3 件と架空の合成例 60 件・各 1 回だけ測るための一時的なトークン。

> **測定は 2026-12-27 に済んだ。** `token.tf` を消してトークンと SSM を削除する。apply の `2 destroyed` を確かめたら、このディレクトリも消す。下の表は撤去前の内容。

| もの | 内容 |
| --- | --- |
| `cloudflare_account_token.aux_eval_clef2` | Workers AI Read だけ・このアカウントだけ・2027-01-10T00:00Z に失効 |
| SSM `/lolice/aux-eval-clef2/cloudflare-api-token` | 上のトークンの値（SecureString、`value_wo`）。lolice の中継 `aux-eval-clef2-relay` だけが ExternalSecret 経由で持つ |

merge すると apply が走り、その場で実トークンができる。

## 秘密の残る場所

- state（非公開 S3 `tfaction-state`）にトークンの値が 1 か所残る。2 回目以降の plan ファイル（非公開 S3）にも入る。失効と削除で無害にする。
- plan / apply の表示には出ない（sensitive）。`TF_LOG=DEBUG` は使わない。

## 撤去

1. lolice から中継と ExternalSecret を消す。
2. `token.tf` の資源を消す PR を merge し、apply の `2 destroyed` を確かめる。
3. このディレクトリを消す。

比較が失効日までに終わらない見込みでも、放置せずに撤去する。
