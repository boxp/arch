# 資料ごとの依頼を確認する

- `DIST=/path/to/web/dist node review1235.mjs` は Chromium で合成応答のみを使う。幅は既定390、PC は `WIDTH=1280`。Playwright は `PLAYWRIGHT` に index.mjs の絶対パスを指定でき、既存ブラウザは `CHROMIUM` で指定する。
- `BFF_DIST=/path/to/bff/dist node review1235-integration.mjs` はビルド済み BFF と runner の適用処理をつなぐ。bb が必要。通常はソースの runner を使い、反映後は `RUNNER=/opt/codex-workspace/task-board` を指定する。Vault は TMPDIR に新規作成し、会話受付だけを模擬する。実票・実モデル・稼働中の書き込み口には接続しない。
- 上記はこのディレクトリの親で実行する。通常の会話への送信を合成応答で確認しても、モデルの回答や担当が実際に修正したことまでは示さない。
