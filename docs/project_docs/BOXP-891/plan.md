# BOXP-891: Longhorn の Google Drive バックアップを合成 30GiB で実容量・復元検証する

## 方針

- BOXP-869 の隔離試験の経路（本人限定同意ページ・rclone serve s3 中継・試験用 BackupTarget）を、
  Personal mode プロジェクト `personal-mode-app` の専用デスクトップ OAuth client（drive.file のみ）で使い直す。
- 秘密（client シークレット・トークン）は同意ページがサーバー側で試験 namespace `longhorn-gdrive-test` の
  Kubernetes Secret に入れるだけ。Git・Terraform state・チャット・票に入れない。
  - BOXP-869 方式（writer IAM user の鍵を Terraform で作り SSM に置く）は鍵が Terraform state に入るため採らない
    （#15985 の codex review P1）。AWS の IAM user・鍵・SSM パラメータは作らない。
- 本番の S3 バックアップ・BackupTarget `default`・既存 volume / RecurringJob、boxp-longhorn-drive、Drive Broker は変更しない。

## 段取り

1. arch（済）: personal-mode-app を Terraform へ import、Drive API 有効化（#15974、#15983）。
2. arch（この PR）: #15959 で消した入口のうち Cloudflare 側（本人限定 Access・DNS・tunnel ingress）だけを戻す。
3. lolice: 同意ページを専用 client 版にして配備（client 登録欄、保存先は namespace 内 Secret、Role は 2 Secret のみ、revoke は片付け時のみ）→ 本人が client 情報入力と同意。
4. lolice: 中継・試験用 BackupTarget・試験 Job（T1〜T7）→ 結果を記録 → 片付け（revoke・Secret 削除）→ arch / lolice から撤去。

## 開始条件（票 CD-01）

負荷試験は、空き 45GB 以上・追加課金なし（確認済み）、専用 client の本人同意、BOXP-890 での旧 Application 撤去（確認済み）がそろってから。

## 検証方針

- arch: PR の terraform plan で、追加が Access policy/application・DNS・tunnel config の ingress 1 件だけ、AWS の差分なし、既存資源の削除なしを確認。
- 仕様の差分は Obsidian `Projects/longhorn-gdrive-test/capacity-test-BOXP-891.md` §6。Lean / TLA+ は使わない（外部応答で決まる単純な入出力、並行は 1 件ずつ処理で避ける）。
