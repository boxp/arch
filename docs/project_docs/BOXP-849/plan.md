# BOXP-849: S1 限定試行（Sonnet）を Task Board の起票入口に組み込む

- 背景: BOXP-585 の S1 試行は 2 週間 0/2。起票時に Sonnet にする指示が vault の台帳にしかなく、実際に起票する Hermes の手順に届いていなかった。Owner は選択②「起票手順に組み込む」を選んだ（reply_id=84f654ec-cc9a-4054-aa50-9895bd9c82a5）。
- 仕様（正本）: vault `Projects/model-usage-attribution/s1-intake-spec.md`（spec_feature: task-board-s1-intake）。

## 変更

1. Hermes 用 `task-board.bb create` に `--s1-trial "<理由>"` を追加。適合の判断は Hermes、枠の空き・重複防止は helper が台帳（trial-s1.md 2章の表）を盤 lock＋台帳 lock の中で読み直して決める。
   - 既定担当 `claude-opus` 以外（明示担当）、lane が Backlog/Ready 以外、台帳が読めない、空き枠なし → 指定担当のまま（`kept:*`）。
   - それ以外 → `claude-sonnet`、Summary 先頭に `S1試行 n/2（BOXP-585）`、台帳 n 行目と BOXP-585 Notes に記録。
   - `--s1-trial` が無い create は従来どおり（台帳を読まない）。`--dry-run` は何も書かない。
2. Hermes の SKILL.md に、適合条件 1〜5 と付けない場合（迷う・Owner 指定）を追記。
3. テスト `tests/codex-workspace/task-board-s1-intake-test.bb`（仕様 2〜4 章から期待値。並行 2 process の起票で枠の二重使用がないこと）を CI に追加。

## 変えないもの

既存・進行中の票の担当、runner、既定モデル、ゲート、予算、課金。試行のためだけの票は作らない。

## Lean / TLA+

使わない。判定は 4 入力の純関数でテストが全組み合わせを列挙し、枠の消費は lock 内の 1 回の比較更新（並行 process テストで直列化を確認）。別コンテナからの同時書き込み・vault 同期の後勝ちはモデル化していない（台帳を書くのは Hermes の入口だけ）。

## 反映

merge → hermes-agent image 更新 → Pod 起動時に skill が `/opt/data/skills/note-taking/obsidian-task-board/` へコピーされる。読み戻しは Pod 内 helper の hash 比較と、実 vault への `create --s1-trial --dry-run`（書き込みなし）。
