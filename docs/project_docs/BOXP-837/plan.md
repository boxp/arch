# BOXP-837: Task Board の PR レビューに案件の前提と Obsidian 参照を渡す

## 背景

BOXP-826 / 834 で、PR gate の codex review は PR URL と diff しか受け取らず、票の目的・受け入れ条件・確定済みの判断（Conditions）・関連 PR と配備順を知らないまま判定していた。複数 repo の PR（arch#15920 と dotfiles#96）も別々に審査された。

## 仕様

Obsidian vault `Projects/task-board-review-context/spec.md`（現行仕様）。

## 方針

1. runner が審査する PR ごとに、run ディレクトリ内に `review-context-<repo>-<N>/` を作る。
   - `ticket.md`: 票の Summary / Acceptance Criteria / Conditions / Context / Plan と Notes 末尾 12 行（上限つき・秘密を伏字化）
   - `related-prs.md`: 同じ gate の全 PR（題名・状態・head・変更ファイル名）
   - `refs/`: 票が参照する `Projects/`・`Tickets/` 配下の note（1 段・最大 12 件・256KB 以下・秘密らしい名前は除外・参照先の票は Notes を除く）
   - `manifest.md`: 入れた資料と入れられなかった参照（未確認）の理由
2. codex review は `--cd <資料束>` で実行し、prompt に票の核（Summary/AC/Conditions）・関連 PR・資料一覧・未確認一覧を足す。重要度の決まりは変えない。
3. 出力契約に `CODEX_REVIEW_UNVERIFIED: <参照> | <確認できなかったこと>` を追加。非ブロッキングだが gate メッセージに件数を出し、成果物に残す。欠けた欄は判定不能。
4. 資料束が作れない場合は従来どおり diff だけで審査し、`review context unavailable (理由)` を明示。
5. codex の権限（sandbox 設定）は変えない。コンテナ内では read-only sandbox（bwrap）が使えないため OS 境界は追加しない。vault のパスは渡さない。

## Lean / TLA+

使わない: 票と note から資料束と prompt を作る入力→出力の関数と、LLM の応答で決まる判定で、順序・並行の規則がない。直接テスト（`tests/codex-workspace/task-board-review-context-test.bb`）で例を列挙する。

## 検証

- 新テスト: 実装前に失敗 → 実装後に通過
- 既存: review-findings / same-file-review / boundary / runner-test.sh の回帰
- 隔離 vault で BOXP-826 相当（arch#15920 + dotfiles#96）の実 codex review 呼出しを、資料あり / 仕様 note 欠落の 2 条件で実施
