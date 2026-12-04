# BOXP-1034: 承認済みのレビュー所見を再承認なしで正規マージに反映する

## 背景

BOXP-476（#14730）・BOXP-982（#16101）・BOXP-1014（#16136）で、本人が Conditions【承認】で受け入れた危険と同じ P0/P1 を Codex レビューが同じ head で毎回出し、PR gate が止め続けた。審査文面 v3 は「票の受容記録で S1〜S4 を下げない」と決めており、特定所見を本人受容として通す正規経路（waiver・受入記録）は runner に無かった。既存の正規手段は本人の手動マージだけ。

## 方針

- 受容の記録は、封印済み Conditions【承認】（本人経路由来）の札 `所見受容: <owner>/<repo>#<N>@<head> <run-id> <所見キー> sig:<署名>` に限る。`<run-id>` は本人が読んだレビューの run、`<所見キー>` はその回の 1 件の所見（blocking 成果物に runner が書く）。
- 本人の証明は署名: hermes-agent Pod だけが持つ SSH 鍵で票ID・PR・head・run・キーを署名し、runner は自分の環境変数が指す読み取り専用の allowed-signers で検証する。`conditions add` の worker 拒否は外せる環境変数だけなので、封印・由来だけでは本人と見なさない（arch#16160 の 2 回目レビュー）。設定が無ければ受容の経路は無効。
- 受容の範囲: 同じ PR・審査した head が札の head で始まる・`[prior:Hn]` だけの札で、全 Hn が同じ head・**文字どおり同じ位置**（何も切り落とさない）の過去所見、かつ 1 つの Hn が札の run の札のキーの所見そのもの。同じ回・同じファイルの別所見、同じ head の後の回で初めて出た所見は受容しない。
- コミット時に Conditions コマンドと同じ票ロックの中で札を読み直し、取消・書き換えがあればその PR を P0/P1 不合格に戻す。
- P0/P1 が全部受容済みのときだけ codex-review を通す。1 件でも外れたら従来どおり止める。
- 変えないもの: 審査文面と重大度、判定不能、CI・mergeability・draft・head 一致・ブランチ保護・マージ操作。
- 監査: `-owner-accepted.md` 成果物、ゲート結果 `:owner-accepted`、pass-note、Notes の review-findings 記録「レビュー本人受容で通過」。

## 手順

1. 仕様: vault `Projects/task-board-review-owner-acceptance/spec.md`（proposal）。Lean / TLA+ は使わない（判定は純関数 1 つ。コミット時の読み直しは TLA+ 検査済みの引き継ぎコミットと同じ「票ロック内で読む」形を再利用）。
2. テスト: `tests/codex-workspace/task-board-review-owner-acceptance-test.bb`（仕様の例の表から期待値を取り、実装前に失敗を確認）。
3. 実装: `task_board_runner.bb` の `owner-accepted-findings-basis` / `owner-accepted-findings` / `run-codex-review!` / `review-gate!` / `review-findings-entries`。
4. 隔離検証: 偽の codex / gh で `run-codex-review!` と `review-gate!` を通し、既存のレビュー系テストに回帰が無いことを確認。

## 承認範囲

PR 作成と隔離検証まで（runner 側の検証のみ）。hermes-agent への署名鍵の配置と署名手順、runner への allowed-signers の読み取り専用マウントは秘密情報・権限の追加なので、この票の承認外として本人の判断を待つ（それまで受容の経路は無効）。共有 runner への本番反映（この PR のマージと codex-workspace の配備）と権限追加は BOXP-1034 の承認に含まれないため、本人の判断を待つ。
