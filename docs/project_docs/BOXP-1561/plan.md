# BOXP-1561 票ごとの Astra persistent

## 目的と手順

1. BOXP-1213 で維持した担当名の接尾辞 low / medium / high は残す。担当を変えず、本人が明示した親 run だけを対象にする。
2. Vault の現行仕様 `Projects/task-board-astra-effort/spec.md` に従い、本人承認、引数、実効判定の順でテストしてランナーに接続する。
3. CLI の模擬応答でツール実行の可否を比較する。本番反映と親票への登録は本人の承認後に行う。

## 運用

- 本人経路で対象票の Conditions に【承認】を登録する。本文は単独で `codex-astra effort=persistent`。本人の返信を示す reply-id または event が必要。Summary、手入力の承認、他票の承認では有効にならない。解除は本人経路で取消。担当は `codex-astra` のまま。
- 有効時だけ親の `codex exec` に `--model gpt-6.3-astra --effort persistent` を渡す。承認無効、担当違い、フックの信頼を自動設定できない実行環境では起動を止める。
- PreToolUse で当該 run の thread.started、フック、セッションの ID を照合し、当該 turn_id の turn_context が指定どおりのときだけツールを許可する。拒否・確認なしは blocked。Notes と summary.edn の astra-effort に判定を残す。作業者も開始時に実効を記録する。
- CLI 0.180.0 のローカル模擬 Responses では persistent は専用の指示と送信メタデータに現れ、送信本文の reasoning.effort は disabled だった。照合対象は CLI のセッション設定であり、サービス内部の推論量の保証はできない。
- BOXP-1560 は反映確認と指定登録を済ませてから依存待ちを解く。親票の各実行で確認できるまで制作しない。追加費用・本番変更・制作物の採用等の承認を兼ねない。
