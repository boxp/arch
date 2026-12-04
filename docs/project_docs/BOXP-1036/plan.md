# BOXP-1036: kohako-home の Web と BFF のイメージ・更新経路を分離する

## 背景

BOXP-1035 の調査で、web と BFF が同じイメージ `ghcr.io/boxp/arch/kohako-studio` を使うため、画面だけのコミットでも
BFF（1 レプリカ・Recreate・RWO PVC）が配備のたびに入れ替わり、その間の送信が 503 になることが分かった
（2026-12-04 の送信失敗 3 件はすべて web だけのコミット）。

## 方針

仕様: Obsidian vault `Projects/kohako-home/image-split-spec.md`（spec_feature `kohako-home-image-split`）。

1. arch（この PR）
   - `apps/kohako-studio/Dockerfile` を web だけ（nginx・画面・試作候補、既定コマンド nginx）にする。
   - `apps/kohako-studio/bff/Dockerfile` を追加し、context `apps/kohako-studio/bff` だけで BFF を作る。
   - CI: main で `ghcr.io/boxp/arch/kohako-studio-web` を毎回 push。`ghcr.io/boxp/arch/kohako-studio-bff` は
     `bff/` の git tree hash タグ `tree-<hash>` と `latest` が同じ digest の時は作らない（それ以外・照会失敗は作る）。
     判定は `apps/kohako-studio/ci/bff-image-needed.sh`、テストは同ディレクトリの `.test.sh`（仕様の例から期待値）。
   - main の build は concurrency で直列化。移行用に統合イメージ `kohako-studio` も `Dockerfile.combined` で従来どおり作り、lolice 切替後の PR で削除する（lolice #1707 切替・web だけの配備確認後に削除済み）。
2. lolice（arch マージ後の別 PR）
   - 新パッケージ 2 つが匿名で pull できることを確認（できなければ Owner に公開設定を依頼して止まる）。
   - `deployment-web.yaml` / `deployment-bff.yaml` のイメージ名を分け、`.argocd-source-kohako-studio.yaml` を
     arch マージ commit の `sha-` タグで固定、ImageUpdater を 2 alias（`allowTags: regexp:^sha-[0-9a-f]+$`）にする。
3. 検証（読み取り）
   - 切替の配備（BFF は 1 回入れ替わる）後、次の web だけのコミットの配備で BFF の Pod 名・ReplicaSet が変わらず、
     その時間帯の `POST /kohako/api/v1/messages` に 503 が無いことを Loki / kubectl で確認する。

## 対象外

503 後の自動再送、BFF の複製・ストレージ変更、Hermes 変更。

## 形式手法

Lean / TLA+ は使わない: 判定は「2 つのタグの digest が一致するか」の 1 関数で状態機械が無く、並行は concurrency で直列化する。
