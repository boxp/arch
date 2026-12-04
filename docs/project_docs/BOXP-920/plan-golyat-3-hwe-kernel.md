# BOXP-920: golyat-3 を Ubuntu 22.04 HWE（6.8 系）カーネルへ切り替える

## 背景

VRChat SDK の白画面調査で、ソフトウェア描画（llvmpipe / lavapipe）では SDK パネルが描けないと分かった。
Owner は golyat-3 の内蔵 GPU（Alder Lake-N、8086:46d1）で隔離試験をする案を承認したが、golyat-3 の
5.15 カーネルの i915 は ADL-N を扱えない。Owner 承認 CD-09（golyat-3 だけ HWE 6.8 系へ、通常のレビュー・変更経路、
再起動とノード・同居サービスの復帰確認まで）に沿って、切り替えの手段を足す。

## 変更

- `ansible/roles/worker_hwe_kernel`（新規）と standalone playbook `ansible/playbooks/worker-hwe-kernel.yml`。
  apply-ansible の対象解決では「どのノードにも当たらない」（`ansible-apply-targets.sh --explain` で確認）ので、
  main への merge だけでは何も動かない。
- `.github/workflows/worker-hwe-kernel.yml`（workflow_dispatch だけ、mode=check|apply|rollback）。
  concurrency は既存の `lolice-production-cluster-mutation`、check 以外は CP の Plan lock を取る（upgrade-k8s と同じ）。
- テスト `ansible/tests/test_worker_hwe_kernel.py`（判定表は Obsidian の仕様の例から）。

仕様: Obsidian `Projects/vrchat-avatar-on-lolice/worker-hwe-kernel-spec.md`

## 手順（apply）

1. 事前確認（変更なし）: 許可リスト golyat-3・Ubuntu 22.04・/boot 空き 300MiB 以上・grub.cfg・Ready・
   Longhorn の最後の replica を抱えていない・PDB 余裕0で evict できない Pod は許可リスト（monitoring/prometheus-k8s-0）だけ。
2. `linux-generic-hwe-22.04` を入れる。GRUB は `GRUB_DEFAULT=saved`、既定 = いまの 5.15、`grub-reboot` で 6.8 を1回だけ。
3. cordon → prometheus-k8s-0 を直接削除 → drain（1800 秒、失敗なら次回指定を消して uncordon）。
4. 再起動 → 6.8 で Ready なら既定を 6.8 にして uncordon。6.8 で Ready にならなければ既定 5.15 で再起動して uncordon・失敗。
5. i915・/dev/dri の有無と、ノード上で Running でない Pod を報告（GPU が見えなくても失敗にしない）。

## 影響

- golyat-3 上の Pod（argocd、prometheus/loki/alertmanager、langfuse、longhorn の一部 など）が drain で他ノードへ移る・再起動の間止まる。
  前回（2026-11-19 の k8s 1.37 更新）の golyat-3 の drain は約40秒・再起動は約90秒。
- 監視（prometheus-k8s-0・loki-0）が golyat-3 にあるため、移動中はメトリクス・ログに空白が出る。
- i915 が読まれると NFD が golyat-3 に `intel.feature.node.kubernetes.io/gpu=true` を付ける。これを選ぶのは
  intel-gpu-plugin と exporter だけで、どちらも `lolice.io/gpu-worker=true` も要るので何も移らない。
- 他ノード・共有ラベル・Longhorn 設定・既存 Unity・Stable Diffusion は変えない。

## 切り戻し

- workflow を `mode=rollback` で実行（5.15 系の最大へ同じ手順）。5.15 パッケージは消さない。
- 6.8 で起動途中に固まったとき: GRUB の既定は 5.15 のままなので、電源を入れ直すと 5.15 で起動する
  （物理操作が要る。ノードは cordon のまま→ rollback 実行か uncordon）。

## 検証

- `uv run python -m unittest tests.test_worker_hwe_kernel`（21件、判定表は仕様の例から。derive の2件は実装後に追加）。
- 実クラスタの JSON で derive を確かめ、18 ボリュームすべて他ノードにも running の replica、PDB で止まるのは prometheus-k8s-0 だけ。
- `ansible-lint`（新規の違反なし）、`ansible-playbook --syntax-check`。
- merge 後に mode=check → apply を実行し、ノード・同居サービスの復帰を確認する。

## Lean / TLA+

使わない。1台・1回の直線手順で、分岐は外部（GRUB・kubelet）の応答で決まる。並行は workflow の concurrency で直列。判定表はテストで直接確かめる。
