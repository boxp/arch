# BOXP-805: Lean の適用判断と同じ段階で TLA+ の要否も検討する

現行仕様: vault `Projects/lean-spec-driven-testing/standard.md`（機能 `spec-first-development`）。この plan は票ごとの記録で、現行仕様ではない。

## 目的

BOXP-673 で入れた「Lean モデルと実装照合を作るか担当が決める」箇所で、TLA+（TLC でのモデル検査）が要るかも同じ時に決めるようにする。

## 変えるもの

| 場所 | 変更 |
|---|---|
| `docker/codex-workspace/task-board/task_board_runner.bb` の `spec-first-contract-prompt` | Lean の判断の行と適用外の行の間に、TLA+ の判断の行を 1 行足す（候補の条件、必須でない、置き換えない、使う／使わないと理由、使うときの性質と分担を 1 行で残す） |
| `tests/codex-workspace/task-board-runner-boundary-test.bb` | 上の文の位置・候補条件・非必須・理由と分担の記録・Owner 確認を足していないことを確かめるテスト |
| `tests/codex-workspace/MODELS.md` | リポジトリ側の進め方に同じ決まりを書く |
| vault `standard.md` 2 章 | 判断表に TLA+ の列と節を足す（vault 側で直接編集） |

## しないこと

- TLA+ の一律必須化、Owner 確認の追加、既存の Lean・テストの置き換え。
- 過去の票の一括更新、TLC を必須 CI に載せること、新しい CI の追加。

## Spec-first / Lean / TLA+

- Lean は適用しない: runner が担当に渡す指示の文面だけの変更で、状態機械の規則がない。
- TLA+ も使わない: 並行・再試行・順序が効く振る舞いを変えていない（文面だけ）。
- テストの期待値は票の受入条件（同じ時点・候補条件・非必須・理由を残す）から書き、旧 runner で失敗（Red）、新 runner で成功（Green）を確認した。

## 確認

- `bb tests/codex-workspace/task-board-runner-boundary-test.bb`: 旧 runner で新テストが FAIL、変更後 26 tests / 0 failures。
- merge・image 配備後、稼働 runner の `/opt/codex-workspace/task-board/task_board_runner.bb` と次の run が受け取る prompt に TLA+ の行があることを確かめる。
- 運用の確認: 並行・再試行のある変更の例と文言だけの変更の例で、指示どおりに判断すると TLA+ を無条件に要求せず理由が残ることを standard.md の例で示す。
