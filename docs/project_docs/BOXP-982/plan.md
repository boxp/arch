# BOXP-982: 承認済みデザインで kohako-home の Kanban を実装する

方針: vault `Projects/kohako-home/task-board-in-home-971.md`（971/972 改訂）、画面: `kanban-ui-design-973.md`、文言: `kanban-wording-974.md`。
現行仕様: vault `Projects/kohako-home/kanban-board-spec.md`（spec_feature `kohako-home-kanban`）。

## 段階

| 段 | 中身 | 状態 |
|---|---|---|
| 1a（この PR） | BFF: 盤・票の Markdown をファイルのとおり解析し本人だけに返す `GET board`・`GET board/tickets/BOXP-N`（検証用は合成の盤、眼鏡・通知・テロップは 403、GET 以外は 405）。家: 閲覧のみの盤（列・カード・票の欄・鮮度・読み直し・絞り込み・PC/スマホ） | 実装 |
| 1b | lolice: codex-workspace の読み取り口（`{base}/board`・`{base}/tickets/BOXP-N` が `{text}` を返す。:8090、NetworkPolicy は BFF だけ）と BFF の `KOHAKO_KANBAN_BASE_URL` | 次 |
| 1c | 段 1 の配備と実画面確認（Obsidian の盤と列ごとのカードの集合・順番の一致、Obsidian 側の変更が映ること） | 次 |
| 2 | runner の process 内の適用口（見た行の条件・同じ操作ID は 1 回・lock・保留）、BFF の書込口、操作の画面。flag 順: メモ・優先度 → 題名・節・起票・Draft → 並べ替え → 移動・担当・取りやめ | 書込経路の安全性確認後。Lean/TLA+ の要否はこの時に決める |

## 決めたこと

- 段 1 の BFF は vault の写しを持たず、codex-workspace から生の Markdown を受けて解析する（読み取り口は小さく、解析とテストを BFF に置く）。未設定（既定）なら 503 `board_disabled` のままなので、この PR だけを配備しても挙動は変わらない。
- 盤の `***` 後の `## Archive`（BOXP-976 の退避で 2 つある）は、それぞれ閉じた閲覧専用の列として出す。
- 作業開始の確認、票の削除・ごみ箱は未決のまま（段 1 に入れない）。
- Lean/TLA+: 段 1 は Markdown → 列・カードの関数で状態や順序の規則が無いため使わない。期待値は仕様ノートの例から作ったテスト。

## 確認

- `apps/kohako-studio/bff`: `npm test`・`typecheck`・`biome ci`
- `apps/kohako-studio/web`: 同上、`npm run build`
- 実画面: `verify/home/board982.mjs`（合成の盤）＋ Playwright。PC 1440×900・スマホ 390×780。結果は `/home/boxp/verification-artifacts/BOXP-982/stage1/`
