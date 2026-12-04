# BOXP-1017: kohako-home 内で票詳細と Markdown プレビューを開く

設計（本人了承済み）: vault `Projects/kohako-home/ticket-link-note-preview-993.md`（BOXP-993）。

## 段の分け方

| 段 | 内容 | repo |
|---|---|---|
| 1（この PR） | 票と盤のリンクを「名前＝家の中（`#board/BOXP-N`・`#board`）＋独立した `Obsidianで開く`」に。票の欄の頭（`‹ 〇〇へ戻る`・`Obsidianで開く`・`×`）、リンクから開いた時だけ履歴を積み `×` で開く前の画面へ戻す、盤の外の票の場所表示 | arch（web のみ） |
| 2 | codex-workspace の読み取り口に `GET /notes?path=`（`.md` 限定・実体が vault 内・2 MiB 以下）、家の BFF `GET /kohako/api/v1/notes`（本人のみ・検証用は合成のみ）、読むだけのプレビュー、設定を `家の中で見る`／`Obsidianで開く` にして GitHub を無くす | lolice → arch |

- 段 1 の間、ノートのリンクは今の形（Obsidian＋GitHub）のまま。プレビューが出る前に家の外で読む手段を消さない。
- 本番反映はこの票の対象外。通常の CI・レビュー・検証環境での確認まで。

## 仕様（現行仕様ノートに先に追記）

- `Projects/kohako-home/note-link-spec.md`「票と盤のリンクを家の中で開く（BOXP-1017 段 1）」
- `Projects/kohako-home/kanban-board-spec.md`「リンクから票を開く（BOXP-1017 段 1）」

## Lean・TLA+

使わない。リンクの行き先はパスからの入出力の関数、場所の表示は盤と status からの関数、戻り方は「1 つ積んで 1 つ戻る」「× で積んだ分を全部戻る」で、仕様の例の表を直接のテストにした（履歴は代わりの部品で再現）。書き込み・複数 process の並行は無い。
