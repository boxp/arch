# runner の分割・競合解消・復元（BOXP-1246）

段階 1 は全 12 部品の移動を複数の PR に分けてレビューする。この版では01-board-lock、02-recovery-workspace、03-quota-review、04-agents、05-coder-continuation、06-findings-wait、07-handoff、08-process-card、09-worktrees を順に同じ名前空間へ読み込む。入口には require、パス固定、prune-ghq-worktrees! 以降の定義と CLI が残る。部品単独では実行しない。

## 同一性の確認

リポジトリのルートから、空の作業場所で実行する。管理用の retirements.edn は分割対象外。比較元は単一ファイルの 0002dc321 に、禁止操作の自己テストだけを全部品対応にした 32f07893a の差分を適用したもの。分割後にロジックを編集した場合、結合結果にはその変更も含まれる。

```sh
p=docker/codex-workspace/task-board/task_board_runner.bb
tool=scripts/task-board-modularization/runner.py
work=$(mktemp -d)
python3 "$tool" join "$p" "$work/task_board_runner.bb"
git show "0002dc321:$p" > "$work/expected.bb"
git diff 32f07893a^ 32f07893a -- "$p" | patch "$work/expected.bb"
cmp "$work/expected.bb" "$work/task_board_runner.bb"
python3 "$tool" split "$work/task_board_runner.bb"
cmp "$p" "$work/task_board_runner.bb"
diff -r -x retirements.edn "$(dirname "$p")/runner" "$work/runner"
```

## 先行する単一ファイルの枝を取り込む場合

1. 枝の変更をコミットし、分割直前の main（段階 0 を含む）までを先に取り込む。既存の競合は単一ファイル同士で解決する。段階 0 より古い枝では入口のパス固定も確認する。
2. 上と同じ変数を使い、新しい作業場所を用意する。分割 PR のマージコミットを merge に指定し、`git show "${merge}:$tool" > "$work/runner.py"` でその版のスクリプトを取得する。`cp "$p" "$work/task_board_runner.bb"` で作業用ファイルを用意する。
3. `python3 "$work/runner.py" split "$work/task_board_runner.bb"` で分割する。目印の重複・順序違い・欠落、部品の 4,300 行超過、既存の runner/ はエラーになる。停止時は対象の定義境界を確認する。`python3 "$work/runner.py" join "$work/task_board_runner.bb" "$work/check.bb"` と `cmp "$p" "$work/check.bb"` で保存した内容を検証する。
4. 分割 PR のマージコミットの入口・部品と作業用ファイルを比較し、枝固有の変更を確認する。分割 PR を取り込む際にその差分を該当部品か入口へ反映し、関連するテストや版識別の変更も取り込む。後続の main にある部品を作業用ファイルで一括上書きしない。自己テスト、runner 全ケース、Lean 4 再生を再確認する。

切り戻すときは該当する squash commit を新しい順に revert する。既存の配備手順で直前の image に戻せる。状態ファイルの移行はない。
