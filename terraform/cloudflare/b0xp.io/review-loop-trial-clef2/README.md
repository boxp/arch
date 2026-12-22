# review-loop-trial-clef2（BOXP-1315、撤去中）

レビュー往復削減の試行（trial-id BOXP-1315-r1）で Clef 2 の予測に使った Workers AI 専用トークンの置き場。
試行は本人の選択（票 BOXP-1315 の CD-08）で 2026-12-22T10:01:06Z に終了した。

- この変更で `cloudflare_account_token` と SSM `/lolice/codex-workspace/clef2-trial-cloudflare-api-token` を削除する。
- 使う側（lolice の `clef2-auth-proxy` と ExternalSecret）の撤去を先に反映してから merge する。
- 削除の apply を確認したら、次の PR でこのディレクトリごと消す。
