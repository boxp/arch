# BOXP-1497 作業条件の正本を票の Conditions 本文に一本化する

現行仕様（正本）: Obsidian vault `Projects/task-board-conditions/spec.md`。この文書は変更の計画と戻し方だけを書く。

## 変えること

| 対象 | 前 | 後 |
|---|---|---|
| Conditions の直接編集 | `conditions_seal` と違う間、done・merge・配備を止め、`conditions accept` を求める | そのまま反映。担当が新しい版を読んで ack するまでだけ保留 |
| 空のチェック行・形の違う行 | 読めない行として止める | 空は無視、他は書かれたまま制約として読む |
| 効力のある承認 | 票全体に問題が無いこと | 項目ごとに、本人経路の登録と同じ内容であること（`approval-in-force?`） |
| 効力の無い承認 | 止める | 許可に数えない。止めない |
| 外れた制約 | 止める | 止めない。引き継ぎ・配備前提・レビュー承認範囲は、本人経路の取消まで外れない |
| 履歴 | `accept` のときだけ Notes | run の開始・終了と各命令が `[direct-edit]` で Notes に残す |

変えないもの: 本人経路だけが【承認】を登録できること、担当が本人由来の項目を取り消せないこと、未受領の版での merge・配備の拒否、ticket lock と実行の排他、レビュー・CI の関門、BOXP-588 の Notes 省略の対象。

## 移行

既存票は書き換えない。2026-12-28 の時点で、未完了の票に封印との不一致・封印の無い【承認】は 0 件。古い封印はそのまま読める。

## 配備

1. merge で codex-workspace と hermes-agent の image が作られ、GitOps で入れ替わる。
2. Hermes の稼働コピー（`/opt/data/skills/note-taking/obsidian-task-board`）は init が「無いときだけ」写すので、配備後に控えを取って helper と SKILL.md を image の版に更新する（BOXP-588 と同じ手順。再起動しない）。
3. 隔離した検証票で、編集 → 担当への反映 → Notes の記録までを確かめる。

## 戻し方

PR を revert して両 image を配備し直し、Hermes の稼働コピーは控えから戻す。新しい記録（`x…`・`gone`・`withdrawn`）は旧版では「記録と違う」と読まれ、止まる側に倒れる。該当票は旧版の `conditions accept`（本人経路）で解ける。
