# runner の分割・競合解消・復元（BOXP-1246）

入口の require、パス固定、CLI はそのまま残す。12 部品の番号は元の定義順を表す。各部品は同じ名前空間で読み込まれ、単独では動かない。テスト用の単一ファイルへの復元もこの順序に従う。

## 同一性の確認

段階 0 の本体と分割直前の 53c8fd8f1 の差分は、自己テストが禁止操作を探す対象を入口と部品の両方にした 1 箇所だけ。PR の squash 後も分割直前の内容を検証できるよう SHA-256 を記す。以下はリポジトリのルートで実行する。作業用ディレクトリには空の場所を指定する。

```sh
p=docker/codex-workspace/task-board/task_board_runner.bb
tool=scripts/task-board-modularization/runner.py
work=$(mktemp -d)
python3 "$tool" join "$p" "$work/task_board_runner.bb"
sha256sum "$work/task_board_runner.bb"
git show "53c8fd8f1:$p" | cmp - "$work/task_board_runner.bb"  # PR の履歴がある場合
python3 "$tool" split "$work/task_board_runner.bb"
cmp "$p" "$work/task_board_runner.bb"
diff -r "$(dirname "$p")/runner" "$work/runner"
```

分割直前の SHA-256 は `65eca9d61b667ade952f6d842ddee8fc7a45a4b1237cbe6ca3d9b4045fd14668`。分割後にロジックを編集した場合、結合結果にはその変更も含まれる。

## 先行する単一ファイルの枝を取り込む場合

1. 対象の枝で変更をコミットし、分割の直前までの main（段階 0 を含む）を先に取り込む。既存の競合は単一ファイル同士で解決する。段階 0 より古い枝では入口のパス固定も確認する。
2. 分割 PR のスクリプトを `git show origin/main:scripts/task-board-modularization/runner.py > "$work/runner.py"` で取得する。上の手順と同じ変数を使い、作業用ディレクトリは新しくする。53c8fd8f1 の自己テスト差分も反映し、`cp "$p" "$work/task_board_runner.bb"` で作業用ファイルを用意する。
3. `python3 "$work/runner.py" split "$work/task_board_runner.bb"` で分割する。目印の重複・順序違い・欠落、4,300 行超過、既存の runner/ はエラーになる。停止時は対象の定義境界を確認する。`python3 "$work/runner.py" join "$work/task_board_runner.bb" "$work/check.bb"` と `cmp "$p" "$work/check.bb"` で保存した内容を検証する。
4. 分割 PR のマージコミットの入口・部品と作業用ファイルを比較し、枝固有の変更を確認する。分割 PR を取り込む際にその差分を該当部品へ反映し、テスト、変異検査、版識別の変更も取り込む。後続の main にある部品を作業用ファイルで一括上書きしない。自己テスト、runner 全ケース、Lean 4 再生を再確認する。

切り戻すときは段階 1 の squash commit を revert する。既存の配備手順で直前の image に戻せる。状態ファイルの移行はない。
