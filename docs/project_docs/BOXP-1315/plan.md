# BOXP-1315 レビュー往復削減の実運用比較試行（Runner 側）

設計: Obsidian `Projects/ci-runner-decision-model/review-loop-trial-design.md`（BOXP-1305）
仕様: Obsidian `Projects/review-loop-trial/spec.md`

## 方針

1. Runner に試行を足す（この PR）。既定は無効。状態置き場の `review-loop-trial.edn`（固定 salt・開始・終了、57 日以内）が有効なときだけ動き、終了時刻で自動的に止まる（自動延長なし）。
2. 判断点 = 同じ PR の P0/P1 レビュー結果の通算 3 回目以降（k は BOXP-588 の履歴から run 単位で数える）。開始前に 3 回以上の PR は対象外として記録のみ。
3. 群は票単位 `sha256(salt:票)` の先頭バイトの偶奇。介入群だけ担当プロンプト（BOXP-588 の注意書きの隣）に設計 §3.2 の指示を足す。Codex レビューの入力・ゲート・予算・P0/P1 基準は変えない。
4. 両群で判断点ごとに、固定の単純ルール予測（11 月の何回目×件数表）と識別子なしの特徴量・その sha256 を事前記録する。予測はプロンプト・レビュー・ゲートに渡さない。外部予測（Clef 2）は Runner から送らない。
5. merge → イメージ反映 → 設定ファイルで有効化 → 実記録の確認。4 週目に中間確認（停止条件のみ）、8 週目に終了集計。

## Clef 2

実運用の予測は、新しい Workers AI 用の鍵と Workers Paid での課金（強制上限なし）が要るため本人判断とし、その部分だけ止める。判断点の特徴量は事前記録するので、承認後に後からまとめて採点できる。

## 仕様先行・Lean・TLA+

- 仕様（例と状態遷移図）→ 仕様の例から書いたテストが失敗することを確認 → 実装で通過。
- Lean は不使用: 規則は追記のみの記録と設定から決まる関数で、テストで仕様の例を直接確かめる。
- TLA+ は不使用: 記録は BOXP-588 と同じく 1 つの Runner プロセスのファイルロック下の追記で、並行する書き手がない。並行実行は網羅していない。

## 追記（2026-12-19、CD-05: Clef 2 予測の並走）

本人の選択 1 と「月 100 円」（CD-05）を受けて、本試行に限り Clef 2 の実運用予測を並走させる。仕様は vault `Projects/review-loop-trial/spec.md` §8。

1. arch `terraform/cloudflare/b0xp.io/review-loop-trial-clef2/`: Workers AI Read だけの専用トークン（期限 2027-02-14T08:00Z）と SSM `/lolice/codex-workspace/clef2-trial-cloudflare-api-token`（value_wo）。BOXP-1305 の鍵は使わない（撤去済み）。
2. arch Runner `13-review-loop-trial.bb`: decision 記録後に、上限（日 20・月 200）と Grafana の当日 neurons（8,000 以下・取得 30 分以内・success=1）を確かめてから、特徴量 7 項目だけを Pod 内の中継へ送る。送る前に attempt を記録し再送しない。結果はローカル jsonl だけ。
3. lolice `argoproj/codex-workspace`: 鍵を持つ envoy 中継（127.0.0.1:13010、POST /clef-2 だけ、本文 4KB 以下、1 日 30 件の local rate limit）と ExternalSecret。Runner・エージェントのコンテナには鍵を置かない（BOXP-803 と同じ形）。
4. 順序: arch merge → apply（トークン・SSM）とイメージ build → lolice merge → 反映確認 → review-loop-trial.edn に `:clef2 {:enabled true}` を足す（salt・開始・終了・trial-id は変えない、CD-03）→ 合成の特徴量 1 件で経路確認 → 判断点の実記録確認。
5. 試行終了（2027-02-13T08:00:19Z）で Runner は送らなくなり、トークンは翌日失効。撤去 PR は終了回収の run で出す。

## CD-06: Clef 2 を介入群の修正戦略の選択に適用（2026-12-19）

- 仕様: vault `Projects/review-loop-trial/spec.md` §9（例つき）。
- 介入群の判断点で、Clef 2 の通過見込み p（§8 で記録済み）から指示文を選ぶ: p>=0.40 → 指摘中心（focused）、p<0.40 → 関連箇所も見直す（broad = 従来 §4 文面）、同じ PR で broad/rethink/fallback を出した後の p<0.40 → 方針再検討（rethink）、p 無し → 従来 §4 文面（fallback）。
- p は指示文・レビュー・ゲート・Notes に出さない。`instructed` に strategy・由来・単純ルールでの選択（比較用）・policy を記録。
- 有効化は `review-loop-trial.edn` の `:clef2 {:enabled true :strategy true}`。trial-id・salt・開始・終了は変えない。policy の付かない記録（旧版）とは集計で混ぜない。
- 対照群・CI・レビュー・合否・merge・予算・担当は変えない。

## 終了と撤去（2026-12-22、CD-08）

本人の選択 1（Clef 2 の採用見送り）により、試行 BOXP-1315-r1 を早期終了する。再開・延長・新規評価はしない。

1. `review-loop-trial.edn` を `:enabled false` にした（2026-12-22T10:01:06Z）。開始から終了まで判断点は 0 件で、試行からの Clef 2 への送信も 0 件（経路確認の合成 1 件を除く）。効果は判定できない。
2. lolice: `clef2-auth-proxy`・ConfigMap・ExternalSecret を撤去する PR を先に merge し、同期を確認する。
3. arch（鍵の PR）: 専用トークンと SSM を削除する。apply で 2 destroyed を確認する。
4. arch（Runner の PR、3 のあと）: `13-review-loop-trial.bb` と呼び出し 2 か所・専用テストを消し、稼働 Pod への反映を確認する。CI 定義も変わるため Terraform の変更とは分ける（BOXP-937）。BOXP-588 の同一ファイル指摘の記録と注意書きは変えない。空になった `terraform/cloudflare/b0xp.io/review-loop-trial-clef2/` は別の PR で消す。
5. 状態置き場の設定ファイルは記録として残す。`docs/infra-diagram-refresh/iac-baseline.json` はインフラ図の更新票が担当するため触らない。

仕様先行・Lean・TLA+: 追加した分岐を取り除いて試行前の動きに戻すだけなので、新しい仕様・モデルは作らない。既存の Runner テストで確かめる。
