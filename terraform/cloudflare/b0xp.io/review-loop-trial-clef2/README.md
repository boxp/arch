# review-loop-trial-clef2（BOXP-1315）

レビュー往復削減の試行（trial-id BOXP-1315-r1、2026-12-19T08:00:19Z〜2027-02-13T08:00:19Z）で、
Clef 2 の予測を並走させるための Workers AI 専用トークン（本人承認: 票 BOXP-1315 の CD-05、追加課金は月 100 円まで）。

- 資源: `cloudflare_account_token`（Workers AI Read のみ、期限 2027-02-14T08:00Z）と SSM `/lolice/codex-workspace/clef2-trial-cloudflare-api-token`。
- 使う側: lolice `argoproj/codex-workspace` の `clef2-auth-proxy`（envoy）だけ。Runner は鍵を持たず、`http://127.0.0.1:13010/clef-2` に特徴量 7 項目だけを送る。
- 仕様: Obsidian `Projects/review-loop-trial/spec.md` §8。
- 撤去: 試行終了の回収で、lolice の中継と ExternalSecret を消す PR → このディレクトリの資源を消す PR の順。撤去が遅れてもトークンは期限で失効する。
