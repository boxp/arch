# 資料ごとの依頼を確認する

- `DIST=/path/to/web/dist node review1235.mjs` は Chromium で合成応答のみを使う。幅は既定390、PC は `WIDTH=1280`。Playwright は `PLAYWRIGHT` に index.mjs の絶対パスを指定でき、既存ブラウザは `CHROMIUM` で指定する。
- コマンドはこのディレクトリの親で実行する。通常の会話への送信を合成応答で確認しても、モデルの回答や担当が実際に修正したことまでは示さない。
- BFF と runner をつなぐ試験は[統合検証の手順](review1235-integration.md)を参照する。
- BOXP-1237 では相談時の説明、ひとこと「レビューしたので差し戻してください」の送信と、会話への到達表示も確認する。
