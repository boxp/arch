# BOXP-269 P0: golyat-1〜3 向け worker image pipeline の変数化と image 検証

チケット: BOXP-269（golyat-1〜3 を golyat-4 同様の worker image build pipeline 管理へ移行する）。
設計・根拠の正本は Obsidian `Projects/BOXP-269/`（README / evidence / migration-plan）。本ファイルは P0 の実装計画と安全境界の記録。

## 範囲（P0 で承認された内容）

- pipeline を node 非依存にし、golyat-1/2/3 の image を build・検証できるようにする。
- 既存 golyat-4 の image と通常 Ansible 管理の挙動を変えない。
- golyat-1〜3 を本番 Apply/Plan 対象に追加しない（G1 は別 PR）。実機 first boot / flash / 再 join は未承認。

## 変更内容

1. `ansible/vars/worker_nodes.yml`（新規、`ansible/vars/nodes.yml` は変更しない）
   - `worker_nodes` を新設し、node ごとに IP・機種固有要素（NIC 名、GPU host tools の要否、ハード説明）を記録。
   - 当初は `nodes.yml` の `node_ips` へ golyat-1/2/3 を追加していたが、main に入った BOXP-267 #13813（apply-ansible の対象を変更ファイルから導出）では `nodes.yml` が CP playbook とも共有されるため全ノード Apply（CP 含む）に解決される。build 専用承認の範囲に収めるため worker 専用 vars へ分離した。
   - 既に live 管理下の node（golyat-4）は `node_ips` と同じ IP であることを playbook / helper script / unittest で assert。
2. `ansible/playbooks/worker-image.yml`
   - `worker_static_network_interface` を `worker_nodes[node_name].interface` から解決（`enp44s0` 決め打ちを撤去）。
   - `worker_install_gpu_host_tools` は image build（`chroot_build=true`）時のみ node 値を採用し、live 実行時は従来どおり既定 false。`-e` の明示指定が常に優先。
   - `node_name` が `worker_nodes` にあること、`node_ips` にもある場合は IP が一致することを assert。`default('golyat-4')` を撤去。
   - `worker_configure_static_network` の既定 false は変更しない（live ノードのネットワーク切替は G1/G2 の判断事項）。
3. `scripts/images/build-gpu-worker-image.sh`
   - `INSTALL_GPU_HOST_TOOLS` / `WORKER_NETWORK_INTERFACE` の既定を `auto` にし、`scripts/images/worker-node-config.py` 経由で `worker_nodes.yml` と playbook の pin 値を解決。
   - `virt-sysprep` 後に `scripts/images/verify-gpu-worker-image.sh --image` で image 内部を read-only 検証し、`image-verify.txt` と拡張した `image-info.json`（node_ip/interface/gpu/k8s/CRI-O/multipath/verification）を出力。
4. `scripts/images/verify-gpu-worker-image.sh`（新規）
   - hostname、`/etc/lolice-worker-image`、networkd 静的設定、kubelet `--node-ip`、パッケージ版、GPU パッケージの有無、sshd、host key 非混入、authorized_keys、join 資材なし、build 残骸なし、credential パターンなしを検査。
   - Longhorn multipath blacklist（BOXP-267 arch#13808）は repo に `ansible/files/longhorn-multipath.conf` が存在する時のみ必須、それまでは warn。
5. `.github/workflows/build-gpu-worker-image.yml`
   - `install_gpu_host_tools` を choice（auto/true/false、既定 auto）へ。
   - 検証レポートを log・S3（timestamp 版と `latest.verify.txt`）・summary に出力。`verification=passed` と `node_name` 一致を確認。
   - `runner` 入力（choice、既定 `arc-runners-arch`）を追加。`ubuntu-22.04` を選ぶと 7206f595a 以前の GitHub-hosted 経路（依存 apt install 込み）で build する。既定の挙動は不変。
6. テスト `ansible/tests/test_worker_nodes.py`, `ansible/tests/test_verify_gpu_worker_image.py`
   - worker_nodes.yml と production inventory の整合、`nodes.yml` が広がっていないこと、playbook の node 解決と live 既定、helper script、検証 script（合成 root tree で pass/fail）、plan/apply の対象が広がっていないこと、本 PR の ansible 差分が `ansible-apply-targets.sh` で `["golyat-4"]` に解決されること（P0 ガード）。
7. `.github/scripts/ansible-apply-targets.sh`（BOXP-267 #13813 で導入）
   - `ansible/vars/*.yml` を「その vars を読み込む playbook のノード」で解決する規則を追加（`nodes.yml` は CP+worker=全ノードで従来どおり、`worker_nodes.yml` は golyat-* のみ、未参照は fail-closed で全ノード）。fixture / 実 repo の self-test を追加。
8. `docs/GPU_WORKER_IMAGE_DEPLOYMENT.md` を 3 台分へ拡張。

## trigger / 副作用の検証

- `apply-ansible.yml` は `main` push かつ `ansible/**` 変更で発火し、#13813 以降は matrix を変更ファイルから導出する。本 PR の ansible 差分（`playbooks/worker-image.yml`、`vars/worker_nodes.yml`、`tests/**`）は `["golyat-4"]` に解決され、CP への Apply は起動しない（unittest と resolver self-test で固定）。golyat-4 への Apply は既存ノードへの既存経路であり、対象拡大ではない。
- 既存ノードへの影響は「golyat-4 の worker-image.yml 解決値が同一であること」で担保する: interface は workflow の `-e enp44s0` が引き続き優先、`worker_configure_static_network` は `-e true`、GPU は live 既定 false のまま。CP playbook は `node_ips[node_name]` の添字参照のみで、追加キーの影響なし。PR の Plan Ansible（check mode）で golyat-4 の差分が 0 であることを確認する。
- `build-gpu-worker-image.yml` は `workflow_dispatch` のみ。IAM trust は `repo:boxp/arch:*` なので PR branch からの dispatch で build でき、golyat-1〜3 の S3 prefix は新規（既存 golyat-4 の latest は触らない）。
- `plan-ansible.yml` / `plan-ansible-node.yml` / `apply-ansible.yml` は変更しない。
- codex-review 指摘への対応（2026-10-22）: ローカル unittest が生成した `ansible/files/__pycache__/*.pyc` が PR に混入し、未参照の `ansible/files/**` は fail-closed で全ノードに解決されるため、そのまま merge すると CP Apply が起動する状態だった。`.pyc` を PR から除外し、`.gitignore` に `__pycache__/` / `*.pyc` を追加、resolver で `**/__pycache__/**` と `*.pyc` は「対象なし」に解決するよう修正。さらに self-test に「本 PR の全変更ファイル一覧 → `["golyat-4"]`」の回帰 check を追加して P0 条件を固定した。

## 実施手順

1. PR 作成 → CI（test-ansible unittest/ansible-lint、Plan Ansible、actionlint/ghalint）。
2. PR branch を ref に `build-gpu-worker-image.yml` を golyat-1/2/3 で dispatch（`install_gpu_host_tools=auto`）。
3. S3 の成果物（timestamp 版 + sha256 + image-info.json + verify）と run log を確認し、Obsidian `Projects/BOXP-269` に記録。
4. review 後 merge。main 反映後に golyat-4 の Apply が発火した場合は差分 0 を確認する。

## 実施結果（2026-10-22）

### self-hosted runner の blocker と迂回

- PR branch から `build-gpu-worker-image.yml` を dispatch（run 39754477023）したところ job は `queued` のまま進まず、`arc-runners-arch` の runner pod は約 1 分間に 6 回再作成されて消え、`repos/boxp/arch/actions/runners` にも登録されなかった（pod log は codex-workspace の権限では取得不可、状況証拠）。
- 原因の推定: `docker/arc-runner` が固定する `actions-runner` 2.335.1（2026-06-09）が、GitHub の self-hosted runner 最低 version 強制（2026-09-29 から、各 release を 30 日以内に取り込む必要）に抵触し job を受け取れない。
- 履歴の確認: image build が成功したのは 2026-06-28 の 2 run（いずれも `ubuntu-22.04` GitHub-hosted）だけで、07-14 に self-hosted へ切り替えた直後の 2 run は `Build GPU worker image` step で失敗（log は期限切れ）。self-hosted 経路での成功実績は無い。
- 対応: (a) runner image を 2.338.0 に上げる PR arch #13812 を別途作成（merge と lolice への rollout は owner 判断、失敗済み EphemeralRunner の掃除が別途必要になり得る）。(b) 本 PR に `runner` 入力を追加し、`ubuntu-22.04` を明示 opt-in の fallback とした。既定は `arc-runners-arch` のまま。queued の run 2 本（39754477023, 39758758666）は cancel。

### image build 結果（`runner=ubuntu-22.04`、S3 `arch-gpu-worker-images`）

最終 revision aed0a88ec（S3 読み戻し検証込み）での 3 台分。各 run の job summary に image 内部検証レポートと S3 object 表（key / size / last modified / etag）が残る。

| node | run | 成果物（`images/artifacts/<node>/`、`images/<node>/latest.*` にも複製） | size (bytes) | sha256 | 内部検証 / S3 検証 |
|---|---|---|---|---|---|
| golyat-1 | [39785863462](https://github.com/boxp/arch/actions/runs/39785863462)（13:19〜13:40 UTC） | `ubuntu-noble-amd64-gpu-worker-golyat-1-20261022-132105-aed0a88e.img.xz` | 2653442056 | `f32c2425a7339b65046e0805d890a97e38cf8b00268c663a2f17919754f124e6` | failures=0 warnings=1 / failures=0 warnings=1 |
| golyat-2 | [39785876766](https://github.com/boxp/arch/actions/runs/39785876766)（13:19〜13:46 UTC） | `ubuntu-noble-amd64-gpu-worker-golyat-2-20261022-132104-aed0a88e.img.xz` | 2632484892 | `86c1129ee2a9afc7397081e013558abad6abf292ad4728714ab9909dcbcd6a22` | failures=0 warnings=1 / failures=0 warnings=1 |
| golyat-3 | [39785889353](https://github.com/boxp/arch/actions/runs/39785889353)（13:19〜15:00 UTC、遅い runner） | `ubuntu-noble-amd64-gpu-worker-golyat-3-20261022-132817-aed0a88e.img.xz` | 2646909580 | `9ffa9fd4fb37450e2c20f22d28781399aa4c578b220731d977e575e4ed534d47` | failures=0 warnings=1 / failures=0 warnings=1 |

- 内部検証の warning は 3 台とも `cloud-init: installed and not disabled`（golyat-4 の既存 image と同じ構成、bare metal では ds-identify が datasource 無しと判定する前提。無効化は first boot 検証と合わせて判断）のみ。multipath blacklist は baked=true（#13808 が main に入った後の rebase 以降）。K8s 1.36.5-1.1 / CRI-O 1.36.6-3.1、GPU package 無し、各 node の IP / NIC（golyat-2 は `enx207bd2213354`）が networkd と kubelet `--node-ip` に反映。
- S3 検証の warning は 3 台とも `tag check skipped`（build role `GitHubActions_GPUWorkerImage_Build` は `s3:PutObjectTagging` のみで `s3:GetObjectTagging` が無い）。IAM の拡張は本 P0 では行わない（terraform/aws/gpu-worker-images の別判断）。
- `images/golyat-4/latest.img.xz` の last modified は 3 run とも `2026-06-28T23:04:15Z` のまま（golyat-4 の成果物は未変更）。
- 同一 branch の以前の revision でも 3 台とも build・内部検証は通っている（90d4362a2: multipath 無し warn 2、512a98aaf: run 39773097733 / 39773101460 / 39773105796、094af629a、e678dc4d2）。timestamp 付き artifact はそのまま S3 に残り（30 日で expire）、`latest.*` は最終 revision のもの。
- S3 読み戻し検証（`verify-gpu-worker-image-s3.sh`）が見つけた 2 件: (1) 上記 `GetObjectTagging` 権限不足（AccessDenied を warn に変更）。(2) 3 台を並行 dispatch すると他 node の `latest` が同時刻に更新され「他 node 未変更」check が誤検知（run 39782648037 / 39782669478）。他 node の `image-info.json` がその node 名の image を示す場合は「並行 build による更新」として warn に変更。
- build 時間は GitHub-hosted runner の当たり外れが大きい（16〜100 分、run 39775824167 は内部検証 pass 後の xz 圧縮中に 120 分 timeout で cancel）。`timeout-minutes` の引き上げは別途判断。
- codex-workspace には AWS 資格情報が無いため、S3 object は run 内の読み戻し検証（head-object、stream sha256）と run log の `upload:` 行で確認した。

## P0 で行わないこと

- golyat-1〜3 への Ansible Apply / Plan 対象追加、実機 first boot、USB/disk 書込み、drain/再 join、Longhorn 操作。
- lolice#871 の merge。#13808 は本票の作業中に BOXP-267 側で main に入り、rebase 後の image には multipath blacklist が入っている。
- IAM（`s3:GetObjectTagging`）や runner `timeout-minutes` の変更。
- build 成功を移行完了として扱うこと。

### codex-review 再指摘 (retry 2/2) への対応

- 指摘: `scripts/images/build-gpu-worker-image.sh` が `-e worker_configure_static_network=${CONFIGURE_STATIC_NETWORK}` を ansible-playbook に渡しておらず verifier が常に失敗する。
- 事実: 当該 extra var は origin/main 時点から `ansible-playbook` 呼び出しに含まれており本PRでも変更していない。aed0a88ec での3台分の実 build は内部検証 failures=0 (static network 設定・`20-wired.network` 検証を含む) で通過済み。誤検知と判断。
- 対応: 結線を固定する回帰テスト `test_build_script_passes_resolved_settings_to_playbook_and_verifier` を追加 (node_name / gpu_host_tools / configure_static_network / static_network_interface / chroot_build の各 extra var と verifier への同値受け渡しを検証)。unittest 56 OK。

## G1: golyat-1〜3 を既存 OS のまま Ansible 管理へ（2026-12-09、claude-opus）

本人方針「とりあえず ansible の管理下に置きましょう」（Conditions CD-05）。再イメージ・OS/カーネル更新・再起動・drain・CP/golyat-4 の変更はしない。仕様: Obsidian `Projects/arch-ansible-plan/spec.md` §6。

### 事前の check mode（2026-12-09、LAN 直 SSH、変更なし）で分かった危険
`worker-image.yml` をそのまま golyat-1〜3 へ流すと:
1. iptables alternatives を legacy へ切替（3台は nft で約1090規則稼働中）→ kube-proxy/Calico の規則が表をまたぎ通信断の恐れ。
2. kubelet の設定元を kubeadm の `/var/lib/kubelet/config.yaml` から role の template（`serverTLSBootstrap: true`）へ切替 → CSR 自動承認が無く serving 証明書待ちで logs/exec/metrics 断。
3. boxp の補助グループ（adm/lxd/docker 等）を `sudo` だけに置換。
4. 旧カーネル全部の `linux-modules-extra` 依存で linux-image を大量導入。
5. golyat-1 は rsyslog 無しで journald task が失敗。
6. image 専用の初回起動 unit（SSH host key・root fs 拡張）を live に配置。
7. workflow が全 golyat-* に `-e worker_configure_static_network=true -e worker_static_network_interface=enp44s0` を固定 → netplan 削除・誤 NIC 名で通信断。

### 対応（PR 1: 本 PR）
- `vars/worker_nodes.yml` に `management`（golyat-1〜3 `existing_os` / golyat-4 `image`）、`live_static_network`（golyat-4 のみ true）、`user_groups`（現行グループ）。
- `worker-image.yml`: live の `existing_os` では kubernetes_components 全体を skip し `crio.yml`・`kubernetes.yml` だけ import（package 版確認・hold・CRI-O drop-in）。image GC は既存 kubeadm 設定へ `--config-dir` で重ねる。上記 4・6 を skip。管理モード不明・既存 OS への静的ネットワーク指定は assert で停止。image build は従来どおり全部焼く。
- workflow: `-e` 固定を撤去（golyat-4 は vars から同じ値）。Plan の worker を golyat-1〜4 matrix（max-parallel 1）、集約の期待ノード7台。apply/plan の `NODE_IPS` に golyat-1〜3。
- merge 時の Apply 対象は resolver 既定（golyat-4 のみ）。golyat-4 の check は従来どおり changed=1（apt cache）。
- 修正後の check mode: golyat-1/2/3 は failed=0（sshd 強化・CRI-O drop-in と hold・image GC drop-in・基本 package、golyat-2 は multipath drop-in 追加）。

### PR 2（予定）
`ansible-apply-targets.sh` の既定ノードへ golyat-1〜3 を追加（workflow/scripts/tests のみ → merge 時 Apply 対象なし）。その後 `workflow_dispatch` で golyat-1→2→3 を1台ずつ Apply し、各台の Ready・Pod・Longhorn・kubelet healthz・SSH を確認してから次へ。

### 残る期待値との差（今回は変えない）
OS（22.04 vs image 24.04）、カーネル（g1 5.15.0-204 / g2 5.15.0-203 / g3 6.8.0-149 vs 6.8）、iptables backend（nft vs legacy）、kubelet 設定元、netplan、journald/sysctl 永続化。統一は G2（別承認）。

Lean: 使わない（設定分岐で状態遷移の規則が無い）。TLA+: 使わない（新しい並行・再試行の振る舞いが無い）。

### PR 2: Apply 対象へ golyat-1〜3 を登録（2026-12-09）
- PR 1 は merge 済み（b3215acde）。merge 連動 Apply は golyat-4 のみ。
- `ansible-apply-targets.sh` の既定ノードを `shanghai-1〜3, golyat-1〜4` に変更。以後 worker 限定の差分（worker-image.yml・worker 専用 role/files・vars/worker_nodes.yml）は golyat-1〜4 を1台ずつ（max-parallel 1、fail-fast）適用する。CP 限定の差分は従来どおり CP のみ。
- `workflow_dispatch` の `nodes` に golyat-1〜3 を指定可能にする（説明文更新）。
- テスト（期待値は仕様 §6 から）: worker 集合 = golyat-1〜4、全体 = 7台、`node-golyat-9.yml`（Apply 対象外ノード）→ なし、本 PR のファイル集合（workflow/scripts/tests/docs）→ 対象なし。
- 本 PR の merge 自体は Apply を起動しない（scripts/workflow のみ）。merge 後に dispatch で golyat-1→2→3 を1台ずつ適用・確認する。
