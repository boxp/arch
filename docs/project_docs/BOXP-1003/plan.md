# BOXP-1003: Lean のロック再生で空虚な証明を見抜く方法を比較検証（計画）

## 目的

Task Board runner の ticket lock モデル（`tests/codex-workspace/lock-model/`）を題材に、
「定理は通るのに何も約束していない（空虚・弱すぎる・要求とずれている）」状態を見抜く検査案を、
正常モデルと意図的に壊した合成モデルで比べる。結果と推奨は Obsidian
`Projects/lean-spec-driven-testing/vacuity-trial-lock.md` にまとめる。

## やること

1. 検査案を必須 CI の外（`tests/codex-workspace/lock-model-vacuity/`）に置く。lock-model 本体・runner・必須 CI は変えない。
   - V0 ATP Checkers 方式: 定理の前提だけから `False` を omega → grind で導く（定義は展開しない）
   - V1 前提矛盾: 同上を、モデルの定義を展開・owner で場合分けしてから試す
   - V2 到達不能の疑い: V1 に不変条件 `Good s` を前提として足す
   - W  具体例への適用: 人が選んだ到達可能な状態（初期状態からの操作列）で各定理の前提を `decide` で満たす
   - O  独立した期待結果: 人が仕様から書いた操作列と期待（`oracle.txt`）を、モデルと runner の両方に照合する
   - 既存: 定理の検査・生成物の一致・runner への再生
2. 合成例: M1 取得を常に拒否 / M2 期限内でも上書き / M3 期限の境界ずれ / M4 定理に矛盾する前提 /
   M5 定理に到達不能な前提 / M6 再起動が他 owner の lock を消し、定理からその結論を外す。
3. 検出漏れ・誤検出・実行時間・運用負担を表にし、推奨を出す。外部ツール（ATP Checkers・TLC 等）は
   安全に再現できる範囲だけ試し、使えなかった理由を残す。

## Lean / TLA+ の判断

- Lean: 題材が既存の Lean モデルそのものなので使う（新しい振る舞いの仕様化ではなく、検査方法の比較）。
- TLA+: 使わない。今回の問いは「定理の前提・結論が意味を持つか」で、プロセス間の交錯ではないため。

## しないこと

稼働 runner・必須 CI・lock-model 本体の変更、マージ・配備。
