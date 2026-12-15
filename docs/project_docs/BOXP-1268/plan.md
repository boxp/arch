# BOXP-1268: Forgejo 試用環境の段階撤去

## 目的と範囲

`forgejo-trial` 専用 target の `tfaction.yaml` に `destroy: true` を設定する。BOXP-978 の先例どおり、定義を残した状態で destroy を実行・確認し、その後にディレクトリを削除する。共通の tfaction 設定や他 target は変更しない。lolice 側の撤去は boxp/lolice #1916〜#1920 で段階的に実施する。

対象は `terraform/cloudflare/b0xp.io/forgejo-trial` の管理リソース 13 件。data source は destroy 対象の管理リソースに数えない。実際の plan がこの一覧と一致することを確認する。

1. `cloudflare_zero_trust_access_policy.forgejo_trial_owner`
2. `cloudflare_zero_trust_access_application.forgejo_trial`
3. `cloudflare_dns_record.forgejo_trial`
4. `random_password.tunnel_secret`
5. `cloudflare_zero_trust_tunnel_cloudflared.forgejo_trial`
6. `cloudflare_zero_trust_tunnel_cloudflared_config.forgejo_trial`
7. `aws_ssm_parameter.forgejo_trial_tunnel_token`
8. `random_password.admin_password`
9. `random_password.secret_key`
10. `random_password.internal_token`
11. `aws_ssm_parameter.forgejo_trial_admin_password`
12. `aws_ssm_parameter.forgejo_trial_secret_key`
13. `aws_ssm_parameter.forgejo_trial_internal_token`

## 段階と停止条件

1. 所有者は試験利用のみで全データ破棄可と確認済み。lolice の Application、Namespace、専用 PV と Longhorn volume の消滅を確認してから進める。共有の GitHub IdP、他サービス、既存バックアップと履歴は対象外とする。
2. この設定を含む PR の専用 target の destroy plan を確認する。13 件すべてが削除、追加・変更が 0 件であり、他 target や想定外のアドレスが含まれないことを確認する。件数・内容の不一致、plan の失敗、秘密がログやコメントに露出した疑いがあれば停止し、原因を解消して新しい plan を取る。plan の内容は秘密を含み得るため公開・転記しない。
3. plan と撤去条件を照合し、通常の CI とレビューを通過した後に PR をマージし、通常の tfaction 経路で destroy する。失敗、部分削除、予期しない影響があれば停止し、残存状態と依存関係を確認する。旧 plan の再利用や手動での無確認 apply で迂回しない。
4. destroy 成功と対象が残っていないこと、および lolice 側の停止状態を確認してから、別の変更で target ディレクトリを削除する。成功が確認できない間は定義を残す。

## 復旧

- destroy 前なら PR を止め、設定の `destroy: true` を戻して新しい通常 plan を確認する。
- 部分削除または destroy 後に復旧が必要なら、ディレクトリと通常設定を保持・復元し、所有者が残存状態と新しい通常 plan を確認してから通常の tfaction 経路で再作成する。削除済みの random 値や SSM 値は元と同じとは限らず、Tunnel ID・token や認証情報も変わり得る。旧値が必要なデータの復元可否を先に確認し、新しい値に合わせた lolice 側の Secret 同期・設定・接続を調整してからアクセスを再開する。削除済みの試験データは Terraform で復旧できない。既存バックアップからの復元可否は未確認。
- plan ファイルの非公開 S3 受け渡しが失敗した場合は BOXP-978 の復旧手順に従い、公開 Artifacts への切替や照合の迂回はしない。

## 今回の検証

既存の撤去設定のみで新しい挙動や並行制御はなく、spec-first・Lean・TLA+ は対象外。ローカルでは静的検証と利用可能な lint のみ行い、秘密値・state・認証情報の取得、plan、apply は行わない。
