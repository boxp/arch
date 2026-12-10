# BOXP-1174: llama.cpp の SYCL 修正を通常イメージへ一度だけ手動で取り込む

## 背景

- BOXP-1070 で、上流 ggml-org/llama.cpp#33385（SYCL: MUL_MAT / MUL_MAT_ID の weight scale 対応）入りの評価イメージ（arch#16296, `pr-16296@sha256:3ac98026…`）を本番 local-llm へ暫定ピンしている。
- #33385 は 2026-12-07 に `309dc3403ad7ce504ef0dec3d3cae079d08e0616` として master へ merge された（release tag `b13071` がこの commit を直接指す）。
- arch main の `LLAMA_REF` は `59b716523f…`（b12973）のままで、通常イメージ（latest）には未包含。
- Owner 選択 B（BOXP-1070 CD-02）: 今回限り手動で通常イメージを更新する。Renovate 設定は変更しない。

## 変更

- `docker/llama-sycl/Dockerfile` の `LLAMA_REF` 2 か所、`.github/workflows/build-llama-sycl-image.yml` の既定値 2 か所を
  `59b716523f1ba73be12a9f0f51eb4c072b7fa523` (b12973) → `309dc3403ad7ce504ef0dec3d3cae079d08e0616` (b13071 = #33385 merge commit) へ。
- 309dc340 を含む最も古いリリース tag を選び、評価済みの差分（59b71652 + #33385）からの余計な上流変更を最小化する（59b71652 は 309dc340 の祖先、差は 98 commit）。

## 対象外

- Renovate 設定、他依存、lolice 側の暫定ピン、arch#16296（open 維持）。lolice の切替は BOXP-1070 で行う。

## 検証

- PR の SYCL image build 成功（`pr-<番号>` tag のみ push）を merge 条件とする。
- merge 後、main の build で push された latest の digest と label `org.opencontainers.image.revision` = `309dc340…` を照合し、証跡を BOXP-1070 へ渡す。
- 仕様駆動（Lean / TLA+）は対象外: upstream ref の値変更のみで、状態遷移ルールの変更はない。
