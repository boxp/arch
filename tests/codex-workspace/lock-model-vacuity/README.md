# ロックモデルの空虚性・到達性・期待結果の比較試行（BOXP-1003）

`../lock-model/` の Lean モデル（Task Board runner の ticket lock と計画停止・再起動）を題材に、
「定理は通るのに何も約束していない」状態を見抜く検査を、正常モデルと意図的に壊した合成モデルで比べるための道具。
**必須 CI ではない**。lock-model 本体・runner・workflow は変えない（変異は一時ディレクトリのコピーにだけ入れる）。
結果と推奨: Obsidian `Projects/lean-spec-driven-testing/vacuity-trial-lock.md`、計画: `docs/project_docs/BOXP-1003/plan.md`。

| ファイル | 役割 |
|---|---|
| `Checks.lean` | モデルの末尾に連結する検査。`#vacuity`（自動の空虚性検査）、具体例への定理の適用、期待結果の照合用関数 |
| `oracle.txt` | 人が仕様から書いた操作列と各操作後の期待（10 件）。モデルや生成物から写していない |
| `run.sh` | 正常モデル（`base`）と変異 M1〜M6 で、既存の検査と上の検査を全部流し、`summary.tsv` にまとめる |
| `lean-toolchain` | `../lock-model/lean-toolchain` と同じ版（elan 用） |

## 検査

| 記号 | 内容 | 「見つかった」の意味 | 「見つからない」の意味 |
|---|---|---|---|
| V0 | ATP Checkers の VacuousCheck と同じ形: 前提だけから `False` を `omega` → `grind`（定義は展開しない） | 前提が矛盾する（証明済み） | 不明（満たせる証拠ではない） |
| V1 | V0 を、モデルの定義（`ownOf`・`stale`・`mine` 等）を展開し owner で場合分けしてから試す | 前提が矛盾する（証明済み） | 不明 |
| V2 | V1 に不変条件 `Good s` を前提として足す。`Good` は到達可能な状態の上近似（`good_reachable`）なので、見つかれば到達不能も証明済み | 前提は満たせても初期状態から届かない（V1 が見つけていないとき） | 不明 |
| W | 人が選んだ到達可能な状態（初期状態からの操作列）で各定理を適用し、前提を `decide` で満たす | 意図した例に定理が当てはまらない（前提が変わった、またはモデルの振る舞いが変わった） | 意図した例では前提が満たせる |
| O | `oracle.txt` をモデル（Lean `#eval`）と runner（`../task-board-lock-trace-test.bb --traces`）の両方に照合 | 仕様の例とモデル・実装の振る舞いが違う | その 10 例では一致 |

既存の検査（比較基準）: 定理の検査、`cover 5` で作り直した手順とコミット済み `lock-traces.txt.gz` の一致、作り直した手順の runner への再生。

## 合成例

| 変種 | 壊し方 | 分類 |
|---|---|---|
| M1 | 取得を常に拒否する | 何もしないモデル（安全性の定理が空虚に通る） |
| M2 | 期限内でも他 owner の lock を上書きする | 安全性違反（正しい定理が落とすべきもの） |
| M3 | 期限切れの判定を `>` から `≥` に（ちょうど 180 秒で切れる） | 定義のずれ（境界） |
| M4 | 規則 1 の定理に `stale s l`（既存の前提 `¬ stale s l` と矛盾）を足す | 前提矛盾 |
| M5 | 規則 1 の定理に `l.hb > s.clock`（heartbeat が未来）を足す | 到達不能（矛盾はしない） |
| M6 | 再起動が他 owner の期限内 lock も消すようにし、規則 1 の定理から「再起動でも変わらない」を外す | 要求とのずれ（規則表の文と定理が食い違う） |

## 実行

```sh
bash tests/codex-workspace/lock-model-vacuity/run.sh OUT_DIR            # 全変種（2CPU で約 15 分）
bash tests/codex-workspace/lock-model-vacuity/run.sh OUT_DIR base M4    # 一部だけ
```

`OUT_DIR/summary.tsv` が比較表、`OUT_DIR/<変種>/` に連結したファイル・Lean の出力・エラーの対応・作り直した手順と再生結果、
`OUT_DIR/oracle-replay.log` が期待結果の runner への再生結果。`harness_errors` が 0 でない行は検査の道具自体の不具合で、判定に使わない。

## 限界

- V0〜V2 の「見つからない」は満たせる証拠ではない。自動証明の強さと時間上限（400000 heartbeats）に依存する。
- W と O の例は人が選んだ少数（定理ごとに 1 例、期待結果 10 例）。例のない規則・状態のずれは見つけない。
- 規則 7（不変条件）は `Reachable` が前提なので V0〜V2 の対象から外した（W では `good_run` として使う）。
- 同時実行・ファイル破損など lock-model の README が対象外としているものは、ここでも対象外。
