# 資料ごとの依頼の統合検証

- このディレクトリの親で `BFF_DIST=/path/to/bff/dist node review1235-integration.mjs` を実行する。ビルド済み BFF と runner の適用処理をつなぐため、bb が必要。通常はソースの runner を使い、反映後は `RUNNER=/opt/codex-workspace/task-board` を指定する。
- Vault は TMPDIR に新規作成し、会話受付だけを模擬する。MD と PDF の選択内容、再試行と復旧、同時送信、原本の不変性を確認する。実票・実モデル・稼働中の書き込み口には接続しない。
