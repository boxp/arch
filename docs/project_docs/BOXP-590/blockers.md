# BOXP-590: Renovate 一時抑止の台帳

更新が技術的に止まっている依存や、手動のクラスタ更新の境界にかかる依存は、
`renovate.json5` の `allowedVersions` を使って **阻害している版だけ** を一時的に外す。
いま使っている系列の patch / security 更新は止めない。
抑止は PR 番号ではなく、依存の内容（manager / file / package / 版の範囲）で管理する。

解除条件は、Renovate とは別の日次 watch が公式の情報源を読んで判定する。
watch は Codex Cron の command job `arch-renovate-blocker-watch` で、毎日 13:30 JST に動き、LLM は使わない。
解除条件を満たすと、watch は Task Board に「抑止解除」票を作る。その票で rule を削除する PR を出し、
Renovate の通常の PR と CI に戻す。

| ID | 対象 (manager / file / package) | 抑止範囲 | 止めずに続ける更新 | 阻害の根拠 | 解除条件 (watch の監視先) | 抑止時に閉じた PR |
| --- | --- | --- | --- | --- | --- | --- |
| TS7-PORTFOLIO | npm / `apps/portfolio/package.json` / `typescript` | 7.0.0 以上 | 5.x と 6.x | `astro check` が使う `@astrojs/check` 0.9.12 の peerDependencies が `typescript: ^5.0.0 \|\| ^6.0.0` のため、Renovate が lock を更新できない（#13832 の build が `npm ci` で失敗） | npm `@astrojs/check@latest` の peerDependencies.typescript が 7 系を許可すること | #13832 |
| K8S-HOLD（旧 K8S-137） | custom.regex / `ansible/playbooks/**` / `kubernetes/kubernetes`, `cri-o/cri-o` | 現行版より新しい版すべて（kubernetes `<=1.36.5`、cri-o `<=1.36.6` のみ許可）。2026-11-17 の Owner 選択 B で 1.36.x patch も今回は見送る | なし（クラスタ版は Owner 承認まで固定） | クラスタ本体の更新は、minor も patch も手動 upgrade（`upgrade-k8s.yml`）の承認境界。main への merge で apply-ansible が本番に反映され得るうえ、`kubernetes_package_version` / `crio_package_version` は Renovate の管理外なので test も失敗する | Owner が patch または minor の upgrade を承認すること（その票で上限を上げるか rule を削除する）。watch は main の版、1.36 の EOL（endoflife.date）、1.36 の最新 patch を毎日読み、EOL の 90 日前に 1 回だけ通知する。main の版が固定値から変わったら、rule の上限更新が必要だと通知する | #13440（1.37→1.36.6/1.36.8 patch。Owner 選択 B で Close） |
| XTERM-6.0.0 | custom.regex / `docker/codex-workspace/Dockerfile` / `@xterm/xterm`, `@xterm/addon-fit` | xterm 6.0.0 と、対になる addon-fit 0.11.0 の版だけ | 6.0.0 より後の安定版（6.0.1 / 6.1.0 など）と、それと対になる addon-fit | auth gateway の端末（BOXP-634）で、xterm 6.0.0 ではタッチスクロールが効かない。xtermjs/xterm.js#5489（修正 #5563 は 6.0.0 より後に merge） | 解除しなくてよい。外しているのは 6.0.0 の版だけなので、次の安定版は Renovate の通常 PR になる。その PR でタッチスクロールを確かめる。watch の対象には入れていない | #16032（xterm 6.0.0）、#16002（addon-fit 0.11.0） |
| HASHICORP-HOLD（BOXP-1125） | 全 manager / 全 file / packageName が `hashicorp/` で始まるもの（aqua と `required_version` の `hashicorp/terraform`、provider `hashicorp/aws`・`google`・`random`・`time`・`null`・`tls`、`hashicorp/setup-terraform`）と、terraform manager の lock file maintenance | `allowedVersions` ではなく、新版すべてを Dependency Dashboard の承認制（`dependencyDashboardApproval`）にし `automerge: false`。terraform の lock file maintenance は無効 | HashiCorp 以外の依存すべて（`cloudflare/cloudflare` など第三者 provider、tflint、OpenTofu は名前だけで巻き込まない）。npm・uv などの lock file maintenance。現行版はそのまま | 2026-12-07 の Aikido の報告（https://www.aikido.dev/blog/stolen-hashicorp-release-keys-users-at-risk）: 2026-12-05 に HashiCorp の CI から release 署名鍵・署名サービスの資格情報・Terraform Registry 同期 token などが流出した疑い。2026-12-07 時点で HashiCorp の公式確認はない（報道のみ） | HashiCorp が公式に（security bulletin・trust center・blog）鍵と資格情報の失効・再発行と、影響した release の有無を公表し、そのうえで Owner が再開を判断すること。自動では解除しない。監視先と記録は Obsidian の BOXP-1125。日次 watch の対象には入れていない | なし（抑止時に open の該当 PR は 0 件） |

## 運用

- 抑止 rule を merge すると、該当する既存 PR は Renovate が `autoclosed` として閉じる。
  手動で Close しないので、その版が ignore されることはない。rule を外せば、同じ更新の PR がもう一度作られる。
- watch の挙動
  - 状態が変わったときだけ通知する。通知は BOXP-590 の Notes に追記し、Hermes がそれを中継する。
  - 取得に失敗した回は blocked とも解消とも扱わない。2 回続けて失敗したら 1 回だけ通知し、回復したときも 1 回通知する。
  - 02:00–09:00 JST は静音時間で、通知と起票は次の回に回す。
- K8S-HOLD だけは、条件を満たしても票を自動では作らない（Owner の判断が必要なため）。
- 解除後にまた阻害が見つかった場合は、rule を戻し、この台帳と watch を更新する。

## 2026-11-17 Owner 選択 B（K8S-137 → K8S-HOLD）

- K8S-137 の 1.37 抑止だけを入れたあと、#13440 は Kubernetes 1.36.6 / CRI-O 1.36.8 の patch PR に変わった。
  main へ merge すると apply-ansible が本番クラスタに反映され得るため、Owner の判断を仰いだ。
- Owner は B を選んだ。今回はクラスタの patch 更新も見送り、その更新を一時的に抑止して #13440 を Close する。
- 対応として、`allowedVersions` を main の現行版（kubernetes 1.36.5 / cri-o 1.36.6）以下に固定した。
  BOXP-459 TD-04 の Dashboard 承認 rule はそのまま残す。上限を上げたあとに PR を作るかどうかは、従来どおり Owner がチェックして決める。
- 本番クラスタへの upgrade と Ansible の適用は行っていない。

## 解除済み

| ID | 解除日 | 解除の根拠 | 対応 |
| --- | --- | --- | --- |
| PY-315 | 2026-11-18 | PyPI `ansible` 15.0.0 が GA になり `ansible-core~=2.22.0` を要求する。ansible-core 2.22.0 は Python 3.15 の classifier を持つ | BOXP-609 で `[PY-315]` rule を削除し、同じ PR で `ansible/.python-version` を 3.15 に、`ansible/uv.lock` を ansible 15.0.0 / ansible-core 2.22.0 に更新した（#13804 の再開分） |

## Kubernetes 1.37 の技術ブロッカー（BOXP-615）

1.37 への更新（BOXP-191）は Owner の判断で保留している。これは Renovate の抑止 rule とは別の話だが、
2026-11-18 から同じ watch で、1.37 を止めている上流の事情も毎日確かめるようにした（cron は増やしていない）。
watch の resolved は「上流で条件がそろった」という意味だけを持つ。保留の解除、gate 無効化の受容、
クラスタの upgrade は Owner が判断し、watch は票を作らない。

| ID | 2026-11-18 時点 | watch が resolved とする条件 |
| --- | --- | --- |
| K8S137-NODELIFECYCLE | 未解消。kubernetes#141572 は open、修正 PR #141622 は未 merge。release-1.37 にも同等の修正はなく、最新 patch 1.37.2 にも入っていない | 正式な 1.37.x patch の CHANGELOG に修正が載ること |
| K8S137-LONGHORN | 上流は解消。Longhorn v1.12.2 の正式版（2026-11-09）の docs で、tested 表に 1.37 が載った | 正式版の docs の tested 表に 1.37 があること |
| K8S137-KIND | 未解消。kindest/node の 1.37 系 tag は v1.37.0 だけで、候補 1.37.2 の image はない | 候補 patch の kindest/node tag が出ること |
| K8S137-CALICO | 上流は解消。Calico 3.33 は 1.35〜1.37 で test されている | 最新 GA の requirements に 1.37 があること |

- 判定が変わらなくても、上流で何か変わったとき（PR の merge、新しい patch、GA、tag など）は 1 回だけ通知する。
  何も変わらなければ通知しない。取得に失敗した回は、解消とも未解消とも扱わない。
- lolice 側の依存の更新（Calico 3.30.2、Longhorn 1.9.1 からの順番の更新）と、gate 無効化で #141572 を避ける方法は、
  実行するときの前提として扱う。watch では見ていない。
- gate 無効化（`NodeControllerLeaseCircuitBreaker=false`）で #141572 を避ける方法の再評価と、kind での隔離検証の結果は
  `docs/project_docs/BOXP-618/validation.md` にまとめた（BOXP-618）。watch の解除条件はそのまま変えない。

## 2026-12-07 HASHICORP-HOLD（BOXP-1125）

- 報道（Aikido）への暫定対策として、HashiCorp が発行・署名する依存の新版を Renovate が自動で PR・merge しないようにした。
  報道と公式確認は別物として扱う。2026-12-07 時点で HashiCorp の trust center・status・Discuss の Security・blog に該当の告知はない。
- 対象の判定は packageName の `hashicorp/` 前方一致だけ。`hashicorp/google` は Google と共同で保守されているが、HashiCorp が署名して配布するので対象に含める。
  provider の `source` を書いていない `provider "cloudflare"` は Renovate が `hashicorp/cloudflare` と推定するが、そのような版は無いので PR は出ない（影響なし）。
- 抑止時点の現行版（Terraform 1.17.3 = 2026-12-02 公開、hashicorp/aws 6.75.0 = 2026-12-03 公開、google 8.12.0、random 3.9.1、time 0.14.x、null 3.3.x、tls 4.4.x）は、報告上の侵害日 2026-12-05 より前の公開。戻しも上げもしていない。
- 承認制なので、新版は Dependency Dashboard の Pending Approval に出る。チェックは PR 作成の許可だけで、作られた PR も `automerge: false` のため手動 merge（test.yaml の enable-auto-merge は PR 本文が Automerge: Enabled の時しか動かない）。bot・agent は Owner の代わりにチェックしない。
- 解除は、公式発表の確認 → 結果を Owner に報告 → Owner の再開判断 → rule 2 つ（renovate.json5 の `[HASHICORP-HOLD]`）を削除する PR、の順で行う。確認結果は BOXP-1125 に記録する。
