# BOXP-944: Crystal701 のコハコ近況テロップ（便り）を実装する

- 本人承認: BOXP-942 改訂 3 の完了通知への返信。設計: vault `Projects/kohako-home/crystal701-telop-design-942.md`
- 現行仕様: vault `Projects/kohako-home/crystal701-clock-spec.md` §7（この PR と同時に追加）

## 方針

1. 便りの判断・検査・保存・描画はすべて `apps/kohako-studio/crystal701`（golyat-4）に置く。golyat-4 は既に投影 `:8090` と計測 `:9464` を読んでいるので、新しい口・資格情報は要らない。
   - `crystal701.telop`（純粋関数）: 事実の紙、Hydrogen 出力の検査（字ぶん・分け方・文字・数字・語）、`plan`（書くか）、`mode`（交互するか）、返事待ちの決まった文、面の時刻表、便りの面の SVG。
   - `crystal701.main`: `telop-plan` / `telop-accept` / `telop-fail`、`run` で `current.edn` を読んで交互を焼き込む。失敗時は現行と同じ動画に戻す。
2. codex-workspace 側は中継だけ（`docker/codex-workspace/kohako-telop/relay.bb`）。毎時 50 分（JST 6〜22 時）の command job `kohako-telop` が ssh（既存の鍵）で `telop-plan` を呼び、`:write` の時だけ既存の cron 経路 `run-codex-cron.sh kohako-telop-write`（runner agy・gemini-4-hydrogen-medium・useG1Credits=false。schedule を持たない job）で Hydrogen に書かせ、出力を `telop-accept` に渡す。agent からは agy を呼ばない（BOXP-630 CD-03）。
3. 書き出し: 窓の中身（帯を流す＋端の溶け）を 1 周ぶんの小さな透過動画（qtrle）にしてから本体に 1 回だけ重ねる。golyat-4 実測 29.5 秒（現行 17〜19 秒、設計見込み 25〜35 秒）。
4. Lean・TLA+: 使わない（spec §7.6。表と時刻表で順序の入れ替わりが無い。受け渡しは rename の 1 ファイル、cron の lock で直列）。

## 配備の順

1. merge → Apply Ansible（nodes=golyat-4）で `app/src` を更新（`current.edn` が無い間は現行と同じ動画）。
2. codex-workspace image の更新（`/opt/codex-workspace/kohako-telop/relay.bb`）を待つ。
3. vault `Infrastructure/Codex Cron/jobs.edn` に `kohako-telop`（command・`50 6-22 * * *` Asia/Tokyo）と `kohako-telop-write`（agy・schedule なし・prompt `/home/boxp/.codex-cron/kohako-telop/prompt.md`・workdir `/home/boxp/.codex-cron/kohako-telop/work`）を足す。
4. 観察: Hydrogen の実出力と検査結果（golyat-4 `~/crystal701/telop/log.edn`）、Gemini 窓の使用率の差、golyat-4 の書き出し時間（journal の `built in`）、701 実機の見え方。

## 守ること

- BOXP-888 の 12/9 判定・電池観察・待機予約は変えない（timer の時刻・701 に触れる回数・δ は不変）。配備時刻と影響は Notes に記録。
- 別モデル・新課金・別端末への展開はしない。障害時は現行の枠表示のまま／へ戻す。

## 配備後の復旧（2026-12-03）

- 事象: Renovate の resvg v0.50.0（#16003、05:30 UTC 適用）は GLIBC_2.43 を要求し、golyat-4（glibc 2.39）で起動できず、05:38〜06:08 UTC の回がすべて失敗して 701 の動画が更新されなかった。06:08 の回は便りの書き出しの失敗から現行の書き出しへ戻る途中、並列の重ね絵の残りが `work/` に書いていたため `work/` の削除が DirectoryNotEmpty で落ち、現行の動画も作れなかった。
- 応急: 06:09 UTC に golyat-4 の `bin/resvg` を検証済みの v0.47.0（sha256 a53a45ea…、配布物の sha256 も照合）へ手で戻し、`telop/current.edn` を退避（便りを止めて現行の画面だけに）。
- この PR: (1) #16003 を revert（resvg v0.47.0）。(2) Renovate で `linebender/resvg` を `<0.50.0` に抑止（0.48/0.49 は GLIBC_2.35 まで）。(3) 並列の描画を `pmap-all` にし、1 つが失敗しても始めた描画が全部終わってから例外を返す（テスト先行: `test/crystal701/main_test.clj`）。
- Lean・TLA+: 使わない（1 プロセス内の並列の後始末で、状態機械の規則ではない。直接のテストで足りる）。

## 改訂: TD-01（2026-12-03、本人の実機確認を受けて）

本人が Crystal701 実機で表示コンセプトを確認し好評。表示・切替は維持し、Hydrogen の便りの中身だけを改善する。

- 変えるもの: Hydrogen に渡す紙を「3 人の作業件数と残り枠」から「最近の確認済みの進展」（投影の最新メモのうち kohako-event の `summary=` と `進展=` の部分）に替える。依頼文は「何が変わったか（1:）」と「コハコがなぜ気になるか（2:）」。
- 渡さないもの: Blocked の票（返事待ちの中身）、本人の言葉（hermes-agent）、作業途中の自由なメモ、票の番号・題名・担当、URL・メール・パス・リポジトリ名・ファイル名・コミット・run 番号。
- 捏造・数字の繰り返しをしない: 前に使ったメモ（票と時刻の組、120 分）を覚え、新しいメモが無ければ Hydrogen を呼ばない（`:no-news`）。出力の数字は全部禁止、「残り枠」「返事待ち」の語も禁止。
- 変えないもの: 読む先（投影・計測）、モデル（gemini-4-hydrogen-medium、既存 agy 経路）、頻度（毎時 50 分・7〜23 時）、10 分ごとの動画・面の切替・返事待ちの決まった文、中継スクリプト。
- 仕様: vault `Projects/kohako-home/crystal701-clock-spec.md` §7.2〜7.5 を先に改訂し、例の表からテストを作った。Lean・TLA+ は使わない（§7.6、覚えている組は 1 つの値の上書きで、cron の lock で直列）。

## 改訂: CD-01（2026-12-03、本人の実機確認「抽象的すぎる」を受けて）

TD-01 版の便り（例「新しい仕組みが実際の場で動き、確認も行われました。」）は、何がどう変わったかが分からないと本人が判断した。情報量を増やし、Langfuse・Grafana の観測値も使う。

- 進展の行に時刻を付ける: `- 完了（19時40分）: …`。
- 観測の紙（spec §7.2a）: codex-workspace の中継が既存の読み取り経路で 1 回だけ読み、集計した数だけを `telop-plan --obs` の標準入力に EDN で渡す。
  - Langfuse: 読み取り専用 MCP（`langfuse-mcp-readonly`、`listObservations`）の `task-board-run` の根の span。終わった時刻で直近 1 時間とその前の 1 時間に分け、状態（仕上がり・確認に回った・時間待ち・その他）ごとの回数と、直近 1 時間の最長の分。
  - Grafana: AI Ops と同じ datasource proxy で `ai_ops:outcome_reach_ratio` の 7d・28d を百分率で。
  - 票の番号・題名・本文・トレースの本文・プロンプトは渡さない。読めない部分は渡さない（unknown を数にしない）。golyat-4 はキーと値の範囲を検査し、外れた部分は捨てる。
- 出力の数字: 以前は全部禁止だったが、紙（進展と観測の行）に出てくる数だけ許す（紙に無い数は `:numbers` で失敗）。「残り枠」「返事待ち」の語は引き続き禁止。
- 観測だけでは書かない: 新しい進展が無ければ `:no-news`（件数の繰り返しに戻さない）。
- 変えないもの: 表示・面の切替・頻度（毎時 50 分・7〜23 時）・モデル（Hydrogen、既存 agy 経路）・返事待ちの決まった文・BOXP-888 の観察。新しい権限・資格情報は使わない（Grafana の token と Langfuse MCP は codex-workspace に既にある）。
- Lean・TLA+: 使わない（spec §7.6。観測は 1 回読んで渡す 1 つの値で、検査と行への変換は入力から一意に決まる関数）。
