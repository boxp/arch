# BOXP-1017: kohako-home 内で票詳細と Markdown プレビューを開く

設計（本人了承済み）: vault `Projects/kohako-home/ticket-link-note-preview-993.md`（BOXP-993）。

## 段の分け方

| 段 | 内容 | repo |
|---|---|---|
| 1（この PR） | 票と盤のリンクを「名前＝家の中（`#board/BOXP-N`・`#board`）＋独立した `Obsidianで開く`」に。票の欄の頭（`‹ 〇〇へ戻る`・`Obsidianで開く`・`×`）、リンクから開いた時だけ履歴を積み `×` で開く前の画面へ戻す、盤の外の票の場所表示 | arch（web のみ） |
| 2 | codex-workspace の読み取り口に `GET /notes?path=`（`.md` 限定・実体が vault 内・2 MiB 以下）、家の BFF `GET /kohako/api/v1/notes`（本人のみ・検証用は合成のみ）、読むだけのプレビュー、設定を `家の中で見る`／`Obsidianで開く` にして GitHub を無くす | lolice → arch |

- 段 1 の間、ノートのリンクは今の形（Obsidian＋GitHub）のまま。プレビューが出る前に家の外で読む手段を消さない。
- 本番反映は段 1 のみ本人承認済み（CD-03）。段 2 は通常の CI・レビュー・検証環境での確認まで。

## 仕様（現行仕様ノートに先に追記）

- `Projects/kohako-home/note-link-spec.md`「票と盤のリンクを家の中で開く（BOXP-1017 段 1）」
- `Projects/kohako-home/kanban-board-spec.md`「リンクから票を開く（BOXP-1017 段 1）」

## Lean・TLA+

使わない。リンクの行き先はパスからの入出力の関数、場所の表示は盤と status からの関数、戻り方は「1 つ積んで 1 つ戻る」「× で積んだ分を全部戻る」で、仕様の例の表を直接のテストにした（履歴は代わりの部品で再現）。書き込み・複数 process の並行は無い。

## 本番反映（段 1 のみ本人承認済み）

本人が家の通知で段 1 の本番反映を承認した（BOXP-1017 CD-03、2026-12-04）。この PR に限り、通常の CI とレビューの阻害所見を解消した後にマージし、次の自動反映経路で本番へ反映して、復帰と票詳細・戻る動作を本番で確かめる。

1. `.github/workflows/build-kohako-studio-image.yml` が `apps/kohako-studio/**` の main への push で `ghcr.io/boxp/arch/kohako-studio:latest` などをビルドし、公開する
2. lolice の `argoproj/argocd-image-updater/imageupdaters/kohako-studio.yaml`（`newest-build`）が新しいタグを lolice main に書き戻す
3. lolice の `argoproj/kohako-studio/application.yaml` は `syncPolicy.automated` で自動同期する。BFF は 1 レプリカの Recreate なので、更新中は一時的に止まる（本人承認の範囲内）

- マージ前に、関係する鍵の交換や本番停止の作業と重ならないことを確かめる。
- 反映後: Argo CD の同期と BFF・web の Pod の Ready、家が開けること、票リンク → 票の欄 → `‹`・`×` で開く前へ戻ることを本番で確かめる。
- 反映経路の切り離し・認証の緩和はしない。段 2（プレビュー）は未マージの実装・検証までで、本番反映しない。段 2 が出るまでノートの `GitHubで見る` は残す。
