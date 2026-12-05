# BOXP-1043: kohako-home に本人限定・閲覧専用の Incident Board を実装する

- 設計: vault `Projects/kohako-home/incident-board-ui-design-1022.md`（BOXP-1022、本人が推奨案で進めると回答）
- 現行仕様: vault `Projects/kohako-home/incident-board-spec.md`（spec_feature `kohako-home-incident-board`）

## 方針

- 盤の中で Task Board ↔ Incident Board を切り替える（上の帯は変えない）。障害は状態ごとの一覧（対応中 → Follow-up → Resolved）＋広い詳細。
- 閲覧のみ。書く操作は出さない。読めるのは本人だけ（検証用の身元には合成の障害だけ）。
- 読む経路: BOXP-1017 段 2 で本番に入ったノートの読み取り口（`/notes`、本人だけ・BFF だけが届く）を BFF が使い、`Incidents/Incident Board.md` と `Incidents/Tickets/INC-N.md` だけを読む。読み取り口・届く相手・読める範囲は広げない（lolice・codex-workspace の変更なし）。設計 1022 は専用の口を推奨していたが、理由（段 2 の本番反映待ち）が解消したため、範囲を広げない既存の口を選んだ。

## 実装

| 段 | 内容 |
|---|---|
| BFF | `incidents.ts`（盤・票の解析、合成の障害）、`GET /kohako/api/v1/incidents`・`/incidents/INC-N`（本人・検証用だけ、`private, no-store`） |
| web | `incident.ts`・`incident.css`（切替・一覧・詳細・節へ飛ぶ・戻り方）、`board.ts`（`#incident` の経路・リンクの戻り先）、`markdown.ts`（障害のパスと本文の `INC-N` を `#incident` へ）、`linknav.ts`（`INC-N へ戻る`・`一覧へ戻る`） |
| 検証 | 単体（bff `incidents.test.ts`、web `incident.test.ts`、期待値は仕様の表と例）、実ブラウザー `verify/home/incident1043.mjs`（PC・スマホ、合成データ、モック BFF） |

## 範囲外

- 上の帯の印、書く操作、Synthetic・Runbooks の表示、本番反映（arch main へのマージで自動反映されるため、マージは本人の明示の承認後）。
- Lean・TLA+: 使わない（書き込み・並行なし。一覧の並びと行き先は入力から決まる関数、戻り方は既存の LinkNav を使う）。
