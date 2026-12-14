# BOXP-1254: Pi Web の 502 復旧と Pod 再作成後の自動起動

## 原因
2026-12-14 14:11:34 UTC に codex-workspace Pod が再作成された。Pi Web（門番 4317/4319・pi-web-ui 4320）は agent コンテナ内の手動 tmux で動いていたため一緒に消え、自動起動の仕組みが無かった。cloudflared は `dial tcp 10.97.163.39:4319: connect: connection refused` → 本人アクセス時 502。

## 復旧（実施済み）
導入済みファイルが main と一致することを確認し、既存手順 `pi-web-trial start` で起動（18:18 UTC）。

## 恒久化
1. boxp/arch `scripts/pi-web-trial/bin/pi-web-trial`
   - `supervise`: 前面で門番と本体を子として起動・見張り（子が落ちたら両方止めて 2〜60 秒の待ちで再起動、SIGTERM で子を止めて終了、未導入や設定欠落でも終わらず待つ）。
   - 明示停止の印 `stopped`（`stop` が作り `start`/`restart`/`use` が消す。Pod をまたいで残る）。
   - 見張り役の生存は home ボリューム上の heartbeat で判定。生きている間は `start`/`restart`/`use` は見張り役に任せ tmux 版を起動しない。見張り役は 4317 に先客があれば譲る。
2. boxp/lolice `argoproj/codex-workspace/deployment.yaml`
   - 専用コンテナ `pi-web-trial`（codex-workspace イメージ、uid 1000、権限追加なし、秘密なし、home だけ、readinessProbe なし）で `supervise` を回す。
   - Service / NetworkPolicy / Access は不変。

## 配備順
arch PR merge → 試用環境の起動スクリプトを main 版に更新（install） → lolice PR merge（ArgoCD が Pod を作り直す。Runner 実行中の run も中断されるため、走行中の run が少ない時に行い、Runner の復帰を確認） → 新 Pod で自動起動・4317/4319・cloudflared の接続拒否なしを確認。

## 検証
- node test（scripts/pi-web-trial/test、launcher 9 件は spec の例から作成し先に失敗を確認）
- lolice tests/codex-workspace/test_pi_web_trial_container.py（main では失敗、変更後成功）
- 実環境: 既存 tmux 版が動いている所で supervise が譲ることを確認
- 本人の GitHub ログイン後の実利用は本人しか確認できない（未確認範囲として明記）

## 切り戻し
lolice PR を revert（コンテナが消え、従来の手動 `pi-web-trial start` に戻る）。起動スクリプトは `stopped`・`run/` を消せば従来と同じ挙動。
