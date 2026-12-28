# BOXP-1341 Hermes Agent のセキュリティ更新

1. [上流の勧告](https://github.com/NousResearch/hermes-agent/security/advisories/GHSA-jhq9-2fj9-wjvq) と配備版を照合し、v1.0.8 のタグとマルチアーキテクチャ用 digest を固定する。v1.0.6 向けの #16788 との二重取り込みを避ける。
2. 上流タグの dockerManifestDigest との一致、Sunrise テスト、CI の候補イメージビルドと通知回帰を確認する。
3. レビューと CI の通過後にマージし、GHCR への公開、lolice の自動更新、稼働 Pod のイメージと Ready 状態を照合する。
4. Cloudflare Access、OIDC の自動転送、会話とツールの復帰を確認する。本人ブラウザでの追加入力なしのログインと既存会話一覧は、機械的な確認結果と区別して記録する。
