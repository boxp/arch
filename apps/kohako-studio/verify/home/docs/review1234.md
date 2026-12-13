# 箇所別コメントの画面試験

ビルドした web の場所を DIST、Playwright の index.mjs を PLAYWRIGHT に指定し、node review1234.mjs を実行する。引数に合成 PDF のパスを渡すとページ上の点も試す。通信はすべてブラウザー内で応答する。競合の表示は模擬応答を用い、実際の保存と排他は runner の試験で確認する。
