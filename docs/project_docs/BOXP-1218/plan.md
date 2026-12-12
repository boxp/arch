# BOXP-1218: コハコの Hermes 既定モデルを GPT-6.3 Astra へ更新する（比較の入口）

## 目的（TD-01、本人訂正 2026-12-12）
本番の既定（gpt-6.2-sol）を変えずに、Hermes の別 session で 6.2 Sol と 6.3 Astra を同じ条件・既存サブスクだけで実比較する。
会話・ツールの品質と利用枠の消費がおおむね同等以上と根拠をもって言えれば既定を 6.3 Astra へ切り替え、実動作まで確かめる。
差が大きい・判断できない時は現行を維持して報告する。

## この PR（arch）
- 家の BFF に「検証用会話（principal verifier）だけが、設定で許したモデルの別 session を使える」入口を足す。
  - `KOHAKO_VERIFY_MODELS=provider:model,...`（最大 4、未設定なら無効）。
  - header `x-kohako-model` でモデル別の会話を選ぶ。session は `kohako-verify-<開始時刻>m<n>`、保存も別。
  - verifier 以外・設定に無いモデルは 400 `model_not_allowed`。家の会話・試行・Hermes の既定は変えない。
- 仕様: vault `Projects/kohako-home/model-trial-spec.md`「検証用会話のモデル指定」（例 V1〜V9）。テストはその例から書いた。
- Lean/TLA+: 付けない（1 入力 1 出力の振り分けと設定の読み取りで、順番に依る決まりが無い）。

## 続く手順
1. lolice で `KOHAKO_VERIFY_MODELS=openai-codex:gpt-6.2-sol,openai-codex:gpt-6.3-astra` を設定（別 PR）。
2. 配備後、検証用会話で同じ課題を 2 モデルに送り、応答・ツール利用・失敗・所要時間・トークン（Langfuse/ClickHouse）と Codex 週枠の実測（`ai_subscription_window_used_percent{provider="codex"}`、1% 刻み）を比べる。
3. 同等以上なら lolice の起動時処理（PYMODEL、新 REVISION で gpt-6.2-sol → gpt-6.3-astra）で既定を切り替え、新規処理・既存会話・通知返信で実モデルを確かめる。
4. 退行時は REVISION を変えて戻す（default-model-spec の例 10）。

## 既知の懸念
本番 Hermes v1.0.0 は openai-codex の gpt-6.3-astra を知らない（effort は旧世代の段階、6.2/Astra 用の要求の整え方が当たらない）。上流 v1.0.3/main も openai-codex 向けは未対応。比較の最初の 1 発言で 400 などを確かめる。
