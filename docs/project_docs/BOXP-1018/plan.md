# BOXP-1018: llama-sycl を llama.cpp b12973（Qwen4 対応）へ恒久更新する

## 目的

local-llm Application の通常経路（llama-server router）で Qwen4-35B-A3B を明示選択して GPU 推論できるように、
llama-sycl image の llama.cpp を qwen4 対応版へ上げる。Owner 承認（BOXP-1018 CD-02、選択 2 = 恒久更新）による。

## 変更

- `docker/llama-sycl/Dockerfile` と `.github/workflows/build-llama-sycl-image.yml` の `LLAMA_REF` を
  `757cad02…` → `59b716523f1ba73be12a9f0f51eb4c072b7fa523`（ggml-org/llama.cpp release `b12973`）。
  qwen4 対応 commit `74e7f446`（ggml-org/llama.cpp#33626）を含む。
- 評価専用の boxp/arch#16110 と同じ ref だが、あちらは merge しない（評価専用として閉じる）。

## 反映

- merge 後の main build で `latest` / 日付 / `sha-<short>` tag が push される。
- 本番 local-llm は lolice の `.argocd-source-local-llm.yaml` で digest pin されているため、この merge だけでは
  本番は変わらない。lolice 側の PR（digest pin + qwen4 preset）を admission gate close → drain の後に merge し、
  再起動 1 回で反映する。異常時は旧 digest `sha256:f74b5341…` へ戻す。

## 検証

- PR の SYCL image build 成功。
- 仕様駆動（Lean / TLA+）は対象外: build する upstream ref の変更のみで、状態遷移ルールの変更がないため。
