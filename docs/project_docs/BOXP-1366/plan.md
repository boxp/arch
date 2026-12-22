# BOXP-1366 Claude Opus・Sonnet 5.6 への移行

1. Claude Code 2.1.352 は両 ID を内蔵していない。まず両 ID を確認した 2.1.354 を配備し、対象の min-cli を合わせる。モデル指定は 5.5 に保つ。
2. 配備 CLI で両候補を個別に検証する。認証・保持条件が現契約で変わらないことを確認し、自動更新の判定を緩めずに進める。実モデル、ツール往復、完了判定のいずれかが不一致なら旧版を維持する。
3. 合格後に対象の pin を更新し、5.5 を previous に残す。共通カタログは Novel Board も読むため、適用範囲を確認する。独立レビュー用の指定と Fable は変更しない。
4. 各段階で CI とレビューを通し、通常配備後に新規実行でモデルと結果を再確認する。失敗時は旧版に戻す。

## 配備前の確認

[公式リリースノート](https://platform.claude.com/docs/en/release-notes/overview)に従い、思考を無効化せず、ツール定義と既存の会話を途中で書き換えない。runner は新しいプロセスで継続し、独自の strict schema を指定しない。

2.1.354 の stream-json で両候補とも個別に echo を 2 往復し、assistant と modelUsage が指定 ID のみ、result が success、is_error が false、end_turn、終了コード 0、完了マーカー一致を確認した。配備後の確認は別途行う。
