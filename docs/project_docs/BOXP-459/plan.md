# BOXP-459: Kubernetes Dashboard 専用の Cloudflare・SSM 資源の撤去

使われていない Kubernetes Dashboard の撤去の一部。未使用の確認と lolice 側の手順は boxp/lolice の `docs/project_docs/BOXP-459/plan.md`（lolice#2323）にある。本人の承認は 2026-12-31（使っていなければ撤去。共有資源とデータは守る）。

## 対象

`terraform/cloudflare/b0xp.io/kubernetes-dashboard` の管理リソース 7 件だけ。

1. `cloudflare_zero_trust_access_application.kubernetes_dashboard`
2. `cloudflare_zero_trust_access_policy.kubernetes_dashboard_access`
3. `cloudflare_dns_record.kubernetes_dashboard`
4. `cloudflare_zero_trust_tunnel_cloudflared.kubernetes_dashboard_tunnel`
5. `cloudflare_zero_trust_tunnel_cloudflared_config.kubernetes_dashboard_tunnel`
6. `aws_ssm_parameter.kubernetes_dashboard_tunnel_token`
7. `random_password.tunnel_secret`

GitHub の IdP は data source で読むだけの共有資源なので消えない。ほかの target は変えない。

## 手順

1. lolice#2323 を反映し、Dashboard と cloudflared の Pod が消えたことを確かめる。確かめるまでこの PR は merge しない。
2. CI の plan が上の 7 件の削除だけ（追加 0・変更 0）であることを照合する。違えば merge しない。
3. merge 後の apply の成功と、DNS の応答が消えたことを確かめる。
4. 別の PR でこのディレクトリと、`docs/project-structure.md` などの記載を消す。

`docs/infra-diagram-refresh/iac-baseline.json` は週次のインフラ図の確認が管理する基準なので、ここでは直さない。次の確認が差分として扱う。

## 結果

- 2026-12-31: #17503 の apply で 7 件を削除（追加 0・変更 0）。
- 続く PR で、このディレクトリと `docs/project-structure.md` の記載を消す。

## 戻し方

Git の履歴から定義を戻し、作り直す。Tunnel の ID と token は新しい値になる。
