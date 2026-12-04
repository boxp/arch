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

## 段 2（ノートのプレビュー）: 未マージの実装・検証まで

段 1 は 2026-12-04 に本番反映済み（sha-18e89bc、本番配信バンドルで実ブラウザ検証 49 項目 PASS）。段 2 は本人承認（CD-03）の範囲が「実装・検証まで」なので、**どの PR も gate を通ってもマージしない**（main マージで本番へ自動反映されるため。CD-04）。

1. lolice: codex-workspace の読み取り口 8091 に `GET /notes?path=`（boxp/lolice#1688）。仕様 `kanban-board-spec.md`「通常ノートを 1 件読む」。
2. arch BFF（この PR の最初の段）: `POST /kohako/api/v1/notes`（JSON 本文 `{path}`。パスは題名を含むので URL に載せず、nginx のどのログにも出さない。URL にクエリが付いた要求は 400）。本人は読み取り口のノート、検証用は合成の 3 つだけ、眼鏡・通知・テロップは 403。パス検査を BFF でも行う。`KOHAKO_NOTE_BASE_URL` が無い間は 503 `note_disabled`（盤の設定とは別）。`cache-control: private, no-store`、本文・パスをログに書かない。仕様 `Projects/kohako-home/note-preview-spec.md`。
3. arch web（この PR、実装済み）: ノートリンクを「名前＝家の中（`#note/…`）＋`Obsidianで開く`」に、プレビューの面（表・プロパティ・チェックの印・目次・失敗時の表示・戻る/×）、設定 `家の中で見る`（`home`、既定）／`Obsidianで開く`。保存は新しい鍵 `noteTarget`（前の鍵 `noteOpen` は既定 `obsidian` が全端末に保存されていて本人の選択と区別できないため読まない）。GitHub の撤去。BFF に `GET /kohako/api/v1/notes/status`（設定の有無だけ）を足し、ノートが使えない間はノートの名前を Obsidian だけにする（押しても何も起きない部品は出さない）。仕様は note-link-spec「ノートのリンクも家の中で開く（BOXP-1017 段 2）」と note-preview-spec「家の画面（プレビュー）」に先に足した。
4. 検証: 合成のノートと BFF モックで PC・スマホ・幅 320 の実ブラウザ検証（`verify/home/note1017.mjs` 62 項目、段 1 の `link1017.mjs` を段 2 の形に更新して 49 項目、すべて PASS、外部通信なし）。実在のノートは使わない。証跡はリポジトリ外 `/home/boxp/verification-artifacts/BOXP-1017/stage2-note-preview/`・`stage2-link/`。

Lean・TLA+ は使わない（BFF・読み取り口はパスと身元から 1 回の応答を決める入出力の関数で、状態・並行がない。画面の戻り方は段 1 と同じ 2 規則（LinkNav）で、仕様の例の表を直接テストと実ブラウザーの手順にした。リンクの形・表・frontmatter・目次・失敗表示も入出力の関数として表を直接テストにした）。
