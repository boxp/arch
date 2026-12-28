# BOXP-1415: Grok の週間利用枠を既存の監視・家の表示へ統合する

現行仕様（正本）: Obsidian `Projects/kohako-home/grok-subscription-usage-spec.md`。BOXP-637（Antigravity）と同じ経路に載せる。

## 取得
- `grok usage` はこの環境では枠を返さない（1.0.116）。runner が公式 CLI を `grok agent --no-leader stdio` で起動し、
  `initialize` と `_x.ai/billing` だけを送る。セッション・プロンプト・生成なし。
- 動画用ログイン `~/.grok-video` を使う。資格情報は読まず、API 鍵の env は渡さない。標準入力を閉じて自然終了を待つ。
- `CODEX_TASK_BOARD_GROK_USAGE=true` の opt-in、既定 600 秒に 1 回。間引き・排他・失敗時の保持は Antigravity と共通の関数。

## 出力
- `provider="grok",limit="weekly",name="grok_7d"` の既存 `ai_subscription_window_*` / `source_*`、`plan_info`。
- 使用率が応答に無いときは出さない（0 にしない）。100% で status=rejected。
- `ai_subscription_video_calls`: この週に終わった動画ツールの呼び出し回数（実測。成功数ではない）。
- 動画 1 本ごとの枠の消費は CLI から取れない。Grafana では「使用率 ÷ 回数」を推定と明記して別に出す。

## 変更箇所
- arch: 収集（`ai_subscription_usage.bb`、runner の metrics tick）、家の BFF / web（Grok共有の枠、全枠の「残り」）。
- lolice: runner の opt-in env、`ai-ops-quality` の Grok の段と説明。

## 切り戻し
lolice の `CODEX_TASK_BOARD_GROK_USAGE` を外すと取得が止まる。表示は「不明」になる。
