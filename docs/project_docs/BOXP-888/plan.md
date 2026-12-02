# BOXP-888 Crystal701 に時計・runner 状態・残り枠を表示する（第2段階の計画）

- 仕様: vault `Projects/kohako-home/crystal701-clock-spec.md`（spec index `crystal701-clock`）。設計: `crystal701-status-clock-design-888.md`。
- 実装: `apps/kohako-studio/crystal701/`（bb）。通常の家（web・bff）は変えない。
- 手順: 仕様の例 → テスト（値→表示、偽の端末で各段の失敗を列挙）→ 実装 → golyat-4 で生成のみ試験 → 単発の実機差し替え → 通れば 10 分ごとの timer を常設（CD-04）→ 連続更新と失敗時の復帰を確認 → 本人の目視（時計の差・読みやすさ・電池）。
- Lean: 使わない（直列手順で、全失敗経路をテストで列挙できる）。TLA+: 使わない（run 入口の排他ロック R8 で 1 本ずつ、並行の入れ違いなし）。
- 守ること: 書込先は 10d6:1101・ActDisk・UUID 30B3-0FEA のみ、port5 のみ切替、カードリーダ不触、kohako-idle-home.mp4 は golyat-4 に sha256 一致の写しがある時だけ端末から外す、退避済み原本は不触。新しい権限・課金・公開なし。
