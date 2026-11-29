# BOXP-814: 票の担当の手動変更を Task Board のカード表示へ反映する

## 観測

- BOXP-799: 票 `board_rev` とカード `rev::` はどちらも `mx152c3r-54d3` で一致していた。票 `assignee: claude-opus`、カード `assignee::boxp`。実 run は claude-opus で動いた（runner は票を正本として着手判定するため）。
- 原因: rev は helper が lane / 担当を変えたときにしか発行しない。runner の `sync-ticket-statuses!` は rev が一致しているとき、盤の lane を票の `status` へ写すだけだった。票の `assignee` をカードの `assignee::` へ写す経路はどこにもなかった。Obsidian で票の frontmatter を手で直すと rev は変わらないので、カードの表示だけが古いまま残る。
- 影響範囲（2026-11-29 時点、done 以外）: rev 付きの不一致は BOXP-799 だけ。rev のない旧カードで「カードは agent、票は boxp」のもの（BOXP-161/162 など）がある。これは BOXP-357 で意図表示として残すと決めたもので、上書きしない。

## 方針（現行仕様: vault `Projects/task-board-assignment-integrity/spec.md`）

- 正本は BOXP-357 のまま変えない。担当は票、lane は盤、rev 不一致は保留して修復する。
- runner は票ごとに直前の観測（rev 対、票の担当、カードの担当）を runner root の `assignee-observations/` に保存する。次の遷移のときだけ、カードの `assignee::` を票の担当で書き換える。
  - 前回は票とカードの担当が一致していた
  - rev 対は変わっていない
  - カードの担当は前回のまま
  - 票の担当だけが、空でない別の値に変わった
- 次の場合は書き換えない（一括上書きしない）。初回の観測、配備前からの不一致、カードだけの変更、両側の変更、rev 不一致で保留中、カードの重複。
- 書き込みは盤 mutex → vault lock の中で読み直し、観測時と同じときだけ行う比較更新にする。カードの他の属性、票、lock、claim、進行中の run には触れない。
- BOXP-799 の既存の不一致は手で直さない。run 完了時の `move-card!` が担当と rev をそろえて書くので、そこで揃う見込み。

## Lean / TLA+

- Lean: 使わない。判定は直前と今の観測 2 つを入力にする純関数で、入力の組み合わせは直接テストで全部並べられる。
- TLA+: 使わない。書き込みは 1 回の比較更新で、replica 間の後勝ち同期は既存の盤書き込み（`sync-board-statuses!`）と同じ条件にとどまる。新しい interleaving は増えない。実際の並行性は扱っていない。

## 検証

- `tests/codex-workspace/task-board-assignee-projection-test.bb`: 判定表を全部並べたものと、仮の vault で通しで動かすもの（例 1〜6、再起動、`--ticket` の限定、比較更新の失敗）。vault writer lock の有無の両方で実行する。
- 既存の runner suite、boundary、vault-writer テスト。
- 配備後、実 vault で票の担当を手で変え、次の tick でカードの `assignee::` だけが変わることを確認する。
